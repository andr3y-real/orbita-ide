"""Multi-language LSP client with real JSON-RPC servers and fast native fallback.

Supports Python (pylsp / pyright / ast fallback), JS/TS (typescript-language-server / node + regex),
Rust (rust-analyzer), Go (gopls), Java/Kotlin/C/C++ (clangd / workspace symbol index).
Respects ORBITA_LSP_PYTHON=0 to disable Python LSP explicitly.
"""
import ast
import concurrent.futures
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import threading
from urllib.parse import unquote, urlsplit

from local_services import BridgeError

MAX_TEXT = 256 * 1024
MAX_FRAME = 2 * 1024 * 1024
SLOTS = threading.BoundedSemaphore(4)

LANGUAGE_MAP = {
    ".py": ("python", [["pylsp"], ["pyright-langserver", "--stdio"]]),
    ".pyi": ("python", [["pylsp"], ["pyright-langserver", "--stdio"]]),
    ".js": ("javascript", [["typescript-language-server", "--stdio"]]),
    ".jsx": ("javascriptreact", [["typescript-language-server", "--stdio"]]),
    ".mjs": ("javascript", [["typescript-language-server", "--stdio"]]),
    ".ts": ("typescript", [["typescript-language-server", "--stdio"]]),
    ".tsx": ("typescriptreact", [["typescript-language-server", "--stdio"]]),
    ".rs": ("rust", [["rust-analyzer"]]),
    ".go": ("go", [["gopls"]]),
    ".c": ("c", [["clangd"]]),
    ".h": ("c", [["clangd"]]),
    ".cpp": ("cpp", [["clangd"]]),
    ".cc": ("cpp", [["clangd"]]),
    ".hpp": ("cpp", [["clangd"]]),
    ".java": ("java", [["jdtls"]]),
    ".kt": ("kotlin", [["kotlin-language-server"]]),
    ".kts": ("kotlin", [["kotlin-language-server"]]),
}

DEF_PATTERNS = {
    "python": re.compile(r"^\s*(?:async\s+)?(?:def|class)\s+([A-Za-z_][A-Za-z0-9_]*)\b"),
    "javascript": re.compile(r"^\s*(?:export\s+(?:default\s+)?)?(?:async\s+)?(?:function\*?|class|const|let|var|interface|type)\s+([A-Za-z_$][A-Za-z0-9_$]*)\b"),
    "rust": re.compile(r"^\s*(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?(?:fn|struct|enum|trait|type|const|static|mod)\s+([A-Za-z_][A-Za-z0-9_]*)\b"),
    "go": re.compile(r"^\s*(?:func\s+(?:\([^)]+\)\s+)?|type\s+|var\s+|const\s+)([A-Za-z_][A-Za-z0-9_]*)\b"),
    "java": re.compile(r"^\s*(?:public|private|protected|static|final|abstract|synchronized|\s)*(?:class|interface|enum|record|[A-Za-z_<>\[\]]+)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:\(|[{<=])"),
    "kotlin": re.compile(r"^\s*(?:private|public|internal|protected|override|open|data|sealed|suspend|\s)*(?:fun|class|interface|object|val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\b"),
    "c": re.compile(r"^\s*(?:typedef\s+)?(?:struct|enum|union|class)\s+([A-Za-z_][A-Za-z0-9_]*)\b|^\s*[A-Za-z_][A-Za-z0-9_*\s]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\("),
}


def send(stream, **message):
    body = json.dumps({"jsonrpc": "2.0", **message}).encode("utf-8")
    stream.write(f"Content-Length: {len(body)}\r\n\r\n".encode("ascii") + body)
    stream.flush()


def receive(stream):
    length = None
    for _ in range(16):
        line = stream.readline(1024)
        if line == b"\r\n":
            if length is None or not 0 < length <= MAX_FRAME:
                break
            body = stream.read(length)
            if len(body) != length:
                break
            result = json.loads(body)
            if isinstance(result, dict):
                return result
            break
        if not line.endswith(b"\r\n") or b":" not in line:
            break
        name, value = line.split(b":", 1)
        if name.lower() == b"content-length":
            if length is not None:
                break
            length = int(value)
    raise ValueError("Invalid language server response.")


