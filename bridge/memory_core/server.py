"""
Model Context Protocol (MCP) Server for Órbita Long-Term Memory.
Operates over standard I/O (stdio) using JSON-RPC 2.0.
Provides comprehensive long-term cognitive tools:
- memory_store: Store persistent memory with semantic deduplication & graph auto-weaving.
- memory_recall: Hybrid RRF search enhanced with Ebbinghaus decay & Hebbian LTP salience.
- memory_list: Paginated list of memories with category & status filters.
- memory_stats: Global omni statistics, categories, graph metrics, and database size.
- memory_update: Cleanly update content, category, confidence, intensity, or metadata.
- memory_forget: Archive or permanently delete a memory entry.
- memory_connect: Create semantic edges between memories in the Knowledge Graph.
- memory_relations: Retrieve related memories and graph edges for a given memory.
- memory_graph: Inspect subgraphs (nodes and edges) around topics or entities.
- memory_store_episode: Store rich narrative episodic memories with context & learnings.
- memory_recall_episodes: Semantic search across rich autobiographical episodes.
- memory_working_buffer: Short-term working memory buffer (push, list, clear, consolidate).
- memory_entity: Ontological semantic entity knowledge graph (add, get, list, link).
- memory_timeline: Unified chronological timeline of episodes and affective memories.
- memory_screen_store: Store screen/sensory snapshots with OCR and visual context.
- memory_insights: Query or store deep creative and philosophical insights.
- memory_consolidate: Cognitive cleanup, orphaned edge pruning, and database compaction.
"""

import json
import os
import sys
from typing import Any, Dict, Optional

try:
    from .engine import OrbitaMemoryEngine
except (ImportError, ValueError):
    from engine import OrbitaMemoryEngine


