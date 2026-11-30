"""Background shell and WebSocket sources for an active conversation."""
import base64
import hashlib
import json
import os
import re
import selectors
import signal
import socket
import ssl
import struct
import subprocess
import threading
import time
from urllib.parse import urlsplit

from hermes_state import TERMINAL
from workspace_ops import redact_terminal_output

DEFAULT_TIMEOUT = 300_000
MAX_TIMEOUT = 3_600_000
MAX_FRAME = 1_048_576
SUBPROTOCOL = re.compile(r"[!#$%&'*+.^_`|~0-9a-zA-Z-]+")


def websocket_options(value):
    if not isinstance(value, dict) or not isinstance(value.get("url"), str):
        raise ValueError("Provide a WebSocket URL.")
    url = value["url"]
    if not url.isascii() or any(ord(char) <= 32 or ord(char) == 127 for char in url):
        raise ValueError("Use a WebSocket URL without whitespace.")
    parsed = urlsplit(url)
    if parsed.scheme not in {"ws", "wss"} or not parsed.hostname or parsed.username is not None or parsed.fragment:
        raise ValueError("Use a ws:// or wss:// URL without credentials or a fragment.")
    port = parsed.port
    protocols = value.get("protocols", [])
    if (not isinstance(protocols, list)
            or any(not isinstance(item, str) or not SUBPROTOCOL.fullmatch(item) for item in protocols)
            or len(set(protocols)) != len(protocols)):
        raise ValueError("Use unique WebSocket subprotocol names.")
    return parsed, port or (443 if parsed.scheme == "wss" else 80), protocols


