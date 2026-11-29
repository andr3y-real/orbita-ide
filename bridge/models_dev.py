"""Client, compact disk cache, and lookup index for the open-source models.dev catalog."""

import gzip
import json
from pathlib import Path
import re
import ssl
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPHandler, HTTPSHandler, OpenerDirector, Request

from local_services import BridgeError, atomic_private_write


MODELS_DEV_API_URL = "https://models.dev/api.json"
DEFAULT_TTL_SECONDS = 7 * 24 * 3600
MAX_API_BYTES = 24 * 1024 * 1024

MODELS_DEV_HTTP = OpenerDirector()
MODELS_DEV_HTTP.add_handler(HTTPHandler())
MODELS_DEV_HTTP.add_handler(HTTPSHandler(context=ssl.create_default_context()))

POPULAR_PROVIDER_ORDER = (
    "openrouter",
    "deepseek",
    "groq",
    "togetherai",
    "fireworks-ai",
    "xai",
    "mistral",
    "cerebras",
    "perplexity",
    "nvidia",
    "siliconflow",
    "moonshotai",
    "zhipuai",
    "huggingface",
    "deepinfra",
    "novita-ai",
    "nebius",
    "baseten",
    "chutes",
    "ollama-cloud",
)

CANONICAL_LOOKUP_ORDER = (
    "google",
    "openai",
    "anthropic",
    "deepseek",
    "xai",
    "mistral",
    "openrouter",
    "groq",
    "togetherai",
    "fireworks-ai",
    "alibaba",
    "zhipuai",
    "moonshotai",
)

KNOWN_OPENAI_COMPAT_URLS = {
    "openai": "https://api.openai.com/v1",
    "groq": "https://api.groq.com/openai/v1",
    "xai": "https://api.x.ai/v1",
    "mistral": "https://api.mistral.ai/v1",
    "togetherai": "https://api.together.xyz/v1",
    "cerebras": "https://api.cerebras.ai/v1",
    "perplexity": "https://api.perplexity.ai",
    "google": "https://generativelanguage.googleapis.com/v1beta/openai",
}

_POPULAR_RANK = {pid: idx for idx, pid in enumerate(POPULAR_PROVIDER_ORDER)}
_CANONICAL_RANK = {pid: idx for idx, pid in enumerate(CANONICAL_LOOKUP_ORDER)}
_TEMPLATE_VAR_RE = re.compile(r"\$\{[^}]+\}")


def _safe_int(value, default=0):
    if isinstance(value, bool) or value is None:
        return default
    try:
        parsed = int(value)
        return parsed if parsed >= 0 else default
    except (TypeError, ValueError):
        return default


def _safe_float(value):
    if isinstance(value, bool) or value is None:
        return None
    try:
        parsed = float(value)
        return parsed if parsed >= 0 else None
    except (TypeError, ValueError):
        return None


def _compact_model(mid, raw):
    if not isinstance(raw, dict):
        return None
    limit_raw = raw.get("limit") if isinstance(raw.get("limit"), dict) else {}
    ctx = _safe_int(limit_raw.get("context"))
    inp = _safe_int(limit_raw.get("input"))
    out = _safe_int(limit_raw.get("output"))
    limit = {}
    if ctx > 0:
        limit["context"] = ctx
    if inp > 0:
        limit["input"] = inp
    if out > 0:
        limit["output"] = out

    cost_raw = raw.get("cost") if isinstance(raw.get("cost"), dict) else {}
    cost = {}
    for key in ("input", "output", "cache_read", "cache_write", "reasoning"):
        val = _safe_float(cost_raw.get(key))
        if val is not None:
            cost[key] = val

    entry = {
        "name": str(raw.get("name") or mid).strip()[:160],
        "limit": limit,
        "reasoning": bool(raw.get("reasoning")),
        "tool_call": bool(raw.get("tool_call")),
        "attachment": bool(raw.get("attachment")),
    }
    if cost:
        entry["cost"] = cost
    canonical = raw.get("canonical_model_id")
    if isinstance(canonical, str) and canonical.strip():
        entry["canonical_model_id"] = canonical.strip()
    status = raw.get("status")
    if isinstance(status, str) and status.strip():
        entry["status"] = status.strip()
    return entry


