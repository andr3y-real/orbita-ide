"""Semantic post-turn memory extractor powered by Gemini Flash (with safe offline fallback)."""

import json
import logging
import re
from typing import Any, Dict, List, Optional

LOG = logging.getLogger(__name__)

EXTRACTOR_INSTRUCTIONS = """Você é o módulo de consolidação de memória da Órbita IDE.
Analise a troca recente entre o usuário e o assistente e extraia APENAS informações duráveis, reais e úteis para lembrar no futuro.

Regras estritas:
1. Retorne SOMENTE um objeto JSON válido, sem markdown, sem explicações fora do JSON.
2. Extraia fatos, preferências, decisões técnicas, regras, gostos implícitos, pessoas, projetos ou correções.
3. IGNORE saudações vazias, perguntas genéricas, hipóteses não confirmadas ou papo descartável.
4. Se uma informação nova ATUALIZA, CORRIGE ou SUBSTITUI uma das memórias existentes listadas, preencha "supersedes_id" com o ID numérico da memória antiga.
5. Se a informação já estiver claramente coberta pelas memórias existentes sem novidade, NÃO duplique.
6. Se não houver nada relevante para guardar, retorne listas vazias.

Formato JSON esperado:
{
  "memories": [
    {
      "content": "fato claro e conciso",
      "category": "preference|fact|rule|decision|tech|identity|relationship|project",
      "subject": "tópico ou entidade principal",
      "tags": ["tag1", "tag2"],
      "emotional_intensity": 0.5,
      "confidence": 0.95,
      "supersedes_id": null
    }
  ],
  "episodes": [
    {
      "title": "título curto de um marco/evento real",
      "narrative": "resumo narrativo do que aconteceu",
      "emotional_intensity": 0.7,
      "emotional_valence": 0.5,
      "key_learnings": ["aprendizado"]
    }
  ],
  "entities": [
    {
      "name": "Nome da Entidade",
      "entity_type": "person|work|pet|concept|place|project",
      "description": "descrição curta",
      "link_to": null,
      "relation_type": "relates_to"
    }
  ],
  "focus": null
}

Campos opcionais:
- "focus": {"topic": "assunto focal", "rationale": "motivo"} apenas se o usuário definiu uma missão/foco claro.
"""


def pick_flash_model(provider: Any, selected: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
    """Select the fastest available Gemini Flash model from the active account catalog."""
    if not selected or not isinstance(selected, dict):
        return None
    account_id = selected.get("account_id")
    if not account_id or not hasattr(provider, "accounts"):
        return dict(selected)
    try:
        row = provider.accounts.get(account_id)
        raw_models = row["models"] if "models" in row.keys() else None
    except Exception:
        return dict(selected)

    candidates: List[str] = []
    if isinstance(raw_models, str) and raw_models:
        try:
            parsed = json.loads(raw_models)
            if isinstance(parsed, list):
                for item in parsed:
                    mid = item.get("id") if isinstance(item, dict) else None
                    if not isinstance(mid, str):
                        continue
                    low = mid.lower()
                    if "flash" in low and not any(bad in low for bad in ("image", "tts", "embedding", "audio")):
                        candidates.append(mid)
        except ValueError:
            pass

    chosen = selected.get("model")
    if candidates:
        # Prefer newer Flash models (e.g. gemini-3-flash, gemini-2.5-flash) over lite/older ones.
        def rank(mid: str) -> tuple:
            low = mid.lower()
            is_lite = "lite" in low
            ver = 3 if "gemini-3" in low else (2.5 if "2.5" in low else (2 if "gemini-2" in low else 1))
            return (0 if not is_lite else 1, -ver, len(mid))

        candidates.sort(key=rank)
        chosen = candidates[0]

    if not chosen:
        return None
    flash_sel = {"account_id": account_id, "model": chosen}
    if "project" in selected:
        flash_sel["project"] = selected["project"]
    return flash_sel


def _parse_json_payload(raw_text: str) -> Optional[Dict[str, Any]]:
    if not raw_text or not isinstance(raw_text, str):
        return None
    cleaned = raw_text.strip()
    fence = re.search(r"```(?:json)?\s*(\{.*\})\s*```", cleaned, re.DOTALL)
    if fence:
        cleaned = fence.group(1)
    else:
        start = cleaned.find("{")
        end = cleaned.rfind("}")
        if start != -1 and end > start:
            cleaned = cleaned[start:end + 1]
    try:
        data = json.loads(cleaned)
        return data if isinstance(data, dict) else None
    except ValueError:
        return None


def extract_with_gemini(
    provider: Any,
    selected: Optional[Dict[str, Any]],
    user_text: str,
    assistant_text: str = "",
    existing_memories: Optional[List[Dict[str, Any]]] = None,
    *,
    io_timeout: float = 25.0,
) -> Optional[Dict[str, Any]]:
    """Run a lightweight Gemini Flash turn to extract structured memories, episodes, and entities."""
    if not provider or not hasattr(provider, "turn_selected"):
        return None
    flash_sel = pick_flash_model(provider, selected)
    if not flash_sel:
        return None

    existing_lines = []
    for mem in (existing_memories or [])[:10]:
        mid = mem.get("id")
        cat = mem.get("category", "general")
        content = str(mem.get("content", ""))[:240]
        if mid is not None and content:
            existing_lines.append(f"- [id={mid} | {cat}] {content}")

    prompt_parts = [
        "### Memórias existentes relevantes:",
        "\n".join(existing_lines) if existing_lines else "(nenhuma)",
        "",
        "### Mensagem do usuário:",
        user_text[:4000],
    ]
    if assistant_text:
        prompt_parts.extend(["", "### Resposta do assistente:", assistant_text[:2500]])

    history = [{"role": "user", "content": "\n".join(prompt_parts)}]
    try:
        output = provider.turn_selected(
            flash_sel,
            history,
            [],
            EXTRACTOR_INSTRUCTIONS,
            lambda _delta: None,
            lambda: False,
            io_timeout=io_timeout,
        )
    except Exception as exc:
        LOG.debug("Extrator Gemini Flash indisponível neste turno: %s", exc)
        return None

    text = "".join(
        part.get("text", "")
        for item in (output or [])
        if item.get("type") == "message"
        for part in item.get("content", [])
        if part.get("type") == "output_text"
    )
    return _parse_json_payload(text)
