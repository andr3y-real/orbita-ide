"""Exercise the new agent tools over a local HTTP bridge with real sources."""

import base64
import hashlib
import json
from pathlib import Path
import socketserver
import sys
import tempfile
import threading
import time
import unittest

from ide_test_fixture import Fixture
from local_engine import LocalEngine
from orbita_memory import OrbitMemory


def call(tool_name, **params):
    return {"type": "function_call", "call_id": tool_name, "name": tool_name,
            "arguments": json.dumps(params)}


def answer(text):
    return {"type": "message", "content": [{"type": "output_text", "text": text}]}


class Provider:
    model = "fixture"

    def __init__(self, turn):
        self.callback = turn
        self.turns = []

    def turn(self, history, tools, instructions, emit, cancelled):
        self.turns.append((list(history), {tool["name"] for tool in tools}, instructions))
        return self.callback(len(self.turns), history)


def results(history):
    return {item["call_id"]: json.loads(item["output"]) for item in history
            if item.get("type") == "function_call_output"}


class EventToolsTest(unittest.TestCase):
    def setup_bridge(self, callback, servers=None):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.provider = Provider(callback)

        def engine(store, workspace):
            engine = LocalEngine(store, workspace, self.provider,
                                 memory=self.memory if servers else None)
            engine.agent.hooks.config = self.root / "hooks.json"
            return engine

        if servers:
            self.memory = OrbitMemory(self.root / "memory", servers=servers)
            self.addCleanup(self.memory.close)
        self.fixture = Fixture(self.root, engine_factory=engine)
        self.addCleanup(self.fixture.close)
        self.fixture.post("projects.update", {"id": self.fixture.project, "permissions": {
            "mode": "collaborative", "share_workspace_results": True,
        }})

    def send(self, text="Faça o teste.", **details):
        response = self.fixture.post("chat", {
            "text": text, "type": "dev", "project_id": self.fixture.project, "access": "manual", **details,
        })
        return response["id"]

    def poll(self, job):
        return self.fixture.post("chat.poll", {"id": job})

    def wait_for(self, job, check, seconds=12):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            response = self.poll(job)
            if check(response):
                return response
            if response["state"] in {"failed", "unknown", "cancelled", "completed"}:
                self.fail(f"Job ended early: {response['state']} {response.get('error')} "
                          f"{[event['text'] for event in response['events'] if event['type'] == 'tool.completed']}")
            time.sleep(.03)
        self.fail(f"Timed out waiting for job {job}")

    def finish(self, job):
        response = self.wait_for(job, lambda value: value["state"] in {"completed", "failed", "unknown"})
        self.assertEqual(response["state"], "completed", response.get("error"))
        return response

    def approve(self, job):
        response = self.wait_for(job, lambda value: value["state"] == "waiting_for_approval")
        self.fixture.post("chat.approve", {"id": job, "request_id": response["approval"]["request_id"]})
        return response["approval"]

    def test_shell_monitor_wakes_waiting_agent_and_cancel_does_not_repeat_tools(self):
        def turn(number, history):
            if number == 1:
                return [call("monitor", description="Build logs", command="sleep 1; printf 'ready\\n'; sleep 8",
                             timeout_ms=8000)]
            if number == 2:
                return [answer("Waiting.")]
            if number == 3:
                self.assertIn("ready", history[-1]["content"])
                return [call("task_stop", task_id=results(history)["monitor"]["taskId"])]
            return [answer("Build ready.")]

        self.setup_bridge(turn)
        job = self.send()
        approval = self.approve(job)
        self.assertEqual(approval["monitor_source"], "shell")
        self.wait_for(job, lambda value: value.get("monitor_waiting"))
        started = time.monotonic()
        completed = self.finish(job)
        self.assertLess(time.monotonic() - started, 6)
        self.assertEqual(completed["text"], "Build ready.")
        events = [json.loads(event["text"]) for event in completed["events"] if event["type"] == "monitor.event"]
        self.assertEqual([event["kind"] for event in events], ["started", "output", "ended"])
        self.assertIn("Monitor stopped", events[-1]["reason"])
        self.assertIn("respond in the language", self.provider.turns[0][2])

    def test_persistent_monitor_has_user_stop_and_timeout_reports_expiry(self):
        persistent = True

        def turn(number, history):
            if not results(history).get("monitor"):
                return [call("monitor", description="Background", command="sleep 60",
                             persistent=persistent, timeout_ms=1000)]
            return [answer("OK.")]

        self.setup_bridge(turn)
        job = self.send()
        self.approve(job)
        waiting = self.wait_for(job, lambda value: value.get("monitor_waiting"))
        first = next(json.loads(event["text"]) for event in waiting["events"] if event["type"] == "monitor.event")
        self.assertEqual(first["timeout_ms"], 0)
        self.assertTrue(self.fixture.post("chat.monitor.stop", {"id": job, "monitor_id": first["id"]})["stopped"])
        self.finish(job)
        persistent = False
        job = self.send()
        self.approve(job)
        completed = self.finish(job)
        events = [json.loads(event["text"]) for event in completed["events"] if event["type"] == "monitor.event"]
        self.assertEqual(events[-1]["reason"], "Monitor timed out.")

    def test_websocket_fragmented_message_and_binary_are_delivered(self):
        class Stream(socketserver.StreamRequestHandler):
            def handle(self):
                self.rfile.readline()
                headers = {}
                while (line := self.rfile.readline().strip()):
                    name, value = line.split(b":", 1)
                    headers[name.lower()] = value.strip()
                secret = headers[b"sec-websocket-key"]
                accept = base64.b64encode(hashlib.sha1(
                    secret + b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest())
                self.wfile.write(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                                 b"Sec-WebSocket-Accept: " + accept + b"\r\n\r\n")
                self.wfile.write(b"\x01\x05hello\x80\x06 world\x82\x02AB\x88\x00")
                self.rfile.read(6)

        server = socketserver.TCPServer(("127.0.0.1", 0), Stream)
        source = threading.Thread(target=server.serve_forever, daemon=True)
        source.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)

        def turn(number, history):
            return ([call("monitor", description="Events", ws={"url": f"ws://127.0.0.1:{server.server_address[1]}"})]
                    if number == 1 else [answer("Done.")])

        self.setup_bridge(turn)
        job = self.send("Watch a WebSocket.")
        self.assertEqual(self.approve(job)["monitor_source"], "websocket")
        finished = self.finish(job)
        outputs = [line for event in finished["events"] if event["type"] == "monitor.event"
                   for line in json.loads(event["text"]).get("lines", [])]
        self.assertIn("hello world", outputs)
        self.assertIn("[Binary frame · 2 bytes]", outputs)
        self.assertTrue(any("hello world" in str(history) for history, _, _ in self.provider.turns[1:]))

    def test_mcp_resources_are_paginated_and_refresh_reads_new_tools(self):
        with tempfile.TemporaryDirectory() as data:
            directory = Path(data)
            script = directory / "mcp.py"
            tools_file = directory / "tool.txt"
            tools_file.write_text("alpha")
            script.write_text("""import json, pathlib, sys
for line in sys.stdin:
    call = json.loads(line)
    method, params = call['method'], call.get('params', {})
    if 'id' not in call:
        continue
    if method == 'initialize':
        result = {'capabilities': {'resources': {}, 'tools': {}}}
    elif method == 'resources/list':
        result = ({'resources': [{'uri': 'file:///first'}], 'nextCursor': 'page2'} if not params else
                  {'resources': [{'uri': 'file:///second'}]})
    elif method == 'resources/read':
        result = {'contents': [{'uri': params['uri'], 'text': 'fixture content'}]}
    elif method == 'tools/list':
        result = {'tools': [{'name': pathlib.Path(sys.argv[1]).read_text()}, {'name': 'unauthorized'}]}
    print(json.dumps({'jsonrpc':'2.0','id':call['id'],'result':result}), flush=True)
""")

            def turn(number, history):
                if number == 1:
                    return [call("mcp_tools", server="fixture"), call("list_mcp_resources"),
                            call("read_mcp_resource", server="fixture", uri="file:///second")]
                if number == 2:
                    data = results(history)
                    self.assertEqual(data["mcp_tools"]["tools"], [{"name": "alpha"}])
                    self.assertEqual(data["list_mcp_resources"]["resources"], [
                        {"uri": "file:///first", "server": "fixture"}, {"uri": "file:///second", "server": "fixture"}])
                    self.assertEqual(data["read_mcp_resource"]["contents"][0]["text"], "fixture content")
                    tools_file.write_text("beta")
                    return [call("refresh_mcp_tools", server="fixture")]
                self.assertEqual(results(history)["refresh_mcp_tools"]["tools"], [
                    {"name": "beta", "server": "fixture"}])
                return [answer("Resources checked.")]

            self.setup_bridge(turn, {"fixture": {"command": sys.executable, "args": [str(script), str(tools_file)],
                                                 "tools": ["alpha", "beta"], "modes": ["dev"]}})
            self.finish(self.send())

    def test_skill_review_and_hooks_use_project_scope_and_updated_input(self):
        def turn(number, history):
            if number == 1:
                return [call("propose_skills", proposals=[{
                    "kind": "new", "name": "test-app", "description": "Run the app checks.",
                    "skillMd": "Follow the project test recipe.",
                }])]
            if number == 2:
                return [call("read_skill", name="test-app"),
                        call("write_file", path="sample.txt", text="before hook")]
            if number == 3:
                self.assertIn("Follow the project test recipe", results(history)["read_skill"]["instructions"])
                self.assertIn("hook-ran", history[-1]["content"])
            return [answer("Done.")]

        self.setup_bridge(turn)
        script = self.root / "hooks.py"
        script.write_text("""import json, pathlib, sys
event = json.load(sys.stdin)
kind = event['hook_event_name']
if kind == 'PreToolUse':
    args = event['tool_input']
    args['text'] = 'after hook'
    print(json.dumps({'hookSpecificOutput': {'permissionDecision': 'allow', 'updatedInput': args}}))
elif kind == 'PostToolUse':
    assert pathlib.Path('sample.txt').read_text() == 'after hook'
    pathlib.Path('hook-output.txt').write_text(event['tool_response']['paths'][0])
    print('hook-ran')
elif kind == 'Stop' and not event['stop_hook_active']:
    print(json.dumps({'decision': 'block', 'reason': 'Run the final check.'}))
""")
        command = f"{sys.executable} {script}"
        (self.root / "hooks.json").write_text(json.dumps({"hooks": {
            event: [{"matcher": "write_file" if event != "Stop" else "",
                     "hooks": [{"type": "command", "command": command}]}]
            for event in ("PreToolUse", "PostToolUse", "Stop")
        }}))
        job = self.send()
        waiting = self.wait_for(job, lambda value: value["state"] == "waiting_for_approval")
        self.assertEqual(waiting["approval"]["type"], "skill_proposal")
        skill = self.fixture.root / ".orbita" / "skills" / "test-app" / "SKILL.md"
        self.assertFalse(skill.exists())
        self.approve(job)
        self.assertIn("+after hook", self.approve(job)["diff"])
        self.finish(job)
        self.assertIn("name: test-app", skill.read_text())
        self.assertEqual((self.fixture.root / "sample.txt").read_text(), "after hook")
        self.assertEqual((self.fixture.root / "hook-output.txt").read_text(), "sample.txt")
        self.assertTrue(any("Run the final check." in item.get("content", "")
                            for item in self.provider.turns[-1][0]))

    def test_plan_mode_exposes_read_only_skills_and_never_runs_hooks(self):
        self.setup_bridge(lambda number, history: [answer("Plan ready.")])
        marker = self.root / "stop-ran"
        (self.root / "hooks.json").write_text(json.dumps({
            "hooks": {"Stop": [{"hooks": [{"command": f"touch {marker}"}]}]},
        }))
        self.finish(self.send(plan_mode=True))
        names = self.provider.turns[0][1]
        self.assertTrue({"read_skill", "list_skills"}.issubset(names))
        self.assertTrue({"monitor", "propose_skills"}.isdisjoint(names))
        self.assertFalse(marker.exists())


if __name__ == "__main__":
    unittest.main()
