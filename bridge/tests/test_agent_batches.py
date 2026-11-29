"""Loopback regression tests for durable tool batches, subagents and approvals."""

import json
from pathlib import Path
import tempfile
import threading
import time
import unittest

from test_agent_controls import ScriptedProvider, call, final
from ide_test_fixture import Fixture
from local_engine import LocalEngine


def results(history):
    return [(item["call_id"], json.loads(item["output"])) for item in history
            if item.get("type") == "function_call_output"]


class RoutedProvider:
    model = "test-agent"

    def __init__(self, respond):
        self.respond = respond

    def turn(self, history, tools, instructions, emit, cancelled):
        return self.respond(history, {tool["name"] for tool in tools})


class AgentBatchesTest(unittest.TestCase):
    def fixture(self, script):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        provider = script if hasattr(script, "turn") else ScriptedProvider(script)
        fixture = Fixture(Path(directory.name),
                          engine_factory=lambda store, ws: LocalEngine(store, ws, provider))
        self.addCleanup(fixture.close)
        fixture.post("projects.update", {"id": fixture.project, "permissions": {
            "mode": "collaborative", "share_workspace_results": True,
        }})
        return fixture

    def start(self, fixture):
        return fixture.post("chat", {"project_id": fixture.project, "text": "Pedido original do usuário.",
                                    "access": "manual"})["id"]

    def wait_state(self, fixture, job, expected):
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            snapshot = fixture.post("chat.poll", {"id": job})
            if snapshot["state"] == expected:
                return snapshot
            if snapshot["state"] in {"failed", "completed", "cancelled", "unknown"}:
                self.fail(f"Esperava {expected}, recebi {snapshot['state']}: {snapshot['error']}")
            time.sleep(.07)
        self.fail(f"A execução não chegou a {expected}.")

    def test_batch_keeps_each_approval_and_survives_restart(self):
        def initial(history, tools):
            return (call("read", "list_files", path="")
                    + call("first", "write_file", path="a.txt", text="A")
                    + call("second", "edit_file", path="b.txt", text="B", version=""))

        def finish(history, tools):
            responses = dict(results(history))
            self.assertIn("entries", responses["read"])
            self.assertTrue(responses["first"]["applied"])
            self.assertEqual(responses["second"]["state"], "rejected")
            self.assertEqual([key for key, _ in results(history)], ["read", "first", "second"])
            return final("Lote concluído.")

        fixture = self.fixture([initial, finish])
        job = self.start(fixture)
        first = self.wait_state(fixture, job, "waiting_for_approval")["approval"]
        self.assertIn("a.txt", first["diff"])
        fixture.close()
        fixture.start()
        approval = {"id": job, "request_id": first["request_id"]}
        fixture.post("chat.approve", approval)
        second = self.wait_state(fixture, job, "waiting_for_approval")["approval"]
        self.assertIn("b.txt", second["diff"])
        with self.assertRaisesRegex(RuntimeError, "HTTP 409"):
            fixture.post("chat.approve", approval)
        fixture.post("chat.reject", {"id": job, "request_id": second["request_id"]})
        self.assertEqual(self.wait_state(fixture, job, "completed")["text"], "Lote concluído.")
        self.assertEqual((fixture.root / "a.txt").read_text(), "A")
        self.assertFalse((fixture.root / "b.txt").exists())

    def test_subagents_have_separate_history_and_can_stop_a_child(self):
        def initial(history, tools):
            self.assertIn("invoke_subagent", tools)
            return (call("research", "invoke_subagent", title="Pesquisa", task="Inspecione a raiz.", mode="research")
                    + call("write", "invoke_subagent", title="Implementar", task="Crie um arquivo.", mode="implementation"))

        def research(history, tools):
            self.assertEqual(history, [{"role": "user", "content": "Inspecione a raiz."}])
            self.assertIn("list_files", tools)
            self.assertFalse({"invoke_subagent", "edit_file", "run_terminal"} & tools)
            return call("files", "list_files", path="")

        def research_end(history, tools):
            self.assertIn("entries", dict(results(history))["files"])
            return final("Raiz investigada.")

        def implementation(history, tools):
            self.assertEqual(history, [{"role": "user", "content": "Crie um arquivo."}])
            self.assertIn("edit_file", tools)
            return call("edit", "edit_file", path="child.txt", text="Filho", version="")

        def finish(history, tools):
            responses = dict(results(history))
            self.assertEqual(responses["research"]["result"], "Raiz investigada.")
            self.assertEqual(responses["write"]["state"], "cancelled")
            self.assertNotIn("files", responses)
            return final("Pesquisa pronta. Implementação interrompida a pedido do usuário.")

        def respond(history, tools):
            task = history[0]["content"]
            if task == "Inspecione a raiz.":
                return research_end(history, tools) if results(history) else research(history, tools)
            if task == "Crie um arquivo.":
                return implementation(history, tools)
            return finish(history, tools) if results(history) else initial(history, tools)

        fixture = self.fixture(RoutedProvider(respond))
        job = self.start(fixture)
        pending = self.wait_state(fixture, job, "waiting_for_approval")
        self.assertEqual(pending["approval"]["subagent"], "Implementar")
        first, second = pending["subagents"]
        self.assertEqual(first["title"], "Pesquisa")
        self.assertEqual(second["state"], "waiting_for_approval")
        fixture.post("chat.subagent.cancel", {"id": job, "subagent_id": second["id"]})
        done = self.wait_state(fixture, job, "completed")
        self.assertEqual([item["state"] for item in done["subagents"]], ["completed", "cancelled"])
        self.assertIn("subagent.cancelled", [event["type"] for event in done["events"]])
        self.assertFalse((fixture.root / "child.txt").exists())

    def test_three_subagent_model_turns_overlap_and_results_keep_request_order(self):
        all_started = threading.Event()
        started = threading.Barrier(3, action=all_started.set)
        released = threading.Event()
        self.addCleanup(released.set)

        def respond(history, tools):
            message = history[0]["content"]
            if message.startswith("Tarefa "):
                started.wait(timeout=5)
                if not released.wait(timeout=5):
                    raise AssertionError("Os três subagentes não estavam visíveis ao mesmo tempo.")
                return final(message + " concluída.")
            if results(history):
                self.assertEqual([key for key, _ in results(history)], ["one", "two", "three"])
                self.assertEqual([data["result"] for _, data in results(history)],
                                 [f"Tarefa {index} concluída." for index in range(1, 4)])
                return final("Três tarefas concluídas.")
            output = []
            for index, identifier in enumerate(("one", "two", "three"), 1):
                output += call(identifier, "invoke_subagent", title=f"Pesquisa {index}",
                               task=f"Tarefa {index}", mode="research")
            return output

        fixture = self.fixture(RoutedProvider(respond))
        job = self.start(fixture)
        try:
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                snapshot = fixture.post("chat.poll", {"id": job})
                if all_started.is_set() and len(snapshot.get("subagents", [])) == 3:
                    break
                time.sleep(.04)
            else:
                self.fail("Os três subagentes não ficaram ativos no mesmo job.")
            self.assertEqual([child["state"] for child in snapshot["subagents"]], ["running"] * 3)
        finally:
            released.set()
        done = self.wait_state(fixture, job, "completed")
        self.assertEqual([child["state"] for child in done["subagents"]], ["completed"] * 3)

    def test_persistent_mode_auto_approves_child_but_still_asks_questions(self):
        def initial(history, tools):
            return (call("child", "invoke_subagent", title="Criar nota", task="Crie a nota.", mode="implementation")
                    + call("question", "ask_user", question="Qual deve ser a próxima nota?"))

        def edit(history, tools):
            return call("write", "edit_file", path="auto.txt", text="Automático", version="")

        def child_end(history, tools):
            self.assertTrue(dict(results(history))["write"]["applied"])
            return final("Nota criada.")

        def change(history, tools):
            self.assertEqual(dict(results(history))["question"], {"answer": "Outra nota"})
            return call("manual", "edit_file", path="manual.txt", text="Manual", version="")

        def finish(history, tools):
            self.assertTrue(dict(results(history))["manual"]["applied"])
            return final("Pronto.")

        fixture = self.fixture([initial, edit, child_end, change, finish])
        self.assertFalse(fixture.post("chat.settings", {})["auto_approve"])
        self.assertTrue(fixture.post("chat.settings", {"auto_approve": True})["auto_approve"])
        fixture.close()
        fixture.start()
        self.assertTrue(fixture.post("chat.settings", {})["auto_approve"])
        job = self.start(fixture)
        waiting = self.wait_state(fixture, job, "waiting_for_approval")
        self.assertEqual(waiting["approval"]["type"], "clarification")
        self.assertEqual(waiting["subagents"][0]["state"], "completed")
        self.assertTrue((fixture.root / "auto.txt").is_file())
        self.assertIn("approval.auto", [event["type"] for event in waiting["events"]])
        self.assertFalse(fixture.post("chat.settings", {"auto_approve": False})["auto_approve"])
        fixture.post("chat.approve", {"id": job, "request_id": waiting["approval"]["request_id"], "answer": "Outra nota"})
        pending = self.wait_state(fixture, job, "waiting_for_approval")["approval"]
        self.assertIn("manual.txt", pending["diff"])
        fixture.post("chat.approve", {"id": job, "request_id": pending["request_id"]})
        self.assertEqual(self.wait_state(fixture, job, "completed")["text"], "Pronto.")


if __name__ == "__main__":
    unittest.main()
