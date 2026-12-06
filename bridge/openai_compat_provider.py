"""OpenAI-compatible HTTP/SSE provider for external APIs."""

from http.client import IncompleteRead
import json
import ssl
import uuid
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit, urlunsplit
from urllib.request import OpenerDirector, HTTPSHandler, HTTPHandler, Request

from provider_errors import ProviderError, ProviderQuotaError
from reasoning_options import reasoning_metadata
from token_usage import extract_context_length, normalize_openai_usage


OPENAI_HTTP = OpenerDirector()
OPENAI_HTTP.add_handler(HTTPHandler())
OPENAI_HTTP.add_handler(HTTPSHandler(context=ssl.create_default_context()))


def normalize_base_url(raw_url):
    if not isinstance(raw_url, str) or not raw_url.strip():
        raise ProviderError("Enter the provider's Base URL.")
    url = raw_url.strip().rstrip("/")
    parts = urlsplit(url)
    if parts.scheme not in ("http", "https") or not parts.netloc:
        raise ProviderError("Base URL is invalid. Use http:// or https://.")
    path = parts.path.rstrip("/")
    for suffix in ("/chat/completions", "/models"):
        if path.endswith(suffix):
            path = path[: -len(suffix)]
            break
    if not path:
        path = "/v1"
    return urlunsplit((parts.scheme, parts.netloc, path, "", ""))


def _build_headers(api_key, extra_headers=None, *, accept="application/json"):
    headers = {
        "Accept": accept,
        "Content-Type": "application/json",
        "User-Agent": "Orbita-IDE/3.1.121",
    }
    if isinstance(api_key, str) and api_key.strip():
        headers["Authorization"] = f"Bearer {api_key.strip()}"
    if isinstance(extra_headers, dict):
        for k, v in extra_headers.items():
            if isinstance(k, str) and k.strip() and isinstance(v, str):
                headers[k.strip()] = v
    return headers


def _read_http_error(exc):
    try:
        raw = exc.read(4096).decode("utf-8", errors="replace")
    except Exception:
        raw = ""
    finally:
        try:
            exc.close()
        except Exception:
            pass
    detail = ""
    if raw:
        try:
            parsed = json.loads(raw)
            err = parsed.get("error") if isinstance(parsed, dict) else None
            if isinstance(err, dict):
                detail = str(err.get("message") or err.get("code") or "")
            elif isinstance(err, str):
                detail = err
            elif isinstance(parsed, dict) and parsed.get("message"):
                detail = str(parsed["message"])
        except ValueError:
            detail = raw.strip()[:240]
    return detail[:300]


def parse_models_payload(payload):
    items = payload.get("data") if isinstance(payload, dict) else payload
    if not isinstance(items, list):
        raise ProviderError("Endpoint /models did not return a valid list of models.")
    models = []
    seen = set()
    for item in items:
        if not isinstance(item, dict):
            continue
        model_id = item.get("id")
        if not isinstance(model_id, str) or not model_id.strip() or model_id in seen:
            continue
        model_id = model_id.strip()
        seen.add(model_id)
        name = item.get("name")
        if not isinstance(name, str) or not name.strip():
            name = model_id.split("/")[-1]
        pricing = item.get("pricing") if isinstance(item.get("pricing"), dict) else {}
        is_free = (
            model_id.endswith(":free")
            or ":free" in model_id
            or (str(pricing.get("prompt", "")) == "0" and str(pricing.get("completion", "")) == "0")
        )
        entry = {
            "id": model_id,
            "name": name.strip()[:160],
            "is_free": bool(is_free),
        }
        entry.update(reasoning_metadata(item))
        architecture = item.get("architecture") or {}
        modalities = item.get("input_modalities") or (architecture.get("input_modalities")
                                                       if isinstance(architecture, dict) else None)
        for key in ("vision", "supports_vision", "supports_images"):
            if isinstance(item.get(key), bool):
                entry["vision"] = item[key]
                break
        if isinstance(modalities, list) and modalities:
            entry.setdefault("vision", any(str(modality).lower() in {"image", "image_url", "input_image"}
                                           for modality in modalities))
        ctx = extract_context_length(item)
        if ctx > 0:
            entry["context_length"] = ctx
        models.append(entry)
    models.sort(key=lambda m: (not m["is_free"], m["name"].casefold(), m["id"].casefold()))
    return models


