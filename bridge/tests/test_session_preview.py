"""Session boundaries, grounding persistence and preview readiness."""

from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import socket
import sys
import tempfile
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from google_ide_provider import merge_grounding, visible_answer
from hermes_state import Conflict, Store
from workspace_ops import WorkspaceOps


class SessionPreviewTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        self.home = root / "home"
        self.home.mkdir()
        for path in ("site", "app"):
            (self.home / path).mkdir()
        self.state = root / "runtime" / "state"
        self.work = WorkspaceOps(self.state, {"root": self.home}, chat_output=self.home)
        self.addCleanup(self.work.close)
        self.store = Store(self.state)

    def test_session_identity_and_history(self):
        site = self.work.focus_chat_folder("site")
        with ThreadPoolExecutor(max_workers=2) as pool:
            first, second = pool.map(self.store.folder_session, [site, site])
        other = self.store.folder_session(self.work.focus_chat_folder("app"))
        self.assertEqual(first["id"], second["id"])
        self.assertNotEqual(first["id"], other["id"])
        personal = self.store.create_job("chat", {"type": "chat", "text": "Oi"}, local=True, agent=True)
        dev = self.store.create_job("chat", {"type": "dev", "text": "Analise", "session_id": first["id"]},
                                    local=True, agent=True)
        with self.assertRaises(Conflict):
            self.store.create_job("chat", {"type": "chat", "text": "Oi", "session_id": first["id"]})
        grounding = {"queries": ["previsão"], "sources": [{"url": "https://example.com"}], "citations": []}
        self.store.finish(personal, "completed", "Resposta", grounding=grounding)
        self.assertEqual(self.store.public_job(personal)["grounding"], grounding)
        history = self.store.sessions("history", {"session_id": personal["session_id"]})
        self.assertEqual(history["items"][-1]["grounding"], grounding)
        self.assertEqual([item["id"] for item in self.store.sessions("list", {"type": "chat"})["items"]],
                         [personal["session_id"]])
        self.assertEqual({item["folderPath"] for item in self.store.sessions("list", {"type": "dev"})["items"]},
                         {"site", "app"})
        self.assertEqual(self.store.sessions("history", {"session_id": dev["session_id"]})["items"][0]["text"],
                         "Analise")

    def test_steer_survives_old_checkpoint_and_blocks_stale_model_output(self):
        import json

        job = self.store.create_job("chat", {"type": "chat", "text": "Pedido inicial"}, local=True, agent=True)
        old_payload = json.loads(job["payload"])
        instruction = "Mude a tarefa: " + "nova instrução " * 40
        self.store.steer_job(job["id"], instruction)
        self.assertTrue(self.store.agent_checkpoint(job, old_payload, "running"))
        self.assertFalse(self.store.agent_checkpoint(job, old_payload, "running", steer_cursor=0))
        self.assertNotEqual(self.store.finish(job, "completed", "Resposta antiga", steer_cursor=0)["state"],
                            "completed")
        pending = self.store.pending_steers(job["id"], 0)
        self.assertEqual([item["text"] for item in pending], [instruction.strip()])
        cursor = pending[-1]["seq"]
        self.assertFalse(self.store.pending_steers(job["id"], cursor))
        self.assertEqual(self.store.finish(job, "completed", "Resposta atualizada", steer_cursor=cursor)["state"],
                         "completed")
        history = self.store.sessions("history", {"session_id": job["session_id"]})["items"]
        self.assertEqual([item["text"] for item in history],
                         ["Pedido inicial", instruction.strip(), "Resposta atualizada"])
        with self.assertRaises(ValueError):
            self.store.steer_job(job["id"], "Chegou tarde")

    def test_steer_with_images_preserves_and_hydrates_both_messages(self):
        import base64
        import json
        from agent_runner import AgentRunner

        png_a = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"A" * 16).decode()
        png_b = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"B" * 16).decode()
        job = self.store.create_job(
            "chat",
            {"type": "chat", "text": "Primeira foto", "images": [{"mime": "image/png", "data": png_a}]},
            local=True,
            agent=True,
        )
        self.store.steer_job(job["id"], "", images=[{"mime": "image/png", "data": png_b}])
        pending = self.store.pending_steers(job["id"], 0)
        self.assertEqual(len(pending), 1)
        self.assertEqual(pending[0]["text"], "Analyze the attached images.")
        self.assertTrue(pending[0]["has_images"])

        captured_histories = []

        class FakeProvider:
            model = "fake-vision"

            def turn(self, history, tools, instructions, emit, cancelled, **kwargs):
                captured_histories.append(history)
                return [{"type": "message", "content": [{"type": "output_text", "text": "Vi as duas fotos."}]}]

        import threading
        runner = AgentRunner(self.store, self.work, FakeProvider(), threading.Event())
        self.addCleanup(runner.close)
        payload = json.loads(job["payload"])
        payload["agent"]["history"].append({"role": "user", "content": "[PostToolUse hook output]"})
        runner.model_turn(job, payload, payload["agent"], set(), child=None)
        self.assertEqual(len(captured_histories), 1)
        user_msgs = [item for item in captured_histories[0] if item.get("role") == "user"]
        self.assertEqual(len(user_msgs), 3)
        self.assertEqual(user_msgs[0]["images"][0]["data"], png_a)
        self.assertNotIn("images", user_msgs[1])
        self.assertEqual(user_msgs[2]["images"][0]["data"], png_b)

        history = self.store.sessions("history", {"session_id": job["session_id"]})["items"]
        self.assertEqual(len(history[0]["images"]), 1)
        self.assertEqual(len(history[1]["images"]), 1)

    def test_detects_port_in_real_python_server(self):
        (self.home / "site" / "index.html").write_text("Órbita", encoding="utf-8")
        (self.home / "app" / "package.json").write_text("{}", encoding="utf-8")
        site = self.work.focus_chat_folder("site")["workspace"]
        app = self.work.focus_chat_folder("app")["workspace"]
        self.assertEqual(self.work.suggest_run({"workspace": site})["port"], 8000)
        self.assertEqual(self.work.suggest_run({"workspace": app})["command"], "npm run dev")
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        started = self.work.start_run({"workspace": site, "confirm": True,
                                       "argv": [sys.executable, "-u", "-m", "http.server", str(port),
                                                "--bind", "127.0.0.1"]})["process"]
        deadline = time.monotonic() + 8
        process = started
        while time.monotonic() < deadline:
            process = self.work.poll_process({"id": started["id"], "cursor": 0})["process"]
            if process.get("preview_ready"):
                break
            time.sleep(.1)
        self.assertEqual(process["port"], port)
        self.assertTrue(process["preview_ready"])
        self.assertTrue(self.work.loopback_preview({"port": port, "path": "/index.html"})["reachable"])


