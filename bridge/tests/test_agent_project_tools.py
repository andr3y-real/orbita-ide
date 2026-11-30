"""Exercise batch review, checkpoint rollback, Git and PTY through the chat API."""

from contextlib import contextmanager
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import time
import unittest
from unittest.mock import patch

from ide_test_fixture import BROKEN, FIXED, Fixture
from test_agent_controls import ScriptedProvider, call, final
from local_engine import LocalEngine

SECOND = "currency = 'BRL'\n"


def checksum(text):
    return hashlib.sha256(text.encode()).hexdigest()


class ProjectToolsTest(unittest.TestCase):
    @contextmanager
    def fixture(self, script):
        with tempfile.TemporaryDirectory() as directory:
            provider = ScriptedProvider(script)
            fixture = Fixture(Path(directory), engine_factory=lambda store, ws: LocalEngine(store, ws, provider))
            try:
                fixture.post("projects.update", {"id": fixture.project, "permissions": {
                    "mode": "collaborative", "share_workspace_results": True,
                }})
                yield fixture
            finally:
                fixture.close()

    def chat(self, fixture, session=None):
        return fixture.post("chat", {"text": "Trabalhe no projeto de teste.", "project_id": fixture.project,
                                     "access": "manual", **({"session_id": session} if session else {})})

    def until(self, fixture, job, states):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            current = fixture.post("chat.poll", {"id": job["id"]})
            if current["state"] in states:
                return current
            if current["state"] in {"completed", "failed", "unknown", "cancelled"}:
                stored = json.loads(fixture.bridge.store.job(job["id"])["payload"])
                self.fail((current, stored["agent"]["history"][-1]))
            time.sleep(.1)
        self.fail(f"O chat não chegou a {states}")

    def approve(self, fixture, job, control):
        return fixture.post("chat.approve", {"id": job["id"], "request_id": control["request_id"]})

    def git(self, root, *args):
        return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()

    def test_terminal_preview_strips_git_color_without_changing_log(self):
        with self.fixture([
            lambda h, t: call("terminal", "run_terminal", path="", argv=[
                "printf", "    invoice.py | 158 \\033[32m++++\\033[m\\033[31m---\\033[m\\n",
            ]),
            lambda h, t: final("Fim."),
        ]) as fixture:
            job = self.chat(fixture)
            control = self.until(fixture, job, {"waiting_for_approval"})["approval"]
            self.approve(fixture, job, control)
            done = self.until(fixture, job, {"completed"})
            previews = [event["text"] for event in done["events"] if event["type"] == "workspace"]
            self.assertIn("invoice.py | 158 ++++---", previews)
            log = fixture.post("workspace.terminal.poll", {"id": done["terminal"]["id"]})
            self.assertIn("\x1b[32m++++\x1b[m\x1b[31m---\x1b[m", log["output"])

    def test_git_terminal_batch_and_restore_from_chat(self):
        def terminal(history, tools):
            state = json.loads(history[-1]["output"])
            self.assertEqual(state["branch"], "main")
            return call("terminal", "run_terminal", path="", argv=["printf", "%s\\n", "ORBITA_PTY_OK"])

        def edit(history, tools):
            result = json.loads(history[-1]["output"])
            self.assertIn("ORBITA_PTY_OK", result["output"])
            self.assertEqual(result["exit_code"], 0)
            return call("batch", "edit_files", edits=[
                {"path": "invoice.py", "text": FIXED, "version": checksum(BROKEN)},
                {"path": "currency.py", "text": SECOND, "version": ""},
            ])

        def diff(history, tools):
            self.assertTrue(json.loads(history[-1]["output"])["applied"])
            return call("diff", "git_diff", directory="", path="invoice.py", staged="false")

        def commit(history, tools):
            self.assertIn("+    return price * quantity", json.loads(history[-1]["output"])["diff"])
            return call("commit", "git_commit", directory="", message="Fix invoice", paths=["invoice.py", "currency.py"])

        def branch(history, tools):
            self.assertTrue(json.loads(history[-1]["output"])["commit"])
            return call("branch", "git_branch", directory="", name="review-invoice")

        def branches(history, tools):
            self.assertEqual(json.loads(history[-1]["output"])["branch"], "review-invoice")
            return call("branches", "git_branches", directory="")

        def switch(history, tools):
            self.assertEqual(json.loads(history[-1]["output"])["branches"], ["main", "review-invoice"])
            return call("switch", "git_switch", directory="", name="review-invoice")

        def finish(history, tools):
            self.assertEqual(json.loads(history[-1]["output"])["branch"], "review-invoice")
            return final("Lote salvo e commit local criado.")

        with self.fixture([lambda h,t: call("status", "git_status", directory=""), terminal, edit,
                           diff, commit, branch, branches, switch, finish]) as fixture:
            self.git(fixture.root, "init", "-b", "main")
            self.git(fixture.root, "config", "user.email", "fixture@example.invalid")
            self.git(fixture.root, "config", "user.name", "Fixture")
            self.git(fixture.root, "add", "invoice.py", "tests/test_invoice.py")
            self.git(fixture.root, "commit", "-m", "initial")
            job = self.chat(fixture)
            control = self.until(fixture, job, {"waiting_for_approval"})["approval"]
            self.assertIn("ORBITA_PTY_OK", control["description"])
            self.approve(fixture, job, control)
            current = self.until(fixture, job, {"waiting_for_approval"})
            self.assertTrue(current["terminal"]["id"])
            control = current["approval"]
            self.assertEqual(len(control["steps"]), 2)
            self.assertIn("currency.py", control["diff"])
            self.assertEqual((fixture.root / "invoice.py").read_text(), BROKEN)
            self.assertFalse((fixture.root / "currency.py").exists())
            self.approve(fixture, job, control)
            control = self.until(fixture, job, {"waiting_for_approval"})["approval"]
            self.assertIn("Fix invoice", control["description"])
            self.assertIn("currency.py", control["diff"])
            self.approve(fixture, job, control)
            control = self.until(fixture, job, {"waiting_for_approval"})["approval"]
            self.assertIn("Create the local branch review-invoice", control["description"])
            self.approve(fixture, job, control)
            control = self.until(fixture, job, {"waiting_for_approval"})["approval"]
            self.assertIn("Switch to local branch review-invoice", control["description"])
            self.approve(fixture, job, control)
            self.until(fixture, job, {"completed"})
            self.assertEqual(self.git(fixture.root, "branch", "--show-current"), "review-invoice")
            history = fixture.post("files.history", {"workspace": "fixture", "path": "invoice.py"})
            self.assertTrue(history["revisions"])
            commit_id = self.git(fixture.root, "rev-parse", "HEAD")
            self.assertEqual(self.git(fixture.root, "log", "-1", "--format=%s"), "Fix invoice")
            self.assertEqual(self.git(fixture.root, "rev-parse", "review-invoice"), commit_id)
            fixture.close()
            fixture.start()
            session = {"session_id": job["session_id"]}
            points = fixture.post("chat.checkpoints", session)["items"]
            self.assertEqual(len(points), 1)
            self.assertEqual(set(points[0]["paths"]), {"invoice.py", "currency.py"})
            target = {**session, "checkpoint_id": points[0]["id"]}
            review = fixture.post("chat.restore.preview", target)
            self.assertIn("/dev/null", review["diff"])
            changed = FIXED + "# alteração manual\n"
            (fixture.root / "invoice.py").write_text(changed)
            with self.assertRaisesRegex(RuntimeError, "changed"):
                fixture.post("chat.restore.apply", {**target, "review": review["review"]})
            self.assertEqual((fixture.root / "invoice.py").read_text(), changed)
            (fixture.root / "invoice.py").write_text(FIXED)
            restore = {**target, "review": review["review"]}
            first = fixture.post("chat.restore.apply", restore)
            self.assertEqual(fixture.post("chat.restore.apply", restore), first)
            self.assertEqual((fixture.root / "invoice.py").read_text(), BROKEN)
            self.assertFalse((fixture.root / "currency.py").exists())
            self.assertEqual(self.git(fixture.root, "rev-parse", "HEAD"), commit_id)

    def test_stale_batch_applies_no_other_file(self):
        def finish(history, tools):
            result = json.loads(history[-1]["output"])
            self.assertEqual(result["state"], "failed")
            self.assertIn("changed", result["error"])
            return final("As alterações do lote foram recusadas.")

        with self.fixture([lambda h,t: call("edit", "edit_files", edits=[
            {"path": "currency.py", "text": SECOND, "version": ""},
            {"path": "invoice.py", "text": FIXED, "version": checksum(BROKEN)},
        ]), finish]) as fixture:
            job = self.chat(fixture)
            aid = self.until(fixture, job, {"waiting_for_approval"})["approval"]
            changed = BROKEN + "# edição de fora\n"
            (fixture.root / "invoice.py").write_text(changed)
            self.approve(fixture, job, aid)
            self.until(fixture, job, {"completed"})
            self.assertEqual((fixture.root / "invoice.py").read_text(), changed)
            self.assertFalse((fixture.root / "currency.py").exists())

    def test_restore_an_older_point_reverts_newer_edits_to_same_files(self):
        with self.fixture([]) as fixture:
            scope = ("fixture", "", "session")
            store = fixture.bridge.checkpoints
            first = store.edit_plan(scope, [
                {"path": "invoice.py", "text": FIXED, "version": checksum(BROKEN)},
                {"path": "currency.py", "text": SECOND, "version": ""},
            ])
            store.apply(scope, "first", first)
            newer = FIXED + "# comentário\n"
            store.apply(scope, "second", store.edit_plan(scope, [
                {"path": "invoice.py", "text": newer, "version": checksum(FIXED)},
                {"path": "currency.py", "text": SECOND + "# comentário\n", "version": checksum(SECOND)},
            ]))
            rewind = store.restore_plan(scope, "first")
            self.assertEqual(rewind["reverses"], ["first", "second"])
            store.apply(scope, "restore", rewind)
            self.assertEqual((fixture.root / "invoice.py").read_text(), BROKEN)
            self.assertFalse((fixture.root / "currency.py").exists())
            self.assertTrue(all(point["state"] == "reverted" for point in store.list(scope)))

    def test_chat_cancels_an_active_terminal_process(self):
        def after_stop(history, tools):
            self.assertEqual(tools, set())
            process = fixture.post("workspace.terminal.poll", {"id": current["terminal"]["id"]})
            self.assertEqual(process["process"]["state"], "canceled")
            return final("Interrompi o comando no Terminal.")

        with self.fixture([lambda h,t: call("terminal", "run_terminal", path="", argv=["sleep", "30"]),
                           after_stop]) as fixture:
            job = self.chat(fixture)
            control = self.until(fixture, job, {"waiting_for_approval"})["approval"]
            self.approve(fixture, job, control)
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                current = fixture.post("chat.poll", {"id": job["id"]})
                if current.get("terminal"):
                    break
                time.sleep(.1)
            else:
                self.fail("Não foi possível anexar ao terminal do chat.")
            fixture.post("chat.cancel", {"id": job["id"]})
            stopped = self.until(fixture, job, {"cancelled"})
            self.assertEqual(stopped["text"], "Interrompi o comando no Terminal.")
            history = fixture.post("chat.history", {"session_id": job["session_id"]})
            self.assertEqual([item["role"] for item in history["items"]], ["user", "assistant"])
            result = fixture.post("workspace.terminal.poll", {"id": current["terminal"]["id"]})
            self.assertNotIn(result["process"]["state"], {"running", "stopping"})

    def test_partial_batch_is_rolled_back(self):
        with self.fixture([]) as fixture:
            scope = ("fixture", "", "session")
            checkpoints = fixture.bridge.checkpoints
            plan = checkpoints.edit_plan(scope, [
                {"path": "invoice.py", "text": FIXED, "version": checksum(BROKEN)},
                {"path": "currency.py", "text": SECOND, "version": ""},
            ])
            write = checkpoints.write

            def fail_second(path, snapshot):
                if path.name == "currency.py":
                    raise OSError("Simulated storage error")
                write(path, snapshot)

            with patch.object(checkpoints, "write", side_effect=fail_second):
                with self.assertRaises(OSError):
                    checkpoints.apply(scope, "one-batch", plan)
            self.assertEqual(checkpoints.status(scope, "one-batch"), "aborted")
            self.assertEqual((fixture.root / "invoice.py").read_text(), BROKEN)
            self.assertFalse((fixture.root / "currency.py").exists())


if __name__ == "__main__":
    unittest.main()
