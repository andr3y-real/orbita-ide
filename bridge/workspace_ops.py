"""Local, permission-scoped Termux operations used by the Órbita bridge."""

from collections import deque
from contextlib import contextmanager
from contextvars import ContextVar
from datetime import datetime, timezone
from pathlib import Path, PurePosixPath
import base64
import ctypes
import difflib
import errno
import fcntl
import fnmatch
import hashlib
import http.client
import ipaddress
import io
import json
import mimetypes
import os
import pty
import re
import shutil
import shlex
import signal
import socket
import sqlite3
import stat
import struct
import subprocess
import sys
import tarfile
import tempfile
import termios
import threading
import time
import unicodedata
from urllib import error as urlerror
from urllib import parse as urlparse
from urllib import request as urlrequest
from uuid import uuid4
from zipfile import BadZipFile, ZipFile, ZIP_DEFLATED

from project_preview import ProjectPreview, STATIC_TYPES, standalone_preview_mime
from project_recipes import discover


CHAT_HOME = "_chat-home"
MODES = {"observer", "collaborative", "autonomous"}
FILE_LEVELS = {"private": 0, "read": 1, "edit": 2, "manage": 3, "delete": 4}
KINDS = {"Android", "Python", "Web", "Escrita", "Audiovisual", "Remoto", "Geral"}
READ_LIMIT = 1_048_576
LOG_LIMIT = 4 * 1024 * 1024
ARCHIVE_LIMIT = 512 * 1024 * 1024
ARCHIVE_MEMBERS = 12_000
MAX_SCAN = 25_000
BLOCKED = {".git", ".ssh", ".gnupg", ".codex", ".hermes", ".gemini",
           "credentials.json", "google-services.json", "keystore.properties", "local.properties",
           "signing", "id_rsa", "id_ed25519", "id_ecdsa"}
SKIP_WALK = {"node_modules", "__pycache__", ".venv", ".gradle", ".cache"}
CHAT_FOLDER_SKIP = SKIP_WALK | {"build", "dist", "target", "venv", "env", "out", "bin", "obj"}
FOLDER_SCAN_SLICE = 1.25
FOLDER_CURSOR_TTL = 120
TEXT_TYPES = {".txt", ".md", ".markdown", ".java", ".kt", ".py", ".js", ".jsx",
              ".ts", ".tsx", ".html", ".css", ".json", ".jsonl", ".yaml", ".yml", ".xml",
              ".csv", ".log", ".sh", ".toml", ".properties", ".rs", ".c", ".cpp", ".h",
              ".sql", ".gradle", ".go", ".vue", ".tex", ".srt", ".vtt", ".ipynb",
              ".pyi", ".mjs", ".cc", ".hpp", ".kts"}
STOP_WORDS = {"aquele", "aquela", "arquivo", "arquivos", "como", "contendo", "conteudo",
              "encontre", "escrevi", "existe", "menciona", "mencionam", "mostra", "palavra",
              "para", "procura", "sobre", "tenho", "todos", "uma", "umas", "versao"}
ACTOR = ContextVar("orbita_workspace_actor", default="user")
PRIVATE_PATHS = ContextVar("orbita_workspace_private_paths", default=())

TERMINAL_COLOR = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]")
PREVIEW_PORT = re.compile(
    r"(?:\b(?:localhost|127\.0\.0\.1|0\.0\.0\.0):|\bPORT\s*=\s*|"
    r"\b(?:Serving HTTP|listening|running|started)[^\r\n]{0,140}\bport\s+)([0-9]{1,5})(?![0-9])",
    re.IGNORECASE,
)


SENSITIVE_LINE = re.compile(
    rb"(?im)^(\s*(?:export[ \t]+)?[A-Z0-9_]*(?:TOKEN|PASSWORD|PASSWD|SECRET|API_KEY|KS_PASS|KEY_PASS)"
    rb"[A-Z0-9_]*[ \t]*=[ \t]*)[^\r\n]+"
)
AUTH_VALUE = re.compile(rb"(?i)(\bAuthorization[ \t]*:[ \t]*Bearer[ \t]+)[A-Z0-9._~+/-]+")


def redact_terminal_output(output):
    output = SENSITIVE_LINE.sub(rb"\1[oculto]", output)
    return AUTH_VALUE.sub(rb"\1[oculto]", output)


def loopback_ready(port, timeout=.12):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=timeout):
            return True
    except OSError:
        return False


ACTIONS = {
    "workspace.overview": "overview",
    "workspace.list": "list_workspaces",
    "workspace.create": "create_workspace",
    "workspace.update": "update_workspace",
    "workspace.metrics": "metrics",
    "workspace.audit": "audit",
    "workspace.preview": "preview",
    "workspace.preview.file": "preview_file",
    "workspace.recipe.suggest": "suggest_recipe",
    "workspace.run.suggest": "suggest_run",
    "workspace.environments": "list_workspaces",
    "workspace.terminal.start": "start_terminal",
    "workspace.terminal.input": "input_process",
    "workspace.terminal.resize": "resize_process",
    "workspace.terminal.rename": "rename_process",
    "workspace.terminal.poll": "poll_process",
    "workspace.terminal.stop": "stop_process",
    "workspace.terminal.interrupt": "interrupt_process",
    "workspace.terminal.list": "list_processes",
    "workspace.git.status": "git_status",
    "workspace.git.diff": "git_diff",
    "workspace.git.commit": "git_commit",
    "workspace.git.stage": "git_stage",
    "workspace.git.branches": "git_branches",
    "workspace.git.checkout": "git_checkout",
    "workspace.git.branch": "git_branch",
    "workspace.git.sync": "git_sync",
    "workspace.build.start": "start_build",
    "workspace.build.list": "list_builds",
    "workspace.build.artifact": "build_artifact",
    "workspace.test.start": "start_test",
    "workspace.run.start": "start_run",
    "workspace.run.list": "list_processes",
    "workspace.run.stop": "stop_process",
    "workspace.download.start": "start_download",
    "workspace.download.list": "list_downloads",
    "workspace.download.pause": "pause_process",
    "workspace.download.resume": "resume_process",
    "workspace.download.stop": "stop_process",
    "files.list": "list_files",
    "files.read": "read_file",
    "files.read_image": "read_image",
    "files.attachment": "attachment",
    "files.write": "write_file",
    "files.diff": "diff_file",
    "files.review": "review_edit",
    "files.mkdir": "mkdir",
    "files.rename": "rename",
    "files.move": "move",
    "files.copy": "copy",
    "files.archive": "archive",
    "files.archive.list": "inspect_archive",
    "files.extract": "extract",
    "files.download": "start_download",
    "files.trash": "trash",
    "files.trash.list": "list_trash",
    "files.restore": "restore",
    "files.purge": "purge",
    "files.search": "search",
    "files.plan": "organize_plan",
    "files.organize": "organize",
    "files.favorite": "favorite",
    "files.history": "history",
    "files.cleanup": "cleanup_plan",
    "files.rules.list": "list_rules",
    "files.rules.save": "save_rule",
    "files.rules.delete": "delete_rule",
    "files.permissions.list": "list_permissions",
    "files.permissions.set": "set_permission",
    "files.permissions.delete": "delete_permission",
}

PTY_EXEC = """import fcntl,os,sys,termios
fcntl.ioctl(0,termios.TIOCSCTTY,0)
os.execvpe(sys.argv[1],sys.argv[1:],os.environ)
"""

DOWNLOAD_SCRIPT = """import os,sys
sys.path.insert(0,sys.argv[1])
from workspace_ops import download_file
download_file(sys.argv[2],sys.argv[3],int(sys.argv[4]),sys.argv[5])
"""


def now():
    return int(time.time())


def blocked_segment(name):
    name = name.casefold()
    return (name in BLOCKED or name == ".env" or name.startswith((".env.", ".orbita-"))
            or name.endswith((".p12", ".jks", ".keystore", ".pem", ".key", ".pk8"))
            or bool(re.search(r"(?:credentials|secrets|token)(?:[._-].*)?\.(json|yaml|yml|toml|txt)$", name)))


def relative_parts(value):
    if not isinstance(value, str):
        raise ValueError("The path must be text.")
    if "\x00" in value or "\\" in value or value.startswith("/"):
        raise ValueError("Use a path relative to the environment.")
    raw = value.split("/")
    if any(part == ".." or blocked_segment(part) for part in raw):
        raise PermissionError("Path outside authorized access.")
    return tuple(part for part in raw if part and part != ".")


def clean_text(value, label, maximum=120):
    if not isinstance(value, str) or not value.strip() or len(value) > maximum or "\x00" in value:
        raise ValueError(f"{label} invalid.")
    return value.strip()


def bounded_count(value, default, high):
    try:
        return max(1, min(high, int(default if value is None else value)))
    except (TypeError, ValueError) as exc:
        raise ValueError("Invalid limit.") from exc


def confirm(payload):
    if payload.get("confirm") is not True:
        raise PermissionError("This operation needs your confirmation.")


def age_text(epoch):
    return datetime.fromtimestamp(epoch, tz=timezone.utc).isoformat()


def clean_search(value):
    norm = unicodedata.normalize("NFKD", value.casefold())
    return "".join(char for char in norm if not unicodedata.combining(char))


def copy_limited(source, target, limit):
    copied = 0
    while True:
        block = source.read(128 * 1024)
        if not block:
            return copied
        copied += len(block)
        if copied > limit:
            raise ValueError("The content exceeds the permitted limit.")
        target.write(block)


def move_without_overwrite(source, target):
    """Publish a move into a free name, including on Android's Python build."""
    rename = getattr(ctypes.CDLL(None, use_errno=True), "renameat2", None)
    if rename is not None:
        rename.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
        rename.restype = ctypes.c_int
        if rename(-100, os.fsencode(source), -100, os.fsencode(target), 1) == 0:
            return
        error = ctypes.get_errno()
        if error not in {errno.ENOSYS, errno.EOPNOTSUPP, errno.EINVAL}:
            raise OSError(error, os.strerror(error), target)
    if source.is_file() and hasattr(os, "link"):
        os.link(source, target)
        source.unlink()
        return
    raise OSError(errno.EOPNOTSUPP, "Storage does not allow moving without replacing the destination.", target)


def public_addresses(host, port):
    try:
        addresses = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except OSError as exc:
        raise ValueError("I couldn't resolve the download address.") from exc
    if not addresses or any(not ipaddress.ip_address(item[4][0].split("%")[0]).is_global for item in addresses):
        raise PermissionError("The download destination needs a public address.")
    return addresses


def public_http_url(url):
    parsed = urlparse.urlsplit(url)
    if (parsed.scheme not in {"http", "https"} or not parsed.hostname
            or parsed.username or parsed.password):
        raise ValueError("Use a HTTP or HTTPS address without credentials.")
    public_addresses(parsed.hostname, parsed.port or (443 if parsed.scheme == "https" else 80))
    return parsed


def public_connect(address, timeout=socket._GLOBAL_DEFAULT_TIMEOUT, source_address=None):
    error = None
    # Validate and connect to the same numerical addresses. DNS cannot replace a
    # checked public address with a loopback/private destination before connect.
    for family, kind, protocol, _, target in public_addresses(*address):
        sock = socket.socket(family, kind, protocol)
        try:
            if timeout is not socket._GLOBAL_DEFAULT_TIMEOUT:
                sock.settimeout(timeout)
            if source_address:
                sock.bind(source_address)
            sock.connect(target)
            return sock
        except OSError as exc:
            error = exc
            sock.close()
    raise OSError("The download server did not respond.") from error


class PublicHTTP(http.client.HTTPConnection):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._create_connection = public_connect


class PublicHTTPS(http.client.HTTPSConnection):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._create_connection = public_connect


class DownloadHTTPHandler(urlrequest.HTTPHandler):
    def http_open(self, request):
        return self.do_open(PublicHTTP, request)


class DownloadHTTPSHandler(urlrequest.HTTPSHandler):
    def https_open(self, request):
        return self.do_open(PublicHTTPS, request, context=self._context)


class DownloadRedirect(urlrequest.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, new_url):
        public_http_url(new_url)
        return super().redirect_request(request, fp, code, message, headers, new_url)


def download_file(url, path, limit, checksum=""):
    """Child entry point. Never print URLs, credentials, or downloaded contents."""
    try:
        public_http_url(url)
        opener = urlrequest.build_opener(urlrequest.ProxyHandler({}), DownloadRedirect(),
                                         DownloadHTTPHandler(), DownloadHTTPSHandler())
        req = urlrequest.Request(url, headers={"User-Agent": "Orbita-Workspace/1"})
        with opener.open(req, timeout=35) as response, open(path, "xb") as file:
            declared = response.headers.get("Content-Length")
            if declared and int(declared) > limit:
                raise ValueError("The content exceeds the download limit.")
            finished = copy_limited(response, file, limit)
            file.flush()
            os.fsync(file.fileno())
        if checksum:
            with open(path, "rb") as file:
                if hashlib.file_digest(file, "sha256").hexdigest() != checksum.lower():
                    print("Download rejected · SHA-256 different from expected", file=sys.stderr)
                    raise SystemExit(1)
        print(f"Download completo · {finished} bytes")
    except urlerror.HTTPError as exc:
        print(f"Download rejected by source · HTTP {exc.code}", file=sys.stderr)
        raise SystemExit(1) from None
    except (OSError, ValueError, PermissionError):
        print("Failed to download or content above the authorized limit.", file=sys.stderr)
        raise SystemExit(1) from None


