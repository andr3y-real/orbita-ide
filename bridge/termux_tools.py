"""Termux filesystem navigation and shell execution tools for the Órbita agent."""

import os
from pathlib import Path
import shutil
import subprocess
import unicodedata

from workspace_ops import SKIP_WALK, blocked_segment, redact_terminal_output

MAX_READ_BYTES = 1_048_576
MAX_SHELL_OUTPUT = 120_000
MAX_FIND_SCAN = 15_000
MAX_FIND_RESULTS = 300
MAX_LS_ENTRIES = 500


def _normalize(value):
    norm = unicodedata.normalize("NFKD", value.casefold())
    return "".join(ch for ch in norm if not unicodedata.combining(ch))


def resolve_termux_path(raw_path, *, default_dir=None, check_blocked=True):
    base = Path(default_dir).expanduser() if default_dir else Path.home()
    if not isinstance(raw_path, str):
        raise ValueError("O caminho precisa ser texto.")
    if "\x00" in raw_path:
        raise ValueError("Caminho inválido.")
    cleaned = raw_path.strip()
    if not cleaned or cleaned == "~":
        target = Path.home()
    elif cleaned.startswith("~/"):
        target = Path.home() / cleaned[2:]
    else:
        candidate = Path(cleaned)
        target = candidate if candidate.is_absolute() else (base / candidate)
    resolved = target.resolve(strict=False)
    if check_blocked and any(blocked_segment(part) for part in resolved.parts):
        raise PermissionError("Caminho protegido fora do acesso autorizado.")
    return resolved


def termux_ls(path="", *, default_dir=None):
    target = resolve_termux_path(path or "~", default_dir=default_dir)
    if not target.exists():
        raise FileNotFoundError(f"Pasta não encontrada: {target}")
    if not target.is_dir():
        raise ValueError(f"Não é uma pasta: {target}")
    items = []
    for entry in target.iterdir():
        if blocked_segment(entry.name):
            continue
        try:
            is_dir = entry.is_dir()
            size = None if is_dir else entry.stat().st_size
        except OSError:
            continue
        items.append({
            "name": entry.name,
            "kind": "directory" if is_dir else "file",
            "size": size,
            "path": str(entry),
        })
    items.sort(key=lambda item: (0 if item["kind"] == "directory" else 1, item["name"].casefold()))
    return {
        "path": str(target),
        "entries": items[:MAX_LS_ENTRIES],
        "truncated": len(items) > MAX_LS_ENTRIES,
    }


def termux_read(path, *, start_line=1, end_line=200, default_dir=None):
    if not isinstance(path, str) or not path.strip():
        raise ValueError("Informe o caminho do arquivo.")
    target = resolve_termux_path(path, default_dir=default_dir)
    if not target.exists():
        raise FileNotFoundError(f"Arquivo não encontrado: {target}")
    if target.is_dir():
        raise ValueError(f"O caminho é uma pasta, use termux_ls: {target}")
    size = target.stat().st_size
    if size > MAX_READ_BYTES:
        raise ValueError(f"Arquivo muito grande ({size} bytes). Use termux_shell com head/tail/grep.")
    raw = target.read_bytes()
    if b"\x00" in raw[:4096]:
        raise ValueError("Arquivo binário não pode ser lido como texto.")
    lines = raw.decode("utf-8", errors="replace").splitlines()
    total = len(lines)
    start = max(1, int(start_line or 1))
    end = int(end_line or (start + 199))
    if end < start:
        end = start
    end = min(total, start + 399, end)
    snippet = "\n".join(f"{idx}: {lines[idx - 1]}" for idx in range(start, end + 1))
    return {
        "path": str(target),
        "total_lines": total,
        "start_line": start,
        "end_line": end,
        "truncated": end < total,
        "text": snippet,
    }


def termux_find(path="", query="", *, default_dir=None):
    if not isinstance(query, str) or not query.strip():
        raise ValueError("Informe o termo de busca para procurar arquivos.")
    root = resolve_termux_path(path or "~", default_dir=default_dir)
    if not root.exists():
        raise FileNotFoundError(f"Pasta não encontrada: {root}")
    if not root.is_dir():
        raise ValueError(f"Não é uma pasta: {root}")
    needle = _normalize(query.strip())
    matches = []
    scanned = 0
    for current, dirs, files in os.walk(root, followlinks=False):
        dirs[:] = sorted(
            d for d in dirs
            if d not in SKIP_WALK and not blocked_segment(d)
        )
        for d in dirs:
            scanned += 1
            if needle in _normalize(d):
                full = Path(current) / d
                matches.append({"name": d, "kind": "directory", "path": str(full)})
                if len(matches) >= MAX_FIND_RESULTS:
                    return {"root": str(root), "query": query, "matches": matches, "truncated": True}
            if scanned >= MAX_FIND_SCAN:
                return {"root": str(root), "query": query, "matches": matches, "truncated": True}
        for f in sorted(files):
            if blocked_segment(f):
                continue
            scanned += 1
            if needle in _normalize(f):
                full = Path(current) / f
                try:
                    size = full.stat().st_size
                except OSError:
                    size = None
                matches.append({"name": f, "kind": "file", "size": size, "path": str(full)})
                if len(matches) >= MAX_FIND_RESULTS:
                    return {"root": str(root), "query": query, "matches": matches, "truncated": True}
            if scanned >= MAX_FIND_SCAN:
                return {"root": str(root), "query": query, "matches": matches, "truncated": True}
    return {"root": str(root), "query": query, "matches": matches, "truncated": False}


def termux_shell(command, cwd="", *, default_dir=None, timeout=120):
    if not isinstance(command, str) or not command.strip() or "\x00" in command:
        raise ValueError("Informe um comando válido para executar no Termux.")
    if len(command) > 16_000:
        raise ValueError("Comando muito longo.")
    work_dir = resolve_termux_path(cwd or "~", default_dir=default_dir, check_blocked=False)
    if not work_dir.exists() or not work_dir.is_dir():
        raise FileNotFoundError(f"Diretório de trabalho não encontrado: {work_dir}")
    bash = shutil.which("bash")
    shell = bash or shutil.which("sh") or "/system/bin/sh"
    flag = "-lc" if bash else "-c"
    env = os.environ.copy()
    env.setdefault("HOME", str(Path.home()))
    env.setdefault("TERM", "xterm-256color")
    try:
        proc = subprocess.run(
            [shell, flag, command],
            cwd=str(work_dir),
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=timeout,
        )
        raw = proc.stdout or b""
        truncated = len(raw) > MAX_SHELL_OUTPUT
        if truncated:
            raw = raw[:MAX_SHELL_OUTPUT]
        output = redact_terminal_output(raw).decode("utf-8", errors="replace")
        return {
            "exit_code": proc.returncode,
            "cwd": str(work_dir),
            "output": output,
            "truncated": truncated,
            "timed_out": False,
        }
    except subprocess.TimeoutExpired as exc:
        raw = exc.stdout or b""
        if len(raw) > MAX_SHELL_OUTPUT:
            raw = raw[:MAX_SHELL_OUTPUT]
        output = redact_terminal_output(raw).decode("utf-8", errors="replace")
        return {
            "exit_code": -1,
            "cwd": str(work_dir),
            "output": output,
            "error": f"Comando excedeu o tempo limite de {timeout}s.",
            "timed_out": True,
        }
