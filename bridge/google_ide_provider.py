"""Direct Agent request adapter for the IDE's Google Cloud Code transport."""

from http.client import IncompleteRead
import json
import logging
import os
import sys
import time
import uuid
from urllib.error import HTTPError, URLError
from urllib.request import Request
from urllib.parse import urlsplit

from google_accounts import CLOUD, EXPLICIT_THINKING_LEVELS, GOOGLE_HTTP
from local_services import BridgeError
from provider_errors import ProviderError, ProviderQuotaError, ProviderUncertainQuotaError
from token_usage import normalize_google_usage


RETRYABLE_HTTP = {502, 503, 504}
IMAGE_MODELS = ("gemini-3-pro-image", "gemini-2.5-flash-image")
LOG = logging.getLogger(__name__)


# Kept importable from this module for existing consumers.


def request_contents(history):
    contents, names = [], {}
    previous = None
    for item in history:
        kind = item.get("type")
        if kind == "function_call":
            parts = item.get("google_parts") or [{
                "functionCall": {"name": item["name"], "args": json.loads(item["arguments"])},
            }]
            native_id = next((part["functionCall"].get("id") for part in parts if "functionCall" in part), None)
            names[item["call_id"]] = item["name"], native_id
            if previous == kind:
                contents[-1]["parts"].extend(parts)
            else:
                contents.append({"role": "model", "parts": list(parts)})
        elif kind == "function_call_output":
            result = json.loads(item["output"])
            name, native_id = names[item["call_id"]]
            response = {"name": name, "response": result if isinstance(result, dict) else {"result": result}}
            if native_id:
                response["id"] = native_id
            part = {"functionResponse": response}
            if previous == kind:
                contents[-1]["parts"].append(part)
            else:
                contents.append({"role": "user", "parts": [part]})
        elif item.get("role") in {"user", "assistant"}:
            message = item.get("content")
            if isinstance(message, list):
                message = "".join(part.get("text", "") for part in message if isinstance(part, dict))
            image_parts = [{"inlineData": {"mimeType": image["mime"], "data": image["data"]}}
                           for image in item.get("images", [])] if item["role"] == "user" else []
            if message or image_parts:
                contents.append({"role": "model" if item["role"] == "assistant" else "user",
                                 "parts": ([{"text": message}] if message else []) + image_parts})
        previous = kind
    return contents


def visible_answer(text):
    # A bare delimiter is common when the model ends a tool turn incorrectly.
    # Preserve fenced code and legitimate JSON objects in the answer.
    lines = text.rstrip().splitlines()
    if not lines:
        return ""
    if all(line.strip() in {"", "{", "}", "[]"} for line in lines):
        return ""
    while len(lines) > 1 and lines[-1].strip() in {"{", "}", "[]"}:
        preceding = "\n".join(lines[:-1])
        if lines[-1].strip() == "}" and preceding.count("{") > preceding.count("}"):
            break
        if len([x for x in lines[:-1] if x.lstrip().startswith(("```", "~~~"))]) % 2:
            break
        lines.pop()
    return "\n".join(lines)


