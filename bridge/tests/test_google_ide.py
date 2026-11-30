"""OAuth, multi-account, model and quota contracts on the real loopback routes."""

from email.message import Message
from io import StringIO
from http.client import HTTPConnection
import os
import json
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit

from ide_test_fixture import Fixture
from google_accounts import GoogleAccounts, PROFILE, TOKEN, encode_challenge, ide_models, server_oauth_config
from google_ide_provider import GoogleIDEProvider, request_contents
from local_engine import LocalEngine
from provider_errors import ProviderError


CLIENT = {"installed": {"client_id": "orbita-fixture.apps.googleusercontent.com", "client_secret": "test-secret"}}


class Stream:
    def __init__(self, packets):
        self.headers = Message()
        self.headers["Content-Type"] = "text/event-stream"
        self.packets = packets

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def __iter__(self):
        return iter([b"data: " + json.dumps(item).encode() + b"\n" for item in self.packets])


class StalledStream(Stream):
    def __iter__(self):
        yield from super().__iter__()
        raise TimeoutError("fixture idle timeout")


class GoogleGenerationTest(unittest.TestCase):
    def setUp(self):
        accounts = Mock()
        accounts.get.return_value = {"project": "test-project"}
        accounts.access.return_value = "fixture-token"
        self.provider = GoogleIDEProvider(accounts)
        self.emitted = []

    def turn(self, cancelled=lambda: False):
        return self.provider.turn_selected(
            {"account_id": "fixture", "model": "fixture-model"},
            [{"role": "user", "content": "Leia o projeto."}],
            [], "Instruções de teste", self.emitted.append, cancelled,
        )

    @staticmethod
    def packet(part, finish=False):
        candidate = {"content": {"parts": [part]}}
        if finish:
            candidate["finishReason"] = "STOP"
        return {"response": {"candidates": [candidate]}}

    def test_stopped_stream_returns_before_waiting_for_socket_close(self):
        stream = StalledStream([self.packet({"text": "Pronto."}, finish=True)])
        with patch("google_ide_provider.GOOGLE_HTTP.open", return_value=stream) as open_stream:
            result = self.turn()
        self.assertEqual(result[0]["content"][0]["text"], "Pronto.")
        self.assertEqual(self.emitted, ["Pronto."])
        self.assertEqual(open_stream.call_count, 1)

    def test_trace_records_visible_partial_text_and_missing_final_event(self):
        stream = Stream([self.packet({"text": "Resposta parcial"}),
                         self.packet({"text": "Pensamento privado", "thought": True})])
        output = StringIO()
        with patch.dict(os.environ, {"ORBITA_GOOGLE_TRACE": "1"}), patch("sys.stderr", output), \
                patch("google_ide_provider.GOOGLE_HTTP.open", return_value=stream):
            with self.assertRaisesRegex(ProviderError, "dropped before the end"):
                self.turn()
        lines = output.getvalue()
        request, failure = [json.loads(line.removeprefix("google.trace ")) for line in lines.splitlines()]
        self.assertEqual(request["input"], "Leia o projeto.")
        self.assertEqual(failure["output"], "Resposta parcial")
        self.assertEqual(failure["stream"]["end"], "eof")
        self.assertEqual(failure["stream"]["events"], 2)
        self.assertEqual(failure["error"]["type"], "EOFError")
        self.assertFalse(failure["retry"])
        for private in ("fixture-token", "Pensamento privado", "Instruções de teste"):
            self.assertNotIn(private, lines)

    def test_filter_notice_without_stop_reports_the_filter(self):
        stream = Stream([self.packet({"text": "This request was blocked by Gemini's filters."})])
        with patch("google_ide_provider.GOOGLE_HTTP.open", return_value=stream) as open_stream:
            with self.assertRaisesRegex(ProviderError, "blocked this request"):
                self.turn()
        self.assertEqual(open_stream.call_count, 1)

    def test_single_closing_brace_after_tool_output_is_not_success(self):
        history = [
            {"role": "user", "content": "Leia o projeto."},
            {"type": "function_call", "call_id": "read", "name": "read_file", "arguments": "{}"},
            {"type": "function_call_output", "call_id": "read", "output": "{}"},
        ]
        stream = Stream([self.packet({"text": "}"}, finish=True)])
        with patch("google_ide_provider.GOOGLE_HTTP.open", return_value=stream) as open_stream:
            with self.assertRaisesRegex(ProviderError, "incomplete response after using tools"):
                self.provider.turn_selected(
                    {"account_id": "fixture", "model": "fixture-model"}, history,
                    [], "Instruções de teste", self.emitted.append, lambda: False,
                )
        self.assertEqual(open_stream.call_count, 2)

    def test_timeout_retries_once_with_same_turn_and_discards_unfinished_tool(self):
        discarded = {"functionCall": {"id": "discarded", "name": "read_file", "args": {"path": "a.py"}}}
        completed = {"functionCall": {"id": "completed", "name": "read_file", "args": {"path": "b.py"}}}
        first = StalledStream([self.packet(discarded)])
        second = Stream([self.packet(completed, finish=True)])
        with patch("google_ide_provider.GOOGLE_HTTP.open", side_effect=[first, second]) as open_stream, \
                self.assertLogs("google_ide_provider", level="WARNING"):
            result = self.turn()
        self.assertEqual([item["call_id"] for item in result], ["completed"])
        self.assertEqual(self.emitted, [])
        self.assertEqual(open_stream.call_count, 2)
        self.assertIs(open_stream.call_args_list[0].args[0], open_stream.call_args_list[1].args[0])
        self.assertTrue(all(call.kwargs["timeout"] is None for call in open_stream.call_args_list))

    def test_second_timeout_reports_specific_error_and_stops_retrying(self):
        with patch("google_ide_provider.GOOGLE_HTTP.open", side_effect=TimeoutError()) as open_stream, \
                self.assertLogs("google_ide_provider", level="WARNING"):
            with self.assertRaisesRegex(ProviderError, "connection to Google expired"):
                self.turn()
        self.assertEqual(open_stream.call_count, 2)

    def test_timeout_after_visible_text_does_not_repeat_the_response(self):
        stream = StalledStream([self.packet({"text": "Parte publicada."})])
        with patch("google_ide_provider.GOOGLE_HTTP.open", return_value=stream) as open_stream:
            with self.assertRaisesRegex(ProviderError, "connection to Google expired"):
                self.turn()
        self.assertEqual(self.emitted, ["Parte publicada."])
        self.assertEqual(open_stream.call_count, 1)