class WebSocketSource:
    def __init__(self, options, publish, register_socket):
        self.options = options
        self.publish = publish
        self.register_socket = register_socket

    @staticmethod
    def read(stream, count):
        data = stream.read(count)
        if len(data) != count:
            raise EOFError("WebSocket disconnected.")
        return data

    @staticmethod
    def send_control(connection, opcode, payload):
        mask = os.urandom(4)
        connection.sendall(bytes((0x80 | opcode, 0x80 | len(payload))) + mask
                           + bytes(item ^ mask[i % 4] for i, item in enumerate(payload)))

    def listen(self):
        url, port, protocols = websocket_options(self.options)
        connection = socket.create_connection((url.hostname, port), timeout=10)
        try:
            self.register_socket(connection)
            if url.scheme == "wss":
                connection = ssl.create_default_context().wrap_socket(
                    connection, server_hostname=url.hostname, do_handshake_on_connect=False)
                self.register_socket(connection)
                connection.do_handshake()
            key = base64.b64encode(os.urandom(16)).decode()
            expected = base64.b64encode(hashlib.sha1(
                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
            path = (url.path or "/") + ("?" + url.query if url.query else "")
            headers = [
                f"GET {path} HTTP/1.1", f"Host: {url.netloc}", "Upgrade: websocket",
                "Connection: Upgrade", f"Sec-WebSocket-Key: {key}", "Sec-WebSocket-Version: 13",
            ]
            if protocols:
                headers.append("Sec-WebSocket-Protocol: " + ", ".join(protocols))
            connection.sendall(("\r\n".join(headers) + "\r\n\r\n").encode("ascii"))
            with connection.makefile("rb") as stream:
                status = stream.readline(8192).split()
                if len(status) < 2 or status[1] != b"101":
                    raise ValueError("WebSocket upgrade was rejected.")
                response = {}
                size = 0
                while True:
                    line = stream.readline(8192)
                    size += len(line)
                    if line == b"\r\n":
                        break
                    if not line or size > 65536 or b":" not in line:
                        raise ValueError("Malformed WebSocket response.")
                    name, value = line.decode("ascii").split(":", 1)
                    response[name.lower()] = value.strip()
                if (response.get("sec-websocket-accept") != expected
                        or response.get("upgrade", "").lower() != "websocket"
                        or "upgrade" not in {item.strip() for item in response.get("connection", "").lower().split(",")}
                        or response.get("sec-websocket-extensions")
                        or ("sec-websocket-protocol" in response and response["sec-websocket-protocol"] not in protocols)):
                    raise ValueError("Invalid WebSocket handshake.")
                connection.settimeout(None)
                return self.frames(connection, stream)
        finally:
            connection.close()

    def frames(self, connection, stream):
        message = bytearray()
        kind = None
        while True:
            first, second = self.read(stream, 2)
            last, opcode, length = bool(first & 128), first & 15, second & 127
            if first & 112 or second & 128:
                raise ValueError("Unsupported WebSocket frame.")
            if length == 126:
                length = struct.unpack("!H", self.read(stream, 2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self.read(stream, 8))[0]
            if opcode >= 8:
                if not last or length > 125 or opcode not in {8, 9, 10}:
                    raise ValueError("Invalid WebSocket control frame.")
                data = self.read(stream, length)
                if opcode == 8:
                    self.send_control(connection, 8, data)
                    return "WebSocket closed."
                if opcode == 9:
                    self.send_control(connection, 10, data)
                continue
            if length + len(message) > MAX_FRAME:
                raise ValueError("WebSocket frame exceeded the message size limit.")
            if opcode in {1, 2} and kind is None:
                kind = opcode
            elif opcode != 0 or kind is None:
                raise ValueError("Invalid WebSocket continuation.")
            message += self.read(stream, length)
            if last:
                self.publish([message.decode("utf-8") if kind == 1 else f"[Binary frame · {len(message)} bytes]"])
                message.clear()
                kind = None


class Watch:
    def __init__(self, spec, publish, finished):
        self.spec = spec
        self.publish = publish
        self.finished = finished
        self.lock = threading.Lock()
        self.stopped = threading.Event()
        self.connection = None
        self.process = None
        self.reason = ""
        self.thread = threading.Thread(target=self.run, name="orbita-monitor", daemon=True)
        self.timer = None

    def start(self):
        if self.spec["timeout_ms"]:
            self.timer = threading.Timer(self.spec["timeout_ms"] / 1000, self.stop, args=("Monitor timed out.",))
            self.timer.daemon = True
            self.timer.start()
        self.thread.start()

    @staticmethod
    def kill(process):
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass

    @staticmethod
    def disconnect(connection):
        try:
            connection.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        connection.close()

    def stop(self, reason):
        with self.lock:
            if self.stopped.is_set():
                return
            self.reason = reason
            self.stopped.set()
            if self.process:
                self.kill(self.process)
            if self.connection:
                self.disconnect(self.connection)

    def register_socket(self, connection):
        with self.lock:
            self.connection = connection
            if self.stopped.is_set():
                self.disconnect(connection)
                raise EOFError(self.reason)

    def shell(self):
        env = {key: value for key, value in os.environ.items() if not key.startswith("ORBITA_")}
        with subprocess.Popen(self.spec["argv"], cwd=self.spec["cwd"], env=env, start_new_session=True,
                              stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as process:
            with self.lock:
                self.process = process
                if self.stopped.is_set():
                    self.kill(process)
            try:
                buffer = b""
                batch = []
                characters = 0
                sent = time.monotonic()
                with selectors.DefaultSelector() as selector:
                    selector.register(process.stdout, selectors.EVENT_READ)
                    while not self.stopped.is_set():
                        if selector.select(.15):
                            block = os.read(process.stdout.fileno(), 16384)
                            if not block:
                                break
                            parts = (buffer + block).split(b"\n")
                            buffer = parts.pop()
                            if len(buffer) > MAX_FRAME:
                                raise ValueError("Monitor received a line larger than the output buffer.")
                            for line in parts:
                                if line.strip():
                                    batch.append(line[:8192].decode(errors="replace").rstrip("\r"))
                                    characters += len(line)
                        if batch and (time.monotonic() - sent >= .15 or characters >= 32768):
                            self.publish(batch)
                            batch, characters, sent = [], 0, time.monotonic()
                if buffer.strip() and not self.stopped.is_set():
                    batch.append(buffer[:8192].decode(errors="replace").rstrip("\r"))
                if batch:
                    self.publish(batch)
                return f"Process exited with code {process.wait()}."
            except BaseException:
                if process.poll() is None:
                    self.kill(process)
                raise

    def run(self):
        reason = "Monitor finished."
        try:
            if not self.stopped.is_set():
                reason = (WebSocketSource(self.spec["ws"], self.publish, self.register_socket).listen()
                          if "ws" in self.spec else self.shell())
        except (EOFError, OSError, ValueError) as error:
            reason = str(error) or "Monitor disconnected."
        finally:
            if self.timer:
                self.timer.cancel()
            with self.lock:
                if self.process and self.process.poll() is None:
                    self.kill(self.process)
                    self.process.wait()
                self.stopped.set()
            self.finished(self.reason or reason)


class AgentMonitors:
    def __init__(self, store):
        self.store = store
        self.wake = lambda: None
        self.lock = threading.Lock()
        self.watches = {}
        self.closed = False

    def event(self, job_id, spec, kind, **fields):
        with self.store.database(write=True) as db:
            job = self.store.get_job(db, job_id)
            if job["state"] in TERMINAL or job["cancel_requested"]:
                return
            item = {"id": spec["id"], "description": spec["description"],
                    "source": "websocket" if "ws" in spec else "shell", "kind": kind, **fields}
            self.store.add_event(db, job_id, "monitor.event", json.dumps(item, ensure_ascii=False))
        self.wake()

    def start(self, job_id, spec):
        key = (job_id, spec["id"])
        sent = time.monotonic()
        available, dropped = 12.0, 0
        suppressed_at = None

        def publish(lines):
            nonlocal sent, available, dropped, suppressed_at
            moment = time.monotonic()
            available = min(12, available + (moment - sent) * 4)
            sent = moment
            if available < 1:
                dropped += len(lines)
                if suppressed_at is None:
                    suppressed_at = moment
                elif moment - suppressed_at > 30:
                    watch.stop("Monitor stopped because the source produced too much output.")
                return
            available -= 1
            safe = [redact_terminal_output(line.encode()).decode(errors="replace")[:8192] for line in lines[-80:]]
            if dropped or len(lines) > len(safe):
                safe.insert(0, f"[{dropped + len(lines) - len(safe)} lines omitted]")
            dropped, suppressed_at = 0, None
            self.event(job_id, spec, "output", lines=safe)

        def finished(reason):
            try:
                self.event(job_id, spec, "ended", reason=reason[:1000], omitted=dropped)
            finally:
                with self.lock:
                    self.watches.pop(key, None)
                self.wake()

        watch = Watch(spec, publish, finished)
        with self.lock:
            if self.closed:
                raise ValueError("The bridge is closing.")
            if key in self.watches:
                return
            self.event(job_id, spec, "started", timeout_ms=spec["timeout_ms"])
            self.watches[key] = watch
            watch.start()

    def active(self, job_id):
        with self.lock:
            return {identifier for owner, identifier in self.watches if owner == job_id}

    def stop(self, job_id, identifier=None, reason="Monitor stopped."):
        with self.lock:
            selected = [watch for (owner, instance), watch in self.watches.items()
                        if owner == job_id and (identifier is None or identifier == instance)]
        for watch in selected:
            watch.stop(reason)
        return bool(selected)

    def close(self):
        with self.lock:
            self.closed = True
            watches = list(self.watches.values())
        for watch in watches:
            watch.stop("Bridge closed.")
        for watch in watches:
            watch.thread.join(timeout=11)
