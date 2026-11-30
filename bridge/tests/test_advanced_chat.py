"""Real SQLite, MCP, checkpoint lifecycle and Google SSE failover contracts."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agent_checkpoints import version
from google_accounts import GoogleAccounts
from google_ide_provider import GoogleIDEProvider
from hermes_state import asks_for_web
from orbita_memory import MODEL_MEMORY_TOOLS, OrbitMemory, memory_tool_definitions
from orbita_server import Bridge
from stdio_mcp import call_stdio
from workspace_ops import WorkspaceOps


class AdvancedChatTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.state = root / "runtime" / "state"
        self.state.mkdir(parents=True)
        self.home = root / "home"
        self.project = self.home / "site"
        self.project.mkdir(parents=True)
        self.workspace = WorkspaceOps(self.state, {"root": self.home}, chat_output=self.home)
        self.memory = OrbitMemory(self.state)
        self.bridge = Bridge(self.state, secrets.token_hex(32), self.workspace, memory=self.memory)
        self.addCleanup(self.bridge.close)
        self.session = self.bridge.dispatch("chat.folder.open", {"path": "site"})["session"]
        self.scope = (self.session["focus_workspace"], "", self.session["id"])

    def send(self, text, **payload):
        return self.bridge.store.create_job("chat", {"text": text, "type": "dev", "access": "manual",
                                            "session_id": self.session["id"], **payload},
                                            local=True, agent=True, restore=self.bridge.restore_rounds)

    def edit(self, job, text):
        file = self.project / "page.txt"
        old = file.read_text() if file.exists() else None
        plan = self.bridge.checkpoints.edit_plan(self.scope, [{"path": "page.txt", "version": version(old), "text": text}])
        identity = job["id"][:24]
        self.bridge.checkpoints.apply(self.scope, identity, plan, job=job["id"])
        with self.bridge.store.database(write=True) as db:
            self.bridge.store.add_event(db, job["id"], "round.edited", identity)
        self.bridge.store.finish(job, "completed", "Feito.")

    def test_rewind_restores_all_journaled_files_and_cuts_history(self):
        base = self.send("Mensagem que fica.")
        self.bridge.store.finish(base, "completed", "Resposta que fica.")
        original = self.send("Crie a página.")
        self.edit(original, "primeira versão")
        followup = self.send("Apague a página.")
        self.edit(followup, None)
        self.assertFalse((self.project / "page.txt").exists())
        replacement = self.send("Novo pedido.", rewind_id=original["id"] + "-u")
        self.assertFalse((self.project / "page.txt").exists())
        self.assertTrue(self.bridge.store.is_retired(original["id"]))
        self.assertTrue(self.bridge.store.is_retired(followup["id"]))
        history = json.loads(replacement["payload"])["agent"]["history"]
        self.assertEqual([item["content"] for item in history],
                         ["Mensagem que fica.", "Resposta que fica.", "Novo pedido."])
        active = self.bridge.store.sessions("history", {"session_id": self.session["id"]})
        self.assertEqual(active["active_job_id"], replacement["id"])

    def test_rewind_keeps_conversation_when_user_modified_a_file(self):
        job = self.send("Crie um arquivo.")
        self.edit(job, "criado")
        file = self.project / "page.txt"
        file.write_text("mudança manual", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "changed outside this checkpoint"):
            self.send("Pedido editado.", rewind_id=job["id"] + "-u")
        self.assertEqual(file.read_text(), "mudança manual")
        self.assertFalse(self.bridge.store.is_retired(job["id"]))
        history = self.bridge.store.sessions("history", {"session_id": self.session["id"]})["items"]
        self.assertEqual(history[0]["text"], "Crie um arquivo.")

    def test_undo_and_rules(self):
        (self.project / "ORBITA.md").write_text("Use indentação de quatro espaços.", encoding="utf-8")
        self.assertTrue(self.bridge.dispatch("chat.project.rules", {"session_id": self.session["id"]})["active"])
        (self.project / "page.txt").write_text("original", encoding="utf-8")
        job = self.send("Edite a página.")
        self.edit(job, "editado")
        self.assertTrue(self.bridge.store.public_job(job)["can_undo"])
        self.assertTrue(self.bridge.dispatch("chat.round.undo", {"id": job["id"]})["completed"])
        self.assertEqual((self.project / "page.txt").read_text(), "original")
        self.assertFalse(self.bridge.store.public_job(job)["can_undo"])

    def test_regeneration_does_not_dispatch_an_already_requested_android_action(self):
        store = self.bridge.store
        first = store.create_job("chat", {"type": "chat", "launcher": True, "text": "Crie timer de 20 minutos."},
                                 local=True, agent=True, restore=self.bridge.restore_rounds)
        with store.database(write=True) as db:
            store.add_event(db, first["id"], "launcher.completed", "Timer enviado ao Relógio")
        store.finish(first, "completed", "Timer enviado ao Relógio.")
        repeated = store.create_job("chat", {"type": "chat", "launcher": True, "text": first["input"],
                                            "session_id": first["session_id"], "rewind_id": first["id"] + "-u"},
                                    local=True, agent=True, restore=self.bridge.restore_rounds)
        self.assertFalse(json.loads(repeated["payload"])["agent"]["launcher"])

    def test_scoped_mcp_memory_and_discarded_turn(self):
        job = self.send("Eu gosto de música instrumental.")
        self.bridge.store.finish(job, "completed", "Entendido.")
        name = self.memory.scope(*self.scope[:2])
        self.memory.model_call(name, job, "memory_store", {
            "content": "Eu gosto de música instrumental.",
            "category": "preference",
        }, set())
        recorded = self.bridge.dispatch("memory.list", {"session_id": self.session["id"]})["items"]
        self.assertTrue(any("instrumental" in item["content"] for item in recorded))
        self.assertEqual(self.bridge.dispatch("memory.list", {})["items"], [])
        identity = recorded[0]["id"]
        self.assertTrue(self.bridge.dispatch("memory.edit", {"session_id": self.session["id"], "id": identity,
                                                           "content": "Eu gosto de música clássica."})["updated"])
        self.send("Novo pedido.", rewind_id=job["id"] + "-u")
        self.assertEqual(self.bridge.dispatch("memory.list", {"session_id": self.session["id"]})["items"], [])
        self.assertTrue(asks_for_web("Could you search the web for music?"))
        self.assertFalse(asks_for_web("Search my local files for music."))
        self.assertTrue(asks_for_web("Pode pesquisar na internet sobre música?"))
        self.assertFalse(asks_for_web("Pesquise meus arquivos."))

    def test_full_cognitive_memory_tools_and_layered_before_injection(self):
        defs = memory_tool_definitions()
        self.assertEqual(set(defs), MODEL_MEMORY_TOOLS)
        self.assertIn("memory_entity", defs)
        self.assertIn("memory_focus", defs)
        self.assertIn("memory_reflect", defs)
        self.assertIn("memory_organize", defs)

        scope = self.memory.scope(*self.scope[:2])
        job = self.send("Organizando minha mente.")
        stored = self.memory.model_call(scope, job, "memory_store", {
            "content": "Usuário prefere café preto sem açúcar.",
            "category": "preference",
            "emotional_intensity": 0.9,
        }, set())
        self.assertIn("memory_id", stored)
        self.memory.model_call(scope, job, "memory_focus", {
            "action": "set",
            "topic": "Refatorar sistema de memória",
            "rationale": "Manter contexto técnico",
        }, set())
        self.memory.model_call(scope, job, "memory_working_buffer", {
            "action": "push",
            "content": "Testar injeção em camadas",
            "priority": 9,
        }, set())
        stats = self.memory.model_call(scope, job, "memory_stats", {}, set())
        self.assertIn("total_memories", stats)

        # Even on a short greeting ("oi"), core preferences, focus, and working memory are injected.
        injected, ids = self.memory.before(scope, "oi", set())
        self.assertIn("café preto sem açúcar", injected)
        self.assertIn("Refatorar sistema de memória", injected)
        self.assertIn("Testar injeção em camadas", injected)
        self.assertIn(stored["memory_id"], ids)

    def test_on_demand_memory_organize_uses_flash_and_reverts_on_rewind(self):
        scope = self.memory.scope(*self.scope[:2])
        first = self.send("Eu uso tema claro no editor.")
        self.bridge.store.finish(first, "completed", "Anotado.")
        old_id = self.memory.model_call(scope, first, "memory_store", {
            "content": "Usuário usa tema claro no editor.",
            "category": "preference",
        }, set())["memory_id"]

        class FakeAccounts:
            def get(self, account_id):
                return {"models": json.dumps([
                    {"id": "gemini-2.5-pro"},
                    {"id": "gemini-2.5-flash"},
                    {"id": "gemini-2.5-flash-image"},
                ])}

        used_models = []

        class FakeProvider:
            accounts = FakeAccounts()

            def turn_selected(self, selected, history, tools, instructions, emit, cancelled, **kwargs):
                used_models.append(selected["model"])
                payload = {
                    "memories": [{
                        "content": "Usuário mudou para tema escuro no editor.",
                        "category": "preference",
                        "subject": "editor",
                        "tags": ["tema", "editor"],
                        "emotional_intensity": 0.7,
                        "confidence": 0.98,
                        "supersedes_id": old_id,
                    }],
                    "entities": [{
                        "name": "Órbita",
                        "entity_type": "project",
                        "description": "IDE móvel no Termux",
                    }],
                    "focus": {"topic": "Tema escuro", "rationale": "Preferência atualizada"},
                }
                return [{"type": "message", "role": "assistant",
                         "content": [{"type": "output_text", "text": json.dumps(payload)}]}]

        second = self.send("Mudei de ideia, agora só uso tema escuro no Órbita.")
        self.bridge.store.finish(second, "completed", "Tema escuro anotado!")
        self.memory.after(
            self.bridge.store,
            second,
            scope,
            provider=FakeProvider(),
            selected={"account_id": "acc1", "model": "gemini-2.5-pro"},
            assistant_text="Tema escuro anotado!",
        )
        # after() must NOT call Gemini Flash automatically.
        self.assertEqual(used_models, [])

        organize_job = self.send("Órbita, reorganiza as memórias.")
        report = self.memory.organize(
            scope,
            organize_job,
            self.bridge.store.retired(),
            provider=FakeProvider(),
            selected={"account_id": "acc1", "model": "gemini-2.5-pro"},
        )
        self.bridge.store.finish(organize_job, "completed", "Mente reorganizada!")
        self.assertEqual(report["status"], "organized")
        self.assertTrue(report["llm_used"])
        self.assertEqual(report["model_used"], "gemini-2.5-flash")
        self.assertEqual(report["turns_processed"], 1)
        self.assertEqual(report["memories_superseded"], [old_id])
        self.assertEqual(used_models, ["gemini-2.5-flash"])

        active = self.bridge.dispatch("memory.list", {"session_id": self.session["id"]})["items"]
        self.assertTrue(any("tema escuro" in item["content"] for item in active))
        self.assertFalse(any(item["id"] == old_id for item in active))

        # Rewinding the organize turn must remove the new memory and restore the superseded one.
        self.send("Outro rumo.", rewind_id=organize_job["id"] + "-u")
        restored = self.bridge.dispatch("memory.list", {"session_id": self.session["id"]})["items"]
        self.assertTrue(any(item["id"] == old_id for item in restored))
        self.assertFalse(any("tema escuro" in item["content"] for item in restored))

    def test_stdio_handshake_with_vendored_memory_server(self):
        executable = Path(__file__).resolve().parents[1] / "memory_core" / "server.py"
        result = call_stdio([sys.executable, str(executable), "--db", str(self.state / "stdio.sqlite")], [
            {"id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
            {"method": "notifications/initialized"},
            {"id": 2, "method": "tools/list"},
        ])
        self.assertIn("memory_recall", {tool["name"] for tool in result["tools"]})


class GoogleFailoverTest(unittest.TestCase):
    def test_real_http_429_switches_account_and_restarts_only_the_model_turn(self):
        received = []

        class Server(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                if "loadCodeAssist" in self.path:
                    status, content_type = 200, "application/json"
                    body = b'{"paidTier":{"id":"g1-pro-tier"}}'
                elif "retrieveUserQuotaSummary" in self.path:
                    status = 200
                    content_type = "application/json"
                    body = json.dumps({"buckets": [{"remainingFraction": .7}]}).encode()
                else:
                    account = self.headers["Authorization"].split()[-1]
                    received.append(account)
                    if account == "alpha":
                        status, content_type, body = 429, "application/json", b'{"error":{"status":"RESOURCE_EXHAUSTED"}}'
                    else:
                        status, content_type = 200, "text/event-stream"
                        frame = {"response": {"candidates": [{"content": {"parts": [{"text": "Retomado."}]},
                                                             "finishReason": "STOP"}]}}
                        body = b"data: " + json.dumps(frame).encode() + b"\n\n"
                self.send_response(status)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with tempfile.TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), Server) as server:
            account = GoogleAccounts(Path(directory), ("local.apps.googleusercontent.com", "local-secret"))
            model = "gemini-4-hydrogen-sonar"
            with account.db() as db:
                for key in ("alpha", "beta"):
                    db.execute("INSERT INTO accounts VALUES (?,?,?,?,?,?,?,?)", (key, key, key, key, time.time() + 1200,
                               key + "-project", json.dumps([{"id": model}]), model))
            account.select("alpha", model)
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                url = f"http://127.0.0.1:{server.server_port}"
                positions = []
                selected = account.selection()
                with patch("google_accounts.CLOUD", url), patch("google_ide_provider.CLOUD", url):
                    output = GoogleIDEProvider(account).turn_selected(
                        selected, [{"role": "user", "content": "continue"}], [], "", lambda _: None, lambda: False,
                        on_account=positions.append)
                self.assertEqual(received, ["alpha", "beta"])
                self.assertEqual(positions, [2])
                self.assertEqual(selected["account_id"], "beta")
                self.assertEqual(output[0]["content"][0]["text"], "Retomado.")
                self.assertEqual(account.selection()["account_id"], "alpha")
            finally:
                server.shutdown()
                worker.join()
