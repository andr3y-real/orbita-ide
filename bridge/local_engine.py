"""Run explicitly selected workspace jobs using Órbita's durable store."""

from concurrent.futures import ThreadPoolExecutor
import json
import threading
import time

from agent_runner import AgentRunner, PARALLEL_SUBAGENTS
from hermes_state import Conflict, TERMINAL, waiting_for_stop_reply
from local_services import BridgeError
from workspace_runner import WorkspaceRunner

STOP_REPLY_TIMEOUT = 20
STOP_REPLY_WORKERS = 2


class LocalEngine(WorkspaceRunner):
    def __init__(self, store, workspace, provider=None, *, rules_path=None, memory=None, external_providers=None, models_dev=None):
        self.store = store
        self.workspace = workspace
        self.external_providers = external_providers
        self.restore_rounds = None
        self.health = {"online": True, "model": "", "provider_ready": "credentials_pending",
                       "agent_ready": False, "workspace_ready": workspace is not None}
        self.closed = threading.Event()
        self.nudge = threading.Event()
        self.agent = (AgentRunner(store, workspace, provider, self.closed,
                                  rules_path=rules_path, memory=memory,
                                  external_providers=external_providers,
                                  models_dev=models_dev)
                      if provider else None)
        if self.agent:
            self.agent.monitors.wake = self.wake
            self.health["parallel_subagents"] = PARALLEL_SUBAGENTS
            if hasattr(provider, "selection"):
                self.health.update(provider_ready="google", agent_ready=False)
            else:
                self.health.update(model=provider.model, provider_ready="test", agent_ready=True)
        self.pool = ThreadPoolExecutor(max_workers=3, thread_name_prefix="orbita-job")
        self.stop_reply_pool = ThreadPoolExecutor(max_workers=STOP_REPLY_WORKERS,
                                                  thread_name_prefix="orbita-stop-reply")
        self.scheduler = threading.Thread(target=self._schedule, name="orbita-local", daemon=True)

    def start(self):
        self.scheduler.start()

    def close(self):
        self.closed.set()
        self.wake()
        if self.scheduler.ident is not None:
            self.scheduler.join()
        self.pool.shutdown(wait=True, cancel_futures=True)
        self.stop_reply_pool.shutdown(wait=True, cancel_futures=True)
        if self.agent:
            self.agent.close()

    def wake(self):
        self.nudge.set()

    def include_workspace_result(self, policy):
        return True

    def submit(self, kind, payload):
        if kind != "task" or not ("operation" in payload or "steps" in payload):
            if not self.agent:
                raise BridgeError(503, "agent_credentials_pending",
                                  "The agent is disconnected. Workspace supports local actions.")
            provider = self.agent.provider
            scope = "dev" if (payload.get("type") == "dev" or (payload.get("type") is None and payload.get("project_id"))) else "chat"
            if self.external_providers is not None:
                selection = self.external_providers.resolve_selection(scope, getattr(provider, "accounts", None))
            else:
                selection = provider.selection() if hasattr(provider, "selection") else None
            previous_message = payload.get("rewind_id") or payload.get("retry_id")
            is_google = bool(selection and selection.get("provider_id", "google") == "google")
            if (is_google and hasattr(provider, "accounts") and hasattr(provider.accounts, "vision_selection")
                    and (payload.get("images") or previous_message)):
                use_vision = bool(payload.get("images"))
                if not use_vision and isinstance(previous_message, str) and "images" not in payload:
                    with self.store.database() as db:
                        use_vision = bool(self.store.media(db, previous_message))
                if use_vision:
                    selection = provider.accounts.vision_selection(selection)
            job = self.store.create_job(kind, payload, local=True, agent=True, selected_provider=selection,
                                        restore=self.restore_rounds)
            self.wake()
            return job
        if self.workspace is None:
            raise BridgeError(503, "workspace_unavailable", "Local workspace unavailable.")
        steps = payload.get("steps") if "steps" in payload else [payload.get("operation")]
        if not isinstance(steps, list) or not steps or steps == [None]:
            raise ValueError("Choose at least one local action.")
        job = self.store.create_job(kind, payload, local=True)
        self.wake()
        return job

    def _schedule(self):
        active = {}
        stop_replies = {}
        next_cron_check = 0.0
        while not self.closed.is_set():
            self._schedule_stop_replies(stop_replies)
            moment = time.monotonic()
            if moment >= next_cron_check:
                next_cron_check = moment + 5.0
                self._dispatch_due_crons()
            for identifier, future in list(active.items()):
                if future.done():
                    del active[identifier]
            for job in self.store.runnable(local=True, limit=-1):
                if len(active) >= 3 or self.closed.is_set():
                    break
                if job["id"] not in active and (not self.agent or self.agent.runnable(job)):
                    active[job["id"]] = self.pool.submit(self._advance, job)
            self.nudge.wait(0.35)
            self.nudge.clear()

    def _dispatch_due_crons(self):
        try:
            due = self.store.due_crons()
        except Exception:
            return
        for item in due:
            try:
                self.submit("chat", {
                    "session_id": item["session_id"],
                    "input": f"[Scheduled task {item['id']} ({item['cron_expr']})]\n{item['prompt']}",
                    "mode": "chat",
                })
            except Exception:
                try:
                    self.store.create_push_notification(
                        item["session_id"],
                        item["prompt"][:220],
                        title="Órbita reminder",
                        status="proactive",
                    )
                except Exception:
                    pass

    def _schedule_stop_replies(self, active):
        for identifier, future in list(active.items()):
            if future.done():
                del active[identifier]
        if not self.agent or len(active) >= STOP_REPLY_WORKERS:
            return
        for job in self.store.pending_stop_replies():
            identifier = job["id"]
            if identifier not in active:
                active[identifier] = self.stop_reply_pool.submit(self._reply_after_stop, job)
                if len(active) >= STOP_REPLY_WORKERS:
                    break

    def _reply_after_stop(self, job):
        try:
            text = self.agent.stop_reply(job, time.time() + STOP_REPLY_TIMEOUT)
        except Exception:
            text = ""
        if self.closed.is_set():
            return
        if text:
            self.store.finish_stop_reply(job["id"], text)
        else:
            failures = json.loads(job["upstream_data"]).get("failures", 0) + 1
            delay = min(60, 2 ** min(failures, 6))
            self.store.defer_stop_reply(job["id"], failures, time.time() + delay)
        self.wake()

    def _advance(self, job):
        try:
            job = self.store.job(job["id"])
            if job["state"] in TERMINAL or job["state"] in {"waiting_for_approval", "paused_quota", "unknown"} or waiting_for_stop_reply(job):
                return
            payload = json.loads(job["payload"])
            if job["cancel_requested"] and not payload.get("in_flight"):
                if self.agent:
                    self.agent.discard_subagent_turns(job["id"])
                self.store.finish(job, "cancelled")
                return
            if "agent" in payload:
                if self.agent:
                    self.agent.step(job, payload)
                return
            if self._workspace_step(job, payload):
                return
            results = []
            for item in payload["results"]:
                detail = item["detail"]
                results.append(f'{item["action"]} · Completed' + (f"\n{detail}" if detail and detail != "{}" else ""))
            self.store.finish(job, "completed", "\n\n".join(results))
        except (KeyError, ValueError, PermissionError, FileNotFoundError) as exc:
            if self.agent:
                self.agent.discard_subagent_turns(job["id"])
            self.store.finish(job, "failed", error=str(exc))
        except Exception:
            if self.agent:
                self.agent.discard_subagent_turns(job["id"])
            # Preserve the in-flight marker when storage or a side effect may have failed.
            job = self.store.job(job["id"])
            state = "unknown" if json.loads(job["payload"]).get("in_flight") else "failed"
            message = "Failed to run the local task."
            if state == "unknown":
                self.store.snapshot(job, state, {"error": message})
            else:
                self.store.finish(job, state, error=message)

        finally:
            if self.agent and self.agent.monitors.active(job["id"]) and self.store.job(job["id"])["state"] in TERMINAL:
                self.agent.monitors.stop(job["id"], reason="Execution ended.")

    def decide(self, job, data, approved):
        if not json.loads(job["payload"]).get("local"):
            raise Conflict("The decision belongs to a previous execution.")
        if "agent" in json.loads(job["payload"]):
            if not self.agent:
                raise Conflict("Start the test provider to resume the conversation.")
            result = self.agent.decide(job, data, approved)
        else:
            result = self.store.decide_local(job["id"], approved)
        self.wake()
        return result

    def cancel(self, job):
        if self.agent:
            self.agent.monitors.stop(job["id"], reason="Execution cancelled.")
        if job["state"] in TERMINAL:
            return job
        if job["state"] == "unknown" or not json.loads(job["payload"]).get("local"):
            return self.store.finish(job, "interrupted", error="Execution terminated without resubmission.")
        result = self.store.request_cancel(job["id"], local=True)
        if self.agent:
            self.agent.discard_subagent_turns(job["id"])
        self.wake()
        return result
