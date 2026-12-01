"""Token counting, provider usage normalization, context limits, and compaction helpers."""

import json
import re


DEFAULT_CONTEXT_LIMIT = 128_000
MIN_MANUAL_CONTEXT_LIMIT = 1024
MAX_MANUAL_CONTEXT_LIMIT = 100_000_000

KNOWN_CONTEXT_LIMITS = (
    ("gemini-2.5", 1_048_576),
    ("gemini-2.0", 1_048_576),
    ("gemini-1.5", 1_048_576),
    ("gemini-3", 1_048_576),
    ("gemini-4", 1_048_576),
    ("gpt-4.1", 1_047_576),
    ("claude-opus-4-6-1m", 1_000_000),
    ("claude-sonnet-4-6-1m", 1_000_000),
    ("claude-sonnet-4", 200_000),
    ("claude-opus-4", 200_000),
    ("claude-haiku-4", 200_000),
    ("claude-3", 200_000),
    ("claude-", 200_000),
    ("o3", 200_000),
    ("o4-mini", 200_000),
    ("o1", 200_000),
    ("gpt-5", 400_000),
    ("gpt-4o", 128_000),
    ("gpt-4-turbo", 128_000),
    ("grok-4", 256_000),
    ("grok-3", 131_072),
    ("kimi", 128_000),
    ("glm-4", 128_000),
    ("command-a", 256_000),
    ("deepseek", 128_000),
    ("qwen3", 131_072),
    ("qwen2.5", 128_000),
    ("qwen", 128_000),
    ("llama-4", 128_000),
    ("llama-3.3", 128_000),
    ("llama-3.1", 128_000),
    ("mistral", 128_000),
)

_CONTEXT_FIELD_KEYS = (
    "context_length",
    "contextLength",
    "context_window",
    "contextWindow",
    "max_context_length",
    "maxContextLength",
    "max_model_len",
    "maxModelLen",
    "input_token_limit",
    "inputTokenLimit",
    "max_input_tokens",
    "maxInputTokens",
    "n_ctx",
    "context_size",
    "contextSize",
    "max_position_embeddings",
)

_LIMIT_INPUT_RE = re.compile(r"^(\d+(?:[.,]\d+)?)\s*([km])?$", re.IGNORECASE)


def _safe_int(value, default=0):
    if isinstance(value, bool) or value is None:
        return default
    try:
        parsed = int(value)
        return parsed if parsed >= 0 else default
    except (TypeError, ValueError):
        return default


def extract_context_length(entry):
    """Extract context window size from heterogeneous /models metadata payloads."""
    if not isinstance(entry, dict):
        return 0
    for key in _CONTEXT_FIELD_KEYS:
        val = _safe_int(entry.get(key))
        if val >= MIN_MANUAL_CONTEXT_LIMIT:
            return val
    for nested_key, sub_keys in (
        ("top_provider", ("context_length", "context_window")),
        ("architecture", ("context_length", "max_position_embeddings")),
        ("limits", ("context", "context_length", "input", "input_tokens")),
        ("capabilities", ("context_length", "context_window")),
    ):
        sub = entry.get(nested_key)
        if isinstance(sub, dict):
            for sk in sub_keys:
                val = _safe_int(sub.get(sk))
                if val >= MIN_MANUAL_CONTEXT_LIMIT:
                    return val
    return 0


def parse_context_limit_input(raw):
    """Parse user-supplied context limit (e.g. 256000, '256k', '1.5M', or empty -> None)."""
    if raw is None or isinstance(raw, bool):
        return None
    if isinstance(raw, (int, float)):
        val = int(raw)
        if val <= 0:
            return None
        if val < MIN_MANUAL_CONTEXT_LIMIT or val > MAX_MANUAL_CONTEXT_LIMIT:
            raise ValueError("Enter a limit between 1,024 and 100,000,000 tokens.")
        return val
    text = str(raw).strip()
    if not text:
        return None
    compact = text.replace(" ", "").replace("_", "")
    if compact.lower().endswith("tokens"):
        compact = compact[:-6]
    # Plain integer with optional thousand dots/commas (e.g. "256.000" or "256,000")
    if re.fullmatch(r"\d{1,3}(?:[.,]\d{3})+", compact):
        val = int(compact.replace(".", "").replace(",", ""))
    else:
        match = _LIMIT_INPUT_RE.fullmatch(compact)
        if not match:
            raise ValueError("Invalid format. Use numbers like 256000, 256k or 1M.")
        num_str, suffix = match.groups()
        if suffix:
            num = float(num_str.replace(",", "."))
            mult = 1_000_000 if suffix.lower() == "m" else 1_000
            val = int(round(num * mult))
        else:
            if "." in num_str or "," in num_str:
                raise ValueError("Invalid format. Use integers or k/M suffixes (e.g. 256k, 1.5M).")
            val = int(num_str)
    if val <= 0:
        return None
    if val < MIN_MANUAL_CONTEXT_LIMIT or val > MAX_MANUAL_CONTEXT_LIMIT:
        raise ValueError("Enter a limit between 1,024 and 100,000,000 tokens.")
    return val


