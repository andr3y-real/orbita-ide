"""Tests for token usage tracking, provider extraction, fallback estimation, and context compaction."""

from email.message import Message
import http.client
import io
import json
from pathlib import Path
import sys
import tempfile
import time
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

TESTS_DIR = Path(__file__).resolve().parent
BRIDGE_DIR = TESTS_DIR.parent
for _d in (str(TESTS_DIR), str(BRIDGE_DIR)):
    if _d not in sys.path:
        sys.path.insert(0, _d)

from external_providers import ExternalProviders
from google_ide_provider import GoogleIDEProvider
from ide_test_fixture import Fixture
from local_engine import LocalEngine
from openai_compat_provider import OpenAICompatProvider, parse_models_payload, parse_sse_stream
from token_usage import extract_context_length, parse_context_limit_input, resolve_context_limit, resolve_context_limit_info


class _GoogleStream:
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


class _OpenAIStream:
    def __init__(self, lines):
        self.headers = Message()
        self.headers["Content-Type"] = "text/event-stream"
        self.lines = lines

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def __iter__(self):
        return iter(self.lines)


class _ScriptedUsageProvider:
    def __init__(self, turns):
        self.model = "gemini-2.5-pro"
        self.turns = list(turns)
        self.calls = []

    def turn(self, history, tools, instructions, emit, cancelled, *, on_usage=None):
        self.calls.append({"history": list(history), "instructions": instructions})
        spec = self.turns.pop(0)
        text = spec["text"]
        emit(text)
        if spec.get("usage") and callable(on_usage):
            on_usage(spec["usage"])
        return [{"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": text}]}]


