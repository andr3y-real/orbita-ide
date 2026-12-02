#!/usr/bin/env python3
"""Authenticated Órbita API for the Android IDE and the Termux workspace."""

import argparse
import datetime
import fcntl
import hashlib
import hmac
import http.server
from http.cookies import CookieError, SimpleCookie
import json
import os
import stat
from pathlib import Path
import re
import signal
import sys
import threading
import time
import urllib.parse

from agent_checkpoints import AgentCheckpoints
from external_providers import ExternalProviders
from orbita_memory import OrbitMemory
from google_accounts import CALLBACK_PATH, START_PATH, GoogleAccounts, server_oauth_config
from google_ide_provider import GoogleIDEProvider
from local_engine import LocalEngine
from local_services import BridgeError, atomic_private_write, generate_voice, secret_file
from models_dev import ModelsDevCatalog, estimate_cost_usd
from hermes_state import Conflict, Store, new_id, now, number, string
from provider_errors import ProviderError
from token_usage import resolve_context_limit_info, resolve_model_metadata


VERSION = 1
POST_PREFIX = "/v1/orbita/"
WORKSPACE_PREFIXES = ("workspace.", "files.", "terminal.", "git.", "build.", "run.", "download.")
DEFAULT_PORT = int(os.environ.get("ORBITA_PORT", "8766"))
WORKSPACE_ACTIVITY = {
    "files.rules.apply": ("files", "Organized file"),
    "files.write": ("files", "Updated file"),
    "files.import": ("files", "Imported file"),
    "files.move": ("files", "File moved"),
    "files.archive": ("files", "Compressed file"),
    "files.extract": ("files", "Extracted files"),
    "workspace.build.finish": ("workspace", "Build finished"),
    "workspace.test.finish": ("workspace", "Tests finished"),
    "workspace.download.finish": ("files", "Download finished"),
}
PROCESS_OUTCOMES = {
    "succeeded": "Successfully completed", "failed": "Failed",
    "interrupted": "Interrupted", "canceled": "Cancelled",
}