def request(process, identity, method, params=None, *, notifications=None):
    send(process.stdin, id=identity, method=method, params=params)
    while True:
        response = receive(process.stdout)
        if "method" in response and "id" in response:
            send(process.stdin, id=response["id"], error={"code": -32601, "message": "Unsupported method"})
        elif "method" in response:
            if notifications is not None:
                notifications.append(response)
        elif response.get("id") == identity:
            if "error" in response:
                raise ValueError("Language server request failed.")
            return response.get("result")


def hover_text(result):
    contents = result.get("contents") if isinstance(result, dict) else None
    parts = []
    for item in (contents if isinstance(contents, list) else [contents]):
        value = item.get("value") if isinstance(item, dict) else item
        if isinstance(value, str) and value.strip():
            parts.append(value[:8000])
        if len(parts) >= 8:
            break
    return "\n\n".join(parts)[:8000]


def _normalize_locations(result, root):
    if not result:
        return []
    items = result if isinstance(result, list) else [result]
    locations = []
    for item in items[:50]:
        if not isinstance(item, dict):
            continue
        uri = item.get("uri") or item.get("targetUri") or ""
        rng = item.get("range") or item.get("targetSelectionRange") or item.get("targetRange") or {}
        start = rng.get("start") or {}
        parsed = urlsplit(uri)
        if parsed.scheme != "file" or parsed.netloc not in {"", "localhost"}:
            continue
        try:
            rel = Path(unquote(parsed.path)).relative_to(root).as_posix()
        except ValueError:
            continue
        locations.append({
            "path": rel,
            "line": int(start.get("line", 0)),
            "character": int(start.get("character", 0)),
        })
    return locations


def _normalize_symbols(items):
    symbols = []
    for item in items if isinstance(items, list) else ():
        if not isinstance(item, dict):
            continue
        location = item.get("location") or {}
        span = item.get("selectionRange") or item.get("range") or location.get("range") or {}
        start = span.get("start") or {}
        symbols.append({"name": item.get("name", ""), "kind": item.get("kind", "symbol"),
                        "line": start.get("line", 0), "character": start.get("character", 0),
                        "signature": item.get("detail") or item.get("name", ""), "doc": ""})
        symbols.extend(_normalize_symbols(item.get("children")))
    return symbols


def _exchange(process, root, uri, language_id, text, operation, position):
    notes = []
    request(process, 1, "initialize", {
        "processId": os.getpid(),
        "rootUri": root.as_uri(),
        "capabilities": {"general": {"positionEncodings": ["utf-16"]}},
    }, notifications=notes)
    send(process.stdin, method="initialized", params={})
    send(process.stdin, method="textDocument/didOpen", params={"textDocument": {
        "uri": uri, "languageId": language_id, "version": 1, "text": text,
    }})
    if operation == "hover":
        raw = request(process, 2, "textDocument/hover",
                      {"textDocument": {"uri": uri}, "position": position}, notifications=notes)
        out = hover_text(raw)
    elif operation == "definition":
        raw = request(process, 2, "textDocument/definition",
                      {"textDocument": {"uri": uri}, "position": position}, notifications=notes)
        out = _normalize_locations(raw, root)
    elif operation == "references":
        raw = request(process, 2, "textDocument/references",
                      {"textDocument": {"uri": uri}, "position": position,
                       "context": {"includeDeclaration": True}}, notifications=notes)
        out = _normalize_locations(raw, root)
    elif operation == "symbols":
        raw = request(process, 2, "textDocument/documentSymbol",
                      {"textDocument": {"uri": uri}}, notifications=notes)
        out = _normalize_symbols(raw)
    elif operation == "diagnostics":
        raw = request(process, 2, "textDocument/hover",
                      {"textDocument": {"uri": uri}, "position": {"line": 0, "character": 0}},
                      notifications=notes)
        _ = raw
        diags = []
        for note in notes:
            params = note.get("params") or {}
            if note.get("method") == "textDocument/publishDiagnostics" and params.get("uri") == uri:
                diags = params.get("diagnostics") or []
        out = []
        for diagnostic in diags:
            start = (diagnostic.get("range") or {}).get("start") or {}
            severity = {1: "error", 2: "warning", 3: "information", 4: "hint"}
            out.append({"severity": severity.get(diagnostic.get("severity"), "warning"),
                        "line": start.get("line", 0), "character": start.get("character", 0),
                        "message": diagnostic.get("message", "")})
    else:
        raise ValueError(f"Unsupported LSP operation: {operation}")
    send(process.stdin, method="textDocument/didClose", params={"textDocument": {"uri": uri}})
    request(process, 3, "shutdown", notifications=notes)
    send(process.stdin, method="exit")
    return out


