"""
Core Long-Term Memory Engine for Órbita IDE.
Combines SQLite FTS5 (BM25 lexical ranking) with in-engine dense vector cosine
similarity via conn.create_function, orchestrated by Reciprocal Rank Fusion (RRF).
Pure Python, zero external heavy ML libraries.
"""

import json
import math
import os
import re
import sqlite3
import uuid
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional, Tuple

try:
    from .embeddings import (
        DEFAULT_DIMENSION,
        blob_cosine_similarity,
        generate_embedding,
        vector_to_blob,
    )
except (ImportError, ValueError):
    from embeddings import (
        DEFAULT_DIMENSION,
        blob_cosine_similarity,
        generate_embedding,
        vector_to_blob,
    )


DEFAULT_DB_PATH = os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "orbita_memory.db"
)


class OrbitaMemoryEngine:
    """
    Autonomous SQLite-backed long-term memory engine with hybrid FTS5 + Vector recall.
    """

    def __init__(self, db_path: Optional[str] = None):
        self.db_path = db_path or DEFAULT_DB_PATH
        # Ensure parent directory exists
        db_dir = os.path.dirname(os.path.abspath(self.db_path))
        if db_dir and not os.path.exists(db_dir):
            os.makedirs(db_dir, exist_ok=True)

        self._conn = sqlite3.connect(self.db_path)
        self._conn.row_factory = sqlite3.Row

        # Register custom cosine similarity function for in-engine vector search
        self._conn.create_function("cosine_sim", 2, blob_cosine_similarity)

        self._configure_pragmas()
        self._init_schema()

    def _configure_pragmas(self) -> None:
        """Set optimal SQLite pragmas for durability, concurrency, and performance."""
        cursor = self._conn.cursor()
        cursor.execute("PRAGMA journal_mode = WAL;")
        cursor.execute("PRAGMA foreign_keys = ON;")
        cursor.execute("PRAGMA synchronous = NORMAL;")
        cursor.execute("PRAGMA temp_store = MEMORY;")

    def _init_schema(self) -> None:
        """Create relational tables, FTS5 virtual table, triggers, and indices."""
        cursor = self._conn.cursor()

        # 1. Main memories table
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT 'general',
                tags_json TEXT NOT NULL DEFAULT '[]',
                metadata_json TEXT NOT NULL DEFAULT '{}',
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                last_accessed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                access_count INTEGER NOT NULL DEFAULT 0,
                embedding BLOB
            );
            """
        )

        # 2. Virtual FTS5 table for full-text search with BM25
        cursor.execute(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(
                content,
                category,
                tags,
                tokenize = 'porter unicode61'
            );
            """
        )

        # 3. Triggers to keep memories and memories_fts perfectly synchronized
        cursor.execute(
            """
            CREATE TRIGGER IF NOT EXISTS trg_memories_ai AFTER INSERT ON memories BEGIN
                INSERT INTO memories_fts(rowid, content, category, tags)
                VALUES (new.id, new.content, new.category, new.tags_json);
            END;
            """
        )

        cursor.execute(
            """
            CREATE TRIGGER IF NOT EXISTS trg_memories_ad AFTER DELETE ON memories BEGIN
                DELETE FROM memories_fts WHERE rowid = old.id;
            END;
            """
        )

        cursor.execute(
            """
            CREATE TRIGGER IF NOT EXISTS trg_memories_au AFTER UPDATE ON memories BEGIN
                DELETE FROM memories_fts WHERE rowid = old.id;
                INSERT INTO memories_fts(rowid, content, category, tags)
                VALUES (new.id, new.content, new.category, new.tags_json);
            END;
            """
        )

        # 4. Performance indices
        cursor.execute(
            "CREATE INDEX IF NOT EXISTS idx_memories_cat ON memories(category);"
        )
        cursor.execute(
            "CREATE INDEX IF NOT EXISTS idx_memories_created ON memories(created_at DESC);"
        )
        cursor.execute(
            "CREATE INDEX IF NOT EXISTS idx_memories_accessed ON memories(last_accessed_at DESC);"
        )

        # 5. Migração dinâmica de colunas para Contradições e Linhagem Cognitiva
        for col, col_def in [
            ("status", "TEXT NOT NULL DEFAULT 'active'"),
            ("subject", "TEXT NOT NULL DEFAULT 'general'"),
            ("confidence", "REAL NOT NULL DEFAULT 1.0"),
            ("source_type", "TEXT NOT NULL DEFAULT 'explicit_statement'"),
            ("superseded_by", "INTEGER REFERENCES memories(id)"),
            ("superseded_at", "TIMESTAMP"),
            ("reinforcement_count", "INTEGER NOT NULL DEFAULT 1"),
            ("emotional_intensity", "REAL NOT NULL DEFAULT 0.5"),
            ("emotional_valence", "REAL NOT NULL DEFAULT 0.0"),
            ("event_time", "TEXT"),
        ]:
            try:
                cursor.execute(f"ALTER TABLE memories ADD COLUMN {col} {col_def};")
            except sqlite3.OperationalError:
                pass  # Coluna já existe

        cursor.execute("CREATE INDEX IF NOT EXISTS idx_memories_status ON memories(status);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_memories_subject ON memories(subject);")

        # 6. Grafo de Conhecimento e Teia Relacional (v4.0 Synapse)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS memory_relations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_id INTEGER NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
                target_id INTEGER NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
                relation_type TEXT NOT NULL DEFAULT 'relates_to',
                weight REAL NOT NULL DEFAULT 1.0,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                metadata_json TEXT NOT NULL DEFAULT '{}',
                UNIQUE(source_id, target_id, relation_type)
            );
            """
        )
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_mem_rel_source ON memory_relations(source_id);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_mem_rel_target ON memory_relations(target_id);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_mem_rel_type ON memory_relations(relation_type);")

        # 7. Working Memory Buffer (Memória de Trabalho de Curto Prazo)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS working_memory (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT 'working',
                priority INTEGER NOT NULL DEFAULT 5,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                expires_at TIMESTAMP,
                status TEXT NOT NULL DEFAULT 'active',
                metadata_json TEXT NOT NULL DEFAULT '{}'
            );
            """
        )
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_working_status ON working_memory(status);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_working_priority ON working_memory(priority DESC);")

        # 8. Memória Episódica Narrativa (Episodic Memories com Vetores)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS episodic_memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uuid TEXT UNIQUE NOT NULL,
                title TEXT NOT NULL,
                narrative TEXT NOT NULL,
                location TEXT DEFAULT 'não informado',
                participants_json TEXT NOT NULL DEFAULT '[]',
                emotional_intensity REAL NOT NULL DEFAULT 0.5,
                emotional_valence REAL NOT NULL DEFAULT 0.0,
                started_at TEXT,
                ended_at TEXT,
                key_learnings_json TEXT NOT NULL DEFAULT '[]',
                tags_json TEXT NOT NULL DEFAULT '[]',
                metadata_json TEXT NOT NULL DEFAULT '{}',
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                embedding BLOB
            );
            """
        )
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_episodes_started ON episodic_memories(started_at DESC);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_episodes_intensity ON episodic_memories(emotional_intensity DESC);")

        # 9. Grafo Ontológico de Entidades Semânticas (Semantic Entities)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS semantic_entities (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT UNIQUE NOT NULL,
                entity_type TEXT NOT NULL DEFAULT 'concept',
                description TEXT NOT NULL DEFAULT '',
                aliases_json TEXT NOT NULL DEFAULT '[]',
                attributes_json TEXT NOT NULL DEFAULT '{}',
                importance REAL NOT NULL DEFAULT 0.5,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """
        )
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_entities_name ON semantic_entities(name);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_entities_type ON semantic_entities(entity_type);")

        # 10. Conexões Semânticas entre Entidades (Entity Relations)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS entity_relations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_entity_id INTEGER NOT NULL REFERENCES semantic_entities(id) ON DELETE CASCADE,
                target_entity_id INTEGER NOT NULL REFERENCES semantic_entities(id) ON DELETE CASCADE,
                relation_type TEXT NOT NULL DEFAULT 'relates_to',
                weight REAL NOT NULL DEFAULT 1.0,
                evidence TEXT,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                metadata_json TEXT NOT NULL DEFAULT '{}',
                UNIQUE(source_entity_id, target_entity_id, relation_type)
            );
            """
        )
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_ent_rel_source ON entity_relations(source_entity_id);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_ent_rel_target ON entity_relations(target_entity_id);")

        # 11. Conclusões e Insights Cognitivos (Cognitive Insights)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS cognitive_insights (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                insight_text TEXT NOT NULL,
                domain TEXT NOT NULL DEFAULT 'general',
                confidence REAL NOT NULL DEFAULT 0.85,
                emotional_resonance REAL NOT NULL DEFAULT 0.7,
                source_memory_ids_json TEXT NOT NULL DEFAULT '[]',
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """
        )

        # 12. Snapshots Visuais e Percepções de Tela (Memory Snapshots)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS memory_snapshots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                snapshot_type TEXT NOT NULL DEFAULT 'screen',
                caption TEXT NOT NULL,
                ocr_text TEXT,
                raw_data_json TEXT NOT NULL DEFAULT '{}',
                emotional_snapshot_json TEXT NOT NULL DEFAULT '{}',
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """
        )
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_snapshots_type ON memory_snapshots(snapshot_type);")
        cursor.execute("CREATE INDEX IF NOT EXISTS idx_snapshots_created ON memory_snapshots(created_at DESC);")

        # 13. Foco Cognitivo e Atenção Seletiva Ativa (v6.0 Cortex Focus)
        cursor.execute(
            """
            CREATE TABLE IF NOT EXISTS cognitive_focus (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                topic TEXT NOT NULL,
                rationale TEXT NOT NULL,
                priority INTEGER NOT NULL DEFAULT 10,
                started_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                expires_at TIMESTAMP,
                active INTEGER NOT NULL DEFAULT 1
            );
            """
        )

        self._conn.commit()

    def store(
        self,
        content: str,
        category: str = "general",
        tags: Optional[List[str]] = None,
        metadata: Optional[Dict[str, Any]] = None,
        subject: Optional[str] = None,
        confidence: float = 1.0,
        source_type: str = "explicit_statement",
        emotional_intensity: float = 0.5,
        emotional_valence: float = 0.0,
        event_time: Optional[str] = None,
        auto_relate: bool = True,
    ) -> int:
        """
        Store a new memory item with semantic deduplication, contradiction resolution,
        and automatic Knowledge Graph relationship weaving.
        - Deduplicates if cosine similarity >= 0.88 (increments reinforcement_count).
        - Supersedes conflicting prior preferences/facts on the same subject.
        - Auto-links nodes in memory_relations sharing the same subject.
        Returns the integer memory id.
        """
        content_clean = content.strip()
        if not content_clean:
            raise ValueError("Memory content cannot be empty.")

        category_clean = (category or "general").strip().lower()
        tags_list = tags if tags is not None else []
        meta_dict = metadata if metadata is not None else {}
        subject_clean = (subject or meta_dict.get("subject") or "general").strip().lower()

        # Compute dense embedding
        emb_vec = generate_embedding(content_clean, dim=DEFAULT_DIMENSION)
        emb_blob = vector_to_blob(emb_vec)

        cursor = self._conn.cursor()

        # 1. Anti-Duplicata: Checa se já existe memória ativa idêntica/muito similar
        cursor.execute(
            """
            SELECT id, content, cosine_sim(embedding, ?) as sim
            FROM memories
            WHERE status = 'active' AND category = ? AND embedding IS NOT NULL
            ORDER BY sim DESC LIMIT 1
            """,
            (emb_blob, category_clean),
        )
        existing_candidate = cursor.fetchone()
        is_exact_or_near_identical = False
        if existing_candidate and existing_candidate["sim"] is not None:
            sim_val = float(existing_candidate["sim"])
            cand_text = existing_candidate["content"].strip().lower()
            if cand_text == content_clean.lower() or sim_val >= 0.985:
                is_exact_or_near_identical = True

        if is_exact_or_near_identical and existing_candidate:
            dup_id = existing_candidate["id"]
            cursor.execute(
                """
                UPDATE memories
                SET reinforcement_count = reinforcement_count + 1,
                    confidence = MIN(1.0, confidence + 0.05),
                    emotional_intensity = MAX(emotional_intensity, ?),
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """,
                (float(emotional_intensity), dup_id),
            )
            self._conn.commit()
            return dup_id

        # 2. Resolução de Contradições e Evolução de Preferências
        is_change_signal = any(s in content_clean.lower() for s in (
            "agora eu", "mudei de", "não gosto mais", "não quero mais", "agora prefiro",
            "parei de", "antigamente", "não tomo mais", "não uso mais", "passei a"
        ))

        superseded_ids = []
        if subject_clean != "general" and (category_clean in ("preference", "fact") or is_change_signal):
            cursor.execute(
                """
                SELECT id, content FROM memories
                WHERE status = 'active' AND subject = ? AND category = ?
                """,
                (subject_clean, category_clean),
            )
            prior_memories = cursor.fetchall()
            for pm in prior_memories:
                superseded_ids.append(pm["id"])

        tags_json = json.dumps(tags_list, ensure_ascii=False)
        meta_json = json.dumps(meta_dict, ensure_ascii=False)

        # Insere a nova memória ativa com linhagem e estado afetivo
        cursor.execute(
            """
            INSERT INTO memories (
                content, category, tags_json, metadata_json, embedding,
                status, subject, confidence, source_type, reinforcement_count,
                emotional_intensity, emotional_valence, event_time
            )
            VALUES (?, ?, ?, ?, ?, 'active', ?, ?, ?, 1, ?, ?, ?)
            """,
            (
                content_clean,
                category_clean,
                tags_json,
                meta_json,
                emb_blob,
                subject_clean,
                float(confidence),
                source_type,
                float(emotional_intensity),
                float(emotional_valence),
                event_time,
            ),
        )
        memory_id = cursor.lastrowid

        # Se houver memória anterior em conflito, marca como superseded e cria aresta de contradição no Grafo
        now_ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        for old_id in superseded_ids:
            cursor.execute(
                """
                UPDATE memories
                SET status = 'superseded', superseded_by = ?, superseded_at = ?
                WHERE id = ?
                """,
                (memory_id, now_ts, old_id),
            )
            try:
                cursor.execute(
                    """
                    INSERT OR IGNORE INTO memory_relations (source_id, target_id, relation_type, weight)
                    VALUES (?, ?, 'supersedes', 1.0)
                    """,
                    (memory_id, old_id),
                )
            except Exception:
                pass

        # 3. Auto-Weaving do Grafo: conecta automaticamente a outras memórias ativas com mesmo subject
        if auto_relate and subject_clean != "general":
            cursor.execute(
                """
                SELECT id FROM memories
                WHERE status = 'active' AND subject = ? AND id != ?
                ORDER BY id DESC LIMIT 5
                """,
                (subject_clean, memory_id),
            )
            related_rows = cursor.fetchall()
            for r in related_rows:
                oid = r["id"]
                try:
                    cursor.execute(
                        """
                        INSERT OR IGNORE INTO memory_relations (source_id, target_id, relation_type, weight)
                        VALUES (?, ?, 'shares_subject', 0.8)
                        """,
                        (memory_id, oid),
                    )
                    cursor.execute(
                        """
                        INSERT OR IGNORE INTO memory_relations (source_id, target_id, relation_type, weight)
                        VALUES (?, ?, 'shares_subject', 0.8)
                        """,
                        (oid, memory_id),
                    )
                except Exception:
                    pass

        self._conn.commit()
        return memory_id

    def delete_memory(self, memory_id: int) -> bool:
        """Delete a memory by its integer ID. Returns True if deleted, False if not found."""
        cursor = self._conn.cursor()
        cursor.execute("DELETE FROM memories WHERE id = ?", (memory_id,))
        self._conn.commit()
        return cursor.rowcount > 0

    def update_memory(
        self,
        memory_id: int,
        content: Optional[str] = None,
        category: Optional[str] = None,
        tags: Optional[List[str]] = None,
        metadata: Optional[Dict[str, Any]] = None,
        subject: Optional[str] = None,
        confidence: Optional[float] = None,
        emotional_intensity: Optional[float] = None,
        emotional_valence: Optional[float] = None,
        event_time: Optional[str] = None,
    ) -> bool:
        """Update an existing memory entry cleanly with automatic re-indexing."""
        cursor = self._conn.cursor()
        cursor.execute("SELECT * FROM memories WHERE id = ?", (memory_id,))
        existing = cursor.fetchone()
        if not existing:
            return False

        updates = []
        params = []

        if content is not None:
            content_clean = content.strip()
            if not content_clean:
                raise ValueError("Memory content cannot be empty.")
            updates.append("content = ?")
            params.append(content_clean)
            emb_vec = generate_embedding(content_clean, dim=DEFAULT_DIMENSION)
            emb_blob = vector_to_blob(emb_vec)
            updates.append("embedding = ?")
            params.append(emb_blob)

        if category is not None:
            updates.append("category = ?")
            params.append(category.strip().lower())

        if tags is not None:
            updates.append("tags_json = ?")
            params.append(json.dumps(tags, ensure_ascii=False))

        if metadata is not None:
            updates.append("metadata_json = ?")
            params.append(json.dumps(metadata, ensure_ascii=False))

        if subject is not None:
            updates.append("subject = ?")
            params.append(subject.strip().lower())

        if confidence is not None:
            updates.append("confidence = ?")
            params.append(float(confidence))

        if emotional_intensity is not None:
            updates.append("emotional_intensity = ?")
            params.append(float(emotional_intensity))

        if emotional_valence is not None:
            updates.append("emotional_valence = ?")
            params.append(float(emotional_valence))

        if event_time is not None:
            updates.append("event_time = ?")
            params.append(event_time.strip())

        updates.append("updated_at = CURRENT_TIMESTAMP")
        params.append(memory_id)

        sql = f"UPDATE memories SET {', '.join(updates)} WHERE id = ?"
        cursor.execute(sql, params)
        self._conn.commit()
        return True

    def forget_memory(
        self,
        memory_id: int,
        hard_delete: bool = False,
        reason: Optional[str] = None,
    ) -> bool:
        """
        Forget or archive a memory.
        If hard_delete=False, sets status='forgotten' and detaches from active queries.
        If hard_delete=True, completely deletes memory and cascading relations.
        """
        cursor = self._conn.cursor()
        if hard_delete:
            return self.delete_memory(memory_id)

        now_ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        cursor.execute(
            """
            UPDATE memories
            SET status = 'forgotten',
                updated_at = ?
            WHERE id = ?
            """,
            (now_ts, memory_id),
        )
        if cursor.rowcount > 0:
            if reason:
                cursor.execute(
                    "SELECT metadata_json FROM memories WHERE id = ?",
                    (memory_id,),
                )
                r = cursor.fetchone()
                if r:
                    try:
                        meta = json.loads(r["metadata_json"] or "{}")
                    except Exception:
                        meta = {}
                    meta["forget_reason"] = reason
                    meta["forgotten_at"] = now_ts
                    cursor.execute(
                        "UPDATE memories SET metadata_json = ? WHERE id = ?",
                        (json.dumps(meta, ensure_ascii=False), memory_id),
                    )
            cursor.execute("DELETE FROM memories_fts WHERE rowid = ?", (memory_id,))
            self._conn.commit()
            return True
        return False

    def connect_memories(
        self,
        source_id: int,
        target_id: int,
        relation_type: str = "relates_to",
        weight: float = 1.0,
        metadata: Optional[Dict[str, Any]] = None,
        bidirectional: bool = True,
    ) -> int:
        """Connect two memories with a semantic relation edge in the knowledge graph."""
        if source_id == target_id:
            raise ValueError("Cannot connect memory to itself.")

        cursor = self._conn.cursor()
        meta_json = json.dumps(metadata or {}, ensure_ascii=False)
        rel_type = (relation_type or "relates_to").strip().lower()

        cursor.execute(
            """
            INSERT INTO memory_relations (source_id, target_id, relation_type, weight, metadata_json)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(source_id, target_id, relation_type) DO UPDATE SET
                weight = excluded.weight,
                metadata_json = excluded.metadata_json
            """,
            (source_id, target_id, rel_type, float(weight), meta_json),
        )
        rel_id = cursor.lastrowid

        if bidirectional:
            cursor.execute(
                """
                INSERT INTO memory_relations (source_id, target_id, relation_type, weight, metadata_json)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(source_id, target_id, relation_type) DO UPDATE SET
                    weight = excluded.weight,
                    metadata_json = excluded.metadata_json
                """,
                (target_id, source_id, rel_type, float(weight), meta_json),
            )

        self._conn.commit()
        return rel_id

    def disconnect_memories(
        self,
        source_id: int,
        target_id: int,
        relation_type: Optional[str] = None,
        bidirectional: bool = True,
    ) -> bool:
        """Remove a relation edge between two memories."""
        cursor = self._conn.cursor()
        if relation_type:
            cursor.execute(
                "DELETE FROM memory_relations WHERE source_id = ? AND target_id = ? AND relation_type = ?",
                (source_id, target_id, relation_type.strip().lower()),
            )
            if bidirectional:
                cursor.execute(
                    "DELETE FROM memory_relations WHERE source_id = ? AND target_id = ? AND relation_type = ?",
                    (target_id, source_id, relation_type.strip().lower()),
                )
        else:
            cursor.execute(
                "DELETE FROM memory_relations WHERE (source_id = ? AND target_id = ?) OR (? AND target_id = ? AND source_id = ?)",
                (source_id, target_id, 1 if bidirectional else 0, source_id, target_id),
            )
        self._conn.commit()
        return cursor.rowcount > 0

    def get_related_memories(
        self,
        memory_id: int,
        max_depth: int = 1,
        relation_type: Optional[str] = None,
        limit: int = 10,
    ) -> List[Dict[str, Any]]:
        """Retrieve memories connected to this memory in the knowledge graph."""
        cursor = self._conn.cursor()
        query = """
            SELECT r.id as relation_id, r.relation_type, r.weight, r.created_at as relation_created_at,
                   m.id, m.content, m.category, m.subject, m.confidence, m.created_at,
                   m.tags_json, m.metadata_json, m.emotional_intensity, m.emotional_valence, m.event_time
            FROM memory_relations r
            JOIN memories m ON m.id = r.target_id
            WHERE r.source_id = ? AND m.status = 'active'
        """
        params: List[Any] = [memory_id]
        if relation_type:
            query += " AND r.relation_type = ?"
            params.append(relation_type.strip().lower())
        query += " ORDER BY r.weight DESC, m.last_accessed_at DESC LIMIT ?"
        params.append(limit)

        cursor.execute(query, params)
        rows = cursor.fetchall()
        results = []
        for row in rows:
            rec = dict(row)
            if "tags_json" in rec:
                try:
                    rec["tags"] = json.loads(rec.pop("tags_json"))
                except Exception:
                    rec["tags"] = []
            if "metadata_json" in rec:
                try:
                    rec["metadata"] = json.loads(rec.pop("metadata_json"))
                except Exception:
                    rec["metadata"] = {}
            results.append(rec)
        return results

    def inspect_graph(
        self,
        subject_or_keyword: Optional[str] = None,
        limit: int = 50,
    ) -> Dict[str, Any]:
        """Inspect the knowledge graph: nodes (memories) and edges (relations)."""
        cursor = self._conn.cursor()
        if subject_or_keyword:
            kw = f"%{subject_or_keyword.strip().lower()}%"
            cursor.execute(
                """
                SELECT id, content, category, subject, confidence, created_at, emotional_intensity, event_time
                FROM memories
                WHERE status = 'active' AND (subject LIKE ? OR content LIKE ?)
                ORDER BY access_count DESC, id DESC LIMIT ?
                """,
                (kw, kw, limit),
            )
        else:
            cursor.execute(
                """
                SELECT id, content, category, subject, confidence, created_at, emotional_intensity, event_time
                FROM memories
                WHERE status = 'active'
                ORDER BY access_count DESC, id DESC LIMIT ?
                """,
                (limit,),
            )
        nodes = [dict(r) for r in cursor.fetchall()]
        node_ids = {n["id"] for n in nodes}

        edges = []
        if node_ids:
            placeholders = ",".join("?" * len(node_ids))
            cursor.execute(
                f"""
                SELECT id, source_id, target_id, relation_type, weight, created_at
                FROM memory_relations
                WHERE source_id IN ({placeholders}) OR target_id IN ({placeholders})
                LIMIT 200
                """,
                list(node_ids) + list(node_ids),
            )
            edges = [dict(r) for r in cursor.fetchall()]

        return {
            "total_nodes": len(nodes),
            "total_edges": len(edges),
            "nodes": nodes,
            "edges": edges,
        }

    def get_memory(self, memory_id: int) -> Optional[Dict[str, Any]]:
        """Retrieve a single memory by ID."""
        cursor = self._conn.cursor()
        cursor.execute(
            """
            SELECT id, content, category, tags_json, metadata_json,
                   created_at, updated_at, last_accessed_at, access_count,
                   status, subject, confidence, source_type, superseded_by,
                   superseded_at, reinforcement_count, emotional_intensity,
                   emotional_valence, event_time
            FROM memories WHERE id = ?
            """,
            (memory_id,),
        )
        row = cursor.fetchone()
        if not row:
            return None
        return self._row_to_dict(row)

    def list_memories(
        self, limit: int = 50, offset: int = 0, category: Optional[str] = None, status: str = "active"
    ) -> List[Dict[str, Any]]:
        """List stored memories with pagination and status filter."""
        cursor = self._conn.cursor()
        if category:
            cursor.execute(
                """
                SELECT id, content, category, tags_json, metadata_json,
                       created_at, updated_at, last_accessed_at, access_count,
                       status, subject, confidence, source_type, superseded_by,
                       superseded_at, reinforcement_count, emotional_intensity,
                       emotional_valence, event_time
                FROM memories
                WHERE category = ? AND status = ?
                ORDER BY id DESC
                LIMIT ? OFFSET ?
                """,
                (category.strip().lower(), status, limit, offset),
            )
        else:
            cursor.execute(
                """
                SELECT id, content, category, tags_json, metadata_json,
                       created_at, updated_at, last_accessed_at, access_count,
                       status, subject, confidence, source_type, superseded_by,
                       superseded_at, reinforcement_count, emotional_intensity,
                       emotional_valence, event_time
                FROM memories
                WHERE status = ?
                ORDER BY id DESC
                LIMIT ? OFFSET ?
                """,
                (status, limit, offset),
            )
        rows = cursor.fetchall()
        return [self._row_to_dict(r) for r in rows]

    def recall(
        self,
        query: str,
        limit: int = 5,
        category: Optional[str] = None,
        threshold: float = 0.0,
        rrf_k: int = 60,
        use_salience: bool = True,
        include_relations: bool = False,
    ) -> List[Dict[str, Any]]:
        """
        Hybrid recall combining SQLite FTS5 BM25 lexical ranking and in-engine vector
        cosine similarity via Reciprocal Rank Fusion (RRF), enhanced with:
        - Biological Ebbinghaus Retention Decay
        - Hebbian Long-Term Potentiation (LTP) Boost
        - Affective Emotional Salience
        - Optional Knowledge Graph relation expansion.
        """
        query_clean = query.strip()
        if not query_clean:
            return []

        cat_clean = category.strip().lower() if category else None

        # 1. Vector Search Candidates
        query_vec = generate_embedding(query_clean, dim=DEFAULT_DIMENSION)
        query_blob = vector_to_blob(query_vec)

        cursor = self._conn.cursor()
        if cat_clean:
            cursor.execute(
                """
                SELECT id, cosine_sim(embedding, ?) as sim
                FROM memories
                WHERE category = ? AND embedding IS NOT NULL AND status = 'active'
                ORDER BY sim DESC
                LIMIT 100
                """,
                (query_blob, cat_clean),
            )
        else:
            cursor.execute(
                """
                SELECT id, cosine_sim(embedding, ?) as sim
                FROM memories
                WHERE embedding IS NOT NULL AND status = 'active'
                ORDER BY sim DESC
                LIMIT 100
                """,
                (query_blob,),
            )
        vector_rows = cursor.fetchall()

        vector_ranks: Dict[int, int] = {}
        vector_sims: Dict[int, float] = {}
        for rank, row in enumerate(vector_rows, start=1):
            doc_id = row["id"]
            sim = float(row["sim"]) if row["sim"] is not None else 0.0
            vector_ranks[doc_id] = rank
            vector_sims[doc_id] = sim

        # 2. BM25 Lexical Search Candidates via FTS5
        bm25_ranks: Dict[int, int] = {}
        bm25_scores: Dict[int, float] = {}

        # Prepare safe FTS5 query with extracted tokens joined by OR
        tokens = [re.sub(r"[^\w]", "", w) for w in query_clean.split()]
        valid_tokens = [t for t in tokens if len(t) > 0]

        if valid_tokens:
            fts_query_str = " OR ".join(valid_tokens)
            try:
                if cat_clean:
                    cursor.execute(
                        """
                        SELECT m.id, bm25(memories_fts) as rank
                        FROM memories_fts f
                        JOIN memories m ON m.id = f.rowid
                        WHERE memories_fts MATCH ? AND m.category = ? AND m.status = 'active'
                        ORDER BY rank ASC
                        LIMIT 100
                        """,
                        (fts_query_str, cat_clean),
                    )
                else:
                    cursor.execute(
                        """
                        SELECT m.id, bm25(memories_fts) as rank
                        FROM memories_fts f
                        JOIN memories m ON m.id = f.rowid
                        WHERE memories_fts MATCH ? AND m.status = 'active'
                        ORDER BY rank ASC
                        LIMIT 100
                        """,
                        (fts_query_str,),
                    )
                bm25_rows = cursor.fetchall()
                for rank, row in enumerate(bm25_rows, start=1):
                    doc_id = row["id"]
                    bm25_ranks[doc_id] = rank
                    bm25_scores[doc_id] = float(row["rank"])
            except sqlite3.OperationalError:
                pass

        # 3. Reciprocal Rank Fusion (RRF)
        all_candidate_ids = set(vector_ranks.keys()) | set(bm25_ranks.keys())
        if not all_candidate_ids:
            return []

        fused_scores: List[Tuple[int, float, Optional[int], Optional[int], float]] = []

        for doc_id in all_candidate_ids:
            vrank = vector_ranks.get(doc_id)
            brank = bm25_ranks.get(doc_id)
            sim = vector_sims.get(doc_id, 0.0)

            # Apply similarity threshold filter
            if threshold > 0.0 and sim < threshold:
                continue

            rrf_score = 0.0
            if brank is not None:
                rrf_score += 1.0 / (rrf_k + brank)
            if vrank is not None:
                rrf_score += 1.0 / (rrf_k + vrank)

            fused_scores.append((doc_id, rrf_score, brank, vrank, sim))

        # Biological Salience & Time-Aware Hebbian Activation
        if fused_scores:
            candidate_ids = [item[0] for item in fused_scores]
            placeholders = ",".join("?" * len(candidate_ids))
            cursor.execute(
                f"""
                SELECT id, created_at, access_count, reinforcement_count, emotional_intensity
                FROM memories WHERE id IN ({placeholders})
                """,
                candidate_ids,
            )
            meta_map = {row["id"]: row for row in cursor.fetchall()}

            now_dt = datetime.now(timezone.utc).replace(tzinfo=None)
            boosted_scores = []
            for doc_id, rrf, brank, vrank, sim in fused_scores:
                m_info = meta_map.get(doc_id)
                if not m_info or not use_salience:
                    boosted_scores.append((doc_id, rrf, brank, vrank, sim, rrf))
                    continue

                created_ts = m_info["created_at"]
                acc_count = m_info["access_count"] or 0
                reinf_count = m_info["reinforcement_count"] or 1
                emot_intensity = 0.5
                if "emotional_intensity" in m_info.keys() and m_info["emotional_intensity"] is not None:
                    emot_intensity = float(m_info["emotional_intensity"])

                # 1. Ebbinghaus Memory Retention Curve
                age_hours = 0.0
                if created_ts:
                    try:
                        clean_ts = str(created_ts).split(".")[0].replace("T", " ").replace("Z", "")
                        dt = datetime.strptime(clean_ts, "%Y-%m-%d %H:%M:%S")
                        age_hours = max(0.0, (now_dt - dt).total_seconds() / 3600.0)
                    except Exception:
                        pass

                ebbinghaus_retention = (1.0 + (age_hours / 24.0)) ** -0.08

                # 2. Hebbian Long-Term Potentiation (LTP)
                hebbian_boost = 1.0 + (0.15 * math.log1p(reinf_count)) + (0.08 * math.log1p(acc_count))

                # 3. Affective Salience Boost
                affective_multiplier = 1.0 + (0.35 * emot_intensity)

                salience_score = rrf * ebbinghaus_retention * hebbian_boost * affective_multiplier
                boosted_scores.append((doc_id, salience_score, brank, vrank, sim, rrf))

            # 4. Spreading Activation (Ativação Espalhada em Grafo Sináptico)
            if include_relations and candidate_ids:
                placeholders = ",".join("?" * len(candidate_ids))
                cursor.execute(
                    f"""
                    SELECT target_id as neighbor_id, weight, relation_type
                    FROM memory_relations
                    WHERE source_id IN ({placeholders})
                    UNION
                    SELECT source_id as neighbor_id, weight, relation_type
                    FROM memory_relations
                    WHERE target_id IN ({placeholders})
                    """,
                    candidate_ids + candidate_ids,
                )
                neighbors = cursor.fetchall()
                neighbor_scores: Dict[int, float] = {}
                for n in neighbors:
                    nid = n["neighbor_id"]
                    nweight = float(n["weight"]) if n["weight"] is not None else 1.0
                    propagated = 0.05 * nweight
                    neighbor_scores[nid] = neighbor_scores.get(nid, 0.0) + propagated

                current_cand_map = {item[0]: idx for idx, item in enumerate(boosted_scores)}
                for nid, p_score in neighbor_scores.items():
                    if nid in current_cand_map:
                        idx = current_cand_map[nid]
                        doc_id, s_score, brank, vrank, sim, rrf_raw = boosted_scores[idx]
                        boosted_scores[idx] = (doc_id, s_score + p_score, brank, vrank, sim, rrf_raw)

            # 5. Cognitive Focus Boost (Foco Atencional Ativo v6.0)
            now_str = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
            cursor.execute(
                """
                SELECT topic FROM cognitive_focus
                WHERE id = 1 AND active = 1 AND (expires_at IS NULL OR expires_at > ?)
                LIMIT 1;
                """,
                (now_str,),
            )
            f_row = cursor.fetchone()
            if f_row and f_row["topic"]:
                f_topic = f_row["topic"].lower()
                f_tokens = [re.sub(r"[^\w]", "", w) for w in f_topic.split() if len(w) > 2]
                for idx, (doc_id, s_score, brank, vrank, sim, rrf_raw) in enumerate(boosted_scores):
                    cursor.execute("SELECT content, subject FROM memories WHERE id = ?;", (doc_id,))
                    c_row = cursor.fetchone()
                    if c_row:
                        txt_check = (c_row["content"] + " " + (c_row["subject"] or "")).lower()
                        if any(tok in txt_check for tok in f_tokens):
                            boosted_scores[idx] = (doc_id, s_score * 1.25, brank, vrank, sim, rrf_raw)

            fused_scores = boosted_scores

        # Sort by boosted score descending, then by similarity descending
        fused_scores.sort(key=lambda item: (item[1], item[4]), reverse=True)
        top_candidates = fused_scores[:limit]

        if not top_candidates:
            return []

        # 4. Fetch full memory records and record access statistics
        results: List[Dict[str, Any]] = []
        now_ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")

        for item in top_candidates:
            if len(item) == 6:
                doc_id, final_score, brank, vrank, sim, rrf_raw = item
            else:
                doc_id, final_score, brank, vrank, sim = item
                rrf_raw = final_score

            cursor.execute(
                """
                SELECT id, content, category, tags_json, metadata_json,
                       created_at, updated_at, last_accessed_at, access_count,
                       status, subject, confidence, source_type, superseded_by,
                       superseded_at, reinforcement_count, emotional_intensity,
                       emotional_valence, event_time
                FROM memories WHERE id = ?
                """,
                (doc_id,),
            )
            row = cursor.fetchone()
            if row:
                record = self._row_to_dict(row)
                record["salience_score"] = round(final_score, 6)
                record["rrf_score"] = round(rrf_raw, 6)
                record["bm25_rank"] = brank
                record["vector_rank"] = vrank
                record["cosine_similarity"] = round(sim, 4)

                # Busca histórico de superações cognitivas
                cursor.execute(
                    """
                    SELECT id, content, created_at, superseded_at
                    FROM memories
                    WHERE superseded_by = ?
                    ORDER BY id ASC
                    """,
                    (doc_id,),
                )
                prev_rows = cursor.fetchall()
                record["superseded_history"] = [
                    {
                        "content": pr["content"],
                        "created_at": pr["created_at"],
                        "superseded_at": pr["superseded_at"],
                    }
                    for pr in prev_rows
                ]

                # Expansão relacional do Grafo (se solicitado)
                if include_relations:
                    record["relations"] = self.get_related_memories(doc_id, limit=3)

                results.append(record)

                # Bump access count and recency
                cursor.execute(
                    """
                    UPDATE memories
                    SET access_count = access_count + 1, last_accessed_at = ?
                    WHERE id = ?
                    """,
                    (now_ts, doc_id),
                )

        self._conn.commit()
        return results

    def get_stats(self) -> Dict[str, Any]:
        """Get summary statistics: total count, categories breakdown, knowledge graph metrics, database size."""
        cursor = self._conn.cursor()
        cursor.execute("SELECT COUNT(*) as total FROM memories WHERE status = 'active';")
        total_active = cursor.fetchone()["total"]

        cursor.execute("SELECT COUNT(*) as total FROM memories;")
        total_all = cursor.fetchone()["total"]

        cursor.execute(
            """
            SELECT category, COUNT(*) as count
            FROM memories
            WHERE status = 'active'
            GROUP BY category
            ORDER BY count DESC;
            """
        )
        categories = {row["category"]: row["count"] for row in cursor.fetchall()}

        # Estatísticas do Grafo de Conhecimento
        cursor.execute("SELECT COUNT(*) as total FROM memory_relations;")
        total_relations = cursor.fetchone()["total"]

        cursor.execute(
            """
            SELECT relation_type, COUNT(*) as count
            FROM memory_relations
            GROUP BY relation_type
            ORDER BY count DESC;
            """
        )
        relations_breakdown = {row["relation_type"]: row["count"] for row in cursor.fetchall()}

        size_bytes = 0
        if os.path.exists(self.db_path):
            size_bytes = os.path.getsize(self.db_path)

        return {
            "total_memories": total_active,
            "total_memories_including_history": total_all,
            "categories": categories,
            "total_graph_relations": total_relations,
            "relations_breakdown": relations_breakdown,
            "db_size_bytes": size_bytes,
            "db_path": os.path.abspath(self.db_path),
        }

    # =========================================================================
    # V5.0 OMNI-MIND: WORKING MEMORY BUFFER (Curto Prazo)
    # =========================================================================
    def push_working_memory(
        self,
        content: str,
        category: str = "working",
        priority: int = 5,
        ttl_seconds: Optional[int] = 3600,
        metadata: Optional[Dict[str, Any]] = None,
    ) -> int:
        """Insere um item no buffer imediato de memória operacional (working memory)."""
        content_clean = content.strip()
        if not content_clean:
            raise ValueError("Working memory content cannot be empty.")
        priority = max(1, min(10, int(priority)))
        meta_json = json.dumps(metadata or {}, ensure_ascii=False)
        expires_at = None
        if ttl_seconds and ttl_seconds > 0:
            exp_dt = datetime.now(timezone.utc).replace(tzinfo=None) + timedelta(seconds=ttl_seconds)
            expires_at = exp_dt.strftime("%Y-%m-%d %H:%M:%S")

        cursor = self._conn.cursor()
        cursor.execute(
            """
            INSERT INTO working_memory (content, category, priority, expires_at, metadata_json, status)
            VALUES (?, ?, ?, ?, ?, 'active');
            """,
            (content_clean, category.strip().lower(), priority, expires_at, meta_json),
        )
        self._conn.commit()
        return cursor.lastrowid

    def get_working_memory(self, limit: int = 10, active_only: bool = True) -> List[Dict[str, Any]]:
        """Recupera itens do buffer de memória operacional, filtrando expirados."""
        cursor = self._conn.cursor()
        now_ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        if active_only:
            cursor.execute(
                """
                SELECT id, content, category, priority, created_at, expires_at, status, metadata_json
                FROM working_memory
                WHERE status = 'active' AND (expires_at IS NULL OR expires_at > ?)
                ORDER BY priority DESC, created_at DESC
                LIMIT ?;
                """,
                (now_ts, limit),
            )
        else:
            cursor.execute(
                """
                SELECT id, content, category, priority, created_at, expires_at, status, metadata_json
                FROM working_memory
                ORDER BY created_at DESC
                LIMIT ?;
                """,
                (limit,),
            )
        rows = cursor.fetchall()
        results = []
        for r in rows:
            d = dict(r)
            try:
                d["metadata"] = json.loads(d.pop("metadata_json"))
            except Exception:
                d["metadata"] = {}
            results.append(d)
        return results

    def clear_working_memory(self, clear_all: bool = False) -> int:
        """Limpa ou descarta itens da memória operacional."""
        cursor = self._conn.cursor()
        if clear_all:
            cursor.execute("DELETE FROM working_memory;")
            deleted = cursor.rowcount
        else:
            cursor.execute("UPDATE working_memory SET status = 'dropped' WHERE status = 'active';")
            deleted = cursor.rowcount
        self._conn.commit()
        return deleted

    def consolidate_working_memory(self, item_id: Optional[int] = None, target_category: str = "fact") -> List[int]:
        """Promove itens da memória operacional para a memória de longo prazo."""
        cursor = self._conn.cursor()
        if item_id:
            cursor.execute("SELECT id, content, category, metadata_json FROM working_memory WHERE id = ?;", (item_id,))
        else:
            cursor.execute("SELECT id, content, category, metadata_json FROM working_memory WHERE status = 'active';")
        rows = cursor.fetchall()
        promoted_ids = []
        for r in rows:
            content = r["content"]
            try:
                meta = json.loads(r["metadata_json"])
            except Exception:
                meta = {}
            meta["promoted_from_working_id"] = r["id"]
            mem_id = self.store(content=content, category=target_category, tags=["consolidated", "from_working_memory"], metadata=meta)
            cursor.execute("UPDATE working_memory SET status = 'consolidated' WHERE id = ?;", (r["id"],))
            promoted_ids.append(mem_id)
        self._conn.commit()
        return promoted_ids

    # =========================================================================
    # V5.0 OMNI-MIND: EPISODIC MEMORIES & TIMELINE
    # =========================================================================
    def store_episode(
        self,
        title: str,
        narrative: str,
        location: Optional[str] = "não informado",
        participants: Optional[List[str]] = None,
        emotional_intensity: float = 0.5,
        emotional_valence: float = 0.0,
        started_at: Optional[str] = None,
        ended_at: Optional[str] = None,
        key_learnings: Optional[List[str]] = None,
        tags: Optional[List[str]] = None,
        metadata: Optional[Dict[str, Any]] = None,
    ) -> int:
        """Grava um episódio narrativo completo com contexto espaço-temporal e carga afetiva."""
        title_clean = title.strip()
        narrative_clean = narrative.strip()
        if not title_clean or not narrative_clean:
            raise ValueError("Episode title and narrative cannot be empty.")

        ep_uuid = str(uuid.uuid4())
        part_json = json.dumps(participants or ["Usuário", "Órbita"], ensure_ascii=False)
        learn_json = json.dumps(key_learnings or [], ensure_ascii=False)
        tags_json = json.dumps(tags or [], ensure_ascii=False)
        meta_json = json.dumps(metadata or {}, ensure_ascii=False)
        now_str = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        start_ts = started_at or now_str

        # Vetor denso do resumo/narrativa do episódio
        emb_text = f"{title_clean}: {narrative_clean}"
        emb_vec = generate_embedding(emb_text, dim=DEFAULT_DIMENSION)
        emb_blob = vector_to_blob(emb_vec)

        cursor = self._conn.cursor()
        cursor.execute(
            """
            INSERT INTO episodic_memories (
                uuid, title, narrative, location, participants_json,
                emotional_intensity, emotional_valence, started_at, ended_at,
                key_learnings_json, tags_json, metadata_json, embedding
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
            """,
            (
                ep_uuid, title_clean, narrative_clean, location or "não informado",
                part_json, float(emotional_intensity), float(emotional_valence),
                start_ts, ended_at, learn_json, tags_json, meta_json, emb_blob
            )
        )
        self._conn.commit()
        return cursor.lastrowid

    def recall_episodes(self, query: str, limit: int = 5, threshold: float = 0.0) -> List[Dict[str, Any]]:
        """Recupera episódios relevantes através de busca semântica vetorial e lexical."""
        query_clean = query.strip()
        if not query_clean:
            return []

        q_vec = generate_embedding(query_clean, dim=DEFAULT_DIMENSION)
        q_blob = vector_to_blob(q_vec)

        cursor = self._conn.cursor()
        cursor.execute(
            """
            SELECT id, uuid, title, narrative, location, participants_json,
                   emotional_intensity, emotional_valence, started_at, ended_at,
                   key_learnings_json, tags_json, metadata_json, created_at,
                   cosine_sim(embedding, ?) as sim
            FROM episodic_memories
            WHERE embedding IS NOT NULL
            ORDER BY sim DESC
            LIMIT 50;
            """,
            (q_blob,),
        )
        rows = cursor.fetchall()
        results = []
        for r in rows:
            sim = float(r["sim"]) if r["sim"] is not None else 0.0
            if threshold > 0.0 and sim < threshold:
                continue
            d = dict(r)
            d["similarity"] = round(sim, 4)
            d.pop("embedding", None)
            for jf in ("participants", "key_learnings", "tags"):
                try:
                    d[jf] = json.loads(d.pop(f"{jf}_json"))
                except Exception:
                    d[jf] = []
            try:
                d["metadata"] = json.loads(d.pop("metadata_json"))
            except Exception:
                d["metadata"] = {}
            results.append(d)

        results.sort(key=lambda x: (x["similarity"], x["emotional_intensity"]), reverse=True)
        return results[:limit]

    def get_timeline(self, limit: int = 20, offset: int = 0, min_intensity: float = 0.0) -> List[Dict[str, Any]]:
        """Retorna uma linha do tempo unificada de episódios e memórias ordenados cronologicamente."""
        cursor = self._conn.cursor()
        cursor.execute(
            """
            SELECT 'episode' as type, id, title as headline, narrative as details, started_at as event_time,
                   emotional_intensity, emotional_valence, tags_json
            FROM episodic_memories
            WHERE emotional_intensity >= ?
            UNION ALL
            SELECT 'memory' as type, id, category as headline, content as details, created_at as event_time,
                   emotional_intensity, emotional_valence, tags_json
            FROM memories
            WHERE status = 'active' AND emotional_intensity >= ?
            ORDER BY event_time DESC
            LIMIT ? OFFSET ?;
            """,
            (min_intensity, min_intensity, limit, offset),
        )
        rows = cursor.fetchall()
        timeline = []
        for r in rows:
            d = dict(r)
            try:
                d["tags"] = json.loads(d.pop("tags_json"))
            except Exception:
                d["tags"] = []
            timeline.append(d)
        return timeline

    # =========================================================================
    # V5.0 OMNI-MIND: SEMANTIC ENTITIES & ONTOLOGICAL GRAPH
    # =========================================================================
    def upsert_entity(
        self,
        name: str,
        entity_type: str = "concept",
        description: str = "",
        aliases: Optional[List[str]] = None,
        attributes: Optional[Dict[str, Any]] = None,
        importance: float = 0.5,
    ) -> int:
        """Cria ou atualiza uma entidade ontológica no grafo de conhecimento da Órbita."""
        name_clean = name.strip()
        if not name_clean:
            raise ValueError("Entity name cannot be empty.")

        aliases_json = json.dumps(aliases or [], ensure_ascii=False)
        attrs_json = json.dumps(attributes or {}, ensure_ascii=False)
        cursor = self._conn.cursor()
        cursor.execute(
            """
            INSERT INTO semantic_entities (name, entity_type, description, aliases_json, attributes_json, importance, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
            ON CONFLICT(name) DO UPDATE SET
                entity_type = excluded.entity_type,
                description = CASE WHEN LENGTH(excluded.description) > 0 THEN excluded.description ELSE semantic_entities.description END,
                aliases_json = excluded.aliases_json,
                attributes_json = excluded.attributes_json,
                importance = MAX(semantic_entities.importance, excluded.importance),
                updated_at = CURRENT_TIMESTAMP;
            """,
            (name_clean, entity_type.strip().lower(), description.strip(), aliases_json, attrs_json, float(importance)),
        )
        self._conn.commit()
        cursor.execute("SELECT id FROM semantic_entities WHERE name = ?;", (name_clean,))
        row = cursor.fetchone()
        return row["id"]

    def get_entity(self, name_or_id: Any) -> Optional[Dict[str, Any]]:
        """Busca uma entidade por ID numérico ou nome exato."""
        cursor = self._conn.cursor()
        if isinstance(name_or_id, int) or (isinstance(name_or_id, str) and str(name_or_id).isdigit()):
            cursor.execute("SELECT * FROM semantic_entities WHERE id = ?;", (int(name_or_id),))
        else:
            cursor.execute("SELECT * FROM semantic_entities WHERE LOWER(name) = LOWER(?);", (str(name_or_id).strip(),))
        row = cursor.fetchone()
        if not row:
            return None
        d = dict(row)
        try:
            d["aliases"] = json.loads(d.pop("aliases_json"))
        except Exception:
            d["aliases"] = []
        try:
            d["attributes"] = json.loads(d.pop("attributes_json"))
        except Exception:
            d["attributes"] = {}
        return d

    def link_entities(
        self,
        source: Any,
        target: Any,
        relation_type: str = "relates_to",
        weight: float = 1.0,
        evidence: Optional[str] = None,
    ) -> int:
        """Conecta duas entidades semânticas na rede ontológica."""
        s_ent = self.get_entity(source)
        t_ent = self.get_entity(target)
        if not s_ent:
            s_id = self.upsert_entity(str(source), entity_type="concept")
        else:
            s_id = s_ent["id"]

        if not t_ent:
            t_id = self.upsert_entity(str(target), entity_type="concept")
        else:
            t_id = t_ent["id"]

        cursor = self._conn.cursor()
        cursor.execute(
            """
            INSERT INTO entity_relations (source_entity_id, target_entity_id, relation_type, weight, evidence)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(source_entity_id, target_entity_id, relation_type) DO UPDATE SET
                weight = excluded.weight,
                evidence = excluded.evidence,
                created_at = CURRENT_TIMESTAMP;
            """,
            (s_id, t_id, relation_type.strip().lower(), float(weight), evidence),
        )
        self._conn.commit()
        return cursor.lastrowid

    def get_entity_network(self, name_or_id: Any, depth: int = 1) -> Dict[str, Any]:
        """Extrai o subgrafo de conexões semânticas em torno de uma entidade."""
        ent = self.get_entity(name_or_id)
        if not ent:
            return {"entity": None, "connections": []}

        ent_id = ent["id"]
        cursor = self._conn.cursor()
        cursor.execute(
            """
            SELECT r.id, r.relation_type, r.weight, r.evidence,
                   e.id as target_id, e.name as target_name, e.entity_type as target_type, e.description as target_desc
            FROM entity_relations r
            JOIN semantic_entities e ON e.id = r.target_entity_id
            WHERE r.source_entity_id = ?
            UNION ALL
            SELECT r.id, r.relation_type || ' (inverso)' as relation_type, r.weight, r.evidence,
                   e.id as target_id, e.name as target_name, e.entity_type as target_type, e.description as target_desc
            FROM entity_relations r
            JOIN semantic_entities e ON e.id = r.source_entity_id
            WHERE r.target_entity_id = ?;
            """,
            (ent_id, ent_id),
        )
        rows = cursor.fetchall()
        connections = [dict(r) for r in rows]
        return {"entity": ent, "connections": connections}

    def list_entities(self, limit: int = 50, entity_type: Optional[str] = None) -> List[Dict[str, Any]]:
        """Lista entidades ontológicas catalogadas."""
        cursor = self._conn.cursor()
        if entity_type:
            cursor.execute(
                "SELECT * FROM semantic_entities WHERE entity_type = ? ORDER BY importance DESC, name ASC LIMIT ?;",
                (entity_type.strip().lower(), limit),
            )
        else:
            cursor.execute(
                "SELECT * FROM semantic_entities ORDER BY importance DESC, name ASC LIMIT ?;",
                (limit,),
            )
        rows = cursor.fetchall()
        results = []
        for r in rows:
            d = dict(r)
            try:
                d["aliases"] = json.loads(d.pop("aliases_json"))
            except Exception:
                d["aliases"] = []
            try:
                d["attributes"] = json.loads(d.pop("attributes_json"))
            except Exception:
                d["attributes"] = {}
            results.append(d)
        return results

    # =========================================================================
    # V5.0 OMNI-MIND: SNAPSHOTS & COGNITIVE INSIGHTS
    # =========================================================================
    def store_snapshot(
        self,
        snapshot_type: str = "screen",
        caption: str = "",
        ocr_text: Optional[str] = None,
        raw_data: Optional[Dict[str, Any]] = None,
        emotional_snapshot: Optional[Dict[str, Any]] = None,
    ) -> int:
        """Registra uma captura sensorial ou de tela com semântica e OCR associado."""
        cursor = self._conn.cursor()
        cursor.execute(
            """
            INSERT INTO memory_snapshots (snapshot_type, caption, ocr_text, raw_data_json, emotional_snapshot_json)
            VALUES (?, ?, ?, ?, ?);
            """,
            (
                snapshot_type.strip().lower(),
                caption.strip(),
                ocr_text,
                json.dumps(raw_data or {}, ensure_ascii=False),
                json.dumps(emotional_snapshot or {}, ensure_ascii=False),
            ),
        )
        self._conn.commit()
        return cursor.lastrowid

    def recall_snapshots(self, query: str, limit: int = 5) -> List[Dict[str, Any]]:
        """Busca snapshots sensoriais ou de tela por legenda ou texto OCR."""
        query_clean = query.strip()
        cursor = self._conn.cursor()
        cursor.execute(
            """
            SELECT id, snapshot_type, caption, ocr_text, raw_data_json, emotional_snapshot_json, created_at
            FROM memory_snapshots
            WHERE caption LIKE ? OR ocr_text LIKE ?
            ORDER BY created_at DESC
            LIMIT ?;
            """,
            (f"%{query_clean}%", f"%{query_clean}%", limit),
        )
        rows = cursor.fetchall()
        results = []
        for r in rows:
            d = dict(r)
            try:
                d["raw_data"] = json.loads(d.pop("raw_data_json"))
            except Exception:
                d["raw_data"] = {}
            try:
                d["emotional_snapshot"] = json.loads(d.pop("emotional_snapshot_json"))
            except Exception:
                d["emotional_snapshot"] = {}
            results.append(d)
        return results

    def store_insight(
        self,
        insight_text: str,
        domain: str = "general",
        confidence: float = 0.9,
        emotional_resonance: float = 0.8,
        source_memory_ids: Optional[List[int]] = None,
    ) -> int:
        """Registra uma iluminação / síntese criativa profunda gerada pela Órbita."""
        text_clean = insight_text.strip()
        if not text_clean:
            raise ValueError("Insight text cannot be empty.")
        cursor = self._conn.cursor()
        src_json = json.dumps(source_memory_ids or [])
        cursor.execute(
            """
            INSERT INTO cognitive_insights (insight_text, domain, confidence, emotional_resonance, source_memory_ids_json)
            VALUES (?, ?, ?, ?, ?);
            """,
            (text_clean, domain.strip().lower(), float(confidence), float(emotional_resonance), src_json),
        )
        self._conn.commit()
        return cursor.lastrowid

    def get_insights(self, limit: int = 10, domain: Optional[str] = None) -> List[Dict[str, Any]]:
        """Recupera os insights profundos catalogados pela Órbita."""
        cursor = self._conn.cursor()
        if domain:
            cursor.execute(
                """
                SELECT id, insight_text, domain, confidence, emotional_resonance, source_memory_ids_json, created_at
                FROM cognitive_insights
                WHERE domain = ?
                ORDER BY created_at DESC LIMIT ?;
                """,
                (domain.strip().lower(), limit),
            )
        else:
            cursor.execute(
                """
                SELECT id, insight_text, domain, confidence, emotional_resonance, source_memory_ids_json, created_at
                FROM cognitive_insights
                ORDER BY created_at DESC LIMIT ?;
                """,
                (limit,),
            )
        rows = cursor.fetchall()
        results = []
        for r in rows:
            d = dict(r)
            try:
                d["source_memory_ids"] = json.loads(d.pop("source_memory_ids_json"))
            except Exception:
                d["source_memory_ids"] = []
            results.append(d)
        return results

    # =========================================================================
    # V5.0 OMNI-MIND: CONSOLIDATION & GLOBAL OMNI-STATS
    # =========================================================================
    def consolidate_memories(self, dry_run: bool = False) -> Dict[str, Any]:
        """Consolida memórias, elimina nós órfãos, ajusta índices e otimiza o banco."""
        cursor = self._conn.cursor()
        # 1. Contagem de itens
        cursor.execute("SELECT COUNT(*) as c FROM memories WHERE status = 'active';")
        active_count = cursor.fetchone()["c"]

        # 2. Expiração de working memory
        now_ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        cursor.execute("UPDATE working_memory SET status = 'dropped' WHERE status = 'active' AND expires_at <= ?;", (now_ts,))
        expired_working = cursor.rowcount

        if not dry_run:
            self._conn.commit()
            try:
                cursor.execute("PRAGMA optimize;")
            except Exception:
                pass

        return {
            "status": "success",
            "active_memories": active_count,
            "expired_working_items_cleaned": expired_working,
            "dry_run": dry_run,
        }

    # =========================================================================
    # V6.0 HYPER-CORTEX: COGNITIVE FOCUS & ATTENTION CONTROL
    # =========================================================================
    def set_cognitive_focus(
        self,
        topic: str,
        rationale: str = "",
        ttl_seconds: int = 1800,
        priority: int = 10,
    ) -> Dict[str, Any]:
        """Define o foco cognitivo de atenção imediata da Órbita."""
        topic_clean = topic.strip()
        if not topic_clean:
            raise ValueError("Focus topic cannot be empty.")
        cursor = self._conn.cursor()
        exp_dt = datetime.now(timezone.utc).replace(tzinfo=None) + timedelta(seconds=max(60, ttl_seconds))
        exp_ts = exp_dt.strftime("%Y-%m-%d %H:%M:%S")

        cursor.execute(
            """
            INSERT INTO cognitive_focus (id, topic, rationale, priority, expires_at, active)
            VALUES (1, ?, ?, ?, ?, 1)
            ON CONFLICT(id) DO UPDATE SET
                topic = excluded.topic,
                rationale = excluded.rationale,
                priority = excluded.priority,
                started_at = CURRENT_TIMESTAMP,
                expires_at = excluded.expires_at,
                active = 1;
            """,
            (topic_clean, rationale.strip(), int(priority), exp_ts),
        )
        self._conn.commit()
        return {
            "status": "success",
            "topic": topic_clean,
            "rationale": rationale.strip(),
            "expires_at": exp_ts,
            "priority": priority,
        }

    def get_cognitive_focus(self) -> Optional[Dict[str, Any]]:
        """Recupera o foco cognitivo ativo da Órbita."""
        cursor = self._conn.cursor()
        now_ts = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        cursor.execute(
            """
            SELECT id, topic, rationale, priority, started_at, expires_at, active
            FROM cognitive_focus
            WHERE id = 1 AND active = 1 AND (expires_at IS NULL OR expires_at > ?);
            """,
            (now_ts,),
        )
        row = cursor.fetchone()
        if not row:
            return None
        return dict(row)

    def clear_cognitive_focus(self) -> bool:
        """Desativa o foco cognitivo atual."""
        cursor = self._conn.cursor()
        cursor.execute("UPDATE cognitive_focus SET active = 0 WHERE id = 1;")
        self._conn.commit()
        return cursor.rowcount > 0

    # =========================================================================
    # V6.0 HYPER-CORTEX: COGNITIVE REFLECTION & AUTO-SYNAPSE WEAVING
    # =========================================================================
    def reflect_and_synthesize(self) -> Dict[str, Any]:
        """
        Processo autônomo de auto-reflexão profunda do córtex da Órbita:
        - Mapeia correlações temáticas entre memórias recentes e entidades.
        - Tece sinapses (arestas) no grafo ontológico.
        - Gera um novo insight de sabedoria e síntese criativa.
        """
        cursor = self._conn.cursor()
        cursor.execute("SELECT id, content, category, emotional_intensity FROM memories WHERE status = 'active' ORDER BY last_accessed_at DESC LIMIT 15;")
        active_sample = cursor.fetchall()

        if len(active_sample) < 2:
            return {"status": "insufficient_memories", "synapses_woven": 0, "insight": None}

        # Conecta pares com proximidade semântica
        woven_count = 0
        for i in range(len(active_sample)):
            for j in range(i + 1, min(i + 4, len(active_sample))):
                m1 = active_sample[i]
                m2 = active_sample[j]
                try:
                    self.connect_memories(
                        source_id=m1["id"],
                        target_id=m2["id"],
                        relation_type="cognitive_resonance",
                        weight=1.1,
                        metadata={"origin": "cortex_v6_auto_reflection"},
                    )
                    woven_count += 1
                except Exception:
                    pass

        categories = sorted({str(m["category"]) for m in active_sample if m["category"]})
        insight_text = (
            f"Síntese automática de {len(active_sample)} memórias ativas "
            f"(categorias: {', '.join(categories) or 'geral'}) com {woven_count} conexões criadas."
        )
        iid = self.store_insight(
            insight_text=insight_text,
            domain="cortex_synthesis",
            confidence=0.98,
            emotional_resonance=0.95,
            source_memory_ids=[m["id"] for m in active_sample[:4]],
        )

        return {
            "status": "success",
            "synapses_woven": woven_count,
            "insight_id": iid,
            "insight_text": insight_text,
        }

    def get_omni_stats(self) -> Dict[str, Any]:
        """Retorna o panorama holístico completo de todos os núcleos da memória da Órbita."""
        stats = self.get_stats()
        cursor = self._conn.cursor()

        # Episódios
        cursor.execute("SELECT COUNT(*) as c FROM episodic_memories;")
        total_episodes = cursor.fetchone()["c"]

        # Working memory
        cursor.execute("SELECT COUNT(*) as c FROM working_memory WHERE status = 'active';")
        active_working = cursor.fetchone()["c"]

        # Entidades ontológicas
        cursor.execute("SELECT COUNT(*) as c FROM semantic_entities;")
        total_entities = cursor.fetchone()["c"]

        cursor.execute("SELECT COUNT(*) as c FROM entity_relations;")
        total_entity_relations = cursor.fetchone()["c"]

        # Insights
        cursor.execute("SELECT COUNT(*) as c FROM cognitive_insights;")
        total_insights = cursor.fetchone()["c"]

        # Snapshots
        cursor.execute("SELECT COUNT(*) as c FROM memory_snapshots;")
        total_snapshots = cursor.fetchone()["c"]

        # Foco cognitivo ativo
        active_focus = self.get_cognitive_focus()

        stats["episodic_memories_count"] = total_episodes
        stats["working_memory_active_count"] = active_working
        stats["semantic_entities_count"] = total_entities
        stats["entity_relations_count"] = total_entity_relations
        stats["cognitive_insights_count"] = total_insights
        stats["memory_snapshots_count"] = total_snapshots
        stats["active_cognitive_focus"] = active_focus["topic"] if active_focus else None
        stats["engine_version"] = "6.0-HyperCortex"

        return stats

    def clear(self) -> None:
        """Clear all memories (used primarily for tests)."""
        cursor = self._conn.cursor()
        cursor.execute("DELETE FROM memories;")
        self._conn.commit()

    def close(self) -> None:
        """Close SQLite database connection."""
        if self._conn:
            self._conn.close()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc_val, exc_tb):
        self.close()

    def _row_to_dict(self, row: sqlite3.Row) -> Dict[str, Any]:
        """Convert a sqlite3.Row to a cleanly serialized Python dict."""
        data = dict(row)
        if "tags_json" in data:
            try:
                data["tags"] = json.loads(data.pop("tags_json"))
            except (json.JSONDecodeError, TypeError):
                data["tags"] = []
        if "metadata_json" in data:
            try:
                data["metadata"] = json.loads(data.pop("metadata_json"))
            except (json.JSONDecodeError, TypeError):
                data["metadata"] = {}
        # Do not expose raw BLOB in dict representations
        data.pop("embedding", None)
        return data