def merge_grounding(target, frame, text):
    for query in frame.get("webSearchQueries") or []:
        if not isinstance(query, str):
            continue
        query = query.strip()[:400]
        if query and query not in target["queries"] and len(target["queries"]) < 16:
            target["queries"].append(query)
    indices = {}
    for index, chunk in enumerate(frame.get("groundingChunks") or []):
        web = chunk.get("web") if isinstance(chunk, dict) else None
        if not isinstance(web, dict):
            continue
        uri = web.get("uri", "")
        if not isinstance(uri, str) or len(uri) > 8192:
            continue
        try:
            address = urlsplit(uri)
        except ValueError:
            continue
        if address.scheme not in ("http", "https") or not address.hostname or address.username:
            continue
        title = web.get("title") or address.hostname
        domain = web.get("domain")
        if not isinstance(domain, str) or not domain:
            domain = address.hostname
            if domain.endswith(".google.com") and isinstance(title, str) and "." in title and not any(c.isspace() for c in title):
                domain = title
        source = {"url": uri, "title": str(title)[:300], "domain": domain[:160]}
        existing = next((i for i, item in enumerate(target["sources"]) if item["url"] == uri), None)
        if existing is None and len(target["sources"]) < 32:
            existing = len(target["sources"])
            target["sources"].append(source)
        if existing is not None:
            indices[index] = existing + 1
    encoded = text.encode("utf-8")
    for support in frame.get("groundingSupports") or []:
        if not isinstance(support, dict):
            continue
        segment = support.get("segment") or {}
        snippet = segment.get("text", "")
        end = segment.get("endIndex")
        start = segment.get("startIndex", 0)
        if not isinstance(snippet, str) or not snippet:
            continue
        if isinstance(start, int) and isinstance(end, int) and 0 <= start < end <= len(encoded) and (
                encoded[start:end].decode("utf-8", errors="replace") == snippet):
            position = len(encoded[:end].decode("utf-8"))
        else:
            position = text.find(snippet)
            if position < 0:
                continue
            position += len(snippet)
        refs = [indices[i] for i in (support.get("groundingChunkIndices") or []) if isinstance(i, int) and i in indices]
        for ref in sorted(set(refs)):
            citation = {"end": position, "source": ref}
            if citation not in target["citations"] and len(target["citations"]) < 128:
                target["citations"].append(citation)
            target["sources"][ref - 1].setdefault("snippet", snippet[:500])


