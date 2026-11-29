"""Tests for models.dev catalog sync, lookup, cost estimation, and bridge routes."""

import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

TESTS_DIR = Path(__file__).resolve().parent
BRIDGE_DIR = TESTS_DIR.parent
for _d in (str(TESTS_DIR), str(BRIDGE_DIR)):
    if _d not in sys.path:
        sys.path.insert(0, _d)

from external_providers import ExternalProviders
from ide_test_fixture import Fixture
from local_engine import LocalEngine
from models_dev import ModelsDevCatalog, compact_catalog, estimate_cost_usd
from token_usage import resolve_context_limit_info


SAMPLE_API = {
    "deepseek": {
        "name": "DeepSeek",
        "api": "https://api.deepseek.com",
        "doc": "https://api-docs.deepseek.com",
        "env": ["DEEPSEEK_API_KEY"],
        "models": {
            "deepseek-v4-flash": {
                "name": "DeepSeek V4 Flash",
                "reasoning": True,
                "tool_call": True,
                "attachment": True,
                "limit": {"context": 1048576, "output": 393216},
                "cost": {"input": 0.15, "output": 0.6, "cache_read": 0.003, "reasoning": 0.6},
            }
        },
    },
    "anthropic": {
        "name": "Anthropic",
        "doc": "https://docs.anthropic.com",
        "env": ["ANTHROPIC_API_KEY"],
        "models": {
            "claude-opus-4-7": {
                "name": "Claude Opus 4.7",
                "reasoning": True,
                "tool_call": True,
                "attachment": True,
                "limit": {"context": 1000000, "output": 128000},
                "cost": {"input": 5.0, "output": 25.0, "cache_read": 0.5},
            }
        },
    },
    "openrouter": {
        "name": "OpenRouter",
        "api": "https://openrouter.ai/api/v1",
        "doc": "https://openrouter.ai/models",
        "env": ["OPENROUTER_API_KEY"],
        "models": {
            "acme/mega-2m": {
                "name": "Acme Mega 2M",
                "reasoning": True,
                "tool_call": True,
                "limit": {"context": 2000000, "output": 65536},
                "cost": {"input": 1.0, "output": 4.0},
            }
        },
    },
    "databricks": {
        "name": "Databricks",
        "api": "https://${DATABRICKS_HOST}/ai-gateway/mlflow/v1",
        "models": {},
    },
}


class _DummyProvider:
    model = "acme/mega-2m"

    def turn(self, history, tools, instructions, emit, cancelled):
        emit("ok")
        return [{"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "ok"}]}]


class ModelsDevTests(unittest.TestCase):
    def test_sync_disk_cache_lookup_and_cost(self):
        with tempfile.TemporaryDirectory() as tmp:
            cat = ModelsDevCatalog(tmp, fetcher=lambda: SAMPLE_API)
            self.assertFalse(cat.status()["ready"])
            st = cat.sync(force=True)
            self.assertTrue(st["ready"])
            self.assertEqual(st["provider_count"], 4)
            self.assertEqual(st["model_count"], 3)

            # Reload from disk without calling fetcher
            cat2 = ModelsDevCatalog(tmp, fetcher=lambda: (_ for _ in ()).throw(AssertionError("should not fetch")))
            self.assertTrue(cat2.status()["ready"])

            # Match by base_url
            ds = cat2.lookup_model("deepseek-v4-flash", base_url="https://api.deepseek.com/v1")
            self.assertIsNotNone(ds)
            self.assertEqual(ds["context_limit"], 1_048_576)
            self.assertEqual(ds["output_limit"], 393_216)
            self.assertTrue(ds["reasoning"])

            # Match by lab prefix
            cl = cat2.lookup_model("anthropic/claude-opus-4-7")
            self.assertIsNotNone(cl)
            self.assertEqual(cl["context_limit"], 1_000_000)

            # Cost estimation (uncached input + cached + output + reasoning)
            cost = estimate_cost_usd(
                {"input": 1_000_000, "cached": 500_000, "output": 100_000, "thinking": 50_000},
                ds,
            )
            # 500k * 0.15 + 500k * 0.003 + 100k * 0.6 + 50k * 0.6 = 0.075 + 0.0015 + 0.06 + 0.03 = 0.1665
            self.assertAlmostEqual(cost, 0.1665, places=6)

            # Template URLs like ${DATABRICKS_HOST} are filtered when only_with_api=True
            providers = cat2.list_providers(only_with_api=True)
            pids = [p["id"] for p in providers]
            self.assertIn("openrouter", pids)
            self.assertIn("deepseek", pids)
            self.assertNotIn("databricks", pids)

    def test_priority_and_external_provider_enrichment(self):
        with tempfile.TemporaryDirectory() as tmp:
            cat = ModelsDevCatalog(tmp, fetcher=lambda: SAMPLE_API)
            cat.sync(force=True)
            reg = ExternalProviders(tmp, models_dev=cat)
            ext = reg.save_provider({
                "name": "OpenRouter",
                "base_url": "https://openrouter.ai/api/v1",
                "api_key": "sk-or-12345678",
            })["provider"]

            with patch("external_providers.fetch_models", return_value=[
                {"id": "acme/mega-2m", "name": "Acme Mega 2M", "is_free": False},
            ]):
                fetched = reg.fetch_models_for({"provider_id": ext["id"]})
            self.assertEqual(fetched["models"][0]["context_length"], 2_000_000)
            self.assertEqual(fetched["models"][0]["output_limit"], 65_536)
            self.assertTrue(fetched["models"][0]["reasoning"])

            # Direct lookup via models_dev when /models had no metadata
            limit, source = resolve_context_limit_info(
                "deepseek-v4-flash",
                external_providers=reg,
                selected={"provider_id": ext["id"]},
                models_dev=cat,
            )
            self.assertEqual((limit, source), (1_048_576, "models_dev"))

            # Manual override still wins over models_dev
            reg.set_context_override(ext["id"], "deepseek-v4-flash", "512k")
            limit2, source2 = resolve_context_limit_info(
                "deepseek-v4-flash",
                external_providers=reg,
                selected={"provider_id": ext["id"]},
                models_dev=cat,
            )
            self.assertEqual((limit2, source2), (512_000, "manual"))

    def test_bridge_routes_and_usage_enrichment(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = Fixture(root, engine_factory=lambda store, ws: LocalEngine(store, ws, _DummyProvider()))
            self.addCleanup(fixture.close)
            fixture.bridge.models_dev._fetcher = lambda: SAMPLE_API

            sync_res = fixture.post("models_dev.sync", {"force": True})
            self.assertTrue(sync_res["ready"])
            self.assertEqual(sync_res["model_count"], 3)

            prov_res = fixture.post("models_dev.providers", {"query": "openrouter"})
            self.assertEqual(len(prov_res["providers"]), 1)
            self.assertEqual(prov_res["providers"][0]["api"], "https://openrouter.ai/api/v1")

            lookup_res = fixture.post("models_dev.lookup", {"model": "acme/mega-2m"})
            self.assertEqual(lookup_res["model"]["context_limit"], 2_000_000)

            usage = fixture.post("chat.usage", {})
            self.assertEqual(usage["context_limit"], 2_000_000)
            self.assertEqual(usage["context_limit_source"], "models_dev")
            self.assertEqual(usage["model_meta"]["output_limit"], 65_536)


if __name__ == "__main__":
    unittest.main()