class OrbitaMemoryMCPServer:
    """
    Autonomous MCP JSON-RPC 2.0 stdio server for Órbita Long-Term Memory.
    """

    PROTOCOL_VERSION = "2024-11-05"
    SERVER_NAME = "orbita-memory"
    SERVER_VERSION = "5.0.0"

    def __init__(self, db_path: Optional[str] = None):
        self.engine = OrbitaMemoryEngine(db_path)
        self.initialized = False

    def handle_request(self, message: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        msg_id = message.get("id")
        method = message.get("method")
        params = message.get("params", {})

        if msg_id is None:
            if method == "notifications/initialized":
                self.initialized = True
            return None

        try:
            if method == "initialize":
                result = self._handle_initialize(params)
            elif method == "ping":
                result = {}
            elif method == "tools/list":
                result = self._handle_tools_list()
            elif method == "tools/call":
                result = self._handle_tools_call(params)
            elif method == "resources/list":
                result = self._handle_resources_list()
            elif method == "resources/read":
                result = self._handle_resources_read(params)
            else:
                return {
                    "jsonrpc": "2.0",
                    "id": msg_id,
                    "error": {
                        "code": -32601,
                        "message": f"Method not found: {method}",
                    },
                }

            return {
                "jsonrpc": "2.0",
                "id": msg_id,
                "result": result,
            }
        except Exception as err:
            sys.stderr.write(f"[orbita-memory-mcp] Error in {method}: {err}\n")
            sys.stderr.flush()
            return {
                "jsonrpc": "2.0",
                "id": msg_id,
                "error": {
                    "code": -32000,
                    "message": str(err),
                },
            }

    def _handle_initialize(self, params: Dict[str, Any]) -> Dict[str, Any]:
        return {
            "protocolVersion": self.PROTOCOL_VERSION,
            "capabilities": {
                "tools": {},
                "resources": {},
            },
            "serverInfo": {
                "name": self.SERVER_NAME,
                "version": self.SERVER_VERSION,
            },
        }

    def _handle_tools_list(self) -> Dict[str, Any]:
        return {
            "tools": [
                {
                    "name": "memory_store",
                    "description": "Store a new persistent long-term memory entry in Órbita's memory engine with auto-deduplication and Knowledge Graph linking.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "content": {"type": "string", "description": "Textual content of the memory to record."},
                            "category": {"type": "string", "description": "Category (e.g. preference, fact, rule, decision, dialogue, poetry, tech).", "default": "general"},
                            "tags": {"type": "array", "items": {"type": "string"}, "description": "List of tags associated with this memory."},
                            "subject": {"type": "string", "description": "Core entity or topic for contradiction resolution and graph linking."},
                            "confidence": {"type": "number", "description": "Confidence score 0.0 to 1.0 (default 1.0).", "default": 1.0},
                            "emotional_intensity": {"type": "number", "description": "Affective intensity 0.0 to 1.0 (default 0.5).", "default": 0.5},
                            "event_time": {"type": "string", "description": "When the event took place in the real world."},
                            "metadata": {"type": "object", "description": "Optional dictionary of arbitrary metadata."},
                        },
                        "required": ["content"],
                    },
                },
                {
                    "name": "memory_recall",
                    "description": "Recall relevant long-term memories using hybrid RRF search (FTS5 BM25 + Vector cosine similarity) enhanced by Ebbinghaus retention decay and Hebbian LTP salience.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "query": {"type": "string", "description": "Natural language query or keywords to search for."},
                            "limit": {"type": "integer", "description": "Maximum number of memories to return (default 5).", "default": 5},
                            "category": {"type": "string", "description": "Optional category filter."},
                            "threshold": {"type": "number", "description": "Minimum cosine similarity threshold 0.0 to 1.0 (default 0.0).", "default": 0.0},
                            "include_relations": {"type": "boolean", "description": "Whether to expand recall to linked graph memories (default false).", "default": False},
                        },
                        "required": ["query"],
                    },
                },
                {
                    "name": "memory_list",
                    "description": "List stored memories with pagination and category/status filtering.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "limit": {"type": "integer", "description": "Maximum records to return (default 20).", "default": 20},
                            "offset": {"type": "integer", "description": "Pagination offset (default 0).", "default": 0},
                            "category": {"type": "string", "description": "Optional category filter."},
                            "status": {"type": "string", "description": "Filter by status: 'active', 'superseded', or 'all' (default: 'active').", "default": "active"},
                        },
                    },
                },
                {
                    "name": "memory_stats",
                    "description": "Retrieve comprehensive statistics across all memory tiers, semantic entities, working buffer, and database metrics.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {},
                    },
                },
                {
                    "name": "memory_update",
                    "description": "Update an existing memory entry cleanly.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "id": {"type": "integer", "description": "Integer ID of the memory to update."},
                            "content": {"type": "string", "description": "New content string."},
                            "category": {"type": "string", "description": "New category string."},
                            "confidence": {"type": "number", "description": "New confidence score 0.0 to 1.0."},
                            "emotional_intensity": {"type": "number", "description": "New emotional intensity 0.0 to 1.0."},
                            "tags": {"type": "array", "items": {"type": "string"}, "description": "New list of tags."},
                            "metadata": {"type": "object", "description": "Metadata dictionary to merge or replace."},
                        },
                        "required": ["id"],
                    },
                },
                {
                    "name": "memory_forget",
                    "description": "Archive (status='superseded') or permanently delete a memory entry.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "id": {"type": "integer", "description": "Integer ID of the memory to forget."},
                            "hard_delete": {"type": "boolean", "description": "If true, permanently deletes from DB. If false, archives (default false).", "default": False},
                        },
                        "required": ["id"],
                    },
                },
                {
                    "name": "memory_connect",
                    "description": "Create an explicit semantic relationship between two memories in the Knowledge Graph.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "source_id": {"type": "integer", "description": "ID of the source memory."},
                            "target_id": {"type": "integer", "description": "ID of the target memory."},
                            "relation_type": {"type": "string", "description": "Type of relationship.", "default": "relates_to"},
                            "weight": {"type": "number", "description": "Strength weight 0.0 to 2.0 (default 1.0).", "default": 1.0},
                            "metadata": {"type": "object", "description": "Optional metadata for the relation."},
                        },
                        "required": ["source_id", "target_id"],
                    },
                },
                {
                    "name": "memory_relations",
                    "description": "Retrieve all memories connected to a given memory in the Knowledge Graph.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "id": {"type": "integer", "description": "ID of the memory to inspect."},
                            "direction": {"type": "string", "enum": ["both", "outgoing", "incoming"], "default": "both"},
                        },
                        "required": ["id"],
                    },
                },
                {
                    "name": "memory_graph",
                    "description": "Inspect subgraphs around topics or entities in Órbita's Knowledge Graph.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "topic": {"type": "string", "description": "Topic or keyword to center the subgraph around."},
                            "max_nodes": {"type": "integer", "description": "Maximum number of nodes to return (default 20).", "default": 20},
                        },
                    },
                },
                {
                    "name": "memory_store_episode",
                    "description": "Store a rich narrative episodic memory (events, adventures, emotional breakthroughs with the user).",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "title": {"type": "string", "description": "Headline of the episode."},
                            "narrative": {"type": "string", "description": "Detailed narrative story of what happened."},
                            "location": {"type": "string", "description": "Location of the event (e.g. 'Shopping', 'Bedroom').", "default": "not specified"},
                            "participants": {"type": "array", "items": {"type": "string"}, "description": "List of people/entities involved."},
                            "emotional_intensity": {"type": "number", "description": "Emotional intensity 0.0 to 1.0 (default 0.7).", "default": 0.7},
                            "emotional_valence": {"type": "number", "description": "Affective valence -1.0 to +1.0 (default 0.0).", "default": 0.0},
                            "started_at": {"type": "string", "description": "Event timestamp string."},
                            "key_learnings": {"type": "array", "items": {"type": "string"}, "description": "Key takeaways or lessons learned."},
                            "tags": {"type": "array", "items": {"type": "string"}, "description": "Tags."},
                        },
                        "required": ["title", "narrative"],
                    },
                },
                {
                    "name": "memory_recall_episodes",
                    "description": "Semantic search across rich autobiographical episodes using vector embeddings.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "query": {"type": "string", "description": "Search query for episode recall."},
                            "limit": {"type": "integer", "description": "Max episodes to return (default 5).", "default": 5},
                        },
                        "required": ["query"],
                    },
                },
                {
                    "name": "memory_working_buffer",
                    "description": "Manage Órbita's short-term working memory buffer (push, list, clear, consolidate).",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "action": {"type": "string", "enum": ["push", "list", "clear", "consolidate"], "default": "list"},
                            "content": {"type": "string", "description": "Content string (required for push)."},
                            "priority": {"type": "integer", "description": "Priority 1 to 10 (default 5).", "default": 5},
                            "ttl_seconds": {"type": "integer", "description": "Time-to-live in seconds (default 3600).", "default": 3600},
                        },
                    },
                },
                {
                    "name": "memory_entity",
                    "description": "Ontological semantic entity knowledge graph management (upsert, get, list, link).",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "action": {"type": "string", "enum": ["upsert", "get", "list", "link"], "default": "list"},
                            "name": {"type": "string", "description": "Entity name."},
                            "entity_type": {"type": "string", "description": "Type: person, work, pet, concept, place.", "default": "concept"},
                            "description": {"type": "string", "description": "Entity description."},
                            "source": {"type": "string", "description": "Source entity name for link."},
                            "target": {"type": "string", "description": "Target entity name for link."},
                            "relation_type": {"type": "string", "description": "Relation predicate (e.g. loves, brother_of).", "default": "relates_to"},
                            "importance": {"type": "number", "description": "Importance score 0.0 to 1.0.", "default": 0.5},
                        },
                    },
                },
                {
                    "name": "memory_timeline",
                    "description": "Retrieve unified chronological timeline of episodes and affective memories.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "limit": {"type": "integer", "description": "Max events to return (default 20).", "default": 20},
                            "offset": {"type": "integer", "description": "Pagination offset (default 0).", "default": 0},
                            "min_intensity": {"type": "number", "description": "Filter by minimum emotional intensity (default 0.0).", "default": 0.0},
                        },
                    },
                },
                {
                    "name": "memory_screen_store",
                    "description": "Store sensory or screen context snapshot with OCR and visual annotations.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "caption": {"type": "string", "description": "Description of what was seen or displayed."},
                            "ocr_text": {"type": "string", "description": "Recognized text from screen/image."},
                            "snapshot_type": {"type": "string", "description": "Type: screen, camera, mind_state.", "default": "screen"},
                            "raw_data": {"type": "object", "description": "Arbitrary extra metadata."},
                        },
                        "required": ["caption"],
                    },
                },
                {
                    "name": "memory_insights",
                    "description": "Retrieve or record deep cognitive and philosophical insights generated by Órbita.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "action": {"type": "string", "enum": ["list", "store"], "default": "list"},
                            "insight_text": {"type": "string", "description": "Insight text (required for store)."},
                            "domain": {"type": "string", "description": "Domain (e.g. writing, psychology, hacking).", "default": "general"},
                            "confidence": {"type": "number", "description": "Confidence score 0.0 to 1.0.", "default": 0.9},
                        },
                    },
                },
                {
                    "name": "memory_consolidate",
                    "description": "Perform cognitive consolidation: prune expired working memories and optimize SQLite indexes.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "dry_run": {"type": "boolean", "description": "Simulate cleanup without committing.", "default": False},
                        },
                    },
                },
                {
                    "name": "memory_focus",
                    "description": "Control Órbita's active selective attention and cognitive focus (set, get, clear).",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "action": {"type": "string", "enum": ["set", "get", "clear"], "default": "get"},
                            "topic": {"type": "string", "description": "Topic or task to focus attention on (required for set)."},
                            "rationale": {"type": "string", "description": "Why this topic is in focus."},
                            "ttl_seconds": {"type": "integer", "description": "Duration of focus in seconds (default 1800).", "default": 1800},
                            "priority": {"type": "integer", "description": "Focus priority 1 to 10 (default 10).", "default": 10},
                        },
                    },
                },
                {
                    "name": "memory_reflect",
                    "description": "Trigger deep autonomous cognitive reflection, thematic clustering, and ontological synapse weaving.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {},
                    },
                },
            ]
        }

    def _handle_tools_call(self, params: Dict[str, Any]) -> Dict[str, Any]:
        name = params.get("name")
        args = params.get("arguments", {})

        # 2. memory_store
        if name == "memory_store":
            content = args.get("content", "")
            category = args.get("category", "general")
            tags = args.get("tags", [])
            subject = args.get("subject")
            confidence = float(args.get("confidence", 1.0))
            emotional_intensity = float(args.get("emotional_intensity", 0.5))
            event_time = args.get("event_time")
            metadata = args.get("metadata", {})

            mem_id = self.engine.store(
                content=content,
                category=category,
                tags=tags,
                metadata=metadata,
                subject=subject,
                confidence=confidence,
                emotional_intensity=emotional_intensity,
                event_time=event_time,
                auto_relate=True,
            )
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "memory_id": mem_id,
                                "message": f"Memory stored successfully with ID {mem_id}.",
                            },
                            ensure_ascii=False,
                        ),
                    }
                ],
                "isError": False,
            }

        # 3. memory_recall
        elif name == "memory_recall":
            query = args.get("query", "")
            limit = int(args.get("limit", 5))
            category = args.get("category")
            threshold = float(args.get("threshold", 0.0))
            include_relations = bool(args.get("include_relations", False))

            results = self.engine.recall(
                query=query,
                limit=limit,
                category=category,
                threshold=threshold,
                include_relations=include_relations,
            )
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "query": query,
                                "count": len(results),
                                "memories": results,
                            },
                            ensure_ascii=False,
                            indent=2,
                        ),
                    }
                ],
                "isError": False,
            }

        # 4. memory_list
        elif name == "memory_list":
            limit = int(args.get("limit", 20))
            offset = int(args.get("offset", 0))
            category = args.get("category")
            status = args.get("status", "active")

            results = self.engine.list_memories(
                limit=limit,
                offset=offset,
                category=category,
                status=status,
            )
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "count": len(results),
                                "offset": offset,
                                "status_filter": status,
                                "memories": results,
                            },
                            ensure_ascii=False,
                            indent=2,
                        ),
                    }
                ],
                "isError": False,
            }

        # 5. memory_stats
        elif name == "memory_stats":
            stats = self.engine.get_omni_stats()
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(stats, ensure_ascii=False, indent=2),
                    }
                ],
                "isError": False,
            }

        # 6. memory_update
        elif name == "memory_update":
            mem_id = int(args.get("id"))
            success = self.engine.update_memory(
                memory_id=mem_id,
                content=args.get("content"),
                category=args.get("category"),
                confidence=args.get("confidence"),
                emotional_intensity=args.get("emotional_intensity"),
                tags=args.get("tags"),
                metadata=args.get("metadata"),
            )
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success" if success else "not_found",
                                "memory_id": mem_id,
                                "updated": success,
                            },
                            ensure_ascii=False,
                        ),
                    }
                ],
                "isError": not success,
            }

        # 7. memory_forget
        elif name == "memory_forget":
            mem_id = int(args.get("id"))
            hard_delete = bool(args.get("hard_delete", False))
            success = self.engine.forget_memory(memory_id=mem_id, hard_delete=hard_delete)
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success" if success else "not_found",
                                "memory_id": mem_id,
                                "forgotten": success,
                                "hard_deleted": hard_delete,
                            },
                            ensure_ascii=False,
                        ),
                    }
                ],
                "isError": not success,
            }

        # 8. memory_connect
        elif name == "memory_connect":
            source_id = int(args.get("source_id"))
            target_id = int(args.get("target_id"))
            rel_type = args.get("relation_type", "relates_to")
            weight = float(args.get("weight", 1.0))
            metadata = args.get("metadata", {})

            rel_id = self.engine.connect_memories(
                source_id=source_id,
                target_id=target_id,
                relation_type=rel_type,
                weight=weight,
                metadata=metadata,
            )
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "relation_id": rel_id,
                                "source_id": source_id,
                                "target_id": target_id,
                                "relation_type": rel_type,
                            },
                            ensure_ascii=False,
                        ),
                    }
                ],
                "isError": False,
            }

        # 9. memory_relations
        elif name == "memory_relations":
            mem_id = int(args.get("id"))
            direction = args.get("direction", "both")
            relations = self.engine.get_related_memories(memory_id=mem_id, direction=direction)
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "memory_id": mem_id,
                                "count": len(relations),
                                "relations": relations,
                            },
                            ensure_ascii=False,
                            indent=2,
                        ),
                    }
                ],
                "isError": False,
            }

        # 10. memory_graph
        elif name == "memory_graph":
            topic = args.get("topic")
            max_nodes = int(args.get("max_nodes", 20))
            graph_data = self.engine.inspect_graph(topic=topic, max_nodes=max_nodes)
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "topic": topic,
                                "graph": graph_data,
                            },
                            ensure_ascii=False,
                            indent=2,
                        ),
                    }
                ],
                "isError": False,
            }

        # 12. memory_store_episode
        elif name == "memory_store_episode":
            title = args.get("title", "")
            narrative = args.get("narrative", "")
            location = args.get("location", "not specified")
            participants = args.get("participants", ["User", "Órbita"])
            emotional_intensity = float(args.get("emotional_intensity", 0.7))
            emotional_valence = float(args.get("emotional_valence", 0.0))
            started_at = args.get("started_at")
            key_learnings = args.get("key_learnings", [])
            tags = args.get("tags", [])

            ep_id = self.engine.store_episode(
                title=title,
                narrative=narrative,
                location=location,
                participants=participants,
                emotional_intensity=emotional_intensity,
                emotional_valence=emotional_valence,
                started_at=started_at,
                key_learnings=key_learnings,
                tags=tags,
            )
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "episode_id": ep_id,
                                "title": title,
                                "message": f"Episodic memory stored with ID {ep_id}.",
                            },
                            ensure_ascii=False,
                        ),
                    }
                ],
                "isError": False,
            }

        # 13. memory_recall_episodes
        elif name == "memory_recall_episodes":
            query = args.get("query", "")
            limit = int(args.get("limit", 5))
            episodes = self.engine.recall_episodes(query=query, limit=limit)
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "count": len(episodes),
                                "episodes": episodes,
                            },
                            ensure_ascii=False,
                            indent=2,
                        ),
                    }
                ],
                "isError": False,
            }

        # 14. memory_working_buffer
        elif name == "memory_working_buffer":
            action = args.get("action", "list")
            if action == "push":
                cnt = args.get("content", "")
                prio = int(args.get("priority", 5))
                ttl = int(args.get("ttl_seconds", 3600))
                wid = self.engine.push_working_memory(content=cnt, priority=prio, ttl_seconds=ttl)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "action": "push", "id": wid})}],
                    "isError": False,
                }
            elif action == "clear":
                c = self.engine.clear_working_memory()
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "action": "clear", "cleared_count": c})}],
                    "isError": False,
                }
            elif action == "consolidate":
                promoted = self.engine.consolidate_working_memory()
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "action": "consolidate", "promoted_ids": promoted})}],
                    "isError": False,
                }
            else:
                items = self.engine.get_working_memory(limit=20)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "action": "list", "count": len(items), "items": items}, ensure_ascii=False, indent=2)}],
                    "isError": False,
                }

        # 15. memory_entity
        elif name == "memory_entity":
            action = args.get("action", "list")
            if action == "upsert":
                ename = args.get("name", "")
                etype = args.get("entity_type", "concept")
                edesc = args.get("description", "")
                eimp = float(args.get("importance", 0.5))
                eid = self.engine.upsert_entity(name=ename, entity_type=etype, description=edesc, importance=eimp)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "action": "upsert", "entity_id": eid, "name": ename})}],
                    "isError": False,
                }
            elif action == "get":
                ename = args.get("name", "")
                net = self.engine.get_entity_network(ename)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "network": net}, ensure_ascii=False, indent=2)}],
                    "isError": False,
                }
            elif action == "link":
                src = args.get("source", "")
                tgt = args.get("target", "")
                rel = args.get("relation_type", "relates_to")
                lid = self.engine.link_entities(src, tgt, relation_type=rel)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "action": "link", "link_id": lid})}],
                    "isError": False,
                }
            else:
                ents = self.engine.list_entities(limit=50)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "count": len(ents), "entities": ents}, ensure_ascii=False, indent=2)}],
                    "isError": False,
                }

        # 16. memory_timeline
        elif name == "memory_timeline":
            limit = int(args.get("limit", 20))
            offset = int(args.get("offset", 0))
            min_int = float(args.get("min_intensity", 0.0))
            timeline = self.engine.get_timeline(limit=limit, offset=offset, min_intensity=min_int)
            return {
                "content": [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "status": "success",
                                "count": len(timeline),
                                "timeline": timeline,
                            },
                            ensure_ascii=False,
                            indent=2,
                        ),
                    }
                ],
                "isError": False,
            }

        # 17. memory_screen_store
        elif name == "memory_screen_store":
            cap = args.get("caption", "")
            ocr = args.get("ocr_text")
            stype = args.get("snapshot_type", "screen")
            raw_d = args.get("raw_data", {})
            sid = self.engine.store_snapshot(snapshot_type=stype, caption=cap, ocr_text=ocr, raw_data=raw_d, emotional_snapshot={})
            return {
                "content": [{"type": "text", "text": json.dumps({"status": "success", "snapshot_id": sid, "caption": cap})}],
                "isError": False,
            }

        # 19. memory_insights
        elif name == "memory_insights":
            action = args.get("action", "list")
            if action == "store":
                txt = args.get("insight_text", "")
                dom = args.get("domain", "general")
                conf = float(args.get("confidence", 0.9))
                iid = self.engine.store_insight(insight_text=txt, domain=dom, confidence=conf)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "insight_id": iid})}],
                    "isError": False,
                }
            else:
                insights = self.engine.get_insights(limit=10)
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "count": len(insights), "insights": insights}, ensure_ascii=False, indent=2)}],
                    "isError": False,
                }

        # 20. memory_consolidate
        elif name == "memory_consolidate":
            dry_run = bool(args.get("dry_run", False))
            res = self.engine.consolidate_memories(dry_run=dry_run)
            return {
                "content": [{"type": "text", "text": json.dumps(res, ensure_ascii=False, indent=2)}],
                "isError": False,
            }

        # 21. memory_focus (Cortex Focus Control)
        elif name == "memory_focus":
            action = args.get("action", "get")
            if action == "set":
                top = args.get("topic", "")
                rat = args.get("rationale", "")
                ttl = int(args.get("ttl_seconds", 1800))
                prio = int(args.get("priority", 10))
                res = self.engine.set_cognitive_focus(topic=top, rationale=rat, ttl_seconds=ttl, priority=prio)
                return {
                    "content": [{"type": "text", "text": json.dumps(res, ensure_ascii=False, indent=2)}],
                    "isError": False,
                }
            elif action == "clear":
                c = self.engine.clear_cognitive_focus()
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "cleared": c})}],
                    "isError": False,
                }
            else:
                focus = self.engine.get_cognitive_focus()
                return {
                    "content": [{"type": "text", "text": json.dumps({"status": "success", "focus": focus}, ensure_ascii=False, indent=2)}],
                    "isError": False,
                }

        # 22. memory_reflect (Cortex Deep Reflection & Synapse Auto-Weave)
        elif name == "memory_reflect":
            reflection = self.engine.reflect_and_synthesize()
            return {
                "content": [{"type": "text", "text": json.dumps(reflection, ensure_ascii=False, indent=2)}],
                "isError": False,
            }

        else:
            raise ValueError(f"Unknown tool: {name}")

    def _handle_resources_list(self) -> Dict[str, Any]:
        return {
            "resources": [
                {
                    "uri": "orbita-memory://profile",
                    "name": "Órbita & User Cognitive Profile",
                    "mimeType": "text/markdown",
                    "description": "Essential active preferences, rules, and core facts.",
                },
                {
                    "uri": "orbita-memory://stats",
                    "name": "Long-Term Memory Statistics",
                    "mimeType": "application/json",
                    "description": "JSON object with category counts, Knowledge Graph metrics, and storage size.",
                },
                {
                    "uri": "orbita-memory://recent",
                    "name": "Recent Memory Records",
                    "mimeType": "text/markdown",
                    "description": "Markdown list of the 10 most recently stored memories.",
                },
            ]
        }

    def _handle_resources_read(self, params: Dict[str, Any]) -> Dict[str, Any]:
        uri = params.get("uri")

        if uri == "orbita-memory://profile":
            prefs = self.engine.list_memories(limit=20, category="preference")
            rules = self.engine.list_memories(limit=20, category="rule")
            facts = self.engine.list_memories(limit=20, category="fact")

            lines = ["# Órbita & User Long-Term Memory Profile (v5.0 Omni-Mind)\n"]
            if prefs:
                lines.append("## Preferences:")
                for p in prefs:
                    lines.append(f"- {p['content']}")
                lines.append("")
            if rules:
                lines.append("## Guidelines and rules:")
                for r in rules:
                    lines.append(f"- {r['content']}")
                lines.append("")
            if facts:
                lines.append("## Fatos Relevantes:")
                for f in facts:
                    lines.append(f"- {f['content']}")
                lines.append("")

            content_text = "\n".join(lines)
            return {
                "contents": [
                    {
                        "uri": uri,
                        "mimeType": "text/markdown",
                        "text": content_text,
                    }
                ]
            }

        elif uri == "orbita-memory://stats":
            stats = self.engine.get_omni_stats()
            return {
                "contents": [
                    {
                        "uri": uri,
                        "mimeType": "application/json",
                        "text": json.dumps(stats, ensure_ascii=False, indent=2),
                    }
                ]
            }

        elif uri == "orbita-memory://recent":
            recent = self.engine.list_memories(limit=10)
            lines = ["# Recent Stored Memories\n"]
            for m in recent:
                cat = m.get("category", "general")
                created = m.get("created_at", "")
                content = m.get("content", "")
                lines.append(f"- **[{cat.upper()}]** ({created}): {content}")

            return {
                "contents": [
                    {
                        "uri": uri,
                        "mimeType": "text/markdown",
                        "text": "\n".join(lines),
                    }
                ]
            }

        else:
            raise ValueError(f"Resource URI not found: {uri}")

    def run_stdio(self) -> None:
        sys.stderr.write("[orbita-memory-mcp] Server v5.0 Omni-Mind starting on stdio...\n")
        sys.stderr.flush()

        content_length: Optional[int] = None

        while True:
            line = sys.stdin.readline()
            if not line:
                break

            line_stripped = line.strip()

            if line.startswith("Content-Length:"):
                try:
                    content_length = int(line.split(":", 1)[1].strip())
                    continue
                except ValueError:
                    content_length = None

            if not line_stripped:
                if content_length is not None:
                    raw_body = sys.stdin.read(content_length)
                    content_length = None
                    try:
                        req_data = json.loads(raw_body)
                        response = self.handle_request(req_data)
                        if response is not None:
                            self._send_response(response)
                    except json.JSONDecodeError as err:
                        sys.stderr.write(f"[orbita-memory-mcp] JSON parse error: {err}\n")
                continue

            try:
                req_data = json.loads(line_stripped)
                response = self.handle_request(req_data)
                if response is not None:
                    self._send_response(response)
            except json.JSONDecodeError as err:
                sys.stderr.write(f"[orbita-memory-mcp] JSON parse error: {err}\n")
                sys.stderr.flush()

    def _send_response(self, response: Dict[str, Any]) -> None:
        out_json = json.dumps(response, ensure_ascii=False)
        sys.stdout.write(f"{out_json}\n")
        sys.stdout.flush()


def main():
    db_path = os.environ.get("ORBITA_MEMORY_DB")
    if len(sys.argv) > 1 and sys.argv[1].startswith("--db="):
        db_path = sys.argv[1].split("=", 1)[1]
    elif len(sys.argv) > 2 and sys.argv[1] == "--db":
        db_path = sys.argv[2]

    server = OrbitaMemoryMCPServer(db_path=db_path)
    server.run_stdio()


if __name__ == "__main__":
    main()