class Bridge:
    def __init__(self, state, secret, workspace=None, *, engine_factory=LocalEngine, google=None, memory=None, on_restart=None, external_providers=None, models_dev=None):
        self.state = state
        self.secret = secret.encode("ascii")
        self.store = Store(state)
        self.models_dev = models_dev or ModelsDevCatalog(state)
        self.external_providers = external_providers or ExternalProviders(state, models_dev=self.models_dev)
        if getattr(self.external_providers, "models_dev", None) is None:
            self.external_providers.models_dev = self.models_dev
        self.engine = engine_factory(self.store, workspace)
        agent = getattr(self.engine, "agent", None)
        if agent is not None and getattr(agent, "models_dev", None) is None:
            agent.models_dev = self.models_dev
        self.workspace = workspace
        self.google = google
        self.memory = memory
        self.on_restart = on_restart
        self.checkpoints = AgentCheckpoints(workspace) if workspace else None
        if hasattr(self.engine, "restore_rounds"):
            self.engine.restore_rounds = self.restore_rounds
        self.voice_slots = threading.BoundedSemaphore(2)

    def start(self):
        self.engine.start()

    def close(self):
        self.engine.close()
        if self.memory:
            self.memory.close()
        if self.workspace and hasattr(self.workspace, "close"):
            self.workspace.close()

    def _status(self):
        status = {"api_version": VERSION, "ready": True, **self.engine.health}
        agent = getattr(self.engine, "agent", None)
        if agent:
            status["rules_status"] = agent.rules_status
        if self.google and status.get("provider_ready") == "google":
            try:
                selected = self.google.selection()
            except BridgeError:
                pass
            else:
                status.update(agent_ready=True, model=selected["model"])
        if self.external_providers:
            info = self.external_providers.list_all(self.google)
            status["selections"] = info["selections"]
            if any(info["selections"].values()):
                status["agent_ready"] = True
        return status

    def _activity(self, data):
        if not self.workspace:
            return data
        history = self.workspace.handle("workspace.audit", {"limit": 40}).get("activity", [])
        for event in history:
            if event.get("action") not in WORKSPACE_ACTIVITY:
                continue
            route, title = WORKSPACE_ACTIVITY[event["action"]]
            details = event.get("details", {})
            outcome = details.get("status")
            detail = details.get("path") or PROCESS_OUTCOMES.get(outcome, "")
            data["activity"].append({
                "id": f"workspace:{event['id']}", "kind": "download" if "download" in event["action"] else route,
                "route": route, "title": title, "detail": detail, "path": details.get("path"),
                "created_at": event["created"], "workspace": event.get("workspace"), "actor": event.get("actor"),
            })
        data["activity"] = sorted(data["activity"], key=lambda event: event["created_at"], reverse=True)[:20]
        return data

    def dispatch(self, action, payload, *, port=None):
        if action == "status":
            return self._status()
        if action == "bridge.restart":
            if not self.on_restart:
                raise BridgeError(503, "restart_unavailable", "Restart unavailable in this mode.")
            self.on_restart()
            return {"restarting": True}
        if action.startswith("google."):
            return self._google(action, payload, port)
        if action.startswith("codex."):
            return self._codex(action, payload)
        if action.startswith("providers."):
            return self._providers(action, payload)
        if action.startswith("models_dev."):
            return self._models_dev(action, payload)
        if action == "overview":
            data = self._activity(self.store.overview())
            clock = datetime.datetime.now().astimezone()
            recent = data["last_unlock_at"] and now() - data["last_unlock_at"] <= 30 * 60
            since_wake = (data["last_assistant_interaction_at"] or 0) >= (data["last_unlock_at"] or 0)
            if data["rest_likely"] and recent and not since_wake:
                greeting = "Bom despertar"
            elif 5 <= clock.hour < 12:
                greeting = "Bom dia"
            elif 12 <= clock.hour < 18:
                greeting = "Boa tarde"
            else:
                greeting = "Boa noite"
            return {**data, **self._status(), "greeting": greeting, "hour": clock.hour}
        if action == "event.list":
            return {"items": self._activity(self.store.overview())["activity"]}
        if action.startswith("event."):
            return self.store.ingest(action[6:], payload)
        if action.startswith("projects."):
            return self.store.projects(action[9:], payload)
        if action in {"chat", "chat.rewind"}:
            return self._submit("chat", payload)
        if action == "mcp.search":
            if not self.memory:
                raise BridgeError(503, "memory_unavailable", "MCP catalog unavailable.")
            session_id = string(payload, "session_id", 128)
            mode = "dev" if payload.get("scope") == "dev" else "chat"
            if session_id:
                with self.store.database() as db:
                    session = self.store._session(db, session_id, None, "")
                    mode = session["type"]
            return {**self.memory.external_search(mode, string(payload, "server", 128),
                                                  query=string(payload, "query", 256) or "",
                                                  name=string(payload, "name", 256)),
                    "authorization": "configured"}
        if action.startswith("memory."):
            return self._memory(action[7:], payload)
        if action == "chat.image.get":
            return self.store.image(string(payload, "id", 100, required=True))
        if action == "chat.round.undo":
            return self._undo_round(payload)
        if action == "chat.project.rules":
            with self.store.database() as db:
                session = self.store._session(db, string(payload, "session_id", 128, required=True), None, "")
                scope = self.session_scope(db, session)
            return {"active": bool(scope and self.workspace.project_rules(scope[0], scope[1]))}
        if action == "tasks.create":
            return self._submit("task", payload)
        if action in {"chat.sessions", "chat.sessions.list", "sessions.list"}:
            return self.store.sessions("list", payload)
        if action == "chat.new":
            return {"session": self.store.new_folder_conversation(payload)}
        if action == "chat.settings":
            return self.store.agent_settings(payload)
        if action in {"chat.folders", "chat.folder.create", "chat.focus", "chat.folder.open", "chat.preview", "chat.code.run"}:
            return self._chat_workspace(action, payload)
        if action in {"chat.checkpoints", "chat.restore.preview", "chat.restore.apply"}:
            return self._checkpoint(action, payload)
        if action == "chat.usage":
            return self._chat_usage(payload)
        if action == "chat.context_limit":
            return self._chat_context_limit(payload)
        if action == "chat.compact":
            return self._chat_compact(payload)
        if action == "chat.team.send":
            if not isinstance(payload.get("team_action"), dict):
                raise ValueError("Choose an action inside the team conversation.")
            return self._submit("chat", payload)
        if action == "chat.team":
            return self.store.chat_team(string(payload, "session_id", 128, required=True))
        if action == "chat.history":
            result = self.store.sessions("history", payload)
            scope = result.get("session", {}).get("type", "chat")
            result["usage"] = self._enrich_usage(result.get("usage"), scope=scope)
            return result
        if action in {"chat.rename", "chat.archive", "chat.unarchive"}:
            return self.store.sessions(action[5:], payload)
        if action == "tasks.list":
            return self.store.task_list(string(payload, "project_id", 128) or None)
        if action == "chat.subagent.detail":
            return self.store.subagent_detail(string(payload, "id", 128, required=True),
                                              string(payload, "subagent_id", 128, required=True))
        if action in {"chat.poll", "chat.cancel", "chat.resume", "chat.wakeup.resume", "chat.steer", "chat.approve", "chat.reject", "chat.subagent.cancel", "chat.monitor.stop",
                      "tasks.get", "tasks.cancel", "tasks.approve", "tasks.reject"}:
            return self._control(action, payload)
        if action == "voice":
            return self._voice(payload)
        if action == "notifications.poll":
            return {"items": self.store.poll_push_notifications()}
        if action == "crons.list":
            return {"items": self.store.cron_list(string(payload, "session_id", 128) or None)}
        if action == "crons.delete":
            return self.store.cron_delete(string(payload, "id", 128, required=True))
        if action in {"lsp.hover", "lsp.definition", "lsp.references", "lsp.diagnostics", "lsp.symbols"}:
            if not self.workspace:
                raise BridgeError(503, "workspace_unavailable", "Local workspace unavailable.")
            import orbita_lsp
            op = action.split(".", 1)[1]
            return getattr(orbita_lsp, op)(self.workspace, payload)
        if action.startswith(WORKSPACE_PREFIXES):
            if not self.workspace:
                raise BridgeError(503, "workspace_unavailable", "Local workspace unavailable.")
            return self.workspace.handle(action, payload)
        raise KeyError("Action not found.")

    def _submit(self, kind, payload):
        job = self.engine.submit(kind, payload)
        return self.store.public_job(job, include_logs=(kind == "task"))

    def _control(self, action, payload):
        identifier = string(payload, "id", 128, required=True)
        after = int(number(payload, "after", minimum=0, maximum=9223372036854775807, default=0))
        job = self.store.job(identifier)
        kind = "chat" if action.startswith("chat.") else "task"
        if job["kind"] != kind:
            raise KeyError("Execution not found.")
        if action == "chat.resume":
            pause_id = string(payload, "pause_id", 128, required=True)
            text = string(payload, "text", 100_000) or ""
            job = self.store.resume_agent_quota(identifier, pause_id, text=text.strip())
            self.engine.wake()
        elif action == "chat.wakeup.resume":
            expected = number(payload, "wake_at", minimum=2, maximum=4102444800)
            job = self.store.resume_agent_wakeup(identifier, expected)
            self.engine.wake()
        elif action == "chat.monitor.stop":
            monitor = string(payload, "monitor_id", 128, required=True)
            stopped = bool(self.engine.agent and self.engine.agent.monitors.stop(identifier, monitor))
            return {"stopped": stopped}
        elif action == "chat.subagent.cancel":
            subagent = string(payload, "subagent_id", 128, required=True)
            job = self.store.cancel_subagent(identifier, subagent)
            self.engine.wake()
        elif action == "chat.steer":
            images = self.store.checked_images(payload)
            files = self.store.checked_files(payload)
            text = string(payload, "text", 100_000, default="Analyze the attached images." if images and not files else None,
                          required=not (images or files))
            job = self.store.steer_job(identifier, text, images=images, files=files)
            self.engine.wake()
        elif action.endswith(".cancel"):
            job = self.engine.cancel(job)
        elif action.endswith((".approve", ".reject")):
            job = self.engine.decide(job, payload, action.endswith(".approve"))
        return self.store.public_job(job, after, include_logs=(kind == "task"))

    def _google(self, action, payload, port):
        if self.google is None:
            raise BridgeError(503, "google_unavailable", "Google connection is not available on this bridge.")
        if action == "google.status":
            return self.google.status()
        if action == "google.failover":
            return self.google.failover_settings(payload)
        if action == "google.login.start":
            return self.google.start(port)
        if action == "google.login.poll":
            return self.google.login_result(string(payload, "attempt", 100, required=True))
        if action == "google.reasoning":
            return self.google.detect_reasoning(string(payload, "account_id", 180, required=True),
                                                string(payload, "model", 180, required=True))
        operation = {
            "google.models": self.google.load, "google.quotas": self.google.quotas,
            "google.select": self.google.select, "google.disconnect": self.google.disconnect,
        }.get(action)
        if not operation:
            raise KeyError("Google route not found.")
        identifier = string(payload, "account_id", 180, required=True)
        if action == "google.select":
            return operation(identifier, string(payload, "model", 180), string(payload, "thinking_level", 24))
        if action == "google.models" and payload.get("force") is False:
            return self.google.load(identifier, force=False)
        return operation(identifier)

    def _codex(self, action, payload):
        codex = self.external_providers.codex
        if action == "codex.status":
            return codex.status()
        if action == "codex.login.start":
            return codex.start()
        if action in ("codex.login.poll", "codex.login.cancel"):
            return codex.poll(string(payload, "attempt", 100, required=True), cancel=action.endswith(".cancel"))
        operation = {"codex.quotas": codex.quotas, "codex.disconnect": codex.disconnect}.get(action)
        if operation is None:
            raise KeyError("Codex route not found.")
        return operation(string(payload, "account_id", 128, required=True))

    def _providers(self, action, payload):
        if action == "providers.list":
            return self.external_providers.list_all(self.google)
        if action == "providers.save":
            return self.external_providers.save_provider(payload)
        if action == "providers.delete":
            return self.external_providers.delete_provider(string(payload, "id", 128, required=True))
        if action == "providers.fetch_models":
            return self.external_providers.fetch_models_for(payload)
        if action == "providers.reasoning":
            return self.external_providers.detect_reasoning(string(payload, "provider_id", 128, required=True),
                                                            string(payload, "model", 240, required=True))
        if action == "providers.select":
            scope = string(payload, "scope", 16, required=True)
            return self.external_providers.select_model(scope, payload, self.google)
        if action == "providers.favorite":
            return self.external_providers.toggle_favorite(
                string(payload, "provider_id", 128, required=True),
                string(payload, "model_id", 240, required=True),
            )
        raise KeyError("Provider route not found.")

    def _models_dev(self, action, payload):
        if action == "models_dev.status":
            return self.models_dev.status()
        if action == "models_dev.sync":
            return self.models_dev.sync(force=bool(payload.get("force", True)))
        if action == "models_dev.providers":
            if not self.models_dev.status()["ready"] and payload.get("auto_sync", True):
                try:
                    self.models_dev.sync(force=False)
                except BridgeError:
                    pass
            query = string(payload, "query", 120) or ""
            only_with_api = bool(payload.get("only_with_api", True))
            limit = int(number(payload, "limit", minimum=1, maximum=400, default=120))
            return {
                "providers": self.models_dev.list_providers(
                    query=query,
                    only_with_api=only_with_api,
                    limit=limit,
                ),
                "status": self.models_dev.status(),
            }
        if action == "models_dev.lookup":
            model_id = string(payload, "model", 240, required=True)
            provider_id = string(payload, "provider_id", 128) or None
            base_url = string(payload, "base_url", 500) or None
            provider_name = string(payload, "provider_name", 120) or None
            return {
                "model": self.models_dev.lookup_model(
                    model_id,
                    provider_id=provider_id,
                    base_url=base_url,
                    provider_name=provider_name,
                ),
                "status": self.models_dev.status(),
            }
        raise KeyError("Route models.dev not found.")

    def _chat_workspace(self, action, payload):
        if not self.workspace:
            raise BridgeError(503, "workspace_unavailable", "Local workspace unavailable.")
        if action == "chat.folders":
            return self.workspace.chat_folders(string(payload, "path", 2048) or "",
                                               string(payload, "query", 200) or "",
                                               string(payload, "cursor", 64))
        if action == "chat.folder.create":
            return self.workspace.create_chat_folder(string(payload, "path", 2048) or "", string(payload, "name", 120, required=True))
        session_id = string(payload, "session_id", 128) or None
        if action == "chat.preview":
            return self.workspace.loopback_preview(payload)
        if action == "chat.folder.open":
            folder = self.workspace.focus_chat_folder(string(payload, "path", 2048, required=True))
            return {"session": self.store.folder_session(folder)}
        if action == "chat.focus":
            path = string(payload, "path", 2048) or ""
            if not path and not session_id:
                raise ValueError("Choose a folder for the conversation.")
            folder = self.workspace.focus_chat_folder(path) if path else None
            return {"session": self.store.focus_session(payload, folder)}
        project_id = string(payload, "project_id", 128) or None
        with self.store.database() as db:
            session = self.store._session(db, session_id, project_id, "") if session_id else {}
            project_id = session.get("project_id", project_id)
            project = self.store.project(db, project_id) if project_id else None
        if project and (project["archived"] or project["permissions"]["mode"] == "observer"):
            raise PermissionError("The project does not have permission to run code.")
        workspace = session.get("focus_workspace") or (project["root"] if project else next(iter(self.workspace.roots)))
        path = project["path"] if project and not session.get("focus_workspace") else ""
        if not workspace:
            raise Conflict("Link an environment to the project or choose a folder for the conversation.")
        return self.workspace.run_chat_code(workspace, path, payload)

    def session_scope(self, db, session):
        project = self.store.project(db, session["project_id"]) if session["project_id"] else None
        workspace = session.get("focus_workspace")
        if workspace:
            return workspace, "", session["id"]
        if project and project["root"]:
            return project["root"], project["path"], session["id"]
        return None

    def _memory(self, action, payload):
        if not self.memory:
            raise BridgeError(503, "memory_unavailable", "Órbita memory is unavailable.")
        session_id = string(payload, "session_id", 128)
        scope = None
        if session_id:
            with self.store.database() as db:
                scope = self.session_scope(db, self.store._session(db, session_id, None, ""))
        name = self.memory.scope(*scope[:2]) if scope else "chat"
        return self.memory.manage(name, action, payload, self.store.retired())

    def restore_rounds(self, session, jobs):
        if session["type"] != "dev" or not jobs:
            return
        if not self.checkpoints:
            raise Conflict("The project folder must be available to restore the round.")
        with self.store.database() as db:
            scope = self.session_scope(db, session)
            records = [self.store.get_job(db, job) for job in jobs]
            if session["project_id"]:
                project = self.store.project(db, session["project_id"])
                if project["permissions"]["mode"] == "observer":
                    raise PermissionError("The project is in observer mode.")
        if not scope:
            raise Conflict("Select the original folder for this round.")
        with self.workspace.connection() as db:
            # Rounds from older bridges kept checkpoint IDs in the tool results.
            for record in records:
                history = json.loads(record["payload"]).get("agent", {}).get("history", [])
                for item in history:
                    if item.get("type") != "function_call_output":
                        continue
                    result = json.loads(item["output"])
                    checkpoint = result.get("checkpoint_id") if isinstance(result, dict) else None
                    if checkpoint:
                        db.execute("INSERT OR IGNORE INTO agent_checkpoint_round VALUES (?,?)", (checkpoint, record["id"]))
        identity = hashlib.sha256((session["id"] + ":round:" + ":".join(jobs)).encode()).hexdigest()[:24]
        plan = self.checkpoints.round_plan(scope, jobs)
        if plan["reverses"]:
            self.checkpoints.apply(scope, identity, plan)

    def _undo_round(self, payload):
        identifier = string(payload, "id", 128, required=True)
        with self.store.database(write=True) as db:
            job = self.store.get_job(db, identifier)
            session = self.store._session(db, job["session_id"], None, "")
            if session["type"] != "dev" or job["kind"] != "chat":
                raise Conflict("Choose a round of the Dev.")
            self.store.assert_idle(db, session["id"])
            self.restore_rounds(session, [identifier])
            self.store.add_event(db, identifier, "round.undone")
        return {"completed": True}

    def _checkpoint(self, action, payload):
        if not self.checkpoints:
            raise BridgeError(503, "workspace_unavailable", "Local workspace unavailable.")
        session_id = string(payload, "session_id", 128, required=True)
        with self.store.database() as db:
            session = self.store._session(db, session_id, None, "")
            project = self.store.project(db, session["project_id"]) if session["project_id"] else None
            if not session.get("focus_workspace") and not project:
                return {"items": []}
            active = db.execute(
                "SELECT 1 FROM jobs WHERE session_id=? AND state IN "
                "('queued','dispatching','running','waiting_for_approval','stopping','unknown') LIMIT 1",
                (session_id,),
            ).fetchone()
        workspace = session.get("focus_workspace")
        scope = (workspace, "", session_id) if workspace else (project["root"], project["path"], session_id)
        if not scope[0]:
            raise Conflict("The project has no linked environment.")
        if action == "chat.checkpoints":
            return {"items": self.checkpoints.list(scope)}
        if active or (project and (project["archived"] or project["permissions"]["mode"] == "observer")):
            raise Conflict("End the current run and use a project with edit permission.")
        checkpoint = string(payload, "checkpoint_id", 100, required=True)
        with self.workspace.lock:
            supplied = string(payload, "review", 64) if action == "chat.restore.apply" else None
            def identity(fingerprint):
                return hashlib.sha256(f"{session_id}:{checkpoint}:{fingerprint}".encode()).hexdigest()[:24]
            if supplied and self.checkpoints.status(scope, identity(supplied)) == "applied":
                return {"state": "completed", "checkpoint_id": identity(supplied)}
            plan = self.checkpoints.restore_plan(scope, checkpoint)
            review = hashlib.sha256(json.dumps(plan, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
            if action == "chat.restore.preview":
                return {"diff": self.checkpoints.review(plan), "review": review,
                        "paths": list(plan["changes"]), "checkpoints": len(plan["reverses"])}
            if not supplied or not hmac.compare_digest(review, supplied):
                raise Conflict("The files changed after the review. Review the restore again.")
            self.checkpoints.apply(scope, identity(review), plan)
            return {"state": "completed", "checkpoint_id": identity(review)}

    def _active_selection(self, scope="chat"):
        if scope not in {"chat", "dev"}:
            scope = "chat"
        if self.external_providers is not None:
            try:
                return self.external_providers.resolve_selection(scope, self.google)
            except BridgeError:
                pass
        if self.google is not None:
            try:
                return {"provider_id": "google", **self.google.selection()}
            except BridgeError:
                pass
        return None

    def _enrich_usage(self, usage, *, scope="chat"):
        if not isinstance(usage, dict):
            return usage
        selected = self._active_selection(scope)
        agent = getattr(self.engine, "agent", None)
        provider = getattr(agent, "provider", None) if agent else None
        model_id = (selected or {}).get("model") or usage.get("model") or getattr(provider, "model", "") or ""
        provider_id = (selected or {}).get("provider_id") or usage.get("provider_id") or ""
        limit, source = resolve_context_limit_info(
            model_id,
            external_providers=self.external_providers,
            google=self.google,
            selected=selected,
            models_dev=self.models_dev,
        )
        ctx_tokens = int(usage.get("context_tokens") or 0)
        usage["model"] = model_id
        usage["provider_id"] = provider_id
        usage["context_limit"] = limit
        usage["context_limit_source"] = source
        usage["percent"] = round(min(100.0, (ctx_tokens / limit) * 100.0), 1) if limit > 0 else 0.0
        meta = resolve_model_metadata(
            model_id,
            external_providers=self.external_providers,
            selected=selected,
            models_dev=self.models_dev,
        )
        if meta:
            model_meta = {
                "name": meta.get("name") or model_id,
                "provider_name": meta.get("provider_name") or "",
                "output_limit": meta.get("output_limit") or 0,
                "reasoning": bool(meta.get("reasoning")),
                "tool_call": bool(meta.get("tool_call")),
                "cost": dict(meta.get("cost") or {}),
            }
            last_cost = estimate_cost_usd(usage.get("last_turn"), meta)
            if last_cost is not None:
                model_meta["last_turn_cost_usd"] = last_cost
            sess = usage.get("session") or {}
            sess_cost = estimate_cost_usd({
                "input": sess.get("total_input", 0),
                "output": sess.get("total_output", 0),
                "cached": sess.get("total_cached", 0),
                "thinking": sess.get("total_thinking", 0),
            }, meta)
            if sess_cost is not None:
                model_meta["session_cost_usd"] = sess_cost
            usage["model_meta"] = model_meta
        return usage

    def _chat_usage(self, payload):
        session_id = string(payload, "session_id", 128) or ""
        scope = string(payload, "scope", 16) or ""
        if session_id:
            with self.store.database() as db:
                session = self.store._session(db, session_id, None, "")
                if not scope:
                    scope = session["type"]
        if scope not in {"chat", "dev"}:
            scope = "chat"
        usage = self.store.get_session_usage(session_id)
        return self._enrich_usage(usage, scope=scope)

    def _chat_context_limit(self, payload):
        session_id = string(payload, "session_id", 128) or ""
        scope = string(payload, "scope", 16) or ""
        if session_id and not scope:
            with self.store.database() as db:
                session = self.store._session(db, session_id, None, "")
                scope = session["type"]
        if scope not in {"chat", "dev"}:
            scope = "chat"
        selected = self._active_selection(scope)
        agent = getattr(self.engine, "agent", None)
        provider = getattr(agent, "provider", None) if agent else None
        model_id = string(payload, "model", 240) or (selected or {}).get("model") or getattr(provider, "model", "") or ""
        provider_id = string(payload, "provider_id", 128) or (selected or {}).get("provider_id") or ""
        if not model_id:
            raise ValueError("No active model to adjust the context limit.")
        raw_limit = payload.get("context_limit")
        saved_limit = self.external_providers.set_context_override(provider_id, model_id, raw_limit)
        effective_selected = dict(selected) if isinstance(selected, dict) else {}
        if provider_id:
            effective_selected["provider_id"] = provider_id
        effective_selected["model"] = model_id
        limit, source = resolve_context_limit_info(
            model_id,
            external_providers=self.external_providers,
            google=self.google,
            selected=effective_selected,
            models_dev=self.models_dev,
        )
        usage = self.store.get_session_usage(session_id)
        usage = self._enrich_usage(usage, scope=scope)
        return {
            "model": model_id,
            "provider_id": provider_id,
            "manual_limit": saved_limit,
            "context_limit": limit,
            "context_limit_source": source,
            "usage": usage,
        }

    def _chat_compact(self, payload):
        session_id = string(payload, "session_id", 128, required=True)
        scope = string(payload, "scope", 16)
        agent = getattr(self.engine, "agent", None)
        if not agent:
            raise BridgeError(503, "agent_unavailable", "The agent is unavailable on this bridge.")
        try:
            return agent.compact_session(session_id, scope=scope)
        except ProviderError as exc:
            raise BridgeError(502, "compact_failed", str(exc)) from exc

    def _voice(self, payload):
        text = string(payload, "text", 7000, required=True)
        if not self.voice_slots.acquire(blocking=False):
            raise BridgeError(429, "voice_busy", "The voice is generating other audio.")
        try:
            identifier = new_id()
            generate_voice(text, self.state / "audio" / (identifier + ".mp3"))
            return {"id": identifier, "audio_url": POST_PREFIX + "audio/" + identifier, "media_type": "audio/mpeg"}
        finally:
            self.voice_slots.release()


class LocalServer(http.server.ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, port, bridge):
        self.bridge = bridge
        super().__init__(("127.0.0.1", port), LocalRequest)

    def get_request(self):
        client, address = super().get_request()
        client.settimeout(12)
        return client, address


class LocalRequest(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *unused):
        # Paths carry run IDs and request bodies may contain personal messages.
        return

    @property
    def bridge(self):
        return self.server.bridge

    def _write_json(self, status, data):
        raw = json.dumps(data, ensure_ascii=False, allow_nan=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(raw)

    def _error(self, status, code, message):
        self._write_json(status, {"error": {"code": code, "message": message}})

    def _authorized(self):
        supplied = self.headers.get("Authorization", "").encode("utf-8")
        if not hmac.compare_digest(supplied, b"Bearer " + self.bridge.secret):
            self.close_connection = True
            self._error(401, "unauthorized", "Invalid pairing key.")
            return False
        if self.headers.get("Origin") or self.headers.get("Sec-Fetch-Site") == "cross-site":
            self.close_connection = True
            self._error(403, "forbidden_origin", "The bridge only accepts the local client.")
            return False
        return True

    def _payload(self):
        if self.headers.get_content_type() != "application/json" or self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            raise BridgeError(415, "invalid_content_type", "Envie o pedido como JSON.")
        try:
            n = int(self.headers.get("Content-Length", "-1"))
        except ValueError:
            n = -1
        path = urllib.parse.urlsplit(self.path).path
        max_bytes = 7 * 1024 * 1024 if path in {POST_PREFIX + name for name in ("files.review", "files.write", "chat", "chat.rewind", "chat.steer")} else 1024 * 1024
        if not 1 <= n <= max_bytes:
            self.close_connection = True
            raise BridgeError(413, "invalid_body_size", "Invalid order size.")
        payload = json.loads(self.rfile.read(n), parse_constant=_invalid_constant)
        if not isinstance(payload, dict):
            raise ValueError("The order must be a JSON object.")
        return payload

    def _import_file(self, target):
        self.close_connection = True
        if self.headers.get_content_type() != "application/octet-stream" or self.headers.get("Transfer-Encoding"):
            raise BridgeError(415, "invalid_content_type", "Send the file as application/octet-stream.")
        lengths = self.headers.get_all("Content-Length", [])
        if len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,19}", lengths[0]) or int(lengths[0]) > sys.maxsize:
            raise BridgeError(411, "invalid_body_size", "Provide the size of the file in bytes.")
        if not self.bridge.workspace:
            raise BridgeError(503, "workspace_unavailable", "Local workspace unavailable.")
        fields = urllib.parse.parse_qs(target.query, keep_blank_values=True, max_num_fields=3,
                                       strict_parsing=True, errors="strict")
        if set(fields) != {"workspace", "folder", "name"} or any(len(value) != 1 for value in fields.values()):
            raise ValueError("Provide the workspace, destination folder and file name.")
        return self.bridge.workspace.import_file(fields["workspace"][0], fields["folder"][0],
                                                 fields["name"][0], self.rfile, int(lengths[0]))

    def do_POST(self):
        if not self._authorized():
            return
        target = urllib.parse.urlsplit(self.path)
        path = target.path
        if not path.startswith(POST_PREFIX):
            self.close_connection = True
            self._error(404, "not_found", "Route not found.")
            return
        try:
            action = path[len(POST_PREFIX):]
            if not re.fullmatch(r"[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)*", action):
                raise KeyError("Route not found.")
            if action == "files.import":
                self._write_json(201, self._import_file(target))
                return
            if action == "files.open":
                self._open_file(self._payload())
                return
            data = self.bridge.dispatch(action, self._payload(), port=self.server.server_port)
            self._write_json(202 if action in {"chat", "chat.rewind", "tasks.create"} else 200, data)
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True
        except BridgeError as exc:
            self._error(exc.status or 503, exc.code, str(exc))
        except Conflict as exc:
            self._error(409, "conflict", str(exc))
        except PermissionError as exc:
            self._error(403, "forbidden", str(exc))
        except FileExistsError as exc:
            self._error(409, "file_exists", str(exc))
        except (FileNotFoundError, KeyError) as exc:
            self._error(404, "not_found", str(exc.args[0]) if exc.args else "Not found.")
        except (TypeError, ValueError, RecursionError) as exc:
            self._error(400, "invalid_request", str(exc)[:300])
        except Exception:
            self._error(500, "internal_error", "The local operation failed.")

    def _open_file(self, payload):
        workspace = self.bridge.workspace
        if not workspace:
            raise BridgeError(503, "workspace_unavailable", "Local workspace unavailable.")
        stream, name = workspace.open_attachment(payload)
        with stream:
            metadata = os.fstat(stream.fileno())
            if not stat.S_ISREG(metadata.st_mode):
                raise ValueError("Select a regular file.")
            remaining = metadata.st_size
            self.send_response(200)
            self.send_header("Content-Type", workspace.attachment_mime(name))
            self.send_header("Content-Length", str(remaining))
            self.send_header("X-Orbita-Filename", urllib.parse.quote(name, safe=""))
            self.end_headers()
            try:
                while remaining:
                    block = stream.read(min(remaining, 64 * 1024))
                    if not block:
                        self.close_connection = True
                        break
                    self.wfile.write(block)
                    remaining -= len(block)
            except OSError:
                self.close_connection = True

    def do_GET(self):
        if self.headers.get("Content-Length") not in (None, "0") or self.headers.get("Transfer-Encoding"):
            self.close_connection = True
        target = urllib.parse.urlsplit(self.path)
        if target.path in {START_PATH, CALLBACK_PATH} and self.command == "GET":
            self.google_browser(target)
            return
        if not self._authorized():
            return
        path = target.path
        if path == POST_PREFIX + "health":
            self._write_json(200, {"ready": True, "api_version": VERSION})
            return
        if path == POST_PREFIX + "status":
            self._write_json(200, self.bridge.dispatch("status", {}))
            return
        if path == POST_PREFIX + "chat.events":
            self._stream_chat_events(target)
            return
        match = re.fullmatch(re.escape(POST_PREFIX) + r"audio/([a-f0-9]{32})", path)
        if not match:
            self._error(404, "not_found", "Route not found.")
            return
        asset = self.bridge.state / "audio" / (match[1] + ".mp3")
        try:
            with asset.open("rb") as stream:
                self._send_audio(stream)
        except FileNotFoundError:
            self._error(404, "not_found", "Audio unavailable.")
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True

    def google_browser(self, target):
        if not self.bridge.google or self.headers.get_all("Host") != [f"127.0.0.1:{self.server.server_port}"]:
            self._error(400, "invalid_oauth_host", "Open login from Órbita on this device.")
            return
        try:
            params = urllib.parse.parse_qs(target.query, max_num_fields=20)
        except ValueError:
            self._error(400, "invalid_oauth_query", "Login return is invalid.")
            return
        states = params.get("state", [])
        if len(states) != 1 or not re.fullmatch(r"[A-Za-z0-9_-]{43}", states[0]):
            self._error(400, "invalid_oauth_state", "The login attempt is not valid.")
            return
        state = states[0]
        name = "orbita_google_" + state[:12]
        cookie_options = f"; Path={CALLBACK_PATH}; HttpOnly; SameSite=Lax"
        try:
            if target.path == START_PATH:
                url = self.bridge.google.login_url(state, self.server.server_port)
                self.send_response(303)
                self.send_header("Location", url)
                self.send_header("Set-Cookie", f"{name}={state}; Max-Age=600" + cookie_options)
                self.send_header("Cache-Control", "no-store")
                self.send_header("Referrer-Policy", "no-referrer")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            jar = SimpleCookie(self.headers.get("Cookie", ""))
            code = params.get("code", [])
            self.bridge.google.finish_login(state, code[0] if len(code) == 1 else None,
                                            jar[name].value if name in jar else None, self.server.server_port)
            message, status = "Account connected. Return to Órbita to load models and quotas.", 200
        except (BridgeError, CookieError):
            message, status = "Login was not completed. Return to Órbita to check the result.", 400
        body = message.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Set-Cookie", f"{name}=; Max-Age=0" + cookie_options)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    do_HEAD = do_GET


    def _stream_chat_events(self, target):
        params = urllib.parse.parse_qs(target.query, max_num_fields=10)
        job_id = (params.get("id") or [""])[0].strip()
        if not job_id:
            self._error(400, "invalid_request", "Enter the execution id.")
            return
        try:
            after = max(0, int((params.get("after") or ["0"])[0]))
        except ValueError:
            after = 0
        try:
            self.bridge.store.job(job_id)
        except KeyError:
            self._error(404, "not_found", "Execution not found.")
            return
        self.close_connection = True
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        if self.command == "HEAD":
            return
        terminal = {"completed", "failed", "cancelled", "interrupted", "rejected"}
        try:
            while True:
                snapshot = self.bridge.store.public_job(job_id and {"id": job_id}, after)
                for ev in snapshot.get("events") or []:
                    after = max(after, int(ev["seq"]))
                    ev_type = ev.get("type") or "message"
                    payload = ev.get("text") or ""
                    frame = f"id: {ev['seq']}\nevent: {ev_type}\ndata: {payload}\n\n".encode("utf-8")
                    self.wfile.write(frame)
                self.wfile.flush()
                if snapshot.get("state") in terminal:
                    break
                time.sleep(0.2)
        except (BrokenPipeError, ConnectionResetError, TimeoutError, OSError):
            self.close_connection = True

    def _send_audio(self, stream):
        size = os.fstat(stream.fileno()).st_size
        begin, end = 0, size - 1
        requested = self.headers.get("Range")
        if requested:
            match = re.fullmatch(r"bytes=(\d{1,12})-(\d{0,12})", requested)
            if not match or int(match[1]) >= size or (match[2] and int(match[2]) < int(match[1])):
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            begin = int(match[1])
            end = min(end, int(match[2])) if match[2] else end
        self.send_response(206 if requested else 200)
        self.send_header("Content-Type", "audio/mpeg")
        self.send_header("Cache-Control", "private, no-store")
        self.send_header("Accept-Ranges", "bytes")
        if requested:
            self.send_header("Content-Range", f"bytes {begin}-{end}/{size}")
        remaining = end - begin + 1
        self.send_header("Content-Length", str(remaining))
        self.end_headers()
        if self.command == "HEAD":
            return
        stream.seek(begin)
        while remaining:
            block = stream.read(min(remaining, 65536))
            if not block:
                break
            self.wfile.write(block)
            remaining -= len(block)


def _invalid_constant(value):
    raise ValueError(f"Invalid numeric value: {value}")


def _roots(arguments):
    result = {"launcher": Path(__file__).resolve().parent.parent}
    configured = os.environ.get("ORBITA_WORKSPACE_ROOTS")
    if configured:
        declared = json.loads(configured)
        if not isinstance(declared, dict) or not all(isinstance(v, str) for v in declared.values()):
            raise ValueError("ORBITA_WORKSPACE_ROOTS must contain identifiers and paths.")
        arguments = [f"{key}={path}" for key, path in declared.items()] + arguments
    for entry in arguments:
        name, sep, path = entry.partition("=")
        if not sep or not re.fullmatch(r"[A-Za-z0-9_-]{1,80}", name):
            raise ValueError("Use --root name=/path/to/folder.")
        location = Path(path).expanduser().resolve(strict=True)
        if not location.is_dir():
            raise ValueError("The Workspace root must be a folder.")
        result[name] = location
    return result


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    default_state = str(Path.home() / ".local/share/orbita-ide/state")
    parser.add_argument("--state", default=os.environ.get("ORBITA_STATE", default_state))
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--root", action="append", default=[])
    parser.add_argument("--google-oauth-client", default=os.environ.get("ORBITA_GOOGLE_OAUTH_CLIENT"),
                        help="OAuth Google client private file. The bridge also accepts "
                             "ORBITA_GOOGLE_CLIENT_ID e ORBITA_GOOGLE_CLIENT_SECRET.")
    parser.add_argument("--export-pairing", type=Path)
    args = parser.parse_args()
    try:
        if not 1024 <= args.port <= 65535:
            raise ValueError("Invalid local port.")
        state = Path(args.state).expanduser().resolve()
        state.mkdir(parents=True, mode=0o700, exist_ok=True)
        os.chmod(state, 0o700)
        token = secret_file(state / "bridge.token", os.environ.get("ORBITA_TOKEN"))
        if args.export_pairing:
            output = args.export_pairing.expanduser()
            atomic_private_write(output, json.dumps({
                "url": f"http://127.0.0.1:{args.port}", "token": token, "api_version": VERSION,
            }) + "\n", overwrite=False)
            print("Pairing file created at the requested path.", flush=True)
            return
        restart_requested = threading.Event()
        lock = os.open(state / "bridge.lock", os.O_NOFOLLOW | os.O_CREAT | os.O_RDWR, 0o600)
        with os.fdopen(lock, "w") as lockfile:
            try:
                fcntl.flock(lockfile, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError as exc:
                raise ValueError("The bridge is already active for this profile.") from exc
            from workspace_ops import WorkspaceOps
            google = GoogleAccounts(state, server_oauth_config(args.google_oauth_client))
            workspace = WorkspaceOps(state / "workspace", roots=_roots(args.root), chat_output=Path.home())
            provider = GoogleIDEProvider(google)
            mcp = json.loads(os.environ.get("ORBITA_MCP_SERVERS", "{}"))
            if not isinstance(mcp, dict):
                raise ValueError("ORBITA_MCP_SERVERS must be a JSON object.")
            memory = OrbitMemory(state, servers=mcp)
            models_dev = ModelsDevCatalog(state)
            models_dev.ensure_background_sync()
            external_providers = ExternalProviders(state, models_dev=models_dev)
            bridge = Bridge(state, token, workspace, google=google, memory=memory,
                            external_providers=external_providers,
                            models_dev=models_dev,
                            engine_factory=lambda store, ws: LocalEngine(
                                store, ws, provider, memory=memory,
                                external_providers=external_providers,
                                models_dev=models_dev,
                            ))
            with LocalServer(args.port, bridge) as server:
                # serve_forever's shutdown must run outside the server's own thread.
                def stop(signum, frame):
                    threading.Thread(target=server.shutdown, daemon=True).start()
                def request_restart():
                    restart_requested.set()
                    threading.Timer(0.15, server.shutdown).start()
                bridge.on_restart = request_restart
                signal.signal(signal.SIGTERM, stop)
                signal.signal(signal.SIGINT, stop)
                bridge.start()
                try:
                    print(f"Órbita at http://127.0.0.1:{args.port} · API {VERSION}", flush=True)
                    server.serve_forever(poll_interval=0.5)
                finally:
                    bridge.close()
        if restart_requested.is_set():
            os.execv(sys.executable, [sys.executable] + sys.argv)
    except (ValueError, OSError, ImportError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
