"""Persistent registry for external OpenAI-compatible providers and independent Chat/Dev selections."""

import json
from pathlib import Path
import threading
import time
import uuid

from codex_accounts import BASE as CODEX_BASE, CodexAccounts
from codex_provider import CodexProvider
from local_services import BridgeError, atomic_private_write
from provider_errors import ProviderError
from openai_compat_provider import fetch_model_reasoning, fetch_models, normalize_base_url
from token_usage import parse_context_limit_input


SCOPES = ("chat", "dev")


def mask_api_key(key):
    if not isinstance(key, str) or not key:
        return ""
    if len(key) <= 8:
        return "•" * len(key)
    return f"{key[:4]}••••{key[-4:]}"


class ExternalProviders:
    def __init__(self, state_dir, *, models_dev=None):
        self.path = Path(state_dir) / "external_providers.json"
        self.models_dev = models_dev
        self.codex = CodexAccounts(state_dir)
        self.codex_provider = CodexProvider(self.codex)
        self._lock = threading.RLock()
        self._data = self._load()

    def _default_data(self):
        return {
            "providers": {},
            "favorites": [],
            "context_overrides": {},
            "selections": {
                "chat": None,
                "dev": None,
            },
        }

    def _load(self):
        if not self.path.exists():
            return self._default_data()
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
            if not isinstance(raw, dict):
                return self._default_data()
            data = self._default_data()
            if isinstance(raw.get("providers"), dict):
                data["providers"] = raw["providers"]
            if isinstance(raw.get("favorites"), list):
                data["favorites"] = raw["favorites"]
            if isinstance(raw.get("context_overrides"), dict):
                for k, v in raw["context_overrides"].items():
                    if isinstance(k, str) and k.strip() and isinstance(v, int) and not isinstance(v, bool) and v > 0:
                        data["context_overrides"][k.strip()] = v
            if isinstance(raw.get("selections"), dict):
                for scope in SCOPES:
                    sel = raw["selections"].get(scope)
                    if isinstance(sel, dict):
                        data["selections"][scope] = sel
            return data
        except (OSError, ValueError):
            return self._default_data()

    def _save(self):
        atomic_private_write(self.path, json.dumps(self._data, ensure_ascii=False, indent=2) + "\n", overwrite=True)

    @staticmethod
    def is_codex(provider_id):
        return isinstance(provider_id, str) and provider_id.startswith("codex_")

    def _codex_record(self, account):
        return {"id": account["id"], "name": "Codex",
                "base_url": CODEX_BASE + "/codex", "models_cache": account["models"],
                "updated_at": account["catalog_at"]}

    def get_raw(self, provider_id):
        if self.is_codex(provider_id):
            try:
                return self._codex_record(self.codex.get(provider_id))
            except BridgeError:
                return None
        with self._lock:
            item = self._data["providers"].get(provider_id)
            return dict(item) if item else None

    def _enrich_models(self, models, *, base_url="", provider_name=""):
        if not models:
            return []
        md = self.models_dev
        enriched = []
        for entry in models:
            if not isinstance(entry, dict):
                continue
            item = dict(entry)
            if md is not None and hasattr(md, "lookup_model"):
                meta = md.lookup_model(
                    item.get("id"),
                    base_url=base_url,
                    provider_name=provider_name,
                )
                if meta:
                    if not item.get("context_length") and meta.get("context_limit"):
                        item["context_length"] = meta["context_limit"]
                    if meta.get("output_limit") and not item.get("output_limit"):
                        item["output_limit"] = meta["output_limit"]
                    if "reasoning" not in item and meta.get("reasoning"):
                        item["reasoning"] = True
                    if "tool_call" not in item and meta.get("tool_call"):
                        item["tool_call"] = True
                    if meta.get("cost") and "cost" not in item:
                        item["cost"] = meta["cost"]
            enriched.append(item)
        return enriched

    def _public_provider(self, item):
        models = self._enrich_models(
            item.get("models_cache") or [],
            base_url=item.get("base_url") or "",
            provider_name=item.get("name") or "",
        )
        return {
            "id": item["id"],
            "kind": "codex" if self.is_codex(item["id"]) else "external",
            "name": item["name"],
            "base_url": item["base_url"],
            "api_key_masked": mask_api_key(item.get("api_key", "")),
            "has_api_key": bool(item.get("api_key")),
            "headers": dict(item.get("headers") or {}),
            "context_length": item.get("context_length"),
            "models": list(models),
            "model_count": len(models),
            "status": item.get("status") or ("ready" if models else "untested"),
            "last_error": item.get("last_error") or "",
            "updated_at": item.get("updated_at") or 0,
        }

    def list_all(self, google=None):
        with self._lock:
            externals = [self._public_provider(p) for p in self._data["providers"].values()]
            externals.sort(key=lambda p: p["name"].casefold())
            selections = {
                scope: dict(self._data["selections"][scope]) if self._data["selections"][scope] else None
                for scope in SCOPES
            }
            favorites = list(self._data["favorites"])

        codex = self.codex.status()
        externals.extend(self._public_provider(self._codex_record(account)) for account in codex["accounts"])
        for scope in SCOPES:
            selection = selections[scope]
            if selection and self.is_codex(selection.get("provider_id")):
                cfg = self.get_raw(selection["provider_id"])
                models = (cfg or {}).get("models_cache") or []
                if cfg is None:
                    selections[scope] = None
                elif not any(model["id"] == selection.get("model") for model in models):
                    selections[scope] = self._codex_selection(cfg, models[0]["id"], None) if models else None
                else:
                    selections[scope] = {**selection, "provider_name": cfg["name"]}
        google_info = None
        if google is not None:
            try:
                g_status = google.status()
                google_info = {
                    "id": "google",
                    "name": "Google",
                    "connected": bool(g_status.get("accounts")),
                    "accounts": g_status.get("accounts", []),
                    "active_account": g_status.get("active_account"),
                    "active_model": g_status.get("active_model"),
                    "thinking_level": g_status.get("thinking_level"),
                    "failover": g_status.get("failover"),
                }
                for scope in SCOPES:
                    saved = selections[scope]
                    if saved and saved.get("provider_id") == "google" and "accounts" in g_status:
                        account = next((item for item in g_status["accounts"]
                                        if item["id"] == saved.get("account_id")), None)
                        if not account or not account.get("model"):
                            selections[scope] = None
                        else:
                            chosen = next((item for item in account["models"] if item["id"] == saved["model"]), None)
                            if chosen is None:
                                selections[scope] = {**saved, "model": account["model"], "thinking_level": None}
                            elif saved.get("thinking_level") not in chosen.get("thinking_levels", []):
                                selections[scope] = {**saved, "thinking_level": None}
                    if selections[scope] is None and g_status.get("active_model"):
                        selections[scope] = {
                            "provider_id": "google",
                            "account_id": g_status.get("active_account"),
                            "model": g_status.get("active_model"),
                            "thinking_level": g_status.get("thinking_level"),
                        }
            except Exception:
                google_info = {"id": "google", "name": "Google", "connected": False, "accounts": []}

        for scope in SCOPES:
            if selections[scope] is None:
                account = next((item for item in codex["accounts"] if item["models"]), None)
                if account:
                    selections[scope] = self._codex_selection(
                        self._codex_record(account), account["models"][0]["id"], None)
        return {
            "codex": codex,
            "google": google_info,
            "providers": externals,
            "selections": selections,
            "favorites": favorites,
        }

    def save_provider(self, payload):
        name = str(payload.get("name") or "").strip()
        if not name or len(name) > 80:
            raise ValueError("Enter a name of up to 80 characters for the provider.")
        try:
            base_url = normalize_base_url(payload.get("base_url"))
        except ProviderError as exc:
            raise ValueError(str(exc)) from exc

        provider_id = str(payload.get("id") or "").strip()
        if self.is_codex(provider_id):
            raise ValueError("Manage Codex from account settings.")
        api_key = payload.get("api_key")
        headers = payload.get("headers")
        if headers is not None and not isinstance(headers, dict):
            raise ValueError("Optional headers must be a key/value JSON object.")
        clean_headers = {}
        if isinstance(headers, dict):
            for k, v in headers.items():
                if isinstance(k, str) and k.strip() and isinstance(v, str):
                    clean_headers[k.strip()[:80]] = v[:500]

        with self._lock:
            existing = self._data["providers"].get(provider_id) if provider_id else None
            if not provider_id:
                provider_id = "ext_" + uuid.uuid4().hex[:12]
            if "context_length" in payload:
                context_length = parse_context_limit_input(payload.get("context_length"))
            elif existing:
                context_length = existing.get("context_length")
            else:
                context_length = None

            if existing:
                final_key = api_key.strip() if isinstance(api_key, str) and api_key.strip() else existing.get("api_key", "")
                connection_changed = (base_url != existing["base_url"] or final_key != existing.get("api_key", "")
                                      or clean_headers != existing.get("headers", {}))
                models_cache = [] if connection_changed else existing.get("models_cache", [])
                status = "untested" if connection_changed else existing.get("status", "untested")
                last_error = "" if connection_changed else existing.get("last_error", "")
            else:
                final_key = api_key.strip() if isinstance(api_key, str) else ""
                models_cache = payload.get("models") if isinstance(payload.get("models"), list) else []
                status = "ready" if models_cache else "untested"
                last_error = ""

            if not final_key:
                raise ValueError("Enter the provider's API Key.")

            record = {
                "id": provider_id,
                "name": name,
                "base_url": base_url,
                "api_key": final_key,
                "headers": clean_headers,
                "context_length": context_length,
                "models_cache": models_cache,
                "status": status,
                "last_error": last_error,
                "updated_at": int(time.time()),
            }
            self._data["providers"][provider_id] = record
            self._save()
            return {"provider": self._public_provider(record)}

    def delete_provider(self, provider_id):
        pid = str(provider_id or "").strip()
        if not pid:
            raise ValueError("Enter the provider ID.")
        with self._lock:
            if pid not in self._data["providers"]:
                raise KeyError("Provider not found.")
            del self._data["providers"][pid]
            for scope in SCOPES:
                sel = self._data["selections"].get(scope)
                if sel and sel.get("provider_id") == pid:
                    self._data["selections"][scope] = None
            self._data["favorites"] = [f for f in self._data["favorites"] if f.get("provider_id") != pid]
            self._save()
            return {"deleted": pid}

    def fetch_models_for(self, payload):
        pid = str(payload.get("provider_id") or "").strip()
        if self.is_codex(pid):
            account = self.codex.load(pid, force=payload.get("force", True))
            provider = self._public_provider(self._codex_record(account))
            return {"models": provider["models"], "count": provider["model_count"], "provider": provider}
        with self._lock:
            existing = self._data["providers"].get(pid) if pid else None

        base_url = payload.get("base_url") or (existing["base_url"] if existing else "")
        api_key = payload.get("api_key")
        if not (isinstance(api_key, str) and api_key.strip()) and existing:
            api_key = existing.get("api_key", "")
        headers = payload.get("headers") if isinstance(payload.get("headers"), dict) else (existing.get("headers") if existing else None)

        try:
            models = fetch_models(base_url, api_key, headers)
        except ProviderError as exc:
            if existing:
                with self._lock:
                    existing["status"] = "error"
                    existing["last_error"] = str(exc)
                    existing["updated_at"] = int(time.time())
                    self._save()
            raise BridgeError(400, "provider_fetch_failed", str(exc)) from exc

        models = self._enrich_models(
            models,
            base_url=base_url,
            provider_name=existing.get("name", "") if existing else "",
        )
        if existing:
            with self._lock:
                old_models = {item["id"]: item for item in existing.get("models_cache", [])
                              if isinstance(item, dict) and "id" in item}
                for model in models:
                    previous = old_models.get(model["id"], {})
                    if (not model.get("thinking_levels") and model.get("reasoning") is not False
                            and previous.get("thinking_levels")):
                        model.setdefault("reasoning", True)
                        model["thinking_levels"] = previous["thinking_levels"]
                        if previous.get("reasoning_parameter") == "reasoning":
                            model["reasoning_parameter"] = "reasoning"
                existing["models_cache"] = models
                existing["status"] = "ready"
                existing["last_error"] = ""
                existing["updated_at"] = int(time.time())
                self._save()
                pub = self._public_provider(existing)
        else:
            pub = None

        return {"models": models, "count": len(models), "provider": pub}

    def detect_reasoning(self, provider_id, model):
        config = self.get_raw(provider_id)
        entry = next((item for item in (config or {}).get("models_cache") or [] if item["id"] == model), None)
        if entry is None:
            raise BridgeError(404, "provider_model_missing", "Refresh the model catalog for this provider.")
        if entry.get("thinking_levels") or self.is_codex(provider_id):
            return {"model": model, "thinking_levels": entry.get("thinking_levels", [])}
        try:
            detected = fetch_model_reasoning(config, model)
        except ProviderError as error:
            raise BridgeError(502, "provider_reasoning_lookup", str(error)) from error
        if detected.get("thinking_levels"):
            with self._lock:
                current = self._data["providers"].get(provider_id)
                if current != config:
                    raise BridgeError(409, "provider_changed", "The provider changed. Refresh its model catalog.")
                for item in current["models_cache"]:
                    if item["id"] == model:
                        item.update(detected)
                        break
                self._save()
        return {"model": model, "thinking_levels": detected.get("thinking_levels", [])}

    @staticmethod
    def _codex_selection(config, model, thinking):
        return {"provider_id": config["id"], "provider_name": config["name"],
                "model": model, "thinking_level": thinking or None}

    def select_model(self, scope, payload, google=None):
        if scope not in SCOPES:
            raise ValueError("Invalid scope. Use 'chat' or 'dev'.")
        provider_id = str(payload.get("provider_id") or "").strip()
        model = str(payload.get("model") or "").strip()
        if not provider_id or not model:
            raise ValueError("Enter provider_id and model.")

        if provider_id == "google":
            if google is None:
                raise BridgeError(503, "google_unavailable", "Google connection unavailable.")
            account_id = str(payload.get("account_id") or "").strip()
            if not account_id:
                account_id = google.status().get("active_account") or ""
            if not account_id:
                raise BridgeError(400, "google_account_required", "Connect a Google account first.")
            thinking = payload.get("thinking_level") or ""
            google.select(account_id, model, thinking)
            selection = {
                "provider_id": "google",
                "account_id": account_id,
                "model": model,
                "thinking_level": thinking or None,
            }
        elif self.is_codex(provider_id):
            account = self.codex.load(provider_id)
            entry = next((item for item in account["models"] if item["id"] == model), None)
            if entry is None:
                raise BridgeError(400, "codex_model_invalid", "Choose a model available to this Codex account.")
            thinking = payload.get("thinking_level")
            if thinking and thinking not in entry.get("thinking_levels", []):
                raise BridgeError(400, "codex_reasoning_invalid", "This reasoning level is unavailable for the selected model.")
            selection = self._codex_selection(self._codex_record(account), model, thinking)
        else:
            with self._lock:
                cfg = self._data["providers"].get(provider_id)
                if not cfg:
                    raise KeyError("External provider not found.")
                provider_name = cfg["name"]
                entry = next((item for item in cfg.get("models_cache") or [] if item.get("id") == model), {})
            thinking = payload.get("thinking_level")
            if thinking and thinking not in entry.get("thinking_levels", []):
                raise BridgeError(400, "provider_reasoning_invalid",
                                  "This reasoning level is unavailable for the selected model.")
            selection = {
                "provider_id": provider_id,
                "provider_name": provider_name,
                "model": model,
                "thinking_level": thinking or None,
            }

        with self._lock:
            self._data["selections"][scope] = selection
            self._save()
        return {"scope": scope, "selection": selection}

    def toggle_favorite(self, provider_id, model_id):
        pid = str(provider_id or "").strip()
        mid = str(model_id or "").strip()
        if not pid or not mid:
            raise ValueError("Enter provider_id and model_id.")
        with self._lock:
            favs = self._data["favorites"]
            entry = {"provider_id": pid, "model_id": mid}
            if entry in favs:
                favs.remove(entry)
                active = False
            else:
                favs.append(entry)
                active = True
            self._save()
            return {"favorite": active, "favorites": list(favs)}

    def resolve_selection(self, scope, google=None):
        if scope not in SCOPES:
            scope = "chat"
        selection = self.list_all(google)["selections"][scope]
        if selection and self.is_codex(selection.get("provider_id")):
            account = self.codex.load(selection["provider_id"])
            entry = next((item for item in account["models"] if item["id"] == selection["model"]), None)
            if not entry:
                raise BridgeError(409, "codex_model_changed", "The catalog changed. Choose an available Codex model.")
            if selection.get("thinking_level") not in entry.get("thinking_levels", []):
                return {**selection, "thinking_level": None}
            return selection
        if selection and selection.get("provider_id") == "google" and google is not None:
            row = google.get(selection["account_id"])
            return {**selection, "project": row["project"]}
        if selection:
            config = self.get_raw(selection.get("provider_id"))
            if config:
                model = next((item for item in config.get("models_cache") or []
                              if item.get("id") == selection["model"]), {})
                level = selection.get("thinking_level")
                return {**selection, "provider_name": config["name"],
                        "thinking_level": level if level in model.get("thinking_levels", []) else None}
        if google is not None:
            return {"provider_id": "google", **google.selection()}
        return None

    def get_context_override(self, provider_id, model_id):
        mid = str(model_id or "").strip()
        pid = str(provider_id or "").strip()
        if not mid:
            return None
        with self._lock:
            overrides = self._data.get("context_overrides") or {}
            if pid:
                val = overrides.get(f"{pid}:{mid}")
                if isinstance(val, int) and val > 0:
                    return val
            val = overrides.get(mid)
            return val if isinstance(val, int) and val > 0 else None

    def set_context_override(self, provider_id, model_id, raw_limit):
        mid = str(model_id or "").strip()
        pid = str(provider_id or "").strip()
        if not mid:
            raise ValueError("Enter the model to adjust the context limit.")
        limit = parse_context_limit_input(raw_limit)
        key = f"{pid}:{mid}" if pid else mid
        with self._lock:
            overrides = self._data.setdefault("context_overrides", {})
            if limit is None:
                overrides.pop(key, None)
                if pid:
                    overrides.pop(mid, None)
            else:
                overrides[key] = limit
            self._save()
        return limit