class GoogleIDEProvider:
    def __init__(self, accounts):
        self.accounts = accounts

    def selection(self):
        return self.accounts.selection()

    def turn_selected(self, selected, history, tools, instructions, emit, cancelled, *, search=False,
                      on_grounding=None, on_account=None, on_usage=None, io_timeout=None):
        tried = {selected["account_id"]}
        while not cancelled():
            try:
                options = {"io_timeout": io_timeout} if io_timeout is not None else {}
                return self._turn_once(selected, history, tools, instructions, emit, cancelled,
                                       search=search, on_grounding=on_grounding, on_usage=on_usage, **options)
            except ProviderQuotaError:
                if not hasattr(self.accounts, "fallback_accounts") or not callable(on_account):
                    raise
                fallback = next(self.accounts.fallback_accounts(selected, tried), None)
                if not fallback:
                    raise
                account, position = fallback
                tried.add(account["account_id"])
                selected.clear()
                selected.update(account)
                on_account(position)
        return []

    def _turn_once(self, selected, history, tools, instructions, emit, cancelled, *, search=False, on_grounding=None,
                   on_usage=None, io_timeout=None):
        try:
            row = self.accounts.get(selected["account_id"])
            token = self.accounts.access(selected["account_id"])
        except BridgeError as exc:
            raise ProviderError(str(exc)) from exc
        if not row["project"]:
            raise ProviderError("Carregue o catálogo da conta Google antes de conversar.")
        if selected.get("project", row["project"]) != row["project"]:
            raise ProviderError("O projeto Google mudou. Abra outra execução com o catálogo atualizado.")
        declarations = [{"name": tool["name"], "description": tool["description"],
                         "parametersJsonSchema": tool["parameters"]} for tool in tools]
        body = {
            "project": row["project"], "model": selected["model"], "requestId": uuid.uuid4().hex,
            "request": {"contents": request_contents(history), "systemInstruction": {"parts": [{"text": instructions}]},
                        "tools": ([{"googleSearch": {}}] if search else
                                  [{"functionDeclarations": declarations}] if declarations else [])},
        }
        level = selected.get("thinking_level")
        if level is not None:
            if level not in EXPLICIT_THINKING_LEVELS.get(selected["model"], ()):
                raise ProviderError("O nível de raciocínio selecionado não está disponível para este modelo.")
            body["request"]["generationConfig"] = {"thinkingConfig": {"thinkingLevel": level.upper()}}
        request = Request(CLOUD + "/v1internal:streamGenerateContent?alt=sse", json.dumps(body).encode(),
                          {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                           "Accept": "text/event-stream", "User-Agent": "antigravity/2.8.0"})
        published = False
        tracing = os.environ.get("ORBITA_GOOGLE_TRACE") == "1"
        latest_user = next((item["content"] for item in reversed(history)
                            if item.get("role") == "user" and isinstance(item.get("content"), str)), "")
        visible = []
        trace = None

        def log_trace(event, **details):
            if tracing:
                record = {"at": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "event": event,
                          "request_id": body["requestId"], **details}
                print("google.trace " + json.dumps(record), file=sys.stderr, flush=True)

        def publish(text):
            nonlocal published
            if text:
                published = True
                if tracing:
                    visible.append(text)
                emit(text)

        log_trace("request", model=selected["model"], thinking=level, input=latest_user,
                  roles=[entry["role"] for entry in body["request"]["contents"]],
                  request_bytes=len(request.data), tools=len(declarations))
        for attempt in range(2):
            if cancelled():
                return []
            trace = {"phase": "open", "events": 0, "wire_bytes": 0, "finish_reason": None}
            started = time.monotonic()
            try:
                options = {"on_grounding": on_grounding} if on_grounding else {}
                if on_usage is not None:
                    options["on_usage"] = on_usage
                if io_timeout is not None:
                    options["io_timeout"] = io_timeout
                if tracing:
                    options["trace"] = trace
                result = self.stream_turn(request, publish, cancelled, **options)
                if (not cancelled() and len(result) == 1 and result[0].get("type") == "message"
                        and not result[0]["content"][0]["text"].strip()):
                    trace["issue"] = "incomplete_final_answer"
                    after_tools = any(item.get("type") == "function_call_output" for item in history)
                    if attempt == 0 and not published:
                        continue
                    raise ProviderError("O Gemini devolveu uma resposta incompleta após usar ferramentas. Confira as ações registradas na atividade."
                                        if after_tools else "O Gemini devolveu uma resposta vazia.")
                log_trace("cancelled" if cancelled() else "complete", attempt=attempt + 1, stream=trace,
                          elapsed_ms=round((time.monotonic() - started) * 1000), output="".join(visible))
                return result
            except (HTTPError, URLError, TimeoutError, ConnectionError, IncompleteRead, EOFError, OSError,
                    KeyError, TypeError, ValueError, ProviderError) as exc:
                reason = exc.reason if isinstance(exc, URLError) and not isinstance(exc, HTTPError) else exc
                retryable = False
                if isinstance(exc, HTTPError):
                    status = exc.code
                    exc.close()
                    message = f"O serviço Google respondeu HTTP {status} para esta conta e modelo."
                    trace["http_status"] = status
                    retryable = status in RETRYABLE_HTTP
                    if status == 429:
                        raise ProviderQuotaError("A conta Google atingiu o limite de geração.") from exc
                elif isinstance(reason, TimeoutError):
                    message = "A conexão com o Google expirou antes de concluir a geração."
                    retryable = True
                elif isinstance(reason, (ConnectionError, IncompleteRead, EOFError)):
                    message = "A conexão com o Google caiu antes do fim da geração."
                    retryable = True
                elif isinstance(exc, URLError):
                    message = "Não foi possível abrir a conexão de geração com o Google."
                elif isinstance(exc, OSError):
                    message = "A conexão de geração com o Google falhou."
                elif isinstance(exc, ProviderQuotaError):
                    raise
                elif isinstance(exc, ProviderError):
                    message = str(exc)
                else:
                    message = "O Google retornou um evento de geração inválido."
                retry = retryable and not published and attempt == 0 and not cancelled()
                details = {"type": type(reason).__name__, "errno": getattr(reason, "errno", None)}
                if isinstance(reason, IncompleteRead):
                    details.update(partial_bytes=len(reason.partial), expected_bytes=reason.expected)
                if isinstance(reason, json.JSONDecodeError):
                    details.update(json_offset=reason.pos)
                log_trace("failure", attempt=attempt + 1, stream=trace, error=details, retry=retry,
                          elapsed_ms=round((time.monotonic() - started) * 1000), output="".join(visible))
                if cancelled():
                    return []
                if not retry:
                    raise ProviderError(message) from exc
                LOG.warning("%s Repetindo o turno de geração uma vez.", message)

    def stream_turn(self, request, emit, cancelled, trace=None, *, on_grounding=None, on_usage=None, io_timeout=None):
        text, parts, native_calls = [], [], {}
        finished = False
        emitted = ""
        grounding = {"queries": [], "sources": [], "citations": []}
        usage_meta = None
        with GOOGLE_HTTP.open(request, timeout=io_timeout) as response:
            content_type = response.headers.get_content_type()
            if trace is not None:
                trace.update(phase="headers", http_status=getattr(response, "status", None), content_type=content_type)
            if content_type != "text/event-stream":
                raise ProviderError("O serviço da IDE não retornou a resposta no formato esperado.")
            if trace is not None:
                trace["phase"] = "read"
            for line in response:
                if trace is not None:
                    trace["wire_bytes"] += len(line)
                if cancelled():
                    return []
                if not line.startswith(b"data:"):
                    continue
                data = line[5:].strip()
                if not data:
                    continue
                if data == b"[DONE]":
                    if trace is not None:
                        trace["end"] = "done_marker"
                    break
                if trace is not None:
                    trace["events"] += 1
                packet = json.loads(data)
                payload = packet.get("response", packet)
                meta = payload.get("usageMetadata") or packet.get("usageMetadata")
                if isinstance(meta, dict):
                    usage_meta = meta
                feedback = payload.get("promptFeedback") or {}
                if feedback.get("blockReason") and feedback["blockReason"] != "BLOCK_REASON_UNSPECIFIED":
                    if trace is not None:
                        trace["end"] = "filter_block"
                        trace["block_reason"] = feedback["blockReason"]
                    raise ProviderError("O Gemini bloqueou este pedido pelos filtros do serviço.")
                if "error" in payload:
                    provider_error = payload["error"]
                    if isinstance(provider_error, dict) and (provider_error.get("code") == 429
                            or provider_error.get("status") in {"RESOURCE_EXHAUSTED", "RATE_LIMIT_EXCEEDED"}):
                        if parts or text or grounding["queries"] or grounding["sources"]:
                            raise ProviderUncertainQuotaError("Cota esgotada após o início da resposta Google.")
                        raise ProviderQuotaError("A conta Google atingiu o limite de geração.")
                    if trace is not None:
                        error = payload["error"]
                        trace["end"] = "provider_error"
                        if isinstance(error, dict):
                            trace["provider_code"] = error.get("code")
                            trace["provider_status"] = error.get("status")
                    raise ProviderError("O serviço Google interrompeu esta resposta.")
                for candidate in payload.get("candidates", [])[:1]:
                    finished |= candidate.get("finishReason") == "STOP"
                    stop = candidate.get("finishReason")
                    if trace is not None and stop:
                        trace["finish_reason"] = stop
                    if stop and stop not in {"STOP", "FINISH_REASON_UNSPECIFIED"}:
                        raise ProviderError(f"O modelo encerrou a resposta com estado {stop}.")
                    for part in candidate.get("content", {}).get("parts", []):
                        call = part.get("functionCall")
                        if call:
                            if call.get("willContinue") or call.get("partialArgs"):
                                raise ProviderError("O Google retornou uma chamada de ferramenta parcial.")
                            native_id = call.get("id")
                            if native_id and native_id in native_calls:
                                previous = parts[native_calls[native_id]]
                                if previous["functionCall"] != call:
                                    raise ProviderError("O Google reutilizou o mesmo ID para chamadas diferentes.")
                                if "thoughtSignature" in part:
                                    if previous.get("thoughtSignature", part["thoughtSignature"]) != part["thoughtSignature"]:
                                        raise ProviderError("O Google retornou assinaturas diferentes para a mesma chamada.")
                                    previous.update(part)
                                continue
                            if native_id:
                                native_calls[native_id] = len(parts)
                        elif isinstance(part.get("text"), str) and not part.get("thought"):
                            text.append(part["text"])
                            raw = "".join(text)
                            safe = visible_answer(raw)
                            if safe.startswith(emitted) and len(safe) > len(emitted):
                                emit(safe[len(emitted):])
                                emitted = safe
                        elif "thoughtSignature" not in part:
                            continue
                        parts.append(part)
                    metadata = candidate.get("groundingMetadata")
                    if isinstance(metadata, dict):
                        merge_grounding(grounding, metadata, "".join(text))
                        if on_grounding:
                            on_grounding(grounding)
                if finished:
                    if trace is not None:
                        trace["end"] = "stop"
                    break
        if trace is not None:
            trace.setdefault("end", "eof")
        if finished and usage_meta and callable(on_usage):
            normalized = normalize_google_usage(usage_meta)
            if normalized:
                on_usage(normalized)
        if not finished:
            visible = "".join(text).lstrip()
            if visible.startswith(("This request was blocked by Gemini's filters.",
                                   "This request was blocked by Gemini’s filters.")):
                if trace is not None:
                    trace["end"] = "filter_block"
                raise ProviderError("O Gemini bloqueou este pedido pelos filtros do serviço.")
            raise EOFError("O fluxo do Google encerrou antes do evento final.")
        result, prefix = [], []
        for part in parts:
            prefix.append(part)
            call = part.get("functionCall")
            if call:
                result.append({"type": "function_call", "call_id": call.get("id") or uuid.uuid4().hex,
                               "name": call["name"], "arguments": json.dumps(call.get("args", {})),
                               "google_parts": prefix})
                prefix = []
        if result:
            result[-1]["google_parts"].extend(prefix)
            return result
        return [{"type": "message", "role": "assistant",
                 "content": [{"type": "output_text", "text": visible_answer("".join(text))}],
                 **({"grounding": grounding} if any(grounding.values()) else {})}]

    def image_models(self, row):
        catalog = []
        try:
            raw = row["models"]
        except (KeyError, TypeError):
            raw = None
        if isinstance(raw, str) and raw:
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, list):
                    catalog = [item.get("id") for item in parsed
                               if isinstance(item, dict) and isinstance(item.get("id"), str)
                               and "image" in item["id"].lower()]
            except ValueError:
                catalog = []
        return list(dict.fromkeys(catalog + list(IMAGE_MODELS)))

    def generate_image(self, selected, prompt, *, aspect_ratio="", cancelled=None, on_account=None, io_timeout=90):
        is_cancelled = cancelled or (lambda: False)
        tried = {selected["account_id"]}
        while not is_cancelled():
            try:
                return self._generate_image_once(selected, prompt, aspect_ratio=aspect_ratio,
                                                 cancelled=is_cancelled, io_timeout=io_timeout)
            except ProviderQuotaError:
                if not hasattr(self.accounts, "fallback_accounts") or not callable(on_account):
                    raise
                fallback = next(self.accounts.fallback_accounts(selected, tried), None)
                if not fallback:
                    raise
                account, position = fallback
                tried.add(account["account_id"])
                selected.clear()
                selected.update(account)
                on_account(position)
        raise ProviderError("Geração de imagem cancelada.")

    def _generate_image_once(self, selected, prompt, *, aspect_ratio="", cancelled=None, io_timeout=90):
        is_cancelled = cancelled or (lambda: False)
        try:
            row = self.accounts.get(selected["account_id"])
            token = self.accounts.access(selected["account_id"])
        except BridgeError as exc:
            raise ProviderError(str(exc)) from exc
        if not row["project"]:
            raise ProviderError("Carregue o catálogo da conta Google antes de gerar imagens.")
        last_error = None
        for model_id in self.image_models(row):
            if is_cancelled():
                raise ProviderError("Geração de imagem cancelada.")
            configs = [{"responseModalities": ["TEXT", "IMAGE"]}]
            if aspect_ratio in {"1:1", "3:4", "4:3", "9:16", "16:9"}:
                configs.insert(0, {"responseModalities": ["TEXT", "IMAGE"],
                                   "imageConfig": {"aspectRatio": aspect_ratio}})
            for gen_config in configs:
                body = {
                    "project": row["project"],
                    "model": model_id,
                    "requestId": uuid.uuid4().hex,
                    "request": {
                        "contents": [{"role": "user", "parts": [{"text": prompt}]}],
                        "generationConfig": gen_config,
                    },
                }
                request = Request(
                    CLOUD + "/v1internal:streamGenerateContent?alt=sse",
                    json.dumps(body).encode(),
                    {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                     "Accept": "text/event-stream", "User-Agent": "antigravity/2.8.0"},
                )
                try:
                    image = self._stream_image(request, is_cancelled, io_timeout=io_timeout)
                    image["model"] = model_id
                    return image
                except HTTPError as exc:
                    status = exc.code
                    exc.close()
                    if status == 429:
                        raise ProviderQuotaError("A conta Google atingiu o limite de geração.") from exc
                    last_error = f"O serviço Google respondeu HTTP {status} para o modelo {model_id}."
                    if status in {400, 404}:
                        continue
                    if status in RETRYABLE_HTTP:
                        continue
                    raise ProviderError(last_error) from exc
                except (URLError, TimeoutError, ConnectionError, IncompleteRead, EOFError, OSError) as exc:
                    last_error = "A conexão com o Google falhou ao gerar a imagem."
                    continue
        raise ProviderError(last_error or "Nenhum modelo de geração de imagem respondeu nesta conta Google.")

    def _stream_image(self, request, cancelled, *, io_timeout=90):
        text_parts = []
        image_mime = None
        image_data = None
        with GOOGLE_HTTP.open(request, timeout=io_timeout) as response:
            if response.headers.get_content_type() != "text/event-stream":
                raise ProviderError("O serviço da IDE não retornou a imagem no formato esperado.")
            for line in response:
                if cancelled():
                    raise ProviderError("Geração de imagem cancelada.")
                if not line.startswith(b"data:"):
                    continue
                data = line[5:].strip()
                if not data or data == b"[DONE]":
                    if data == b"[DONE]":
                        break
                    continue
                packet = json.loads(data)
                payload = packet.get("response", packet)
                feedback = payload.get("promptFeedback") or {}
                if feedback.get("blockReason") and feedback["blockReason"] != "BLOCK_REASON_UNSPECIFIED":
                    raise ProviderError("O Gemini bloqueou a geração desta imagem pelos filtros do serviço.")
                if "error" in payload:
                    err = payload["error"]
                    if isinstance(err, dict) and (err.get("code") == 429
                            or err.get("status") in {"RESOURCE_EXHAUSTED", "RATE_LIMIT_EXCEEDED"}):
                        raise ProviderQuotaError("A conta Google atingiu o limite de geração.")
                    raise ProviderError("O serviço Google interrompeu a geração da imagem.")
                for candidate in payload.get("candidates", [])[:1]:
                    stop = candidate.get("finishReason")
                    if stop and stop not in {"STOP", "FINISH_REASON_UNSPECIFIED"}:
                        raise ProviderError(f"O modelo encerrou a geração de imagem com estado {stop}.")
                    for part in candidate.get("content", {}).get("parts", []):
                        inline = part.get("inlineData") or part.get("inline_data")
                        if isinstance(inline, dict) and isinstance(inline.get("data"), str) and inline["data"]:
                            image_mime = inline.get("mimeType") or inline.get("mime_type") or "image/png"
                            image_data = inline["data"]
                        elif isinstance(part.get("text"), str) and not part.get("thought"):
                            text_parts.append(part["text"])
        if not image_data:
            raise ProviderError("O modelo não retornou nenhuma imagem na resposta.")
        return {"mime": image_mime, "data": image_data, "caption": "".join(text_parts).strip()}