def fetch_models(base_url, api_key, extra_headers=None, *, timeout=20):
    base = normalize_base_url(base_url)
    url = f"{base}/models"
    req = Request(url, headers=_build_headers(api_key, extra_headers, accept="application/json"), method="GET")
    try:
        with OPENAI_HTTP.open(req, timeout=timeout) as resp:
            raw = resp.read(4_000_000).decode("utf-8", errors="replace")
    except HTTPError as exc:
        detail = _read_http_error(exc)
        if exc.code in (401, 403):
            raise ProviderError(f"API key rejected by provider (HTTP {exc.code})." + (f" {detail}" if detail else "")) from exc
        if exc.code == 404:
            raise ProviderError("Endpoint /models not found in this Base URL (HTTP 404).") from exc
        raise ProviderError(f"HTTP error {exc.code} when querying models." + (f" {detail}" if detail else "")) from exc
    except (URLError, TimeoutError, OSError) as exc:
        raise ProviderError(f"Unable to connect to {base}: {exc}") from exc
    try:
        payload = json.loads(raw)
    except ValueError as exc:
        raise ProviderError("Provider returned invalid JSON in /models.") from exc
    return parse_models_payload(payload)


def fetch_model_reasoning(config, model):
    base = normalize_base_url(config["base_url"])
    headers = _build_headers(config.get("api_key"), config.get("headers"))
    try:
        with OPENAI_HTTP.open(Request(f"{base}/models/{quote(model, safe='')}", headers=headers), timeout=15) as response:
            payload = json.loads(response.read(500_000))
    except HTTPError as error:
        error.close()
        if error.code in (404, 405):
            return {}
        raise ProviderError(f"Could not retrieve model capabilities (HTTP {error.code}).") from error
    except (OSError, ValueError) as error:
        raise ProviderError("Could not retrieve model capabilities.") from error
    if not isinstance(payload, dict):
        return {}
    details = next((item for item in (payload.get("data"), payload.get("model"))
                    if isinstance(item, dict)), payload)
    if details.get("id") not in (None, model):
        return {}
    return reasoning_metadata(details)


def openai_messages(history, instructions):
    messages = []
    if isinstance(instructions, str) and instructions.strip():
        messages.append({"role": "system", "content": instructions})
    pending_tool_calls = []

    def flush_tool_calls():
        nonlocal pending_tool_calls
        if pending_tool_calls:
            messages.append({"role": "assistant", "content": None, "tool_calls": pending_tool_calls})
            pending_tool_calls = []

    for item in history:
        kind = item.get("type")
        if kind == "function_call":
            pending_tool_calls.append({
                "id": item["call_id"],
                "type": "function",
                "function": {
                    "name": item["name"],
                    "arguments": item.get("arguments") or "{}",
                },
            })
            continue
        flush_tool_calls()
        if kind == "function_call_output":
            messages.append({
                "role": "tool",
                "tool_call_id": item["call_id"],
                "content": str(item.get("output") or ""),
            })
            continue
        role = item.get("role")
        if role not in {"user", "assistant"}:
            continue
        content = item.get("content")
        if isinstance(content, list):
            content = "".join(part.get("text", "") for part in content if isinstance(part, dict))
        images = item.get("images", []) if role == "user" else []
        if images:
            parts = []
            if content:
                parts.append({"type": "text", "text": str(content)})
            for img in images:
                mime = img.get("mime") or "image/png"
                data = img.get("data") or ""
                if data:
                    parts.append({"type": "image_url", "image_url": {"url": f"data:{mime};base64,{data}"}})
            if parts:
                messages.append({"role": role, "content": parts})
        elif content:
            messages.append({"role": role, "content": str(content)})
    flush_tool_calls()
    return messages


def openai_tools(tools):
    result = []
    for t in tools or []:
        result.append({
            "type": "function",
            "function": {
                "name": t["name"],
                "description": t.get("description", ""),
                "parameters": t.get("parameters", {"type": "object", "properties": {}}),
            },
        })
    return result


