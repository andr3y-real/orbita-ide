"""Local coverage for conversation folders, code execution and runtime project rules."""

import json
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from hermes_state import Conflict
from local_engine import LocalEngine
from orbita_server import Bridge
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
        self.assertIn("Siga as instruções específicas do projeto", self.provider.instructions)
        self.assertIn("comece pelo resultado concreto", self.provider.instructions)
        self.assertEqual(self.dispatch("status")["rules_status"], "loaded")
        stored = self.bridge.store.job(job["id"])
        self.assertEqual(stored["state"], "completed")
        self.assertNotIn("Use o estilo de teste.", stored["payload"])
        self.assertNotIn("Use o estilo de teste.", stored["instructions"])

    def test_missing_rules_reports_missing_status(self):
        job = self.bridge.engine.submit("chat", {"text": "Qual estilo você usa?"})
        self.bridge.engine.agent.step(job, json.loads(job["payload"]))
        self.assertNotIn("Siga as instruções específicas do projeto", self.provider.instructions)
        self.assertEqual(self.dispatch("status")["rules_status"], "missing")

    def test_neutral_engineering_prompt_in_chat_and_dev(self):
        session = self.focus()
        dev_res = self.dispatch("chat", session_id=session["id"], type="dev", text="Crie um helper")
        dev_job = self.bridge.store.job(dev_res["id"])
        self.bridge.engine.agent.step(dev_job, json.loads(dev_job["payload"]))
        self.assertIn("agente de programação da IDE Órbita", self.provider.instructions)
        self.assertNotIn("Luna", self.provider.instructions)

        chat_res = self.dispatch("chat", type="chat", text="Oi Órbita")
        chat_job = self.bridge.store.job(chat_res["id"])
        self.bridge.engine.agent.step(chat_job, json.loads(chat_job["payload"]))
        self.assertIn("assistente de engenharia de software da Órbita IDE", self.provider.instructions)
        self.assertNotIn("Luna", self.provider.instructions)

    def test_stop_replaces_stream_with_one_persisted_reply(self):
        started, release = threading.Event(), threading.Event()
        subject = "Explique como trocar uma corda de violão."
        expected = "Parei na explicação sobre a corda do violão."
        reply_calls = []

        def turn(history, tools, instructions, emit, cancelled):
            if "tocou em Parar" in instructions:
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
                    self.assertEqual(context["pedido_interrompido"], subject)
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
