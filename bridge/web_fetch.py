"""Safe, paginated HTTP/HTTPS page fetcher modeled after Claude Code WebFetch."""

from html.parser import HTMLParser
import ipaddress
import re
import socket
from urllib.error import HTTPError, URLError
from urllib.parse import urljoin, urlparse
from urllib.request import HTTPRedirectHandler, Request, build_opener

MAX_FETCH_BYTES = 1_500_000
PAGE_CHUNK_CHARS = 30_000
USER_AGENT = "OrbitaNight/3.1 (+https://orbita.local)"


class _TextExtractor(HTMLParser):
    SKIP_TAGS = {"script", "style", "noscript", "svg", "head", "template"}
    BLOCK_TAGS = {
        "p", "div", "section", "article", "header", "footer", "main", "aside",
        "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr", "br", "hr", "pre", "blockquote",
    }

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self._skip_depth = 0
        self._in_title = False
        self.title_parts = []
        self.parts = []

    def handle_starttag(self, tag, attrs):
        name = tag.lower()
        if name == "title":
            self._in_title = True
        if name in self.SKIP_TAGS:
            self._skip_depth += 1
        elif self._skip_depth == 0 and name in self.BLOCK_TAGS:
            self.parts.append("\n")

    def handle_endtag(self, tag):
        name = tag.lower()
        if name == "title":
            self._in_title = False
        if name in self.SKIP_TAGS and self._skip_depth > 0:
            self._skip_depth -= 1
        elif self._skip_depth == 0 and name in self.BLOCK_TAGS:
            self.parts.append("\n")

    def handle_data(self, data):
        if self._in_title:
            self.title_parts.append(data)
        if self._skip_depth == 0:
            self.parts.append(data)


def _validate_public_url(raw_url):
    parsed = urlparse(str(raw_url or "").strip())
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        raise ValueError("Informe uma URL http:// ou https:// válida.")
    host = parsed.hostname.strip().lower()
    if host in {"localhost", "localhost.localdomain"} or host.endswith(".local"):
        raise ValueError("Endereços locais ou privados não são permitidos no web_fetch.")
    try:
        infos = socket.getaddrinfo(host, parsed.port or (443 if parsed.scheme == "https" else 80), type=socket.SOCK_STREAM)
    except socket.gaierror as exc:
        raise ValueError(f"Não foi possível resolver o host {host}: {exc}") from exc
    if not infos:
        raise ValueError(f"Host sem endereço resolvível: {host}")
    for info in infos:
        addr_text = info[4][0].split("%")[0]
        ip = ipaddress.ip_address(addr_text)
        if (ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_multicast
                or ip.is_reserved or ip.is_unspecified):
            raise ValueError(f"Endereço privado ou restrito bloqueado: {addr_text}")
    return parsed.geturl()


class _SafeRedirectHandler(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        target = urljoin(req.full_url, newurl)
        _validate_public_url(target)
        return super().redirect_request(req, fp, code, msg, headers, target)


def _html_to_text(html_text):
    parser = _TextExtractor()
    parser.feed(html_text)
    parser.close()
    title = re.sub(r"\s+", " ", "".join(parser.title_parts)).strip()
    raw = "".join(parser.parts)
    lines = [re.sub(r"[ \t\r\f\v]+", " ", line).strip() for line in raw.splitlines()]
    cleaned = "\n".join(line for line in lines if line)
    cleaned = re.sub(r"\n{3,}", "\n\n", cleaned)
    return title, cleaned


def web_fetch(url, *, offset=0, timeout=20):
    safe_url = _validate_public_url(url)
    start_offset = max(0, int(offset or 0))
    opener = build_opener(_SafeRedirectHandler())
    request = Request(safe_url, headers={"User-Agent": USER_AGENT, "Accept": "text/html,application/json,text/plain;q=0.9,*/*;q=0.5"})
    try:
        with opener.open(request, timeout=timeout) as response:
            final_url = response.geturl()
            _validate_public_url(final_url)
            content_type = (response.headers.get("Content-Type") or "").lower()
            charset = response.headers.get_content_charset() or "utf-8"
            raw = response.read(MAX_FETCH_BYTES + 1)
    except (HTTPError, URLError, TimeoutError, OSError) as exc:
        raise ValueError(f"Falha ao acessar a URL: {exc}") from exc
    if len(raw) > MAX_FETCH_BYTES:
        raw = raw[:MAX_FETCH_BYTES]
    text = raw.decode(charset, errors="replace")
    title = ""
    if "html" in content_type or "<html" in text[:400].lower():
        title, text = _html_to_text(text)
    total_chars = len(text)
    end_offset = min(total_chars, start_offset + PAGE_CHUNK_CHARS)
    chunk = text[start_offset:end_offset]
    truncated = end_offset < total_chars
    return {
        "url": final_url,
        "title": title,
        "content_type": content_type,
        "offset": start_offset,
        "next_offset": end_offset if truncated else None,
        "total_chars": total_chars,
        "truncated": truncated,
        "content": chunk,
    }