class WorkspaceOps:
    def __init__(self, state_directory, roots=None, *, chat_output=None):
        self.chat_output = Path(chat_output).resolve(strict=True) if chat_output is not None else None
        self.state = Path(state_directory).resolve()
        self.state.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.snapshots = self.state / "versions"
        self.logs = self.state / "process-logs"
        self.artifacts = self.state / "build-artifacts"
        self.snapshots.mkdir(mode=0o700, exist_ok=True)
        self.logs.mkdir(mode=0o700, exist_ok=True)
        self.artifacts.mkdir(mode=0o700, exist_ok=True)
        self.db = self.state / "workspace.sqlite"
        self.lock = threading.RLock()
        self.processes = {}
        self.previews = {}
        self.folder_searches = {}
        self.capture_threads = set()
        self.closed = threading.Event()
        if roots is None:
            roots = {"launcher": Path(__file__).resolve().parent.parent}
            if "ORBITA_WORKSPACE_ROOTS" in os.environ:
                declared_roots = json.loads(os.environ["ORBITA_WORKSPACE_ROOTS"])
                if not isinstance(declared_roots, dict):
                    raise ValueError("ORBITA_WORKSPACE_ROOTS must be a JSON object.")
                roots.update(declared_roots)
        self.roots = {}
        for key, value in roots.items():
            key = clean_text(key, "Directory identifier", 70)
            if key == CHAT_HOME:
                raise ValueError("This identifier is reserved for conversation folders.")
            root = Path(value).expanduser().resolve(strict=True)
            if not root.is_dir() or root == Path("/"):
                raise ValueError("Authorize a specific folder for the environment.")
            self.roots[key] = root
        if not self.roots:
            raise ValueError("Workspace needs an authorized folder.")
        chat_files = self.state.parent / "chat-files"
        chat_files.mkdir(mode=0o700, exist_ok=True)
        if chat_files.is_symlink() or chat_files.resolve() != chat_files:
            raise ValueError("The chat files folder must be inside the Workspace.")
        self.roots["chat-files"] = chat_files
        with self.connection() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS workspace(
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, root TEXT NOT NULL, path TEXT NOT NULL,
                    kind TEXT NOT NULL, mode TEXT NOT NULL, settings TEXT NOT NULL,
                    created INTEGER NOT NULL, updated INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS favorites(
                    workspace TEXT NOT NULL, path TEXT NOT NULL, PRIMARY KEY(workspace,path)
                );
                CREATE TABLE IF NOT EXISTS revisions(
                    id TEXT PRIMARY KEY, workspace TEXT NOT NULL, path TEXT NOT NULL,
                    action TEXT NOT NULL, created INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS events(
                    id INTEGER PRIMARY KEY, workspace TEXT, action TEXT NOT NULL,
                    details TEXT NOT NULL, created INTEGER NOT NULL, actor TEXT NOT NULL DEFAULT 'user'
                );
                CREATE TABLE IF NOT EXISTS processes(
                    id TEXT PRIMARY KEY, workspace TEXT NOT NULL, kind TEXT NOT NULL,
                    title TEXT NOT NULL, path TEXT NOT NULL, status TEXT NOT NULL,
                    exit_code INTEGER, started INTEGER NOT NULL, finished INTEGER,
                    port INTEGER, destination TEXT, total INTEGER
                );
                CREATE TABLE IF NOT EXISTS interactive_chat_runs(
                    process_id TEXT PRIMARY KEY
                );
                CREATE TABLE IF NOT EXISTS rules(
                    id TEXT PRIMARY KEY, workspace TEXT NOT NULL, source TEXT NOT NULL,
                    extension TEXT NOT NULL, destination TEXT NOT NULL, enabled INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS file_permissions(
                    workspace TEXT NOT NULL, path TEXT NOT NULL, access TEXT NOT NULL,
                    local_only INTEGER NOT NULL, PRIMARY KEY(workspace,path)
                );
                CREATE TABLE IF NOT EXISTS build_artifacts(
                    id TEXT PRIMARY KEY, process TEXT NOT NULL, path TEXT NOT NULL,
                    name TEXT NOT NULL, size INTEGER NOT NULL, saved INTEGER NOT NULL
                );
            """)
            db.execute("UPDATE processes SET status='interrupted', finished=? WHERE status IN ('running','paused','stopping')", (now(),))
            for key in self.roots:
                name = ("Chat archives" if key == "chat-files" else
                        "Workspace Principal" if key == next(iter(self.roots)) else key)
                kind = "Android" if key == "launcher" else "Geral"
                db.execute("INSERT OR IGNORE INTO workspace VALUES (?,?,?,?,?,?,?,?,?)",
                           (key, name, key, "", kind, "collaborative", "{}", now(), now()))
        if self.chat_output is not None:
            self.roots[CHAT_HOME] = self.chat_output
        self.rules_worker = threading.Thread(target=self.run_rules, name="orbita-workspace-rules", daemon=True)
        self.rules_worker.start()

    @contextmanager
    def connection(self):
        db = sqlite3.connect(self.db, timeout=8)
        db.row_factory = sqlite3.Row
        try:
            with db:
                yield db
        finally:
            db.close()

    def close(self):
        self.closed.set()
        with self.lock:
            sessions = list(self.processes.values())
            threads = list(self.capture_threads)
            previews = list(self.previews.values())
            self.previews.clear()
            folder_scans = list(self.folder_searches.values())
            self.folder_searches.clear()
        for _, _, _, scan in folder_scans:
            scan.close()
        for preview in previews:
            preview.close()
        for session in sessions:
            self.signal_session(session, signal.SIGCONT)
            self.signal_session(session, signal.SIGTERM)
        for session in sessions:
            try:
                session["child"].wait(timeout=1)
            except subprocess.TimeoutExpired:
                self.signal_session(session, signal.SIGKILL)
        for thread in threads:
            if thread is not threading.current_thread():
                thread.join(timeout=2)

    def handle(self, action, payload):
        if not isinstance(payload, dict):
            raise ValueError("The request must be an object.")
        if action.startswith(("terminal.", "git.", "build.", "run.", "download.")):
            action = f"workspace.{action}"
        handler = ACTIONS.get(action)
        if handler is None:
            raise ValueError("Workspace operation unknown.")
        return getattr(self, handler)(payload)

    def workspace(self, payload, write=False):
        identity = payload.get("workspace") or payload.get("workspaceId") or next(iter(self.roots))
        if not isinstance(identity, str):
            raise ValueError("Invalid environment.")
        with self.connection() as db:
            row = db.execute("SELECT * FROM workspace WHERE id=?", (identity,)).fetchone()
        if row is None or row["root"] not in self.roots:
            raise FileNotFoundError("Environment unavailable.")
        if write and row["mode"] == "observer":
            raise PermissionError("The environment is in observer mode.")
        return row

    def resolve(self, ws, value="", must_exist=True, allow_root=True):
        parts = relative_parts(value)
        if not parts and not allow_root:
            raise PermissionError("Select an item within the room.")
        root = self.roots[ws["root"]]
        current = root
        for part in relative_parts(ws["path"]) + parts:
            current /= part
            if current.is_symlink():
                raise PermissionError("Symbolic links are not part of authorized access.")
        # The working state can be under a granted parent. It is private to the bridge.
        private_state = self.state.parent if ws["root"] == CHAT_HOME else self.state
        if current.is_relative_to(private_state) or not current.is_relative_to(root):
            raise PermissionError("The folder belongs to the private state of the bridge.")
        if must_exist and not current.exists():
            raise FileNotFoundError("The selected item does not exist.")
        return current

    def entry(self, ws, path, favorites=None):
        metadata = path.lstat()
        base = self.resolve(ws)
        relative = path.relative_to(base).as_posix()
        relative = "" if relative == "." else relative
        regular_file = stat.S_ISREG(metadata.st_mode)
        result = {"name": path.name, "path": relative, "kind": "directory" if stat.S_ISDIR(metadata.st_mode) else "file",
                "size": metadata.st_size if regular_file else None,
                "modified": int(metadata.st_mtime), "modifiedAt": age_text(metadata.st_mtime),
                "favorite": relative in (favorites or ())}
        if regular_file and (mime := standalone_preview_mime(path)):
            result["preview_mime"] = mime
        return result

    def event(self, ws, action, fields, actor=None):
        with self.connection() as db:
            db.execute("INSERT INTO events(workspace,action,details,created,actor) VALUES (?,?,?,?,?)",
                       (ws["id"], action, json.dumps(fields, ensure_ascii=False), now(), actor or ACTOR.get()))
            db.execute("UPDATE workspace SET updated=? WHERE id=?", (now(), ws["id"]))

    def workspace_row(self, row):
        data = dict(row)
        data["settings"] = json.loads(row["settings"])
        data["absolutePath"] = str(self.resolve(row, must_exist=False))
        return data

    def overview(self, payload):
        selected = {"workspace": payload["workspace"]} if payload.get("workspace") else {}
        processes = self.list_processes({**selected, "limit": 12})
        return {
            **self.list_workspaces(payload), **processes,
            **self.metrics(payload), **self.audit({**selected, "limit": 12}),
            "connections": [{"kind": "loopback", "port": item["port"],
                             "url": f"http://127.0.0.1:{item['port']}"}
                            for item in processes["processes"]
                            if item["port"] and item["status"] == "running"],
        }

    def list_workspaces(self, payload):
        with self.connection() as db:
            rows = db.execute("SELECT * FROM workspace ORDER BY (id = 'chat-files'), updated DESC, name").fetchall()
        workspaces = []
        for row in rows:
            if row["root"] in self.roots and row["root"] != CHAT_HOME:
                try:
                    workspaces.append(self.workspace_row(row))
                except PermissionError:
                    continue
        roots = [{"id": key, "name": key, "path": str(path)} for key, path in self.roots.items() if key != CHAT_HOME]
        return {"workspaces": workspaces, "roots": roots}

    def project_rules(self, workspace, directory=""):
        if not workspace:
            return ""
        try:
            scoped = self.authorize_task("files.read", {"path": "ORBITA.md"}, workspace, directory or "")
            record = self.workspace(scoped)
            path = self.resolve(record, scoped["path"], allow_root=False)
            with path.open("rb") as stream:
                return stream.read(20000).decode("utf-8", errors="replace").strip()
        except (FileNotFoundError, PermissionError, IsADirectoryError, ValueError):
            return ""

    def chat_folder(self, path):
        if CHAT_HOME not in self.roots:
            raise FileNotFoundError("Termux home folder is unavailable.")
        parts = relative_parts(path)
        if any(part.startswith(".") for part in parts):
            raise PermissionError("Choose a visible folder from your home folder.")
        path = "/".join(parts)
        identifier = "chat-folder-" + hashlib.sha256(path.encode()).hexdigest()[:24]
        directory = self.resolve({"root": CHAT_HOME, "path": path})
        if not directory.is_dir():
            raise FileNotFoundError("The selected folder does not exist.")
        return identifier, path, directory

    def walk_chat_folders(self, directory, recursive):
        queue = deque([directory])
        while queue:
            current = queue.popleft()
            try:
                if current.resolve(strict=True) != current:
                    continue
                with os.scandir(current) as entries:
                    for item in entries:
                        name = item.name
                        try:
                            child = Path(item.path)
                            visible = (not name.startswith(".") and name.casefold() not in CHAT_FOLDER_SKIP
                                       and "\\" not in name and not blocked_segment(name)
                                       and not child.is_relative_to(self.state.parent)
                                       and item.is_dir(follow_symlinks=False))
                        except OSError:
                            visible = False
                        if visible:
                            if recursive:
                                queue.append(child)
                            yield {"name": name, "path": child.relative_to(self.chat_output).as_posix()}
                        else:
                            yield None
            except OSError:
                continue

    def chat_folders(self, path, query="", cursor=None):
        _, path, directory = self.chat_folder(path)
        query = (query or "").strip()
        needle = clean_search(query.removeprefix("~/").strip("/"))
        now_scan = time.monotonic()
        with self.lock:
            for key, (_, _, used, scan) in list(self.folder_searches.items()):
                if now_scan - used > FOLDER_CURSOR_TTL:
                    self.folder_searches.pop(key)
                    scan.close()
            if cursor:
                saved = self.folder_searches.get(cursor)
                if not saved or saved[:2] != (path, needle):
                    raise ValueError("The folder search expired. Try again to refresh results.")
                _, _, _, scan = self.folder_searches.pop(cursor)
            else:
                scan = self.walk_chat_folders(directory, bool(needle))
        children = []
        page_size = 60 if needle else 150
        deadline = now_scan + FOLDER_SCAN_SLICE
        more = False
        for item in scan:
            if item is not None and (not needle or needle in clean_search(item["path"])):
                children.append(item)
            if len(children) >= page_size or time.monotonic() >= deadline:
                more = True
                break
        children.sort(key=lambda item: (
            not clean_search(item["name"]).startswith(needle),
            item["path"].count("/") if needle else 0,
            clean_search(item["path"]),
        ))
        result = {"path": path, "folders": children}
        if query:
            result["query"] = query
        with self.lock:
            if more and not self.closed.is_set():
                while len(self.folder_searches) >= 12:
                    self.folder_searches.pop(next(iter(self.folder_searches)))[3].close()
                next_cursor = uuid4().hex
                self.folder_searches[next_cursor] = (path, needle, time.monotonic(), scan)
                result["next_cursor"] = next_cursor
            else:
                scan.close()
        return result

    def create_chat_folder(self, parent_path, name):
        _, parent_path, directory = self.chat_folder(parent_path)
        clean = clean_text(name, "Folder name", 120)
        if "/" in clean or "\\" in clean or clean in {".", ".."} or clean.startswith(".") or blocked_segment(clean):
            raise ValueError("Invalid folder name.")
        target = directory / clean
        if target.is_relative_to(self.state.parent):
            raise PermissionError("Path outside authorized access.")
        if target.exists():
            raise ValueError("A folder or file with that name already exists.")
        target.mkdir(parents=False, exist_ok=False)
        return {"name": target.name, "path": target.relative_to(self.chat_output).as_posix()}

    def focus_chat_folder(self, path):
        identifier, path, directory = self.chat_folder(path)
        if not path:
            raise ValueError("Choose a subfolder of your home folder.")
        with self.connection() as db:
            db.execute("INSERT OR IGNORE INTO workspace VALUES (?,?,?,?,?,?,?,?,?)",
                       (identifier, directory.name, CHAT_HOME, path, "Geral", "collaborative", "{}", now(), now()))
        return {"workspace": identifier, "path": path}

    def run_chat_code(self, workspace, path, payload):
        confirm(payload)
        code = payload.get("code")
        if not isinstance(code, str) or not code.strip() or len(code) > 32000 or "\0" in code:
            raise ValueError("The code block is empty or exceeds 32 thousand characters.")
        language = payload.get("language")
        if language in {"python", "python3", "py"}:
            executable = sys.executable
        elif language == "bash":
            executable = shutil.which("bash")
        elif language in {"sh", "shell", "zsh", "terminal", "console"}:
            executable = shutil.which("zsh" if language == "zsh" else "sh")
        else:
            raise ValueError("Choose a Python or terminal block.")
        if not executable:
            raise FileNotFoundError("The interpreter is not available on Termux.")
        ws = self.workspace({"workspace": workspace}, write=True)
        self.check_resources(ws)
        cwd = self.resolve(ws, path)
        self.check_file_policy(self.permission_paths(ws), cwd, FILE_LEVELS["edit"], include_descendants=True)
        return self.spawn(ws, [executable, "-c", code], "run", cwd, title=f"Code · {language}", accepts_input=True)

    def workspace_settings(self, data, *, existing=None):
        if not isinstance(data, dict):
            raise ValueError("Invalid settings.")
        useful = dict(existing or {})
        for key, maximum in (("minBattery", 100), ("maxTemperature", 90)):
            if key not in data:
                continue
            if data[key] is None:
                useful.pop(key, None)
            else:
                value = data[key]
                if isinstance(value, bool) or not isinstance(value, (int, float)) or not 0 <= value <= maximum:
                    raise ValueError("Invalid resource limit.")
                useful[key] = value
        return useful

    def create_workspace(self, payload):
        title = clean_text(payload.get("name"), "Name")
        root = payload.get("root") or next(iter(self.roots))
        chosen = payload.get("path", "")
        if not isinstance(chosen, str):
            raise ValueError("Invalid directory.")
        if chosen.startswith("/"):
            candidate = Path(chosen)
            grants = sorted(((key, value) for key, value in self.roots.items() if key != CHAT_HOME),
                            key=lambda pair: len(pair[1].parts), reverse=True)
            grant = next(((key, value) for key, value in grants if candidate.is_relative_to(value)), None)
            if grant is None:
                raise PermissionError("The directory must be within an authorized folder.")
            root, location = grant
            chosen = candidate.relative_to(location).as_posix()
        if root not in self.roots or root == CHAT_HOME:
            raise PermissionError("Root folder without access.")
        path = "/".join(relative_parts(chosen))
        mode = payload.get("mode", "collaborative")
        kind = payload.get("kind", "Geral")
        if mode not in MODES or kind not in KINDS:
            raise ValueError("Invalid environment type or permission.")
        if mode == "autonomous":
            confirm(payload)
        ws = {"id": uuid4().hex, "root": root, "path": path}
        directory = self.resolve(ws, must_exist=False)
        if payload.get("create") and not directory.exists():
            confirm(payload)
            directory.mkdir(parents=True)
        if not directory.is_dir():
            raise FileNotFoundError("The environment folder does not exist.")
        with self.connection() as db:
            db.execute("INSERT INTO workspace VALUES (?,?,?,?,?,?,?,?,?)", (
                ws["id"], title, root, path, kind, mode, json.dumps(self.workspace_settings(payload.get("settings", {}))), now(), now()))
        self.event(ws, "workspace.create", {"name": title})
        return {"workspace": self.workspace_row(self.workspace({"workspace": ws["id"]}))}

    def update_workspace(self, payload):
        ws = self.workspace(payload)
        title = clean_text(payload.get("name", ws["name"]), "Name")
        mode = payload.get("mode", ws["mode"])
        kind = payload.get("kind", ws["kind"])
        if mode not in MODES or kind not in KINDS:
            raise ValueError("Invalid environment type or permission.")
        if mode != ws["mode"]:
            confirm(payload)
            if mode != "autonomous":
                with self.connection() as db:
                    db.execute("UPDATE rules SET enabled=0 WHERE workspace=?", (ws["id"],))
        settings = self.workspace_settings(payload.get("settings", {}), existing=json.loads(ws["settings"]))
        with self.connection() as db:
            db.execute("UPDATE workspace SET name=?, mode=?, kind=?, settings=?, updated=? WHERE id=?",
                       (title, mode, kind, json.dumps(settings), now(), ws["id"]))
        self.event(ws, "workspace.update", {"name": title, "mode": mode})
        return {"workspace": self.workspace_row(self.workspace(payload))}

    def audit(self, payload):
        max_items = bounded_count(payload.get("limit"), 30, 250)
        with self.connection() as db:
            if payload.get("workspace"):
                ws = self.workspace(payload)
                rows = db.execute("SELECT * FROM events WHERE workspace=? ORDER BY id DESC LIMIT ?",
                                  (ws["id"], max_items)).fetchall()
            else:
                rows = db.execute("SELECT * FROM events ORDER BY id DESC LIMIT ?", (max_items,)).fetchall()
        return {"activity": [{**dict(row), "details": json.loads(row["details"])} for row in rows]}

    def metrics(self, payload):
        ws = self.workspace(payload)
        used = shutil.disk_usage(self.resolve(ws))
        meminfo = {}
        try:
            for line in Path("/proc/meminfo").read_text().splitlines():
                field, data = line.split(":", 1)
                if field in {"MemTotal", "MemAvailable"}:
                    meminfo[field] = int(data.split()[0]) * 1024
        except (OSError, ValueError):
            pass

        def read_sensor(path, factor=1):
            try:
                return int(Path(path).read_text().strip()) / factor
            except (OSError, ValueError):
                return None

        storage = {"total": used.total, "used": used.used, "free": used.free}
        ram = {"total": meminfo.get("MemTotal"), "free": meminfo.get("MemAvailable"), "used": None}
        if ram["total"] is not None and ram["free"] is not None:
            ram["used"] = max(0, ram["total"] - ram["free"])
        battery = {"percent": read_sensor("/sys/class/power_supply/battery/capacity"),
                   "temperature": read_sensor("/sys/class/power_supply/battery/temp", 10)}
        if (battery["temperature"] is not None and not -25 <= battery["temperature"] <= 100):
            battery["temperature"] = None
        try:
            load = [float(value) for value in Path("/proc/loadavg").read_text().split()[:3]]
        except (OSError, ValueError):
            try:
                load = list(os.getloadavg())
            except (AttributeError, OSError):
                load = None
        return {"metrics": {"storage": storage, "ram": ram, "load": load,
                            "cpus": os.cpu_count(), "battery": battery}}

    def favorites(self, ws):
        with self.connection() as db:
            rows = db.execute("SELECT path FROM favorites WHERE workspace=?", (ws["id"],)).fetchall()
        return {item["path"] for item in rows}

    def visible(self, path):
        try:
            return (not blocked_segment(path.name) and not path.is_symlink() and not path.is_relative_to(self.state)
                    and not any(path.is_relative_to(private) for private in PRIVATE_PATHS.get()))
        except OSError:
            return False

    def list_files(self, payload):
        ws = self.workspace(payload)
        directory = self.resolve(ws, payload.get("path", ""))
        if not directory.is_dir():
            raise ValueError("This item is not a folder.")
        limit = bounded_count(payload.get("limit"), 300, 1200)
        favorites = self.favorites(ws)
        if payload.get("glob"):
            import fnmatch
            pattern = str(payload["glob"]).strip()
            children = []
            for path in self.walk(directory, limit=None):
                rel_str = path.relative_to(directory).as_posix()
                if fnmatch.fnmatch(path.name, pattern) or fnmatch.fnmatch(rel_str, pattern) or path.match(pattern):
                    children.append(path)
                    if len(children) >= limit * 2:
                        break
            children.sort(key=lambda path: path.relative_to(directory).as_posix().casefold())
        elif payload.get("filter") == "favorites":
            children = []
            for relative in favorites:
                try:
                    children.append(self.resolve(ws, relative))
                except (FileNotFoundError, PermissionError):
                    continue
        elif payload.get("filter") == "recent":
            children = sorted(self.walk(directory), key=lambda path: path.stat().st_mtime, reverse=True)[:limit]
        else:
            children = sorted((path for path in directory.iterdir() if self.visible(path)),
                              key=lambda path: (not path.is_dir(), path.name.casefold()))
        entries = [self.entry(ws, path, favorites) for path in children[:limit] if self.visible(path)]
        return {"workspace": ws["id"], "path": self.entry(ws, directory)["path"], "entries": entries,
                "truncated": len(children) > limit}

    def read_file(self, payload):
        ws = self.workspace(payload)
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        with self.lock:
            if not path.is_file():
                raise ValueError("Select a file.")
            suffix = path.suffix.casefold()
            version = None
            if suffix in {".pdf", ".odt", ".docx"} or (suffix and suffix not in TEXT_TYPES):
                text = self.extract_text(path, READ_LIMIT)
            else:
                raw = self.read_editor_bytes(path)
                try:
                    text = raw[:READ_LIMIT].decode("utf-8") if b"\x00" not in raw else None
                except UnicodeDecodeError:
                    text = None
                if text is not None and len(raw) <= READ_LIMIT:
                    version = hashlib.sha256(raw).hexdigest()
            result = {"entry": self.entry(ws, path, self.favorites(ws)), "text": text,
                      "editable": version is not None, "version": version}
            if "start_line" in payload or "end_line" in payload:
                start = payload.get("start_line", 1)
                end = payload.get("end_line", start)
                if type(start) is not int or type(end) is not int or not 1 <= start <= end:
                    raise ValueError("Enter a valid range of rows, starting at 1.")
                if text is None:
                    raise ValueError("There is no text available in this file.")
                lines = text.splitlines(keepends=True)
                excerpt = "".join(lines[start - 1:end])
                result.update(text=excerpt[:150_000], start_line=start, end_line=min(end, len(lines)),
                              total_lines=len(lines), truncated=len(excerpt) > 150_000)
            return result

    def read_image(self, payload):
        ws = self.workspace(payload)
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        self.check_file_policy(self.permission_paths(ws), path, FILE_LEVELS["read"], share=True)
        if not path.is_file():
            raise ValueError("Choose an image file.")
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
            if not stat.S_ISREG(os.fstat(stream.fileno()).st_mode):
                raise ValueError("Choose an image file.")
            raw = stream.read(12 * READ_LIMIT + 1)
        if raw.startswith(b"\x89PNG\r\n\x1a\n"):
            mime = "image/png"
        elif raw.startswith(b"\xff\xd8\xff"):
            mime = "image/jpeg"
        elif raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
            mime = "image/webp"
        else:
            raise ValueError("Choose a PNG, JPEG, or WebP image.")
        if len(raw) > 12 * READ_LIMIT:
            raise ValueError("Choose an image up to 12 MiB.")
        if len(raw) > 750_000 or mime == "image/webp":
            try:
                from PIL import Image, ImageOps
            except ImportError:
                if mime == "image/webp" and len(raw) <= 750_000:
                    return {"path": payload["path"], "mime": mime, "data": base64.b64encode(raw).decode("ascii")}
                raise ValueError("Resize the image to 750 KB or install Pillow for the bridge Python.") from None
            with Image.open(io.BytesIO(raw)) as source:
                if source.width * source.height > 40_000_000:
                    raise ValueError("The image resolution is too large.")
                image = ImageOps.exif_transpose(source).convert("RGB")
            image.thumbnail((1800, 1800))
            buffer = io.BytesIO()
            image.save(buffer, format="JPEG", quality=80, optimize=True)
            raw, mime = buffer.getvalue(), "image/jpeg"
            if len(raw) > 750_000:
                image.thumbnail((1280, 1280))
                buffer = io.BytesIO()
                image.save(buffer, format="JPEG", quality=70, optimize=True)
                raw = buffer.getvalue()
            if len(raw) > 750_000:
                raise ValueError("Resize this image before opening it.")
        return {"path": payload["path"], "mime": mime, "data": base64.b64encode(raw).decode("ascii")}

    @staticmethod
    def read_editor_bytes(path):
        with path.open("rb") as stream:
            return stream.read(READ_LIMIT + 1)

    def editor_version(self, path):
        if not path.exists():
            return ""
        if not path.is_file():
            raise ValueError("The editor path must point to a file.")
        content = self.read_editor_bytes(path)
        if len(content) > READ_LIMIT:
            raise ValueError("The file exceeds the editor limit.")
        return hashlib.sha256(content).hexdigest()

    def check_editor_version(self, path, payload):
        if "expected_version" in payload and payload["expected_version"] != self.editor_version(path):
            raise ValueError("The file has changed since it was opened. Reopen to review the current version.")

    def review_edit(self, payload):
        ws = self.workspace(payload)
        path = self.resolve(ws, payload.get("path", ""), must_exist=False, allow_root=False)
        text = payload.get("text")
        if not isinstance(text, str) or len(text.encode("utf-8")) > READ_LIMIT:
            raise ValueError("Text exceeds editor limit.")
        with self.lock:
            self.check_editor_version(path, payload)
            original = self.extract_text(path, READ_LIMIT) if path.exists() else ""
        if original is None:
            raise ValueError("The current file is not editable as text.")
        old_lines, new_lines = original.splitlines(True), text.splitlines(True)
        if len(old_lines) + len(new_lines) > 4000:
            return {"diff": "", "truncated": True, "changed": original != text}
        diff = "".join(difflib.unified_diff(old_lines, new_lines, fromfile="atual", tofile="proposta"))
        return {"diff": diff[:100_000], "truncated": len(diff) > 100_000, "changed": original != text}

    def open_attachment(self, payload):
        ws = self.workspace(payload)
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        self.check_file_policy(self.permission_paths(ws), path, FILE_LEVELS["read"], share=True)
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        try:
            if not stat.S_ISREG(os.fstat(fd).st_mode):
                raise ValueError("Select a regular file.")
            return os.fdopen(fd, "rb"), path.name
        except BaseException:
            os.close(fd)
            raise

    @staticmethod
    def attachment_mime(name):
        if name.casefold().endswith(".apk"):
            return "application/vnd.android.package-archive"
        return mimetypes.guess_type(name)[0] or "application/octet-stream"

    def attachment(self, payload):
        ws = self.workspace(payload)
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        limit = 16 * READ_LIMIT
        if not path.is_file() or path.stat().st_size > limit:
            raise ValueError("Select a file up to 16 MiB to open or share.")
        return self.attachment_data(path, self.entry(ws, path, self.favorites(ws)))

    def attachment_data(self, path, entry):
        limit = 16 * READ_LIMIT
        with path.open("rb") as stream:
            data = stream.read(limit + 1)
        if len(data) > limit:
            raise ValueError("The file exceeds the 16 MiB opening limit.")
        mime = self.attachment_mime(entry["name"])
        return {"entry": entry, "mime": mime, "data": base64.b64encode(data).decode("ascii")}

    def extract_text(self, path, limit):
        extension = path.suffix.casefold()
        if extension in {".odt", ".docx"}:
            try:
                with ZipFile(path) as archive:
                    member = archive.getinfo("content.xml" if extension == ".odt" else "word/document.xml")
                    if member.file_size > limit:
                        return None
                    with archive.open(member) as stream:
                        raw = stream.read(limit + 1)
                return re.sub(r"<[^>]+>", " ", raw.decode("utf-8", errors="replace"))
            except (OSError, ValueError, KeyError, BadZipFile):
                return None
        if extension == ".pdf" and shutil.which("pdftotext"):
            try:
                result = subprocess.run(["pdftotext", "-f", "1", "-l", "12", str(path), "-"],
                                        capture_output=True, check=True, timeout=7)
                return result.stdout[:limit].decode("utf-8", errors="replace")
            except (subprocess.SubprocessError, OSError):
                return None
        if extension and extension not in TEXT_TYPES:
            return None
        try:
            with path.open("rb") as stream:
                raw = stream.read(limit + 1)
            return raw[:limit].decode("utf-8") if b"\x00" not in raw else None
        except (UnicodeDecodeError, OSError):
            return None

    def revision(self, ws, path, action):
        identity = uuid4().hex
        destination = self.snapshots / identity
        if path.is_dir():
            self.check_tree(path)
            shutil.copytree(path, destination, symlinks=True)
        elif path.exists():
            shutil.copy2(path, destination)
        relative = self.entry(ws, path)["path"] if path.exists() else path.relative_to(self.resolve(ws)).as_posix()
        with self.connection() as db:
            try:
                db.execute("INSERT INTO revisions VALUES (?,?,?,?,?)", (identity, ws["id"], relative, action, now()))
            except sqlite3.Error:
                if destination.is_dir():
                    shutil.rmtree(destination)
                elif destination.exists():
                    destination.unlink()
                raise
        return identity

    def write_file(self, payload):
        ws = self.workspace(payload, write=True)
        path = self.resolve(ws, payload.get("path", ""), must_exist=False, allow_root=False)
        text = payload.get("text")
        if not isinstance(text, str) or len(text.encode("utf-8")) > READ_LIMIT:
            raise ValueError("Text exceeds editor limit.")
        with self.lock:
            self.check_editor_version(path, payload)
            revision = None
            if path.exists():
                if not path.is_file():
                    raise ValueError("The editor path must point to a file.")
                confirm(payload)
                if path.stat().st_size > READ_LIMIT or self.extract_text(path, READ_LIMIT) is None:
                    raise ValueError("The current file is not editable as text.")
                revision = self.revision(ws, path, "edit")
            self.atomic_write(path, text.encode("utf-8"))
            self.event(ws, "files.write", {"path": self.entry(ws, path)["path"], "revision": revision})
        return {"entry": self.entry(ws, path), "revision": revision}

    def import_file(self, workspace, folder, name, stream, length):
        if not workspace or len(relative_parts(name)) != 1 or name in {".", ".."} or "/" in name:
            raise ValueError("Choose a workspace and a single file name.")
        if len(os.fsencode(name)) > 255:
            raise ValueError("The file name is too long.")
        path = "/".join(filter(None, (folder, name)))
        ws = self.workspace({"workspace": workspace}, write=True)
        target = self.resolve(ws, path, must_exist=False, allow_root=False)
        self.check_file_policy(self.permission_paths(ws), target, FILE_LEVELS["edit"])
        if not target.parent.is_dir():
            raise FileNotFoundError("The destination folder does not exist.")
        if target.exists():
            raise FileExistsError("A file with this name already exists in the destination folder.")

        with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".orbita-import-", delete=False) as output:
            staging = Path(output.name)
            try:
                remaining = length
                while remaining:
                    block = stream.read(min(remaining, 256 * 1024))
                    if not block:
                        raise ValueError("The upload ended before the entire file arrived.")
                    output.write(block)
                    remaining -= len(block)
                output.flush()
                os.fsync(output.fileno())
                with self.lock:
                    current = self.workspace({"workspace": workspace}, write=True)
                    if self.resolve(current, path, must_exist=False, allow_root=False) != target:
                        raise PermissionError("The workspace destination changed during the upload.")
                    self.check_file_policy(self.permission_paths(current), target, FILE_LEVELS["edit"])
                    try:
                        move_without_overwrite(staging, target)
                    except FileExistsError:
                        raise FileExistsError("A file with this name already exists in the destination folder.") from None
                    entry = self.entry(current, target)
                    self.event(current, "files.import", {"path": entry["path"], "size": length})
                    return {"entry": entry}
            finally:
                staging.unlink(missing_ok=True)

    def publish_chat_file(self, ws, operation):
        name = operation["path"]
        if not name or name.startswith(".") or "/" in name:
            raise ValueError("Use a visible and simple file name to save directly to Home.")
        text = operation.get("text")
        if not isinstance(text, str) or len(text.encode("utf-8")) > READ_LIMIT:
            raise ValueError("Text exceeds editor limit.")
        staged = self.resolve(ws, name, must_exist=False, allow_root=False)
        target = self.chat_output / name
        with self.lock:
            if os.path.lexists(target):
                raise ValueError("There is already an item with that name in the Home. Use another name.")
            if os.path.lexists(staged):
                raise ValueError("A chat file with that name already exists. Use another name.")
            self.atomic_write(staged, text.encode("utf-8"))
            try:
                # Create the temporary file on the destination filesystem for atomic publication.
                with tempfile.NamedTemporaryFile(dir=self.chat_output, prefix=".orbita-chat-", delete=False) as handle:
                    temporary = Path(handle.name)
                    try:
                        handle.write(text.encode("utf-8"))
                        handle.flush()
                        os.fsync(handle.fileno())
                        move_without_overwrite(temporary, target)
                    finally:
                        temporary.unlink(missing_ok=True)
            except OSError as error:
                staged.unlink(missing_ok=True)
                if isinstance(error, FileExistsError):
                    raise ValueError("There is already an item with that name in the Home. Use another name.") from error
                raise ValueError("Unable to save the file in Termux Home.") from error
            entry = self.entry(ws, staged)
            self.event(ws, "files.write", {"path": name, "revision": None})
        return {"entry": entry, "revision": None, "path": str(target)}

    def atomic_write(self, path, data, *, mode=None, create_only=False):
        with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".orbita-write-", delete=False) as handle:
            tmp = Path(handle.name)
            try:
                handle.write(data)
                handle.flush()
                os.fsync(handle.fileno())
                if mode is None and path.exists():
                    mode = stat.S_IMODE(path.stat().st_mode)
                if mode is not None:
                    os.chmod(tmp, mode)
                if create_only:
                    move_without_overwrite(tmp, path)
                else:
                    os.replace(tmp, path)
            finally:
                tmp.unlink(missing_ok=True)

    def mkdir(self, payload):
        ws = self.workspace(payload, write=True)
        location = self.resolve(ws, payload.get("path", ""), must_exist=False, allow_root=False)
        location.mkdir(parents=bool(payload.get("parents")))
        result = self.entry(ws, location)
        self.event(ws, "files.mkdir", {"path": result["path"]})
        return {"entry": result}

    def rename(self, payload):
        ws = self.workspace(payload, write=True)
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        name = clean_text(payload.get("name"), "Name", 255)
        if len(relative_parts(name)) != 1 or "/" in name:
            raise ValueError("Choose just one name.")
        relative = path.with_name(name).relative_to(self.resolve(ws)).as_posix()
        return self.move({**payload, "destination": relative})

    def check_tree(self, path):
        for base, dirs, files in os.walk(path, followlinks=False):
            if any(not self.visible(Path(base) / name) for name in (*dirs, *files)):
                raise PermissionError("The folder contains items outside authorized access.")

    def move(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        source = self.resolve(ws, payload.get("path", ""), allow_root=False)
        destination = self.resolve(ws, payload.get("destination", ""), must_exist=False, allow_root=False)
        if source.is_dir():
            self.check_tree(source)
        if destination == source or destination.is_relative_to(source):
            raise ValueError("The destination must be outside the source item.")
        before = self.entry(ws, source)["path"]
        with self.lock:
            if destination.exists():
                raise FileExistsError("An item with this name already exists in the target.")
            revision = self.revision(ws, source, "move") if source.is_file() else None
            move_without_overwrite(source, destination)
            result = self.entry(ws, destination)
            with self.connection() as db:
                self.move_file_preferences(db, ws["id"], before, result["path"])
            self.event(ws, "files.move", {"from": before, "path": result["path"], "revision": revision})
        return {"entry": result, "revision": revision}

    def move_file_preferences(self, db, workspace, source, destination):
        prefix = source + "/"
        favorites = db.execute("SELECT path FROM favorites WHERE workspace=?", (workspace,)).fetchall()
        for item in favorites:
            before = item["path"]
            if before == source or before.startswith(prefix):
                after = destination + before[len(source):]
                db.execute("DELETE FROM favorites WHERE workspace=? AND path=?", (workspace, before))
                db.execute("INSERT OR IGNORE INTO favorites VALUES (?,?)", (workspace, after))
        policies = db.execute("SELECT * FROM file_permissions WHERE workspace=?", (workspace,)).fetchall()
        for rule in policies:
            before = rule["path"]
            if before != source and not before.startswith(prefix):
                continue
            after = destination + before[len(source):]
            match = db.execute("SELECT access,local_only FROM file_permissions WHERE workspace=? AND path=?",
                               (workspace, after)).fetchone()
            access = min((rule["access"], match["access"]), key=FILE_LEVELS.get) if match else rule["access"]
            local_only = bool(rule["local_only"] or match and match["local_only"])
            db.execute("DELETE FROM file_permissions WHERE workspace=? AND path=?", (workspace, before))
            db.execute("INSERT INTO file_permissions VALUES (?,?,?,?) ON CONFLICT(workspace,path) "
                       "DO UPDATE SET access=excluded.access,local_only=excluded.local_only",
                       (workspace, after, access, int(local_only)))

    def copy(self, payload):
        ws = self.workspace(payload, write=True)
        source = self.resolve(ws, payload.get("path", ""), allow_root=False)
        destination = self.resolve(ws, payload.get("destination", ""), must_exist=False, allow_root=False)
        if destination == source or destination.is_relative_to(source):
            raise ValueError("The destination must be outside the source item.")
        with self.lock:
            if destination.exists():
                raise FileExistsError("An item with this name already exists in the target.")
            if source.is_dir():
                self.check_tree(source)
                with tempfile.TemporaryDirectory(dir=destination.parent, prefix=".orbita-copy-") as temp:
                    staged = Path(temp) / "result"
                    shutil.copytree(source, staged, symlinks=True)
                    move_without_overwrite(staged, destination)
            else:
                with tempfile.TemporaryDirectory(dir=destination.parent, prefix=".orbita-copy-") as temp:
                    staged = Path(temp) / "result"
                    shutil.copy2(source, staged)
                    move_without_overwrite(staged, destination)
        result = self.entry(ws, destination)
        self.event(ws, "files.copy", {"from": self.entry(ws, source)["path"], "path": result["path"]})
        return {"entry": result}

    def favorite(self, payload):
        ws = self.workspace(payload)
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        relative = self.entry(ws, path)["path"]
        enabled = payload.get("favorite", True)
        with self.connection() as db:
            if enabled is False:
                db.execute("DELETE FROM favorites WHERE workspace=? AND path=?", (ws["id"], relative))
            else:
                db.execute("INSERT OR IGNORE INTO favorites VALUES (?,?)", (ws["id"], relative))
        return {"entry": self.entry(ws, path, self.favorites(ws))}

    def history(self, payload):
        ws = self.workspace(payload)
        count = bounded_count(payload.get("limit"), 50, 300)
        with self.connection() as db:
            if payload.get("path"):
                relative = "/".join(relative_parts(payload["path"]))
                rows = db.execute("SELECT * FROM revisions WHERE workspace=? AND path=? ORDER BY rowid DESC LIMIT ?",
                                  (ws["id"], relative, count)).fetchall()
            else:
                rows = db.execute("SELECT * FROM revisions WHERE workspace=? ORDER BY rowid DESC LIMIT ?",
                                  (ws["id"], count)).fetchall()
        return {"revisions": [dict(row) for row in rows]}

    def list_trash(self, payload):
        ws = self.workspace(payload)
        count = bounded_count(payload.get("limit"), 50, 300)
        with self.connection() as db:
            rows = db.execute("SELECT * FROM revisions WHERE workspace=? AND action='trash' ORDER BY rowid DESC LIMIT ?",
                              (ws["id"], count)).fetchall()
        return {"revisions": [dict(row) for row in rows]}

    def select_revision(self, ws, identity):
        if not isinstance(identity, str) or not re.fullmatch("[a-f0-9]{32}", identity):
            raise ValueError("Invalid version identifier.")
        with self.connection() as db:
            row = db.execute("SELECT * FROM revisions WHERE workspace=? AND id=?", (ws["id"], identity)).fetchone()
        if row is None or not (self.snapshots / identity).exists():
            raise FileNotFoundError("The requested version is not available.")
        return row, self.snapshots / identity

    def diff_file(self, payload):
        ws = self.workspace(payload)
        row, snapshot = self.select_revision(ws, payload.get("id"))
        path = self.resolve(ws, row["path"], must_exist=False)
        if snapshot.is_dir():
            raise ValueError("The textual diff needs a file.")
        if snapshot.stat().st_size > READ_LIMIT or (path.exists() and path.stat().st_size > READ_LIMIT):
            raise ValueError("File too large to compare in the editor.")
        try:
            before = snapshot.read_text(encoding="utf-8").splitlines(keepends=True)
            after = path.read_text(encoding="utf-8").splitlines(keepends=True) if path.is_file() else []
        except UnicodeDecodeError as exc:
            raise ValueError("Version is not a text file.") from exc
        return {"diff": "".join(difflib.unified_diff(before, after, fromfile="Previous version", tofile="Current"))[:READ_LIMIT]}

    def trash(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        with self.lock:
            relative = self.entry(ws, path)["path"]
            identity = self.revision(ws, path, "trash")
            if path.is_dir():
                shutil.rmtree(path)
            else:
                path.unlink()
            self.event(ws, "files.trash", {"path": relative, "revision": identity})
        return {"id": identity, "path": relative}

    def restore(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        row, version = self.select_revision(ws, payload.get("id"))
        path = self.resolve(ws, payload.get("destination", row["path"]), must_exist=False, allow_root=False)
        with self.lock:
            if version.is_dir() and path.exists():
                raise FileExistsError("Choose a free destination to restore the folder.")
            if path.exists():
                if not path.is_file():
                    raise ValueError("The version needs a file target.")
                self.revision(ws, path, "restore")
            with tempfile.TemporaryDirectory(dir=path.parent, prefix=".orbita-restore-") as temp:
                staged = Path(temp) / "result"
                if version.is_dir():
                    shutil.copytree(version, staged, symlinks=True)
                else:
                    shutil.copy2(version, staged)
                os.replace(staged, path)
            if row["action"] == "trash":
                with self.connection() as db:
                    db.execute("UPDATE revisions SET action='restored' WHERE id=?", (row["id"],))
            result = self.entry(ws, path)
            self.event(ws, "files.restore", {"path": result["path"], "revision": row["id"]})
        return {"entry": result}

    def purge(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        with self.lock:
            row, version = self.select_revision(ws, payload.get("id"))
            if row["action"] not in {"trash", "restored"}:
                raise PermissionError("Only trash items can be deleted by this action.")
            if version.is_dir():
                shutil.rmtree(version)
            else:
                version.unlink()
            with self.connection() as db:
                db.execute("DELETE FROM revisions WHERE id=?", (row["id"],))
            self.event(ws, "files.purge", {"path": row["path"], "revision": row["id"]})
        return {"purged": True}

    def walk(self, directory, *, skip=(), limit=MAX_SCAN):
        count = 0
        for base, dirs, files in os.walk(directory, followlinks=False):
            dirs[:] = [name for name in dirs if name not in SKIP_WALK and name not in skip and self.visible(Path(base) / name)]
            for name in files:
                path = Path(base) / name
                if self.visible(path) and path.is_file():
                    yield path
                    count += 1
                    if limit is not None and count >= limit:
                        return

    def search(self, payload):
        if payload.get("exact") is True or any(payload.get(k) for k in ("regex", "case_insensitive", "glob", "output_mode", "context_lines", "multiline")):
            return self.search_exact(payload)
        ws = self.workspace(payload)
        directory = self.resolve(ws, payload.get("path", ""))
        keywords = clean_text(payload.get("query"), "Search", 500)
        normalized = clean_search(keywords)
        terms = re.findall(r"[a-z0-9]+", normalized)
        relevant = set(word for word in terms if word not in STOP_WORDS and len(word) > 2) or set(terms)
        if not relevant:
            return {"entries": []}
        ranked = []
        favorites = self.favorites(ws)
        limit = bounded_count(payload.get("limit"), 60, 250)
        use_content = payload.get("content", True) is not False
        deadline = time.monotonic() + 8
        for path in self.walk(directory):
            name = clean_search(path.name)
            score = 5 * sum(word in name for word in relevant)
            if use_content and (path.suffix.casefold() in TEXT_TYPES | {".docx", ".odt", ".pdf"}) and path.stat().st_size <= 2 * READ_LIMIT:
                content = clean_search(self.extract_text(path, 192 * 1024) or "")
                score += sum(word in content for word in relevant)
            if score:
                ranked.append((score, self.entry(ws, path, favorites)))
            if time.monotonic() >= deadline:
                break
        ranked.sort(key=lambda item: (-item[0], -item[1]["modified"], item[1]["name"].casefold()))
        return {"entries": [{**entry, "score": score} for score, entry in ranked[:limit]],
                "truncated": len(ranked) > limit or time.monotonic() >= deadline}

    def search_exact(self, payload):
        import fnmatch
        ws = self.workspace(payload)
        root = self.resolve(ws)
        directory = self.resolve(ws, payload.get("path", ""))
        query = clean_text(payload.get("query"), "Search", 500)
        limit = bounded_count(payload.get("limit"), 40, 500)
        use_regex = bool(payload.get("regex"))
        case_insensitive = bool(payload.get("case_insensitive"))
        glob_pattern = str(payload.get("glob") or "").strip()
        output_mode = payload.get("output_mode") or "content"
        if output_mode not in {"content", "files_with_matches", "count"}:
            output_mode = "content"
        context_lines = max(0, min(int(payload.get("context_lines") or 0), 10))
        multiline = bool(payload.get("multiline"))
        flags = (re.IGNORECASE if case_insensitive else 0) | (re.MULTILINE | re.DOTALL if multiline else 0)
        pattern_text = query if use_regex else re.escape(query)
        try:
            matcher = re.compile(pattern_text, flags)
        except re.error as exc:
            raise ValueError(f"Invalid regular expression: {exc}") from exc
        absolute = (directory,) if directory.is_file() else self.walk(directory, skip={"build", "dist", "target", ".next"}, limit=None)
        hits = []
        incomplete = False
        deadline = time.monotonic() + 8
        for path in absolute:
            if time.monotonic() >= deadline:
                return {"entries": hits, "truncated": True}
            rel = path.relative_to(root)
            rel_posix = rel.as_posix()
            if glob_pattern and not (fnmatch.fnmatch(path.name, glob_pattern) or fnmatch.fnmatch(rel_posix, glob_pattern)):
                continue
            if not self.visible(path) or path.suffix.casefold() not in TEXT_TYPES | {""}:
                continue
            try:
                with path.open("rb") as stream:
                    raw = stream.read(READ_LIMIT + 1)
                if b"\x00" in raw:
                    continue
                if len(raw) > READ_LIMIT:
                    incomplete = True
                    boundary = raw.rfind(b"\n", 0, READ_LIMIT)
                    raw = raw[:boundary + 1]
                text = raw.decode("utf-8")
            except (OSError, UnicodeDecodeError):
                continue
            if multiline and use_regex:
                matches = list(matcher.finditer(text))
                if not matches:
                    continue
                if output_mode == "files_with_matches":
                    hits.append({"path": rel_posix})
                elif output_mode == "count":
                    hits.append({"path": rel_posix, "count": len(matches)})
                else:
                    for m in matches:
                        line_no = text[:m.start()].count("\n") + 1
                        line_start = text.rfind("\n", 0, m.start()) + 1
                        col = m.start() - line_start + 1
                        hits.append({"path": rel_posix, "line": line_no, "column": col, "excerpt": m.group(0)[:400]})
                        if len(hits) >= limit:
                            return {"entries": hits, "truncated": True}
                if len(hits) >= limit:
                    return {"entries": hits, "truncated": True}
                continue
            lines = text.splitlines()
            file_matches = 0
            for line_no, line in enumerate(lines, 1):
                match = matcher.search(line)
                if not match:
                    continue
                file_matches += 1
                if output_mode == "files_with_matches":
                    hits.append({"path": rel_posix})
                    break
                if output_mode == "count":
                    continue
                if len(hits) == limit:
                    return {"entries": hits, "truncated": True}
                position = match.start()
                beginning = max(0, position - 90)
                entry = {"path": rel_posix, "line": line_no, "column": position + 1,
                         "excerpt": line[beginning:match.end() + 120]}
                if context_lines > 0:
                    start_ctx = max(0, line_no - 1 - context_lines)
                    end_ctx = min(len(lines), line_no + context_lines)
                    entry["context"] = "\n".join(f"{i + 1}: {lines[i]}" for i in range(start_ctx, end_ctx))
                hits.append(entry)
            if output_mode == "count" and file_matches > 0:
                hits.append({"path": rel_posix, "count": file_matches})
            if len(hits) >= limit:
                return {"entries": hits, "truncated": True}
        return {"entries": hits, "truncated": incomplete}

    def organize_plan(self, payload):
        ws = self.workspace(payload)
        directory = self.resolve(ws, payload.get("path", ""))
        buckets = {"Documentos": {".pdf", ".doc", ".docx", ".odt", ".txt", ".md", ".csv", ".xlsx"},
                   "Images": {".png", ".jpg", ".jpeg", ".webp", ".heic", ".gif"},
                   "Videos": {".mp4", ".mkv", ".avi", ".mov", ".webm"},
                   "Audios": {".mp3", ".aac", ".flac", ".m4a", ".wav", ".ogg"},
                   "Instaladores": {".apk", ".xapk", ".apks", ".deb"},
                   "Compactados": {".zip", ".rar", ".gz", ".7z", ".tar"}}
        planned = []
        base = self.resolve(ws)
        for path in sorted(directory.iterdir()):
            if not self.visible(path) or not path.is_file():
                continue
            bucket = next((name for name, suffixes in buckets.items() if path.suffix.casefold() in suffixes), "Outros")
            destination = directory / bucket / path.name
            planned.append({"path": path.relative_to(base).as_posix(),
                            "destination": destination.relative_to(base).as_posix(),
                            "conflict": destination.exists()})
        return {"moves": planned}

    def organize(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        selected = payload.get("paths")
        if selected is not None and (not isinstance(selected, list) or not all(isinstance(item, str) for item in selected)):
            raise ValueError("The selection needs to be a list of paths.")
        completed, skipped = [], []
        for item in self.organize_plan(payload)["moves"]:
            if selected is not None and item["path"] not in selected:
                continue
            if item["conflict"]:
                skipped.append(item["path"])
                continue
            destination = self.resolve(ws, item["destination"], must_exist=False, allow_root=False)
            destination.parent.mkdir(parents=True, exist_ok=True)
            try:
                response = self.move({"workspace": ws["id"], "path": item["path"], "destination": item["destination"], "confirm": True})
                completed.append(response["entry"])
            except (OSError, ValueError):
                skipped.append(item["path"])
        return {"entries": completed, "skipped": skipped}

    def cleanup_plan(self, payload):
        ws = self.workspace(payload)
        base = self.resolve(ws, payload.get("path", ""))
        groups = {}
        suggestions = []
        duplicates = []
        groups_hashed = 0
        for path in self.walk(base):
            info = path.stat()
            if path.suffix.casefold() in {".part", ".tmp", ".download"}:
                suggestions.append({"reason": "incomplete", **self.entry(ws, path)})
            if 0 < info.st_size <= 80 * 1024 * 1024:
                groups.setdefault(info.st_size, []).append(path)
        for paths in groups.values():
            if len(paths) < 2 or groups_hashed >= 120:
                continue
            hashes = {}
            for path in paths[:15]:
                with path.open("rb") as stream:
                    digest = hashlib.file_digest(stream, "sha256").hexdigest()
                hashes.setdefault(digest, []).append(path)
            groups_hashed += 1
            duplicates.extend([[self.entry(ws, path) for path in group] for group in hashes.values() if len(group) > 1])
        return {"suggestions": suggestions[:250], "duplicates": duplicates[:80]}

    def archive_members(self, archive):
        if isinstance(archive, ZipFile):
            for item in archive.infolist():
                mode = (item.external_attr >> 16) & 0xFFFF
                if stat.S_ISLNK(mode):
                    raise PermissionError("The compressed file contains links.")
                yield item.filename, item.file_size, item.is_dir(), item
        else:
            for item in archive:
                if not item.isdir() and not item.isfile():
                    raise PermissionError("The compressed file contains special items.")
                yield item.name, item.size, item.isdir(), item

    @contextmanager
    def open_archive(self, path):
        try:
            if path.suffix.casefold() == ".zip":
                with ZipFile(path) as archive:
                    yield archive
            else:
                with tarfile.open(path, "r:*") as archive:
                    yield archive
        except (BadZipFile, tarfile.TarError) as exc:
            raise ValueError("Invalid compressed file or unsupported format.") from exc

    def validated_members(self, archive):
        total = 0
        items = []
        seen = set()
        for name, size, directory, record in self.archive_members(archive):
            parts = relative_parts(name)
            if not parts:
                if directory:
                    continue
                raise ValueError("The compressed file contains an empty path.")
            relative = "/".join(parts)
            total += size
            if total > ARCHIVE_LIMIT or len(items) >= ARCHIVE_MEMBERS:
                raise ValueError("The compressed file exceeds extraction limits.")
            if relative in seen:
                raise ValueError("The compressed file contains duplicate paths.")
            seen.add(relative)
            items.append((relative, size, directory, record))
        return items

    def inspect_archive(self, payload):
        ws = self.workspace(payload)
        location = self.resolve(ws, payload.get("path", ""), allow_root=False)
        with self.open_archive(location) as archive:
            items = self.validated_members(archive)
        limit = bounded_count(payload.get("limit"), 300, ARCHIVE_MEMBERS)
        return {"entries": [{"name": PurePosixPath(name).name, "path": name,
                             "size": size, "kind": "directory" if directory else "file"}
                            for name, size, directory, _ in items[:limit]],
                "truncated": len(items) > limit}

    def archive(self, payload):
        ws = self.workspace(payload, write=True)
        destination = self.resolve(ws, payload.get("destination", ""), must_exist=False, allow_root=False)
        if destination.suffix.casefold() != ".zip":
            raise ValueError("Choose a name with the .zip extension.")
        paths = payload.get("paths") or ([payload["path"]] if payload.get("path") else None)
        excludes = payload.get("exclude", [])
        if (not isinstance(paths, list) or not paths or len(paths) > 300
                or not isinstance(excludes, list) or len(excludes) > 100
                or not all(isinstance(pattern, str) and len(pattern) <= 150 for pattern in excludes)):
            raise ValueError("Choose the files you want to compress.")
        base = self.resolve(ws)
        with self.lock:
            if destination.exists():
                raise FileExistsError("A file already exists in the destination.")
            entries = set()
            total = 0
            for selection in paths:
                source = self.resolve(ws, selection, allow_root=False)
                candidates = self.walk(source) if source.is_dir() else [source]
                for path in candidates:
                    relative = path.relative_to(base).as_posix()
                    if path not in entries and not any(fnmatch.fnmatch(relative, pattern) for pattern in excludes):
                        entries.add(path)
                        total += path.stat().st_size
                    if len(entries) > ARCHIVE_MEMBERS or total > ARCHIVE_LIMIT:
                        raise ValueError("Selection exceeds compression limits.")
            with tempfile.TemporaryDirectory(dir=destination.parent, prefix=".orbita-archive-") as temp:
                stage = Path(temp) / "result.zip"
                with ZipFile(stage, "w", ZIP_DEFLATED) as archive:
                    for path in sorted(entries):
                        archive.write(path, path.relative_to(base).as_posix())
                move_without_overwrite(stage, destination)
        result = self.entry(ws, destination)
        self.event(ws, "files.archive", {"path": result["path"], "items": len(entries)})
        return {"entry": result, "count": len(entries)}

    def extract(self, payload):
        ws = self.workspace(payload, write=True)
        source = self.resolve(ws, payload.get("path", ""), allow_root=False)
        destination = self.resolve(ws, payload.get("destination", ""), must_exist=False, allow_root=False)
        selection = payload.get("members")
        if selection is not None and (not isinstance(selection, list) or len(selection) > ARCHIVE_MEMBERS
                                      or not all(isinstance(item, str) for item in selection)):
            raise ValueError("Invalid file selection.")
        if selection is not None:
            selection = ["/".join(relative_parts(item)) for item in selection]
        with self.lock:
            if destination.exists():
                raise FileExistsError("Choose a new destination folder.")
            with self.open_archive(source) as archive, tempfile.TemporaryDirectory(
                    dir=destination.parent, prefix=".orbita-extract-") as temp:
                stage = Path(temp) / "result"
                stage.mkdir()
                count = 0
                remaining = ARCHIVE_LIMIT
                for name, size, directory, record in self.validated_members(archive):
                    if selection is not None and not any(name == item or name.startswith(item + "/") for item in selection):
                        continue
                    result = stage.joinpath(*PurePosixPath(name).parts)
                    if directory:
                        result.mkdir(parents=True, exist_ok=True)
                        continue
                    result.parent.mkdir(parents=True, exist_ok=True)
                    stream = archive.open(record) if isinstance(archive, ZipFile) else archive.extractfile(record)
                    if stream is None:
                        raise ValueError("Unable to open an item from the compressed file.")
                    with stream, result.open("xb") as file:
                        copied = copy_limited(stream, file, min(remaining, size))
                    if copied != size:
                        raise ValueError("The size of an item is incorrect.")
                    remaining -= copied
                    count += 1
                move_without_overwrite(stage, destination)
        result = self.entry(ws, destination)
        self.event(ws, "files.extract", {"source": self.entry(ws, source)["path"], "path": result["path"], "items": count})
        return {"entry": result, "count": count}

    def list_rules(self, payload):
        ws = self.workspace(payload)
        with self.connection() as db:
            rows = db.execute("SELECT * FROM rules WHERE workspace=? ORDER BY rowid", (ws["id"],)).fetchall()
        return {"rules": [dict(row) for row in rows]}

    def list_permissions(self, payload):
        ws = self.workspace(payload)
        with self.connection() as db:
            rows = db.execute("SELECT * FROM file_permissions WHERE workspace=? ORDER BY path", (ws["id"],)).fetchall()
        return {"permissions": [{"workspace": row["workspace"], "path": row["path"], "access": row["access"],
                                 "localOnly": bool(row["local_only"])} for row in rows]}

    def set_permission(self, payload):
        confirm(payload)
        ws = self.workspace(payload)
        path = self.resolve(ws, payload.get("path", ""), must_exist=False)
        access = payload.get("access")
        if not isinstance(access, str) or access not in FILE_LEVELS:
            raise ValueError("Invalid Órbita access level.")
        relative = path.relative_to(self.resolve(ws)).as_posix()
        relative = "" if relative == "." else relative
        local_only = payload.get("localOnly") is True
        with self.connection() as db:
            db.execute("INSERT INTO file_permissions VALUES (?,?,?,?) ON CONFLICT(workspace,path) "
                       "DO UPDATE SET access=excluded.access, local_only=excluded.local_only",
                       (ws["id"], relative, access, int(local_only)))
        permission = {"workspace": ws["id"], "path": relative, "access": access, "localOnly": local_only}
        self.event(ws, "files.permissions.set", permission)
        return {"permission": permission}

    def delete_permission(self, payload):
        confirm(payload)
        ws = self.workspace(payload)
        relative = "/".join(relative_parts(payload.get("path", "")))
        with self.connection() as db:
            removed = db.execute("DELETE FROM file_permissions WHERE workspace=? AND path=?",
                                 (ws["id"], relative)).rowcount
        self.event(ws, "files.permissions.delete", {"path": relative})
        return {"removed": bool(removed)}

    def permission_paths(self, ws):
        rules = self.list_permissions({"workspace": ws["id"]})["permissions"]
        base = self.resolve(ws)
        return [(base.joinpath(*relative_parts(rule["path"])), rule) for rule in rules]

    def check_file_policy(self, rules, path, minimum, *, share=False, include_descendants=False):
        for directory, rule in rules:
            if path.is_relative_to(directory) or include_descendants and directory.is_relative_to(path):
                if FILE_LEVELS[rule["access"]] < minimum or share and rule["localOnly"]:
                    raise PermissionError("The folder restricts this action from Órbita.")

    def save_rule(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        if ws["mode"] != "autonomous":
            raise PermissionError("Enable autonomy in this environment to automate organization.")
        source = self.resolve(ws, payload.get("path", ""))
        destination = self.resolve(ws, payload.get("destination", ""), must_exist=False, allow_root=False)
        if not source.is_dir():
            raise ValueError("The source must be a folder.")
        extension = clean_text(payload.get("extension"), "Extension", 20).lower().lstrip(".")
        if not re.fullmatch(r"[a-z0-9]+", extension) or source == destination:
            raise ValueError("The destination extension or folder is invalid.")
        identity = payload.get("id") or uuid4().hex
        if not isinstance(identity, str) or not re.fullmatch(r"[0-9a-f]{32}", identity):
            raise ValueError("Invalid rule.")
        path = self.entry(ws, source)["path"]
        out = destination.relative_to(self.resolve(ws)).as_posix()
        enabled = payload.get("enabled", True) is not False
        with self.connection() as db:
            row = db.execute("SELECT workspace FROM rules WHERE id=?", (identity,)).fetchone()
            if row is not None and row["workspace"] != ws["id"]:
                raise PermissionError("The rule belongs to another environment.")
            db.execute("INSERT INTO rules VALUES (?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                       "source=excluded.source,extension=excluded.extension,destination=excluded.destination,enabled=excluded.enabled",
                       (identity, ws["id"], path, extension, out, int(enabled)))
        self.event(ws, "files.rules.save", {"id": identity, "path": path, "destination": out})
        return {"id": identity}

    def delete_rule(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        with self.connection() as db:
            db.execute("DELETE FROM rules WHERE workspace=? AND id=?", (ws["id"], payload.get("id")))
        self.event(ws, "files.rules.delete", {"id": payload.get("id")})
        return {"removed": True}

    def run_rules(self):
        while not self.closed.wait(45):
            try:
                with self.connection() as db:
                    records = db.execute("SELECT * FROM rules WHERE enabled=1").fetchall()
            except sqlite3.Error:
                continue
            for rule in records:
                try:
                    self.apply_rule(rule)
                except (OSError, ValueError, sqlite3.Error):
                    continue

    def apply_rule(self, rule):
        ws = self.workspace({"workspace": rule["workspace"]}, write=True)
        if ws["mode"] != "autonomous":
            return
        source = self.resolve(ws, rule["source"])
        destination = self.resolve(ws, rule["destination"], must_exist=False)
        policies = self.permission_paths(ws)
        self.check_file_policy(policies, source, FILE_LEVELS["manage"])
        self.check_file_policy(policies, destination, FILE_LEVELS["manage"])
        for file in source.iterdir():
            if (not self.visible(file) or not file.is_file() or file.suffix.lstrip(".").casefold() != rule["extension"]
                    or now() - file.stat().st_mtime < 90):
                continue
            result = destination / file.name
            try:
                self.check_file_policy(policies, file, FILE_LEVELS["manage"])
                self.check_file_policy(policies, result, FILE_LEVELS["manage"])
            except PermissionError:
                continue
            if result.exists():
                continue
            with self.lock:
                destination.mkdir(parents=True, exist_ok=True)
                if not result.exists():
                    move_without_overwrite(file, result)
                    self.event(ws, "files.rules.apply", {"id": rule["id"], "from": self.entry(ws, source)["path"],
                                                        "path": self.entry(ws, result)["path"]}, actor="automation")

    def process_view(self, row):
        data = dict(row)
        data["accepts_input"] = self.process_accepts_input(data)
        data["state"] = data["status"]
        data["name"] = data["title"]
        data["elapsed"] = (data["finished"] or now()) - data["started"]
        if data["port"]:
            data["preview_ready"] = data["status"] == "running" and loopback_ready(data["port"])
            data["url"] = f"http://127.0.0.1:{data['port']}"
        if data["kind"] == "build" and data["status"] == "succeeded":
            with self.connection() as db:
                rows = db.execute("SELECT id,path,name,size,saved FROM build_artifacts WHERE process=? ORDER BY path",
                                  (data["id"],)).fetchall()
            data["artifacts"] = [dict(row, archived=bool(row["saved"])) for row in rows]
        if data["kind"] == "download" and data["destination"]:
            with self.lock:
                session = self.processes.get(data["id"])
                if session is not None and session["staged"] is not None:
                    data["bytes"] = session["staged"].stat().st_size if session["staged"].exists() else 0
            if data.get("bytes") is None and data["status"] in {"succeeded", "failed", "canceled"}:
                data["bytes"] = data["total"]
            if data.get("bytes") is not None:
                data["bytesPerSecond"] = data["bytes"] / max(1, data["elapsed"])
        return data

    def process_accepts_input(self, process):
        if process["kind"] in {"terminal", "build"}:
            return True
        if process["kind"] != "run":
            return False
        with self.connection() as db:
            return db.execute("SELECT 1 FROM interactive_chat_runs WHERE process_id=?",
                              (process["id"],)).fetchone() is not None

    def process_row(self, identity):
        if not isinstance(identity, str) or not re.fullmatch("[0-9a-f]{32}", identity):
            raise ValueError("Invalid session.")
        with self.connection() as db:
            row = db.execute("SELECT * FROM processes WHERE id=?", (identity,)).fetchone()
        if row is None:
            raise FileNotFoundError("The session was not found.")
        return row

    def list_processes(self, payload):
        limit = bounded_count(payload.get("limit"), 30, 150)
        kind = payload.get("kind")
        if kind is not None and kind not in {"terminal", "build", "test", "run", "download"}:
            raise ValueError("Invalid process type.")
        filters = []
        args = []
        if payload.get("workspace"):
            ws = self.workspace(payload)
            filters.append("workspace=?")
            args.append(ws["id"])
        if kind is not None:
            filters.append("kind=?")
            args.append(kind)
        where = (" WHERE " + " AND ".join(filters)) if filters else ""
        with self.connection() as db:
            rows = db.execute(f"SELECT * FROM processes{where} ORDER BY started DESC,rowid DESC LIMIT ?",
                              (*args, limit)).fetchall()
        return {"processes": [self.process_view(row) for row in rows]}

    def list_builds(self, payload):
        self.workspace(payload)
        items = self.list_processes({**payload, "limit": 150})["processes"]
        return {"builds": [item for item in items if item["kind"] in {"build", "test"}]}

    def build_artifact(self, payload):
        identity = payload.get("id")
        if not isinstance(identity, str) or not re.fullmatch(r"[0-9a-f]{32}", identity):
            raise ValueError("Invalid artifact.")
        with self.connection() as db:
            row = db.execute("SELECT * FROM build_artifacts WHERE id=?", (identity,)).fetchone()
        if row is None or not row["saved"]:
            raise FileNotFoundError("This artifact is not in the build history.")
        process = self.process_row(row["process"])
        self.workspace({"workspace": process["workspace"]})
        snapshot = self.artifacts / identity
        if not snapshot.is_file():
            raise FileNotFoundError("The history file is no longer available.")
        entry = {"name": row["name"], "path": row["path"], "size": row["size"], "kind": "file"}
        return self.attachment_data(snapshot, entry)

    def collect_build_artifacts(self, identity, session):
        ws, cwd = session["workspace"], session["cwd"]
        root = self.resolve(ws)
        started = self.process_row(identity)["started"]
        choices = (cwd / "build", cwd / "android-native/build", cwd / "app/build/outputs",
                   cwd / "build/outputs", cwd / "dist", cwd / "target/release")
        seen = set()
        remaining = 256 * READ_LIMIT
        for folder in choices:
            if not folder.is_dir() or not self.visible(folder):
                continue
            for path in self.walk(folder):
                if path.suffix.lower() not in {".apk", ".aab", ".jar", ".zip", ".whl"} or path in seen:
                    continue
                if path.name in {"base.apk", "unsigned.apk", "aligned.apk"}:
                    continue
                metadata = path.stat()
                if metadata.st_mtime < started or metadata.st_size <= 0:
                    continue
                seen.add(path)
                artifact = uuid4().hex
                saved = metadata.st_size <= remaining
                if saved:
                    snapshot = self.artifacts / artifact
                    try:
                        shutil.copyfile(path, snapshot)
                        remaining -= metadata.st_size
                    except OSError:
                        snapshot.unlink(missing_ok=True)
                        saved = False
                with self.connection() as db:
                    db.execute("INSERT INTO build_artifacts VALUES (?,?,?,?,?,?)",
                               (artifact, identity, path.relative_to(root).as_posix(), path.name, metadata.st_size, int(saved)))
                if len(seen) >= 12:
                    return

    def list_downloads(self, payload):
        items = self.list_processes({**payload, "limit": 150})["processes"]
        return {"downloads": [item for item in items if item["kind"] == "download"]}

    def check_resources(self, ws):
        settings = json.loads(ws["settings"])
        if not settings:
            return
        battery = self.metrics({"workspace": ws["id"]})["metrics"]["battery"]
        if settings.get("minBattery") and (battery["percent"] is None or battery["percent"] < settings["minBattery"]):
            raise PermissionError("The current battery is below the configured threshold or is unavailable.")
        if settings.get("maxTemperature") and (battery["temperature"] is None
                                                or battery["temperature"] > settings["maxTemperature"]):
            raise PermissionError("The current temperature is above the configured threshold or is unavailable.")

    def spawn(self, ws, args, kind, cwd, *, title=None, port=None, staged=None, destination=None,
              redact_output=False, accepts_input=False):
        if not cwd.is_dir():
            raise ValueError("The session needs a workbook.")
        identity = uuid4().hex
        label = title or Path(args[0]).name
        relative = self.entry(ws, cwd)["path"]
        accepts_input = accepts_input or kind in {"terminal", "build"}
        environment = dict(os.environ)
        environment.update({"TERM": "xterm-256color"})
        environment.pop("GIT_DIR", None)
        environment.pop("GIT_WORK_TREE", None)
        environment.pop("GIT_INDEX_FILE", None)
        # The application process doesn't pass bridge or LLM credentials to a manual shell.
        for name in tuple(environment):
            if name in {"ORBITA_TOKEN", "ORBITA_HERMES_TOKEN"} or name.startswith(
                ("ORBITA_BRIDGE_", "ORBITA_GOOGLE_", "HERMES_API_", "OPENAI_", "FISH_", "ANTIGRAVITY_")
            ):
                environment.pop(name)
        log = self.logs / f"{identity}.log"
        with self.lock:
            if self.closed.is_set():
                raise ValueError("The bridge is being closed.")
            if len(self.processes) >= 18:
                raise ValueError("End a session before creating another.")
            master, slave = pty.openpty()
            try:
                size = struct.pack("HHHH", 30, 90, 0, 0)
                fcntl.ioctl(slave, termios.TIOCSWINSZ, size)
                child = subprocess.Popen([sys.executable, "-c", PTY_EXEC, *args], cwd=cwd, env=environment,
                                         stdin=slave, stdout=slave, stderr=slave, start_new_session=True)
            except BaseException:
                os.close(master)
                raise
            finally:
                os.close(slave)
            try:
                descriptor = os.open(log, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                with os.fdopen(descriptor, "wb"):
                    pass
                with self.connection() as db:
                    db.execute("INSERT INTO processes VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                               (identity, ws["id"], kind, label, relative, "running", None, now(), None,
                                port, destination.relative_to(self.resolve(ws)).as_posix() if destination else None, None))
                    if kind == "run" and accepts_input:
                        db.execute("INSERT INTO interactive_chat_runs VALUES (?)", (identity,))
            except BaseException:
                try:
                    os.killpg(child.pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                os.close(master)
                raise
            runtime = {"child": child, "master": master, "staged": staged, "destination": destination,
                       "kind": kind, "workspace": ws, "cwd": cwd, "canceled": False, "actor": ACTOR.get(),
                       "accepts_input": accepts_input,
                       "redact_output": redact_output or ACTOR.get() == "assistant"}
            self.processes[identity] = runtime
            thread = threading.Thread(target=self.capture, args=(identity, runtime, log), daemon=True,
                                      name=f"orbita-{kind}-{identity[:6]}")
            self.capture_threads.add(thread)
            thread.start()
        self.event(ws, f"workspace.{kind}.start", {"id": identity, "path": relative, "title": label})
        return {"process": self.process_view(self.process_row(identity))}

    def capture(self, identity, session, log):
        fd = session["master"]
        written = 0
        last_port = None
        tail = ""
        partial = b""
        with log.open("ab", buffering=0) as output:
            def append(chunk):
                nonlocal written
                available = LOG_LIMIT - written
                if available > 0:
                    data = chunk[:available]
                    output.write(data)
                    written += len(data)
                    if written == LOG_LIMIT:
                        output.write(b"\r\n[Limite de captura da sessao atingido]\r\n")

            try:
                while True:
                    chunk = os.read(fd, 16_384)
                    if not chunk:
                        break
                    if session["kind"] in {"run", "terminal", "build"}:
                        lines = tail + chunk.decode("utf-8", errors="replace")
                        clean = TERMINAL_COLOR.sub("", lines)
                        matches = [int(match.group(1)) for match in PREVIEW_PORT.finditer(clean)
                                   if match.end() > len(TERMINAL_COLOR.sub("", tail))]
                        for port in reversed(matches):
                            if port != last_port and 1024 <= port <= 65535:
                                with self.connection() as db:
                                    db.execute("UPDATE processes SET port=? WHERE id=?", (port, identity))
                                last_port = port
                                break
                        tail = lines[-512:]
                    if session["redact_output"]:
                        complete = partial + chunk
                        boundary = max(complete.rfind(b"\n"), complete.rfind(b"\r")) + 1
                        append(redact_terminal_output(complete[:boundary]))
                        partial = complete[boundary:]
                        if len(partial) > 65536:
                            append(redact_terminal_output(partial))
                            partial = b""
                    else:
                        append(chunk)
            except OSError:
                pass
            finally:
                if partial:
                    append(redact_terminal_output(partial))
                with self.lock:
                    session["master"] = None
                    os.close(fd)
            code = session["child"].wait()
            staged, destination = session["staged"], session["destination"]
            done_bytes = None
            status = "canceled" if session["canceled"] or self.closed.is_set() else ("succeeded" if code == 0 else "failed")
            if staged is not None:
                try:
                    done_bytes = staged.stat().st_size
                    if status == "succeeded":
                        move_without_overwrite(staged, destination)
                except OSError:
                    if status == "succeeded":
                        output.write(b"\r\nCould not save to the selected destination.\r\n")
                        status = "failed"
                        code = 1
                finally:
                    staged.unlink(missing_ok=True)
            if session["kind"] == "build" and status == "succeeded":
                try:
                    self.collect_build_artifacts(identity, session)
                except (OSError, sqlite3.Error):
                    output.write(b"\r\nThe build finished, but some artifact history could not be saved.\r\n")
            with self.lock, self.connection() as db:
                db.execute("UPDATE processes SET status=?,exit_code=?,finished=?,total=? WHERE id=?",
                           (status, code, now(), done_bytes, identity))
                self.processes.pop(identity, None)
        try:
            self.event(session["workspace"], f"workspace.{session['kind']}.finish",
                       {"id": identity, "status": status, "exitCode": code}, actor=session["actor"])
        except sqlite3.OperationalError:
            if not self.closed.is_set():
                raise
        finally:
            with self.lock:
                self.capture_threads.discard(threading.current_thread())

    def start_terminal(self, payload):
        ws = self.workspace(payload, write=True)
        cwd = self.resolve(ws, payload.get("path", ""))
        name = clean_text(payload.get("name", "Terminal"), "Session name")
        source_id = payload.get("after_code_id")
        if source_id is None:
            return self.spawn(ws, [shutil.which("sh") or "/bin/sh", "-i"], "terminal", cwd, title=name)
        source = self.process_row(source_id)
        if (source["workspace"] != ws["id"] or source["kind"] != "run" or not self.process_accepts_input(source)
                or source["status"] in {"running", "paused", "stopping"}):
            raise ValueError("The code session has not finished or belongs to another workspace.")
        cwd = self.resolve(ws, source["path"])
        self.check_file_policy(self.permission_paths(ws), cwd, FILE_LEVELS["edit"], include_descendants=True)
        entry = self.terminal_entry(payload.get("input"), True)
        result = self.spawn(ws, [shutil.which("sh") or "/bin/sh", "-i"], "terminal", cwd, title=name)
        self.write_process_input(result["process"]["id"], entry)
        return result

    def start_run(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        self.check_resources(ws)
        cwd = self.resolve(ws, payload.get("path", ""))
        args = payload.get("argv")
        if args is None:
            command = clean_text(payload.get("command"), "Comando", 1800)
            args = [shutil.which("sh") or "/bin/sh", "-c", command]
        if not isinstance(args, list) or not args or len(args) > 100:
            raise ValueError("Enter the application command.")
        args = [clean_text(arg, "Argumento", 1600) for arg in args]
        port = payload.get("port")
        if port is not None:
            port = self.port_number(port)
        return self.spawn(ws, args, "run", cwd, title=clean_text(payload.get("name", "Application"), "Name"), port=port)

    def recipe(self, cwd, is_test):
        kind = "test" if is_test else "build"
        recipe = discover(cwd).get(kind)
        if not recipe:
            raise ValueError("No build or test command was found in this folder.")
        if not recipe["available"]:
            raise ValueError(f"Install {recipe['argv'][0]} in Termux or choose an available command.")
        return recipe["argv"]

    def start_recipe(self, payload, is_test):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        self.check_resources(ws)
        cwd = self.resolve(ws, payload.get("path", ""))
        self.check_file_policy(self.permission_paths(ws), cwd, FILE_LEVELS["edit"], include_descendants=True)
        command = payload.get("command")
        if command and ACTOR.get() == "user":
            args = [shutil.which("sh") or "/bin/sh", "-c", clean_text(command, "Comando", 1800)]
        else:
            args = self.recipe(cwd, is_test)
        if is_test and "expected_argv" in payload and args != payload["expected_argv"]:
            raise ValueError("The test recipe changed after review. Request a new approval for the current command.")
        return self.spawn(ws, args, "test" if is_test else "build", cwd,
                          title="Tests" if is_test else "Build")

    def start_build(self, payload):
        return self.start_recipe(payload, False)

    def start_test(self, payload):
        return self.start_recipe(payload, True)

    def start_download(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        url = clean_text(payload.get("url"), "Address", 2500)
        parsed = public_http_url(url)
        location = self.resolve(ws, payload.get("path", ""), must_exist=False)
        if payload.get("destination"):
            destination = self.resolve(ws, payload["destination"], must_exist=False, allow_root=False)
        elif location.is_dir():
            name = clean_text(PurePosixPath(urlparse.unquote(parsed.path)).name, "Download name", 240)
            relative = (location / name).relative_to(self.resolve(ws)).as_posix()
            destination = self.resolve(ws, relative, must_exist=False, allow_root=False)
        else:
            destination = self.resolve(ws, payload.get("path", ""), must_exist=False, allow_root=False)
        if destination.exists():
            raise FileExistsError("A file already exists in the destination.")
        if not destination.parent.is_dir():
            raise FileNotFoundError("The destination folder does not exist.")
        maximum = bounded_count(payload.get("maxBytes"), 128 * 1024 * 1024, ARCHIVE_LIMIT)
        checksum = payload.get("sha256", "")
        if not isinstance(checksum, str) or checksum and not re.fullmatch(r"[a-fA-F0-9]{64}", checksum):
            raise ValueError("The expected SHA-256 must be 64 hexadecimal digits.")
        staged = destination.parent / f".orbita-download-{uuid4().hex}"
        args = [sys.executable, "-c", DOWNLOAD_SCRIPT, str(Path(__file__).resolve().parent), url, str(staged), str(maximum), checksum]
        return self.spawn(ws, args, "download", destination.parent, title=f"Download · {destination.name}",
                          staged=staged, destination=destination)

    def active(self, payload):
        identity = self.process_row(payload.get("id"))["id"]
        session = self.processes.get(identity)
        if session is None:
            raise ValueError("The session has already ended.")
        return identity, session

    def input_process(self, payload):
        content = self.terminal_entry(payload.get("input", payload.get("text")), payload.get("enter") is True)
        return self.write_process_input(payload.get("id"), content)

    @staticmethod
    def terminal_entry(content, enter):
        if not isinstance(content, str) or (not content and not enter) or len(content.encode("utf-8")) > 8192:
            raise ValueError("Terminal entry is empty or too long.")
        return (content + ("\n" if enter else "")).encode("utf-8")

    def write_process_input(self, process_id, content):
        with self.lock:
            identity, session = self.active({"id": process_id})
            if not session["accepts_input"]:
                raise PermissionError("Only interactive sessions receive entry.")
            self.workspace({"workspace": session["workspace"]["id"]}, write=True)
            if session["master"] is None:
                raise ValueError("The terminal has been closed.")
            os.write(session["master"], content)
        return {"id": identity}

    def resize_process(self, payload):
        rows = bounded_count(payload.get("rows"), 30, 180)
        columns = bounded_count(payload.get("columns"), 90, 320)
        with self.lock:
            identity, session = self.active(payload)
            if session["master"] is None:
                raise ValueError("The terminal has been closed.")
            fcntl.ioctl(session["master"], termios.TIOCSWINSZ, struct.pack("HHHH", rows, columns, 0, 0))
        return {"id": identity, "rows": rows, "columns": columns}

    def rename_process(self, payload):
        row = self.process_row(payload.get("id"))
        name = clean_text(payload.get("name"), "Session name")
        ws = self.workspace({"workspace": row["workspace"]}, write=True)
        with self.connection() as db:
            db.execute("UPDATE processes SET title=? WHERE id=?", (name, row["id"]))
        self.event(ws, "workspace.terminal.rename", {"id": row["id"], "name": name})
        return {"process": self.process_view(self.process_row(row["id"]))}

    def poll_process(self, payload):
        row = self.process_row(payload.get("id"))
        log = self.logs / f"{row['id']}.log"
        raw = payload.get("cursor", 0)
        try:
            cursor = max(0, min(int(raw), LOG_LIMIT + 128))
        except (ValueError, TypeError) as exc:
            raise ValueError("Invalid reading position.") from exc
        if log.is_file():
            with log.open("rb") as stream:
                stream.seek(cursor)
                tail = stream.read(64 * 1024)
            # Avoid cutting a UTF-8 character between polls while the log is still being written.
            if row["status"] in {"running", "paused", "stopping"} and tail:
                end = len(tail)
                try:
                    tail.decode("utf-8")
                except UnicodeDecodeError as exc:
                    if exc.end == end and exc.reason == "unexpected end of data":
                        tail = tail[:exc.start]
            cursor += len(tail)
            output = tail.decode("utf-8", errors="replace")
            remaining = cursor < log.stat().st_size
        else:
            output, remaining = "", False
        return {"process": self.process_view(row), "output": output, "cursor": cursor, "remaining": remaining,
                "done": row["status"] in {"succeeded", "failed", "interrupted", "canceled"}}

    def pause_process(self, payload):
        return self.change_process(payload, signal.SIGSTOP, "paused", "running", {"download", "run"})

    def resume_process(self, payload):
        return self.change_process(payload, signal.SIGCONT, "running", "paused", {"download", "run"})

    def change_process(self, payload, signum, status, expected, types):
        with self.lock:
            identity, session = self.active(payload)
            if session["kind"] not in types or self.process_row(identity)["status"] != expected:
                raise ValueError("The operation is not available for this session.")
            self.workspace({"workspace": session["workspace"]["id"]}, write=True)
            os.killpg(session["child"].pid, signum)
            with self.connection() as db:
                db.execute("UPDATE processes SET status=? WHERE id=?", (status, identity))
        return {"process": self.process_view(self.process_row(identity))}

    def interrupt_process(self, payload):
        with self.lock:
            identity, session = self.active(payload)
            self.workspace({"workspace": session["workspace"]["id"]}, write=True)
            self.signal_session(session, signal.SIGINT)
        return {"process": self.process_view(self.process_row(identity))}

    def stop_process(self, payload):
        with self.lock:
            identity, session = self.active(payload)
            session["canceled"] = True
            self.signal_session(session, signal.SIGCONT)
            self.signal_session(session, signal.SIGTERM)
            with self.connection() as db:
                db.execute("UPDATE processes SET status='stopping' WHERE id=?", (identity,))
            guard = threading.Timer(3, self.force_stop, args=(identity,))
            guard.daemon = True
            guard.start()
        return {"process": self.process_view(self.process_row(identity))}

    @staticmethod
    def signal_session(session, signum):
        identity = session["child"].pid
        groups = {identity}
        try:
            if session["master"] is not None:
                raw = fcntl.ioctl(session["master"], termios.TIOCGPGRP, b"\0" * 4)
                foreground = struct.unpack("i", raw)[0]
                if foreground > 0:
                    groups.add(foreground)
        except (AttributeError, OSError):
            pass
        for group in groups:
            try:
                os.killpg(group, signum)
            except ProcessLookupError:
                pass

    def force_stop(self, identity):
        with self.lock:
            session = self.processes.get(identity)
            if session is not None:
                self.signal_session(session, signal.SIGKILL)

    @staticmethod
    def port_number(value):
        if isinstance(value, bool) or not isinstance(value, (int, str)) or not str(value).isdecimal() or not 1024 <= int(value) <= 65535:
            raise ValueError("The local port must be between 1024 and 65535.")
        return int(value)

    def suggest_recipe(self, payload):
        ws = self.workspace(payload)
        cwd = self.resolve(ws, payload.get("path", ""))
        if not cwd.is_dir():
            raise ValueError("Choose the project folder.")
        recipes = {}
        for kind, recipe in discover(cwd).items():
            args = recipe["argv"]
            recipes[kind] = {**recipe, "command": shlex.join(args)}
        return {"recipes": recipes, "path": self.entry(ws, cwd)["path"]}

    def suggest_run(self, payload):
        recipe = self.suggest_recipe(payload)["recipes"].get("run")
        return recipe or {}

    def preview_file(self, payload):
        ws = self.workspace(payload)
        folder = "/".join(relative_parts(payload.get("root", "")))
        root = self.resolve(ws, folder)
        if not root.is_dir():
            raise ValueError("Choose the project folder.")
        path = self.resolve(ws, payload.get("path", ""), allow_root=False)
        mime = standalone_preview_mime(path)
        if not path.is_relative_to(root) or not path.is_file() or not mime:
            raise ValueError("Choose a previewable file in the project folder.")

        def resolve_asset(relative):
            current = self.workspace({"workspace": ws["id"]})
            current_root = self.resolve(current, folder)
            if current_root != root:
                raise PermissionError("The preview folder changed.")
            asset = self.resolve(current, "/".join(relative_parts(folder) + relative_parts(relative)))
            if asset.is_dir():
                asset = self.resolve(current, asset.relative_to(self.resolve(current)).as_posix() + "/index.html")
            if not asset.is_file() or not self.visible(asset) or asset.suffix.lower() not in STATIC_TYPES:
                raise FileNotFoundError
            self.check_file_policy(self.permission_paths(current), asset, FILE_LEVELS["read"])
            return asset

        relative = path.relative_to(root).as_posix()
        resolve_asset(relative)
        key = ws["id"], folder
        with self.lock:
            if self.closed.is_set():
                raise ValueError("The bridge has stopped.")
            stale = [ident for ident, item in self.previews.items()
                     if time.monotonic() - item.last_used > 900]
            for ident in stale:
                self.previews.pop(ident).close()
            if key not in self.previews:
                if len(self.previews) >= 8:
                    oldest = min(self.previews, key=lambda ident: self.previews[ident].last_used)
                    self.previews.pop(oldest).close()
                self.previews[key] = ProjectPreview(resolve_asset)
            url = self.previews[key].url(relative)
        return {"url": url, "path": relative, "mime": mime}

    def preview(self, payload):
        self.workspace(payload)
        return self.loopback_preview(payload)

    def loopback_preview(self, payload):
        port = self.port_number(payload.get("port"))
        path = payload.get("path", "/")
        if (not isinstance(path, str) or len(path) > 8192 or path.startswith("//")
                or "\\" in path or not path.startswith("/") or any(ord(c) < 32 for c in path)):
            raise ValueError("The preview path must be local.")
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=1.5)
        try:
            connection.request("HEAD", path)
            status = connection.getresponse().status
        except (OSError, http.client.HTTPException, UnicodeEncodeError):
            status = None
        finally:
            connection.close()
        return {"url": f"http://127.0.0.1:{port}{path}", "reachable": status is not None, "status": status}

    def git(self, cwd, args, timeout=20, accepted=(0,)):
        binary = shutil.which("git")
        if binary is None:
            raise ValueError("Git is not available on Termux.")
        environment = dict(os.environ, GIT_TERMINAL_PROMPT="0", GIT_LITERAL_PATHSPECS="1")
        for key in ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_CONFIG_COUNT", "GIT_EXTERNAL_DIFF"):
            environment.pop(key, None)
        try:
            result = subprocess.run([binary, "-C", str(cwd), "-c", "core.hooksPath=/dev/null",
                                     "-c", "core.fsmonitor=false", *args],
                                    capture_output=True, env=environment, timeout=timeout)
        except subprocess.TimeoutExpired as exc:
            raise ValueError("The Git did not respond within the timeout.") from exc
        if result.returncode not in accepted:
            error = result.stderr.decode("utf-8", errors="replace").strip().splitlines()
            message = error[0] if error else "The Git command failed."
            # Git can include credentialized remotes or paths in error messages.
            message = re.sub(r"https?://[^\s]+", "[remoto]", message)
            raise ValueError(message[:300])
        return result.stdout

    def git_root(self, ws, payload):
        base = self.resolve(ws)
        folder = self.resolve(ws, payload.get("path", ""), must_exist=False)
        while folder != base and not folder.is_dir():
            folder = folder.parent
        repo = Path(os.fsdecode(self.git(folder, ["rev-parse", "--show-toplevel"])).strip())
        if not repo.is_relative_to(base) or repo.is_symlink():
            raise PermissionError("Authorize the repository root in Workspace.")
        return repo

    def git_paths(self, ws, repo, values):
        if not isinstance(values, list) or not values or len(values) > 300:
            raise ValueError("Select the files that will be included in this Git operation.")
        permitted = []
        for value in values:
            source = self.resolve(ws, value, must_exist=False, allow_root=False)
            if not source.is_relative_to(repo):
                raise PermissionError("The path does not belong to the repository.")
            if source.is_dir():
                raise ValueError("Choose individual files for this operation.")
            permitted.append(source.relative_to(repo).as_posix())
        return list(dict.fromkeys(permitted))

    def git_changes(self, ws, repo):
        base = self.resolve(ws)
        raw = self.git(repo, ["status", "--porcelain=v1", "-z", "--untracked-files=all"])
        parts = raw.split(b"\0")
        index = 0
        changes = []
        while index < len(parts) and len(changes) < 1200:
            entry = parts[index]
            index += 1
            if len(entry) < 4:
                continue
            code, path = entry[:2].decode("ascii"), os.fsdecode(entry[3:])
            old = None
            if "R" in code or "C" in code:
                old = os.fsdecode(parts[index])
                index += 1
            try:
                for value in (path, old):
                    if value:
                        relative = (repo / value).relative_to(base).as_posix()
                        self.resolve(ws, relative, must_exist=False, allow_root=False)
            except (PermissionError, ValueError):
                continue
            changes.append({"path": (repo / path).relative_to(base).as_posix(), "status": code,
                            "original": (repo / old).relative_to(base).as_posix() if old else None})
        return changes

    def git_status(self, payload):
        ws = self.workspace(payload)
        repo = self.git_root(ws, payload)
        try:
            history = self.git(repo, ["log", "-18", "--format=%h%x1f%s%x1f%ct"])
        except ValueError:
            history = b""
        commits = []
        for line in history.decode("utf-8", errors="replace").splitlines():
            parts = line.split("\x1f")
            if len(parts) == 3:
                commits.append({"id": parts[0], "message": parts[1], "time": int(parts[2])})
        branch = self.git(repo, ["rev-parse", "--abbrev-ref", "HEAD"]).decode().strip() if commits else None
        if branch is None:
            try:
                branch = self.git(repo, ["symbolic-ref", "--short", "HEAD"]).decode().strip()
            except ValueError:
                branch = ""
        remotes = self.git(repo, ["remote"]).decode().strip().splitlines()
        changes = self.git_changes(ws, repo)
        if payload.get("summary") is True:
            self.git_summary(ws, repo, changes, bool(commits))
        try:
            ahead_behind = self.git(repo, ["rev-list", "--left-right", "--count", "HEAD...@{upstream}"]).split()
            ahead, behind = (int(value) for value in ahead_behind)
        except (ValueError, TypeError):
            ahead = behind = None
        return {"branch": branch, "changes": changes, "commits": commits, "remotes": remotes,
                "ahead": ahead, "behind": behind,
                "path": self.entry(ws, repo)["path"]}

    def git_summary(self, ws, repo, changes, has_head):
        args = ["diff", "--numstat", "-z", "--no-renames", "--no-ext-diff", "--no-textconv"]
        if has_head:
            args.append("HEAD")
        else:
            args.append("--cached")
        counts = {}
        base = self.resolve(ws)
        for record in self.git(repo, args).split(b"\0"):
            fields = record.split(b"\t", 2)
            if len(fields) == 3 and fields[0].isdigit() and fields[1].isdigit():
                path = (repo / os.fsdecode(fields[2])).relative_to(base).as_posix()
                counts[path] = (int(fields[0]), int(fields[1]))
        for change in changes:
            path = change["path"]
            if path in counts:
                additions, deletions = counts[path]
                if change["original"]:
                    deletions += counts.get(change["original"], (0, 0))[1]
                change.update(additions=additions, deletions=deletions)

    def git_diff(self, payload):
        ws = self.workspace(payload)
        path = payload.get("path", "")
        repo = self.git_root(ws, payload)
        request_path = self.resolve(ws, path, must_exist=False) if path else None
        changes = self.git_changes(ws, repo)
        paths = []
        for change in changes:
            candidate = self.resolve(ws, change["path"], must_exist=False)
            if request_path is None or candidate.is_relative_to(request_path):
                paths.append(change["path"])
                if change["original"]:
                    paths.append(change["original"])
        if not paths:
            return {"diff": ""}
        relative = self.git_paths(ws, repo, paths[:300])
        cmd = ["diff", "--no-ext-diff", "--no-textconv", "--no-color"]
        if payload.get("staged") is True:
            result = self.git(repo, [*cmd, "--cached", "--", *relative])
        elif payload.get("combined") is True:
            heads = self.git(repo, ["rev-parse", "--revs-only", "HEAD"]).strip()
            if heads:
                result = self.git(repo, [*cmd, "HEAD", "--", *relative])
            else:
                result = self.git(repo, [*cmd, "--cached", "--", *relative])
                result += self.git(repo, [*cmd, "--", *relative])
            for change in changes:
                if change["status"] == "??" and change["path"] in paths and len(result) < READ_LIMIT:
                    untracked = self.git_paths(ws, repo, [change["path"]])[0]
                    result += self.git(repo, [*cmd, "--no-index", "--", "/dev/null", untracked], accepted=(0, 1))
        else:
            result = self.git(repo, [*cmd, "--", *relative])
        return {"diff": result[:READ_LIMIT].decode("utf-8", errors="replace"),
                "truncated": len(result) > READ_LIMIT}

    def git_stage(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        repo = self.git_root(ws, payload)
        value = payload.get("file")
        stage = payload.get("stage")
        if not isinstance(stage, bool):
            raise ValueError("Inform whether the file should be staged.")
        with self.lock:
            change = next((item for item in self.git_changes(ws, repo) if item["path"] == value), None)
            if change is None:
                raise ValueError("The file has no pending changes.")
            selected = [value]
            if change["original"]:
                selected.append(change["original"])
            paths = self.git_paths(ws, repo, selected)
            args = ["add", "-A"] if stage else ["reset", "--quiet"]
            self.git(repo, [*args, "--", *paths])
        self.event(ws, "workspace.git.stage", {"path": value, "staged": stage})
        return {"path": value, "staged": stage}

    def git_branches(self, payload):
        ws = self.workspace(payload)
        repo = self.git_root(ws, payload)
        branches = self.git(repo, ["for-each-ref", "--format=%(refname:short)", "refs/heads"])
        current = self.git(repo, ["branch", "--show-current"]).decode("utf-8", errors="replace").strip()
        return {"branches": branches.decode("utf-8", errors="replace").splitlines(), "current": current}

    def git_checkout(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        repo = self.git_root(ws, payload)
        name = clean_text(payload.get("name"), "Branch", 170)
        if name.startswith("-"):
            raise ValueError("Invalid branch name.")
        with self.lock:
            self.git(repo, ["check-ref-format", "--branch", name])
            self.git(repo, ["show-ref", "--verify", "--quiet", f"refs/heads/{name}"])
            self.git(repo, ["switch", "--no-guess", "--", name])
        self.event(ws, "workspace.git.checkout", {"name": name})
        return {"branch": name}

    def git_commit(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        repo = self.git_root(ws, {"path": payload.get("directory", "")})
        message = clean_text(payload.get("message"), "commit message", 500)
        paths = self.git_paths(ws, repo, payload.get("paths"))
        with self.lock:
            if payload.get("staged_only") is True:
                records = self.git(repo, ["diff", "--cached", "--name-only", "--no-renames", "-z"])
                staged = set(filter(None, map(os.fsdecode, records.split(b"\0"))))
                if staged != set(paths):
                    raise ValueError("The staged files have changed. Update the list before committing.")
                self.git(repo, ["commit", "-m", message], timeout=45)
            else:
                # Keep unrelated staged work out of the commit. Newly added files need
                # staging first, and only the explicit paths are committed.
                previously_staged = self.git(repo, ["diff", "--cached", "--name-only", "-z"]).split(b"\0")
                pending = set(filter(None, map(os.fsdecode, previously_staged)))
                to_stage = [path for path in paths if path not in pending]
                if to_stage:
                    self.git(repo, ["add", "--", *to_stage])
                try:
                    self.git(repo, ["commit", "--only", "-m", message, "--", *paths], timeout=45)
                except ValueError:
                    if to_stage:
                        self.git(repo, ["reset", "--", *to_stage])
                    raise
            commit = self.git(repo, ["rev-parse", "--short", "HEAD"]).decode().strip()
        self.event(ws, "workspace.git.commit", {"id": commit, "paths": paths})
        return {"commit": commit}

    def git_branch(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        repo = self.git_root(ws, payload)
        name = clean_text(payload.get("name"), "Branch", 170)
        if name.startswith("-"):
            raise ValueError("Invalid branch name.")
        self.git(repo, ["check-ref-format", "--branch", name])
        if payload.get("checkout") is True:
            self.git(repo, ["switch", "-c", name])
        else:
            self.git(repo, ["branch", "--", name])
        self.event(ws, "workspace.git.branch", {"name": name, "checkedOut": payload.get("checkout") is True})
        return {"branch": name}

    def git_sync(self, payload):
        confirm(payload)
        ws = self.workspace(payload, write=True)
        repo = self.git_root(ws, payload)
        operation = payload.get("operation", "fetch")
        actions = {"fetch": ["fetch", "--all"], "pull": ["pull", "--ff-only"], "push": ["push"]}
        if operation not in actions:
            raise ValueError("Choose fetch, pull or push.")
        if operation == "push":
            names = self.git(repo, ["ls-tree", "-rz", "--name-only", "HEAD"]).split(b"\0")
            for name in names:
                if name and any(blocked_segment(piece) for piece in os.fsdecode(name).split("/")):
                    raise PermissionError("The commit contains a shareable out-of-access file.")
        self.git(repo, actions[operation], timeout=65)
        self.event(ws, "workspace.git.sync", {"operation": operation})
        return self.git_status(payload)

    def authorize_task(self, action, payload, workspace_id, project_path=""):
        """Rebase a pre-authorized assistant operation into its project directory."""
        allow_read = {"files.list", "files.read", "files.read_image", "files.search"}
        allow_write = {"files.mkdir", "files.write", "files.move", "files.delete", "workspace.build.start", "workspace.test.start"}
        if action not in allow_read | allow_write or not isinstance(payload, dict) or not workspace_id:
            raise PermissionError("The action is not available for Órbita tasks.")
        operation = {"workspace": workspace_id}
        ws = self.workspace(operation, write=action in allow_write)
        base = relative_parts(project_path)
        if not self.resolve(ws, "/".join(base)).is_dir():
            raise ValueError("The task needs the project folder.")
        policies = self.permission_paths(ws)
        level = {"files.move": "manage", "files.delete": "delete"}.get(action, "edit" if action in allow_write else "read")
        allowed_fields = {
            "files.list": {"path", "limit", "filter", "glob"},
            "files.read": {"path", "start_line", "end_line"},
            "files.read_image": {"path"},
            "files.search": {"path", "query", "content", "limit", "exact", "regex", "case_insensitive", "glob", "output_mode", "context_lines", "multiline"},
            "files.mkdir": {"path", "parents"},
            "files.write": {"path", "text", "expected_version"},
            "files.move": {"path", "destination"},
            "files.delete": {"path"},
            "workspace.build.start": {"path"},
            "workspace.test.start": {"path", "expected_argv"},
        }
        operation.update({key: value for key, value in payload.items() if key in allowed_fields[action]})
        for field in (("path", "destination") if action == "files.move" else ("path",)):
            user_path = relative_parts(operation.get(field, ""))
            if operation.get("filter") in {"favorites"} or (action in {"files.read", "files.read_image", "files.mkdir", "files.write", "files.move", "files.delete"} and not user_path):
                raise ValueError("Specify a project file or folder.")
            scoped = "/".join(user_path if base and user_path[:len(base)] == base else base + user_path)
            resolved = self.resolve(ws, scoped, must_exist=False)
            self.check_file_policy(policies, resolved, FILE_LEVELS[level], share=action in allow_read,
                                   include_descendants=action in {"files.move", "workspace.build.start", "workspace.test.start"})
            operation[field] = scoped
        operation["confirm"] = action in allow_write
        return operation

    def handle_task(self, action, payload, workspace_id, project_path="", *, publish_chat=False):
        operation = self.authorize_task(action, payload, workspace_id, project_path)
        ws = self.workspace(operation)
        restrictions = tuple(path for path, rule in self.permission_paths(ws)
                             if rule["access"] == "private" or rule["localOnly"])
        token = ACTOR.set("assistant")
        hidden = PRIVATE_PATHS.set(restrictions)
        try:
            if (publish_chat and self.chat_output is not None and action == "files.write"
                    and workspace_id == "chat-files" and ws["root"] == "chat-files" and not ws["path"]
                    and "/" not in operation["path"]):
                return self.publish_chat_file(ws, operation)
            return self.handle(action, operation)
        finally:
            PRIVATE_PATHS.reset(hidden)
            ACTOR.reset(token)