def parse_sse_stream(lines, emit, cancelled, *, on_usage=None):
    text_parts = []
    tool_calls = {}
    finish_reason = None
    last_usage = None
    done = False

    for raw_line in lines:
        if cancelled():
            return []
        if isinstance(raw_line, bytes):
            line = raw_line.decode("utf-8", errors="replace").strip()
        else:
            line = str(raw_line).strip()
        if not line or not line.startswith("data:"):
            continue
        data = line[5:].strip()
        if not data:
            continue
        if data == "[DONE]":
            done = True
            break
        try:
            packet = json.loads(data)
        except ValueError:
            continue
        if isinstance(packet, dict) and "error" in packet and packet["error"]:
            err = packet["error"]
            msg = err.get("message") if isinstance(err, dict) else str(err)
            raise ProviderError(f"The provider interrupted the response: {msg}")
        if isinstance(packet, dict) and isinstance(packet.get("usage"), dict):
            normalized = normalize_openai_usage(packet["usage"])
            if normalized:
                last_usage = normalized
        choices = packet.get("choices") if isinstance(packet, dict) else None
        if not isinstance(choices, list) or not choices:
            continue
        choice = choices[0] or {}
        if choice.get("finish_reason"):
            finish_reason = choice["finish_reason"]
        delta = choice.get("delta") or {}
        content = delta.get("content")
        if isinstance(content, str) and content:
            text_parts.append(content)
            emit(content)
        for tc in delta.get("tool_calls") or []:
            if not isinstance(tc, dict):
                continue
            idx = tc.get("index", 0)
            entry = tool_calls.setdefault(idx, {"id": "", "name": "", "arguments": []})
            if isinstance(tc.get("id"), str) and tc["id"]:
                entry["id"] = tc["id"]
            fn = tc.get("function") or {}
            if isinstance(fn.get("name"), str) and fn["name"]:
                entry["name"] += fn["name"]
            if isinstance(fn.get("arguments"), str) and fn["arguments"]:
                entry["arguments"].append(fn["arguments"])

    if cancelled():
        return []

    if not done and finish_reason is None:
        raise ProviderError("The provider disconnected before finishing the response.")

    if last_usage and callable(on_usage):
        on_usage(last_usage)

    if tool_calls:
        output = []
        for idx in sorted(tool_calls):
            entry = tool_calls[idx]
            call_id = entry["id"] or f"call_{uuid.uuid4().hex[:16]}"
            name = entry["name"].strip()
            args_str = "".join(entry["arguments"]).strip() or "{}"
            if not name:
                raise ProviderError("The model returned an unnamed tool call.")
            output.append({
                "type": "function_call",
                "call_id": call_id,
                "name": name,
                "arguments": args_str,
            })
        return output

    full_text = "".join(text_parts)
    if not full_text.strip() and finish_reason not in (None, "stop", "length"):
        raise ProviderError(f"The model terminated the response with state {finish_reason}.")
    return [{
        "type": "message",
        "role": "assistant",
        "content": [{"type": "output_text", "text": full_text}],
    }]