def compact_catalog(raw_catalog, *, synced_at=None):
    """Reduce raw models.dev/api.json into a fast, compact local index."""
    if not isinstance(raw_catalog, dict):
        raise ValueError("Catálogo models.dev inválido.")
    providers = {}
    total_models = 0
    for pid, pdata in raw_catalog.items():
        if not isinstance(pid, str) or not pid.strip() or not isinstance(pdata, dict):
            continue
        pid = pid.strip()
        raw_models = pdata.get("models")
        models = {}
        if isinstance(raw_models, dict):
            for mid, mdata in raw_models.items():
                if not isinstance(mid, str) or not mid.strip():
                    continue
                compacted = _compact_model(mid.strip(), mdata)
                if compacted is not None:
                    models[mid.strip()] = compacted
        total_models += len(models)
        api_url = str(pdata.get("api") or KNOWN_OPENAI_COMPAT_URLS.get(pid) or "").strip()
        providers[pid] = {
            "id": pid,
            "name": str(pdata.get("name") or pid).strip()[:120],
            "api": api_url,
            "doc": str(pdata.get("doc") or "").strip(),
            "npm": str(pdata.get("npm") or "").strip(),
            "env": [str(e) for e in (pdata.get("env") or []) if isinstance(e, str)][:6],
            "models": models,
        }
    return {
        "version": 1,
        "source": MODELS_DEV_API_URL,
        "synced_at": int(synced_at if synced_at is not None else time.time()),
        "provider_count": len(providers),
        "model_count": total_models,
        "providers": providers,
    }


def fetch_models_dev_api(*, url=MODELS_DEV_API_URL, timeout=25):
    req = Request(
        url,
        headers={
            "Accept": "application/json",
            "Accept-Encoding": "gzip",
            "User-Agent": "Orbita-IDE/1.0",
        },
        method="GET",
    )
    try:
        with MODELS_DEV_HTTP.open(req, timeout=timeout) as resp:
            raw = resp.read(MAX_API_BYTES)
            if len(raw) >= MAX_API_BYTES:
                raise BridgeError(502, "models_dev_too_large", "Resposta do models.dev excedeu o limite.")
            encoding = (resp.headers.get("Content-Encoding") or "").lower()
            if "gzip" in encoding or raw[:2] == b"\x1f\x8b":
                raw = gzip.decompress(raw)
    except HTTPError as exc:
        code = exc.code
        exc.close()
        raise BridgeError(502, "models_dev_http_error", f"models.dev respondeu HTTP {code}.") from exc
    except (URLError, TimeoutError, OSError, EOFError) as exc:
        raise BridgeError(502, "models_dev_unreachable", f"Não foi possível acessar models.dev: {exc}") from exc
    try:
        parsed = json.loads(raw.decode("utf-8", errors="replace"))
    except ValueError as exc:
        raise BridgeError(502, "models_dev_invalid_json", "models.dev retornou JSON inválido.") from exc
    if not isinstance(parsed, dict):
        raise BridgeError(502, "models_dev_invalid_json", "Formato inesperado do catálogo models.dev.")
    return parsed


def _normalize_host_key(url):
    if not isinstance(url, str) or not url.strip():
        return "", ""
    parts = urlsplit(url.strip().lower())
    return parts.netloc, parts.path.rstrip("/")


def _model_candidates(model_id):
    raw = str(model_id or "").strip()
    if not raw:
        return []
    seen = set()
    out = []

    def add(val):
        v = val.strip()
        if v and v not in seen:
            seen.add(v)
            out.append(v)

    add(raw)
    no_tag = raw.split(":", 1)[0] if ":" in raw else raw
    add(no_tag)
    if "@" in no_tag:
        add(no_tag.split("@", 1)[0])
    if "/" in raw:
        tail = raw.split("/", 1)[1]
        add(tail)
        if ":" in tail:
            add(tail.split(":", 1)[0])
    return out


