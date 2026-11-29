"""Pairing credentials and optional local voice synthesis."""

import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile


class BridgeError(Exception):
    def __init__(self, status, code, message):
        super().__init__(message)
        self.status = status
        self.code = code


def secret_file(path, fallback=None):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if fallback is not None:
        if not re.fullmatch(r"[A-Za-z0-9_.~-]{32,160}", fallback):
            raise ValueError("A chave local deve ter pelo menos 32 caracteres seguros.")
        return fallback
    try:
        handle = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    except FileExistsError:
        handle = None
    if handle is not None:
        with os.fdopen(handle, "w", encoding="ascii") as stream:
            stream.write(secrets.token_urlsafe(36) + "\n")
    descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(descriptor, "r", encoding="ascii") as stream:
        value = stream.read(200).strip()
    if not re.fullmatch(r"[A-Za-z0-9_.~-]{32,160}", value):
        raise ValueError("Arquivo de credencial local inválido.")
    os.chmod(path, 0o600)
    return value


def atomic_private_write(path, text, *, overwrite=True):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if not overwrite:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as stream:
                stream.write(text)
                stream.flush()
                os.fsync(stream.fileno())
        except OSError:
            path.unlink()
            raise
        return
    fd, temporary = tempfile.mkstemp(dir=path.parent, prefix=".orbita-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            stream.write(text)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def generate_voice(text, destination):
    configured = os.environ.get("ORBITA_VOICE_SCRIPT")
    voice_script = Path(configured).expanduser() if configured else None
    if voice_script is None or not voice_script.is_file():
        raise FileNotFoundError("O sintetizador de voz local está indisponível. Configure ORBITA_VOICE_SCRIPT.")
    destination.parent.mkdir(mode=0o700, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix="voz-") as temp:
        directory = Path(temp)
        words = directory / "fala.txt"
        audio = directory / "voz.mp3"
        words.write_text(text, encoding="utf-8")
        try:
            subprocess.run(
                [sys.executable, str(voice_script), str(words), str(audio)],
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                timeout=120, check=True,
            )
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            raise BridgeError(502, "voice_failed", "O sintetizador de voz não conseguiu gerar o áudio.") from error
        if not audio.is_file() or not 0 < audio.stat().st_size <= (12 * 1024 * 1024):
            raise BridgeError(502, "voice_invalid", "O sintetizador de voz retornou áudio inválido.")
        os.chmod(audio, 0o600)
        os.replace(audio, destination)