class GoogleIntegrationTest(unittest.TestCase):
    def start_bridge(self, config=None):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        state = root / "profile"
        state.mkdir()
        self.accounts = GoogleAccounts(state, config)
        self.fixture = Fixture(root, google=self.accounts, engine_factory=lambda store, workspace: LocalEngine(
            store, workspace, GoogleIDEProvider(self.accounts),
        ))
        self.addCleanup(self.fixture.close)

    def get(self, path, cookie=None):
        connection = HTTPConnection("127.0.0.1", self.fixture.server.server_port, timeout=5)
        try:
            connection.request("GET", path, headers={"Cookie": cookie} if cookie else {})
            response = connection.getresponse()
            response.read()
            return response.status, dict(response.getheaders())
        finally:
            connection.close()

    def login(self, identifier):
        start = self.fixture.post("google.login.start", {})
        url = urlsplit(start["url"])
        state = start["attempt"]
        status, headers = self.get(url.path + "?" + url.query)
        self.assertEqual(status, 303)
        target = urlsplit(headers["Location"])
        details = parse_qs(target.query)
        self.assertEqual(target.hostname, "accounts.google.com")
        self.assertEqual(details["client_id"], [CLIENT["installed"]["client_id"]])
        self.assertNotIn("client_secret", details)
        self.assertEqual(details["state"], [state])
        self.assertEqual(details["code_challenge_method"], ["S256"])
        cookie = headers["Set-Cookie"].split(";", 1)[0]
        self.assertIn("HttpOnly", headers["Set-Cookie"])
        callback = urlsplit(details["redirect_uri"][0]).path + f"?state={state}&code=code-{identifier}"
        with patch("google_accounts.request_json", side_effect=self.fake_google) as remote:
            self.assertEqual(self.get(callback)[0], 400)
            remote.assert_not_called()
            self.assertEqual(self.get(callback, cookie)[0], 200)
            token_request = remote.call_args_list[0].kwargs["form"]
            self.assertEqual(encode_challenge(token_request["code_verifier"]), details["code_challenge"][0])
            self.assertEqual(self.get(callback, cookie)[0], 400)
            self.assertEqual(remote.call_count, 2)
        self.assertEqual(self.fixture.post("google.login.poll", {"attempt": state}),
                         {"status": "connected", "account_id": identifier})

    def fake_google(self, url, *, form=None, body=None, access_token=None):
        if url == TOKEN:
            identity = form["code"].split("-", 1)[1] if "code" in form else form["refresh_token"].split("-", 1)[1]
            return {"access_token": "access-" + identity, "refresh_token": "refresh-" + identity, "expires_in": 3600}
        identity = access_token.split("-", 1)[1]
        if url == PROFILE:
            return {"sub": identity, "email": identity + "@fixture.invalid", "email_verified": True}
        if url.endswith(":loadCodeAssist"):
            return {"cloudaicompanionProject": "project-" + identity}
        self.assertEqual(body, {"project": "project-" + identity})
        if url.endswith(":fetchAvailableModels"):
            return {
                "defaultAgentModelId": "flash",
                "models": {"flash": {"displayName": "Flash"}, "pro": {"displayName": "Pro"},
                           "retired": {"displayName": "Retired", "disabled": True}},
                "agentModelSorts": [{"groups": [{"modelIds": ["flash", "pro", "retired"]}]}],
            }
        if url.endswith(":retrieveUserQuotaSummary"):
            return {"groups": [{"displayName": "Agente", "buckets": [
                {"displayName": "Uso normal", "window": "5 horas", "remainingFraction": 0,
                 "resetTime": "2026-11-28T02:00:00Z"},
                {"displayName": "Limite semanal", "window": "Semanal", "remainingFraction": .75,
                 "resetTime": {"seconds": "1796102400"}},
                {"displayName": "Saldo", "remainingAmount": "30"},
            ]}]}
        self.fail(url)

    def test_default_runtime_oauth_config_decodes_without_env(self):
        with patch.dict(os.environ, {}, clear=False):
            os.environ.pop("ORBITA_GOOGLE_CLIENT_ID", None)
            os.environ.pop("ORBITA_GOOGLE_CLIENT_SECRET", None)
            client_id, client_secret = server_oauth_config(None)
        self.assertTrue(client_id.endswith(".apps.googleusercontent.com"))
        self.assertGreaterEqual(len(client_secret), 12)

    def test_unconfigured_bridge_has_no_app_import(self):
        self.start_bridge()
        post = self.fixture.post
        self.assertFalse(post("google.status", {})["configured"])
        with self.assertRaisesRegex(RuntimeError, "HTTP 503"):
            post("google.login.start", {})
        with self.assertRaisesRegex(RuntimeError, "HTTP 404"):
            post("google.configure", {"client": CLIENT})

    def test_two_accounts_model_pin_quota_and_disconnect(self):
        values = CLIENT["installed"]
        with patch.dict(os.environ, {"ORBITA_GOOGLE_CLIENT_ID": values["client_id"],
                                     "ORBITA_GOOGLE_CLIENT_SECRET": values["client_secret"]}):
            config = server_oauth_config(None)
        self.start_bridge(config)
        post = self.fixture.post
        self.assertTrue(post("google.status", {})["configured"])
        self.login("pessoal")
        self.login("trabalho")
        with patch("google_accounts.request_json", side_effect=self.fake_google):
            for account in ("pessoal", "trabalho"):
                result = post("google.models", {"account_id": account})
                self.assertEqual([model["id"] for model in result["models"]], ["flash", "pro"])
            buckets = post("google.quotas", {"account_id": "trabalho"})["groups"][0]["buckets"]
            self.assertEqual([(b["window"], b["remaining_percent"]) for b in buckets],
                             [("5 horas", 0), ("Semanal", 75), ("", None)])
            self.assertEqual(buckets[1]["reset_at"], 1796102400)
        post("google.select", {"account_id": "pessoal", "model": "pro"})
        with self.assertRaisesRegex(RuntimeError, "HTTP 400"):
            post("google.select", {"account_id": "trabalho", "model": "retired"})
        with patch("google_ide_provider.GOOGLE_HTTP.open", return_value=Stream([
            {"response": {"candidates": [{"content": {"parts": [{"text": "Teste Google."}]}, "finishReason": "STOP"}]}},
        ])) as upstream:
            job = post("chat", {"text": "Responda apenas teste.", "request_id": "probe"})
            post("google.select", {"account_id": "trabalho", "model": "flash"})
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                result = post("chat.poll", {"id": job["id"]})
                if result["state"] == "completed":
                    break
                time.sleep(.1)
            self.assertEqual(result["text"], "Teste Google.")
            req = upstream.call_args.args[0]
            data = json.loads(req.data)
            self.assertEqual((data["project"], data["model"]), ("project-pessoal", "pro"))
            self.assertEqual(req.get_header("Authorization"), "Bearer access-pessoal")
        status = post("google.status", {})
        self.assertEqual(status["active_account"], "trabalho")
        state = json.dumps(status)
        self.assertNotIn("test-secret", state)
        self.assertNotIn("access-", state)
        self.assertNotIn("refresh-", state)
        post("google.disconnect", {"account_id": "pessoal"})
        reopened = GoogleAccounts(self.accounts.path.parent, config)
        self.assertEqual(reopened.selection()["account_id"], "trabalho")
        self.assertEqual(len(reopened.status()["accounts"]), 1)
        self.assertEqual(self.accounts.path.stat().st_mode & 0o777, 0o600)

    def test_catalog_only_lists_real_model_variants(self):
        catalog = {
            "groupedModels": {
                "flash": {"displayName": "Flash", "supportedThinkingLevels": [
                    {"thinkingSuffix": "low", "thinkingDisplayName": "Low"},
                    {"thinkingSuffix": "medium", "thinkingDisplayName": "Medium"},
                    {"thinkingSuffix": "high", "thinkingDisplayName": "High"},
                    {"thinkingSuffix": "xhigh", "thinkingDisplayName": "Extra"},
                ]},
                "future": {"supportedThinkingLevels": [{"thinkingSuffix": "xhigh", "thinkingDisplayName": "Extra"}]},
            },
            "models": {
                "flash-low": {"supportsThinking": True},
                "flash-medium": {"supportsThinking": True},
                "flash-high": {"supportsThinking": False},
                "future-xhigh": {"supportsThinking": True},
                "gemini-4-hydrogen-sonar": {"supportsThinking": True, "thinkingLevel": 1},
                "unknown": {"supportsThinking": True, "thinkingLevel": 3},
            },
        }
        indexed = {model["id"]: model for model in ide_models(catalog)}
        self.assertEqual(indexed["flash-low"]["thinking"]["family"], "flash")
        self.assertEqual(indexed["flash-medium"]["thinking"]["level"], "medium")
        self.assertNotIn("thinking", indexed["flash-high"])
        self.assertNotIn("flash-xhigh", indexed)
        self.assertEqual(indexed["future-xhigh"]["thinking"]["level"], "xhigh")
        self.assertEqual(indexed["gemini-4-hydrogen-sonar"]["thinking_levels"], ["low", "medium", "high"])
        self.assertNotIn("thinking_levels", indexed["unknown"])

    def test_sonar_level_is_saved_checked_and_sent_to_google(self):
        values = CLIENT["installed"]
        config = (values["client_id"], values["client_secret"])
        self.start_bridge(config)
        self.login("pessoal")
        sonar, other = "gemini-4-hydrogen-sonar", "other"

        def catalog(url, **kwargs):
            if url.endswith(":fetchAvailableModels"):
                return {"defaultAgentModelId": sonar, "models": {
                    sonar: {"supportsThinking": True}, other: {"supportsThinking": True},
                }}
            return self.fake_google(url, **kwargs)

        with patch("google_accounts.request_json", side_effect=catalog):
            fresh = self.fixture.post("google.models", {"account_id": "pessoal"})
        self.assertEqual(fresh["models"][0]["thinking_levels"], ["low", "medium", "high"])
        post = self.fixture.post
        choice = {"account_id": "pessoal", "model": sonar}
        with self.assertRaisesRegex(RuntimeError, r"HTTP 400.*google_thinking_invalid"):
            post("google.select", {**choice, "thinking_level": "xhigh"})
        with self.assertRaisesRegex(RuntimeError, r"HTTP 400.*google_thinking_invalid"):
            post("google.select", {**choice, "model": other, "thinking_level": "low"})
        self.assertEqual(post("google.select", {**choice, "thinking_level": "high"})["accounts"][0]["thinking_level"],
                         "high")
        post("google.select", {**choice, "model": other})
        self.assertNotIn("thinking_level", self.accounts.selection())
        post("google.select", choice)
        reopened = GoogleAccounts(self.accounts.path.parent, config)
        self.assertEqual(reopened.selection()["thinking_level"], "high")
        with patch("google_ide_provider.GOOGLE_HTTP.open", return_value=Stream([
            {"response": {"candidates": [{"content": {"parts": [{"text": "Ok."}]}, "finishReason": "STOP"}]}},
        ])) as upstream:
            job = post("chat", {"text": "Responda Ok."})
            post("google.select", {**choice, "thinking_level": "low"})
            deadline = time.monotonic() + 8
            while time.monotonic() < deadline:
                result = post("chat.poll", {"id": job["id"]})
                if result["state"] in {"completed", "failed"}:
                    break
                time.sleep(.1)
            self.assertEqual(result["state"], "completed")
            request = json.loads(upstream.call_args.args[0].data)
            self.assertEqual(request["model"], sonar)
            self.assertEqual(request["request"]["generationConfig"], {"thinkingConfig": {"thinkingLevel": "HIGH"}})
        post("google.select", {**choice, "thinking_level": ""})
        self.assertNotIn("thinking_level", self.accounts.selection())

    def test_function_result_preserves_google_signature(self):
        self.start_bridge()
        provider = GoogleIDEProvider(self.accounts)
        part = {"functionCall": {"id": "native-id", "name": "read_file", "args": {"path": "a.py"}},
                "thoughtSignature": "signed-part"}
        packets = [{"response": {"candidates": [{"content": {"parts": [part]}, "finishReason": "STOP"}]}}]
        with patch.object(self.accounts, "get", return_value={"project": "p"}), \
                patch.object(self.accounts, "access", return_value="fake"), \
                patch("google_ide_provider.GOOGLE_HTTP.open", return_value=Stream(packets)):
            output = provider.turn_selected({"account_id": "id", "model": "m"}, [{"role": "user", "content": "Leia"}],
                                            [], "Test", lambda _: None, lambda: False)
        contents = request_contents(output + [{"type": "function_call_output", "call_id": "native-id", "output": "{}"}])
        self.assertEqual(contents[0]["parts"], [part])
        self.assertEqual(contents[1]["parts"][0]["functionResponse"]["name"], "read_file")

    def test_parallel_google_calls_share_one_content_and_preserve_parts(self):
        self.start_bridge()
        provider = GoogleIDEProvider(self.accounts)
        note = {"text": "Vou verificar os dois arquivos."}
        first = {"functionCall": {"id": "native-a", "name": "read_file", "args": {"path": "a.py"}},
                 "thoughtSignature": "signed-part"}
        second = {"functionCall": {"id": "native-b", "name": "read_file", "args": {"path": "b.py"}}}
        packets = [
            {"response": {"candidates": [{"content": {"parts": [note, first]}}]}},
            {"response": {"candidates": [{"content": {"parts": [second, first]}, "finishReason": "STOP"}]}},
        ]
        with patch.object(self.accounts, "get", return_value={"project": "p"}), \
                patch.object(self.accounts, "access", return_value="fake"), \
                patch("google_ide_provider.GOOGLE_HTTP.open", return_value=Stream(packets)):
            calls = provider.turn_selected({"account_id": "id", "model": "m"}, [{"role": "user", "content": "Leia"}],
                                           [], "Test", lambda _: None, lambda: False)
        self.assertEqual(len(calls), 2)
        history = calls + [{"type": "function_call_output", "call_id": call["call_id"], "output": "{}"}
                           for call in calls]
        contents = request_contents(history)
        self.assertEqual(contents[0], {"role": "model", "parts": [note, first, second]})
        self.assertEqual(contents[1], {"role": "user", "parts": [
            {"functionResponse": {"name": "read_file", "id": "native-a", "response": {}}},
            {"functionResponse": {"name": "read_file", "id": "native-b", "response": {}}},
        ]})


if __name__ == "__main__":
    unittest.main()