def estimate_cost_usd(usage, model_meta):
    """Estimate USD cost for a usage dict using models.dev per-1M-token pricing."""
    if not isinstance(usage, dict) or not isinstance(model_meta, dict):
        return None
    cost = model_meta.get("cost")
    if not isinstance(cost, dict) or not cost:
        return None
    inp = _safe_int(usage.get("input"))
    out = _safe_int(usage.get("output"))
    cached = _safe_int(usage.get("cached"))
    thinking = _safe_int(usage.get("thinking"))

    p_in = _safe_float(cost.get("input")) or 0.0
    p_out = _safe_float(cost.get("output")) or 0.0
    p_cache = _safe_float(cost.get("cache_read"))
    if p_cache is None:
        p_cache = p_in
    p_reason = _safe_float(cost.get("reasoning"))

    uncached_in = max(0, inp - cached) if cached > 0 else inp
    total = (uncached_in * p_in + cached * p_cache + out * p_out) / 1_000_000.0
    if p_reason is not None and thinking > 0:
        total += (thinking * p_reason) / 1_000_000.0
    return round(total, 6)


class ModelsDevCatalog:
    def __init__(self, state_dir, *, ttl_seconds=DEFAULT_TTL_SECONDS, fetcher=fetch_models_dev_api):
        self.path = Path(state_dir) / "models_dev_cache.json"
        self.ttl_seconds = int(ttl_seconds)
        self._fetcher = fetcher
        self._lock = threading.RLock()
        self._syncing = False
        self._last_error = ""
        self._catalog = None
        self._host_index = {}
        self._name_index = {}
        self._global_models = {}
        self._load_from_disk()

    def _load_from_disk(self):
        if not self.path.exists():
            return
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            if isinstance(data, dict) and isinstance(data.get("providers"), dict):
                self._set_catalog(data)
        except (OSError, ValueError):
            pass

    def _set_catalog(self, catalog):
        providers = catalog.get("providers") or {}
        host_index = {}
        name_index = {}
        global_models = {}

        for pid, pdata in providers.items():
            if not isinstance(pdata, dict):
                continue
            pname = str(pdata.get("name") or pid).strip().lower()
            name_index[pid.lower()] = pid
            if pname:
                name_index.setdefault(pname, pid)
            api_url = str(pdata.get("api") or "").strip()
            if api_url and not _TEMPLATE_VAR_RE.search(api_url):
                host, path = _normalize_host_key(api_url)
                if host:
                    host_index[(host, path)] = pid
                    host_index.setdefault((host, ""), pid)

            models = pdata.get("models") or {}
            for mid in models:
                key = mid.lower()
                global_models.setdefault(key, []).append((pid, mid))
                if "/" in key:
                    tail = key.split("/", 1)[1]
                    global_models.setdefault(tail, []).append((pid, mid))

        def rank_pair(pair):
            pid, mid = pair
            return (_CANONICAL_RANK.get(pid, 999), 0 if "/" not in mid else 1, pid, mid)

        for pairs in global_models.values():
            pairs.sort(key=rank_pair)

        with self._lock:
            self._catalog = catalog
            self._host_index = host_index
            self._name_index = name_index
            self._global_models = global_models

    def is_stale(self):
        with self._lock:
            if not self._catalog:
                return True
            synced_at = _safe_int(self._catalog.get("synced_at"))
            return (time.time() - synced_at) >= self.ttl_seconds

    def status(self):
        with self._lock:
            cat = self._catalog
            return {
                "ready": bool(cat),
                "source": MODELS_DEV_API_URL,
                "synced_at": _safe_int(cat.get("synced_at")) if cat else 0,
                "provider_count": _safe_int(cat.get("provider_count")) if cat else 0,
                "model_count": _safe_int(cat.get("model_count")) if cat else 0,
                "stale": self.is_stale(),
                "syncing": self._syncing,
                "last_error": self._last_error,
            }

    def sync(self, *, force=False):
        with self._lock:
            if not force and self._catalog and not self.is_stale():
                return self.status()
            if self._syncing:
                return self.status()
            self._syncing = True
            self._last_error = ""
        try:
            raw = self._fetcher()
            compacted = compact_catalog(raw)
            atomic_private_write(
                self.path,
                json.dumps(compacted, ensure_ascii=False, separators=(",", ":")),
                overwrite=True,
            )
            self._set_catalog(compacted)
            return self.status()
        except Exception as exc:
            with self._lock:
                self._last_error = str(exc)
            raise
        finally:
            with self._lock:
                self._syncing = False

    def ensure_background_sync(self):
        if not self.is_stale():
            return False

        def _worker():
            try:
                self.sync(force=False)
            except Exception:
                pass

        threading.Thread(target=_worker, name="orbita-models-dev-sync", daemon=True).start()
        return True

    def _match_provider_id(self, *, provider_id=None, base_url=None, provider_name=None):
        with self._lock:
            if not self._catalog:
                return None
            providers = self._catalog["providers"]
            if provider_id:
                pid = str(provider_id).strip().lower()
                if pid in providers:
                    return pid
                if pid in self._name_index:
                    return self._name_index[pid]
            if base_url:
                host, path = _normalize_host_key(base_url)
                if (host, path) in self._host_index:
                    return self._host_index[(host, path)]
                if (host, "") in self._host_index:
                    return self._host_index[(host, "")]
            if provider_name:
                pname = str(provider_name).strip().lower()
                if pname in self._name_index:
                    return self._name_index[pname]
        return None

    def _format_match(self, pid, mid, pdata, mdata):
        limit = mdata.get("limit") or {}
        ctx = _safe_int(limit.get("context")) or _safe_int(limit.get("input"))
        return {
            "provider_id": pid,
            "provider_name": pdata.get("name") or pid,
            "model_id": mid,
            "name": mdata.get("name") or mid,
            "canonical_model_id": mdata.get("canonical_model_id") or "",
            "context_limit": ctx,
            "input_limit": _safe_int(limit.get("input")),
            "output_limit": _safe_int(limit.get("output")),
            "cost": dict(mdata.get("cost") or {}),
            "reasoning": bool(mdata.get("reasoning")),
            "tool_call": bool(mdata.get("tool_call")),
            "attachment": bool(mdata.get("attachment")),
            "status": mdata.get("status") or "",
        }

    def lookup_model(self, model_id, *, provider_id=None, base_url=None, provider_name=None):
        candidates = _model_candidates(model_id)
        if not candidates:
            return None
        with self._lock:
            if not self._catalog:
                return None
            providers = self._catalog["providers"]
            matched_pid = self._match_provider_id(
                provider_id=provider_id,
                base_url=base_url,
                provider_name=provider_name,
            )
            if matched_pid and matched_pid in providers:
                pdata = providers[matched_pid]
                pmodels = pdata.get("models") or {}
                lower_map = {k.lower(): k for k in pmodels}
                for cand in candidates:
                    if cand in pmodels:
                        return self._format_match(matched_pid, cand, pdata, pmodels[cand])
                    real_key = lower_map.get(cand.lower())
                    if real_key:
                        return self._format_match(matched_pid, real_key, pdata, pmodels[real_key])

            raw = str(model_id or "").strip()
            if "/" in raw:
                lab = raw.split("/", 1)[0].strip().lower()
                if lab in providers:
                    pdata = providers[lab]
                    pmodels = pdata.get("models") or {}
                    lower_map = {k.lower(): k for k in pmodels}
                    for cand in candidates:
                        real_key = lower_map.get(cand.lower())
                        if real_key:
                            return self._format_match(lab, real_key, pdata, pmodels[real_key])

            for cand in candidates:
                pairs = self._global_models.get(cand.lower())
                if pairs:
                    pid, mid = pairs[0]
                    pdata = providers.get(pid) or {}
                    mdata = (pdata.get("models") or {}).get(mid)
                    if mdata:
                        return self._format_match(pid, mid, pdata, mdata)
        return None

    def list_providers(self, *, query="", only_with_api=True, limit=120):
        q = str(query or "").strip().lower()
        with self._lock:
            if not self._catalog:
                return []
            items = []
            for pid, pdata in self._catalog["providers"].items():
                api_url = pdata.get("api") or ""
                has_template = bool(_TEMPLATE_VAR_RE.search(api_url))
                if only_with_api and (not api_url or has_template):
                    continue
                name = pdata.get("name") or pid
                if q and q not in pid.lower() and q not in name.lower() and q not in api_url.lower():
                    continue
                models = pdata.get("models") or {}
                sample = [m.get("name") or mid for mid, m in list(models.items())[:3]]
                items.append({
                    "id": pid,
                    "name": name,
                    "api": api_url,
                    "doc": pdata.get("doc") or "",
                    "env": list(pdata.get("env") or []),
                    "model_count": len(models),
                    "sample_models": sample,
                    "popular": pid in _POPULAR_RANK,
                })
            items.sort(key=lambda item: (
                _POPULAR_RANK.get(item["id"], 999),
                -item["model_count"],
                item["name"].casefold(),
            ))
            return items[:max(1, min(int(limit or 120), 400))]
