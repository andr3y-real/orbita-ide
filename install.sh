#!/usr/bin/env bash
set -euo pipefail

main() {
    local missing=()
    if ! command -v python3 >/dev/null && ! command -v python >/dev/null; then
        missing+=(python)
    fi
    if ! command -v git >/dev/null; then
        missing+=(git)
    fi
    if (( ${#missing[@]} )); then
        if ! command -v pkg >/dev/null; then
            echo "Run this installer on Termux. Missing dependencies: ${missing[*]}." >&2
            return 1
        fi
        printf '[TERMUX] Installing dependencies: %s\n' "${missing[*]}"
        pkg install -y "${missing[@]}"
    fi

    local python_bin=python3
    if ! command -v "$python_bin" >/dev/null; then
        python_bin=python
    fi
    "$python_bin" - "${BASH_SOURCE[0]}" "$@" <<'PY'
from contextlib import contextmanager
import fcntl
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


REPOSITORY_URL = "https://github.com/andr3y-real/orbita-ide.git"
RELEASE_TAG = "v1.0.15-fix"


class Terminal:
    def __init__(self):
        self.interactive = sys.stdout.isatty() and os.environ.get("TERM") != "dumb"
        self.color = self.interactive and "NO_COLOR" not in os.environ
        self.motion = self.interactive and not os.environ.get("CI") and os.environ.get("ORBITA_NO_ANIMATION") != "1"

    def style(self, text, code):
        return f"\033[{code}m{text}\033[0m" if self.color else text

    def banner(self):
        if self.interactive:
            art = r'''
            .-"""-.
       .---/       \---.
      (   |    )    |   )--*
       '---\       /---'
            '-...-'
'''
            print(self.style(art.rstrip(), "36"))
        print(self.style("  O R B I T A  /  I D E", "1;97"))
        print(self.style("  Termux bridge installer", "2") + "\n", flush=True)

    def step(self, number, label):
        print(self.style(f"[{number}/3]", "1;36"), self.style(label, "1"), flush=True)

    def note(self, label, tone="ok"):
        marker, color = ("[OK]", "32") if tone == "ok" else ("[!]", "33")
        print("  " + self.style(marker, color), label, flush=True)

    @contextmanager
    def wait(self, label):
        if not self.motion:
            print(f"  ... {label}", flush=True)
            yield
            return

        finished = threading.Event()
        width = max(1, shutil.get_terminal_size((64, 24)).columns - 1)

        def animate():
            frame = 0
            while not finished.is_set():
                position = 7 - abs(7 - frame % 14)
                orbit = "." * position + "*" + "." * (7 - position)
                line = f"  [{orbit}] {label}"[:width]
                print("\r" + self.style(line, "36"), end="", flush=True)
                frame += 1
                finished.wait(.085)

        animation = threading.Thread(target=animate, daemon=True)
        animation.start()
        try:
            yield
        finally:
            finished.set()
            animation.join()
            print("\r" + " " * min(width, len(label) + 13) + "\r", end="", flush=True)


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, url):
        return None


ENABLE_RECOVERY = """
from pathlib import Path
import re
import sys

sys.path.insert(0, sys.argv[1])
from local_services import atomic_private_write

home = Path.home() / ".termux"
homes = (home / "termux.properties", Path.home() / ".config/termux/termux.properties")
config = next((path for path in homes if path.is_file()), homes[0])
original = config.read_text(encoding="utf-8") if config.exists() else ""
setting = re.compile(r"^\\s*allow-external-apps\\s*[:=]", re.MULTILINE)
lines = [line for line in original.splitlines() if not setting.match(line)]
updated = "\\n".join(lines + ["allow-external-apps = true"]) + "\\n"
if original != updated:
    atomic_private_write(config.resolve(), updated)
print("Automatic recovery enabled in Termux.")
"""


def save_recovery(home, repo, state, port, write, allow_app):
    bridge_dir = repo / "bridge"
    command = [sys.executable, str(bridge_dir / "orbita_server.py"), "--state", str(state), "--port", str(port)]
    variables = {"ORBITA_TOKEN", "ORBITA_WORKSPACE_ROOTS", "ORBITA_MCP_SERVERS", "ORBITA_VOICE_SCRIPT",
                 "ORBITA_GOOGLE_OAUTH_CLIENT", "ORBITA_GOOGLE_CLIENT_ID", "ORBITA_GOOGLE_CLIENT_SECRET"}
    overrides = [f"export {name}={shlex.quote(os.environ[name])}" for name in sorted(variables) if name in os.environ]
    enable = shlex.join([sys.executable, "-c", ENABLE_RECOVERY, str(bridge_dir)])
    script = "\n".join([
        "set -eu",
        f"cd -- {shlex.quote(str(repo))}",
        'if [ "${1:-}" = "--allow-app" ] || [ "${1:-}" = "--configure-only" ]; then',
        f"    {enable}",
        "    if command -v termux-reload-settings >/dev/null; then termux-reload-settings || true; fi",
        "fi",
        '[ "${1:-}" != "--configure-only" ] || exit 0',
        *overrides,
        "exec " + shlex.join(command),
        "",
    ])
    helper = home / ".local/share/orbita-ide/recover.sh"
    write(helper, script)
    if allow_app and subprocess.run(["bash", str(helper), "--configure-only"]).returncode != 0:
        raise RuntimeError("Unable to enable automatic recovery on Termux.")


def status_error(opener, url, token):
    request = Request(url + "/v1/orbita/status", headers={"Authorization": "Bearer " + token})
    try:
        with opener.open(request, timeout=2) as response:
            if response.status != 200:
                return f"Unexpected response (HTTP {response.status})."
            status = json.load(response)
            if isinstance(status, dict) and status.get("ready") is True and status.get("api_version"):
                return None
            return "The status has not confirmed that the Órbita bridge is ready."
    except HTTPError as error:
        error.close()
        if error.code == 401:
            return "The bridge on that port rejected the token."
        return f"The bridge responded HTTP {error.code}."
    except (URLError, OSError):
        return "The bridge did not respond."
    except ValueError:
        return "The bridge returned an invalid status."


def find_repo(state, script, terminal):
    cwd = Path.cwd()
    candidates = [cwd, *cwd.parents]
    if script and Path(script).is_file():
        candidates.insert(0, Path(script).resolve().parent)
    checkout = state.parent / "releases" / RELEASE_TAG
    candidates.append(checkout)
    for candidate in candidates:
        if (candidate / "bridge" / "orbita_server.py").is_file():
            return candidate
    if checkout.exists():
        raise RuntimeError(f"Incomplete checkout at {checkout}. Run the installer from an Órbita checkout.")
    checkout.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".orbita-source-", dir=checkout.parent) as staging:
        source = Path(staging) / "source"
        with terminal.wait("Downloading Órbita code"):
            clone = subprocess.run(
                ["git", "clone", "--depth", "1", "--branch", RELEASE_TAG, REPOSITORY_URL, str(source)],
                capture_output=True, text=True,
            )
        if clone.returncode != 0:
            raise RuntimeError("Git was unable to download Órbita.\n" + clone.stderr.strip())
        source.rename(checkout)
    return checkout


def private_open(path, flags):
    fd = os.open(path, flags | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    os.fchmod(fd, 0o600)
    return fd


def prepare(state, script, terminal, allow_app):
    terminal.step(1, "Preparar o ambiente")
    repo = find_repo(state, script, terminal)
    terminal.note(f"Source checkout: {repo}")
    bridge_dir = repo / "bridge"
    sys.path.insert(0, str(bridge_dir))
    from orbita_server import DEFAULT_PORT, VERSION
    from local_services import atomic_private_write, secret_file

    port = DEFAULT_PORT
    if not 1024 <= port <= 65535:
        raise ValueError("ORBITA_PORT must be between 1024 and 65535.")
    token_path = state / "bridge.token"
    token = secret_file(token_path, os.environ.get("ORBITA_TOKEN"))
    if not token_path.exists():
        # Keep an initial ORBITA_TOKEN override available on subsequent runs.
        try:
            atomic_private_write(token_path, token + "\n", overwrite=False)
        except FileExistsError:
            pass
    terminal.note("Local credential ready.")

    terminal.step(2, "Start the bridge")
    url = f"http://127.0.0.1:{port}"
    opener = build_opener(ProxyHandler({}), NoRedirects())
    with terminal.wait(f"Verificando {url}"):
        failure = status_error(opener, url, token)
    if failure is not None:
        log_path = state / "bridge.log"
        with os.fdopen(private_open(log_path, os.O_WRONLY | os.O_APPEND), "ab") as log:
            process = subprocess.Popen(
                [sys.executable, str(bridge_dir / "orbita_server.py"), "--state", str(state), "--port", str(port)],
                cwd=repo, stdin=subprocess.DEVNULL, stdout=log, stderr=log, start_new_session=True,
            )
        deadline = time.monotonic() + 25
        with terminal.wait("Waiting for the authenticated bridge status"):
            while failure is not None and time.monotonic() < deadline:
                if process.poll() is not None:
                    break
                time.sleep(0.25)
                failure = status_error(opener, url, token)
            # A bridge started independently may have won the state lock.
            if failure is not None:
                failure = status_error(opener, url, token)
        if failure is not None:
            if process.poll() is None:
                process.terminate()
            raise RuntimeError(f"{failure} See the log at {log_path}.")
    else:
        terminal.note("Using the running bridge.")

    save_recovery(Path.home(), repo, state, port, atomic_private_write, allow_app)
    payload = json.dumps({"url": url, "token": token, "api_version": VERSION}, ensure_ascii=False)
    pairing_path = state / "orbita-ide-pairing.json"
    atomic_private_write(pairing_path, payload + "\n")
    link = "orbita://pair?" + urlencode({"port": port, "token": token})
    print(terminal.style(f"Órbita bridge is online at {url}.", "1;32"), flush=True)
    return link, token, payload, pairing_path


def run_termux(command, **options):
    if shutil.which(command[0]) is None:
        return False
    try:
        result = subprocess.run(command, capture_output=True, text=True, timeout=10, **options)
        return result.returncode == 0 and "Error:" not in result.stderr
    except (OSError, subprocess.TimeoutExpired):
        return False


def install(script, terminal, allow_app):
    os.umask(0o077)
    terminal.banner()
    state = Path(os.environ.get("ORBITA_STATE", "~/.local/share/orbita-ide/state")).expanduser().resolve()
    state.mkdir(parents=True, exist_ok=True)
    with os.fdopen(private_open(state / "install.lock", os.O_RDWR), "w") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            with terminal.wait("Waiting for another installation"):
                fcntl.flock(lock, fcntl.LOCK_EX)
        link, token, payload, pairing_path = prepare(state, script, terminal, allow_app)

    terminal.step(3, "Pair with the app")
    with terminal.wait("Delivering the link to Android"):
        opened = run_termux(["termux-open-url", link])
    if opened:
        terminal.note("Link delivered to Android. Check the pairing on Órbita.")
        return
    terminal.note("Manual pairing available.", "warning")
    print("Termux did not open Órbita via the link. Open Manual Pairing in the app, paste the link or JSON and tap Connect.")
    print(f"Link: {link}")
    print(f"Token: {token}")
    print(f"JSON saved in: {pairing_path}")
    print(payload)
    if shutil.which("termux-clipboard-set"):
        with terminal.wait("Copying the pairing JSON"):
            copied = run_termux(["termux-clipboard-set"], input=payload)
        if copied:
            print("Pairing JSON copied to clipboard.")


try:
    if sys.argv[2:] not in ([], ["--allow-app"]):
        raise ValueError("Uso: bash install.sh [--allow-app]")
    install(sys.argv[1], Terminal(), sys.argv[2:] == ["--allow-app"])
except KeyboardInterrupt:
    print("\nInstallation interrupted.", file=sys.stderr)
    sys.exit(130)
except (ImportError, OSError, RuntimeError, ValueError) as error:
    print(f"Instalador Órbita: {error}", file=sys.stderr)
    sys.exit(1)
PY
}

main "$@"