class TokenUsageTests(unittest.TestCase):
    def test_google_usage_metadata_extraction(self):
        accounts = Mock()
        accounts.get.return_value = {"project": "proj-1"}
        accounts.access.return_value = "tok-1"
        provider = GoogleIDEProvider(accounts)
        packets = [
            {"response": {"candidates": [{"content": {"parts": [{"text": "Olá!"}]}}]}},
            {
                "response": {
                    "candidates": [{"content": {"parts": [{"text": " Tudo bem?"}], "role": "model"}, "finishReason": "STOP"}],
                    "usageMetadata": {
                        "promptTokenCount": 1200,
                        "candidatesTokenCount": 45,
                        "thoughtsTokenCount": 300,
                        "cachedContentTokenCount": 800,
                        "totalTokenCount": 1545,
                    },
                }
            },
        ]
        captured = {}
        with patch("google_ide_provider.GOOGLE_HTTP.open", return_value=_GoogleStream(packets)):
            out = provider.turn_selected(
                {"account_id": "acc1", "model": "gemini-2.5-pro"},
                [{"role": "user", "content": "Oi"}],
                [],
                "Sys",
                lambda _: None,
                lambda: False,
                on_usage=captured.update,
            )
        self.assertEqual(out[0]["content"][0]["text"], "Olá! Tudo bem?")
        self.assertEqual(captured, {
            "input": 1200,
            "output": 45,
            "thinking": 300,
            "cached": 800,
            "total": 1545,
            "estimated": False,
        })

    def test_openai_sse_usage_and_stream_options_fallback(self):
        chunks = [
            b'data: {"choices":[{"delta":{"content":"Resposta"}}]}\n',
            b'data: {"choices":[],"usage":{"prompt_tokens":2500,"completion_tokens":120,"total_tokens":2620,"prompt_tokens_details":{"cached_tokens":1000},"completion_tokens_details":{"reasoning_tokens":40}}}\n',
            b'data: [DONE]\n',
        ]
        captured = {}
        out = parse_sse_stream(chunks, lambda _: None, lambda: False, on_usage=captured.update)
        self.assertEqual(out[0]["content"][0]["text"], "Resposta")
        self.assertEqual(captured, {
            "input": 2500,
            "output": 120,
            "thinking": 40,
            "cached": 1000,
            "total": 2620,
            "estimated": False,
        })

        with tempfile.TemporaryDirectory() as tmp:
            reg = ExternalProviders(tmp)
            ext = reg.save_provider({
                "name": "LegacyCompat",
                "base_url": "https://example.com/v1",
                "api_key": "sk-test-12345678",
            })["provider"]
            provider = OpenAICompatProvider(reg)
            err_body = io.BytesIO(b'{"error":{"message":"Unknown parameter: stream_options"}}')
            http_err = HTTPError("https://example.com/v1/chat/completions", 400, "Bad Request", {}, err_body)
            ok_stream = _OpenAIStream([
                b'data: {"choices":[{"delta":{"content":"Sem stream_options"}}]}\n',
                b'data: [DONE]\n',
            ])
            seen_bodies = []

            def fake_open(req, timeout=None):
                seen_bodies.append(json.loads(req.data.decode("utf-8")))
                if len(seen_bodies) == 1:
                    raise http_err
                return ok_stream

            fallback_usage = {}
            with patch("openai_compat_provider.OPENAI_HTTP.open", side_effect=fake_open):
                res = provider.turn_selected(
                    {"provider_id": ext["id"], "model": "custom-model"},
                    [{"role": "user", "content": "Oi"}],
                    [],
                    "Sys",
                    lambda _: None,
                    lambda: False,
                    on_usage=fallback_usage.update,
                )
            self.assertEqual(res[0]["content"][0]["text"], "Sem stream_options")
            self.assertEqual(len(seen_bodies), 2)
            self.assertIn("stream_options", seen_bodies[0])
            self.assertNotIn("stream_options", seen_bodies[1])
            self.assertEqual(fallback_usage, {})

    def test_context_limit_resolution_from_cache_and_defaults(self):
        with tempfile.TemporaryDirectory() as tmp:
            reg = ExternalProviders(tmp)
            ext = reg.save_provider({
                "name": "OpenRouter",
                "base_url": "https://openrouter.ai/api/v1",
                "api_key": "sk-or-12345678",
                "models": [{"id": "acme/custom-32k", "name": "Custom 32k", "is_free": False, "context_length": 32768}],
            })["provider"]
            self.assertEqual(
                resolve_context_limit("acme/custom-32k", external_providers=reg, selected={"provider_id": ext["id"]}),
                32768,
            )
            self.assertEqual(resolve_context_limit("gemini-2.5-pro"), 1_048_576)
            self.assertEqual(resolve_context_limit("unknown-model-xyz"), 128_000)

    def test_session_isolation_estimated_fallback_sse_and_compact(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            provider = _ScriptedUsageProvider([
                # Session A turn 1: real usage
                {"text": "Entendido, vamos criar o módulo auth.py.", "usage": {
                    "input": 4000, "output": 200, "thinking": 50, "cached": 1000, "total": 4250, "estimated": False,
                }},
                # Session B turn 1: no usage -> estimated fallback
                {"text": "Sessão B isolada respondida.", "usage": None},
                # Session A turn 2: real usage
                {"text": "Implementei login() e testes em auth.py.", "usage": {
                    "input": 6500, "output": 350, "thinking": 80, "cached": 2000, "total": 6930, "estimated": False,
                }},
                # Session A compact call
                {"text": "1. **Objetivo principal**: Criar auth.py.\n2. **Decisões**: Login simples.\n3. **Arquivos**: auth.py.\n4. **Pendências**: Nenhuma.\n5. **Próximos passos**: Validar.", "usage": None},
                # Session A turn 3 after compact
                {"text": "Continuando após compactação!", "usage": {
                    "input": 1800, "output": 100, "thinking": 0, "cached": 0, "total": 1900, "estimated": False,
                }},
            ])
            fixture = Fixture(root, engine_factory=lambda store, ws: LocalEngine(store, ws, provider))
            self.addCleanup(fixture.close)

            def run_chat(payload):
                job = fixture.post("chat", payload)
                deadline = time.monotonic() + 8
                while time.monotonic() < deadline:
                    res = fixture.post("chat.poll", {"id": job["id"]})
                    if res["state"] in {"completed", "failed"}:
                        return res
                    time.sleep(0.05)
                raise TimeoutError("chat did not finish")

            # Turn 1 in Session A
            res_a1 = run_chat({"text": "Crie o módulo auth.py para login."})
            self.assertEqual(res_a1["state"], "completed")
            sid_a = res_a1["session_id"]
            self.assertEqual(res_a1["usage"]["context_tokens"], 4000)
            self.assertEqual(res_a1["usage"]["context_limit"], 1_048_576)
            self.assertFalse(res_a1["usage"]["estimated"])
            self.assertTrue(any(ev["type"] == "usage" for ev in res_a1["events"]))

            # Verify SSE endpoint emits usage event
            con = http.client.HTTPConnection("127.0.0.1", fixture.server.server_port, timeout=5)
            try:
                con.request("GET", f"/v1/orbita/chat.events?id={res_a1['id']}",
                            headers={"Authorization": "Bearer " + fixture.token})
                sse_resp = con.getresponse()
                self.assertEqual(sse_resp.status, 200)
                sse_body = sse_resp.read().decode("utf-8")
                self.assertIn("event: usage", sse_body)
            finally:
                con.close()

            # Turn 1 in Session B (isolated, estimated fallback)
            res_b1 = run_chat({"text": "Outra conversa separada."})
            sid_b = res_b1["session_id"]
            self.assertNotEqual(sid_a, sid_b)
            self.assertTrue(res_b1["usage"]["estimated"])
            self.assertGreater(res_b1["usage"]["context_tokens"], 0)
            self.assertEqual(res_b1["usage"]["session"]["turns"], 1)

            # Turn 2 in Session A
            res_a2 = run_chat({"session_id": sid_a, "text": "Agora adicione testes para login()."})
            self.assertEqual(res_a2["usage"]["context_tokens"], 6500)
            self.assertEqual(res_a2["usage"]["session"]["turns"], 2)
            self.assertEqual(res_a2["usage"]["session"]["total_input"], 10500)
            self.assertEqual(res_a2["usage"]["session"]["total_output"], 550)
            self.assertEqual(res_a2["usage"]["session"]["total_thinking"], 130)
            self.assertEqual(res_a2["usage"]["session"]["total_cached"], 3000)

            # chat.history and chat.usage return isolated stats
            hist_a = fixture.post("chat.history", {"session_id": sid_a})
            self.assertEqual(len(hist_a["items"]), 4)
            self.assertEqual(hist_a["usage"]["context_tokens"], 6500)
            usage_b = fixture.post("chat.usage", {"session_id": sid_b})
            self.assertEqual(usage_b["session"]["turns"], 1)
            self.assertTrue(usage_b["estimated"])

            # Compact Session A
            compacted = fixture.post("chat.compact", {"session_id": sid_a})
            self.assertEqual(compacted["before_tokens"], 6500)
            self.assertGreater(compacted["after_tokens"], 0)
            self.assertLess(compacted["after_tokens"], compacted["before_tokens"])
            self.assertEqual(compacted["removed_messages"], 2)
            self.assertEqual(compacted["kept_messages"], 2)

            hist_after = fixture.post("chat.history", {"session_id": sid_a})
            self.assertEqual(len(hist_after["items"]), 3)
            self.assertTrue(hist_after["items"][0]["text"].startswith("[Contexto compactado]"))
            self.assertEqual(hist_after["items"][1]["text"], "Agora adicione testes para login().")
            self.assertEqual(hist_after["usage"]["context_tokens"], compacted["after_tokens"])
            self.assertTrue(hist_after["usage"]["estimated"])

            # Next turn after compaction works cleanly and starts history with user role
            res_a3 = run_chat({"session_id": sid_a, "text": "Tudo certo?"})
            self.assertEqual(res_a3["state"], "completed")
            self.assertEqual(res_a3["usage"]["context_tokens"], 1800)
            self.assertFalse(res_a3["usage"]["estimated"])
            last_history = provider.calls[-1]["history"]
            self.assertEqual(last_history[0]["role"], "user")


    def test_heterogeneous_context_fields_and_manual_overrides(self):
        self.assertEqual(extract_context_length({"context_window": 262144}), 262144)
        self.assertEqual(extract_context_length({"max_model_len": 65536}), 65536)
        self.assertEqual(extract_context_length({"inputTokenLimit": 1048576}), 1048576)
        self.assertEqual(extract_context_length({"n_ctx": 32768}), 32768)
        self.assertEqual(extract_context_length({"top_provider": {"context_length": 500000}}), 500000)

        parsed = parse_models_payload({
            "data": [
                {"id": "vllm/local-qwen", "max_model_len": 65536},
                {"id": "ollama/custom", "context_window": 262144},
            ]
        })
        by_id = {m["id"]: m for m in parsed}
        self.assertEqual(by_id["vllm/local-qwen"]["context_length"], 65536)
        self.assertEqual(by_id["ollama/custom"]["context_length"], 262144)

        self.assertEqual(parse_context_limit_input("256k"), 256_000)
        self.assertEqual(parse_context_limit_input("1.5M"), 1_500_000)
        self.assertEqual(parse_context_limit_input("200.000"), 200_000)
        self.assertIsNone(parse_context_limit_input(""))
        with self.assertRaises(ValueError):
            parse_context_limit_input("abc")
        with self.assertRaises(ValueError):
            parse_context_limit_input("100")

        with tempfile.TemporaryDirectory() as tmp:
            reg = ExternalProviders(tmp)
            ext = reg.save_provider({
                "name": "LocalProxy",
                "base_url": "http://127.0.0.1:8080/v1",
                "api_key": "sk-local-12345678",
                "context_length": "256k",
                "models": [
                    {"id": "exotic-no-meta", "name": "Exotic", "is_free": False},
                    {"id": "exotic-with-meta", "name": "Exotic Meta", "is_free": False, "context_length": 65536},
                ],
            })["provider"]
            self.assertEqual(ext["context_length"], 256_000)

            # Provider default applies when model metadata lacks context_length
            self.assertEqual(
                resolve_context_limit_info("exotic-no-meta", external_providers=reg, selected={"provider_id": ext["id"]}),
                (256_000, "provider"),
            )
            # API metadata beats provider default
            self.assertEqual(
                resolve_context_limit_info("exotic-with-meta", external_providers=reg, selected={"provider_id": ext["id"]}),
                (65536, "api"),
            )
            # Manual override beats API metadata and provider default
            reg.set_context_override(ext["id"], "exotic-with-meta", "512k")
            self.assertEqual(
                resolve_context_limit_info("exotic-with-meta", external_providers=reg, selected={"provider_id": ext["id"]}),
                (512_000, "manual"),
            )
            # Clearing manual override restores API metadata
            reg.set_context_override(ext["id"], "exotic-with-meta", "")
            self.assertEqual(
                resolve_context_limit_info("exotic-with-meta", external_providers=reg, selected={"provider_id": ext["id"]}),
                (65536, "api"),
            )

    def test_chat_context_limit_endpoint(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            provider = _ScriptedUsageProvider([
                {"text": "Ok!", "usage": {"input": 1000, "output": 50, "thinking": 0, "cached": 0, "total": 1050, "estimated": False}},
            ])
            fixture = Fixture(root, engine_factory=lambda store, ws: LocalEngine(store, ws, provider))
            self.addCleanup(fixture.close)

            job = fixture.post("chat", {"text": "Oi"})
            deadline = time.monotonic() + 8
            while time.monotonic() < deadline:
                res = fixture.post("chat.poll", {"id": job["id"]})
                if res["state"] in {"completed", "failed"}:
                    break
                time.sleep(0.05)
            sid = res["session_id"]

            updated = fixture.post("chat.context_limit", {
                "session_id": sid,
                "model": "gemini-2.5-pro",
                "context_limit": "512k",
            })
            self.assertEqual(updated["context_limit"], 512_000)
            self.assertEqual(updated["context_limit_source"], "manual")
            self.assertEqual(updated["usage"]["context_limit"], 512_000)
            self.assertEqual(updated["usage"]["context_limit_source"], "manual")

            reset = fixture.post("chat.context_limit", {
                "session_id": sid,
                "model": "gemini-2.5-pro",
                "context_limit": "",
            })
            self.assertEqual(reset["context_limit"], 1_048_576)
            self.assertEqual(reset["context_limit_source"], "known")


    def test_legacy_session_messages_estimate_usage_when_no_usage_row(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            provider = _ScriptedUsageProvider([])
            fixture = Fixture(root, engine_factory=lambda store, ws: LocalEngine(store, ws, provider))
            self.addCleanup(fixture.close)

            with fixture.bridge.store.database(write=True) as db:
                sid = "legacy-session-1"
                db.execute(
                    "INSERT INTO sessions(id,project_id,title,archived,updated_at) VALUES (?,?,?,?,?)",
                    (sid, None, "Sessão antiga", 0, time.time()),
                )
                db.execute(
                    "INSERT INTO messages(id,session_id,role,content,created_at) VALUES (?,?,?,?,?)",
                    ("m1", sid, "user", "Crie um mini apk android aqui.", time.time() - 2),
                )
                db.execute(
                    "INSERT INTO messages(id,session_id,role,content,created_at) VALUES (?,?,?,?,?)",
                    ("m2", sid, "assistant", "Pronto! Compilei o mini.apk em Downloads com sucesso.", time.time() - 1),
                )

            usage = fixture.post("chat.usage", {"session_id": sid})
            self.assertTrue(usage["estimated"])
            self.assertGreater(usage["context_tokens"], 0)
            self.assertEqual(usage["session"]["turns"], 1)
            self.assertGreater(usage["last_turn"]["output"], 0)

if __name__ == "__main__":
    unittest.main()
