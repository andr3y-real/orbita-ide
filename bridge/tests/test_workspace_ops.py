import base64
from pathlib import Path
import os
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
from zipfile import ZipFile, ZipInfo

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from workspace_ops import WorkspaceOps, move_without_overwrite, public_addresses, public_connect


class WorkspaceTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.root = self.base / "work"
        self.root.mkdir()
        self.workspace = WorkspaceOps(self.base / "state", {"launcher": self.root})
        self.addCleanup(self.workspace.close)

    def call(self, action, **payload):
        return self.workspace.handle(action, payload)

    def wait(self, identity, states=None):
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            result = self.call("workspace.terminal.poll", id=identity)
            if (states and result["process"]["status"] in states) or (not states and result["done"]):
                return result
            time.sleep(0.08)
        self.fail(f"Process did not finish within test timeout: {result}")

    def git(self, *args, cwd=None):
        return subprocess.run(["git", "-C", str(cwd or self.root), *args],
                              check=True, capture_output=True, text=True).stdout.strip()

    def setup_git(self):
        self.git("init", "-b", "main")
        self.git("config", "user.name", "Orbita Test")
        self.git("config", "user.email", "orbita@example.invalid")
        for name in ("letter.txt", "second.txt"):
            (self.root / name).write_text("before\n", encoding="utf-8")
        self.git("add", ".")
        self.git("commit", "-m", "Initial version")

    def test_changes_are_scoped_and_audited(self):
        self.call("files.mkdir", path="book")
        self.call("files.write", path="book/chapter.md", text="Um poema com árvores e insetos.\n")
        self.call("files.favorite", path="book/chapter.md", favorite=True)
        self.assertEqual(self.call("files.list", filter="favorites")["entries"][0]["path"], "book/chapter.md")
        self.assertEqual(self.call("files.search", query="Aquele poema sobre árvores")["entries"][0]["path"], "book/chapter.md")
        with self.assertRaises(PermissionError):
            self.call("files.write", path="book/chapter.md", text="Replace")
        previous = self.call("files.write", path="book/chapter.md", text="Final.\n", confirm=True)["revision"]
        self.assertIn("+Final.", self.call("files.diff", id=previous)["diff"])
        self.call("files.restore", id=previous, confirm=True)
        self.assertIn("árvores", self.call("files.read", path="book/chapter.md")["text"])
        upload = self.call("files.attachment", path="book/chapter.md")
        self.assertIn("insetos", base64.b64decode(upload["data"]).decode("utf-8"))
        trashed = self.call("files.trash", path="book/chapter.md", confirm=True)["id"]
        self.assertFalse((self.root / "book/chapter.md").exists())
        self.assertEqual(self.call("files.trash.list")["revisions"][0]["id"], trashed)
        self.call("files.restore", id=trashed, confirm=True)
        self.assertEqual(self.call("files.trash.list")["revisions"], [])
        self.workspace.handle_task("files.write", {"path": "agent.md", "text": "Birds"}, "launcher", "book")
        self.assertEqual(self.call("workspace.audit")["activity"][0]["actor"], "assistant")
        self.assertTrue((self.root / "book/agent.md").is_file())
        with self.assertRaises(PermissionError):
            self.workspace.authorize_task("files.read", {"path": "../note.md"}, "launcher", "book")
        with self.assertRaises(PermissionError):
            self.workspace.authorize_task("workspace.terminal.start", {}, "launcher", "book")

    def test_permission_and_path_restrictions(self):
        outside = self.base / "outside"
        outside.mkdir()
        (outside / "blocked.txt").write_text("private", encoding="utf-8")
        (self.root / "shortcut").symlink_to(outside, target_is_directory=True)
        (self.root / ".env").write_text("secret=fixture\n", encoding="utf-8")
        self.assertFalse(self.call("files.list")["entries"])
        self.assertFalse(self.call("files.search", query="private")["entries"])
        for location in ("../outside/blocked.txt", "shortcut/blocked.txt", ".env"):
            with self.subTest(location=location), self.assertRaises(PermissionError):
                self.call("files.read", path=location)
        with self.assertRaises(PermissionError):
            self.call("workspace.create", name="Blocked", path=str(outside))
        self.call("workspace.update", mode="observer", confirm=True)
        self.assertEqual(self.call("workspace.overview")["workspaces"][0]["mode"], "observer")
        with self.assertRaises(PermissionError):
            self.call("workspace.terminal.start")
        with self.assertRaises(PermissionError):
            self.call("files.write", path="new.txt", text="blocked")
        with self.assertRaises(PermissionError):
            self.call("workspace.update", mode="autonomous")

    def test_private_folder_is_hidden_from_assistant_reads_and_search(self):
        for directory in ("visible", "private", "local"):
            self.call("files.mkdir", path=directory)
            self.call("files.write", path=f"{directory}/note.md", text="Teste de privacidade.")
        self.call("files.permissions.set", path="private", access="private", confirm=True)
        self.call("files.permissions.set", path="local", access="read", localOnly=True, confirm=True)
        self.call("files.permissions.set", path="visible", access="read", confirm=True)
        self.assertEqual(len(self.call("files.list")["entries"]), 3)
        visible = self.workspace.handle_task("files.list", {}, "launcher")["entries"]
        self.assertEqual([entry["path"] for entry in visible], ["visible"])
        matched = self.workspace.handle_task("files.search", {"query": "privacidade"}, "launcher")["entries"]
        self.assertEqual([entry["path"] for entry in matched], ["visible/note.md"])
        for path in ("private/note.md", "local/note.md"):
            with self.assertRaises(PermissionError):
                self.workspace.handle_task("files.read", {"path": path}, "launcher")
        with self.assertRaises(PermissionError):
            self.workspace.handle_task("files.write", {"path": "visible/note.md", "text": "Não."}, "launcher")
        self.call("files.move", path="private", destination="personal", confirm=True)
        with self.assertRaises(PermissionError):
            self.workspace.handle_task("files.read", {"path": "personal/note.md"}, "launcher")
        self.call("files.permissions.delete", path="personal", confirm=True)
        self.assertIn("privacidade", self.workspace.handle_task("files.read", {"path": "personal/note.md"}, "launcher")["text"])

    def test_archives_list_extract_and_reject_outside(self):
        self.call("files.mkdir", path="notes")
        self.call("files.write", path="notes/backup.txt", text="text")
        self.call("files.archive", paths=["notes"], destination="backup.zip")
        self.assertEqual(self.call("files.archive.list", path="backup.zip")["entries"][0]["path"], "notes/backup.txt")
        self.call("files.extract", path="backup.zip", destination="extract")
        self.assertEqual((self.root / "extract/notes/backup.txt").read_text(), "text")
        for name in ("../escaped.txt", "/absolute.txt", ".env"):
            archive = self.root / "invalid.zip"
            with ZipFile(archive, "w") as writer:
                writer.writestr("safe.txt", "safe")
                writer.writestr(name, "hidden")
            with self.subTest(name=name), self.assertRaises((PermissionError, ValueError)):
                self.call("files.extract", path="invalid.zip", destination="no")
            self.assertFalse((self.root / "no").exists())
            self.assertFalse((self.base / "escaped.txt").exists())
        with ZipFile(self.root / "link.zip", "w") as writer:
            link = ZipInfo("shortcut")
            link.create_system = 3
            link.external_attr = stat.S_IFLNK << 16
            writer.writestr(link, "../outside")
        with self.assertRaises(PermissionError):
            self.call("files.archive.list", path="link.zip")

    @unittest.skipUnless(shutil.which("git"), "Git is needed for repository tests")
    def test_real_git_status_diff_commit_branch(self):
        self.setup_git()
        (self.root / "letter.txt").write_text("changed\n")
        (self.root / "second.txt").write_text("other staged change\n")
        self.git("add", "second.txt")
        changes = self.call("workspace.git.status")["changes"]
        self.assertEqual({item["path"] for item in changes}, {"letter.txt", "second.txt"})
        self.assertIn("+changed", self.call("workspace.git.diff", path="letter.txt")["diff"])
        self.call("workspace.git.commit", paths=["letter.txt"], message="Update letter", confirm=True)
        self.assertEqual(self.git("diff", "--cached", "--name-only"), "second.txt")
        self.assertEqual(self.git("show", "--format=", "--name-only", "HEAD"), "letter.txt")
        self.call("workspace.git.branch", name="experiment", checkout=True, confirm=True)
        self.assertEqual(self.call("workspace.git.status")["branch"], "experiment")

    @unittest.skipUnless(shutil.which("git"), "Git is needed for repository tests")
    def test_git_stage_commit_uses_index_content_and_can_switch_branches(self):
        self.setup_git()
        tracked = self.root / "letter.txt"
        untracked = self.root / "new.txt"
        tracked.write_text("staged version\n")
        untracked.write_text("new file\n")
        self.assertIn("+new file", self.call("workspace.git.diff", path="new.txt", combined=True)["diff"])
        self.call("workspace.git.stage", file="letter.txt", stage=True, confirm=True)
        self.call("workspace.git.stage", file="new.txt", stage=True, confirm=True)
        tracked.write_text("working version\n")
        changes = {row["path"]: row for row in self.call("workspace.git.status", summary=True)["changes"]}
        self.assertEqual(changes["letter.txt"]["status"], "MM")
        self.assertEqual((changes["letter.txt"]["additions"], changes["letter.txt"]["deletions"]), (1, 1))
        self.assertIn("+staged version", self.call("workspace.git.diff", staged=True)["diff"])
        with self.assertRaisesRegex(ValueError, "staged files have changed"):
            self.call("workspace.git.commit", paths=["letter.txt"], message="Partial", staged_only=True, confirm=True)
        self.call("workspace.git.stage", file="new.txt", stage=False, confirm=True)
        self.call("workspace.git.commit", paths=["letter.txt"], message="Commit index", staged_only=True, confirm=True)
        self.assertEqual(self.git("show", "HEAD:letter.txt"), "staged version")
        self.assertEqual(tracked.read_text(), "working version\n")
        self.call("workspace.git.branch", name="feature/demo", confirm=True)
        self.assertIn("feature/demo", self.call("workspace.git.branches")["branches"])
        self.call("workspace.git.checkout", name="feature/demo", confirm=True)
        self.assertEqual(self.git("branch", "--show-current"), "feature/demo")

    @unittest.skipUnless(shutil.which("git"), "Git is needed for repository tests")
    def test_git_diff_deleted_path_and_commit_literal_path(self):
        self.setup_git()
        (self.root / "letter.txt").unlink()
        self.assertIn("-before", self.call("workspace.git.diff", path="letter.txt")["diff"])
        (self.root / "odd[1].txt").write_text("yes\n")
        (self.root / "odd1.txt").write_text("no\n")
        self.call("workspace.git.commit", paths=["odd[1].txt"], message="Commit literal name", confirm=True)
        self.assertEqual(self.git("show", "--format=", "--name-only", "HEAD"), "odd[1].txt")

    def test_real_pty_run_build_and_stop(self):
        identity = self.call("workspace.terminal.start")["process"]["id"]
        renamed = self.call("workspace.terminal.rename", id=identity, name="Terminal ativo")
        self.assertEqual(renamed["process"]["name"], "Terminal ativo")
        self.call("workspace.terminal.resize", id=identity, rows=20, columns=60)
        command = "printf 'PTY-%s' 'ORB'; exit 0"
        self.call("workspace.terminal.input", id=identity, input=command, enter=True)
        reply = self.wait(identity)
        self.assertEqual(reply["process"]["status"], "succeeded")
        self.assertIn("PTY-ORB", reply["output"])
        self.assertEqual(self.call("workspace.terminal.poll", id=identity, cursor=reply["cursor"])["output"], "")
        self.call("files.write", path="build-apk.sh", text="mkdir -p build\nprintf 'APK:%s' fixture > build/release.apk\nprintf 'BUILD:%s' done\n")
        pid = self.call("workspace.build.start", confirm=True)["process"]["id"]
        build = self.wait(pid)
        self.assertEqual(build["process"]["exit_code"], 0)
        self.assertIn("BUILD:done", build["output"])
        self.assertEqual(self.call("workspace.build.list")["builds"][0]["id"], pid)
        artifact = build["process"]["artifacts"][0]
        self.assertEqual(artifact["path"], "build/release.apk")
        (self.root / artifact["path"]).unlink()
        recovered = self.call("workspace.build.artifact", id=artifact["id"])
        self.assertEqual(recovered["mime"], "application/vnd.android.package-archive")
        self.assertEqual(base64.b64decode(recovered["data"]), b"APK:fixture")
        pid = self.call("workspace.run.start", command="sleep 30", confirm=True)["process"]["id"]
        self.call("workspace.terminal.stop", id=pid)
        self.assertEqual(self.wait(pid)["process"]["status"], "canceled")

    def test_stopping_terminal_interrupts_its_foreground_command(self):
        identity = self.call("workspace.terminal.start")["process"]["id"]
        self.call("workspace.terminal.input", id=identity, input="printf 'START-%s' 'OK'; sleep 30", enter=True)
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline and "START-OK" not in self.call("workspace.terminal.poll", id=identity)["output"]:
            time.sleep(0.05)
        self.call("workspace.terminal.stop", id=identity)
        self.assertEqual(self.wait(identity)["process"]["status"], "canceled")

    def test_run_exposes_loopback_preview(self):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        process = self.call("workspace.run.start", argv=[sys.executable, "-m", "http.server", str(port),
                                                         "--bind", "127.0.0.1"], port=port, confirm=True)["process"]
        identity = process["id"]
        deadline = time.monotonic() + 6
        try:
            while time.monotonic() < deadline:
                preview = self.call("workspace.preview", port=port, path="/test")
                if preview["reachable"]:
                    break
                time.sleep(0.08)
            self.assertTrue(preview["reachable"])
            self.assertEqual(preview["url"], f"http://127.0.0.1:{port}/test")
        finally:
            if not self.call("workspace.terminal.poll", id=identity)["done"]:
                self.call("workspace.run.stop", id=identity)
                self.wait(identity)

    def test_organize_and_persist_configuration(self):
        self.call("files.write", path="todo.md", text="todo")
        self.call("files.write", path="photo.jpg", text="example")
        plan = self.call("files.plan")["moves"]
        self.assertEqual(len(plan), 2)
        self.call("files.organize", paths=["todo.md"], confirm=True)
        self.assertTrue((self.root / "Documentos/todo.md").is_file())
        self.assertTrue((self.root / "photo.jpg").is_file())
        self.call("workspace.update", mode="autonomous", confirm=True)
        self.call("files.rules.save", extension="jpg", destination="Imagens", confirm=True)
        rule = self.call("files.rules.list")["rules"][0]
        old = time.time() - 100
        os.utime(self.root / "photo.jpg", (old, old))
        self.workspace.apply_rule(rule)
        self.assertTrue((self.root / "Imagens/photo.jpg").exists())
        self.workspace.close()
        restored = WorkspaceOps(self.base / "state", {"launcher": self.root})
        self.addCleanup(restored.close)
        self.assertEqual(restored.handle("workspace.list", {})["workspaces"][0]["mode"], "autonomous")
        self.assertEqual(restored.handle("files.rules.list", {})["rules"][0]["id"], rule["id"])

    def test_download_rejects_local_addresses_and_pins_validated_target(self):
        with self.assertRaises(PermissionError):
            self.call("workspace.download.start", url="http://127.0.0.1:3000", destination="bad.txt", confirm=True)
        with self.assertRaises(PermissionError):
            public_addresses("::1", 80)
        public = (socket.AF_INET, socket.SOCK_STREAM, 6, "", ("8.8.8.8", 443))
        with patch("workspace_ops.socket.getaddrinfo", return_value=[public]) as dns, patch("workspace_ops.socket.socket") as create:
            socket_result = public_connect(("example.invalid", 443), 1)
            self.assertEqual(dns.call_count, 1)
            socket_result.connect.assert_called_once_with(("8.8.8.8", 443))

    def test_atomic_file_publication_refuses_overwrite(self):
        temporary = self.root / "stage.txt"
        destination = self.root / "result.txt"
        temporary.write_text("download")
        destination.write_text("existing")
        with self.assertRaises(FileExistsError):
            move_without_overwrite(temporary, destination)
        self.assertEqual(destination.read_text(), "existing")
        self.assertEqual(temporary.read_text(), "download")
        destination.unlink()
        move_without_overwrite(temporary, destination)
        self.assertFalse(temporary.exists())
        self.assertEqual(destination.read_text(), "download")

    def test_chat_publishes_named_file_in_home_without_replacing_existing_items(self):
        destination = self.root / "fake-home"
        destination.mkdir()
        self.workspace.chat_output = destination
        payload = {"path": "notas.txt", "text": "notas do chat"}
        result = self.workspace.handle_task("files.write", payload, "chat-files", publish_chat=True)
        self.assertEqual(result["path"], str(destination / "notas.txt"))
        self.assertEqual((destination / "notas.txt").read_text(), "notas do chat")
        self.assertEqual((self.workspace.roots["chat-files"] / "notas.txt").read_text(), "notas do chat")
        (destination / "existente.txt").write_text("original")
        with self.assertRaisesRegex(ValueError, "already an item"):
            self.workspace.handle_task("files.write", {"path": "existente.txt", "text": "novo"},
                                       "chat-files", publish_chat=True)
        self.assertEqual((destination / "existente.txt").read_text(), "original")

    def test_clear_resource_limits_and_filter_process_kind(self):
        self.call("workspace.update", settings={"minBattery": 25, "maxTemperature": 45})
        current = self.call("workspace.list")["workspaces"][0]["settings"]
        self.assertEqual(current, {"minBattery": 25, "maxTemperature": 45})
        self.call("workspace.update", settings={"minBattery": None, "maxTemperature": None})
        cleared = self.call("workspace.list")["workspaces"][0]["settings"]
        self.assertEqual(cleared, {})
        run_proc = self.call("workspace.run.start", name="App", command="echo ok", confirm=True)["process"]
        term_proc = self.call("workspace.terminal.start", name="Shell")["process"]
        self.wait(run_proc["id"])
        self.workspace.handle("workspace.terminal.stop", {"id": term_proc["id"]})
        self.wait(term_proc["id"])
        runs = self.call("workspace.run.list", kind="run")["processes"]
        self.assertEqual([item["id"] for item in runs], [run_proc["id"]])


if __name__ == "__main__":
    unittest.main()