class OpenAICompatProvider:
    def __init__(self, registry):
        self.registry = registry

    def turn_selected(self, selected, history, tools, instructions, emit, cancelled, *, io_timeout=90, on_usage=None, required_tool=None, **_ignored):
        provider_id = selected.get("provider_id")
        if hasattr(self.registry, "is_codex") and self.registry.is_codex(provider_id):
            return self.registry.codex_provider.turn_selected(
                selected, history, tools, instructions, emit, cancelled, io_timeout=io_timeout, on_usage=on_usage,
                required_tool=required_tool)
        model_id = selected.get("model")
        if not provider_id or not model_id:
            raise ProviderError("Select a provider and model before chatting.")
        cfg = self.registry.get_raw(provider_id)
        if not cfg:
            raise ProviderError("The selected external provider was not found.")
        base = normalize_base_url(cfg["base_url"])
        url = f"{base}/chat/completions"
        body = {
            "model": model_id,
            "messages": openai_messages(history, instructions),
            "stream": True,
            "stream_options": {"include_usage": True},
        }
        level = selected.get("thinking_level")
        if level:
            model = next((entry for entry in cfg.get("models_cache") or [] if entry.get("id") == model_id), {})
            if level not in model.get("thinking_levels", []):
                raise ProviderError("This reasoning level is unavailable for the selected model.")
            if model.get("reasoning_parameter") == "reasoning":
                body["reasoning"] = {"effort": level}
            else:
                body["reasoning_effort"] = level

        formatted_tools = openai_tools(tools)
        if formatted_tools:
            body["tools"] = formatted_tools
            body["tool_choice"] = (
                {"type": "function", "function": {"name": required_tool}} if required_tool else "auto"
            )

        headers = _build_headers(cfg.get("api_key", ""), cfg.get("headers"), accept="text/event-stream")
        for attempt in range(2):
            req = Request(
                url,
                json.dumps(body, ensure_ascii=False).encode("utf-8"),
                headers,
                method="POST",
            )
            try:
                with OPENAI_HTTP.open(req, timeout=io_timeout) as resp:
                    ctype = (resp.headers.get_content_type() or "").lower()
                    if ctype == "application/json":
                        raw = resp.read(2_000_000).decode("utf-8", errors="replace")
                        return self._parse_non_stream(raw, on_usage=on_usage)
                    return parse_sse_stream(resp, emit, cancelled, on_usage=on_usage)
            except HTTPError as exc:
                detail = _read_http_error(exc)
                lower = detail.lower()
                is_tool_err = formatted_tools and exc.code in (400, 404, 422) and any(
                    kw in lower for kw in ("tool", "function", "not support", "unsupported")
                ) and "stream_options" not in lower and "include_usage" not in lower
                if attempt == 0 and "stream_options" in body and exc.code in (400, 422) and not is_tool_err:
                    body.pop("stream_options", None)
                    continue
                if is_tool_err:
                    raise ProviderError(
                        f"The model'{model_id}' does not support tool calling required for this mode. "
                        f"Choose another model or use tool-free Chat mode. ({detail})"
                    ) from exc
                if exc.code in (401, 403):
                    raise ProviderError(f"API key rejected by {cfg['name']} (HTTP {exc.code}). {detail}".strip()) from exc
                if exc.code == 429:
                    raise ProviderQuotaError("The provider has reached the request limit (HTTP 429).") from exc
                raise ProviderError(f"{cfg['name']} returned HTTP {exc.code}: {detail or 'unknown error'}") from exc
            except (URLError, TimeoutError, ConnectionError, IncompleteRead, EOFError, OSError) as exc:
                raise ProviderError(f"Connection failure with {cfg['name']}: {exc}") from exc

    @staticmethod
    def _parse_non_stream(raw, *, on_usage=None):
        try:
            packet = json.loads(raw)
        except ValueError as exc:
            raise ProviderError("The provider returned invalid JSON.") from exc
        if isinstance(packet, dict) and packet.get("error"):
            err = packet["error"]
            msg = err.get("message") if isinstance(err, dict) else str(err)
            raise ProviderError(f"Provider error: {msg}")
        if isinstance(packet, dict) and isinstance(packet.get("usage"), dict) and callable(on_usage):
            normalized = normalize_openai_usage(packet["usage"])
            if normalized:
                on_usage(normalized)
        choices = packet.get("choices") or []
        if not choices:
            raise ProviderError("The provider returned an empty response.")
        msg = (choices[0] or {}).get("message") or {}
        tcs = msg.get("tool_calls") or []
        if tcs:
            out = []
            for tc in tcs:
                fn = tc.get("function") or {}
                out.append({
                    "type": "function_call",
                    "call_id": tc.get("id") or f"call_{uuid.uuid4().hex[:16]}",
                    "name": fn.get("name", ""),
                    "arguments": fn.get("arguments") or "{}",
                })
            return out
        return [{
            "type": "message",
            "role": "assistant",
            "content": [{"type": "output_text", "text": str(msg.get("content") or "")}],
        }]
