"""Project-scoped Git and approved terminal operations for the agent."""

import difflib
import hashlib
from pathlib import Path
import shlex
import shutil

from workspace_ops import FILE_LEVELS, relative_parts

MAX_GIT_BYTES = 384_000


class AgentWorkspace:
    def __init__(self, workspace):
        self.workspace = workspace

    def folder(self, scope, path, *, write=False):
        identity, base, _ = scope
        ws = self.workspace.workspace({"workspace": identity}, write=write)
        base_parts = relative_parts(base)
        scope_dir = self.workspace.resolve(ws, "/".join(base_parts))
        parts = relative_parts(path)
        scoped = "/".join(base_parts + parts)
        cwd = self.workspace.resolve(ws, scoped)
        if not cwd.is_dir() or not cwd.is_relative_to(scope_dir):
            raise ValueError("Escolha uma pasta do projeto.")
        return ws, scoped, cwd, scope_dir

    def repo(self, scope, path, *, write=False):
        ws, scoped, cwd, bound = self.folder(scope, path, write=write)
        repo = self.workspace.git_root(ws, {"path": scoped})
        if not repo.is_relative_to(bound):
            raise PermissionError("Vincule a raiz do repositório a este projeto para usar Git no chat.")
        return ws, repo

    def file(self, ws, repo, name, *, write=False):
        parts = relative_parts(name)
        if not parts:
            raise ValueError("Escolha um arquivo individual.")
        base = self.workspace.resolve(ws)
        path = self.workspace.resolve(ws, (repo.joinpath(*parts)).relative_to(base).as_posix(),
                                      must_exist=False, allow_root=False)
        if path.is_dir():
            raise ValueError("Escolha um arquivo individual.")
        self.workspace.check_file_policy(self.workspace.permission_paths(ws), path,
                                         FILE_LEVELS["edit" if write else "read"], share=True)
        return path

    def changes(self, ws, repo):
        base = self.workspace.resolve(ws)
        result = []
        for change in self.workspace.git_changes(ws, repo):
            try:
                item = dict(change)
                for field in ("path", "original"):
                    if change[field]:
                        name = (base / change[field]).relative_to(repo).as_posix()
                        self.file(ws, repo, name)
                        item[field] = name
                result.append(item)
            except (ValueError, PermissionError):
                continue
        return result

    def git_read(self, name, scope, args):
        ws, repo = self.repo(scope, args.get("directory", ""))
        if name == "git_branches":
            rows = self.workspace.git(repo, ["for-each-ref", "--format=%(refname:short)", "refs/heads"]).decode().splitlines()
            return {"branches": rows[:100], "truncated": len(rows) > 100}
        if name == "git_log":
            if not self.head(repo):
                return {"commits": []}
            rows = self.workspace.git(repo, ["log", "-20", "--format=%h %s"]).decode(errors="replace").splitlines()
            return {"commits": [line[:250] for line in rows]}
        changes = self.changes(ws, repo)
        if name == "git_status":
            branch = self.workspace.git(repo, ["branch", "--show-current"]).decode().strip()
            return {"branch": branch, "head": self.head(repo), "changes": changes[:100],
                    "truncated": len(changes) > 100}
        path = args.get("path", "")
        if path:
            self.file(ws, repo, path)
        paths = list(dict.fromkeys(
            name for item in changes if not path or item["path"] == path
            for name in (item["path"], item["original"]) if name
        ))
        staged = args.get("staged") == "true"
        diff = self.diff(repo, paths, staged=staged)
        if not staged:
            for item in changes:
                if item["status"] == "??" and item["path"] in paths and len(diff) <= 24_000:
                    file = self.file(ws, repo, item["path"])
                    if file.stat().st_size <= MAX_GIT_BYTES:
                        diff += self.untracked_diff(file, item["path"], binary_error=False)
        return {"diff": diff[:100_000], "truncated": len(diff) > 100_000}

    def diff(self, repo, paths, *, staged=False, head=False):
        if not paths:
            return ""
        flags = ["diff", "--no-ext-diff", "--no-textconv", "--no-color"]
        if staged:
            flags.append("--cached")
        if head:
            flags.append("HEAD")
        return self.workspace.git(repo, [*flags, "--", *paths]).decode("utf-8", errors="replace")

    def head(self, repo):
        heads = self.workspace.git(repo, ["rev-parse", "--revs-only", "HEAD"]).decode().strip()
        return heads.splitlines()[0] if heads else ""

    def fingerprint(self, path):
        if not path.exists():
            return None
        with path.open("rb") as handle:
            raw = handle.read(MAX_GIT_BYTES + 1)
        if len(raw) > MAX_GIT_BYTES:
            raise ValueError("O arquivo excede o tamanho de revisão de commit pelo chat.")
        return hashlib.sha256(raw).hexdigest()

    @staticmethod
    def untracked_diff(path, name, *, binary_error=True):
        with path.open("rb") as handle:
            raw = handle.read(MAX_GIT_BYTES + 1)
        if len(raw) > MAX_GIT_BYTES:
            raise ValueError("O arquivo mudou de tamanho durante a revisão.")
        try:
            text = raw.decode("utf-8")
            if "\x00" in text:
                raise ValueError("Arquivo binário.")
        except ValueError as exc:
            if not binary_error:
                return f"\nArquivo binário novo: {name}\n"
            raise ValueError("Arquivos binários novos precisam ser revisados pela interface Git.") from exc
        return "".join(difflib.unified_diff([], text.splitlines(True), fromfile="/dev/null", tofile=name))

    def git_plan(self, name, scope, args):
        directory = args.get("directory", "")
        ws, repo = self.repo(scope, directory, write=True)
        prepared = {"directory": directory, "repo": repo.relative_to(self.workspace.resolve(ws)).as_posix(),
                    "head": self.head(repo), "ref": self.workspace.git(repo, ["branch", "--show-current"]).decode().strip()}
        if name in {"git_branch", "git_switch"}:
            branch = args.get("name")
            if not isinstance(branch, str) or not branch or len(branch) > 170 or branch.startswith("-"):
                raise ValueError("Nome de branch inválido.")
            self.workspace.git(repo, ["check-ref-format", "--branch", branch])
            prepared["name"] = branch
            if name == "git_switch":
                self.workspace.check_file_policy(self.workspace.permission_paths(ws), repo,
                                                 FILE_LEVELS["edit"], include_descendants=True)
                if self.workspace.git(repo, ["status", "--porcelain=v1"]):
                    raise ValueError("Salve as alterações pendentes antes de trocar de branch pelo chat.")
                prepared["target"] = self.workspace.git(repo, ["show-ref", "--verify", "--hash",
                                                                  "refs/heads/" + branch]).decode().strip()
                return prepared, {"description": f"Trocar para a branch local {branch}?"}
            return prepared, {"description": f"Criar a branch local {branch} no commit atual?"}
        message, paths = args.get("message"), args.get("paths")
        if not isinstance(message, str) or not message.strip() or len(message) > 500:
            raise ValueError("Informe uma mensagem de commit de até 500 caracteres.")
        if not isinstance(paths, list) or not 1 <= len(paths) <= 20:
            raise ValueError("Selecione até 20 arquivos explícitos para o commit.")
        files = {self.file(ws, repo, name, write=True): name for name in paths}
        fingerprints = {name: self.fingerprint(file) for file, name in files.items()}
        known = {item["path"]: item for item in self.changes(ws, repo)}
        for name in fingerprints:
            if name not in known or known[name]["original"] or "U" in known[name]["status"]:
                raise ValueError(f"{name} precisa ser uma alteração individual sem conflito ou rename.")
        diff = self.diff(repo, list(fingerprints), head=bool(prepared["head"]))
        for file, name in files.items():
            if known[name]["status"] == "??":
                diff += self.untracked_diff(file, name)
        if len(diff) > 64_000:
            raise ValueError("O diff do commit é grande demais para revisar pelo chat.")
        prepared.update(message=message, fingerprints=fingerprints, diff_hash=hashlib.sha256(diff.encode()).hexdigest())
        return prepared, {"description": f"Criar um commit local com a mensagem:\n{message}", "diff": diff,
                          "steps": [{"action": "workspace.git.commit", "payload": {"path": name}} for name in fingerprints]}

    def git_execute(self, name, scope, prepared):
        with self.workspace.lock:
            ws, repo = self.repo(scope, prepared["directory"], write=True)
            current, _ = self.git_plan(name, scope, {
                **prepared, "paths": list(prepared.get("fingerprints", {})),
            })
            if current != prepared:
                raise ValueError("As alterações ou a branch mudaram após a revisão.")
            payload = {"workspace": ws["id"], "confirm": True}
            if name == "git_switch":
                self.workspace.git(repo, ["switch", "--no-guess", "--", prepared["name"]])
                return {"branch": prepared["name"], "head": self.head(repo)}
            if name == "git_branch":
                return self.workspace.git_branch({**payload, "path": prepared["repo"], "name": prepared["name"]})
            base = self.workspace.resolve(ws)
            paths = [self.file(ws, repo, item, write=True).relative_to(base).as_posix()
                     for item in prepared["fingerprints"]]
            return self.workspace.git_commit({**payload, "directory": prepared["repo"],
                                              "message": prepared["message"], "paths": paths})

    def terminal_plan(self, scope, args):
        argv = args.get("argv")
        if not isinstance(argv, list) or not argv or any(not isinstance(arg, str) or "\x00" in arg for arg in argv):
            raise ValueError("Informe o programa e seus argumentos separados.")
        sizes = [len(arg.encode("utf-8")) + 1 for arg in argv]
        if max(sizes) > 65536 or sum(sizes) > 262144:
            raise ValueError("Os argumentos excedem o tamanho aceito pelo terminal. Salve o comando longo em um script do projeto.")
        if not argv[0] or "/" in argv[0] or argv[0].startswith("-"):
            raise ValueError("Informe o nome de um programa instalado no Termux.")
        program = shutil.which(argv[0])
        if not program:
            raise ValueError("O programa não está disponível no Termux.")
        path = args.get("path", "")
        ws, scoped, cwd, _ = self.folder(scope, path, write=True)
        self.workspace.check_file_policy(self.workspace.permission_paths(ws), cwd,
                                         FILE_LEVELS["edit"], include_descendants=True)
        invoked = Path(program).absolute()
        target = invoked.resolve()
        info = target.stat()
        prepared = {"path": path, "argv": argv, "program": str(invoked),
                    "program_identity": [str(target), info.st_dev, info.st_ino, info.st_mtime_ns]}
        control = {"description": f"Executar no Termux em {scoped or '.'}?\n{shlex.join(argv)}",
                   "steps": [{"action": "workspace.terminal.run", "payload": {"path": scoped}}]}
        return prepared, control

    def worktree_plan(self, name, scope, args):
        import re as _re
        directory = args.get("directory", "")
        ws, repo = self.repo(scope, directory, write=True)
        self.workspace.check_file_policy(self.workspace.permission_paths(ws), repo,
                                         FILE_LEVELS["edit"], include_descendants=True)
        wt_root = repo / ".orbita-worktrees"
        if name == "enter_worktree":
            wt_name = str(args.get("name") or f"wt-{int(time.time())}").strip()
            if not _re.fullmatch(r"[A-Za-z0-9._-]+", wt_name) or wt_name in {".", ".."} or len(wt_name) > 64:
                raise ValueError("Nome de worktree inválido (use apenas letras, números, ponto, _ ou -).")
            wt_path = wt_root / wt_name
            branch = f"worktree/{wt_name}"
            prepared = {
                "directory": directory,
                "repo": repo.relative_to(self.workspace.resolve(ws)).as_posix(),
                "name": wt_name,
                "branch": branch,
                "worktree_path": wt_path.relative_to(self.workspace.resolve(ws)).as_posix(),
                "exists": wt_path.exists(),
            }
            desc = (f"Entrar no worktree existente {wt_name}?" if wt_path.exists()
                    else f"Criar worktree Git isolado '{wt_name}' na branch {branch}?")
            return prepared, {"description": desc, "steps": [{"action": "workspace.git.worktree", "payload": {"path": prepared["worktree_path"]}}]}
        wt_name = str(args.get("name") or "").strip()
        if not wt_name or not _re.fullmatch(r"[A-Za-z0-9._-]+", wt_name) or wt_name in {".", ".."}:
            raise ValueError("Informe o nome do worktree para sair.")
        action = args.get("action") or "keep"
        if action not in {"keep", "remove"}:
            raise ValueError("action deve ser 'keep' ou 'remove'.")
        discard = bool(args.get("discard_changes"))
        wt_path = wt_root / wt_name
        if not wt_path.exists():
            raise ValueError(f"Worktree '{wt_name}' não encontrado.")
        dirty = bool(self.workspace.git(wt_path, ["status", "--porcelain=v1"]).strip())
        if action == "remove" and dirty and not discard:
            raise ValueError(f"O worktree '{wt_name}' tem alterações não salvas. Use discard_changes=true para remover mesmo assim.")
        prepared = {
            "directory": directory,
            "repo": repo.relative_to(self.workspace.resolve(ws)).as_posix(),
            "name": wt_name,
            "action": action,
            "discard_changes": discard,
            "worktree_path": wt_path.relative_to(self.workspace.resolve(ws)).as_posix(),
        }
        desc = f"Manter worktree '{wt_name}' no disco?" if action == "keep" else f"Remover worktree '{wt_name}'?"
        return prepared, {"description": desc, "steps": [{"action": "workspace.git.worktree", "payload": {"path": prepared["worktree_path"]}}]}

    def worktree_execute(self, name, scope, prepared):
        with self.workspace.lock:
            ws, repo = self.repo(scope, prepared["directory"], write=True)
            wt_path = self.workspace.resolve(ws, prepared["worktree_path"], must_exist=False)
            if name == "enter_worktree":
                (repo / ".orbita-worktrees").mkdir(exist_ok=True)
                if not wt_path.exists():
                    self.workspace.git(repo, ["worktree", "add", "-b", prepared["branch"], str(wt_path)])
                return {
                    "state": "completed",
                    "worktree": prepared["name"],
                    "branch": prepared["branch"],
                    "path": prepared["worktree_path"],
                }
            if prepared["action"] == "remove":
                cmd = ["worktree", "remove"]
                if prepared.get("discard_changes"):
                    cmd.append("--force")
                cmd.append(str(wt_path))
                self.workspace.git(repo, cmd)
            return {"state": "completed", "worktree": prepared["name"], "action": prepared["action"]}

    def terminal_execute(self, scope, prepared):
        current, _ = self.terminal_plan(scope, prepared)
        if current != prepared:
            raise ValueError("O programa mudou desde a aprovação.")
        ws, _, cwd, _ = self.folder(scope, prepared["path"], write=True)
        self.workspace.check_resources(ws)
        return self.workspace.spawn(ws, [prepared["program"], *prepared["argv"][1:]],
                                    "terminal", cwd, title=prepared["argv"][0], redact_output=True)
