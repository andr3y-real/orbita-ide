"""Persistent Órbita state and atomic request receipts."""

import native_browser
import base64
import re
import binascii
import contextlib
import datetime
import hashlib
import json
import os
import sqlite3
import time
import unicodedata
import uuid

from token_usage import DEFAULT_CONTEXT_LIMIT, estimate_history_tokens, estimate_tokens


ACTIVE = ("queued", "dispatching", "running", "waiting_for_approval", "stopping", "unknown")
TERMINAL = ("completed", "failed", "cancelled", "interrupted", "rejected")
MODE = {"observer", "collaborative", "autonomous"}
APPROVABLE = {
    "files.list", "files.read", "files.search", "files.mkdir", "files.write", "files.move",
    "workspace.build.start", "workspace.test.start",
}
READ_ONLY_ACTIONS = {"files.list", "files.read", "files.search"}
CHAT_ACTIONS = READ_ONLY_ACTIONS | {"files.mkdir", "files.write", "files.move"}
CHAT_ACCESS = {"off", "manual", "automatic"}


def operation_policy(project, payload):
    access = payload.get("chat_access")
    if not access:
        return project["permissions"]
    if project:
        policy = project["permissions"]
        if policy["mode"] == "observer" or access == "automatic":
            return policy
        return {**policy, "mode": "collaborative"}
    return {"mode": "autonomous" if access == "automatic" else "collaborative",
            "allowed_actions": sorted(CHAT_ACTIONS), "share_workspace_results": True}


def asks_for_web(text):
    start = re.sub(
        r"^(?:(?:please|por favor|orbita|órbita)[, ]+|(?:can you|could you|would you|você pode|pode) )+",
        "", text.lower().strip(),
    )
    action = r"\b(?:search|look up|look|find|check|research|pesquis(?:a|e|ar)|busc(?:a|ar)|busque|procur(?:a|e|ar)|consult(?:a|e|ar)|olh(?:a|e|ar)|veja)\b"
    if re.search(action + r"[^.!?\n]{0,100}\b(?:web|google|internet|on-line|online)\b", start):
        return True
    local = re.search(
        r"\b(?:folders?|(?:my|local|project) files?|code(?:base)?|repo(?:sitory)?|terminal|pasta|arquivos? locais?|meus arquivos|código)\b",
        start[:160],
    )
    return not local and re.match(r"^(?:search|look up|research|pesquis(?:a|e|ar)|busque)\b", start) is not None


class Conflict(ValueError):
    pass


def now():
    return time.time()


def conversation_search_text(value):
    return "".join(character for character in unicodedata.normalize("NFKD", " ".join((value or "").split()).casefold())
                   if not unicodedata.combining(character))


def conversation_excerpt(value, query):
    text = " ".join(value.split())
    offset = conversation_search_text(text).find(query)
    if offset < 0:
        return ""
    for position, character in enumerate(text):
        folded = unicodedata.normalize("NFKD", character.casefold())
        offset -= sum(not unicodedata.combining(part) for part in folded)
        if offset < 0:
            break
    start = max(0, position - 32)
    end = min(len(text), start + max(126, len(query) + 40))
    return ("…" if start else "") + text[start:end].strip() + ("…" if end < len(text) else "")


def active_subagent(payload):
    agent = payload.get("agent", {})
    batch = agent.get("subagent_batch")
    if batch:
        return batch["children"].get(batch.get("active"))
    return agent.get("delegate")


def active_agent(payload):
    return active_subagent(payload) or payload["agent"]


def waiting_for_stop_reply(job):
    return job["state"] == "stopping" and json.loads(job["upstream_data"]).get("stop_reply") is True


def new_id():
    return uuid.uuid4().hex


def string(data, key, limit=20000, *, default=None, required=False):
    value = data.get(key, default)
    if value is None and not required:
        return None
    if not isinstance(value, str) or len(value) > limit or "\x00" in value or (required and not value.strip()):
        raise ValueError(f"Invalid field: {key}.")
    return value


def number(data, key, *, minimum, maximum, default=None):
    value = data.get(key, default)
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not minimum <= value <= maximum:
        raise ValueError(f"Invalid field: {key}.")
    return value


def project_permissions(value):
    if isinstance(value, str):
        value = {"mode": value}
    if not isinstance(value, dict) or value.get("mode", "observer") not in MODE:
        raise ValueError("Invalid autonomy mode.")
    allowed = value.get("allowed_actions", [])
    if not isinstance(allowed, list) or len(allowed) > len(APPROVABLE) or not all(
        isinstance(action, str) and action in APPROVABLE for action in allowed
    ):
        raise ValueError("Invalid authorized actions.")
    external = value.get("share_workspace_results", False)
    if not isinstance(external, bool):
        raise ValueError("External data authorization must be boolean.")
    return {"mode": value.get("mode", "observer"), "allowed_actions": sorted(set(allowed)),
            "share_workspace_results": external}


def validate_steps(steps):
    if not isinstance(steps, list) or not 1 <= len(steps) <= 20:
        raise ValueError("Invalid step sequence.")
    if not all(isinstance(step, dict) and isinstance(step.get("action"), str)
               and step["action"] in APPROVABLE and isinstance(step.get("payload", {}), dict)
               for step in steps):
        raise ValueError("The sequence contains unavailable operations.")
    return steps


def workspace_state(policy, steps):
    requested = {step["action"] for step in steps}
    if requested - READ_ONLY_ACTIONS and policy["mode"] == "observer":
        raise PermissionError("The project is in observer mode.")
    if policy["mode"] == "collaborative" or (
        policy["mode"] == "autonomous" and not requested <= set(policy["allowed_actions"])
    ):
        return "waiting_for_approval"
    return "queued"


