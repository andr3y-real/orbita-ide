"""Stream Codex Responses in the bridge's native message and tool format."""

import json
from urllib.error import HTTPError, URLError
from urllib.request import Request

from codex_accounts import BASE
from local_services import BridgeError
from openai_compat_provider import OPENAI_HTTP, _read_http_error
from provider_errors import ProviderError, ProviderQuotaError
from token_usage import normalize_openai_usage


def response_input(history, reasoning_scope=None):
    result = []
    for item in history:
        kind = item.get("type")
        if kind == "reasoning":
            if reasoning_scope is not None and item.get("scope") == reasoning_scope and item.get("encrypted_content"):
                result.append({key: item[key] for key in ("type", "id", "summary", "encrypted_content")})
            continue
        if kind in ("function_call", "function_call_output"):
            fields = ("call_id", "name", "arguments") if kind == "function_call" else ("call_id", "output")
            result.append({"type": kind, **{key: item[key] for key in fields}})
            continue
        role = item.get("role")
        if role not in ("user", "assistant"):
            continue
        content = item.get("content") or ""
        if isinstance(content, list):
            content = "".join(part.get("text", "") for part in content if isinstance(part, dict))
        parts = [{"type": "input_text" if role == "user" else "output_text", "text": content}] if content else []
        if role == "user":
            for image in item.get("images") or []:
                if image.get("data"):
                    mime = image.get("mime") or "image/png"
                    parts.append({"type": "input_image", "image_url": f"data:{mime};base64,{image['data']}"})
        if parts:
            result.append({"role": role, "content": parts})
    return result


def read_response(lines, emit, cancelled, on_usage, reasoning_scope=None):
    for raw in lines:
        if cancelled():
            return []
        line = raw.decode("utf-8").strip()
        if not line.startswith("data:") or line[5:].strip() == "[DONE]":
            continue
        event = json.loads(line[5:])
        kind = event.get("type")
        if kind == "response.output_text.delta":
            emit(event.get("delta") or "")
        elif kind in ("response.failed", "error", "response.incomplete"):
            error = event.get("response", {}).get("error") or event.get("error") or {}
            detail = error.get("message") or event.get("message") or "Codex did not complete the response."
            if error.get("code") in ("usage_limit_reached", "rate_limit_exceeded"):
                raise ProviderQuotaError(detail)
            raise ProviderError(detail)
        elif kind == "response.completed":
            response = event.get("response") or {}
            if on_usage and (usage := normalize_openai_usage(response.get("usage") or {})):
                on_usage(usage)
            result = []
            for item in response.get("output") or []:
                if item.get("type") == "function_call":
                    result.append({key: item[key] for key in ("type", "call_id", "name", "arguments")})
                elif item.get("type") == "reasoning" and reasoning_scope is not None and item.get("id") and item.get("encrypted_content"):
                    result.append({"type": "reasoning", "id": item["id"], "summary": item.get("summary") or [],
                                   "encrypted_content": item["encrypted_content"], "scope": reasoning_scope})
                elif item.get("type") == "message" and item.get("role") == "assistant":
                    result.append({key: item[key] for key in ("type", "role", "content")})
            return result
    if cancelled():
        return []
    raise ProviderError("The Codex stream ended before the response completed.")


class CodexProvider:
    def __init__(self, accounts):
        self.accounts = accounts

    def turn_selected(self, selected, history, tools, instructions, emit, cancelled, *, io_timeout=90, on_usage=None, required_tool=None):
        identifier = selected["provider_id"]
        reasoning_scope = [identifier, selected["model"]]
        body = {"model": selected["model"], "input": response_input(history, reasoning_scope), "stream": True, "store": False,
                "include": ["reasoning.encrypted_content"], "parallel_tool_calls": True,
                "instructions": instructions or "You are a helpful coding assistant.",
                "tools": [{**tool, "type": "function", "strict": False} for tool in tools or []]}
        if required_tool:
            body["tool_choice"] = {"type": "function", "name": required_tool}
        if level := selected.get("thinking_level"):
            body["reasoning"] = {"effort": level}
        try:
            headers = self.accounts.headers(identifier)
            refreshed = False
            while True:
                if cancelled():
                    return []
                request = Request(BASE + "/codex/responses", data=json.dumps(body, ensure_ascii=False).encode(), headers={
                    **headers, "Accept": "text/event-stream", "Content-Type": "application/json"})
                try:
                    with OPENAI_HTTP.open(request, timeout=io_timeout) as response:
                        scope = reasoning_scope if "include" in body else None
                        return read_response(response, emit, cancelled, on_usage, scope)
                except HTTPError as error:
                    detail = _read_http_error(error)
                    if error.code == 401 and not refreshed:
                        headers = self.accounts.headers(identifier, rejected=headers["Authorization"])
                        refreshed = True
                        continue
                    if error.code == 400 and "include" in body and any(
                            field in detail.casefold() for field in ("encrypted", "parallel_tool_calls", "include", "reasoning item")):
                        body.pop("include")
                        body.pop("parallel_tool_calls")
                        body["input"] = response_input(history)
                        continue
                    if error.code == 429:
                        raise ProviderQuotaError(detail or "The Codex usage limit has been reached.") from error
                    raise ProviderError(f"Codex returned HTTP {error.code}. {detail}".strip()) from error
        except BridgeError as error:
            raise ProviderError(str(error)) from error
        except (URLError, TimeoutError, OSError, ValueError, KeyError) as error:
            raise ProviderError("The Codex connection or response failed.") from error