def _validate_inputs(workspace, payload, *, require_position=True):
    identity = payload.get("workspace_id") or payload.get("workspace") or payload.get("workspaceId")
    ws = workspace.workspace({"workspace": identity})
    project = payload.get("project_path") or ""
    root = workspace.resolve(ws, project)
    requested = payload.get("path", "")
    if project or payload.get("share"):
        requested = workspace.authorize_task("files.read", {"path": requested}, ws["id"], project)["path"]
    path = workspace.resolve(ws, requested, allow_root=False)
    if not path.is_relative_to(root):
        raise PermissionError("Select a file in the project.")
    if not path.is_file():
        raise ValueError("Select a file.")
    suffix = path.suffix.lower()
    lang_info = LANGUAGE_MAP.get(suffix)
    if not lang_info:
        return ws, root, path, None, None, None, None
    language_id, servers = lang_info
    if language_id == "python" and os.environ.get("ORBITA_LSP_PYTHON") == "0":
        return ws, root, path, "disabled", None, None, None
    text = payload.get("text")
    if text is None:
        text = path.read_text(encoding="utf-8", errors="replace")
    if not isinstance(text, str) or len(text.encode("utf-8")) > MAX_TEXT:
        raise ValueError("Language server text is missing or too large.")
    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    line = payload.get("line", 0)
    character = payload.get("character", 0)
    if require_position:
        if (type(line) is not int or not 0 <= line < len(lines) or type(character) is not int
                or not 0 <= character <= len(lines[line].encode("utf-16-le")) // 2):
            raise ValueError("Invalid language server position.")
    return ws, root, path, language_id, servers, text, (line, character)


def _find_server_cmd(servers, language_id):
    if language_id == "python" and os.environ.get("ORBITA_LSP_PYTHON") == "1":
        return ["pylsp"]
    for cmd in servers:
        if shutil.which(cmd[0]):
            return cmd
    return None


def _symbol_at(text, line, character):
    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    if not 0 <= line < len(lines):
        return ""
    row = lines[line]
    idx = len(row.encode("utf-16-le")[:character * 2].decode("utf-16-le", errors="ignore"))
    start = idx
    while start > 0 and (row[start - 1].isalnum() or row[start - 1] in "_$"):
        start -= 1
    end = idx
    while end < len(row) and (row[end].isalnum() or row[end] in "_$"):
        end += 1
    return row[start:end]


def _lang_family(language_id):
    if language_id in {"javascript", "javascriptreact", "typescript", "typescriptreact"}:
        return "javascript"
    if language_id in {"c", "cpp"}:
        return "c"
    return language_id


def _iter_workspace_files(root, suffix, can_read):
    skip = {".git", "node_modules", "__pycache__", ".venv", "venv", "target", "build", "dist"}
    count = 0
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in skip]
        for fname in filenames:
            p = Path(dirpath) / fname
            related = {".js", ".mjs", ".ts", ".jsx", ".tsx"}
            if (p.suffix.lower() == suffix or (suffix in related and p.suffix.lower() in related)) and can_read(p):
                yield p
                count += 1
                if count >= 400:
                    return


def _python_ast_symbols(text):
    symbols = []
    try:
        tree = ast.parse(text)
    except SyntaxError:
        return symbols
    for node in ast.walk(tree):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            doc = ast.get_docstring(node) or ""
            kind = "class" if isinstance(node, ast.ClassDef) else "function"
            sig = f"{kind} {node.name}"
            if hasattr(node, "args"):
                args = [a.arg for a in node.args.args]
                sig = f"def {node.name}({', '.join(args)})"
            symbols.append({
                "name": node.name,
                "kind": kind,
                "line": max(0, node.lineno - 1),
                "character": max(0, node.col_offset),
                "signature": sig,
                "doc": doc[:500],
            })
    symbols.sort(key=lambda s: s["line"])
    return symbols


