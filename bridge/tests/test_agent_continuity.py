"""Regressions for long agent runs and their persisted progress."""

import json
from pathlib import Path
from tempfile import TemporaryDirectory
import sys
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agent_runner import AgentRunner, compact_history
from google_ide_provider import request_contents
from hermes_state import Store
from workspace_ops import WorkspaceOps, redact_terminal_output


class ContinuityTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        home = root / "home"
        home.mkdir()
        self.project = home / "site"
        self.project.mkdir()
        state = root / "runtime" / "state"
        state.mkdir(parents=True)
        self.workspace = WorkspaceOps(state, {"home": home}, chat_output=home)
        self.addCleanup(self.workspace.close)
        self.store = Store(state)
        self.session = self.store.folder_session(self.workspace.focus_chat_folder("site"))

    def submit(self, prompt):
        return self.store.create_job("chat", {"type": "dev", "text": prompt, "access": "manual",
                                             "session_id": self.session["id"]}, local=True, agent=True)

    def test_exact_search_on_file_and_range_uses_whole_file_version(self):
        text = "prefix\nNAME_VALUE=123\nNAME_OTHER=456\n"
        (self.project / "app.txt").write_text(text, encoding="utf-8")
        (self.project / "build").mkdir()
        (self.project / "build" / "generated.txt").write_text(text, encoding="utf-8")
        ws = self.session["focus_workspace"]
        hits = self.workspace.handle_task("files.search", {"path": "", "query": "NAME_VALUE", "exact": True}, ws)
        self.assertEqual([(h["path"], h["line"], h["excerpt"]) for h in hits["entries"]],
                         [("app.txt", 2, "NAME_VALUE=123")])
        hits = self.workspace.handle_task("files.search", {"path": "app.txt", "query": "OTHER", "exact": True}, ws)
        self.assertEqual(hits["entries"][0]["column"], 6)
        whole = self.workspace.handle_task("files.read", {"path": "app.txt"}, ws)
        part = self.workspace.handle_task("files.read", {"path": "app.txt", "start_line": 2, "end_line": 2}, ws)
        self.assertEqual(part["text"], "NAME_VALUE=123\n")
        self.assertEqual(part["version"], whole["version"])

    def test_continuation_reads_recorded_progress_without_replaying_actions(self):
        job = self.submit("Altere o app e compile.")
        with self.store.database(write=True) as db:
            self.store.add_event(db, job["id"], "round.edited", "checkpoint-a")
            for data in [
                {"name": "edit_file", "state": "completed", "paths": ["app.txt"]},
                {"name": "run_build", "state": "failed", "error": "SDK ausente."},
            ]:
                self.store.add_event(db, job["id"], "tool.completed", json.dumps(data))
        self.store.finish(job, "failed", error="Build pendente.")
        current = self.submit("Please continue where you left off.")
        agent = json.loads(current["payload"])["agent"]
        for fact in ("app.txt", "checkpoint-a", "SDK ausente"):
            self.assertIn(fact, agent["continuation"])
        self.assertEqual(agent["turns"], 0)
        self.assertNotIn("pending", agent)

    def test_model_can_run_beyond_previous_root_and_subagent_limits(self):
        job = self.submit("Investigue.")

        class Provider:
            def turn(self, history, tools, instructions, emit, cancelled):
                return [{"type": "message", "content": [{"type": "output_text", "text": "Terminei."}]}]

        runner = AgentRunner(self.store, self.workspace, Provider(), threading.Event())
        self.addCleanup(runner.close)
        payload = json.loads(job["payload"])
        root = payload["agent"]
        root["turns"] = 100
        self.assertTrue(runner.model_turn(job, payload, root, {"read_file"}, child=None))
        child = runner.new_subagent({"title": "Investigar", "task": "Investigue", "mode": "research"}, 0)
        child["turns"] = 100
        self.assertTrue(runner.model_turn(job, payload, child, {"read_file"}, child=child))

    def test_terminal_preserves_diagnostics_and_masks_recognizable_credentials(self):
        line = b"ORBITA_KS_PASS=sample-password\r\nArquivo SDK ausente\r\n"
        self.assertEqual(redact_terminal_output(line), b"ORBITA_KS_PASS=[oculto]\r\nArquivo SDK ausente\r\n")

    def test_recipes_for_other_projects_use_their_own_commands(self):
        (self.project / "package.json").write_text("{}", encoding="utf-8")
        self.assertEqual(self.workspace.recipe(self.project, False), ["npm", "run", "build"])
        (self.project / "gradlew").write_text("#!/bin/sh\n", encoding="utf-8")
        command = self.workspace.recipe(self.project, True)
        self.assertEqual(command[1:], [str(self.project / "gradlew"), "test"])

    def test_compaction_keeps_valid_google_tool_exchanges(self):
        history = [{"role": "user", "content": "segure este pedido"}]
        for index in range(30):
            call_id = str(index)
            history.extend([
                {"type": "function_call", "name": "read_file", "call_id": call_id, "arguments": "{}"},
                {"type": "function_call_output", "call_id": call_id, "output": json.dumps({"text": "x" * 120_000})},
            ])
        compact = compact_history(history)
        self.assertLess(len(compact), len(history))
        self.assertEqual(compact[0], history[0])
        self.assertEqual(compact[-2:], history[-2:])
        request_contents(compact)


if __name__ == "__main__":
    unittest.main()
