import json
from pathlib import Path
import tempfile
import threading
import unittest

import sys
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from agent_runner import AgentRunner
from google_ide_provider import GoogleIDEProvider
from hermes_state import Store
from termux_tools import termux_find, termux_ls, termux_read, termux_shell


class FakeAccounts:
    def get(self, account_id):
        return {"account_id": account_id, "project": "proj", "models": "[]"}

    def access(self, account_id):
        return "tok"


class FakeImageProvider(GoogleIDEProvider):
    def __init__(self):
        super().__init__(FakeAccounts())

    def generate_image(self, selected, prompt, *, aspect_ratio="", cancelled=None, on_account=None, io_timeout=90):
        return {"mime": "image/png", "data": "iVBORw0KGgo=", "caption": "ok", "model": "gemini-2.5-flash-image"}


class TermuxAndImageTests(unittest.TestCase):
    def test_termux_tools_navigation_and_shell(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sub = root / "pasta"
            sub.mkdir()
            sample = sub / "nota.txt"
            sample.write_text("linha 1\nlinha 2\nlinha 3\n", encoding="utf-8")

            listed = termux_ls(str(root))
            self.assertEqual([e["name"] for e in listed["entries"]], ["pasta"])

            read = termux_read(str(sample), start_line=2, end_line=3)
            self.assertIn("2: linha 2", read["text"])
            self.assertIn("3: linha 3", read["text"])

            found = termux_find(str(root), "nota")
            self.assertEqual(len(found["matches"]), 1)
            self.assertEqual(found["matches"][0]["name"], "nota.txt")

            shell = termux_shell("cd pasta && ls && pwd", cwd=str(root))
            self.assertEqual(shell["exit_code"], 0)
            self.assertIn("nota.txt", shell["output"])

    def test_generate_image_handles_single_dict_response(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = Store(Path(tmp))
            runner = AgentRunner(store, None, FakeImageProvider(), threading.Event())
            try:
                job = store.create_job("chat", {
                    "text": "gere uma imagem",
                    "type": "chat",
                    "request_id": "req-img-1",
                }, local=True, agent=True)
                payload = json.loads(job["payload"])
                payload["agent"]["provider"] = {"account_id": "acc1", "model": "gemini-2.5-flash-image"}
                payload["agent"]["pending"] = {
                    "id": "call-1",
                    "request_id": "req-call-1",
                    "name": "generate_image",
                    "arguments": json.dumps({"prompt": "a cute neon cat", "aspect_ratio": "1:1"}),
                }
                runner.generate_image(job, payload, {"prompt": "a cute neon cat", "aspect_ratio": "1:1"})
                updated = store.job(job["id"])
                updated_payload = json.loads(updated["payload"])
                output = json.loads(updated_payload["agent"]["history"][-1]["output"])
                self.assertTrue(output["ok"])
                self.assertEqual(output["count"], 1)
                self.assertEqual(len(output["images"]), 1)
            finally:
                runner.close()


if __name__ == "__main__":
    unittest.main()