class GroundingTest(unittest.TestCase):
    def test_grounding_with_utf8_citation_offsets(self):
        text = "🌙 Órbita pesquisou."
        snippet = "Órbita"
        start = len("🌙 ".encode())
        data = {"queries": [], "sources": [], "citations": []}
        frame = {"webSearchQueries": ["Órbita"], "groundingChunks": [
            {"web": {"uri": "https://example.com/news", "title": "Notícias"}},
            {"web": {"uri": "javascript:bad"}},
        ], "groundingSupports": [
            {"segment": {"text": snippet, "startIndex": start, "endIndex": start + len(snippet.encode())},
             "groundingChunkIndices": [0, 1]},
        ]}
        merge_grounding(data, frame, text)
        merge_grounding(data, frame, text)
        self.assertEqual(data["queries"], ["Órbita"])
        self.assertEqual(data["citations"], [{"end": 8, "source": 1}])
        self.assertEqual(data["sources"][0]["snippet"], snippet)
        self.assertEqual(len(data["sources"]), 1)

    def test_empty_tool_delimiters_never_become_a_message(self):
        for text in ("}", " { ", "[]", "\n{\n}\n"):
            self.assertEqual(visible_answer(text), "")
        self.assertEqual(visible_answer("Resposta útil\n}"), "Resposta útil")
        self.assertEqual(visible_answer('{"a":\n1\n}'), '{"a":\n1\n}')


if __name__ == "__main__":
    unittest.main()
