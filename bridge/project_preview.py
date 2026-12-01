"""Loopback-only static previews with project-scoped assets and no directory index."""

from http import cookies
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
import re
import secrets
import stat
import threading
import time
from urllib.parse import quote, parse_qs, unquote, urlsplit

STATIC_TYPES = {
    ".html": "text/html", ".htm": "text/html", ".css": "text/css",
    ".js": "text/javascript", ".mjs": "text/javascript", ".jsx": "text/plain",
    ".ts": "text/plain", ".tsx": "text/plain", ".txt": "text/plain",
    ".md": "text/plain", ".json": "application/json", ".webmanifest": "application/manifest+json",
    ".svg": "image/svg+xml", ".png": "image/png", ".jpg": "image/jpeg", ".jpeg": "image/jpeg",
    ".gif": "image/gif", ".webp": "image/webp", ".avif": "image/avif", ".ico": "image/x-icon",
    ".pdf": "application/pdf", ".wasm": "application/wasm", ".xml": "application/xml",
    ".woff": "font/woff", ".woff2": "font/woff2", ".ttf": "font/ttf", ".otf": "font/otf",
    ".mp4": "video/mp4", ".webm": "video/webm", ".mp3": "audio/mpeg", ".m4a": "audio/mp4",
    ".ogg": "audio/ogg", ".wav": "audio/wav", ".flac": "audio/flac", ".vtt": "text/vtt",
    ".csv": "text/plain", ".map": "application/json",
}
MAX_FILE = 128 * 1024 * 1024


def standalone_preview_mime(path):
    mime = STATIC_TYPES.get(path.suffix.lower(), "")
    if mime in {"text/html", "application/pdf"} or mime.startswith(("image/", "video/", "audio/")):
        return mime
    return None


class ProjectPreview:
    def __init__(self, resolve_asset):
        self.token = secrets.token_urlsafe(32)
        self.cookie = "orbita_preview_" + secrets.token_hex(6)
        self.last_used = time.monotonic()
        preview = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                preview.serve(self, send_body=True)

            def do_HEAD(self):
                preview.serve(self, send_body=False)

            def log_message(self, *_):
                pass

            def setup(self):
                self.request.settimeout(8)
                super().setup()

        self.resolve_asset = resolve_asset
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_port
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": .1}, daemon=True)
        self.thread.start()

    def url(self, path):
        self.last_used = time.monotonic()
        return f"http://127.0.0.1:{self.port}/_orbita_preview?key={self.token}&path={quote(path, safe='')}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def serve(self, handler, *, send_body):
        if handler.headers.get("Host") != f"127.0.0.1:{self.port}" or not handler.path.startswith("/"):
            handler.send_error(403)
            return
        try:
            url = urlsplit(handler.path)
            path = unquote(url.path, errors="strict")
            if url.netloc or path.startswith("//") or len(path) > 4096:
                raise ValueError
            if path == "/_orbita_preview":
                values = parse_qs(url.query, max_num_fields=4)
                if not secrets.compare_digest(values.get("key", [""])[0], self.token):
                    handler.send_error(403)
                    return
                target = values.get("path", [""])[0]
                self.resolve_asset(target)
                handler.send_response(303)
                handler.send_header("Set-Cookie", f"{self.cookie}={self.token}; Path=/; SameSite=Strict; HttpOnly")
                handler.send_header("Referrer-Policy", "no-referrer")
                handler.send_header("Location", "/" + quote(target, safe="/"))
                handler.end_headers()
                return
            jar = cookies.SimpleCookie(handler.headers.get("Cookie", ""))
            if self.cookie not in jar or not secrets.compare_digest(jar[self.cookie].value, self.token):
                handler.send_error(403)
                return
            asset = self.resolve_asset(path.lstrip("/") or "index.html")
            with os.fdopen(os.open(asset, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
                metadata = os.fstat(stream.fileno())
                size = metadata.st_size
                if not stat.S_ISREG(metadata.st_mode) or size > MAX_FILE:
                    raise ValueError
                start, end = 0, size - 1
                status = 200
                range_header = handler.headers.get("Range")
                if range_header:
                    match = re.fullmatch(r"bytes=(\d*)-(\d*)", range_header)
                    if not match or not (match[1] or match[2]) or size == 0:
                        handler.send_error(416)
                        return
                    if match[1]:
                        start = int(match[1])
                        end = min(end, int(match[2])) if match[2] else end
                    else:
                        start = max(0, size - int(match[2]))
                    if not 0 <= start <= end:
                        handler.send_error(416)
                        return
                    status = 206
                self.last_used = time.monotonic()
                handler.send_response(status)
                handler.send_header("Content-Type", STATIC_TYPES.get(asset.suffix.lower(), "text/plain"))
                handler.send_header("Content-Length", str(end - start + 1))
                handler.send_header("Cache-Control", "no-store")
                handler.send_header("Referrer-Policy", "no-referrer")
                handler.send_header("X-Content-Type-Options", "nosniff")
                handler.send_header("Accept-Ranges", "bytes")
                if status == 206:
                    handler.send_header("Content-Range", f"bytes {start}-{end}/{size}")
                handler.end_headers()
                if send_body:
                    stream.seek(start)
                    remaining = end - start + 1
                    while remaining:
                        block = stream.read(min(65_536, remaining))
                        if not block:
                            break
                        handler.wfile.write(block)
                        remaining -= len(block)
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            pass
        except (OSError, ValueError, KeyError, cookies.CookieError):
            handler.send_error(404)