def _fallback_symbols(path, language_id, text):
    if language_id == "python":
        syms = _python_ast_symbols(text)
        if syms:
            return syms
    pat = DEF_PATTERNS.get(_lang_family(language_id))
    if not pat:
        return []
    syms = []
    for idx, line in enumerate(text.replace("\r\n", "\n").split("\n")):
        m = pat.match(line)
        if m:
            name = next((g for g in m.groups() if g), "")
            if name:
                syms.append({
                    "name": name,
                    "kind": "symbol",
                    "line": idx,
                    "character": len(line[:line.find(name)].encode("utf-16-le")) // 2,
                    "signature": line.strip()[:160],
                    "doc": "",
                })
    return syms


def _fallback_hover(root, path, language_id, text, line, character, can_read):
    sym = _symbol_at(text, line, character)
    if not sym:
        return ""
    for item in _fallback_symbols(path, language_id, text):
        if item["name"] == sym:
            doc = f"\n\n{item['doc']}" if item["doc"] else ""
            return f"{item['signature']} ({path.name}:{item['line'] + 1}){doc}"
    for candidate in _iter_workspace_files(root, path.suffix.lower(), can_read):
        if candidate == path:
            continue
        try:
            content = candidate.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        if sym not in content:
            continue
        for item in _fallback_symbols(candidate, language_id, content):
            if item["name"] == sym:
                rel = str(candidate.relative_to(root))
                doc = f"\n\n{item['doc']}" if item["doc"] else ""
                return f"{item['signature']} ({rel}:{item['line'] + 1}){doc}"
    return ""


def _fallback_definition(root, path, language_id, text, line, character, can_read):
    sym = _symbol_at(text, line, character)
    if not sym:
        return []
    hits = []
    for item in _fallback_symbols(path, language_id, text):
        if item["name"] == sym:
            hits.append({"path": str(path.relative_to(root)), "line": item["line"], "character": item["character"]})
    if hits:
        return hits
    for candidate in _iter_workspace_files(root, path.suffix.lower(), can_read):
        if candidate == path:
            continue
        try:
            content = candidate.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        if sym not in content:
            continue
        for item in _fallback_symbols(candidate, language_id, content):
            if item["name"] == sym:
                hits.append({"path": str(candidate.relative_to(root)), "line": item["line"], "character": item["character"]})
                if len(hits) >= 20:
                    return hits
    return hits


def _fallback_references(root, path, text, line, character, can_read):
    sym = _symbol_at(text, line, character)
    if not sym:
        return []
    word = re.compile(rf"\b{re.escape(sym)}\b")
    hits = []
    seen = set()

    def scan_file(file_path, content):
        rel = str(file_path.relative_to(root))
        for idx, row in enumerate(content.replace("\r\n", "\n").split("\n")):
            for m in word.finditer(row):
                column = len(row[:m.start()].encode("utf-16-le")) // 2
                key = (rel, idx, column)
                if key not in seen:
                    seen.add(key)
                    hits.append({"path": rel, "line": idx, "character": column, "preview": row.strip()[:140]})
                    if len(hits) >= 50:
                        return True
        return False

    if scan_file(path, text):
        return hits
    for candidate in _iter_workspace_files(root, path.suffix.lower(), can_read):
        if candidate == path:
            continue
        try:
            content = candidate.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        if sym in content and scan_file(candidate, content):
            break
    return hits


def _fallback_diagnostics(path, language_id, text):
    if language_id == "python":
        try:
            ast.parse(text)
            return []
        except SyntaxError as exc:
            return [{
                "severity": "error",
                "line": max(0, (exc.lineno or 1) - 1),
                "character": max(0, (exc.offset or 1) - 1),
                "message": exc.msg,
            }]
    if language_id == "javascript" and shutil.which("node"):
        command = ["node", "--check"]
        if path.suffix.lower() == ".mjs" or re.search(r"^\s*(?:import[ \t]|export\b)", text, re.MULTILINE):
            command.append("--input-type=module")
        try:
            proc = subprocess.run([*command, "-"], input=text, text=True, capture_output=True, timeout=3)
        except (OSError, subprocess.TimeoutExpired):
            return []
        if proc.returncode != 0:
            match = re.search(r"\[stdin\]:(\d+)", proc.stderr)
            row = int(match[1]) - 1 if match else 0
            lines = proc.stderr.splitlines()
            column = lines[2].find("^") if len(lines) > 2 else 0
            message = next((line for line in lines if line.startswith("SyntaxError:")), "Syntax error")
            return [{"severity": "error", "line": row, "character": max(0, column), "message": message}]
    return []


