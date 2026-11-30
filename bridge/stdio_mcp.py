"""Bounded stdio JSON-RPC client for configured MCP servers."""

import json
import os
import selectors
import subprocess
import time


def call_stdio(argv, requests, *, environment=None, collect=None):
    process = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                               env=environment)
    buffer = b""
    deadline = time.monotonic() + 15
    try:
        with selectors.DefaultSelector() as selector:
            selector.register(process.stdout, selectors.EVENT_READ)

            def exchange(item):
                nonlocal buffer
                if time.monotonic() >= deadline:
                    raise ValueError("MCP server exceeded its response time.")
                process.stdin.write(json.dumps({"jsonrpc": "2.0", **item}).encode() + b"\n")
                process.stdin.flush()
                if "id" not in item:
                    return {}
                while True:
                    while b"\n" in buffer:
                        line, buffer = buffer.split(b"\n", 1)
                        message = json.loads(line)
                        if isinstance(message, dict) and message.get("id") == item["id"]:
                            if "error" in message:
                                raise ValueError("MCP server refused the operation.")
                            result = message.get("result", {})
                            if not isinstance(result, dict):
                                raise ValueError("MCP server returned an invalid response.")
                            return result
                    if not selector.select(max(0, deadline - time.monotonic())):
                        raise ValueError("MCP server exceeded its response time.")
                    chunk = os.read(process.stdout.fileno(), 16384)
                    if not chunk or len(buffer) + len(chunk) > 1048576:
                        raise ValueError("MCP server returned an invalid response.")
                    buffer += chunk

            result = {}
            for item in requests:
                result = exchange(item)
            if not collect:
                return result
            items = []
            cursors = set()
            while True:
                page = result.get(collect, [])
                if not isinstance(page, list):
                    raise ValueError("MCP server returned an invalid list.")
                items.extend(page)
                cursor = result.get("nextCursor")
                if not cursor:
                    return {collect: items}
                if not isinstance(cursor, str) or cursor in cursors:
                    raise ValueError("MCP server returned an invalid cursor.")
                cursors.add(cursor)
                result = exchange({**item, "id": len(cursors) + item["id"], "params": {"cursor": cursor}})
    except (OSError, TypeError, KeyError) as exc:
        raise ValueError("MCP server became unavailable.") from exc
    finally:
        process.terminate()
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        process.stdin.close()
        process.stdout.close()
