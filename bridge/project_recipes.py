"""Discover project commands without executing manifests or package scripts."""

import json
import re
import shutil
import sys
import tomllib

from project_preview import standalone_preview_mime


def _file(root, name):
    path = root
    for part in name.split("/"):
        path /= part
        if path.is_symlink():
            return None
    return path if path.is_file() else None


def _manifest(path, parse):
    if not path:
        return {}
    try:
        with path.open(encoding="utf-8") as stream:
            result = parse(stream.read(262_144))
        return result if isinstance(result, dict) else {}
    except (ValueError, OSError):
        return {}


def _package_manager(root, package):
    manager = str(package.get("packageManager") or "").split("@", 1)[0]
    if manager in {"npm", "pnpm", "yarn", "bun"}:
        return manager
    for name, files in (("pnpm", ("pnpm-lock.yaml",)), ("yarn", ("yarn.lock",)),
                        ("bun", ("bun.lock", "bun.lockb"))):
        if any(_file(root, lockfile) for lockfile in files):
            return name
    return "npm"


def discover(root):
    results = {}

    def add(key, argv, source, port=None, *, static=False):
        if key in results:
            return
        results[key] = {"argv": argv, "source": source, "available": shutil.which(argv[0]) is not None}
        if port is not None:
            results[key]["port"] = port
        if static:
            results[key]["static"] = True

    shell = shutil.which("bash") or "bash"
    for prefix in ("android-native/", ""):
        build = prefix + "build-apk.sh"
        if _file(root, build):
            add("build", [shell, build], build)
            tests = prefix + "tests/run-rhythm-tests.sh"
            if _file(root, tests):
                add("test", [shell, tests], tests)

    bridge_tests = root / "bridge" / "tests"
    if (_file(root, "bridge/orbita_server.py") and bridge_tests.is_dir() and not bridge_tests.is_symlink()
            and any(path.is_file() and not path.is_symlink() for path in bridge_tests.glob("test*.py"))):
        add("test", [sys.executable, "-m", "unittest", "discover", "-s", "bridge/tests"], "bridge/tests/")

    if _file(root, "gradlew"):
        add("build", [shell, "./gradlew", "assembleDebug"], "gradlew")
        add("test", [shell, "./gradlew", "test"], "gradlew")

    package = _manifest(_file(root, "package.json"), json.loads)
    scripts = package.get("scripts")
    if isinstance(scripts, dict):
        manager = _package_manager(root, package)
        for kind, keys in (("run", ("dev", "start", "serve", "preview")),
                           ("test", ("test", "test:unit", "test:ci")), ("build", ("build", "build:prod"))):
            for key in keys:
                script = scripts.get(key)
                if not isinstance(script, str) or not script.strip() or "Error: no test specified" in script:
                    continue
                add(kind, [manager, "run", key], "package.json · " + key)
                break

    if _file(root, "Cargo.toml"):
        add("build", ["cargo", "build"], "Cargo.toml")
        add("test", ["cargo", "test"], "Cargo.toml")
    if _file(root, "go.mod"):
        add("build", ["go", "build", "./..."], "go.mod")
        add("test", ["go", "test", "./..."], "go.mod")
    if _file(root, "pom.xml"):
        mvn = [shell, "./mvnw"] if _file(root, "mvnw") else ["mvn"]
        add("build", [*mvn, "package", "-DskipTests"], "pom.xml")
        add("test", [*mvn, "test"], "pom.xml")

    python = _manifest(_file(root, "pyproject.toml"), tomllib.loads)
    tools = python.get("tool") or {}
    explicit_pytest = _file(root, "pytest.ini") or isinstance(tools, dict) and "pytest" in tools
    if explicit_pytest:
        add("test", [sys.executable, "-m", "pytest"], "pytest")
    tests = root / "tests"
    if tests.is_dir() and not tests.is_symlink() and any(
            path.is_file() and not path.is_symlink() for path in tests.glob("test*.py")):
        add("test", [sys.executable, "-m", "unittest", "discover", "-s", "tests"], "tests/")
    if _file(root, "manage.py"):
        add("run", [sys.executable, "manage.py", "runserver", "127.0.0.1:8000"], "manage.py", 8000)
        add("test", [sys.executable, "manage.py", "test"], "manage.py")

    for name in ("GNUmakefile", "makefile", "Makefile"):
        makefile = _file(root, name)
        if not makefile:
            continue
        try:
            with makefile.open(encoding="utf-8", errors="replace") as stream:
                targets = re.findall(r"^(build|all|test|check|serve|dev)\s*:(?!=)", stream.read(262_144), re.M)
        except OSError:
            break
        for kind, options in (("build", ("build", "all")), ("test", ("test", "check")), ("run", ("dev", "serve"))):
            target = next((option for option in options if option in targets), None)
            if target:
                add(kind, ["make", "-f", name, target], name + " · " + target)
        break

    if "run" not in results:
        page = _file(root, "index.html")
        if not page:
            pages = [path for path in root.iterdir() if not path.name.startswith(".")
                     and standalone_preview_mime(path) == "text/html" and not path.is_symlink() and path.is_file()]
            page = pages[0] if len(pages) == 1 else None
        if page:
            add("run", [sys.executable, "-m", "http.server", "--bind", "127.0.0.1", "8000"], page.name, 8000, static=True)
            results["run"]["preview_path"] = page.name
    return results
