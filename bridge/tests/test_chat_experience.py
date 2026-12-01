"""Local coverage for conversation folders, code execution and runtime project rules."""

import base64
import http.client
import io
import json
import socket
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
from urllib.parse import urlencode
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from hermes_state import Conflict
from local_engine import LocalEngine
from orbita_server import Bridge, LocalServer
from workspace_ops import WorkspaceOps


class TestProvider:
    model = "test"

    def turn(self, history, tools, instructions, emit, cancelled):
        self.instructions = instructions
        return [{"type": "message", "content": [{"type": "output_text", "text": "Ok."}]}]


class ChatExperienceTest(unittest.TestCase):
    def setUp(self):
        test_dir = tempfile.TemporaryDirectory()
        self.addCleanup(test_dir.cleanup)
        root = Path(test_dir.name)
        self.home = root / "home"
        self.home.mkdir()
        self.project = self.home / "projects" / "example"
        self.project.mkdir(parents=True)
        self.state = root / "state"
        self.state.mkdir()
        self.workspace = WorkspaceOps(self.state / "workspace", {"default": self.home / "projects"},
                                      chat_output=self.home)
        self.provider = TestProvider()
        self.rules_file = self.home / "rules-fixture.md"
        self.bridge = Bridge(self.state, "fixture-token", self.workspace,
                             engine_factory=lambda store, ws: LocalEngine(
                                 store, ws, self.provider, rules_path=self.rules_file))
        self.addCleanup(self.bridge.close)

    def dispatch(self, action, **data):
        return self.bridge.dispatch(action, data)

    def focus(self):
        return self.dispatch("chat.focus", path="projects/example")["session"]

    def wait_for_state(self, job, state):
        for _ in range(15):
            result = self.dispatch("chat.poll", id=job["id"])
            if result["state"] == state:
                return result
            self.bridge.engine._advance(self.bridge.store.job(job["id"]))
        self.fail(f"Expected {state}, got {result['state']}: {result['error']}")

    def test_quota_resume_preserves_tool_result_and_attachment(self):
        from provider_errors import ProviderQuotaError

        (self.project / "quota.txt").write_text("conteúdo de teste", encoding="utf-8")
        turns = []

        def turn(history, tools, instructions, emit, cancelled):
            turns.append((history, instructions))
            if len(turns) == 1:
                return [{"type": "function_call", "call_id": "read-once", "name": "read_file",
                         "arguments": json.dumps({"path": "quota.txt"})}]
            if len(turns) <= 3:
                raise ProviderQuotaError("429")
            return [{"type": "message", "content": [{"type": "output_text", "text": "Concluído."}]}]

        self.provider.turn = turn
        session = self.focus()["id"]
        job = self.dispatch("chat", session_id=session, type="dev", text="Leia quota.txt",
                            files=[{"name": "notes.txt", "size": 5, "content": "notas"}])
        first = self.wait_for_state(job, "paused_quota")
        self.assertEqual(len(turns), 2)
        self.assertNotIn(job["id"], {item["id"] for item in self.bridge.store.runnable(local=True)})
        self.assertEqual(self.dispatch("chat.history", session_id=session)["active_job_id"], job["id"])
        self.assertEqual(self.dispatch("chat.resume", id=job["id"], pause_id=first["pause_id"])["id"], job["id"])
        second = self.wait_for_state(job, "paused_quota")
        self.assertNotEqual(second["pause_id"], first["pause_id"])
        with self.assertRaises(Conflict):
            self.dispatch("chat.resume", id=job["id"], pause_id=first["pause_id"])
        self.dispatch("chat.resume", id=job["id"], pause_id=second["pause_id"])
        done = self.wait_for_state(job, "completed")
        self.assertEqual(done["files"], first["files"])
        self.assertEqual(len(turns), 4)
        self.assertEqual(turns[1:], [turns[1]] * 3)
        self.assertEqual(sum(item.get("type") == "function_call_output" for item in turns[1][0]), 1)
        self.assertEqual(sum(event["type"] == "tool.started" for event in done["events"]), 1)
        self.assertEqual(len(self.dispatch("chat.history", session_id=session)["items"]), 2)

    def test_quota_in_subagent_resumes_its_id_and_activity_without_replaying_tool(self):
        from provider_errors import ProviderQuotaError

        (self.project / "agent.txt").write_text("saved read", encoding="utf-8")
        child_turns = []
        sibling_turns = []

        def turn(history, tools, instructions, emit, cancelled):
            prompt = history[0].get("content")
            if prompt == "Delegate for me":
                if len(history) == 1:
                    return [{"type": "function_call", "call_id": "delegate", "name": "invoke_subagent",
                             "arguments": json.dumps({"title": "Read", "mode": "research", "task": "Read agent.txt"})},
                            {"type": "function_call", "call_id": "sibling", "name": "invoke_subagent",
                             "arguments": json.dumps({"title": "Review", "mode": "research", "task": "Review independently"})}]
                answer = "Parent finished."
            elif prompt == "Review independently":
                sibling_turns.append(prompt)
                answer = "Sibling finished."
            else:
                child_turns.append(list(history))
                if len(child_turns) == 1:
                    return [{"type": "function_call", "call_id": "child-read", "name": "read_file",
                             "arguments": json.dumps({"path": "agent.txt"})}]
                if len(child_turns) == 2:
                    raise ProviderQuotaError("429")
                answer = "Child finished."
            return [{"type": "message", "content": [{"type": "output_text", "text": answer}]}]

        def wait(job, state):
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                observed = self.dispatch("chat.poll", id=job["id"])
                if observed["state"] == state:
                    return observed
                self.bridge.engine._advance(self.bridge.store.job(job["id"]))
                time.sleep(0.01)
            self.fail(f"Expected {state}, got {observed['state']}: {observed['error']}")

        self.provider.turn = turn
        session = self.focus()["id"]
        job = self.dispatch("chat", session_id=session, type="dev", text="Delegate for me")
        paused = wait(job, "paused_quota")
        self.assertEqual(paused["subagents"][0]["state"], "paused_quota")
        self.assertEqual(paused["subagents"][1]["state"], "completed")
        child_id = paused["subagents"][0]["id"]
        detail = self.dispatch("chat.subagent.detail", id=job["id"], subagent_id=child_id)
        self.assertEqual(detail["activity"], [{"name": "read_file", "state": "completed"}])
        self.assertEqual(detail["tool_count"], 1)
        with self.assertRaises(KeyError):
            self.dispatch("chat.subagent.detail", id=job["id"], subagent_id="missing")
        self.dispatch("chat.resume", id=job["id"], pause_id=paused["pause_id"])
        done = wait(job, "completed")
        self.assertEqual(done["subagents"][0]["id"], child_id)
        self.assertEqual(child_turns[1:], [child_turns[1]] * 2)
        self.assertEqual(sibling_turns, ["Review independently"])
        detail = self.dispatch("chat.subagent.detail", id=job["id"], subagent_id=child_id)
        self.assertEqual(detail["result"], "Child finished.")
        self.assertGreater(detail["usage"]["tokens"], 0)
        self.assertTrue(detail["usage"]["estimated"])
        self.assertEqual(detail["tool_count"], 1)
        self.assertEqual(len(self.dispatch("chat.history", session_id=session)["items"]), 2)

    def test_chat_quota_resumes_the_same_message(self):
        from provider_errors import ProviderQuotaError

        turns = []

        def turn(history, tools, instructions, emit, cancelled):
            turns.append(list(history))
            if len(turns) == 1:
                raise ProviderQuotaError("429")
            return [{"type": "message", "content": [{"type": "output_text", "text": "Ok."}]}]

        self.provider.turn = turn
        job = self.dispatch("chat", type="chat", text="Oi")
        paused = self.wait_for_state(job, "paused_quota")
        self.dispatch("chat.resume", id=job["id"], pause_id=paused["pause_id"])
        self.wait_for_state(job, "completed")
        self.assertEqual(turns[0], turns[1])
        self.assertEqual([m["text"] for m in self.dispatch("chat.history", session_id=job["session_id"])["items"]],
                         ["Oi", "Ok."])

    def test_retry_resumes_same_job_after_completed_tool(self):
        from provider_errors import ProviderError

        (self.project / "retry.txt").write_text("read only once", encoding="utf-8")
        turns = []

        def turn(history, tools, instructions, emit, cancelled):
            turns.append(list(history))
            if len(turns) == 1:
                return [{"type": "function_call", "call_id": "read-once", "name": "read_file",
                         "arguments": json.dumps({"path": "retry.txt"})}]
            if len(turns) == 2:
                raise ProviderError("temporary provider failure")
            return [{"type": "message", "content": [{"type": "output_text", "text": "Concluído."}]}]

        self.provider.turn = turn
        session = self.focus()["id"]
        job = self.dispatch("chat", session_id=session, type="dev", text="Leia retry.txt")
        self.wait_for_state(job, "failed")
        retry = self.dispatch("chat", session_id=session, type="dev", text="Leia retry.txt",
                              retry_id=job["id"] + "-u", request_id="retry-safe")
        self.assertEqual(retry["id"], job["id"])
        completed = self.wait_for_state(job, "completed")
        self.assertEqual(turns[1], turns[2])
        self.assertEqual(sum(e["type"] == "tool.completed" for e in completed["events"]), 1)
        self.assertEqual([m["role"] for m in self.dispatch("chat.history", session_id=session)["items"]],
                         ["user", "assistant"])

    def test_unsafe_legacy_retry_keeps_original_job_and_message(self):
        job = self.dispatch("chat", text="Uma ação anterior")
        store = self.bridge.store
        with store.database(write=True) as db:
            store.add_event(db, job["id"], "tool.started", "ação antiga")
        store.finish(job, "interrupted")
        with self.assertRaises(Conflict):
            self.dispatch("chat", session_id=job["session_id"], text="Uma ação anterior",
                          retry_id=job["id"] + "-u")
        items = self.dispatch("chat.history", session_id=job["session_id"])["items"]
        self.assertEqual([m["id"] for m in items], [job["id"] + "-u"])

    def test_file_attachment_is_model_context_not_message_text_and_survives_retry(self):
        file = {"name": "notes.txt", "size": 14, "content": "attachment-data"}
        meta = [{"name": file["name"], "size": file["size"]}]
        first = self.dispatch("chat", text="", files=[file])
        self.assertEqual(first["prompt"], "")
        self.assertEqual(first["files"], meta)
        store = self.bridge.store
        store.finish(first, "failed", error="Falha de teste")
        retry = self.dispatch("chat", session_id=first["session_id"], text="", retry_id=first["id"] + "-u")
        self.assertEqual(retry["files"], meta)
        self.assertEqual(retry["replaces_message_id"], first["id"] + "-u")
        stored = json.loads(store.job(retry["id"])["payload"])["agent"]["history"][-1]
        self.assertEqual(stored["content"], "")
        with store.database() as db:
            self.assertIn(file["content"], store.with_model_files(db, stored)["content"])
            self.assertEqual(store.files(db, first["id"] + "-u"), [])
        store.finish(retry, "completed", "Ok.")
        history = self.dispatch("chat.history", session_id=first["session_id"])["items"]
        self.assertEqual(history[0]["text"], "")
        self.assertEqual(history[0]["files"], meta)
        followup = self.dispatch("chat", session_id=first["session_id"], text="E agora?")
        followup_history = json.loads(store.job(followup["id"])["payload"])["agent"]["history"]
        self.assertEqual(followup_history[0]["file_message_id"], retry["id"] + "-u")

    def test_chat_uploads_python_and_image_over_http(self):
        key = "fixture-token"
        with LocalServer(0, self.bridge) as server:
            thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": .05})
            thread.start()
            try:
                def post(action, data, expected=200):
                    connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=8)
                    try:
                        connection.request("POST", "/v1/orbita/" + action, json.dumps(data),
                                           {"Authorization": "Bearer " + key, "Content-Type": "application/json"})
                        response = connection.getresponse()
                        body = json.load(response)
                        self.assertEqual(response.status, expected, body)
                        return body
                    finally:
                        connection.close()
                text = "print('Olá')\n"
                file = {"name": "example.py", "size": len(text.encode()), "content": text}
                png = {"mime": "image/png", "data": (
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j9v0AAAAASUVORK5CYII=")}
                job = post("chat", {"type": "chat", "text": "", "files": [file], "images": [png]}, 202)
                self.assertEqual(job["files"], [{"name": "example.py", "size": file["size"]}])
                self.assertEqual(post("chat.image.get", {"id": job["images"][0]["id"]})["data"], png["data"])

                # Two images and a file fit the attachment limits but exceed the old HTTP limit.
                jpeg = {"mime": "image/jpeg", "data": base64.b64encode(b"\xff\xd8\xff" + b"a" * 550000).decode()}
                post("chat.steer", {"id": job["id"], "files": [file], "images": [jpeg, jpeg]})
                history = post("chat.history", {"session_id": job["session_id"]})["items"]
                self.assertEqual([len(item["images"]) for item in history], [1, 2])
                self.assertEqual([item["files"][0]["name"] for item in history], ["example.py", "example.py"])
            finally:
                server.shutdown()
                thread.join()

    def test_project_import_streams_binary_files_and_does_not_overwrite_or_publish_partial_uploads(self):
        target = self.project / "portable"
        target.mkdir()
        workspace = self.focus()["focus_workspace"]
        buffer = io.BytesIO()
        with ZipFile(buffer, "w") as archive:
            archive.writestr("item.txt", b"\x00" * (3 * 1024 * 1024))
        zip_bytes = buffer.getvalue()
        with LocalServer(0, self.bridge) as server:
            thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": .05})
            thread.start()
            try:
                def upload(name, content, *, folder="portable", declared=None, token="fixture-token"):
                    connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=8)
                    query = urlencode({"workspace": workspace, "folder": folder, "name": name})
                    try:
                        connection.request("POST", "/v1/orbita/files.import?" + query, content,
                                           {"Authorization": "Bearer " + token,
                                            "Content-Type": "application/octet-stream",
                                            "Content-Length": str(len(content) if declared is None else declared)})
                        if declared is not None:
                            connection.sock.shutdown(socket.SHUT_WR)
                        response = connection.getresponse()
                        return response.status, json.load(response)
                    finally:
                        connection.close()

                code, result = upload("cópia.zip", zip_bytes)
                self.assertEqual(code, 201, result)
                self.assertEqual(result["entry"]["path"], "portable/cópia.zip")
                self.assertEqual((target / "cópia.zip").read_bytes(), zip_bytes)
                self.assertEqual(upload("cópia.zip", b"replacement")[0], 409)
                self.assertEqual((target / "cópia.zip").read_bytes(), zip_bytes)
                self.assertEqual(upload("empty.bin", b"")[0], 201)
                self.assertEqual((target / "empty.bin").stat().st_size, 0)
                self.assertEqual(upload("partial.bin", b"part", declared=40)[0], 400)
                self.assertFalse((target / "partial.bin").exists())
                self.assertFalse(list(target.glob(".orbita-import-*")))
                self.assertEqual(upload("secret.bin", b"sample", token="invalid")[0], 401)
                self.assertEqual(upload("escape.bin", b"sample", folder="../")[0], 403)
                self.workspace.set_permission({"workspace": workspace, "path": "portable", "access": "read", "confirm": True})
                self.assertEqual(upload("blocked.bin", b"sample")[0], 403)
                self.assertFalse((target / "blocked.bin").exists())
            finally:
                server.shutdown()
                thread.join()

    def test_folder_is_scoped_to_a_single_conversation(self):
        (self.home / ".private").mkdir()
        (self.home / "link").symlink_to(self.project, target_is_directory=True)
        self.assertEqual(self.dispatch("chat.folders")["folders"], [{"name": "projects", "path": "projects"}])
        with self.assertRaises(PermissionError):
            self.dispatch("chat.focus", path="link")
        session = self.focus()
        self.assertEqual(self.dispatch("chat.history", session_id=session["id"])["session"]["focus_path"],
                         "projects/example")
        selected = {"workspace": session["focus_workspace"]}
        with self.assertRaises(PermissionError):
            self.workspace.handle("files.list", {**selected, "path": ".."})
        self.assertNotIn(session["focus_workspace"],
                         [item["id"] for item in self.workspace.list_workspaces({})["workspaces"]])
        focused = self.bridge.engine.submit("chat", {"text": "Olá", "session_id": session["id"]})
        personal = self.bridge.engine.submit("chat", {"text": "Outra conversa"})
        self.assertIn("projects/example", focused["payload"])
        self.assertNotIn("projects/example", personal["payload"])
        with self.assertRaises(Conflict):
            self.dispatch("chat.focus", session_id=session["id"], path="")

    def test_folder_create_and_search(self):
        for junk in ("__pycache__", ".git", "node_modules"):
            (self.home / "projects" / junk).mkdir(parents=True, exist_ok=True)
        created = self.dispatch("chat.folder.create", path="projects", name="nova-pasta")
        self.assertEqual(created, {"name": "nova-pasta", "path": "projects/nova-pasta"})
        self.assertTrue((self.home / "projects" / "nova-pasta").is_dir())
        listed = [item["name"] for item in self.dispatch("chat.folders", path="projects")["folders"]]
        self.assertEqual(listed, ["example", "nova-pasta"])
        found = self.dispatch("chat.folders", path="", query="nova")["folders"]
        self.assertEqual(found, [{"name": "nova-pasta", "path": "projects/nova-pasta"}])
        self.assertEqual(self.dispatch("chat.folders", path="", query="pycache")["folders"], [])
        self.assertEqual(self.dispatch("chat.folders", path="", query="node_modules")["folders"], [])
        with self.assertRaises(ValueError):
            self.dispatch("chat.folder.create", path="projects", name="nova-pasta")
        with self.assertRaises(ValueError):
            self.dispatch("chat.folder.create", path="projects", name="../fora")

    def test_new_dev_conversation_keeps_folder_and_starts_with_empty_context(self):
        first = self.focus()
        other_folder = self.home / "another" / "example"
        other_folder.mkdir(parents=True)
        other = self.dispatch("chat.folder.open", path="another/example")["session"]
        old = self.dispatch("chat", session_id=first["id"], type="dev", text="Mudança antiga")
        self.bridge.store.finish(old, "completed", "Resposta antiga")

        new = self.dispatch("chat.new", session_id=first["id"])["session"]
        self.assertNotEqual(new["id"], first["id"])
        self.assertEqual(new["focus_workspace"], first["focus_workspace"])
        self.assertEqual(new["focus_path"], first["focus_path"])
        self.assertEqual(self.dispatch("chat.history", session_id=new["id"])["items"], [])
        scoped = self.dispatch("chat.sessions", type="dev", folder_session_id=new["id"])["items"]
        self.assertEqual({item["id"] for item in scoped}, {first["id"], new["id"]})
        self.assertNotIn(other["id"], {item["id"] for item in scoped})

        fresh = self.dispatch("chat", session_id=new["id"], type="dev", text="Ajuste o botão")
        agent = json.loads(self.bridge.store.job(fresh["id"])["payload"])["agent"]
        self.assertEqual(agent["history"], [{"role": "user", "content": "Ajuste o botão"}])
        self.assertEqual(len(self.dispatch("chat.history", session_id=first["id"])["items"]), 2)
        self.assertEqual(self.dispatch("chat.history", session_id=new["id"])["session"]["title"], "Ajuste o botão")

        project = self.dispatch("projects.create", title="Projeto", root="default", path="example")
        linked = self.dispatch("chat.new", project_id=project["id"])["session"]
        self.assertEqual(linked["project_id"], project["id"])
        self.assertEqual(linked["type"], "dev")
        self.assertEqual(linked["folderPath"], "example")
        next_linked = self.dispatch("chat.new", session_id=linked["id"])["session"]
        linked_history = self.dispatch("chat.sessions", type="dev", folder_session_id=next_linked["id"])["items"]
        self.assertEqual({item["id"] for item in linked_history}, {linked["id"], next_linked["id"]})

    def test_retry_replaces_failed_message_and_reuses_pending_attempt(self):
        text = "Ajuste o botão"
        failed = self.dispatch("chat", text=text)
        self.bridge.store.finish(failed, "failed", error="Falha de teste")
        payload = {"session_id": failed["session_id"], "text": text, "retry_id": failed["id"] + "-u",
                   "request_id": "retry-fixture"}

        retried = self.dispatch("chat", **payload)
        self.assertNotEqual(retried["id"], failed["id"])
        self.assertEqual(retried["replaces_message_id"], failed["id"] + "-u")
        self.assertEqual(self.dispatch("chat", **payload)["id"], retried["id"])
        self.assertEqual(self.dispatch("chat", session_id=failed["session_id"], text=text,
                                       retry_id=retried["id"] + "-u")["id"], retried["id"])
        self.assertEqual(json.loads(self.bridge.store.job(retried["id"])["payload"])["agent"]["history"],
                         [{"role": "user", "content": text}])
        self.bridge.store.finish(retried, "completed", "Ajustei o botão.")
        history = self.dispatch("chat.history", session_id=failed["session_id"])["items"]
        self.assertEqual([(item["role"], item["text"]) for item in history],
                         [("user", text), ("assistant", "Ajustei o botão.")])

    def test_python_runs_in_selected_folder_only_after_confirmation(self):
        session = self.focus()
        input_data = {"session_id": session["id"], "language": "python",
                      "code": "import os; print(os.path.basename(os.getcwd())); "
                              "print(os.environ.get('ORBITA_GOOGLE_CLIENT_SECRET'))"}
        with self.assertRaises(PermissionError):
            self.dispatch("chat.code.run", **input_data)
        with patch.dict("os.environ", {"ORBITA_GOOGLE_CLIENT_SECRET": "fixture-only"}):
            run = self.dispatch("chat.code.run", **input_data, confirm=True)["process"]
        deadline = time.monotonic() + 5
        result = {}
        while time.monotonic() < deadline:
            result = self.dispatch("workspace.terminal.poll", id=run["id"])
            if result["process"]["state"] == "succeeded":
                break
            time.sleep(0.04)
        self.assertEqual(result["process"]["state"], "succeeded")
        self.assertEqual(result["output"].splitlines(), ["example", "None"])

    def test_rules_loaded_at_runtime_without_saving_it_in_job(self):
        self.assertEqual(self.dispatch("status")["rules_status"], "awaiting_turn")
        self.rules_file.write_text("Use o estilo de teste.\n", encoding="utf-8")
        job = self.bridge.engine.submit("chat", {"text": "Olá"})
        self.bridge.engine.agent.step(job, json.loads(job["payload"]))
        self.assertIn("Use o estilo de teste.", self.provider.instructions)
        self.assertIn("Follow the project-specific instructions", self.provider.instructions)
        self.assertIn("Start with the concrete result", self.provider.instructions)
        self.assertEqual(self.dispatch("status")["rules_status"], "loaded")
        stored = self.bridge.store.job(job["id"])
        self.assertEqual(stored["state"], "completed")
        self.assertNotIn("Use o estilo de teste.", stored["payload"])
        self.assertNotIn("Use o estilo de teste.", stored["instructions"])

    def test_missing_rules_reports_missing_status(self):
        job = self.bridge.engine.submit("chat", {"text": "Qual estilo você usa?"})
        self.bridge.engine.agent.step(job, json.loads(job["payload"]))
        self.assertNotIn("Follow the project-specific instructions", self.provider.instructions)
        self.assertEqual(self.dispatch("status")["rules_status"], "missing")

    def test_neutral_engineering_prompt_in_chat_and_dev(self):
        session = self.focus()
        dev_res = self.dispatch("chat", session_id=session["id"], type="dev", text="Crie um helper")
        dev_job = self.bridge.store.job(dev_res["id"])
        self.bridge.engine.agent.step(dev_job, json.loads(dev_job["payload"]))
        self.assertIn("Órbita IDE coding agent.", self.provider.instructions)
        self.assertNotIn("Luna", self.provider.instructions)

        chat_res = self.dispatch("chat", type="chat", text="Oi Órbita")
        chat_job = self.bridge.store.job(chat_res["id"])
        self.bridge.engine.agent.step(chat_job, json.loads(chat_job["payload"]))
        self.assertIn("Órbita IDE software engineering assistant.", self.provider.instructions)
        self.assertIn("respond in the language the user is using", self.provider.instructions)
        self.assertNotIn("Luna", self.provider.instructions)

    def test_stop_replaces_stream_with_one_persisted_reply(self):
        started, release = threading.Event(), threading.Event()
        subject = "Explique como trocar uma corda de violão."
        expected = "Parei na explicação sobre a corda do violão."
        reply_calls = []

        def turn(history, tools, instructions, emit, cancelled):
            if "tapped Stop" in instructions:
                reply_calls.append((json.loads(history[-1]["content"]), tools))
                if len(reply_calls) == 1:
                    return []
                return [{"type": "message", "content": [{"type": "output_text", "text": expected}]}]
            emit("Resposta parcial")
            started.set()
            if not release.wait(10):
                raise AssertionError("O teste não liberou o provedor.")
            self.assertTrue(cancelled())
            return [{"type": "message", "content": [{"type": "output_text", "text": "Resposta tardia"}]}]

        with patch.object(self.provider, "turn", turn):
            job = self.dispatch("chat", text=subject)
            self.bridge.start()
            try:
                self.assertTrue(started.wait(5))
                self.assertEqual(self.dispatch("chat.poll", id=job["id"])["stream_text"], "Resposta parcial")
                stopped = self.dispatch("chat.cancel", id=job["id"])
                deadline = time.monotonic() + 8
                while stopped["state"] == "stopping" and time.monotonic() < deadline:
                    time.sleep(.03)
                    stopped = self.dispatch("chat.poll", id=job["id"])
                self.assertEqual(stopped["state"], "cancelled")
                self.assertEqual(stopped["text"], expected)
                self.assertEqual(self.dispatch("chat.cancel", id=job["id"])["text"], expected)
                self.assertEqual(len(reply_calls), 2)
                for context, tools in reply_calls:
                    self.assertEqual(context["interrupted_request"], subject)
                    self.assertEqual(tools, [])
            finally:
                release.set()
            self.bridge.engine.close()

        history = self.dispatch("chat.history", session_id=job["session_id"])
        self.assertIsNone(history["active_job_id"])
        self.assertEqual([(item["role"], item["text"]) for item in history["items"]],
                         [("user", subject), ("assistant", expected)])
        next_job = self.dispatch("chat", session_id=job["session_id"], text="Pode continuar")
        agent = json.loads(self.bridge.store.job(next_job["id"])["payload"])["agent"]
        self.assertEqual(agent["history"][-2], {"role": "assistant", "content": stopped["text"]})


if __name__ == "__main__":
    unittest.main()
