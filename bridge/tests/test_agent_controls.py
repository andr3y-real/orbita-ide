"""Regression coverage for persisted agent decisions and workspace scope."""

import json
from pathlib import Path
import sys
import tempfile
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from local_engine import LocalEngine
from ide_test_fixture import BROKEN, FIXED, Fixture


class ScriptedProvider:
    model = "test-agent"

    def __init__(self, script):
        self.items = iter(script)

    def turn(self, history, tools, instructions, emit, cancelled):
        return next(self.items)(history, {tool["name"] for tool in tools})


def call(identifier, tool_name, **arguments):
    return [{"type": "function_call", "call_id": identifier, "name": tool_name,
             "arguments": json.dumps(arguments)}]


def final(text):
    return [{"type": "message", "content": [{"type": "output_text", "text": text}]}]


class AgentControlsTest(unittest.TestCase):
    def fixture(self, script, *, sharing):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        provider = ScriptedProvider(script)
        fixture = Fixture(Path(directory.name), engine_factory=lambda store, ws: LocalEngine(store, ws, provider))
        self.addCleanup(fixture.close)
        fixture.post("projects.update", {"id": fixture.project, "permissions": {
            "mode": "collaborative", "share_workspace_results": sharing,
        }})
        job = fixture.post("chat", {"project_id": fixture.project, "text": "Verifique a função.", "access": "manual"})
        return fixture, job

    def pending(self, fixture, job):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            current = fixture.post("chat.poll", {"id": job["id"]})
            if current["state"] == "waiting_for_approval":
                return current["approval"]
            if current["state"] in {"failed", "completed", "cancelled"}:
                self.fail(current)
            time.sleep(.1)
        self.fail("A decisão pendente não apareceu.")

    def finish(self, fixture, job):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            current = fixture.post("chat.poll", {"id": job["id"]})
            if current["state"] in {"failed", "completed", "cancelled"}:
                return current
            time.sleep(.1)
        self.fail("O chat não encerrou.")

    def test_reject_then_ask_and_check_request_id(self):
        def propose(history, tools):
            version = json.loads(history[-1]["output"])["version"]
            return call("edit-1", "edit_file", path="invoice.py", text=FIXED, version=version)

        def clarify(history, tools):
            self.assertEqual(json.loads(history[-1]["output"])["state"], "rejected")
            return call("ask-1", "ask_user", question="Quer manter o arquivo original?")

        def answer(history, tools):
            self.assertEqual(json.loads(history[-1]["output"]), {"answer": "Sim"})
            return final("Mantive o arquivo original.")

        fixture, job = self.fixture([
            lambda h, t: call("read-1", "read_file", path="invoice.py"), propose, clarify, answer,
        ], sharing=True)
        decision = self.pending(fixture, job)
        fixture.post("chat.reject", {"id": job["id"], "request_id": decision["request_id"]})
        question = self.pending(fixture, job)
        with self.assertRaisesRegex(RuntimeError, "HTTP 409"):
            fixture.post("chat.approve", {"id": job["id"], "request_id": decision["request_id"], "answer": "Sim"})
        fixture.post("chat.approve", {"id": job["id"], "request_id": question["request_id"], "answer": "Sim"})
        self.assertEqual(self.finish(fixture, job)["text"], "Mantive o arquivo original.")
        self.assertEqual((fixture.root / "invoice.py").read_text(), BROKEN)

    def test_only_shares_project_files_with_permission(self):
        def try_read(history, tools):
            self.assertNotIn("read_file", tools)
            return call("read-1", "read_file", path="invoice.py")

        def denied(history, tools):
            output = json.loads(history[-1]["output"])
            self.assertEqual(output["state"], "failed")
            self.assertNotIn(BROKEN.strip(), history[-1]["output"])
            return final("O projeto não permite compartilhar seus arquivos.")

        fixture, job = self.fixture([try_read, denied], sharing=False)
        self.assertEqual(self.finish(fixture, job)["state"], "completed")

    def test_approval_cannot_overwrite_newer_content(self):
        def propose(history, tools):
            version = json.loads(history[-1]["output"])["version"]
            return call("edit-1", "edit_file", path="invoice.py", text=FIXED, version=version)

        def conflict(history, tools):
            output = json.loads(history[-1]["output"])
            self.assertIn("changed", output["error"])
            return final("O arquivo mudou. Abra a versão atual para revisar.")

        fixture, job = self.fixture([
            lambda h, t: call("read-1", "read_file", path="invoice.py"), propose, conflict,
        ], sharing=True)
        decision = self.pending(fixture, job)
        edited = fixture.root / "invoice.py"
        updated = BROKEN + "# edição do usuário\n"
        edited.write_text(updated)
        fixture.post("chat.approve", {"id": job["id"], "request_id": decision["request_id"]})
        self.assertEqual(self.finish(fixture, job)["state"], "completed")
        self.assertEqual(edited.read_text(), updated)


if __name__ == "__main__":
    unittest.main()
