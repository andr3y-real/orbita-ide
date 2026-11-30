"""Project skills and lifecycle hooks configured by the local user."""
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess

from agent_checkpoints import READ_LIMIT
from workspace_ops import redact_terminal_output


def skill_name(value):
    if not isinstance(value, str) or not re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", value) or len(value) > 64:
        raise ValueError("Use a lowercase skill name separated by hyphens.")
    return value


def skill_path(name):
    return f".orbita/skills/{skill_name(name)}/SKILL.md"


def skill_body(text):
    lines = text.splitlines()
    if lines and lines[0] == "---":
        try:
            return "\n".join(lines[lines.index("---", 1) + 1:]).strip()
        except ValueError:
            raise ValueError("Close the skill frontmatter with ---.") from None
    return text.strip()


class AgentSkills:
    def __init__(self, workspace, checkpoints):
        self.workspace = workspace
        self.checkpoints = checkpoints

    def path(self, scope, name, write=False):
        ws, folder, _ = scope
        action = "files.write" if write else "files.read"
        relative = skill_path(name)
        scoped = self.workspace.authorize_task(action, {"path": relative}, ws, folder)
        record = self.workspace.workspace(scoped, write=write)
        return scoped["path"], self.workspace.resolve(record, scoped["path"], must_exist=False, allow_root=False)

    def read(self, scope, name):
        _, path = self.path(scope, name)
        if not path.is_file():
            raise ValueError("Skill not found.")
        return self.checkpoints.read(path)["text"]

    def catalog(self, scope):
        ws, folder, _ = scope
        try:
            record = self.workspace.workspace({"workspace": ws})
            location = "/".join(filter(None, (folder, ".orbita/skills")))
            directory = self.workspace.resolve(record, location)
            items = []
            for entry in sorted(directory.iterdir()):
                try:
                    text = self.read(scope, entry.name)
                    lines = text.splitlines()
                    header = lines[1:lines.index("---", 1)] if lines and lines[0] == "---" else []
                    description = next((line.partition(":")[2].strip() for line in header
                                        if line.startswith("description:")), "")
                    if description.startswith('"'):
                        description = json.loads(description)
                    items.append({"name": entry.name, "description": description})
                except (ValueError, OSError):
                    continue
            return items
        except (ValueError, OSError, KeyError):
            return []

    def prepare(self, scope, proposals):
        if not isinstance(proposals, list) or not proposals:
            raise ValueError("Provide at least one skill proposal.")
        changes, names = {}, set()
        for proposal in proposals:
            if not isinstance(proposal, dict):
                raise ValueError("Invalid skill proposal.")
            name = skill_name(proposal.get("name"))
            kind = proposal.get("kind")
            if kind not in {"new", "improvement"}:
                raise ValueError("Choose a new skill or an improvement.")
            target = skill_name(proposal.get("target")) if kind == "improvement" else name
            if target != name:
                raise ValueError("Use the existing skill name for an improvement.")
            if name in names:
                raise ValueError("Provide each skill once.")
            names.add(name)
            relative, path = self.path(scope, name, write=True)
            self.path(scope, name)
            before = self.checkpoints.read(path)
            if (before["text"] is None) != (kind == "new"):
                raise ValueError(f"Skill {name} already exists or the target is missing.")
            description = proposal.get("description")
            if not isinstance(description, str) or not description.strip() or "\n" in description or "\r" in description:
                raise ValueError("Provide a one-line skill description.")
            edits, updated = proposal.get("edits"), proposal.get("skillMd")
            if isinstance(updated, str) and edits is None:
                body = skill_body(updated)
            elif kind == "improvement" and updated is None and isinstance(edits, list) and edits:
                body = skill_body(before["text"])
                for edit in edits:
                    if not isinstance(edit, dict):
                        raise ValueError("Invalid skill edit.")
                    old, new = edit.get("old_string"), edit.get("new_string")
                    if not isinstance(old, str) or not old or not isinstance(new, str) or body.count(old) != 1:
                        raise ValueError("A skill edit must match exactly one excerpt.")
                    body = body.replace(old, new, 1)
            else:
                raise ValueError("Provide skillMd or edits for an existing skill.")
            if not body.strip():
                raise ValueError("Provide the skill instructions.")
            text = f"---\nname: {name}\ndescription: {json.dumps(description.strip(), ensure_ascii=False)}\n---\n\n{body.strip()}\n"
            if len(text.encode()) > READ_LIMIT:
                raise ValueError("Skill exceeds the workspace editor limit.")
            if before["text"] != text:
                changes[relative] = {"before": before, "after": {"text": text, "mode": before["mode"] or 0o600}}
        plan = {"changes": changes, "reverses": []}
        return plan, self.checkpoints.review(plan)

    def ensure_folders(self, scope, plan):
        # Creation happens after review and inside the same workspace lock as applying it.
        for relative in plan["changes"]:
            name = Path(relative).parent.name
            resolved, path = self.path(scope, name, write=True)
            if relative != resolved:
                raise PermissionError("The approved skill path changed.")
            path.parent.mkdir(parents=True, exist_ok=True)


class AgentHooks:
    def __init__(self, config=None):
        self.config = config or Path.home() / ".config" / "orbita-ide" / "hooks.json"

    def run(self, event, cwd, fields, *, settings=None):
        if settings is None:
            try:
                settings = json.loads(self.config.read_text(encoding="utf-8"))
            except FileNotFoundError:
                return []
        if not isinstance(settings, dict):
            raise ValueError("Hooks configuration must be an object.")
        cwd = Path(cwd)
        scoped = settings.get("projects", {}).get(str(cwd), {})
        groups = [*settings.get("hooks", {}).get(event, []), *scoped.get(event, [])]
        outputs = []
        for group in groups:
            matcher = group.get("matcher", "")
            name = fields.get("tool_name", "")
            if event != "Stop" and matcher and matcher != "*" and not re.fullmatch(matcher, name):
                continue
            for hook in group.get("hooks", []):
                if hook.get("type", "command") != "command":
                    continue
                command = hook.get("command")
                timeout = hook.get("timeout", 60)
                if not isinstance(command, str) or not command.strip() or not isinstance(timeout, (int, float)) or timeout <= 0:
                    raise ValueError("Hooks require a command and a positive timeout.")
                event_input = {**fields, "hook_event_name": event, "cwd": str(cwd)}
                outputs.append(self.command(command, cwd, event_input, timeout))
        return outputs

    @staticmethod
    def command(command, cwd, fields, timeout):
        env = {name: value for name, value in os.environ.items() if not name.startswith("ORBITA_")}
        env["ORBITA_PROJECT_DIR"] = str(cwd)
        shell = shutil.which("sh") or "/bin/sh"
        with subprocess.Popen([shell, "-c", command], cwd=cwd, env=env, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True) as process:
            try:
                output, error = process.communicate(json.dumps(fields, ensure_ascii=False).encode(), timeout=timeout)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.communicate()
                return {"code": 1, "diagnostic": "Hook timed out."}
        stdout = redact_terminal_output(output).decode(errors="replace").strip()
        diagnostic = redact_terminal_output(error).decode(errors="replace").strip()
        decision = {}
        if process.returncode == 0 and stdout.startswith("{"):
            try:
                parsed = json.loads(stdout)
                if isinstance(parsed, dict):
                    decision = parsed
            except ValueError:
                pass
        return {"code": process.returncode, "output": stdout[:32768],
                "diagnostic": diagnostic[:32768], "decision": decision}