def _run_lsp_or_fallback(workspace, payload, operation, *, require_position=True):
    ws, root, path, language_id, servers, text, pos = _validate_inputs(
        workspace, payload, require_position=require_position)
    if language_id is None:
        return {"status": "unsupported"}
    if language_id == "disabled":
        return {"status": "unavailable"}
    workspace_root = workspace.resolve(ws)

    def can_read(candidate):
        try:
            relative = candidate.relative_to(workspace_root).as_posix()
            valid = workspace.resolve(ws, relative, allow_root=False)
            if payload.get("project_path") or payload.get("share"):
                workspace.authorize_task("files.read", {"path": relative}, ws["id"], payload.get("project_path", ""))
            return valid.is_file() and valid.stat().st_size <= MAX_TEXT
        except (OSError, ValueError):
            return False

    def locations(items):
        for item in items:
            try:
                candidate = root / item["path"]
                relative = candidate.relative_to(workspace_root).as_posix()
                if not can_read(candidate):
                    continue
                if operation == "references" and "preview" not in item and candidate.stat().st_size <= MAX_TEXT:
                    source = text if candidate == path else candidate.read_text(encoding="utf-8", errors="replace")
                    lines = source.splitlines()
                    row = item["line"]
                    if 0 <= row < len(lines):
                        item["preview"] = lines[row].strip()[:140]
            except (OSError, ValueError):
                continue
            yield {**item, "path": relative}

    cmd = _find_server_cmd(servers, language_id)
    if cmd is not None:
        if not SLOTS.acquire(blocking=False):
            raise BridgeError(503, "lsp_busy", "Language server is busy.")
        try:
            try:
                process = subprocess.Popen(cmd, cwd=root, stdin=subprocess.PIPE,
                                           stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            except FileNotFoundError:
                process = None
            if process is not None:
                with process, concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
                    job = pool.submit(_exchange, process, root, path.as_uri(), language_id,
                                      text, operation, {"line": pos[0], "character": pos[1]})
                    try:
                        result = job.result(timeout=5)
                        process.wait(timeout=0.5)
                        if operation == "hover":
                            return {"status": "ok", "text": result}
                        if operation in {"definition", "references"}:
                            return {"status": "ok", "locations": list(locations(result))}
                        if result or operation != "diagnostics":
                            return {"status": "ok", operation: result}
                    except (concurrent.futures.TimeoutError, subprocess.TimeoutExpired) as exc:
                        raise BridgeError(504, "lsp_timeout", "Language server timed out.") from exc
                    except (OSError, ValueError) as exc:
                        if os.environ.get("ORBITA_LSP_PYTHON") == "1" and language_id == "python":
                            raise BridgeError(502, "lsp_error", "Language server did not respond correctly.") from exc
                    finally:
                        if process.poll() is None:
                            process.kill()
        finally:
            SLOTS.release()

    if language_id == "python" and os.environ.get("ORBITA_LSP_PYTHON") == "1":
        return {"status": "unavailable"}

    line, character = pos
    if operation == "hover":
        return {"status": "ok", "engine": "native",
                "text": _fallback_hover(root, path, language_id, text, line, character, can_read)}
    if operation == "definition":
        return {"status": "ok", "engine": "native",
                "locations": list(locations(_fallback_definition(root, path, language_id, text, line, character, can_read)))}
    if operation == "references":
        return {"status": "ok", "engine": "native",
                "locations": list(locations(_fallback_references(root, path, text, line, character, can_read)))}
    if operation == "diagnostics":
        return {"status": "ok", "engine": "native",
                "diagnostics": _fallback_diagnostics(path, language_id, text)}
    if operation == "symbols":
        return {"status": "ok", "engine": "native",
                "symbols": _fallback_symbols(path, language_id, text)}
    raise ValueError(f"Unsupported LSP operation: {operation}")


def hover(workspace, payload):
    return _run_lsp_or_fallback(workspace, payload, "hover", require_position=True)


def definition(workspace, payload):
    return _run_lsp_or_fallback(workspace, payload, "definition", require_position=True)


def references(workspace, payload):
    return _run_lsp_or_fallback(workspace, payload, "references", require_position=True)


def diagnostics(workspace, payload):
    return _run_lsp_or_fallback(workspace, payload, "diagnostics", require_position=False)


def symbols(workspace, payload):
    return _run_lsp_or_fallback(workspace, payload, "symbols", require_position=False)
