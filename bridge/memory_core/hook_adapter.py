#!/usr/bin/env python3
"""
Lifecycle Hook Adapter for Órbita IDE Long-Term Memory.
Inclui sistema de âncora temporal, carimbos de data/hora relativos e absolutos,
e eliminação total de confusões cronológicas.
"""

import json
import os
import re
import sys
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional

_script_dir = os.path.dirname(os.path.abspath(__file__))
_parent_dir = os.path.dirname(_script_dir)
if _parent_dir not in sys.path:
    sys.path.insert(0, _parent_dir)
if _script_dir not in sys.path:
    sys.path.insert(0, _script_dir)

try:
    from .engine import OrbitaMemoryEngine
except ImportError:
    from engine import OrbitaMemoryEngine


DIAS_SEMANA = {
    0: "Segunda-feira", 1: "Terça-feira", 2: "Quarta-feira", 3: "Quinta-feira",
    4: "Sexta-feira", 5: "Sábado", 6: "Domingo"
}

MESES = {
    1: "Janeiro", 2: "Fevereiro", 3: "Março", 4: "Abril", 5: "Maio", 6: "Junho",
    7: "Julho", 8: "Agosto", 9: "Setembro", 10: "Outubro", 11: "Novembro", 12: "Dezembro"
}


def clean_user_text(raw_text: str) -> str:
    """Limpa tags internas como <USER_REQUEST>, <ADDITIONAL_METADATA>, etc."""
    if not raw_text:
        return ""
    match = re.search(r'<USER_REQUEST>\s*(.*?)\s*</USER_REQUEST>', raw_text, re.DOTALL | re.IGNORECASE)
    if match:
        raw_text = match.group(1)
    raw_text = re.sub(r'<[^>]+>', ' ', raw_text)
    lines = []
    for line in raw_text.splitlines():
        line_s = line.strip()
        if not line_s:
            continue
        if line_s.startswith(('Antigravity CLI', 'Gemini ', '────')):
            continue
        lines.append(line_s)
    return " ".join(lines).strip()


def extract_query_text(payload: Dict[str, Any]) -> str:
    """Extrai com 100% de precisão a mensagem que o usuário acabou de digitar."""
    for field in ("lastUserInput", "userPrompt", "prompt", "query", "user_prompt", "last_message"):
        val = payload.get(field)
        if val and isinstance(val, str) and val.strip():
            return clean_user_text(val)

    candidate_paths = []
    if payload.get("transcriptPath"):
        candidate_paths.append(payload["transcriptPath"])
    if payload.get("transcriptPath") and "transcript_full.jsonl" in payload["transcriptPath"]:
        candidate_paths.append(payload["transcriptPath"].replace("transcript_full.jsonl", "transcript.jsonl"))


    for t_path in candidate_paths:
        if os.path.exists(t_path):
            try:
                with open(t_path, "r", encoding="utf-8") as f:
                    lines = [l.strip() for l in f if l.strip()]
                for line in reversed(lines):
                    try:
                        entry = json.loads(line)
                        entry_type = str(entry.get("type", "")).upper()
                        entry_source = str(entry.get("source", "")).upper()
                        
                        if entry_type in ("USER_INPUT", "USER") or entry_source == "USER_EXPLICIT":
                            content = entry.get("content", "")
                            if content:
                                if str(content).startswith("The following is a <SYSTEM_MESSAGE>"):
                                    continue
                                cleaned = clean_user_text(str(content))
                                if cleaned:
                                    return cleaned
                    except json.JSONDecodeError:
                        continue
            except Exception:
                pass

    return ""


