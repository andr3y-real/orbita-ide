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
            raise ValueError("Só é possível revisar arquivos de texto no limite do editor.")
        return {"text": data.decode("utf-8"), "mode": stat.S_IMODE(path.stat().st_mode)}

    def path(self, scope, name):
        ws, base, _ = scope
        scoped = self.workspace.authorize_task("files.write", {"path": name}, ws, base)
        self.workspace.authorize_task("files.read", {"path": name}, ws, base)
        record = self.workspace.workspace(scoped, write=True)
        path = self.workspace.resolve(record, scoped["path"], must_exist=False, allow_root=False)
        if not path.parent.is_dir() or (path.exists() and not path.is_file()):
            raise ValueError("A edição precisa de um arquivo com pasta pai existente.")
        return scoped["path"], path

    def edit_plan(self, scope, edits):
        if not isinstance(edits, list) or not 1 <= len(edits) <= MAX_FILES:
            raise ValueError(f"Selecione de 1 a {MAX_FILES} arquivos.")
        with self.workspace.lock:
            self.recover(scope)
            changes = {}
            for edit in edits:
                if not isinstance(edit, dict):
                    raise ValueError("Edição inválida.")
                name, path = self.path(scope, edit.get("path"))
                expected, text = edit.get("version"), edit.get("text")
                target, replacement = edit.get("target"), edit.get("replacement")
                if name in changes or not isinstance(expected, str):
                    raise ValueError("Informe um caminho único e a versão lida.")
                current = self.read(path)
                if version(current["text"]) != expected:
                    raise ValueError(f"{name} mudou desde que foi aberto. Leia novamente.")
                if target is not None:
                    if not isinstance(target, str) or not target or not isinstance(replacement, str):
                        raise ValueError("Informe target não vazio e replacement em texto para patch cirúrgico.")
                    if current["text"] is None or target not in current["text"]:
                        raise ValueError(f"Trecho target não encontrado em {name}.")
                    if current["text"].count(target) > 1 and not edit.get("replace_all"):
                        raise ValueError(f"Trecho target aparece múltiplas vezes em {name}; seja mais específico ou use replace_all.")
                    text = current["text"].replace(target, replacement) if edit.get("replace_all") else current["text"].replace(target, replacement, 1)
                elif text is not None and not isinstance(text, str):
                    raise ValueError("Informe o novo texto em formato válido.")
                if text is not None and len(text.encode("utf-8")) > READ_LIMIT:
                    raise ValueError("O novo texto excede o limite do editor.")
                if current["text"] != text:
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
                raise ValueError("O ponto não está disponível nesta conversa.")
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
                        raise ValueError(f"{name} teve outra edição entre os pontos escolhidos.")
                    merged[name]["after"] = change["after"]
                else:
                    merged[name] = change
        changes = {}
        for name, change in merged.items():
            _, path = self.path(scope, name)
            if self.read(path) != change["after"]:
                raise ValueError(f"{name} mudou fora deste ponto. Revise manualmente.")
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
                raise ValueError("As alterações excedem o limite de revisão de um lote.")
            lines = difflib.unified_diff(
                old, new, fromfile=name if before is not None else "/dev/null",
                tofile=name if after is not None else "/dev/null",
            )
            diff = "".join(line if line.endswith("\n") else line + "\n\\ No newline at end of file\n"
                           for line in lines)
            parts.append(diff.strip("\n") or f"{name} · {'remover' if after is None else 'criar/atualizar'}")
        rendered = "\n\n".join(parts)
        if len(rendered) > MAX_DIFF:
            raise ValueError("O diff é grande demais para revisar de uma vez.")
        return rendered

    def write(self, path, snapshot):
        if snapshot["text"] is None:
            path.unlink(missing_ok=True)
        else:
            self.workspace.atomic_write(path, snapshot["text"].encode("utf-8"), mode=snapshot["mode"])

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
                    raise ValueError("O lote anterior não pode ser aplicado automaticamente.")
                return
            if plan["reverses"]:
                current = (self.round_plan(scope, plan["rounds"]) if "rounds" in plan
                           else self.restore_plan(scope, plan["reverses"][0]))
                if current != plan:
                    raise ValueError("A linha do tempo mudou. Revise a restauração novamente.")
            paths = {name: self.path(scope, name)[1] for name in plan["changes"]}
            for name, path in paths.items():
                if self.read(path) != plan["changes"][name]["before"]:
                    raise ValueError(f"{name} mudou desde que foi aberto. Revise novamente.")
            with self.workspace.connection() as db:
                db.execute("INSERT INTO agent_file_changes VALUES (?,?,?,?,?,?,?,?)", (
                    identifier, session, workspace, base, "pending", time.time(),
                    json.dumps(plan["changes"], ensure_ascii=False), json.dumps(plan["reverses"]),
                ))
                if job:
                    db.execute("INSERT INTO agent_checkpoint_round VALUES (?,?)", (identifier, job))
            try:
                for name, path in paths.items():
                    change = plan["changes"][name]
                    if self.read(path) != change["before"]:
                        raise ValueError(f"{name} mudou durante a aplicação do lote.")
                    self.write(path, change["after"])
            except BaseException:
                # Keep the intent durable. Recover only when the file versions
                # still match the recorded preimage or the approved replacement.
                self.recover(scope, rollback=True)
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
            paths = {name: self.path(scope, name)[1] for name in changes}
            current = {name: self.read(path) for name, path in paths.items()}
            if any(current[name] not in (change["before"], change["after"]) for name, change in changes.items()):
                self.settle(row["id"], "conflict")
                raise RuntimeError("Um arquivo mudou fora do lote. A ponte preservou a versão encontrada.")
            if not rollback and all(current[name] == change["after"] for name, change in changes.items()):
                self.settle(row["id"], "applied", json.loads(row["reverses"]))
                continue
            for name, path in paths.items():
                if current[name] != changes[name]["before"]:
                    self.write(path, changes[name]["before"])
            self.settle(row["id"], "aborted")
