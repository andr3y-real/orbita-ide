#!/usr/bin/env python3
"""Run the local Android recipe for Órbita IDE using the configured SDK and signer."""

import argparse
import fcntl
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as xml

ROOT = Path(__file__).resolve().parents[1]
SIGNING = {"ORBITA_IDE_SIGNING_KEY", "ORBITA_IDE_KS_PASS", "ORBITA_IDE_KEY_PASS", "ORBITA_IDE_KEY_ALIAS"}
SDK_VARS = {"ANDROID_SDK_ROOT", "ANDROID_HOME", "ANDROID_BUILD_TOOLS", "AAPT2", "ECJ_JAR"}


def configuration():
    configured = {}
    file = Path.home() / ".config/orbita-ide-build/credentials.json"
    try:
        values = json.loads(file.read_text(encoding="utf-8")) if file.is_file() else {}
    except (OSError, ValueError):
        raise ValueError("A configuração local de build está ilegível.") from None
    if not isinstance(values, dict):
        raise ValueError("A configuração local de build precisa ser um objeto JSON.")
    keys = SIGNING | SDK_VARS
    configured.update({key: values[key] for key in keys if isinstance(values.get(key), str) and values[key]})
    configured.update({key: os.environ[key] for key in keys if os.environ.get(key)})
    return configured


def sdk_environment(config, *, test):
    sdk = Path(os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
               or config.get("ANDROID_SDK_ROOT") or config.get("ANDROID_HOME") or ROOT / "tools/android-sdk").expanduser()
    tools = Path(config.get("ANDROID_BUILD_TOOLS") or sdk / "build-tools/35.0.0").expanduser()
    ecj = Path(config.get("ECJ_JAR") or ROOT / "tools/ecj.jar").expanduser()
    aapt = config.get("AAPT2") or (str(tools / "aapt2") if os.access(tools / "aapt2", os.X_OK) else shutil.which("aapt2"))
    required = [sdk / "platforms/android-35/android.jar", tools / "core-lambda-stubs.jar", ecj]
    if not test:
        required.extend([tools / "lib/d8.jar", tools / "lib/apksigner.jar"])
    missing = [str(path) for path in required if not path.is_file()]
    if not test and (not aapt or not os.access(aapt, os.X_OK)):
        missing.append("aapt2 executável")
    if missing:
        raise ValueError("Dependências Android ausentes: " + ", ".join(missing))
    env = {key: value for key, value in os.environ.items() if key not in SIGNING}
    env.update(ANDROID_SDK_ROOT=str(sdk), ANDROID_BUILD_TOOLS=str(tools), ECJ_JAR=str(ecj))
    if aapt:
        env["AAPT2"] = aapt
    return env, tools


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--test", action="store_true")
    args = parser.parse_args()
    os.chdir(ROOT)
    try:
        config = configuration()
        env, tools = sdk_environment(config, test=args.test)
        if args.test:
            return 0
        key = Path(config.get("ORBITA_IDE_SIGNING_KEY", str(ROOT / "signing/orbita-ide.p12"))).expanduser()
        password = config.get("ORBITA_IDE_KS_PASS")
        if not key.is_file():
            raise ValueError("Chave de assinatura ausente em signing/orbita-ide.p12 ou ORBITA_IDE_SIGNING_KEY.")
        if not password:
            raise ValueError("Senha do assinador ausente (ORBITA_IDE_KS_PASS).")
        version = xml.parse("AndroidManifest.xml").getroot().get("{http://schemas.android.com/apk/res/android}versionName")
        if not version or not all(part.isdecimal() for part in version.split(".")):
            raise ValueError("Versão inválida no manifesto Android.")
        directory = ROOT / "build"
        directory.mkdir(exist_ok=True)
        output = directory / f"Orbita-IDE-{version}.apk"
        with (directory / ".orbita-build.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            compiled = subprocess.run(["bash", "build-apk.sh", "--compile-only"], env=env)
            if compiled.returncode:
                return compiled.returncode
            signer = ["java", "-jar", str(tools / "lib/apksigner.jar")]
            sign_env = dict(env, ORBITA_IDE_KS_PASS=password, ORBITA_IDE_KEY_PASS=config.get("ORBITA_IDE_KEY_PASS", password))
            with tempfile.TemporaryDirectory(dir=directory) as staging:
                candidate = Path(staging) / output.name
                sign = subprocess.run([*signer, "sign", "--ks", str(key),
                                       "--ks-key-alias", config.get("ORBITA_IDE_KEY_ALIAS", "orbita-ide"),
                                       "--ks-pass", "env:ORBITA_IDE_KS_PASS", "--key-pass", "env:ORBITA_IDE_KEY_PASS",
                                       "--out", str(candidate), str(directory / "aligned.apk")],
                                      env=sign_env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if sign.returncode:
                    raise ValueError("O assinador recusou a configuração local. Confira a chave, o alias e as senhas.")
                subprocess.run([*signer, "verify", "--verbose", "--print-certs", str(candidate)], env=env, check=True)
                subprocess.run([env["AAPT2"], "dump", "badging", str(candidate)], env=env, check=True)
                candidate.replace(output)
                idsig = candidate.with_suffix(".apk.idsig")
                if idsig.exists():
                    idsig.replace(output.with_suffix(".apk.idsig"))
        print(f"APK assinado e verificado: {output}", flush=True)
        return 0
    except (OSError, ValueError, xml.ParseError, subprocess.CalledProcessError) as error:
        print(f"Build Android: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