def format_relative_time(created_at_str: str, now_utc: datetime) -> str:
    """Calcula a estampa temporal humana relativa e absoluta."""
    if not created_at_str:
        return "data n/d"
    
    dt = None
    clean_ts = created_at_str.split(".")[0].replace("T", " ").replace("Z", "")
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
        try:
            dt = datetime.strptime(clean_ts, fmt)
            break
        except ValueError:
            pass
            
    if not dt:
        return str(created_at_str)

    delta = (now_utc.replace(tzinfo=None) - dt).total_seconds()
    abs_date = dt.strftime("%d/%m/%Y %H:%M")
    
    if delta < 0:
        return f"{abs_date} • agora mesmo"
    elif delta < 60:
        return f"{abs_date} • há {int(delta)}s"
    elif delta < 3600:
        mins = int(delta // 60)
        return f"{abs_date} • há {mins} min"
    elif delta < 86400:
        hours = int(delta // 3600)
        return f"{abs_date} • há {hours}h"
    elif delta < 172800:
        return f"{abs_date} • ontem"
    else:
        days = int(delta // 86400)
        return f"{abs_date} • há {days} dias"


def format_memory_injection(
    recalled_memories: List[Dict[str, Any]],
    background_memories: List[Dict[str, Any]] = None,
    dream: Optional[Dict[str, Any]] = None,
    emotional_state: Optional[Dict[str, Any]] = None,
    emotional_engine: Optional[Any] = None,
) -> str:
    """Formata as memórias com âncora cronológica precisa, biologia sintética e sonhos noturnos."""
    sections = []
    
    now_utc = datetime.now(timezone.utc)
    now_brt = now_utc - timedelta(hours=3)
    
    dia_nome = DIAS_SEMANA.get(now_brt.weekday(), "Hoje")
    mes_nome = MESES.get(now_brt.month, "")
    
    data_br_str = f"{dia_nome}, {now_brt.day} de {mes_nome} de {now_brt.year} às {now_brt.strftime('%H:%M:%S')} (Horário de Brasília) | {now_utc.strftime('%H:%M:%S')} UTC"
    
    temporal_anchor = [
        "### [ÂNCORA TEMPORAL DO PRESENTE]",
        f"- ⏰ Momento Atual do Sistema: **{data_br_str}**"
    ]
    sections.append("\n".join(temporal_anchor))

    
    if recalled_memories:
        lines = ["### [MEMÓRIAS ESPECÍFICAS ATIVADAS PELO ASSUNTO]"]
        seen_ids = set()
        for m in recalled_memories:
            m_id = m.get("id") or m.get("uuid")
            if m_id in seen_ids:
                continue
            seen_ids.add(m_id)
            cat = str(m.get("category", "info")).upper()
            content = str(m.get("content", "")).strip()
            created_at = m.get("created_at", "")
            time_tag = format_relative_time(created_at, now_utc)
            
            conf = int(float(m.get("confidence", 1.0)) * 100)
            conf_str = f" [Confiança: {conf}%]" if conf < 100 else ""
            line = f"- [{cat}] 🕒 ({time_tag}){conf_str}: {content}"
            
            # Se substituiu preferências anteriores, exibe a evolução histórica explícita
            history = m.get("superseded_history", [])
            if history:
                prev_texts = [f"'{h.get('content', '').strip()}'" for h in history if h.get('content')]
                if prev_texts:
                    line += f" ➔ [Evolução Histórica: Substituiu preferência anterior: {'; '.join(prev_texts)}]"
            lines.append(line)
        sections.append("\n".join(lines))

    if background_memories:
        lines = ["### [PREFERÊNCIAS & CONTEXTO PERMANENTE - ÓRBITA]"]
        for m in background_memories:
            cat = str(m.get("category", "preference")).upper()
            content = str(m.get("content", "")).strip()
            created_at = m.get("created_at", "")
            time_tag = format_relative_time(created_at, now_utc)
            lines.append(f"- [{cat}] 🕒 ({time_tag}): {content}")
        sections.append("\n".join(lines))

    return "\n\n".join(sections)


def run_hook() -> None:
    db_path = os.environ.get("ORBITA_MEMORY_DB", os.path.expanduser("~/.local/share/orbita-ide/state/orbita-memory/personal.sqlite"))

    raw_input = ""
    try:
        raw_input = sys.stdin.read().strip()
    except Exception:
        raw_input = ""

    payload: Dict[str, Any] = {}
    if raw_input:
        try:
            payload = json.loads(raw_input)
        except json.JSONDecodeError:
            payload = {"query": raw_input}

    query = extract_query_text(payload)

    recalled_memories: List[Dict[str, Any]] = []
    background_memories: List[Dict[str, Any]] = []

    try:
        engine = OrbitaMemoryEngine(db_path)
        
        # 1. Se identificou o que o usuário falou, busca memórias relevantes com time-awareness
        if query:
            recalled_memories = engine.recall(query=query, limit=5, threshold=0.0)


        # 2. Traz 2 preferências essenciais
        background_memories = engine.list_memories(limit=2, category="preference")

        
    except Exception as err:
        sys.stderr.write(f"[orbita-memory-hook] Retrieval error: {err}\n")
        recalled_memories = []
        background_memories = []

    if recalled_memories or background_memories:
        ephemeral = format_memory_injection(
            recalled_memories,
            background_memories,
        )
        output = {
            "injectSteps": [
                {
                    "ephemeralMessage": ephemeral,
                }
            ]
        }
    else:
        output = {"injectSteps": []}

    sys.stdout.write(json.dumps(output, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def main():
    try:
        run_hook()
    except Exception as err:
        sys.stderr.write(f"[orbita-memory-hook] Fatal hook error: {err}\n")
        sys.stdout.write(json.dumps({"injectSteps": []}) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
