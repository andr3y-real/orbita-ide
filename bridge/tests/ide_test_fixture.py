"""Clean test fixture for Órbita IDE bridge tests."""

import ast
import http.client
import json
import secrets
from pathlib import Path
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from orbita_server import Bridge, LocalServer
from workspace_ops import WorkspaceOps

BROKEN = "def total(price, quantity):\n    return price + quantity\n"
FIXED = "def total(price, quantity):\n    return price * quantity\n"
TEST = (
    "import unittest\nfrom invoice import total\n\n"
    "class InvoiceTest(unittest.TestCase):\n"
    "    def test_line_total(self):\n"
    "        self.assertEqual(total(4, 3), 12)\n"
    "        self.assertEqual(total(9, 0), 0)\n"
)


class Fixture:
    def __init__(self, base, **bridge_options):
        self.base = base
        self.bridge_options = bridge_options
        self.state = base / "state"
        self.state.mkdir()
        self.root = base / "invoice"
        self.root.mkdir()
        (self.root / "tests").mkdir()
        (self.root / "invoice.py").write_text(BROKEN)
        (self.root / "tests/test_invoice.py").write_text(TEST)
        self.results = []
        self.approvals = []
        self.reads = set()
        self.listed = False
        self.start()
        self.project = self.post("projects.create", {
            "root": "fixture", "title": "Fatura descartável", "permissions": {"mode": "collaborative"},
        })["id"]

    def start(self):
        workspace = WorkspaceOps(self.state / "workspace", roots={"fixture": self.root})
        self.token = secrets.token_urlsafe(32)
        self.bridge = Bridge(self.state, self.token, workspace, **self.bridge_options)
        self.server = LocalServer(0, self.bridge)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": .05})
        self.bridge.start()
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.thread.join()
        self.server.server_close()
        self.bridge.close()

    def post(self, action, payload):
        con = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=12)
        try:
            con.request("POST", "/v1/orbita/" + action, json.dumps(payload),
                        {"Content-Type": "application/json", "Authorization": "Bearer " + self.token})
            response = con.getresponse()
            result = json.load(response)
            if response.status not in (200, 202):
                raise RuntimeError(f"{action} HTTP {response.status}: {result}")
            return result
        finally:
            con.close()

    def create(self, action, payload, **options):
        job = self.post("tasks.create", {
            "project_id": self.project, "text": action,
            "operation": {"action": action, "payload": payload}, **options,
        })
        if job["state"] != "waiting_for_approval":
            raise AssertionError(f"Esperava aprovação antes de executar {action}.")
        return job["id"]

    def wait(self, job):
        deadline = time.monotonic() + 18
        while time.monotonic() < deadline:
            result = self.post("tasks.get", {"id": job})
            if result["state"] in {"completed", "failed", "rejected", "cancelled", "unknown", "interrupted"}:
                return result
            time.sleep(.2)
        raise TimeoutError(f"A tarefa {job} não terminou.")
