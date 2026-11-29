"""Exercise the Android client's loopback contract with the local job engine."""

import http.client
import json
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from orbita_server import Bridge, LocalServer
from workspace_ops import WorkspaceOps


class LocalIdeTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.base = Path(directory.name)
        self.root = self.base / "project"
        self.root.mkdir()
        self.token = "test-" + "x" * 36
        self.start()

    def start(self):
        workspace = WorkspaceOps(self.base / "workspace", roots={"launcher": self.root})
        self.bridge = Bridge(self.base, self.token, workspace)
        self.server = LocalServer(0, self.bridge)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": 0.05})
        self.bridge.start()
        self.thread.start()

    def stop(self):
        self.server.shutdown()
        self.thread.join()
        self.server.server_close()
        self.bridge.close()

    def tearDown(self):
        self.stop()

    def post(self, action, payload, expected=200, *, authorized=True):
        connection = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=4)
        headers = {"Content-Type": "application/json"}
        if authorized:
            headers["Authorization"] = "Bearer " + self.token
        try:
            connection.request("POST", "/v1/orbita/" + action, json.dumps(payload), headers)
            response = connection.getresponse()
            data = json.load(response)
            self.assertEqual(response.status, expected, data)
            return data
        finally:
            connection.close()

    def test_workspace_without_model_and_editor_revision(self):
        self.post("status", {}, 401, authorized=False)
        status = self.post("status", {})
        self.assertTrue(status["workspace_ready"])
        self.assertFalse(status["agent_ready"])
        error = self.post("chat", {"text": "Teste"}, 503)
        self.assertEqual(error["error"]["code"], "agent_credentials_pending")
        self.assertEqual(self.post("chat.sessions", {})["items"], [])

        path = {"workspace": "launcher", "path": "hello.py"}
        self.post("files.write", {**path, "text": "print(1)\n", "expected_version": ""})
        opened = self.post("files.read", path)
        draft = {**path, "text": "print(2)\n", "expected_version": opened["version"]}
        diff = self.post("files.review", draft)
        self.assertIn("-print(1)\n+print(2)", diff["diff"])
        self.post("files.write", {**draft, "confirm": True})
        self.post("files.write", {**draft, "confirm": True}, 400)
        self.assertEqual(self.post("files.read", path)["text"], "print(2)\n")

    def test_persisted_approval_and_local_workspace_events(self):
        project = self.post("projects.create", {"title": "Teste", "root": "launcher",
                                               "permissions": {"mode": "collaborative"}})
        task = {"project_id": project["id"], "text": "Salvar resultado", "request_id": "local-1",
                "operation": {"action": "files.write", "payload": {"path": "out.txt", "text": "local"}}}
        job = self.post("tasks.create", task, 202)
        self.assertEqual(job["state"], "waiting_for_approval")
        self.assertFalse((self.root / "out.txt").exists())
        self.stop()
        self.start()
        self.assertEqual(self.post("tasks.create", task, 202)["id"], job["id"])
        self.post("tasks.approve", {"id": job["id"]})
        for _ in range(40):
            result = self.post("tasks.get", {"id": job["id"]})
            if result["state"] == "completed":
                break
            time.sleep(0.05)
        self.assertEqual(result["state"], "completed", result)
        self.assertEqual((self.root / "out.txt").read_text(), "local")
        self.assertTrue(any(event["type"] == "workspace" for event in result["events"]))
        self.assertIn("files.write", result["result"])
        cursor = result["events"][-1]["seq"]
        self.assertEqual(self.post("tasks.get", {"id": job["id"], "after": cursor})["events"], [])
        rejected = self.post("tasks.create", {**task, "request_id": "local-2"}, 202)
        self.assertEqual(self.post("tasks.reject", {"id": rejected["id"]})["state"], "rejected")
        cancelled = self.post("tasks.create", {**task, "request_id": "local-3"}, 202)
        self.assertEqual(self.post("tasks.cancel", {"id": cancelled["id"]})["state"], "cancelled")


if __name__ == "__main__":
    unittest.main()