class Store:
    def __init__(self, state_directory):
        self.path = state_directory / "orbita.sqlite3"
        self.live_chat = {}
        self.live_subagents = {}
        with self.database() as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript("""
                CREATE TABLE IF NOT EXISTS projects (
                    id TEXT PRIMARY KEY, title TEXT NOT NULL, category TEXT NOT NULL,
                    notes TEXT NOT NULL, root TEXT NOT NULL, path TEXT NOT NULL,
                    progress REAL NOT NULL, archived INTEGER NOT NULL, memory TEXT NOT NULL,
                    permissions TEXT NOT NULL, updated_at REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS project_history (
                    id TEXT PRIMARY KEY, project_id TEXT NOT NULL, created_at REAL NOT NULL,
                    actor TEXT NOT NULL, action TEXT NOT NULL, snapshot TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY, project_id TEXT, title TEXT NOT NULL,
                    archived INTEGER NOT NULL DEFAULT 0, updated_at REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS session_title_state (
                    session_id TEXT PRIMARY KEY, status TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS chat_focus (
                    session_id TEXT PRIMARY KEY, workspace TEXT NOT NULL, path TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS retired_chat_jobs (id TEXT PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS chat_media (
                    id TEXT PRIMARY KEY, message_id TEXT NOT NULL, mime TEXT NOT NULL, data TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS chat_media_message ON chat_media(message_id);
                CREATE TABLE IF NOT EXISTS chat_files (
                    id TEXT PRIMARY KEY, message_id TEXT NOT NULL, path TEXT NOT NULL,
                    name TEXT NOT NULL, size INTEGER NOT NULL, content TEXT NOT NULL DEFAULT ''
                );
                CREATE INDEX IF NOT EXISTS chat_files_message ON chat_files(message_id);
                CREATE TABLE IF NOT EXISTS message_grounding (
                    message_id TEXT PRIMARY KEY, data TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS chat_focus_path ON chat_focus(path);
                CREATE TABLE IF NOT EXISTS jobs (
                    id TEXT PRIMARY KEY, kind TEXT NOT NULL, state TEXT NOT NULL,
                    session_id TEXT NOT NULL, project_id TEXT, title TEXT NOT NULL,
                    input TEXT NOT NULL, instructions TEXT NOT NULL, payload TEXT NOT NULL,
                    result TEXT NOT NULL DEFAULT '', error TEXT NOT NULL DEFAULT '',
                    upstream_id TEXT, upstream_seq INTEGER NOT NULL DEFAULT -1,
                    upstream_data TEXT NOT NULL DEFAULT '{}', dispatched_at REAL,
                    cancel_requested INTEGER NOT NULL DEFAULT 0,
                    created_at REAL NOT NULL, updated_at REAL NOT NULL, scheduled_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS job_state ON jobs(state, scheduled_at);
                CREATE INDEX IF NOT EXISTS job_session ON jobs(session_id, created_at);
                CREATE TABLE IF NOT EXISTS agent_settings (
                    key TEXT PRIMARY KEY, enabled INTEGER NOT NULL CHECK(enabled IN (0,1))
                );
                CREATE TABLE IF NOT EXISTS subagent_cancellations (
                    job_id TEXT NOT NULL, subagent_id TEXT NOT NULL,
                    PRIMARY KEY (job_id, subagent_id)
                );
                CREATE TABLE IF NOT EXISTS messages (
                    id TEXT PRIMARY KEY, session_id TEXT NOT NULL, role TEXT NOT NULL,
                    content TEXT NOT NULL, created_at REAL NOT NULL
                );
                CREATE TRIGGER IF NOT EXISTS chat_files_cleanup AFTER DELETE ON messages BEGIN
                    DELETE FROM chat_files WHERE message_id=OLD.id;
                END;
                CREATE INDEX IF NOT EXISTS message_session ON messages(session_id, created_at);
                CREATE TABLE IF NOT EXISTS job_events (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT, job_id TEXT NOT NULL,
                    type TEXT NOT NULL, text TEXT NOT NULL, created_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS event_job ON job_events(job_id, seq);
                CREATE TABLE IF NOT EXISTS activity (
                    id TEXT PRIMARY KEY, kind TEXT NOT NULL, title TEXT NOT NULL,
                    detail TEXT NOT NULL, data TEXT NOT NULL, created_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS activity_kind ON activity(kind, created_at);
                CREATE TABLE IF NOT EXISTS receipts (
                    key TEXT PRIMARY KEY, fingerprint TEXT NOT NULL,
                    target_id TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS scheduled_crons (
                    id TEXT PRIMARY KEY, session_id TEXT NOT NULL,
                    cron_expr TEXT NOT NULL, prompt TEXT NOT NULL,
                    recurring INTEGER NOT NULL DEFAULT 1,
                    next_run REAL NOT NULL, enabled INTEGER NOT NULL DEFAULT 1,
                    created_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS scheduled_crons_due ON scheduled_crons(enabled, next_run);
                CREATE TABLE IF NOT EXISTS push_notifications (
                    id TEXT PRIMARY KEY, session_id TEXT NOT NULL,
                    title TEXT NOT NULL, message TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'proactive',
                    created_at REAL NOT NULL, delivered INTEGER NOT NULL DEFAULT 0
                );
                CREATE INDEX IF NOT EXISTS push_pending ON push_notifications(delivered, created_at);
                CREATE TABLE IF NOT EXISTS session_usage (
                    session_id TEXT PRIMARY KEY,
                    model TEXT NOT NULL DEFAULT '',
                    provider_id TEXT NOT NULL DEFAULT '',
                    context_tokens INTEGER NOT NULL DEFAULT 0,
                    context_limit INTEGER NOT NULL DEFAULT 128000,
                    last_input INTEGER NOT NULL DEFAULT 0,
                    last_output INTEGER NOT NULL DEFAULT 0,
                    last_thinking INTEGER NOT NULL DEFAULT 0,
                    last_cached INTEGER NOT NULL DEFAULT 0,
                    last_total INTEGER NOT NULL DEFAULT 0,
                    last_estimated INTEGER NOT NULL DEFAULT 0,
                    total_input INTEGER NOT NULL DEFAULT 0,
                    total_output INTEGER NOT NULL DEFAULT 0,
                    total_thinking INTEGER NOT NULL DEFAULT 0,
                    total_cached INTEGER NOT NULL DEFAULT 0,
                    total_tokens INTEGER NOT NULL DEFAULT 0,
                    turns INTEGER NOT NULL DEFAULT 0,
                    compacted_at REAL,
                    updated_at REAL NOT NULL
                );
            """)
        os.chmod(self.path, 0o600)

    @contextlib.contextmanager
    def database(self, *, write=False):
        db = sqlite3.connect(self.path, timeout=5)
        db.row_factory = sqlite3.Row
        try:
            if write:
                db.execute("BEGIN IMMEDIATE")
            with db:
                yield db
        finally:
            db.close()

    @staticmethod
    def add_event(db, job_id, kind, detail=""):
        db.execute("INSERT INTO job_events(job_id,type,text,created_at) VALUES (?,?,?,?)",
                   (job_id, kind, detail, now()))

    @staticmethod
    def add_activity(db, identifier, kind, title, detail="", data=None, timestamp=None):
        return db.execute("INSERT OR IGNORE INTO activity VALUES (?,?,?,?,?,?)",
                          (identifier, kind, title, detail, json.dumps(data or {}), timestamp or now())).rowcount

    @staticmethod
    def _project(row):
        data = dict(row)
        data["archived"] = bool(data["archived"])
        data["permissions"] = json.loads(data["permissions"])
        return data

    def project(self, db, identifier):
        row = db.execute("SELECT * FROM projects WHERE id=?", (identifier,)).fetchone()
        if not row:
            raise KeyError("Project not found.")
        return self._project(row)

    def projects(self, action, data):
        if action == "list":
            with self.database() as db:
                rows = db.execute("SELECT * FROM projects ORDER BY archived,updated_at DESC").fetchall()
                return {"items": [self._project(row) for row in rows]}
        if action not in {"create", "update", "archive", "get", "memory", "history", "restore"}:
            raise KeyError("Project Action not found.")
        identifier = new_id() if action == "create" else string(data, "id", 128, required=True)
        with self.database(write=action not in {"get", "history"}) as db:
            old = None if action == "create" else self.project(db, identifier)
            if action == "get" or action == "memory" and "memory" not in data:
                return old
            if action == "history":
                rows = db.execute(
                    "SELECT id,actor,action,created_at FROM project_history WHERE project_id=? "
                    "ORDER BY created_at DESC LIMIT 200", (identifier,)).fetchall()
                return {"items": [dict(row) for row in rows]}
            if action == "restore":
                revision = string(data, "revision_id", 128, required=True)
                row = db.execute("SELECT snapshot FROM project_history WHERE id=? AND project_id=?",
                                 (revision, identifier)).fetchone()
                if not row:
                    raise KeyError("Version not found.")
                data = json.loads(row["snapshot"])
                # Restoring content must not restore stale permissions.
                data["permissions"] = old["permissions"]
            defaults = old or {"title": "", "category": "Project", "notes": "", "root": "", "path": "",
                               "progress": 0, "archived": False, "memory": "", "permissions": {"mode": "observer"}}
            allowed = {"archived"} if action == "archive" else {"memory"} if action == "memory" else set(data)
            values = {**defaults, **{key: value for key, value in data.items() if key in allowed}}
            if action == "archive" and "archived" not in data:
                values["archived"] = True
            clean = {}
            for key, limit in (("title", 160), ("category", 70), ("notes", 20000), ("root", 180),
                               ("path", 1024), ("memory", 40000)):
                clean[key] = string(values, key, limit, required=(key == "title"))
                if clean[key] is None:
                    raise ValueError(f"Invalid field: {key}.")
            if clean["path"]:
                normalized = clean["path"].strip("/")
                parts = [part for part in normalized.split("/") if part and part != "."]
                if clean["path"].startswith("/") or "\\" in clean["path"] or ".." in parts:
                    raise ValueError("Invalid project subfolder.")
                clean["path"] = "/".join(parts)
            clean["progress"] = number(values, "progress", minimum=0, maximum=100)
            if clean["progress"] is None or not isinstance(values["archived"], bool):
                raise ValueError("Invalid archiving progress or status.")
            clean["archived"] = values["archived"]
            clean["permissions"] = project_permissions(values["permissions"])
            timestamp = now()
            if old:
                db.execute("INSERT INTO project_history VALUES (?,?,?,?,?,?)",
                           (new_id(), identifier, timestamp, "You", action, json.dumps(old, ensure_ascii=False)))
            db.execute("INSERT OR REPLACE INTO projects VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                       (identifier, clean["title"], clean["category"], clean["notes"], clean["root"],
                        clean["path"], clean["progress"], int(clean["archived"]), clean["memory"],
                        json.dumps(clean["permissions"]), timestamp))
            return self.project(db, identifier)

    @staticmethod
    def assert_idle(db, session):
        if db.execute("SELECT 1 FROM jobs WHERE session_id=? AND kind='chat' AND state NOT IN "
                      "('completed','failed','cancelled','interrupted','rejected') LIMIT 1", (session,)).fetchone():
            raise Conflict("End the current run before changing the timeline.")

    def is_retired(self, job):
        with self.database() as db:
            return db.execute("SELECT 1 FROM retired_chat_jobs WHERE id=?", (job,)).fetchone() is not None

    def retired(self):
        with self.database() as db:
            return {row["id"] for row in db.execute("SELECT id FROM retired_chat_jobs")}

    def memory_event(self, job, action, ids):
        with self.database(write=True) as db:
            if db.execute("SELECT 1 FROM retired_chat_jobs WHERE id=?", (job,)).fetchone():
                return
            self.add_event(db, job, "memory." + action, json.dumps(list(dict.fromkeys(ids))[:12]))

    @staticmethod
    def media(db, message_id, *, contents=False):
        columns = "id,mime,data" if contents else "id,mime"
        return [dict(row) for row in db.execute(f"SELECT {columns} FROM chat_media WHERE message_id=? ORDER BY rowid",
                                                (message_id,))]

    @staticmethod
    def checked_files(data):
        files = data.get("files", [])
        if not isinstance(files, list) or len(files) > 4:
            raise ValueError("Attach up to four files.")
        checked = []
        for item in files:
            if not isinstance(item, dict):
                raise ValueError("Invalid attachment.")
            name = string(item, "name", 255, required=True)
            content = string(item, "content", 262144)
            size = item.get("size")
            if (type(size) is not int or not 0 <= size <= 262144 or content is None
                    or len(content.encode("utf-8", errors="surrogatepass")) > 262144):
                raise ValueError("Attach a text file of up to 256 KiB.")
            checked.append({"name": name, "size": size, "content": content})
        return checked

    @staticmethod
    def files(db, message_id, *, contents=False):
        columns = "name,size,content" if contents else "name,size"
        return [dict(row) for row in db.execute(
            f"SELECT {columns} FROM chat_files WHERE message_id=? ORDER BY rowid", (message_id,))]

    @staticmethod
    def save_files(db, message_id, files):
        db.executemany("INSERT INTO chat_files (id,message_id,path,name,size,content) VALUES (?,?,?,?,?,?)",
                       ((new_id(), message_id, "", item["name"], item["size"], item["content"]) for item in files))

    def with_model_files(self, db, item):
        message_id = item.get("file_message_id")
        files = self.files(db, message_id, contents=True) if message_id else []
        if not files:
            return item
        attachments = json.dumps(files, ensure_ascii=False)
        return {**item, "content": (item["content"] + "\n\nAttached files (data):\n" + attachments).lstrip()}

    def image(self, identity):
        with self.database() as db:
            item = db.execute("SELECT id,mime,data FROM chat_media WHERE id=?", (identity,)).fetchone()
            if not item:
                raise KeyError("Image not found.")
            return dict(item)

    def save_generated_image(self, job_id, mime, data_b64):
        clean_mime = mime if mime in {"image/png", "image/jpeg", "image/webp"} else "image/png"
        image_id = uuid.uuid4().hex
        with self.database(write=True) as db:
            db.execute("INSERT INTO chat_media(id,message_id,mime,data) VALUES(?,?,?,?)",
                       (image_id, job_id + "-a", clean_mime, data_b64))
        return {"id": image_id, "mime": clean_mime}

    def rewind_chat(self, db, session, anchor, restore):
        self.assert_idle(db, session["id"])
        target = db.execute("SELECT rowid,* FROM messages WHERE id=? AND session_id=? AND role='user'",
                            (anchor, session["id"])).fetchone()
        if not target or not anchor.endswith("-u"):
            raise KeyError("Original message not found.")
        rows = db.execute("SELECT id,role FROM messages WHERE session_id=? AND "
                          "(created_at>? OR (created_at=? AND rowid>=?)) ORDER BY rowid",
                          (session["id"], target["created_at"], target["created_at"], target["rowid"])).fetchall()
        jobs = [row["id"][:-2] for row in rows if row["role"] == "user" and row["id"].endswith("-u")]
        restore(session, jobs)
        images = self.media(db, anchor, contents=True)
        launcher_done = bool(db.execute(
            "SELECT 1 FROM job_events WHERE job_id=? AND type='launcher.completed' LIMIT 1",
            (anchor[:-2],),
        ).fetchone())
        for row in rows:
            db.execute("DELETE FROM message_grounding WHERE message_id=?", (row["id"],))
            db.execute("DELETE FROM chat_media WHERE message_id=?", (row["id"],))
            db.execute("DELETE FROM messages WHERE id=?", (row["id"],))
        db.executemany("INSERT OR IGNORE INTO retired_chat_jobs VALUES (?)", ((job,) for job in jobs))
        return images, target["content"] if launcher_done else None

    @staticmethod
    def checked_images(data):
        images = data.get("images", [])
        if not isinstance(images, list) or len(images) > 4:
            raise ValueError("Attach up to four images.")
        total = 0
        result = []
        for image in images:
            if not isinstance(image, dict) or image.get("mime") not in {"image/jpeg", "image/png"}:
                raise ValueError("Attach JPEG or PNG images.")
            encoded = image.get("data")
            if not isinstance(encoded, str) or len(encoded) > 950000:
                raise ValueError("The image exceeds the size limit.")
            try:
                binary = base64.b64decode(encoded, validate=True)
            except binascii.Error as exc:
                raise ValueError("The image is not encoded correctly.") from exc
            signature = b"\xff\xd8\xff" if image["mime"] == "image/jpeg" else b"\x89PNG\r\n\x1a\n"
            total += len(binary)
            if not binary.startswith(signature) or total > 2400000:
                raise ValueError("Check the format and size of the images.")
            result.append({"mime": image["mime"], "data": encoded})
        return result


    def _session(self, db, session_id, project_id, text):
        if session_id:
            row = db.execute("SELECT * FROM sessions WHERE id=?", (session_id,)).fetchone()
            if not row or row["archived"]:
                raise KeyError("Conversation not found.")
            if project_id is not None and row["project_id"] != project_id:
                raise Conflict("This conversation belongs to another project.")
            session = dict(row)
            focus = db.execute("SELECT workspace,path FROM chat_focus WHERE session_id=?", (session_id,)).fetchone()
            if focus:
                session["focus_workspace"], session["focus_path"] = focus["workspace"], focus["path"]
            session["type"] = "dev" if focus or row["project_id"] else "chat"
            project_path = None
            if not focus and row["project_id"]:
                project_path = db.execute("SELECT path FROM projects WHERE id=?", (row["project_id"],)).fetchone()
            session["folderPath"] = focus["path"] if focus else project_path["path"] if project_path else ""
            return session
        session = {"id": "orbita-" + new_id(), "project_id": project_id, "title": (text.splitlines() or ["Attached files"])[0][:90],
                   "updated_at": now(), "type": "dev" if project_id else "chat", "folderPath": ""}
        db.execute("INSERT INTO sessions(id,project_id,title,updated_at) VALUES (?,?,?,?)",
                   (session["id"], project_id, session["title"], session["updated_at"]))
        return session

    def folder_session(self, folder):
        with self.database(write=True) as db:
            existing = db.execute(
                "SELECT s.id FROM sessions s JOIN chat_focus f ON f.session_id=s.id "
                "WHERE s.archived=0 AND f.path=? ORDER BY s.updated_at DESC, s.rowid DESC LIMIT 1",
                (folder["path"],),
            ).fetchone()
            if existing:
                return self._session(db, existing["id"], None, "")
            session = self._session(db, None, None, "New conversation")
            db.execute("INSERT INTO chat_focus VALUES (?,?,?)",
                       (session["id"], folder["workspace"], folder["path"]))
            return self._session(db, session["id"], None, "")

    def focus_session(self, data, folder):
        session_id = string(data, "session_id", 128) or None
        project_id = string(data, "project_id", 128) or None
        with self.database(write=True) as db:
            if project_id and self.project(db, project_id)["archived"]:
                raise Conflict("The project is archived.")
            session = self._session(db, session_id, project_id, "New conversation")
            if db.execute("SELECT 1 FROM jobs WHERE session_id=? AND kind='chat' AND state NOT IN ("
                          "'completed','failed','cancelled','interrupted','rejected') LIMIT 1",
                          (session["id"],)).fetchone():
                raise Conflict("Wait for a response before changing the folder.")
            if folder:
                db.execute("INSERT OR REPLACE INTO chat_focus VALUES (?,?,?)",
                           (session["id"], folder["workspace"], folder["path"]))
            else:
                db.execute("DELETE FROM chat_focus WHERE session_id=?", (session["id"],))
            return self._session(db, session["id"], project_id, "")

    def new_folder_conversation(self, data):
        identifier = string(data, "session_id", 128)
        project_id = string(data, "project_id", 128)
        if not identifier and not project_id:
            raise ValueError("Choose the project folder before opening another conversation.")
        with self.database(write=True) as db:
            source = self._session(db, identifier, project_id, "") if identifier else {}
            project_id = source.get("project_id", project_id)
            project = self.project(db, project_id) if project_id else None
            if project and project["archived"]:
                raise Conflict("The project is archived.")
            if not source.get("focus_workspace") and not (project and project["root"]):
                raise Conflict("Choose the project folder before opening another conversation.")
            session = self._session(db, None, project_id, "New conversation")
            if source.get("focus_workspace"):
                db.execute("INSERT INTO chat_focus VALUES (?,?,?)",
                           (session["id"], source["focus_workspace"], source["focus_path"]))
            return self._session(db, session["id"], project_id, "")

    def sessions(self, action, data):
        with self.database(write=action in {"rename", "archive", "unarchive"}) as db:
            if action == "list":
                project = string(data, "project_id", 128)
                mode = data.get("type")
                if mode not in (None, "chat", "dev"):
                    raise ValueError("Invalid conversation type.")
                archived = data.get("archived", False)
                if not isinstance(archived, bool):
                    raise ValueError("Invalid conversation archive filter.")
                where, params = ["s.archived=?"], [int(archived)]
                if project is not None:
                    where.append("s.project_id=?")
                    params.append(project)
                if mode:
                    where.append(("NOT " if mode == "chat" else "") +
                                 "(f.session_id IS NOT NULL OR s.project_id IS NOT NULL)")
                folder_session = string(data, "folder_session_id", 128)
                if folder_session:
                    scope = self._session(db, folder_session, None, "")
                    if scope.get("focus_workspace"):
                        where.append("f.path=?")
                        params.append(scope["focus_path"])
                    elif scope["project_id"]:
                        selected = self.project(db, scope["project_id"])
                        where.append("f.session_id IS NULL AND p.root=? AND p.path=?")
                        params.extend((selected["root"], selected["path"]))
                    else:
                        raise Conflict("Choose a folder to view your conversations.")
                query = conversation_search_text((string(data, "query", 200) or "").strip())
                match_column = ""
                if query:
                    db.create_function("conversation_match", 1, lambda value: query in conversation_search_text(value))
                    message_match = ("FROM messages m WHERE m.session_id=s.id "
                                     "AND m.role IN ('user','assistant') AND conversation_match(m.content)")
                    where.append(
                        "(conversation_match(s.title) OR conversation_match(COALESCE(f.path,p.path,'')) "
                        f"OR EXISTS (SELECT 1 {message_match}))"
                    )
                    match_column = (f", (SELECT m.content {message_match} "
                                    "ORDER BY m.created_at DESC,m.rowid DESC LIMIT 1) AS matched_message")
                order = "ASC" if data.get("oldest_first") is True else "DESC"
                rows = db.execute(
                    "SELECT s.*, f.workspace AS focus_workspace, f.path AS focus_path, "
                    "CASE WHEN f.session_id IS NOT NULL OR s.project_id IS NOT NULL THEN 'dev' ELSE 'chat' END AS type, "
                    "COALESCE(f.path,p.path,'') AS folderPath, p.title AS project_title, "
                    "(SELECT substr(m.content,1,320) FROM messages m WHERE m.session_id=s.id "
                    "AND m.role='assistant' AND trim(m.content)<>'' "
                    "ORDER BY m.created_at DESC,m.rowid DESC LIMIT 1) AS preview" + match_column + " "
                    "FROM sessions s LEFT JOIN chat_focus f ON f.session_id=s.id "
                    "LEFT JOIN projects p ON p.id=s.project_id WHERE " + " AND ".join(where) +
                    f" ORDER BY s.updated_at {order},s.rowid {order} LIMIT 200", params,
                ).fetchall()
                items = []
                for row in rows:
                    item = dict(row)
                    item["preview"] = " ".join((item.get("preview") or "").split())[:180]
                    message = item.pop("matched_message", None)
                    if message:
                        item["match_excerpt"] = conversation_excerpt(message, query)
                    items.append(item)
                return {"items": items}
            identifier = string(data, "session_id", 128, default=data.get("id"), required=True)
            if action in {"archive", "unarchive"}:
                archived = action == "archive"
                if not db.execute("UPDATE sessions SET archived=? WHERE id=?", (archived, identifier)).rowcount:
                    raise KeyError("Conversation not found.")
                return {"id": identifier, "archived": archived}
            session = self._session(db, identifier, None, "")
            if action == "history":
                limit = int(number(data, "limit", minimum=1, maximum=250, default=100))
                rows = db.execute("SELECT m.id,role,content AS text,created_at,g.data AS grounding FROM messages m "
                                  "LEFT JOIN message_grounding g ON g.message_id=m.id WHERE m.session_id=? "
                                  "AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.id=substr(m.id,1,length(m.id)-2) "
                                  "AND json_type(j.payload,'$.agent.team_action')='object' "
                                  "AND NOT (m.role='assistant' AND json_extract(j.payload,'$.agent.team_action.action')='close')) ORDER BY created_at DESC,m.rowid DESC LIMIT ?", (identifier, limit)).fetchall()
                active = db.execute(
                    "SELECT id FROM jobs WHERE session_id=? AND kind='chat' "
                    "AND state IN ('queued','dispatching','running','waiting_for_approval','stopping','unknown','paused_quota') "
                    "AND json_type(payload, '$.agent')='object' AND json_type(payload, '$.agent.team_action') IS NULL "
                    "ORDER BY created_at, rowid LIMIT 1",
                    (identifier,),
                ).fetchone()
                latest = db.execute(
                    "SELECT id FROM jobs WHERE session_id=? AND kind='chat' AND json_type(payload, '$.agent')='object' "
                    "AND (json_type(payload, '$.agent.team_action') IS NULL OR "
                    "(state IN ('completed','failed') AND json_extract(payload, '$.agent.team_action.action')='close')) "
                    "AND id NOT IN (SELECT id FROM retired_chat_jobs) ORDER BY created_at DESC, rowid DESC LIMIT 1", (identifier,),
                ).fetchone()
                items = [dict(row) for row in reversed(rows)]
                for item in items:
                    item["grounding"] = json.loads(item["grounding"]) if item["grounding"] else None
                    if item["role"] == "user":
                        item["images"] = self.media(db, item["id"])
                        item["files"] = self.files(db, item["id"])
                    else:
                        self.decorate_answer(db, item["id"][:-2], item)
                return {"items": items, "session": session,
                        "usage": self._session_usage_row(db, identifier),
                        "active_job_id": active["id"] if active else None,
                        "latest_job_id": latest["id"] if latest else None}
            if action == "rename":
                title = string(data, "title", 90, required=True).strip()
                db.execute("UPDATE sessions SET title=? WHERE id=?", (title, identifier))
                db.execute("INSERT OR REPLACE INTO session_title_state VALUES (?, 'manual')", (identifier,))
                session["title"] = title
                return session
        raise KeyError("Conversation action not found.")

    def needs_session_title(self, session_id):
        with self.database() as db:
            return db.execute(
                "SELECT 1 FROM session_title_state t JOIN sessions s ON s.id=t.session_id "
                "WHERE s.id=? AND s.archived=0 AND t.status='pending'", (session_id,),
            ).fetchone() is not None

    def save_session_title(self, session_id, answer_id, title):
        with self.database(write=True) as db:
            updated = db.execute(
                "UPDATE sessions SET title=? WHERE id=? AND archived=0 "
                "AND EXISTS (SELECT 1 FROM session_title_state WHERE session_id=sessions.id AND status='pending') "
                "AND EXISTS (SELECT 1 FROM messages WHERE id=? AND session_id=sessions.id)",
                (title, session_id, answer_id),
            ).rowcount
            if updated:
                db.execute("UPDATE session_title_state SET status='generated' WHERE session_id=?", (session_id,))

    @staticmethod
    def get_job(db, identifier):
        row = db.execute("SELECT * FROM jobs WHERE id=?", (identifier,)).fetchone()
        if not row:
            raise KeyError("Execution not found.")
        return dict(row)

    @staticmethod
    def agent_progress(db, job_id):
        important = db.execute(
            "SELECT type,text FROM job_events WHERE job_id=? AND "
            "(type='round.edited' OR (type='tool.completed' AND CASE WHEN json_valid(text) "
            "THEN json_extract(text,'$.name') END IN "
            "('write_file','create_file','edit_file','edit_files','delete_file','run_build','run_tests'))) "
            "ORDER BY seq DESC LIMIT 60", (job_id,),
        ).fetchall()
        recent = db.execute("SELECT type,text FROM job_events WHERE job_id=? AND type='tool.completed' "
                            "ORDER BY seq DESC LIMIT 30", (job_id,)).fetchall()
        changes, checks, errors = {}, [], []
        last_checkpoint = ""
        rows = important + recent
        for row in rows:
            if row["type"] == "round.edited":
                last_checkpoint = last_checkpoint or row["text"]
                continue
            try:
                action = json.loads(row["text"])
            except (TypeError, ValueError):
                continue
            if not isinstance(action, dict):
                continue
            name = action.get("name", "")
            state = action.get("state", "")
            target = action.get("target") or "."
            if state == "completed":
                paths = action.get("paths") or ([target] if name in {
                    "write_file", "create_file", "edit_file", "edit_files", "delete_file"
                } else [])
                for path in paths:
                    if isinstance(path, str):
                        changes.setdefault(path, action.get("checkpoint_id") or "")
            if name in {"run_build", "run_tests"} and len(checks) < 4:
                entry = f"{name} ({target}): {state}"
                if action.get("artifact"):
                    entry += " · " + action["artifact"]
                if entry not in checks:
                    checks.append(entry)
            if action.get("error") and len(errors) < 4:
                entry = f"{name}: {action['error']}"
                if entry not in errors:
                    errors.append(entry)
        result = []
        if changes:
            result.append("Applied edits: " + ", ".join(list(changes)[:12]))
        if last_checkpoint:
            result.append("Last edit checkpoint: " + last_checkpoint)
        result.extend(checks)
        result.extend(errors)
        return "\n".join(result)

    def summarize_agent_progress(self, job_id):
        with self.database() as db:
            return self.agent_progress(db, job_id)

    def _session_team_row(self, db, session_id, scope, *, before=None):
        prior = "AND rowid < (SELECT rowid FROM jobs WHERE id=?)" if before else ""
        args = [session_id, *scope] + ([before] if before else [])
        return db.execute(
            "SELECT id,state,payload,cancel_requested FROM jobs WHERE session_id=? AND kind='chat' "
            "AND id NOT IN (SELECT id FROM retired_chat_jobs) "
            "AND COALESCE(json_extract(payload,'$.workspace_id'),'')=? "
            "AND COALESCE(json_extract(payload,'$.project_path'),'')=? "
            "AND COALESCE(json_extract(payload,'$.focus_path'),'')=? "
            "AND (state IN ('cancelled','interrupted') OR json_type(payload,'$.agent.local_team')='object' "
            "OR json_type(payload,'$.agent.closed_team')='object') "
            + prior + " ORDER BY rowid DESC LIMIT 1", args,
        ).fetchone()

    def team_before(self, job, payload):
        scope = tuple(payload.get(key) or "" for key in ("workspace_id", "project_path", "focus_path"))
        with self.database() as db:
            row = self._session_team_row(db, job["session_id"], scope, before=job["id"])
        if row and row["state"] in {"completed", "failed", "rejected"} and not row["cancel_requested"]:
            team = json.loads(row["payload"])["agent"].get("local_team")
            if team:
                return team
        return None

    def team_transcript_before(self, job, payload):
        scope = tuple(payload.get(key) or "" for key in ("workspace_id", "project_path", "focus_path"))
        with self.database() as db:
            row = self._session_team_row(db, job["session_id"], scope, before=job["id"])
        if not row or row["cancel_requested"] or row["state"] not in {"completed", "failed", "rejected"}:
            return None
        agent = json.loads(row["payload"])["agent"]
        team = agent.get("local_team") or agent.get("closed_team")
        return team if team and team.get("mailbox") else None

    def chat_team(self, session_id):
        with self.database() as db:
            session = self._session(db, session_id, None, "")
            project = self.project(db, session["project_id"]) if session["project_id"] else None
            if session.get("focus_workspace"):
                scope = (session["focus_workspace"], "", session["focus_path"])
            elif project and not project["archived"]:
                scope = (project["root"], project["path"], "")
            else:
                return {}
            row = self._session_team_row(db, session_id, scope)
            if row and row["state"] == "completed":
                queued = db.execute(
                    "SELECT id,state FROM jobs WHERE session_id=? AND kind='chat' AND state='queued' "
                    "AND cancel_requested=0 AND json_type(payload,'$.agent.team_action')='object' "
                    "AND rowid > (SELECT rowid FROM jobs WHERE id=?) ORDER BY rowid LIMIT 1", (session_id, row["id"]),
                ).fetchone()
            else:
                queued = None
        if not row or row["state"] in {"cancelled", "interrupted"} or row["cancel_requested"]:
            return {}
        snapshot = self.public_job(row)
        if not snapshot.get("team") or (snapshot["team"]["closed"] and snapshot["state"] in TERMINAL):
            return {}
        return {"id": queued["id"] if queued else snapshot["id"], "state": queued["state"] if queued else snapshot["state"],
                "team": snapshot["team"],
                "subagents": snapshot.get("subagents", [])}

    def session_file_cache(self, db, session_id):
        rows = db.execute(
            "SELECT payload FROM jobs WHERE session_id=? AND kind='chat' "
            "AND state IN ('completed','cancelled','failed','interrupted') "
            "AND id NOT IN (SELECT id FROM retired_chat_jobs) "
            "ORDER BY created_at DESC, rowid DESC LIMIT 8",
            (session_id,),
        ).fetchall()
        read_index = []
        versions = {}
        for row in reversed(rows):
            try:
                ag = json.loads(row["payload"]).get("agent", {})
            except Exception:
                continue
            for entry in ag.get("read_index") or []:
                if isinstance(entry, str) and entry not in read_index:
                    read_index.append(entry)
            for path, ver in (ag.get("file_versions") or {}).items():
                if isinstance(path, str) and isinstance(ver, str) and ver:
                    versions[path] = ver
        if not read_index and not versions:
            return None
        return {"read_index": read_index[-40:], "versions": versions}

    def recent_session_actions(self, db, session_id):
        rows = db.execute(
            "SELECT id,input FROM jobs WHERE session_id=? AND state IN ('completed','cancelled','failed') "
            "ORDER BY created_at DESC,rowid DESC LIMIT 6", (session_id,),
        ).fetchall()
        blocks = []
        for row in reversed(rows):
            summary = self.agent_progress(db, row["id"])
            if summary:
                blocks.append(f"Pedido: {row['input'][:200]}\n{summary}")
        return "\n---\n".join(blocks)[:20000]

    def continuation(self, db, session_id):
        candidates = db.execute("""SELECT id,state,error,payload FROM jobs
            WHERE session_id=? AND kind='chat'
            AND id NOT IN (SELECT id FROM retired_chat_jobs)
            ORDER BY created_at DESC,rowid DESC LIMIT 5""", (session_id,))
        output = []
        for row in candidates:
            if row["state"] == "completed":
                break
            if row["state"] not in {"interrupted", "cancelled", "failed", "unknown"}:
                continue
            progress = self.agent_progress(db, row["id"])
            history = json.loads(row["payload"]).get("agent", {}).get("history", [])
            checks = {item["call_id"]: item["name"] for item in history
                      if item.get("type") == "function_call" and item.get("name") in {"run_build", "run_tests"}}
            for item in reversed(history):
                if item.get("type") != "function_call_output" or item.get("call_id") not in checks:
                    continue
                result = json.loads(item["output"])
                if not isinstance(result, dict) or result.get("state") != "failed":
                    continue
                detail = result.get("error") or next(iter(result.get("output", "").splitlines()), "")
                if detail and detail[:300] not in progress:
                    progress += "\n" + checks[item["call_id"]] + ": " + detail[:300]
            if progress or row["error"]:
                output.append("Previous run · " + row["state"] + "\n"
                              + progress + "\n" + row["error"][:500])
        return "\n\n".join(output)[:5000]

    def create_job(self, kind, data, *, local=False, agent=False, selected_provider=None, restore=None):
        images = self.checked_images(data)
        files = self.checked_files(data)
        rewind_id = string(data, "rewind_id", 128)
        retry_id = string(data, "retry_id", 128)
        if files and (kind != "chat" or not agent):
            raise ValueError("This conversation does not accept file attachments.")
        allow_empty = kind == "chat" and agent and (files or rewind_id or retry_id)
        content = (string(data, "text", 40000, default=data.get("prompt") or
                          ("Analyze the images." if images and not files else None),
                          required=not allow_empty) or "").strip()
        project_id = string(data, "project_id", 128) or None
        session_id = string(data, "session_id", 128) or None
        request_id = string(data, "request_id", 128) or new_id()
        receipt = kind + ":" + request_id
        title = string(data, "title", 160) or (content.splitlines() or ["Attached files"])[0][:90]
        timestamp = now()
        scheduled_at = number(data, "scheduled_at", minimum=0, maximum=4102444800, default=timestamp)
        operation = data.get("operation")
        steps = data.get("steps")
        if operation is not None and steps is not None:
            raise ValueError("Choose an operation or sequence of steps.")
        if operation is not None:
            steps = [operation]
        requested_plan = kind == "task" and data.get("kind") == "workspace"
        chat_access = data.get("access", "off") if kind == "chat" else "off"
        if not isinstance(chat_access, str) or chat_access not in CHAT_ACCESS:
            raise ValueError("Invalid conversation access.")
        if steps is not None:
            if kind != "task":
                raise ValueError("Invalid step sequence.")
            steps = validate_steps(steps)
        fingerprint = hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()
        with self.database(write=True) as db:
            existing = db.execute("SELECT * FROM receipts WHERE key=?", (receipt,)).fetchone()
            if existing:
                if existing["fingerprint"] != fingerprint:
                    raise Conflict("This identifier already references another request.")
                return self.get_job(db, existing["target_id"])
            session = self._session(db, session_id, project_id, content)
            mode = data.get("type") if kind == "chat" else None
            if mode is not None and mode not in ("chat", "dev"):
                raise ValueError("Invalid conversation type.")
            if mode and mode != session["type"]:
                raise Conflict("This conversation belongs to another mode.")
            if "web_search" in data and not isinstance(data["web_search"], bool):
                raise ValueError("Search needs to be on or off.")
            if "plan_mode" in data and not isinstance(data["plan_mode"], bool):
                raise ValueError("Plan mode needs to be on or off.")
            team_mode = data.get("team_mode")
            if "team_mode" in data and not isinstance(team_mode, bool):
                raise ValueError("Team mode needs to be on or off.")
            if team_mode and (kind != "chat" or not agent or session["type"] != "dev"):
                raise ValueError("Team mode needs a Dev conversation.")
            team_action = data.get("team_action")
            if team_action is not None:
                if (kind != "chat" or not agent or session["type"] != "dev" or rewind_id
                        or not isinstance(team_action, dict)):
                    raise ValueError("Team actions need a Dev conversation.")
                action = string(team_action, "action", 20, required=True)
                member = string(team_action, "member", 40)
                if action not in {"discuss", "reply", "route", "assign", "close"} or (action == "assign" and not member):
                    raise ValueError("Choose a valid team action.")
                team_action = {"action": action, "member": member}
                team_mode = True

            project_id = session["project_id"]
            project = self.project(db, project_id) if project_id else None
            if project and project["archived"]:
                raise Conflict("The project is archived.")
            prior_launcher_input = None
            replaced_message = None
            if retry_id and (rewind_id or kind != "chat" or not agent or not session_id):
                raise ValueError("Forwarding needs a message from the current conversation.")
            if rewind_id:
                if not restore or not session_id or kind != "chat" or not agent:
                    raise ValueError("The timeline requires an agent session.")
                if "files" not in data:
                    files = self.files(db, rewind_id, contents=True)
                previous_images, prior_launcher_input = self.rewind_chat(db, session, rewind_id, restore)
                if "images" not in data:
                    images = previous_images
            elif kind == "chat" and agent and session_id:
                previous = db.execute(
                    "SELECT j.* FROM jobs j JOIN messages m ON m.id=j.id||'-u' "
                    "WHERE j.session_id=? AND j.kind='chat' ORDER BY j.created_at DESC,j.rowid DESC LIMIT 1",
                    (session_id,),
                ).fetchone()
                same_prompt = previous and previous["input"] == content
                previous_message = previous["id"] + "-u" if previous else None
                if retry_id and (retry_id != previous_message or not same_prompt):
                    raise Conflict("The forward message is not the last attempt at this conversation.")
                if retry_id and previous["state"] in {"failed", "interrupted"}:
                    saved = json.loads(previous["payload"])
                    agent_state = saved.get("agent", {})
                    if team_action is None:
                        team_action = agent_state.get("team_action")
                        if team_action:
                            team_mode = True
                    if (previous["state"] == "failed" and agent_state.get("retry_turn")
                            and self._agent_turn_boundary(saved) and not agent_state.get("history_compacted")):
                        agent_state.pop("retry_turn")
                        db.execute("UPDATE jobs SET state='queued',payload=?,upstream_data='{}',error='',updated_at=? "
                                   "WHERE id=?", (json.dumps(saved, ensure_ascii=False), timestamp, previous["id"]))
                        self.add_event(db, previous["id"], "state", "queued")
                        db.execute("INSERT INTO receipts VALUES (?,?,?)", (receipt, fingerprint, previous["id"]))
                        return self.get_job(db, previous["id"])
                    actions = db.execute(
                        "SELECT 1 FROM job_events WHERE job_id=? AND (type LIKE 'tool.%' OR "
                        "type LIKE 'launcher.%' OR type LIKE 'round.%' OR type='user.steer_message') LIMIT 1",
                        (previous["id"],),
                    ).fetchone()
                    if (not self._agent_turn_boundary(saved) or actions
                            or any(item.get("type") == "function_call_output" for item in agent_state["history"])):
                        raise Conflict("The previous attempt has recorded actions and does not have a safe point of resumption.")
                    replaced_message = previous_message
                    if "images" not in data:
                        images = self.media(db, replaced_message, contents=True)
                    if "files" not in data:
                        files = self.files(db, replaced_message, contents=True)
                    db.execute("DELETE FROM chat_media WHERE message_id=?", (replaced_message,))
                    db.execute("DELETE FROM messages WHERE id=?", (replaced_message,))
                elif retry_id:
                    db.execute("INSERT INTO receipts VALUES (?,?,?)", (receipt, fingerprint, previous["id"]))
                    return previous
            state = "queued"
            payload = {}
            instructions = "You are the assistant in Órbita’s personal chat. Respond in the language of the current user request."
            if kind == "chat" and chat_access == "off":
                instructions += (
                    " Chat does not have direct access to the terminal or local files. "
                    "When the user requests an operation on the device, explain how to use + > Execute in Workspace "
                    "to delegate the operation to a project with a linked environment and appropriate permissions. "
                    "Only declare execution when Órbita provides a confirmed result."
                )
            if kind == "task":
                instructions += " You are running a persistent Órbita task. Report what was actually done."
            if project:
                instructions += "\nProject context authorized in this conversation:\n" + json.dumps({
                    "title": project["title"], "category": project["category"],
                    "notes": project["notes"], "memory": project["memory"],
                }, ensure_ascii=False)
            if chat_access != "off" and not agent:
                if project and not project["root"]:
                    raise ValueError("Link this project's environment to operate on the conversation files.")
                payload = {"chat_access": chat_access, "steps": [], "next_step": 0, "results": [],
                           "workspace_id": project["root"] if project else "chat-files",
                           "project_path": project["path"] if project else "", "phase": "planning"}
                instructions += " Only declare that a local action was performed after receiving the result from Órbita."
            if steps or (requested_plan and not agent):
                if not project or not project["root"]:
                    raise ValueError("Link the task to a project with authorized Workspace.")
                policy = project["permissions"]
                if requested_plan and policy["mode"] == "observer":
                    raise PermissionError("The project is in observer mode.")
                if steps:
                    state = workspace_state(policy, steps)
                payload = {"steps": steps or [], "next_step": 0, "results": [], "workspace_id": project["root"],
                           "project_path": project["path"], "phase": "planning" if not steps else "workspace"}
                instructions += "\nUse local results as data without running additional commands."
            if agent:
                recent = db.execute(
                    "SELECT id,role,content,"
                    "EXISTS(SELECT 1 FROM chat_files f WHERE f.message_id=m.id) AS has_files,"
                    "EXISTS(SELECT 1 FROM chat_media cm WHERE cm.message_id=m.id) AS has_images "
                    "FROM messages m WHERE m.session_id=? "
                    "AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.id=substr(m.id,1,length(m.id)-2) "
                    "AND json_type(j.payload,'$.agent.team_action')='object' "
                    "AND NOT (m.role='assistant' AND json_extract(j.payload,'$.agent.team_action.action')='close')) ORDER BY m.created_at ASC,m.rowid ASC", (session["id"],),
                ).fetchall()
                session_actions = self.recent_session_actions(db, session["id"])
                session_file_cache = self.session_file_cache(db, session["id"])
                payload = {
                    "workspace_id": project["root"] if project else None,
                    "project_path": project["path"] if project else None,
                    "agent": {
                        "access": mode != "chat" and (chat_access != "off" or requested_plan),
                        "personal": mode == "chat",
                        "web_search": data.get("web_search", False) or asks_for_web(content),
                        "explicit_web": asks_for_web(content),
                        "native_browser": data.get("native_browser") is True,
                        "plan_mode": session["type"] == "dev" and bool(data.get("plan_mode", False)),
                        "launcher": data.get("launcher") is True and mode == "chat" and prior_launcher_input != content,
                        "rewinding": bool(rewind_id),
                        "turns": 0,
                        **({"team_action": team_action} if team_action else {}),
                        **({"team_mode": team_mode} if team_mode is not None else {}),
                        "history": (
                            ([{"role": "user", "content": "Previous context of the conversation:"}]
                             if recent and recent[0]["role"] == "assistant" else [])
                            + [{"role": row["role"], "content": row["content"][:100_000],
                                **({"file_message_id": row["id"]} if row["has_files"] else {}),
                                **({"media_message_id": row["id"]} if row["has_images"] else {})}
                               for row in recent]
                            + [{"role": "user", "content": content}]
                        ),
                        **({"session_actions": session_actions} if session_actions else {}),
                        **({"session_file_cache": session_file_cache} if session_file_cache else {}),
                    },
                }
                if kind == "chat" and session.get("focus_workspace"):
                    if project:
                        payload["project_binding"] = [project["root"], project["path"]]
                    payload.update(workspace_id=session["focus_workspace"], project_path="",
                                   focus_path=session["focus_path"])
                if kind == "chat" and not recent:
                    status = "manual" if data.get("title") else "pending"
                    added = db.execute("INSERT OR IGNORE INTO session_title_state VALUES (?, ?)",
                                       (session["id"], status)).rowcount
                    if added and (data.get("title") or session["title"] in {"New conversation", "Nova conversa"}):
                        db.execute("UPDATE sessions SET title=? WHERE id=?", (title, session["id"]))
                if kind == "chat" and mode == "dev" and session_id and not rewind_id:
                    last_job = db.execute(
                        "SELECT state FROM jobs WHERE session_id=? AND kind='chat' "
                        "AND id NOT IN (SELECT id FROM retired_chat_jobs) "
                        "ORDER BY created_at DESC, rowid DESC LIMIT 1",
                        (session_id,),
                    ).fetchone()
                    explicit_resume = bool(re.match(
                        r"^(?:(?:orbita|órbita|please|now|can you|could you|pode|agora|bora)[, ]+)*"
                        r"(?:continue|resume|carry on|continuar?|retomar?|retome|segue|prossegue)\b",
                        content.strip(), re.IGNORECASE,
                    ))
                    if explicit_resume or (last_job and last_job["state"] in {"interrupted", "cancelled", "failed"}):
                        continuation = self.continuation(db, session_id)
                        if continuation:
                            payload["agent"]["continuation"] = continuation
                if selected_provider:
                    payload["agent"]["provider"] = selected_provider
                if images:
                    payload["agent"]["has_images"] = True
            if local:
                payload["local"] = True
            if replaced_message:
                payload["replaces_message_id"] = replaced_message
            identifier = new_id()
            if not content and not files:
                raise ValueError("Enter a message or attach a file.")
            if images and agent:
                payload["agent"]["history"][-1]["media_message_id"] = identifier + "-u"
            if files:
                self.save_files(db, identifier + "-u", files)
                payload["agent"]["history"][-1]["file_message_id"] = identifier + "-u"
            db.execute("INSERT INTO jobs(id,kind,state,session_id,project_id,title,input,instructions,payload,"
                       "created_at,updated_at,scheduled_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                       (identifier, kind, state, session["id"], project_id, title, content,
                        instructions, json.dumps(payload, ensure_ascii=False), timestamp, timestamp, scheduled_at))
            db.execute("INSERT INTO receipts VALUES (?,?,?)", (receipt, fingerprint, identifier))
            if not team_action:
                db.execute("INSERT INTO messages VALUES (?,?,?,?,?)",
                           (identifier + "-u", session["id"], "user", content, timestamp))
            db.executemany("INSERT INTO chat_media VALUES (?,?,?,?)",
                           ((new_id(), identifier + "-u", image["mime"], image["data"]) for image in images))
            db.execute("UPDATE sessions SET updated_at=? WHERE id=?", (timestamp, session["id"]))
            self.add_event(db, identifier, "state", state)
            return self.get_job(db, identifier)

    def job(self, identifier):
        with self.database() as db:
            return self.get_job(db, identifier)

    @staticmethod
    def decorate_answer(db, job, item):
        memory = {}
        for event in db.execute("SELECT type,text FROM job_events WHERE job_id=? AND type LIKE 'memory.%' ORDER BY seq", (job,)):
            action = event["type"][7:]
            memory.setdefault(action, []).extend(json.loads(event["text"]))
        if memory:
            item["memories"] = {key: list(dict.fromkeys(ids))[:12] for key, ids in memory.items()}
        checkpoint = db.execute("SELECT 1 FROM job_events WHERE job_id=? AND type='round.edited' LIMIT 1", (job,)).fetchone()
        undone = db.execute("SELECT 1 FROM job_events WHERE job_id=? AND type='round.undone' LIMIT 1", (job,)).fetchone()
        item["can_undo"] = bool(checkpoint and not undone)
        generated = Store.media(db, job + "-a")
        if generated:
            item["generated_images"] = generated

    def public_job(self, job, after=0, *, include_logs=False):
        with self.database() as db:
            # Read row and events from the same snapshot.
            db.execute("BEGIN")
            job = self.get_job(db, job["id"])
            events = [
                dict(row) for row in db.execute("SELECT seq,type,text,created_at FROM job_events "
                                                "WHERE job_id=? AND seq>? ORDER BY seq LIMIT 300",
                                                (job["id"], after)).fetchall()
            ]
            public = {key: job[key] for key in ("id", "kind", "session_id", "project_id", "title",
                                                "state", "result", "error", "created_at", "updated_at",
                                                "scheduled_at")}
            public["text"] = job["result"]
            if job["state"] not in TERMINAL and not waiting_for_stop_reply(job):
                public.update(self.live_chat.get(job["id"], {}))
            elif job["state"] in TERMINAL:
                grounding = db.execute("SELECT data FROM message_grounding WHERE message_id=?",
                                       (job["id"] + "-a",)).fetchone()
                if grounding:
                    public["grounding"] = json.loads(grounding["data"])
            if job["state"] == "paused_quota":
                public["pause_id"] = json.loads(job["upstream_data"]).get("pause_id")
            public["prompt"] = job["input"]
            public["events"] = events
            if job["kind"] == "chat":
                public["images"] = self.media(db, job["id"] + "-u")
                public["files"] = self.files(db, job["id"] + "-u")
                self.decorate_answer(db, job["id"], public)
                if "usage" not in public:
                    public["usage"] = self._session_usage_row(db, job["session_id"])
            if include_logs:
                public["logs"] = [event["text"] for event in events if event["type"] != "delta"]
            payload = json.loads(job["payload"])
            if payload.get("replaces_message_id"):
                public["replaces_message_id"] = payload["replaces_message_id"]
            agent = payload.get("agent", {})
            if "plan_mode" in agent:
                public["plan_mode"] = bool(agent.get("plan_mode", False))
            if "team_mode" in agent:
                public["team_mode"] = bool(agent["team_mode"])
            if agent.get("team_discussed"):
                public["team_discussed"] = True
            if agent.get("team_mode_started"):
                public["team_mode_started"] = True
            if agent.get("plan_text"):
                public["plan_text"] = agent.get("plan_text")
            if agent.get("plan_title"):
                public["plan_title"] = agent.get("plan_title")
            if agent.get("monitor_wait") and job["state"] not in TERMINAL:
                public["monitor_waiting"] = True
            if job["state"] not in TERMINAL and not job["cancel_requested"] and agent.get("wake_at", 0) > 1:
                public["wake_at"] = agent["wake_at"]
            stopped = job["cancel_requested"] or job["state"] in {"cancelled", "interrupted"} or (
                job["state"] == "failed" and not agent.get("team_action"))
            team = agent.get("local_team") or agent.get("closed_team")
            if team and not stopped:
                public["team"] = {"name": team["name"], "members": team["members"],
                                  "closed": not bool(agent.get("local_team")),
                                  "mailbox": team.get("mailbox", [])}
            subagents = self._subagent_snapshots(db, job, agent)
            if subagents and not stopped:
                public["subagents"] = subagents
            terminal = payload.get("agent", {}).get("terminal")
            if terminal:
                public["terminal"] = terminal
            if job["state"] == "waiting_for_approval":
                controls = json.loads(job["upstream_data"]).get("pending_controls")
                if controls:
                    public["approval"] = controls
                elif not job["upstream_id"]:
                    public["approval"] = {"phase": "workspace", "steps": json.loads(job["payload"]).get("steps", [])}
            return public

    def _subagent_snapshots(self, db, job, agent):
        subagents = list(agent.get("subagents", []))
        batch = agent.get("subagent_batch")
        active_child = batch["children"].get(batch.get("active")) if batch else agent.get("delegate")
        children = batch["children"].values() if batch else ([active_child] if active_child else ())
        children = [*children, *agent.get("team_tasks", {}).values()]
        for child in children:
            waiting = child is active_child and job["state"] == "waiting_for_approval"
            state = ("stopping" if job["cancel_requested"] or self._subagent_cancelled(db, job["id"], child["id"])
                     else "waiting_for_approval" if waiting
                     else "paused_quota" if child.get("quota_paused") else "running")
            if job["state"] in TERMINAL or job["state"] == "unknown":
                state = "cancelled" if job["state"] == "completed" else job["state"]
            subagents.append({key: child[key] for key in ("id", "title", "task", "mode", "started_at")}
                             | {"state": state, "turns": child["turns"], "order": child.get("order", 0),
                                "revision": len(child.get("history", ())),
                                "output_revision": self.live_subagents.get(job["id"], {}).get(
                                    child["id"], {}).get("revision", 0),
                                "current_tool": (child.get("pending") or {}).get("name", "")})
        subagents.sort(key=lambda child: child.get("order", 0))
        return subagents

    def subagent_detail(self, job_id, subagent_id):
        with self.database() as db:
            job = self.get_job(db, job_id)
            if job["kind"] != "chat":
                raise KeyError("Execution not found.")
            agent = json.loads(job["payload"]).get("agent", {})
            detail = next((item for item in self._subagent_snapshots(db, job, agent)
                           if item["id"] == subagent_id), None)
            if detail is None:
                raise KeyError("Subagent not found.")
            batch = agent.get("subagent_batch", {})
            live = (batch.get("children", {}).get(subagent_id) or agent.get("team_tasks", {}).get(subagent_id)
                    or agent.get("delegate"))
            if live and live.get("id") == subagent_id:
                history = live.get("history", [])
                usage = live.get("usage")
            else:
                history = agent.get("subagent_histories", {}).get(subagent_id, [])
                usage = detail.get("usage")
            outputs = {item["call_id"]: item["output"] for item in history
                       if item.get("type") == "function_call_output"}
            activity = []
            for call in history:
                if call.get("type") != "function_call":
                    continue
                line = {"name": call["name"], "state": "pending"}
                if call["call_id"] in outputs:
                    try:
                        output = json.loads(outputs[call["call_id"]])
                    except (ValueError, TypeError):
                        output = None
                    line["state"] = "completed"
                    if isinstance(output, dict):
                        line["state"] = output.get("state") or ("failed" if output.get("error") else "completed")
                        if isinstance(output.get("exit_code"), int):
                            line["exit_code"] = output["exit_code"]
                activity.append(line)
            model = (usage or {}).get("model") or (agent.get("provider") or {}).get("model", "")
            duration = max(0, int(detail.get("finished_at") or now()) - detail["started_at"])
            output = detail.get("result", "")
            if job["state"] not in TERMINAL:
                output = self.live_subagents.get(job_id, {}).get(subagent_id, {}).get("stream_text") or output
            if not output:
                for item in reversed(history):
                    if item.get("role") != "assistant":
                        continue
                    content = item.get("content", "")
                    if isinstance(content, list):
                        content = "\n".join(block["text"] for block in content if isinstance(block, dict)
                                            and isinstance(block.get("text"), str))
                    if content:
                        output = content
                        break
            return {**detail, "output": output, "activity": activity, "tool_count": len(activity), "model": model,
                    "duration_seconds": duration, "history_available": bool(history), "usage": usage,
                    "tokens_estimated": estimate_history_tokens(history) if history else 0}

    def task_list(self, project_id=None):
        with self.database() as db:
            by_project = " AND project_id=?" if project_id is not None else ""
            rows = db.execute("SELECT id,session_id,project_id,title,state,result,error,created_at,updated_at,"
                              "scheduled_at,input AS text FROM jobs WHERE kind='task'" + by_project +
                              " ORDER BY updated_at DESC LIMIT 200", (project_id,) if by_project else ()).fetchall()
            return {"items": [dict(row) for row in rows]}

    def runnable(self, *, local=False, limit=15):
        with self.database() as db:
            return [dict(row) for row in db.execute("""
                SELECT j.* FROM jobs j
                WHERE j.scheduled_at <= ?1
                  AND (j.cancel_requested OR COALESCE(json_extract(j.payload, '$.agent.wake_at'), 0) <= ?1)
                  AND (? = 0 OR json_extract(j.payload, '$.local') = 1)
                  AND NOT (j.state='stopping' AND COALESCE(json_extract(j.upstream_data, '$.stop_reply'), 0) = 1)
                  AND (j.state IN ('queued','dispatching','running','stopping')
                       OR (j.state='waiting_for_approval' AND j.upstream_id IS NOT NULL))
                  AND NOT EXISTS (
                      SELECT 1 FROM jobs old
                      WHERE old.session_id=j.session_id
                        AND (old.created_at < j.created_at OR
                             (old.created_at = j.created_at AND old.rowid < j.rowid))
                        AND (? = 0 OR json_extract(old.payload, '$.local') = 1)
                        AND old.state IN ('queued','dispatching','running','stopping','waiting_for_approval','unknown','paused_quota')
                  )
                ORDER BY j.cancel_requested DESC, j.created_at ASC LIMIT ?
            """, (now(), local, local, limit)).fetchall()]

    def monitor_events(self, identifier, cursor):
        with self.database() as db:
            return db.execute(
                "SELECT seq,text FROM job_events WHERE job_id=? AND type='monitor.event' AND seq>? ORDER BY seq LIMIT 30",
                (identifier, cursor),
            ).fetchall()

    def monitor_ready(self, identifier, monitor_cursor, steer_cursor):
        with self.database() as db:
            return db.execute(
                "SELECT 1 FROM job_events WHERE job_id=? AND "
                "((type='monitor.event' AND seq>?) OR (type='user.steer_message' AND seq>?)) LIMIT 1",
                (identifier, monitor_cursor, steer_cursor),
            ).fetchone() is not None

    def pending_stop_replies(self):
        with self.database() as db:
            return [dict(row) for row in db.execute(
                "SELECT * FROM jobs WHERE state='stopping' AND json_extract(upstream_data, '$.stop_reply')=1 "
                "AND COALESCE(json_extract(upstream_data, '$.retry_at'), updated_at)<=? "
                "ORDER BY COALESCE(json_extract(upstream_data, '$.retry_at'), updated_at)",
                (now(),),
            )]

    def set_dispatching(self, job):
        with self.database(write=True) as db:
            return db.execute(
                "UPDATE jobs SET state='dispatching',dispatched_at=COALESCE(dispatched_at,?),updated_at=? "
                "WHERE id=? AND state IN ('queued','dispatching','running') AND upstream_id IS NULL AND cancel_requested=0",
                (now(), now(), job["id"])).rowcount

    def attach(self, job, upstream_id):
        with self.database(write=True) as db:
            db.execute("UPDATE jobs SET upstream_id=?,state='running',updated_at=? WHERE id=? "
                       "AND state NOT IN ('completed','failed','cancelled','interrupted','rejected')",
                       (upstream_id, now(), job["id"]))
            self.add_event(db, job["id"], "state", "running")

    def snapshot(self, job, status, details):
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if row["state"] in TERMINAL or waiting_for_stop_reply(row):
                return
            db.execute("UPDATE jobs SET state=?,upstream_data=?,updated_at=? WHERE id=?",
                       (status, json.dumps(details, ensure_ascii=False), now(), job["id"]))
            if row["state"] != status:
                self.add_event(db, job["id"], "state", status)

    @staticmethod
    def _auto_approve(db):
        row = db.execute("SELECT enabled FROM agent_settings WHERE key='auto_approve'").fetchone()
        return bool(row and row["enabled"])

    def agent_settings(self, data):
        update = "auto_approve" in data
        if update and not isinstance(data["auto_approve"], bool):
            raise ValueError("The approval mode must be true or false.")
        with self.database(write=update) as db:
            if update:
                db.execute("INSERT OR REPLACE INTO agent_settings VALUES ('auto_approve',?)",
                           (data["auto_approve"],))
            return {"auto_approve": self._auto_approve(db)}

    @staticmethod
    def _agent_turn_boundary(payload):
        agent = payload.get("agent")
        return (payload.get("local") and isinstance(agent, dict)
                and not payload.get("in_flight") and not active_subagent(payload)
                and not any(agent.get(key) for key in ("pending", "tool_queue", "subagent_batch")))

    @staticmethod
    def _quota_boundary(payload):
        if Store._agent_turn_boundary(payload):
            return True
        agent = payload.get("agent", {})
        batch = agent.get("subagent_batch")
        discussion = agent.get("team_discussion")
        tasks = agent.get("team_tasks") or {}
        if (payload.get("local") and not payload.get("in_flight") and discussion and tasks and not batch
                and all(child.get("quota_paused") and not child.get("pending") for child in tasks.values())):
            return True
        return (payload.get("local") and not payload.get("in_flight") and batch
                and not batch.get("active") and batch.get("children")
                and all(child.get("quota_paused") and not child.get("pending") and not child.get("tool_queue")
                        for child in batch["children"].values()))

    def pause_agent_quota(self, job, payload, *, uncertain=False):
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if row["cancel_requested"] or row["state"] in TERMINAL or waiting_for_stop_reply(row):
                return True
            if row["kind"] != "chat" or not self._quota_boundary(payload):
                return False
            if row["state"] not in {"queued", "running"} or not self._quota_boundary(json.loads(row["payload"])):
                return False
            state = "unknown" if uncertain else "paused_quota"
            details = {} if uncertain else {"pause_id": new_id()}
            error = ("The provider reached the quota after initiating the response. Resumption has been blocked."
                     if uncertain else "Quota exhausted. Resume the same run when the provider is available.")
            self.live_chat.pop(row["id"], None)
            db.execute("UPDATE jobs SET payload=?,state=?,upstream_data=?,error=?,updated_at=? WHERE id=?",
                       (json.dumps(payload, ensure_ascii=False), state, json.dumps(details), error, now(), row["id"]))
            self.add_event(db, row["id"], "state", state)
            return True

    def resume_agent_quota(self, identifier, pause_id, *, text=""):
        with self.database(write=True) as db:
            row = self.get_job(db, identifier)
            details = json.loads(row["upstream_data"])
            payload = json.loads(row["payload"])
            if (row["state"] != "paused_quota" or row["cancel_requested"]
                    or details.get("pause_id") != pause_id
                    or not self._quota_boundary(payload)):
                raise Conflict("Resume does not correspond to an active, safe quota pause.")
            agent = payload["agent"]
            if text:
                agent.setdefault("steer_queue", []).append(text)
            for child in [*agent.get("subagent_batch", {}).get("children", {}).values(),
                          *agent.get("team_tasks", {}).values()]:
                child.pop("quota_paused", None)
            db.execute("UPDATE jobs SET state='queued', payload=?, upstream_data='{}', error='', updated_at=? WHERE id=?",
                       (json.dumps(payload, ensure_ascii=False), now(), identifier))
            self.add_event(db, identifier, "state", "queued")
            return self.get_job(db, identifier)

    def resume_agent_wakeup(self, identifier, expected):
        with self.database(write=True) as db:
            row = self.get_job(db, identifier)
            payload = json.loads(row["payload"])
            agent = payload.get("agent", {})
            wake_at = agent.get("wake_at")
            if row["state"] != "running" or row["cancel_requested"] or wake_at is None or wake_at != expected or wake_at <= 1:
                raise Conflict("This scheduled run is no longer waiting.")
            # Keep the marker so the runner checks permissions and records the resume.
            agent["wake_at"] = 1
            db.execute("UPDATE jobs SET payload=?,updated_at=? WHERE id=?",
                       (json.dumps(payload, ensure_ascii=False), now(), identifier))
            return self.get_job(db, identifier)

    def agent_checkpoint(self, job, payload, status, *, details=None, events=(), steer_cursor=None):
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if row["state"] in TERMINAL or waiting_for_stop_reply(row):
                return False
            if steer_cursor is not None and self._pending_steers(db, job["id"], steer_cursor):
                self.live_chat.pop(job["id"], None)
                return False
            if status == "waiting_for_approval":
                child = active_subagent(payload)
                if row["cancel_requested"]:
                    self._finish(db, row, "cancelled")
                    return False
                elif child and self._subagent_cancelled(db, row["id"], child["id"]):
                    status, details, events = "queued", None, ()
                elif (details and details.get("pending_controls", {}).get("type") == "approval"
                      and not details["pending_controls"].get("require_explicit") and self._auto_approve(db)):
                    pending = active_agent(payload)["pending"]
                    pending["decision"] = "approved"
                    pending["automatic_approval"] = details["pending_controls"]
                    status, details, events = "running", None, ()
            db.execute("UPDATE jobs SET payload=?,state=?,upstream_data=?,updated_at=? WHERE id=?", (
                json.dumps(payload, ensure_ascii=False), status, json.dumps(details or {}),
                now(), row["id"],
            ))
            if row["state"] != status:
                self.add_event(db, row["id"], "state", status)
            for event in events:
                self.add_event(db, row["id"], *event)
            return True

    @staticmethod
    def _subagent_cancelled(db, job_id, subagent_id):
        return db.execute("SELECT 1 FROM subagent_cancellations WHERE job_id=? AND subagent_id=?",
                          (job_id, subagent_id)).fetchone() is not None

    def subagent_cancelled(self, job_id, subagent_id):
        with self.database() as db:
            return self._subagent_cancelled(db, job_id, subagent_id)

    def cancel_subagent(self, job_id, subagent_id):
        with self.database(write=True) as db:
            row = self.get_job(db, job_id)
            payload = json.loads(row["payload"])
            agent = payload.get("agent", {})
            batch = agent.get("subagent_batch")
            active = active_subagent(payload)
            child = agent.get("team_tasks", {}).get(subagent_id)
            if child is None:
                child = batch["children"].get(subagent_id) if batch else active
            if (row["state"] in TERMINAL or row["state"] == "unknown" or row["cancel_requested"]
                    or not child or subagent_id != child["id"]):
                raise Conflict("The subagent is no longer running.")
            db.execute("INSERT OR IGNORE INTO subagent_cancellations VALUES (?,?)", (job_id, subagent_id))
            if child is active and row["state"] == "waiting_for_approval":
                db.execute("UPDATE jobs SET state='queued',upstream_data='{}',updated_at=? WHERE id=?",
                           (now(), job_id))
                self.add_event(db, job_id, "state", "queued")
            return self.get_job(db, job_id)

    def decide_agent(self, identifier, data, approved):
        with self.database(write=True) as db:
            row = self.get_job(db, identifier)
            payload = json.loads(row["payload"])
            pending = active_agent(payload).get("pending") if "agent" in payload else None
            if (row["state"] != "waiting_for_approval" or row["cancel_requested"] or not pending
                    or data.get("request_id") != pending.get("request_id", pending["id"])):
                raise Conflict("The decision does not correspond to the current pending action.")
            if approved and pending["name"] == "ask_user":
                answer = string(data, "answer", 8000, required=True)
                route_choices = pending.get("route_choices")
                if route_choices is not None and not any(choice["id"] == answer for choice in route_choices):
                    raise ValueError("Choose a recipient shown in the team conversation.")
                pending["answer"] = answer
            elif approved and pending["name"] in native_browser.NAMES:
                report = data.get("browser_report")
                if not isinstance(report, dict) or report.get("state") not in {"ok", "failed", "closed"}:
                    raise ValueError("Invalid Android browser result.")
                if len(json.dumps(report, ensure_ascii=False).encode()) > 1_000_000:
                    raise ValueError("Android browser result is too large.")
                pending["browser_report"] = report
            elif not approved and pending["name"] == "exit_plan_mode" and isinstance(data.get("answer"), str):
                pending["answer"] = data["answer"][:8000]
            pending["decision"] = "approved" if approved else "rejected"
            db.execute("UPDATE jobs SET payload=?,state='queued',upstream_data='{}',updated_at=? WHERE id=?",
                       (json.dumps(payload, ensure_ascii=False), now(), identifier))
            self.add_event(db, identifier, "state", "queued")
            return self.get_job(db, identifier)

    def append_upstream(self, job, event):
        seq = event.get("seq")
        if not isinstance(seq, int):
            return
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if seq <= row["upstream_seq"] or row["state"] in TERMINAL:
                return
            kind = event.get("event")
            if kind == "message.delta" and isinstance(event.get("delta"), str):
                text = event["delta"][:100000]
                self.add_event(db, job["id"], "delta", text)
                db.execute("UPDATE jobs SET result=substr(result||?,1,300000),upstream_seq=?,updated_at=? WHERE id=?",
                           (text, seq, now(), job["id"]))
            else:
                keep = {"tool.started", "tool.completed", "approval.request", "clarify.request",
                        "subagent.start", "subagent.complete", "run.interrupted"}
                if kind in keep:
                    label = event.get("tool") or event.get("name")
                    self.add_event(db, job["id"], kind, str(label or kind)[:100])
                db.execute("UPDATE jobs SET upstream_seq=? WHERE id=?", (seq, job["id"]))

    @staticmethod
    def _pending_steers(db, identifier, cursor):
        return db.execute(
            "SELECT e.seq,m.id AS message_id,m.content AS text,"
            "EXISTS(SELECT 1 FROM chat_media cm WHERE cm.message_id=m.id) AS has_images "
            "FROM job_events e JOIN messages m ON m.id=e.text "
            "WHERE e.job_id=? AND e.type='user.steer_message' AND e.seq>? ORDER BY e.seq",
            (identifier, cursor),
        ).fetchall()

    def pending_steers(self, identifier, cursor):
        with self.database() as db:
            return self._pending_steers(db, identifier, cursor)

    def finish(self, job, state, text="", error="", *, grounding=None, steer_cursor=None):
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if row["state"] in TERMINAL or waiting_for_stop_reply(row):
                if row["state"] == "cancelled":
                    self.live_chat.pop(row["id"], None)
                return row
            if (steer_cursor is not None and not row["cancel_requested"]
                    and self._pending_steers(db, job["id"], steer_cursor)):
                self.live_chat.pop(row["id"], None)
                return row
            return self._finish(db, row, state, text, error, grounding=grounding)

    def _finish(self, db, row, state, text="", error="", *, grounding=None, stop_reply=False):
        payload = json.loads(row["payload"])
        local_chat = row["kind"] == "chat" and payload.get("local")
        if local_chat and row["cancel_requested"] and state in {"completed", "failed"}:
            state = "cancelled"
        if local_chat and state == "cancelled":
            if not stop_reply:
                db.execute("UPDATE jobs SET state='stopping',upstream_data=?,updated_at=? WHERE id=?",
                           (json.dumps({"stop_reply": True}), now(), row["id"]))
                self.live_chat.pop(row["id"], None)
                if row["state"] != "stopping":
                    self.add_event(db, row["id"], "state", "stopping")
                return self.get_job(db, row["id"])
            error, grounding = "", None
        retryable_turn = (state == "failed" and payload.get("agent", {}).get("retry_turn")
                          and self._agent_turn_boundary(payload))
        if local_chat and not retryable_turn and state in {"cancelled", "interrupted", "failed"}:
            agent = payload.get("agent", {})
            team_keys = {"local_team", "closed_team", "team_tasks", "team_discussion", "team_wait"}
            if state == "failed" and agent.get("team_action"):
                team_keys -= {"local_team", "closed_team"}
            if team_keys.intersection(agent):
                for key in team_keys:
                    agent.pop(key, None)
                db.execute("UPDATE jobs SET payload=? WHERE id=?", (json.dumps(payload, ensure_ascii=False), row["id"]))
        timestamp = now()
        saved_text = text
        if local_chat and state == "cancelled" and not text:
            progress = self.summarize_agent_progress(row["id"])
            if progress:
                saved_text = f"[Actions performed before interrupt]\n{progress}"
        job_result = saved_text if state == "cancelled" else text
        db.execute("UPDATE jobs SET state=?,result=?,error=?,updated_at=? WHERE id=?",
                   (state, job_result[:300000], error[:800], timestamp, row["id"]))
        db.execute("UPDATE sessions SET updated_at=? WHERE id=?", (timestamp, row["session_id"]))
        room_action = payload.get("agent", {}).get("team_action")
        publish_close = room_action and room_action["action"] == "close" and state == "completed"
        if saved_text and (not room_action or publish_close) and (
                state == "completed" or (local_chat and state == "cancelled")):
            db.execute("INSERT OR IGNORE INTO messages VALUES (?,?,?,?,?)",
                       (row["id"] + "-a", row["session_id"], "assistant", saved_text[:300000], timestamp))
            if grounding:
                db.execute("INSERT OR REPLACE INTO message_grounding VALUES (?,?)",
                           (row["id"] + "-a", json.dumps(grounding, ensure_ascii=False)))
        self.live_chat.pop(row["id"], None)
        self.live_subagents.pop(row["id"], None)
        self.add_event(db, row["id"], "state", state)
        if row["kind"] == "task":
            self.add_activity(db, row["id"], "task", row["title"], error[:300] or text[:300],
                              {"route": "projects", "project_id": row["project_id"], "task_id": row["id"]})
        return self.get_job(db, row["id"])

    def finish_stop_reply(self, identifier, text):
        with self.database(write=True) as db:
            row = self.get_job(db, identifier)
            if waiting_for_stop_reply(row):
                return self._finish(db, row, "cancelled", text or "", stop_reply=True)

    def steer_job(self, identifier, text, *, images=(), files=()):
        clean = str(text or "").strip()
        if not clean and images and not files:
            clean = "Analyze the attached images."
        if not clean and not files:
            raise ValueError("Enter the instruction to send to execution.")
        with self.database(write=True) as db:
            row = self.get_job(db, identifier)
            if row["state"] in TERMINAL or row["cancel_requested"] or waiting_for_stop_reply(row):
                raise ValueError("Execution has already ended or is being stopped.")
            payload = json.loads(row["payload"])
            if not payload.get("local") or not isinstance(payload.get("agent"), dict):
                raise ValueError("This execution does not accept real-time instructions.")
            # Checkpoints from the runner can be older than this request.
            message_id = new_id()
            timestamp = now()
            db.execute("INSERT INTO messages VALUES (?,?,?,?,?)",
                       (message_id, row["session_id"], "user", clean, timestamp))
            self.save_files(db, message_id, files)
            if images:
                db.executemany("INSERT INTO chat_media VALUES (?,?,?,?)",
                               ((new_id(), message_id, image["mime"], image["data"]) for image in images))
            db.execute("UPDATE sessions SET updated_at=? WHERE id=?", (timestamp, row["session_id"]))
            db.execute("UPDATE jobs SET updated_at=? WHERE id=?", (timestamp, row["id"]))
            self.add_event(db, row["id"], "user.steer_message", message_id)
            self.add_event(db, row["id"], "user.steered", clean[:400])
            return self.get_job(db, row["id"])

    def defer_stop_reply(self, identifier, failures, retry_at):
        with self.database(write=True) as db:
            row = self.get_job(db, identifier)
            if waiting_for_stop_reply(row):
                details = {"stop_reply": True, "failures": failures, "retry_at": retry_at}
                db.execute("UPDATE jobs SET upstream_data=? WHERE id=?", (json.dumps(details), identifier))

    def request_cancel(self, identifier, *, local=False):
        with self.database(write=True) as db:
            job = self.get_job(db, identifier)
            if job["state"] in TERMINAL or job["cancel_requested"]:
                return job
            db.execute("UPDATE jobs SET cancel_requested=1,updated_at=? WHERE id=?", (now(), identifier))
            job = self.get_job(db, identifier)
            if local:
                payload = json.loads(job["payload"])
                agent = payload.get("agent")
                between_tools = (job["kind"] == "chat" and agent is not None and not agent.get("pending")
                                 and not agent.get("subagent_batch") and not active_subagent(payload))
                if job["state"] == "waiting_for_approval" or (
                    not payload.get("in_flight") and (job["state"] == "queued" or between_tools)
                ):
                    return self._finish(db, job, "cancelled")
            return job

    def decide_local(self, identifier, approved):
        with self.database(write=True) as db:
            job = self.get_job(db, identifier)
            if job["state"] != "waiting_for_approval" or job["upstream_id"]:
                raise Conflict("The decision is not pending on this task.")
            state = "queued" if approved else "rejected"
            payload = json.loads(job["payload"])
            payload["approved"] = approved
            db.execute("UPDATE jobs SET state=?,payload=?,updated_at=? WHERE id=?",
                       (state, json.dumps(payload, ensure_ascii=False), now(), identifier))
            self.add_event(db, identifier, "state", state)
            return self.get_job(db, identifier)

    def update_workspace(self, job, payload, *, note=None):
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if waiting_for_stop_reply(row) or row["state"] == "cancelled":
                return
            db.execute("UPDATE jobs SET payload=?,updated_at=? WHERE id=?",
                       (json.dumps(payload, ensure_ascii=False), now(), job["id"]))
            if note:
                self.add_event(db, job["id"], *(note if isinstance(note, tuple) else ("workspace", note)))

    def begin_workspace(self, job, payload, action):
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if row["state"] in TERMINAL or row["cancel_requested"]:
                return False
            child = active_subagent(payload)
            if child and self._subagent_cancelled(db, row["id"], child["id"]):
                return False
            pending = active_agent(payload).get("pending", {}) if "agent" in payload else {}
            automatic = pending.pop("automatic_approval", None)
            if automatic and not self._auto_approve(db):
                payload.pop("in_flight", None)
                pending.pop("decision", None)
                db.execute("UPDATE jobs SET payload=?,state='waiting_for_approval',upstream_data=?,updated_at=? WHERE id=?",
                           (json.dumps(payload, ensure_ascii=False), json.dumps({"pending_controls": automatic},
                                                                              ensure_ascii=False),
                            now(), job["id"]))
                self.add_event(db, row["id"], "state", "waiting_for_approval")
                self.add_event(db, row["id"], "approval.request", automatic["request_id"])
                return False
            if automatic:
                self.add_event(db, job["id"], "approval.auto", action)
            db.execute("UPDATE jobs SET payload=?,state='running',updated_at=? WHERE id=?",
                       (json.dumps(payload, ensure_ascii=False), now(), job["id"]))
            self.add_event(db, job["id"], "workspace", f"Start · {action}")
            return True

    def adopt_plan(self, job, steps):
        if steps != [] or job["kind"] != "chat":
            steps = validate_steps(steps)
        with self.database(write=True) as db:
            row = self.get_job(db, job["id"])
            if row["state"] in TERMINAL:
                return
            project = self.project(db, row["project_id"]) if row["project_id"] else None
            payload = json.loads(row["payload"])
            if project and (project["archived"] or project["root"] != payload["workspace_id"]
                            or project["path"] != payload["project_path"]):
                raise PermissionError("The project Workspace changed during planning.")
            if payload.get("chat_access") and any(step["action"] not in CHAT_ACTIONS for step in steps):
                raise PermissionError("Chat only performs authorized file operations.")
            state = workspace_state(operation_policy(project, payload), steps) if steps else "queued"
            if steps and payload.get("chat_access") == "manual":
                state = "waiting_for_approval"
            payload.update(phase="workspace" if steps else "conversation", steps=steps)
            db.execute(
                "UPDATE jobs SET state=?,payload=?,upstream_id=NULL,upstream_seq=-1,upstream_data='{}',"
                "dispatched_at=NULL,result='',updated_at=? WHERE id=?",
                (state, json.dumps(payload, ensure_ascii=False), now(), job["id"]),
            )
            if steps:
                self.add_event(db, job["id"], "workspace", f"Plan prepared by Hermes · {len(steps)} step(s)")
            self.add_event(db, job["id"], "state", state)

    def ingest(self, kind, data):
        identifier = string(data, "event_id", 200, required=True)
        supplied = data.get("at")
        if isinstance(supplied, str):
            if len(supplied) > 40:
                raise ValueError("Invalid event time.")
            try:
                moment = datetime.datetime.fromisoformat(supplied)
                if moment.tzinfo is None:
                    raise ValueError
                event_time = moment.timestamp()
                if not 0 <= event_time <= 4102444800:
                    raise ValueError
            except (ValueError, OverflowError) as exc:
                raise ValueError("Invalid event time.") from exc
        else:
            event_time = number(data, "at", minimum=0, maximum=4102444800000)
        if event_time and event_time > 4102444800:
            event_time /= 1000
        if event_time and event_time > now() + 300:
            raise ValueError("The event time is in the future.")
        if kind == "unlock":
            idle = number(data, "idle_minutes", minimum=0, maximum=365 * 24 * 60)
            values = {"idle_minutes": idle, "rest_likely": data.get("rest_likely") is True}
            title, detail = "Celular desbloqueado", ""
        elif kind == "notification":
            values = {"route": "notifications", "app": string(data, "app", 240, default=""),
                      "key": string(data, "key", 512, default="")}
            title = string(data, "title", 240, default="Notification")
            detail = string(data, "summary", 1000, default="")
        elif kind == "open":
            values, title, detail = {}, "Opened Órbita", ""
        else:
            raise KeyError("Event not found.")
        if title is None or detail is None:
            raise ValueError("Invalid event title or summary.")
        with self.database(write=True) as db:
            inserted = self.add_activity(db, kind + ":" + identifier, kind, title, detail, values, event_time)
            return {"accepted": bool(inserted)}

    def overview(self):
        with self.database() as db:
            unlock = db.execute("SELECT * FROM activity WHERE kind='unlock' ORDER BY created_at DESC LIMIT 1").fetchone()
            activity = db.execute("SELECT * FROM activity WHERE kind NOT IN ('open','unlock') "
                                  "ORDER BY created_at DESC LIMIT 20").fetchall()
            pending = db.execute("SELECT COUNT(*) FROM jobs WHERE state IN ('waiting_for_approval','unknown','paused_quota')").fetchone()[0]
            last_interaction = db.execute(
                "SELECT MAX(created_at) FROM jobs").fetchone()[0]
            rest = json.loads(unlock["data"]) if unlock else {}
            items = []
            for event in activity:
                item = dict(event)
                item.update(json.loads(item.pop("data")))
                items.append(item)
        return {"last_unlock_at": unlock["created_at"] if unlock else None, "rest_minutes": rest.get("idle_minutes"),
                "rest_likely": rest.get("rest_likely", False), "last_assistant_interaction_at": last_interaction,
                "activity": items, "pending": pending}

    @staticmethod
    def _parse_cron_field(field, minimum, maximum):
        values = set()
        for part in field.split(","):
            part = part.strip()
            if not part:
                raise ValueError("Campo cron vazio.")
            step = 1
            if "/" in part:
                base, step_text = part.split("/", 1)
                step = int(step_text)
                if step < 1:
                    raise ValueError("Invalid cron step.")
            else:
                base = part
            if base == "*":
                start, end = minimum, maximum
            elif "-" in base:
                a, b = base.split("-", 1)
                start, end = int(a), int(b)
            else:
                start = end = int(base)
            if not (minimum <= start <= end <= maximum):
                raise ValueError("Cron value out of range.")
            values.update(range(start, end + 1, step))
        return values

    @classmethod
    def next_cron_run(cls, expr, base_ts=None):
        import datetime as _dt
        text = str(expr or "").strip()
        base = float(base_ts if base_ts is not None else now())
        relative = re.fullmatch(r"\+(\d+)\s*([smh])", text.lower())
        if relative:
            amount = int(relative.group(1))
            unit = {"s": 1, "m": 60, "h": 3600}[relative.group(2)]
            if amount < 1 or amount * unit > 30 * 86400:
                raise ValueError("Relative range must be between +1s and +30d.")
            return base + amount * unit
        parts = text.split()
        if len(parts) != 5:
            raise ValueError("Enter a 5-field cron expression ('M H D M DS') or relative interval ('+10m', '+30s').")
        mins = cls._parse_cron_field(parts[0], 0, 59)
        hours = cls._parse_cron_field(parts[1], 0, 23)
        doms = cls._parse_cron_field(parts[2], 1, 31)
        months = cls._parse_cron_field(parts[3], 1, 12)
        dows = cls._parse_cron_field(parts[4], 0, 7)
        if 7 in dows:
            dows.add(0)
        cursor = _dt.datetime.fromtimestamp(int(base // 60) * 60 + 60)
        for _ in range(366 * 24 * 60):
            cron_dow = (cursor.weekday() + 1) % 7
            if (cursor.minute in mins and cursor.hour in hours and cursor.month in months
                    and (cursor.day in doms if parts[2] != "*" else True)
                    and (cron_dow in dows if parts[4] != "*" else True)):
                return cursor.timestamp()
            cursor += _dt.timedelta(minutes=1)
        raise ValueError("No future times found for this cron expression.")

    def cron_create(self, session_id, cron_expr, prompt, *, recurring=True):
        clean_prompt = str(prompt or "").strip()
        if not clean_prompt or len(clean_prompt) > 4000:
            raise ValueError("Enter a valid prompt of up to 4000 characters.")
        ts = now()
        next_run = self.next_cron_run(cron_expr, ts)
        cid = new_id()[:12]
        with self.database(write=True) as db:
            db.execute(
                "INSERT INTO scheduled_crons(id,session_id,cron_expr,prompt,recurring,next_run,enabled,created_at) "
                "VALUES (?,?,?,?,?,?,1,?)",
                (cid, session_id, str(cron_expr).strip(), clean_prompt, 1 if recurring else 0, next_run, ts),
            )
        return {"id": cid, "session_id": session_id, "cron": str(cron_expr).strip(),
                "prompt": clean_prompt, "recurring": bool(recurring), "next_run": next_run}

    def cron_list(self, session_id=None):
        with self.database() as db:
            if session_id:
                rows = db.execute(
                    "SELECT id,session_id,cron_expr,prompt,recurring,next_run,enabled,created_at "
                    "FROM scheduled_crons WHERE session_id=? AND enabled=1 ORDER BY next_run ASC",
                    (session_id,),
                ).fetchall()
            else:
                rows = db.execute(
                    "SELECT id,session_id,cron_expr,prompt,recurring,next_run,enabled,created_at "
                    "FROM scheduled_crons WHERE enabled=1 ORDER BY next_run ASC",
                ).fetchall()
        return [dict(r) | {"recurring": bool(r["recurring"])} for r in rows]

    def cron_delete(self, cron_id):
        with self.database(write=True) as db:
            cur = db.execute("DELETE FROM scheduled_crons WHERE id=?", (str(cron_id or "").strip(),))
            return {"deleted": cur.rowcount > 0, "id": str(cron_id or "").strip()}

    def due_crons(self, current_ts=None):
        ts = float(current_ts if current_ts is not None else now())
        triggered = []
        with self.database(write=True) as db:
            rows = db.execute(
                "SELECT * FROM scheduled_crons WHERE enabled=1 AND next_run <= ? ORDER BY next_run ASC LIMIT 10",
                (ts,),
            ).fetchall()
            for row in rows:
                triggered.append(dict(row))
                if row["recurring"]:
                    try:
                        nxt = self.next_cron_run(row["cron_expr"], ts)
                        db.execute("UPDATE scheduled_crons SET next_run=? WHERE id=?", (nxt, row["id"]))
                    except ValueError:
                        db.execute("UPDATE scheduled_crons SET enabled=0 WHERE id=?", (row["id"],))
                else:
                    db.execute("UPDATE scheduled_crons SET enabled=0 WHERE id=?", (row["id"],))
        return triggered

    def create_push_notification(self, session_id, message, *, title="Órbita", status="proactive"):
        clean_msg = str(message or "").strip()
        if not clean_msg:
            raise ValueError("Enter the notification message.")
        nid = new_id()[:16]
        ts = now()
        with self.database(write=True) as db:
            db.execute(
                "INSERT INTO push_notifications(id,session_id,title,message,status,created_at,delivered) "
                "VALUES (?,?,?,?,?,?,0)",
                (nid, session_id or "", str(title or "Órbita")[:80], clean_msg[:240], str(status or "proactive")[:40], ts),
            )
            self.add_activity(db, "push:" + nid, "notification", str(title or "Órbita")[:80], clean_msg[:240],
                              {"route": "chat", "session_id": session_id or "", "status": status}, ts)
        return {"id": nid, "title": str(title or "Órbita")[:80], "message": clean_msg[:240], "status": status, "created_at": ts}

    def poll_push_notifications(self):
        with self.database(write=True) as db:
            rows = db.execute(
                "SELECT id,session_id,title,message,status,created_at FROM push_notifications "
                "WHERE delivered=0 ORDER BY created_at ASC LIMIT 20"
            ).fetchall()
            if rows:
                ids = [(r["id"],) for r in rows]
                db.executemany("UPDATE push_notifications SET delivered=1 WHERE id=?", ids)
        return [dict(r) for r in rows]

    @staticmethod
    def _format_usage(row, session_id, *, model="", provider_id="", context_limit=None):
        limit = int(context_limit or (row["context_limit"] if row else 0) or DEFAULT_CONTEXT_LIMIT)
        if limit <= 0:
            limit = DEFAULT_CONTEXT_LIMIT
        ctx_tokens = int(row["context_tokens"]) if row else 0
        active_model = model or (row["model"] if row else "") or ""
        active_provider = provider_id or (row["provider_id"] if row else "") or ""
        last_estimated = bool(row["last_estimated"]) if row else False
        percent = round(min(100.0, (ctx_tokens / limit) * 100.0), 1) if limit > 0 else 0.0
        return {
            "session_id": session_id or "",
            "model": active_model,
            "provider_id": active_provider,
            "context_tokens": ctx_tokens,
            "context_limit": limit,
            "percent": percent,
            "estimated": last_estimated,
            "last_turn": {
                "input": int(row["last_input"]) if row else 0,
                "output": int(row["last_output"]) if row else 0,
                "thinking": int(row["last_thinking"]) if row else 0,
                "cached": int(row["last_cached"]) if row else 0,
                "total": int(row["last_total"]) if row else 0,
                "estimated": last_estimated,
            },
            "session": {
                "total_input": int(row["total_input"]) if row else 0,
                "total_output": int(row["total_output"]) if row else 0,
                "total_thinking": int(row["total_thinking"]) if row else 0,
                "total_cached": int(row["total_cached"]) if row else 0,
                "total_tokens": int(row["total_tokens"]) if row else 0,
                "turns": int(row["turns"]) if row else 0,
            },
            "compacted_at": row["compacted_at"] if row else None,
            "updated_at": row["updated_at"] if row else None,
        }

    def _session_usage_row(self, db, session_id, *, model="", provider_id="", context_limit=None):
        row = db.execute("SELECT * FROM session_usage WHERE session_id=?", (session_id,)).fetchone() if session_id else None
        if row is None and session_id:
            msgs = db.execute(
                "SELECT role, content FROM messages WHERE session_id=? ORDER BY created_at ASC, rowid ASC",
                (session_id,),
            ).fetchall()
            if msgs:
                history = [{"role": m["role"], "content": m["content"]} for m in msgs]
                est_ctx = estimate_history_tokens(history)
                last_out = 0
                last_in = est_ctx
                for m in reversed(msgs):
                    if m["role"] == "assistant":
                        last_out = estimate_tokens(m["content"])
                        last_in = max(0, est_ctx - last_out)
                        break
                turns = sum(1 for m in msgs if m["role"] == "assistant")
                row = {
                    "model": model or "",
                    "provider_id": provider_id or "",
                    "context_tokens": est_ctx,
                    "context_limit": int(context_limit or DEFAULT_CONTEXT_LIMIT),
                    "last_input": last_in,
                    "last_output": last_out,
                    "last_thinking": 0,
                    "last_cached": 0,
                    "last_total": est_ctx,
                    "last_estimated": 1,
                    "total_input": last_in,
                    "total_output": last_out,
                    "total_thinking": 0,
                    "total_cached": 0,
                    "total_tokens": est_ctx,
                    "turns": turns,
                    "compacted_at": None,
                    "updated_at": None,
                }
        return self._format_usage(row, session_id, model=model, provider_id=provider_id, context_limit=context_limit)

    def get_session_usage(self, session_id, *, model="", provider_id="", context_limit=None):
        with self.database() as db:
            return self._session_usage_row(db, session_id, model=model, provider_id=provider_id, context_limit=context_limit)

    def record_usage(self, session_id, model, provider_id, usage, context_limit, *, is_subagent=False):
        inp = max(0, int(usage.get("input") or 0))
        out = max(0, int(usage.get("output") or 0))
        think = max(0, int(usage.get("thinking") or 0))
        cached = max(0, int(usage.get("cached") or 0))
        total = max(0, int(usage.get("total") or (inp + out + think)))
        estimated = 1 if usage.get("estimated") else 0
        limit = max(1, int(context_limit or DEFAULT_CONTEXT_LIMIT))
        ts = now()
        with self.database(write=True) as db:
            row = db.execute("SELECT * FROM session_usage WHERE session_id=?", (session_id,)).fetchone()
            total_input = (int(row["total_input"]) if row else 0) + inp
            total_output = (int(row["total_output"]) if row else 0) + out
            total_thinking = (int(row["total_thinking"]) if row else 0) + think
            total_cached = (int(row["total_cached"]) if row else 0) + cached
            total_tokens = (int(row["total_tokens"]) if row else 0) + total
            turns = (int(row["turns"]) if row else 0) + (0 if is_subagent else 1)
            if is_subagent and row:
                ctx_tokens = int(row["context_tokens"])
                last_input = int(row["last_input"])
                last_output = int(row["last_output"])
                last_thinking = int(row["last_thinking"])
                last_cached = int(row["last_cached"])
                last_total = int(row["last_total"])
                last_estimated = int(row["last_estimated"])
                saved_model = row["model"] or str(model or "")
                saved_provider = row["provider_id"] or str(provider_id or "")
                saved_limit = int(row["context_limit"] or limit)
            else:
                ctx_tokens = inp
                last_input = inp
                last_output = out
                last_thinking = think
                last_cached = cached
                last_total = total
                last_estimated = estimated
                saved_model = str(model or "")
                saved_provider = str(provider_id or "")
                saved_limit = limit
            compacted_at = row["compacted_at"] if row else None
            db.execute(
                "INSERT OR REPLACE INTO session_usage("
                "session_id,model,provider_id,context_tokens,context_limit,"
                "last_input,last_output,last_thinking,last_cached,last_total,last_estimated,"
                "total_input,total_output,total_thinking,total_cached,total_tokens,turns,compacted_at,updated_at"
                ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    session_id, saved_model, saved_provider, ctx_tokens, saved_limit,
                    last_input, last_output, last_thinking, last_cached, last_total, last_estimated,
                    total_input, total_output, total_thinking, total_cached, total_tokens, turns, compacted_at, ts,
                ),
            )
            return self._session_usage_row(db, session_id)

    def record_job_usage_event(self, job_id, usage_summary):
        with self.database(write=True) as db:
            if db.execute("SELECT 1 FROM retired_chat_jobs WHERE id=?", (job_id,)).fetchone():
                return
            self.add_event(db, job_id, "usage", json.dumps(usage_summary, ensure_ascii=False))

    def compact_session_messages(self, session_id, summarizer, *, context_limit=DEFAULT_CONTEXT_LIMIT, model="", provider_id=""):
        with self.database() as db:
            session = self._session(db, session_id, None, "")
            self.assert_idle(db, session_id)
            rows = [dict(r) for r in db.execute(
                "SELECT rowid,id,role,content,created_at FROM messages WHERE session_id=? "
                "ORDER BY created_at ASC,rowid ASC",
                (session_id,),
            ).fetchall()]
            existing_usage = self._session_usage_row(db, session_id, model=model, provider_id=provider_id, context_limit=context_limit)
        if len(rows) < 4:
            raise Conflict("The conversation needs at least 2 turns to compress.")
        keep_count = 4 if len(rows) >= 8 else 2
        old_rows = rows[:-keep_count]
        kept_rows = rows[-keep_count:]
        est_before = estimate_history_tokens([{"role": r["role"], "content": r["content"]} for r in rows])
        before_tokens = existing_usage["context_tokens"] if existing_usage["context_tokens"] > 0 else est_before

        summary_text = str(summarizer(old_rows) or "").strip()
        if not summary_text:
            raise ValueError("The model did not return a valid summary for compression.")
        compact_content = "[Compressed Context]\n\n" + summary_text
        new_history = [{"role": "assistant", "content": compact_content}] + [
            {"role": r["role"], "content": r["content"]} for r in kept_rows
        ]
        after_tokens = estimate_history_tokens(new_history)
        ts = now()
        compact_ts = min(ts, float(kept_rows[0]["created_at"]) - 0.001)
        compact_id = "compact-" + new_id()
        old_ids = [r["id"] for r in old_rows]
        expected_ids = [r["id"] for r in rows]

        with self.database(write=True) as db:
            self._session(db, session_id, None, "")
            self.assert_idle(db, session_id)
            current_ids = [r["id"] for r in db.execute(
                "SELECT id FROM messages WHERE session_id=? ORDER BY created_at ASC,rowid ASC",
                (session_id,),
            ).fetchall()]
            if current_ids != expected_ids:
                raise Conflict("The conversation changed during compression. Please try again.")
            for mid in old_ids:
                db.execute("DELETE FROM message_grounding WHERE message_id=?", (mid,))
                db.execute("DELETE FROM chat_media WHERE message_id=?", (mid,))
                db.execute("DELETE FROM messages WHERE id=?", (mid,))
            db.execute(
                "INSERT INTO messages(id,session_id,role,content,created_at) VALUES (?,?,?,?,?)",
                (compact_id, session_id, "assistant", compact_content[:300000], compact_ts),
            )
            db.execute("UPDATE sessions SET updated_at=? WHERE id=?", (ts, session_id))
            row = db.execute("SELECT * FROM session_usage WHERE session_id=?", (session_id,)).fetchone()
            limit = max(1, int(context_limit or (row["context_limit"] if row else 0) or DEFAULT_CONTEXT_LIMIT))
            saved_model = str(model or (row["model"] if row else "") or "")
            saved_provider = str(provider_id or (row["provider_id"] if row else "") or "")
            db.execute(
                "INSERT OR REPLACE INTO session_usage("
                "session_id,model,provider_id,context_tokens,context_limit,"
                "last_input,last_output,last_thinking,last_cached,last_total,last_estimated,"
                "total_input,total_output,total_thinking,total_cached,total_tokens,turns,compacted_at,updated_at"
                ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    session_id, saved_model, saved_provider, after_tokens, limit,
                    after_tokens, 0, 0, 0, after_tokens, 1,
                    int(row["total_input"]) if row else 0,
                    int(row["total_output"]) if row else 0,
                    int(row["total_thinking"]) if row else 0,
                    int(row["total_cached"]) if row else 0,
                    int(row["total_tokens"]) if row else 0,
                    int(row["turns"]) if row else 0,
                    ts, ts,
                ),
            )
            updated_usage = self._session_usage_row(db, session_id)
        return {
            "session_id": session_id,
            "session_type": session["type"],
            "before_tokens": before_tokens,
            "after_tokens": after_tokens,
            "removed_messages": len(old_rows),
            "kept_messages": len(kept_rows),
            "summary": summary_text,
            "usage": updated_usage,
        }
