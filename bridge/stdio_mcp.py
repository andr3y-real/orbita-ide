"""Bounded stdio JSON-RPC client for configured MCP servers."""

import json
import os
import selectors
import subprocess
import time


def call_stdio(argv, requests, *, environment=None):
    process = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                               env=environment)
    buffer = b""
    deadline = time.monotonic() + 15
    try:
        with selectors.DefaultSelector() as selector:
            selector.register(process.stdout, selectors.EVENT_READ)
            for item in requests:
                process.stdin.write(json.dumps({"jsonrpc": "2.0", **item}).encode() + b"\n")
                process.stdin.flush()
                if "id" not in item:
                    continue
                answer = None
                while answer is None:
                    while b"\n" in buffer:
                        line, buffer = buffer.split(b"\n", 1)
                        message = json.loads(line)
                        if message.get("id") == item["id"]:
                            answer = message
                            break
                    if answer is not None:
                        break
                    if not selector.select(max(0, deadline - time.monotonic())):
                        raise ValueError("Server MCP has exceeded its response time.")
                    chunk = os.read(process.stdout.fileno(), 16384)
                    if not chunk or len(buffer) + len(chunk) > 1048576:
                        raise ValueError("Server MCP returned an invalid response.")
                    buffer += chunk
                if "error" in answer:
                    raise ValueError("Server MCP refused the operation.")
            return answer.get("result", {})
    except (OSError, TypeError, KeyError) as exc:
        raise ValueError("Server MCP became unavailable.") from exc
    finally:
        process.terminate()
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        process.stdin.close()
        process.stdout.close()
