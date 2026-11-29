import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

BRIDGE_DIR = Path(__file__).resolve().parents[1]
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

from external_providers import ExternalProviders, mask_api_key
from provider_errors import ProviderError
from openai_compat_provider import (
    OpenAICompatProvider,
    normalize_base_url,
    openai_messages,
    parse_models_payload,
    parse_sse_stream,
)


class FakeGoogle:
    def __init__(self):
        self.selected = ("acc1", "gemini-2.5-pro", "medium")

    def status(self):
        return {
            "accounts": [{"id": "acc1", "email": "dev@example.com"}],
            "active_account": self.selected[0],
            "active_model": self.selected[1],
            "thinking_level": self.selected[2],
            "failover": {"enabled": True},
        }

    def select(self, account_id, model, thinking_level=None):
        self.selected = (account_id, model, thinking_level)
        return {"account_id": account_id, "model": model, "thinking_level": thinking_level}

    def get(self, account_id):
        return {"id": account_id, "project": "proj-123"}

    def selection(self):
        return {
            "account_id": self.selected[0],
            "project": "proj-123",
            "model": self.selected[1],
            "thinking_level": self.selected[2],
        }


class ExternalProvidersTests(unittest.TestCase):
    def test_crud_and_api_key_masking(self):
        with tempfile.TemporaryDirectory() as tmp:
            reg = ExternalProviders(tmp)
            saved = reg.save_provider({
                "name": "OpenRouter",
                "base_url": "https://openrouter.ai/api/v1/",
                "api_key": "sk-or-v1-secret-9876543210",
                "headers": {"HTTP-Referer": "https://orbita.local"},
            })
            pub = saved["provider"]
            self.assertEqual(pub["name"], "OpenRouter")
            self.assertEqual(pub["base_url"], "https://openrouter.ai/api/v1")
            self.assertNotIn("9876543210", pub["api_key_masked"])
            self.assertEqual(pub["api_key_masked"], mask_api_key("sk-or-v1-secret-9876543210"))
            self.assertTrue(pub["has_api_key"])

            # Edit without resending api_key preserves existing key
            edited = reg.save_provider({
                "id": pub["id"],
                "name": "OpenRouter Custom",
                "base_url": "https://openrouter.ai/api/v1",
            })
            self.assertEqual(edited["provider"]["name"], "OpenRouter Custom")
            self.assertEqual(reg.get_raw(pub["id"])["api_key"], "sk-or-v1-secret-9876543210")

            listed = reg.list_all()
            self.assertEqual(len(listed["providers"]), 1)
            self.assertNotIn("api_key", listed["providers"][0])

            reg.delete_provider(pub["id"])
            self.assertEqual(reg.list_all()["providers"], [])

    def test_independent_chat_and_dev_selections(self):
        with tempfile.TemporaryDirectory() as tmp:
            reg = ExternalProviders(tmp)
            google = FakeGoogle()
            ext = reg.save_provider({
                "name": "Groq",
                "base_url": "https://api.groq.com/openai/v1",
                "api_key": "gsk_test_1234567890",
            })["provider"]

            # Select external model for Chat
            reg.select_model("chat", {"provider_id": ext["id"], "model": "llama-3.3-70b-versatile"}, google)
            # Select Google model for Dev
            reg.select_model("dev", {
                "provider_id": "google",
                "account_id": "acc1",
                "model": "gemini-2.5-pro",
                "thinking_level": "high",
            }, google)

            chat_sel = reg.resolve_selection("chat", google)
            dev_sel = reg.resolve_selection("dev", google)
            self.assertEqual(chat_sel["provider_id"], ext["id"])
            self.assertEqual(chat_sel["model"], "llama-3.3-70b-versatile")
            self.assertEqual(dev_sel["provider_id"], "google")
            self.assertEqual(dev_sel["model"], "gemini-2.5-pro")
            self.assertEqual(dev_sel["thinking_level"], "high")

            # Changing Chat again does not touch Dev
            reg.select_model("chat", {"provider_id": ext["id"], "model": "mixtral-8x7b"}, google)
            self.assertEqual(reg.resolve_selection("chat", google)["model"], "mixtral-8x7b")
            self.assertEqual(reg.resolve_selection("dev", google)["model"], "gemini-2.5-pro")

    def test_normalize_and_parse_models(self):
        self.assertEqual(normalize_base_url("https://api.openai.com"), "https://api.openai.com/v1")
        self.assertEqual(normalize_base_url("https://openrouter.ai/api/v1/chat/completions"), "https://openrouter.ai/api/v1")
        models = parse_models_payload({
            "data": [
                {"id": "openai/gpt-4o", "name": "GPT-4o"},
                {"id": "deepseek/deepseek-r1:free", "name": "DeepSeek R1"},
                {"id": "meta/llama-3:free", "pricing": {"prompt": "0", "completion": "0"}},
            ]
        })
        self.assertEqual(len(models), 3)
        self.assertTrue(models[0]["is_free"])
        self.assertTrue(models[1]["is_free"])
        self.assertFalse(models[2]["is_free"])

    def test_sse_streaming_text_and_tool_calls(self):
        chunks = [
            b'data: {"choices":[{"delta":{"content":"Oi "}}]}\n',
            b'data: {"choices":[{"delta":{"content":"papai!"}}]}\n',
            b'data: [DONE]\n',
        ]
        emitted = []
        out = parse_sse_stream(chunks, emitted.append, lambda: False)
        self.assertEqual("".join(emitted), "Oi papai!")
        self.assertEqual(out[0]["content"][0]["text"], "Oi papai!")

        tool_chunks = [
            b'data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_","arguments":"{\\"path\\":"}}]}}]}\n',
            b'data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"file","arguments":"\\"a.py\\"}"}}]}}]}\n',
            b'data: [DONE]\n',
        ]
        tool_out = parse_sse_stream(tool_chunks, lambda _: None, lambda: False)
        self.assertEqual(len(tool_out), 1)
        self.assertEqual(tool_out[0]["type"], "function_call")
        self.assertEqual(tool_out[0]["call_id"], "call_1")
        self.assertEqual(tool_out[0]["name"], "read_file")
        self.assertEqual(tool_out[0]["arguments"], '{"path":"a.py"}')

    def test_openai_messages_and_unsupported_tools_error(self):
        msgs = openai_messages([
            {"role": "user", "content": "Leia a.py"},
            {"type": "function_call", "call_id": "c1", "name": "read_file", "arguments": '{"path":"a.py"}'},
            {"type": "function_call_output", "call_id": "c1", "output": '{"text":"ok"}'},
        ], "System prompt")
        self.assertEqual(msgs[0]["role"], "system")
        self.assertEqual(msgs[2]["role"], "assistant")
        self.assertEqual(msgs[2]["tool_calls"][0]["id"], "c1")
        self.assertEqual(msgs[3]["role"], "tool")

        with tempfile.TemporaryDirectory() as tmp:
            reg = ExternalProviders(tmp)
            ext = reg.save_provider({
                "name": "NoTools",
                "base_url": "https://example.com/v1",
                "api_key": "sk-test-12345678",
            })["provider"]
            provider = OpenAICompatProvider(reg)
            err_body = io.BytesIO(b'{"error":{"message":"Tool calling is not supported by this model"}}')
            http_err = HTTPError("https://example.com/v1/chat/completions", 400, "Bad Request", {}, err_body)
            with patch("openai_compat_provider.OPENAI_HTTP.open", side_effect=http_err):
                with self.assertRaises(ProviderError) as ctx:
                    provider.turn_selected(
                        {"provider_id": ext["id"], "model": "basic-chat"},
                        [{"role": "user", "content": "oi"}],
                        [{"name": "read_file", "description": "read", "parameters": {"type": "object"}}],
                        "sys",
                        lambda _: None,
                        lambda: False,
                    )
            self.assertIn("tool calling", str(ctx.exception).lower())


if __name__ == "__main__":
    unittest.main()
