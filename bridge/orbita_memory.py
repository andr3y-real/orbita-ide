"""Órbita Memory hooks and server connections scoped to an Órbita IDE conversation."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager
import hashlib
import json
import logging
import os
from pathlib import Path
import shutil
import sqlite3
import threading

from memory_core.hook_adapter import format_memory_injection
from memory_core.llm_learner import extract_with_gemini, pick_flash_model
from memory_core.server import OrbitaMemoryMCPServer

LOG = logging.getLogger(__name__)

MODEL_MEMORY_TOOLS = {
    "memory_store",
    "memory_recall",
    "memory_list",
    "memory_stats",
    "memory_update",
    "memory_forget",
    "memory_connect",
    "memory_relations",
    "memory_graph",
    "memory_store_episode",
    "memory_recall_episodes",
    "memory_working_buffer",
    "memory_entity",
    "memory_timeline",
    "memory_screen_store",
    "memory_insights",
    "memory_consolidate",
    "memory_focus",
    "memory_reflect",
    "memory_organize",
}

CORE_CATEGORIES = {"preference", "identity", "rule", "relationship", "core"}
_TOOL_DEFS_CACHE = None


def memory_tool_definitions():
    """Build tool declarations for all Órbita Memory MCP tools."""
    global _TOOL_DEFS_CACHE
    if _TOOL_DEFS_CACHE is not None:
        return dict(_TOOL_DEFS_CACHE)
    server = OrbitaMemoryMCPServer(":memory:")
    try:
        raw_tools = server._handle_tools_list()["tools"]
    finally:
                server.engine.close()
    defs = {}
    for item in raw_tools:
        name = item["name"]
        if name not in MODEL_MEMORY_TOOLS:
            continue
        schema = dict(item.get("inputSchema") or {"type": "object", "properties": {}})
        schema.setdefault("type", "object")
        schema.setdefault("properties", {})
        defs[name] = {
            "type": "function",
            "name": name,
            "description": item.get("description", ""),
            "parameters": schema,
        }
    defs["memory_organize"] = {
        "type": "function",
        "name": "memory_organize",
        "description": (
            "Reorganizes Órbita memory on demand using Gemini Flash to analyze recent turns "
            "from the conversation, extract facts/preferences/episodes/entities, replace old memories "
            "outdated, consolidate duplicates and weave synaptic connections. Use when the user asks "
            "to organize or reorganize your mind/memories."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "focus_hint": {
                    "type": "string",
                    "description": "Optional instruction or focus than to prioritize in the organization.",
                },
                "consolidate": {
                    "type": "boolean",
                    "description": "If true (default), also performs synaptic consolidation and reflection.",
                },
            },
        },
    }
    _TOOL_DEFS_CACHE = defs
    return dict(defs)


class OrbitMemory:
    def __init__(self, state, *, legacy=None, servers=None):
        self.root = Path(state) / "orbita-memory"
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.lock = threading.RLock()
        self.pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="orbita-memory")
        self.servers = servers or {}
        self.last_consolidation = {}
        self.pending_turns = {}
        self.error = ""
        if legacy and Path(legacy).is_file() and not self.path("chat").exists():
            target = self.root / "legacy-import.sqlite"
            try:
                with closing(sqlite3.connect(Path(legacy).as_uri() + "?mode=ro", uri=True)) as old:
                    with closing(sqlite3.connect(target)) as new:
                        old.backup(new)
                os.chmod(target, 0o600)
                target.replace(self.path("chat"))
            except (OSError, sqlite3.Error):
                target.unlink(missing_ok=True)
                self.error = "Unable to import personal database from Termux."

    def close(self):
        self.pool.shutdown(wait=True, cancel_futures=False)

    def path(self, scope):
        if scope == "chat":
            return self.root / "personal.sqlite"
        return self.root / (hashlib.sha256(scope.encode()).hexdigest() + ".sqlite")

    @staticmethod
    def scope(workspace=None, path=""):
        return f"dev:{workspace}:{path or ''}" if workspace else "chat"

    @contextmanager
    def server(self, scope):
        with self.lock:
            path = self.path(scope)
            server = OrbitaMemoryMCPServer(str(path))
            os.chmod(path, 0o600)
            try:
                yield server
            finally:
                                server.engine.close()

    @staticmethod
    def request(server, method, params=None):
        answer = server.handle_request({"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}})
        if "error" in answer:
            raise ValueError("Órbita Memory refused the operation.")
        return answer["result"]

    @classmethod
    def call(cls, server, name, args):
        result = cls.request(server, "tools/call", {"name": name, "arguments": args})
        if result.get("isError"):
            raise ValueError("Órbita Memory tool refused the operation.")
        raw_text = result["content"][0]["text"]
        try:
            return json.loads(raw_text)
        except ValueError:
            return {"text": raw_text}

    def status(self, scope):
        with self.server(scope) as server:
            info = self.request(server, "initialize", {"protocolVersion": "2024-11-05"})
            tools = self.request(server, "tools/list")["tools"]
        tool_names = [tool["name"] for tool in tools if tool["name"] in MODEL_MEMORY_TOOLS]
        if "memory_organize" not in tool_names:
            tool_names.append("memory_organize")
        return {"mcp": info["serverInfo"], "hooks": True, "scope": scope,
                "tools": tool_names,
                "pending_turns": len(self.pending_turns.get(scope, [])),
                "external_servers": list(self.external_names(scope)), "import_warning": self.error}

    def external_names(self, scope):
        mode = "chat" if scope == "chat" else "dev"
        return {name: config for name, config in self.servers.items()
                if isinstance(config, dict) and mode in config.get("modes", ["dev"])}

    def prune(self, server, retired):
        if not retired:
            return
        # Restore memories replaced by a now-discarded turn, then remove its new facts.
        db = server.engine._conn
        with db:
            rows = db.execute("SELECT id,metadata_json FROM memories").fetchall()
            removed = []
            for row in rows:
                origin = json.loads(row["metadata_json"] or "{}").get("orbita_job")
                if origin in retired:
                    removed.append(row["id"])
            for identity in reversed(removed):
                db.execute("UPDATE memories SET status='active',superseded_by=NULL,superseded_at=NULL "
                           "WHERE superseded_by=? AND status='superseded'", (identity,))
                db.execute("DELETE FROM memories WHERE id=?", (identity,))

    def before(self, scope, query, retired):
        with self.server(scope) as server:
            self.prune(server, retired)
            clean_query = (query or "").strip()
            recalled = []
            if len(clean_query) >= 4:
                result = self.call(server, "memory_recall", {
                    "query": clean_query[:4000],
                    "limit": 8,
                    "threshold": 0.22,
                    "include_relations": True,
                })
                recalled = [{**item, "content": item["content"][:500]} for item in result.get("memories", [])]

            seen_ids = {item["id"] for item in recalled}
            active = server.engine.list_memories(limit=40, status="active")
            core_candidates = [
                item for item in active
                if item["id"] not in seen_ids and (
                    item.get("category") in CORE_CATEGORIES
                    or float(item.get("emotional_intensity", 0.0)) >= 0.75
                    or float(item.get("confidence", 0.0)) >= 0.95
                )
            ]
            core_candidates.sort(
                key=lambda m: (float(m.get("emotional_intensity", 0.0)), float(m.get("salience", 0.0))),
                reverse=True,
            )
            background = [{**item, "content": item["content"][:400]} for item in core_candidates[:5]]

            focus = server.engine.get_cognitive_focus()
            working = server.engine.get_working_memory(limit=5)

            if not recalled and not background and not (focus and focus.get("topic")) and not working:
                return "", []

            rendered = format_memory_injection(
                recalled,
                background_memories=background,
                
            )
            extra_sections = []
            if focus and focus.get("topic"):
                rationale = f" ({focus['rationale']})" if focus.get("rationale") else ""
                extra_sections.append(f"### [ACTIVE COGNITIVE FOCUS]\n- 🎯 {focus['topic']}{rationale}")
            if working:
                wm_lines = ["### [WORKING MEMORY (SHORT TERM)]"]
                for item in working:
                    wm_lines.append(f"- [P{item.get('priority', 5)}] {str(item.get('content', ''))[:400]}")
                extra_sections.append("\n".join(wm_lines))
            if extra_sections:
                rendered = rendered + "\n\n" + "\n\n".join(extra_sections)

            all_ids = list(dict.fromkeys([item["id"] for item in recalled] + [item["id"] for item in background]))
            return rendered[:20_000], all_ids

    def after(self, store, job, scope, *, provider=None, selected=None, assistant_text=""):
        """Buffer recent turns in memory without making background LLM calls."""
        if store.is_retired(job["id"]):
            return
        user_text = job["input"].split("\n\nFile contents:", 1)[0].strip()
        if not user_text and not assistant_text:
            return
        with self.lock:
            buf = self.pending_turns.setdefault(scope, [])
            buf.append({
                "job_id": job["id"],
                "user_text": user_text[:3000],
                "assistant_text": (assistant_text or "")[:2000],
            })
            if len(buf) > 20:
                del buf[:-20]

    def organize(self, scope, job, retired, *, provider=None, selected=None, focus_hint="", consolidate=True):
        """On-demand mind reorganization powered by Gemini Flash + structural consolidation."""
        with self.lock:
            raw_turns = list(self.pending_turns.get(scope, []))
        turns = [t for t in raw_turns if t.get("job_id") not in (retired or set())]

        transcript_parts = []
        for idx, turn in enumerate(turns, 1):
            transcript_parts.append(f"[Turn {idx}] User: {turn['user_text']}")
            if turn.get("assistant_text"):
                transcript_parts.append(f"[Turn {idx}] Órbita: {turn['assistant_text']}")
        if focus_hint:
            transcript_parts.append(f"[Requested focus]: {str(focus_hint)[:1000]}")
        if not transcript_parts:
            user_text = job["input"].split("\n\nFile contents:", 1)[0].strip()
            if user_text:
                transcript_parts.append(f"[Current request]: {user_text[:3000]}")

        conversation_blob = "\n".join(transcript_parts)
        flash_sel = pick_flash_model(provider, selected) if provider and selected else None
        model_used = flash_sel.get("model") if flash_sel else None

        added_ids = []
        superseded_ids = []
        episodes_added = 0
        entities_updated = 0
        focus_set = None
        llm_used = False
        consolidation_report = None
        reflection_report = None

        with self.server(scope) as server:
            self.prune(server, retired)
            existing = server.engine.list_memories(limit=15, status="active")
            extracted = None
            if conversation_blob.strip():
                extracted = extract_with_gemini(
                    provider,
                    selected,
                    conversation_blob[:8000],
                    "",
                    existing_memories=existing,
                )
            if extracted is not None:
                llm_used = True
                for mem in (extracted.get("memories") or [])[:10]:
                    content = str(mem.get("content", "")).strip()[:800]
                    if not content:
                        continue
                    new_id = server.engine.store(
                        content=content,
                        category=str(mem.get("category", "general"))[:32],
                        tags=mem.get("tags") if isinstance(mem.get("tags"), list) else [],
                        subject=mem.get("subject"),
                        confidence=float(mem.get("confidence", 0.95)),
                        emotional_intensity=float(mem.get("emotional_intensity", 0.5)),
                        metadata={"orbita_job": job["id"], "source": "llm_flash_organize"},
                    )
                    added_ids.append(new_id)
                    supersedes_id = mem.get("supersedes_id")
                    if isinstance(supersedes_id, int) and supersedes_id != new_id:
                        with server.engine._conn:
                            cur = server.engine._conn.execute(
                                "UPDATE memories SET status='superseded', superseded_by=?, "
                                "superseded_at=CURRENT_TIMESTAMP WHERE id=? AND status='active'",
                                (new_id, supersedes_id),
                            )
                            if cur.rowcount:
                                superseded_ids.append(supersedes_id)
                for ep in (extracted.get("episodes") or [])[:3]:
                    title = str(ep.get("title", "")).strip()
                    narrative = str(ep.get("narrative", "")).strip()
                    if title and narrative:
                        self.call(server, "memory_store_episode", {
                            "title": title[:200],
                            "narrative": narrative[:1500],
                            "emotional_intensity": float(ep.get("emotional_intensity", 0.7)),
                            "emotional_valence": float(ep.get("emotional_valence", 0.0)),
                            "key_learnings": ep.get("key_learnings") if isinstance(ep.get("key_learnings"), list) else [],
                        })
                        episodes_added += 1
                for ent in (extracted.get("entities") or [])[:6]:
                    name = str(ent.get("name", "")).strip()
                    if not name:
                        continue
                    self.call(server, "memory_entity", {
                        "action": "upsert",
                        "name": name[:120],
                        "entity_type": str(ent.get("entity_type", "concept"))[:32],
                        "description": str(ent.get("description", ""))[:400],
                    })
                    entities_updated += 1
                    link_to = ent.get("link_to")
                    if isinstance(link_to, str) and link_to.strip():
                        self.call(server, "memory_entity", {
                            "action": "link",
                            "source": name[:120],
                            "target": link_to.strip()[:120],
                            "relation_type": str(ent.get("relation_type", "relates_to"))[:48],
                        })
                focus = extracted.get("focus")
                if isinstance(focus, dict) and isinstance(focus.get("topic"), str) and focus["topic"].strip():
                    self.call(server, "memory_focus", {
                        "action": "set",
                        "topic": focus["topic"].strip()[:200],
                        "rationale": str(focus.get("rationale", ""))[:300],
                    })
                    focus_set = focus["topic"].strip()[:200]

            if consolidate:
                consolidation_report = self.call(server, "memory_consolidate", {"dry_run": False})
                try:
                    reflection_report = self.call(server, "memory_reflect", {})
                except ValueError:
                    reflection_report = None

        with self.lock:
            self.pending_turns[scope] = []

        return {
            "status": "organized",
            "llm_used": llm_used,
            "model_used": model_used,
            "turns_processed": len(turns),
            "memories_added": added_ids,
            "memories_superseded": superseded_ids,
            "episodes_added": episodes_added,
            "entities_updated": entities_updated,
            "focus_set": focus_set,
            "consolidated": consolidation_report,
            "reflected": reflection_report,
        }

    def manage(self, scope, action, payload, retired):
        if action == "status":
            return self.status(scope)
        with self.server(scope) as server:
            self.prune(server, retired)
            if action == "list":
                query = payload.get("query")
                if isinstance(query, str) and query.strip():
                    return {"items": self.call(server, "memory_recall",
                                               {"query": query[:2000], "limit": 25, "threshold": .12})["memories"]}
                offset = payload.get("offset", 0)
                return {"items": server.engine.list_memories(limit=50, offset=max(0, int(offset)))}
            identifier = int(payload.get("id", 0))
            if action == "get":
                return {"item": server.engine.get_memory(identifier)}
            if action == "edit":
                content = payload.get("content")
                if not isinstance(content, str) or not content.strip() or len(content) > 2000:
                    raise ValueError("Enter a memory of up to 2,000 characters.")
                return {"updated": server.engine.update_memory(identifier, content=content)}
            if action == "delete":
                return {"deleted": server.engine.forget_memory(identifier, hard_delete=True)}
        raise KeyError("Unknown memory action.")

    def model_call(self, scope, job, name, args, retired):
        if name not in MODEL_MEMORY_TOOLS:
            raise PermissionError("Memory tool unavailable.")
        args = dict(args or {})
        if name == "memory_store":
            text = args.get("content")
            if not isinstance(text, str) or not text.strip() or len(text) > 2000:
                raise ValueError("Enter a fact of up to 2,000 characters.")
            meta = dict(args.get("metadata") or {}) if isinstance(args.get("metadata"), dict) else {}
            meta["orbita_job"] = job["id"]
            args["content"] = text
            args["category"] = str(args.get("category", "general"))[:32]
            args["metadata"] = meta
        elif name == "memory_recall":
            args["query"] = str(args.get("query", ""))[:2000]
            args["limit"] = max(1, min(20, int(args.get("limit", 8))))
            args["threshold"] = float(args.get("threshold", 0.15))
        with self.server(scope) as server:
            self.prune(server, retired)
            return self.call(server, name, args)

    def external_call(self, scope, name, tool, args=None):
        if tool:
            return self.external_request(scope, name, "tools/call", {"name": tool, "arguments": args or {}})
        return self.external_request(scope, name, "tools/list", collect="tools")

    def external_search(self, scope, server=None, *, query="", name=None):
        if server is not None and (not isinstance(server, str) or not server):
            raise ValueError("Provide a valid MCP server name.")
        if not isinstance(query, str) or len(query) > 256:
            raise ValueError("Provide an MCP search query of at most 256 characters.")
        stripped = query.strip()
        if name is None and stripped.lower().startswith("select:"):
            target = stripped[7:].strip()
            if ":" in target:
                srv, tool_name = target.split(":", 1)
                server = server or srv.strip()
                name = tool_name.strip()
                query = ""
            elif target:
                servers = self.external_names(scope)
                for srv in ([server] if server else list(servers)):
                    allow = servers.get(srv, {}).get("tools", [])
                    if isinstance(allow, list) and target in allow:
                        server = srv
                        name = target
                        query = ""
                        break
        if name is not None:
            if not server or not isinstance(name, str) or not name or query:
                raise ValueError("Request a schema with an exact server and tool name, without a query.")
            allow = self.external_names(scope).get(server, {}).get("tools", [])
            if not isinstance(allow, list) or name not in allow:
                raise PermissionError("MCP tool outside of configuration.")
            for item in self.external_call(scope, server, None)["tools"]:
                if item.get("name") == name and isinstance(item.get("inputSchema"), dict):
                    return {"server": server, "name": name, "inputSchema": item["inputSchema"]}
            raise ValueError("MCP tool schema unavailable.")

        result = self.external_discover(scope, server)
        terms = [t.lstrip("+") for t in query.casefold().split() if t.lstrip("+")]
        matches = []
        for item in result["tools"]:
            tool_name, description = item.get("name"), item.get("description")
            if not isinstance(tool_name, str) or not tool_name:
                continue
            description = description[:300] if isinstance(description, str) else ""
            label = f'{item["server"]} {tool_name} {description}'.casefold()
            if all(term in label for term in terms):
                matches.append({"server": item["server"], "name": tool_name, "description": description})
        return {**result, "tools": matches[:20], "truncated": len(matches) > 20}

    def external_discover(self, scope, name, *, resources=False):
        servers = self.external_names(scope)
        if name is not None and name not in servers:
            raise PermissionError("MCP server outside of configuration.")
        method, key = ("resources/list", "resources") if resources else ("tools/list", "tools")
        items, errors = [], {}
        for server in (servers if name is None else (name,)):
            try:
                result = self.external_request(scope, server, method, collect=key)
                items.extend({**item, "server": server} for item in result[key] if isinstance(item, dict))
            except (OSError, PermissionError, ValueError) as error:
                if name is not None:
                    raise
                errors[server] = str(error)
        return {key: items, "servers": list(servers) if name is None else [name], "errors": errors}

    def external_request(self, scope, name, method, params=None, *, collect=None):
        config = self.external_names(scope).get(name, {})
        command, parameters = config.get("command"), config.get("args", [])
        allow = config.get("tools", [])
        if (not isinstance(command, str) or not shutil.which(command) or not isinstance(parameters, list)
                or not all(isinstance(item, str) for item in parameters) or not isinstance(allow, list)):
            raise PermissionError("MCP server outside of configuration.")
        if method == "tools/call" and (not params or params.get("name") not in allow):
            raise PermissionError("MCP tool outside of configuration.")
        if method == "resources/read" and (not params or not isinstance(params.get("uri"), str) or not params["uri"]):
            raise ValueError("Provide the MCP resource URI.")
        requests = [
            {"id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05", "capabilities": {},
                                                        "clientInfo": {"name": "Órbita", "version": "1"}}},
            {"method": "notifications/initialized"},
            {"id": 2, "method": method, "params": params or {}},
        ]
        from stdio_mcp import call_stdio
        configured_env = config.get("env", {})
        if not isinstance(configured_env, dict) or not all(isinstance(k, str) and isinstance(v, str)
                                                           for k, v in configured_env.items()):
            raise ValueError("MCP variables must be strings.")
        environment = {key: value for key, value in os.environ.items() if not key.startswith("ORBITA_")}
        result = call_stdio([command, *parameters], requests, environment={**environment, **configured_env},
                            collect=collect)
        if method == "tools/list":
            result["tools"] = [item for item in result["tools"] if isinstance(item, dict) and item.get("name") in allow]
        return result
