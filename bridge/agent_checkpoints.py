"""Durable, reviewable batches of text edits for one agent conversation."""

import difflib
import hashlib
import json
import stat
import time

from workspace_ops import READ_LIMIT, now

MAX_FILES = 12
MAX_DIFF = 300_000
MAX_BATCH_BYTES = 10_000_000


def version(text):
    return "" if text is None else hashlib.sha256(text.encode("utf-8")).hexdigest()


class AgentCheckpoints:
    def __init__(self, workspace):
        self.workspace = workspace
        with workspace.connection() as db:
            db.execute("""CREATE TABLE IF NOT EXISTS agent_file_changes (
                id TEXT PRIMARY KEY, session TEXT NOT NULL, workspace TEXT NOT NULL,
                project TEXT NOT NULL, state TEXT NOT NULL, created REAL NOT NULL,
                changes TEXT NOT NULL, reverses TEXT NOT NULL
            )""")
            db.execute("""CREATE INDEX IF NOT EXISTS agent_file_changes_scope
                          ON agent_file_changes(session,workspace,project,state)""")

        with workspace.connection() as db:
            db.execute("""CREATE TABLE IF NOT EXISTS agent_checkpoint_round
                          (checkpoint TEXT PRIMARY KEY, job TEXT NOT NULL)""")
            db.execute("""CREATE INDEX IF NOT EXISTS agent_checkpoint_round_job
                          ON agent_checkpoint_round(job)""")

    def read(self, path):
        if not path.exists():
            return {"text": None, "mode": None}
        data = self.workspace.read_editor_bytes(path)
        if len(data) > READ_LIMIT or b"\x00" in data:
            raise ValueError("You can only review text files within the editor limit.")
        return {"text": data.decode("utf-8"), "mode": stat.S_IMODE(path.stat().st_mode)}

    def path(self, scope, name, *, allow_missing_parent=False):
        ws, base, _ = scope
        scoped = self.workspace.authorize_task("files.write", {"path": name}, ws, base)
        self.workspace.authorize_task("files.read", {"path": name}, ws, base)
        record = self.workspace.workspace(scoped, write=True)
        path = self.workspace.resolve(record, scoped["path"], must_exist=False, allow_root=False)
        if path.exists() and not path.is_file():
            raise ValueError("The selected path is not a text file.")
        if not allow_missing_parent and not path.parent.is_dir():
            raise ValueError("The parent folder is missing. Use create_files for new files and their folders.")
        return scoped["path"], path

    def missing_folders(self, scope, path):
        workspace, project, _ = scope
        ws = self.workspace.workspace({"workspace": workspace}, write=True)
        root = self.workspace.resolve(ws)
        folders = {}
        parent = path.parent
        while not parent.is_dir():
            if parent.exists():
                raise ValueError("A parent path is occupied by a file.")
            name = parent.relative_to(root).as_posix()
            scoped = self.workspace.authorize_task("files.mkdir", {"path": name}, workspace, project)
            folders[scoped["path"]] = parent
            parent = parent.parent
        return folders

    def create_plan(self, scope, files):
        if not isinstance(files, list) or not 1 <= len(files) <= MAX_FILES:
            raise ValueError(f"Select from 1 to {MAX_FILES} files.")
        with self.workspace.lock:
            self.recover(scope)
            changes, folders = {}, {}
            for file in files:
                if not isinstance(file, dict) or not isinstance(file.get("text"), str):
                    raise ValueError("Provide a path and text for each new file.")
                name, path = self.path(scope, file.get("path"), allow_missing_parent=True)
                if name in changes:
                    raise ValueError(f"Include {name} only once.")
                if path.exists():
                    raise FileExistsError(f"{name} already exists. Read its version and use edit_file or edit_files.")
                text = file["text"]
                if "\x00" in text or len(text.encode("utf-8")) > READ_LIMIT:
                    raise ValueError("The new file must be text within the editor limit.")
                folders.update(self.missing_folders(scope, path))
                changes[name] = {"before": {"text": None, "mode": None},
                                 "after": {"text": text, "mode": 0o600}, "create_only": True}
            for name in folders.keys() & changes.keys():
                raise ValueError(f"{name} cannot be both a file and a parent folder.")
            plan = {"changes": changes, "reverses": [],
                    "directories": sorted(folders, key=lambda name: (name.count("/"), name))}
            self.review(plan)
            return plan

    def edit_plan(self, scope, edits):
        if not isinstance(edits, list) or not 1 <= len(edits) <= MAX_FILES:
            raise ValueError(f"Select from 1 to {MAX_FILES} files.")
        with self.workspace.lock:
            self.recover(scope)
            changes = {}
            originals = {}
            full_edits = set()
            for edit in edits:
                if not isinstance(edit, dict):
                    raise ValueError("Invalid edition.")
                name, path = self.path(scope, edit.get("path"))
                expected, text = edit.get("version"), edit.get("text")
                target, replacement = edit.get("target"), edit.get("replacement")
                if not isinstance(expected, str):
                    raise ValueError("Provide the version from the file read.")
                if name in full_edits or (target is None and name in originals):
                    raise ValueError(f"Use one full-file replacement or a series of surgical edits for {name}.")
                if name not in originals:
                    originals[name] = self.read(path)
                current = originals[name]
                if version(current["text"]) != expected:
                    if current["text"] is None:
                        raise ValueError(f"{name} does not exist. Use create_files with path and text.")
                    raise ValueError(f"{name} changed since it was opened. Read again.")
                source = changes[name]["after"]["text"] if name in changes else current["text"]
                if target is not None:
                    if not isinstance(target, str) or not target or not isinstance(replacement, str):
                        raise ValueError("Enter non-empty target and replacement in text for surgical patch.")
                    if source is None or target not in source:
                        raise ValueError(f"Target excerpt not found in {name}.")
                    if source.count(target) > 1 and not edit.get("replace_all"):
                        raise ValueError(f"Target excerpt appears multiple times in {name}; be more specific or use replace_all.")
                    text = source.replace(target, replacement, -1 if edit.get("replace_all") else 1)
                else:
                    full_edits.add(name)
                    if text is not None and not isinstance(text, str):
                        raise ValueError("Enter the new text in a valid format.")
                if text is not None and len(text.encode("utf-8")) > READ_LIMIT:
                    raise ValueError("New text exceeds the editor limit.")
                if current["text"] == text:
                    changes.pop(name, None)
                else:
                    changes[name] = {"before": current, "after": {"text": text, "mode": (current["mode"] or 0o600) if text is not None else None}}
            plan = {"changes": changes, "reverses": []}
            self.review(plan)
            return plan

    def list(self, scope):
        workspace, base, session = scope
        with self.workspace.lock:
            self.recover(scope)
            with self.workspace.connection() as db:
                rows = db.execute("""
                    SELECT id,changes,created,state FROM agent_file_changes
                    WHERE workspace=? AND project=? AND session=? AND reverses='[]'
                    AND state IN ('applied','reverted','conflict') ORDER BY rowid DESC LIMIT 50
                """, (workspace, base, session)).fetchall()
        return [{"id": row["id"], "paths": list(json.loads(row["changes"])),
                 "created_at": row["created"], "state": row["state"]} for row in rows]

    def restore_plan(self, scope, identifier):
        workspace, base, session = scope
        with self.workspace.lock:
            self.recover(scope)
            with self.workspace.connection() as db:
                rows = db.execute("""
                    SELECT id,changes FROM agent_file_changes
                    WHERE workspace=? AND project=? AND session=? AND state='applied' AND reverses='[]'
                    AND rowid >= (SELECT rowid FROM agent_file_changes WHERE id=?)
                    ORDER BY rowid
                """, (workspace, base, session, identifier)).fetchall()
            if not rows or rows[0]["id"] != identifier:
                raise ValueError("The point is not available in this conversation.")
            plan = self.restore_rows(scope, rows)
            self.review(plan)
            return plan

    def round_plan(self, scope, jobs):
        with self.workspace.lock:
            self.recover(scope)
            with self.workspace.connection() as db:
                rows = db.execute("""
                    SELECT c.id,c.changes FROM agent_file_changes c JOIN agent_checkpoint_round r ON r.checkpoint=c.id
                    WHERE c.workspace=? AND c.project=? AND c.session=? AND c.state='applied' AND c.reverses='[]'
                    AND r.job IN (SELECT value FROM json_each(?)) ORDER BY c.rowid
                """, (*scope, json.dumps(jobs))).fetchall()
            return self.restore_rows(scope, rows) | {"rounds": list(jobs)}

    def restore_rows(self, scope, rows):
        merged = {}
        for row in rows:
            for name, change in json.loads(row["changes"]).items():
                if name in merged:
                    if merged[name]["after"] != change["before"]:
                        raise ValueError(f"{name} there was another edition among the chosen points.")
                    merged[name]["after"] = change["after"]
                else:
                    merged[name] = change
        changes = {}
        for name, change in merged.items():
            _, path = self.path(scope, name)
            if self.read(path) != change["after"]:
                raise ValueError(f"{name} changed outside this checkpoint. Review it manually.")
            if change["after"] != change["before"]:
                changes[name] = {"before": change["after"], "after": change["before"]}
        return {"changes": changes, "reverses": [row["id"] for row in rows]}

    @staticmethod
    def review(plan):
        parts = []
        size = 0
        for name, change in plan["changes"].items():
            before, after = change["before"]["text"], change["after"]["text"]
            size += len((before or "").encode("utf-8")) + len((after or "").encode("utf-8"))
            old, new = (before or "").splitlines(True), (after or "").splitlines(True)
            if size > MAX_BATCH_BYTES:
                raise ValueError("Changes exceed the review limit for a batch.")
            lines = difflib.unified_diff(
                old, new, fromfile=name if before is not None else "/dev/null",
                tofile=name if after is not None else "/dev/null",
            )
            diff = "".join(line if line.endswith("\n") else line + "\n\\ No newline at end of file\n"
                           for line in lines)
            parts.append(diff.strip("\n") or f"{name} · {'remove' if after is None else 'create/update'}")
        rendered = "\n\n".join(parts)
        if len(rendered) > MAX_DIFF:
            raise ValueError("The diff is too big to review at once.")
        return rendered

    def write(self, path, snapshot, *, create_only=False):
        if snapshot["text"] is None:
            path.unlink(missing_ok=True)
        else:
            self.workspace.atomic_write(path, snapshot["text"].encode("utf-8"), mode=snapshot["mode"],
                                        create_only=create_only)

    def apply(self, scope, identifier, plan, *, job=None):
        workspace, base, session = scope
        with self.workspace.lock:
            self.recover(scope)
            with self.workspace.connection() as db:
                previous = db.execute("""SELECT state FROM agent_file_changes
                    WHERE id=? AND workspace=? AND project=? AND session=?""",
                    (identifier, workspace, base, session),
                ).fetchone()
            if previous:
                if previous["state"] != "applied":
                    raise ValueError("The previous batch cannot be applied automatically.")
                return
            if plan["reverses"]:
                current = (self.round_plan(scope, plan["rounds"]) if "rounds" in plan
                           else self.restore_plan(scope, plan["reverses"][0]))
                if current != plan:
                    raise ValueError("The timeline has changed. Review the restore again.")
            paths, missing = {}, {}
            approved_folders = set(plan.get("directories", ()))
            for name, change in plan["changes"].items():
                create_only = change.get("create_only", False)
                _, path = self.path(scope, name, allow_missing_parent=create_only)
                if self.read(path) != change["before"]:
                    raise ValueError(f"{name} changed since it was opened. Review again.")
                if create_only:
                    missing.update(self.missing_folders(scope, path))
                paths[name] = path
            if not approved_folders.issuperset(missing):
                raise ValueError("A parent folder is missing. Review the file creation again.")
            with self.workspace.connection() as db:
                db.execute("INSERT INTO agent_file_changes VALUES (?,?,?,?,?,?,?,?)", (
                    identifier, session, workspace, base, "pending", time.time(),
                    json.dumps(plan["changes"], ensure_ascii=False), json.dumps(plan["reverses"]),
                ))
                if job:
                    db.execute("INSERT INTO agent_checkpoint_round VALUES (?,?)", (identifier, job))
            created = []
            try:
                for name in sorted(missing, key=lambda key: (key.count("/"), key)):
                    parent = missing[name]
                    parent.mkdir()
                    created.append(parent)
                for name, path in paths.items():
                    change = plan["changes"][name]
                    if self.read(path) != change["before"]:
                        raise ValueError(f"{name} changed during batch application.")
                    self.write(path, change["after"], create_only=change.get("create_only", False))
            except BaseException:
                # Keep the intent durable. Recover only when the file versions
                # still match the recorded preimage or the approved replacement.
                self.recover(scope, rollback=True)
                for parent in reversed(created):
                    try:
                        parent.rmdir()
                    except OSError:
                        pass
                raise
            self.settle(identifier, "applied", plan["reverses"])

    def status(self, scope, identifier):
        workspace, base, session = scope
        with self.workspace.lock:
            self.recover(scope)
            with self.workspace.connection() as db:
                record = db.execute("""SELECT state FROM agent_file_changes
                    WHERE id=? AND workspace=? AND project=? AND session=?""",
                    (identifier, workspace, base, session),
                ).fetchone()
        return record["state"] if record else None

    def settle(self, identifier, state, reverses=()):
        with self.workspace.connection() as db:
            row = db.execute("SELECT workspace,changes FROM agent_file_changes WHERE id=?", (identifier,)).fetchone()
            db.execute("UPDATE agent_file_changes SET state=? WHERE id=?", (state, identifier))
            if state != "applied":
                return
            workspace = row["workspace"]
            db.executemany("UPDATE agent_file_changes SET state='reverted' WHERE id=?",
                           ((item,) for item in reverses))
            timestamp = now()
            for path, change in json.loads(row["changes"]).items():
                before = change["before"]
                revision = None
                if before["text"] is not None:
                    revision = hashlib.sha256((identifier + ":" + path).encode()).hexdigest()[:32]
                    self.workspace.atomic_write(self.workspace.snapshots / revision,
                                                before["text"].encode("utf-8"), mode=before["mode"])
                    db.execute("INSERT OR IGNORE INTO revisions VALUES (?,?,?,?,?)",
                               (revision, workspace, path, "restore" if reverses else "edit", timestamp))
                db.execute("INSERT INTO events(workspace,action,details,created,actor) VALUES (?,?,?,?,?)",
                           (workspace, "files.write", json.dumps({
                               "path": path, "revision": revision, "checkpoint": identifier,
                               "restored": bool(reverses),
                           }), timestamp, "assistant"))
            db.execute("UPDATE workspace SET updated=? WHERE id=?", (timestamp, workspace))

    def recover(self, scope, *, rollback=False):
        workspace, base, session = scope
        with self.workspace.connection() as db:
            rows = db.execute("""SELECT * FROM agent_file_changes
                                 WHERE workspace=? AND project=? AND session=? AND state='pending'""",
                              (workspace, base, session)).fetchall()
        for row in rows:
            changes = json.loads(row["changes"])
            paths = {name: self.path(scope, name, allow_missing_parent=change.get("create_only", False))[1]
                     for name, change in changes.items()}
            current = {name: self.read(path) for name, path in paths.items()}
            if any(current[name] not in (change["before"], change["after"]) for name, change in changes.items()):
                self.settle(row["id"], "conflict")
                raise RuntimeError("A file changed outside of the batch. The bridge preserved the version found.")
            if not rollback and all(current[name] == change["after"] for name, change in changes.items()):
                self.settle(row["id"], "applied", json.loads(row["reverses"]))
                continue
            for name, path in paths.items():
                if current[name] != changes[name]["before"]:
                    self.write(path, changes[name]["before"])
            self.settle(row["id"], "aborted")
