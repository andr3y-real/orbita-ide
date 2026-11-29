"""Tests for Claude Code parity tools: web_fetch, todo_write, cron, push_notification, worktree, Glob & Grep."""

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agent_runner import AgentRunner
from hermes_state import Store
from local_engine import LocalEngine
from web_fetch import _html_to_text, web_fetch
from workspace_ops import WorkspaceOps


class _StubProvider:
    model = "stub-model"

    def __init__(self, turns):
        self.turns = list(turns)
        self.seen = []

    def turn(self, history, tools, instructions, emit, cancelled):
        self.seen.append((history, [t["name"] for t in tools], instructions))
        return self.turns.pop(0) if self.turns else [{"type": "message", "content": [{"type": "output_text", "text": "Feito."}]}]


class ClaudeCodeToolsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.base = Path(self.tmp.name)
        self.state = self.base / "state"
        self.state.mkdir()
        self.repo = self.base / "repo"
        self.repo.mkdir()
        (self.repo / "src").mkdir()
        (self.repo / "src" / "AlphaView.java").write_text("public class AlphaView {\n  void helloWorld() {}\n}\n")
        (self.repo / "src" / "helper.py").write_text("def calc_total(a, b):\n    return a + b\n")
        subprocess.run(["git", "init", "-q"], cwd=self.repo, check=True)
        subprocess.run(["git", "config", "user.email", "test@orbita.local"], cwd=self.repo, check=True)
        subprocess.run(["git", "config", "user.name", "Test"], cwd=self.repo, check=True)
        subprocess.run(["git", "add", "."], cwd=self.repo, check=True)
        subprocess.run(["git", "commit", "-q", "-m", "init"], cwd=self.repo, check=True)
        self.workspace = WorkspaceOps(self.state / "workspace", roots={"proj": self.repo})
        self.store = Store(self.state)

    def tearDown(self):
        self.tmp.cleanup()

    def test_glob_and_ripgrep_search_features(self):
        globbed = self.workspace.handle_task("files.list", {"path": "", "glob": "*.java"}, "proj", "")
        self.assertEqual([e["name"] for e in globbed["entries"]], ["AlphaView.java"])

        files_only = self.workspace.handle_task(
            "files.search",
            {"path": "", "query": "helloWorld|calc_total", "regex": True, "output_mode": "files_with_matches"},
            "proj", "",
        )
        self.assertEqual(sorted(e["path"] for e in files_only["entries"]), ["src/AlphaView.java", "src/helper.py"])

        ci_ctx = self.workspace.handle_task(
            "files.search",
            {"path": "", "query": "HELLOWORLD", "case_insensitive": True, "glob": "*.java", "context_lines": 1},
            "proj", "",
        )
        self.assertEqual(len(ci_ctx["entries"]), 1)
        self.assertIn("context", ci_ctx["entries"][0])
        self.assertIn("public class AlphaView", ci_ctx["entries"][0]["context"])

    def test_web_fetch_blocks_private_and_extracts_html(self):
        with self.assertRaises(ValueError):
            web_fetch("http://127.0.0.1:8765/secret")
        with self.assertRaises(ValueError):
            web_fetch("file:///etc/passwd")
        title, text = _html_to_text("<html><head><title>Doc</title><style>body{}</style></head><body><h1>Olá</h1><script>evil()</script><p>Mundo</p></body></html>")
        self.assertEqual(title, "Doc")
        self.assertEqual(text, "Olá\nMundo")

    def test_todo_cron_push_and_worktree_end_to_end(self):
        self.store.projects("create", {"root": "proj", "title": "Proj", "permissions": {"mode": "autonomous"}})
        project_id = self.store.projects("list", {})["items"][0]["id"]
        self.store.agent_settings({"auto_approve": True})

        turns = [
            [
                {
                    "type": "function_call",
                    "call_id": "t1",
                    "name": "todo_write",
                    "arguments": json.dumps({
                        "todos": [
                            {"content": "Ler código", "status": "completed", "activeForm": "Lendo código"},
                            {"content": "Criar aviso", "status": "in_progress", "activeForm": "Criando aviso"},
                        ]
                    }),
                },
                {
                    "type": "function_call",
                    "call_id": "c1",
                    "name": "cron_create",
                    "arguments": json.dumps({"cron": "+10m", "prompt": "Lembrete teste", "recurring": False}),
                },
                {
                    "type": "function_call",
                    "call_id": "p1",
                    "name": "push_notification",
                    "arguments": json.dumps({"message": "Tudo pronto, papai!", "status": "proactive"}),
                },
                {
                    "type": "function_call",
                    "call_id": "w1",
                    "name": "enter_worktree",
                    "arguments": json.dumps({"directory": "", "name": "exp-ui"}),
                },
            ],
            [
                {
                    "type": "function_call",
                    "call_id": "w2",
                    "name": "exit_worktree",
                    "arguments": json.dumps({"directory": "", "name": "exp-ui", "action": "remove"}),
                },
            ],
            [{"type": "message", "content": [{"type": "output_text", "text": "Concluí tudo!"}]}],
        ]
        provider = _StubProvider(turns)
        engine = LocalEngine(self.store, self.workspace, provider)
        engine.start()
        try:
            job = engine.submit("chat", {"text": "Execute tudo", "project_id": project_id, "type": "dev", "access": "manual"})
            deadline = time.time() + 10
            while time.time() < deadline:
                cur = self.store.job(job["id"])
                if cur["state"] == "completed":
                    break
                time.sleep(0.05)
            cur = self.store.job(job["id"])
            self.assertEqual(cur["state"], "completed")
            events = self.store.public_job(cur, 0)["events"]
            self.assertTrue(any(ev["type"] == "todo.updated" for ev in events))
            crons = self.store.cron_list(cur["session_id"])
            self.assertEqual(len(crons), 1)
            self.assertEqual(crons[0]["prompt"], "Lembrete teste")
            notifs = self.store.poll_push_notifications()
            self.assertEqual(len(notifs), 1)
            self.assertEqual(notifs[0]["message"], "Tudo pronto, papai!")
            self.assertFalse((self.repo / ".orbita-worktrees" / "exp-ui").exists())
        finally:
            engine.close()


if __name__ == "__main__":
    unittest.main()
