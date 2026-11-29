"""Approved workspace execution shared by the local scheduler and old fixtures."""

import json

from hermes_state import READ_ONLY_ACTIONS, operation_policy


class WorkspaceRunner:
    def _workspace_step(self, job, payload):
        if not self.workspace:
            raise ValueError("O Workspace local não está disponível.")
        index = payload["next_step"]
        if index >= len(payload["steps"]):
            return False
        if payload.get("in_flight"):
            return self._resume_workspace(job, payload)
        if job["cancel_requested"]:
            self.store.finish(job, "cancelled")
            return True
        step = payload["steps"][index]
        with self.store.database() as db:
            project = self.store.project(db, job["project_id"]) if job["project_id"] else None
        if project and (project["archived"] or project["root"] != payload["workspace_id"]
                        or project["path"] != payload["project_path"]):
            raise PermissionError("O Workspace do projeto mudou durante a tarefa.")
        policy = operation_policy(project, payload)
        action = step["action"]
        if policy["mode"] == "observer" and action not in READ_ONLY_ACTIONS:
            raise PermissionError("O projeto está no modo observador.")
        permission = payload.get("approved") or (
            policy["mode"] == "observer" and action in READ_ONLY_ACTIONS
            or policy["mode"] == "autonomous" and action in policy["allowed_actions"]
        )
        if not permission:
            self.store.snapshot(job, "waiting_for_approval", {})
            return True
        self.workspace.authorize_task(action, step.get("payload", {}), payload["workspace_id"],
                                      payload["project_path"])
        # The durable marker prevents repeating a write with an unknown outcome after a crash.
        payload["in_flight"] = {"action": action}
        if not self.store.begin_workspace(job, payload, action):
            return True
        try:
            result = self.workspace.handle_task(action, step.get("payload", {}), payload["workspace_id"],
                                                payload["project_path"],
                                                publish_chat=bool(payload.get("chat_access") and not job["project_id"]))
        except (KeyError, FileNotFoundError, PermissionError, ValueError):
            payload.pop("in_flight", None)
            self.store.update_workspace(job, payload, note=f"Falha · {action}")
            raise
        proc = result.get("process") if isinstance(result.get("process"), dict) else result
        proc_id = proc.get("id") or proc.get("process_id")
        if action.startswith(("workspace.build.", "workspace.test.")) and proc_id:
            payload["in_flight"]["process_id"] = proc_id
            self.store.update_workspace(job, payload)
        else:
            detail = self._workspace_result(result) if self.include_workspace_result(policy) else None
            self._settle_workspace_step(job, payload, action, detail=detail)
        return True

    def _resume_workspace(self, job, payload):
        step = payload["in_flight"]
        process_id = step.get("process_id")
        if not process_id:
            self.store.snapshot(job, "unknown", {"workspace": True, "action": step["action"]})
            return True
        result = self.workspace.handle("workspace.terminal.poll", {"id": process_id, "cursor": step.get("cursor", 0)})
        proc = result.get("process") if isinstance(result.get("process"), dict) else result
        status = proc.get("state") or proc.get("status")
        if result.get("output"):
            step["cursor"] = result.get("cursor", step.get("cursor", 0))
            self.store.update_workspace(job, payload, note=str(result["output"])[-4000:])
        if status in {"failed", "error", "interrupted", "stopped", "cancelled", "canceled"}:
            self.store.finish(job, "cancelled" if job["cancel_requested"] else "failed",
                              error=f"Processo local encerrou com estado {status}.")
        elif status in {"complete", "completed", "finished", "exited", "succeeded"}:
            code = proc.get("exit_code", proc.get("returncode", 0))
            if code not in (0, None):
                self.store.finish(job, "failed", error=f"Processo local retornou código {code}.")
            else:
                detail = None
                with self.store.database() as db:
                    project = self.store.project(db, job["project_id"])
                if self.include_workspace_result(project["permissions"]):
                    detail = self._workspace_result({"items": [proc], "text": result.get("output", "")})
                self._settle_workspace_step(job, payload, step["action"], detail=detail)
        elif job["cancel_requested"] and status not in {"stopping", None}:
            self.workspace.handle("workspace.terminal.stop", {"id": process_id})
        return True

    def include_workspace_result(self, policy):
        return policy["share_workspace_results"]

    @staticmethod
    def _workspace_result(result):
        selected = {key: result[key] for key in ("items", "entries", "text", "matches", "count", "path") if key in result}
        # Capture bounded local results only for projects that explicitly opt in.
        return json.dumps(selected, ensure_ascii=False, default=str)[:12000]

    def _settle_workspace_step(self, job, payload, action, *, detail=None):
        payload.pop("in_flight", None)
        payload["next_step"] += 1
        payload["results"].append({"action": action, "state": "completed", "detail": detail})
        self.store.update_workspace(job, payload, note=f"Concluído · {action}")