def estimate_tokens(value):
    """Estimate token count using the standard ~4 chars/token heuristic."""
    if value is None:
        return 0
    if isinstance(value, str):
        text = value
    else:
        try:
            text = json.dumps(value, ensure_ascii=False)
        except (TypeError, ValueError):
            text = str(value)
    if not text:
        return 0
    return max(1, (len(text) + 3) // 4)


def estimate_history_tokens(history):
    """Estimate tokens for a conversation history list without inflating base64 images."""
    total = 0
    for item in history or ():
        if not isinstance(item, dict):
            total += estimate_tokens(item)
            continue
        if "images" in item and isinstance(item.get("images"), list):
            stripped = {k: v for k, v in item.items() if k != "images"}
            total += estimate_tokens(stripped) + 258 * len(item["images"])
        else:
            total += estimate_tokens(item)
    return total


def estimate_turn_usage(history, instructions, tools, output):
    """Fallback token usage estimate when the upstream API omits usage metadata."""
    input_tokens = (
        estimate_history_tokens(history)
        + estimate_tokens(instructions or "")
        + estimate_tokens(tools or [])
    )
    output_tokens = estimate_tokens(output or [])
    return {
        "input": input_tokens,
        "output": output_tokens,
        "thinking": 0,
        "cached": 0,
        "total": input_tokens + output_tokens,
        "estimated": True,
    }


def normalize_google_usage(meta):
    """Normalize Gemini / Cloud Code usageMetadata into Órbita's usage schema."""
    if not isinstance(meta, dict):
        return None
    prompt = _safe_int(meta.get("promptTokenCount"))
    candidates = _safe_int(meta.get("candidatesTokenCount"))
    thoughts = _safe_int(meta.get("thoughtsTokenCount"))
    cached = _safe_int(meta.get("cachedContentTokenCount"))
    total = _safe_int(meta.get("totalTokenCount"))
    if total == 0:
        total = prompt + candidates + thoughts
    if prompt == 0 and candidates == 0 and thoughts == 0 and total == 0:
        return None
    return {
        "input": prompt,
        "output": candidates,
        "thinking": thoughts,
        "cached": cached,
        "total": total,
        "estimated": False,
    }


def normalize_openai_usage(usage):
    """Normalize OpenAI-compatible usage (including prompt caching & reasoning tokens)."""
    if not isinstance(usage, dict):
        return None
    prompt_details = usage.get("prompt_tokens_details") or usage.get("input_tokens_details")
    if not isinstance(prompt_details, dict):
        prompt_details = {}
    comp_details = usage.get("completion_tokens_details") or usage.get("output_tokens_details")
    if not isinstance(comp_details, dict):
        comp_details = {}

    cached = _safe_int(
        prompt_details.get("cached_tokens")
        or usage.get("cache_read_input_tokens")
        or usage.get("cached_tokens")
    )
    cache_creation = _safe_int(usage.get("cache_creation_input_tokens"))
    prompt = _safe_int(usage.get("prompt_tokens") or usage.get("input_tokens")) + cache_creation
    completion = _safe_int(usage.get("completion_tokens") or usage.get("output_tokens"))
    thinking = _safe_int(comp_details.get("reasoning_tokens") or usage.get("reasoning_tokens"))
    total = _safe_int(usage.get("total_tokens"))
    if total == 0:
        total = prompt + completion
    if prompt == 0 and completion == 0 and thinking == 0 and total == 0:
        return None
    return {
        "input": prompt,
        "output": completion,
        "thinking": thinking,
        "cached": cached,
        "total": total,
        "estimated": False,
    }


def resolve_model_metadata(model_id, *, external_providers=None, selected=None, models_dev=None):
    """Lookup rich model metadata (limits, cost, capabilities) from models.dev if available."""
    if models_dev is None or not hasattr(models_dev, "lookup_model"):
        return None
    model = str(model_id or "").strip()
    if not model:
        return None
    provider_id = (selected or {}).get("provider_id") if isinstance(selected, dict) else None
    base_url = None
    provider_name = None
    if external_providers is not None and provider_id and provider_id != "google":
        try:
            ext_cfg = external_providers.get_raw(provider_id)
            if isinstance(ext_cfg, dict):
                base_url = ext_cfg.get("base_url")
                provider_name = ext_cfg.get("name")
        except Exception:
            pass
    try:
        return models_dev.lookup_model(
            model,
            provider_id=provider_id,
            base_url=base_url,
            provider_name=provider_name,
        )
    except Exception:
        return None


def resolve_context_limit_info(model_id, *, external_providers=None, google=None, selected=None, models_dev=None):
    """Resolves (context_limit, source) from manual override, /models metadata, provider default, models.dev , or known models."""
    model = str(model_id or "").strip()
    provider_id = (selected or {}).get("provider_id") if isinstance(selected, dict) else None

    if external_providers is not None and hasattr(external_providers, "get_context_override"):
        try:
            override = external_providers.get_context_override(provider_id, model)
            if override and override > 0:
                return int(override), "manual"
        except Exception:
            pass

    ext_cfg = None
    if external_providers is not None and provider_id and provider_id != "google":
        try:
            ext_cfg = external_providers.get_raw(provider_id)
            for entry in (ext_cfg or {}).get("models_cache") or []:
                if isinstance(entry, dict) and entry.get("id") == model:
                    ctx = extract_context_length(entry)
                    if ctx > 0:
                        return ctx, "api"
        except Exception:
            pass

    if google is not None and (not provider_id or provider_id == "google"):
        try:
            account_id = (selected or {}).get("account_id") if isinstance(selected, dict) else None
            if account_id:
                row = google.get(account_id)
                raw_models = row.get("models") if isinstance(row, dict) else row["models"]
                if isinstance(raw_models, str) and raw_models:
                    for entry in json.loads(raw_models):
                        if isinstance(entry, dict) and entry.get("id") == model:
                            ctx = extract_context_length(entry)
                            if ctx > 0:
                                return ctx, "api"
        except Exception:
            pass

    if ext_cfg:
        provider_ctx = _safe_int(ext_cfg.get("context_length"))
        if provider_ctx >= MIN_MANUAL_CONTEXT_LIMIT:
            return provider_ctx, "provider"

    if models_dev is not None and hasattr(models_dev, "lookup_model"):
        try:
            meta = models_dev.lookup_model(
                model,
                provider_id=provider_id,
                base_url=(ext_cfg or {}).get("base_url") if isinstance(ext_cfg, dict) else None,
                provider_name=(ext_cfg or {}).get("name") if isinstance(ext_cfg, dict) else None,
            )
            md_ctx = _safe_int((meta or {}).get("context_limit"))
            if md_ctx >= MIN_MANUAL_CONTEXT_LIMIT:
                return md_ctx, "models_dev"
        except Exception:
            pass

    lowered = model.lower()
    for prefix, limit in KNOWN_CONTEXT_LIMITS:
        if prefix in lowered:
            return limit, "known"
    return DEFAULT_CONTEXT_LIMIT, "default"


def resolve_context_limit(model_id, *, external_providers=None, google=None, selected=None, models_dev=None):
    """Resolves context window size from manual override, cached /models metadata, models.dev , or known model defaults."""
    limit, _ = resolve_context_limit_info(
        model_id,
        external_providers=external_providers,
        google=google,
        selected=selected,
        models_dev=models_dev,
    )
    return limit


COMPACT_SYSTEM_PROMPT = (
    "You compact conversation history for Órbita IDE. "
    "Your task is to condense older conversation turns into a dense, accurate, and structured technical summary "
    "so that the agent can continue its work without losing critical context.\n"
    "Use exactly these headings in English:\n"
    "1. **Primary goal and user intent**\n"
    "2. **Technical decisions and architecture**\n"
    "3. **Relevant files and symbols** (exact paths, functions, classes and changes already applied)\n"
    "4. **Errors found, corrections and pending issues**\n"
    "5. **Current status and next steps**\n\n"
    "Rules:\n"
    "- Preserve exact file names, commands, endpoints, variables and decisions.\n"
    "- Do not invent facts or use tools.\n"
    "- Be concise and objective, eliminating repetitions and old verbose outputs."
)
