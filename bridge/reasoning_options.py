"""Read per-model reasoning controls from provider metadata."""

import re


def levels_from(value):
    if isinstance(value, dict):
        value = value.get("enum") or value.get("values") or value.get("levels")
    if not isinstance(value, (tuple, list)):
        return []
    levels = []
    for item in value:
        if isinstance(item, dict):
            item = next((item.get(key) for key in ("effort", "level", "value", "id", "thinkingLevel", "thinkingSuffix")
                         if item.get(key) is not None), None)
        if isinstance(item, str):
            value = item.strip().lower()
            if value not in {"auto", "automatic", "default"} and re.fullmatch(r"[a-z][a-z0-9_-]{0,23}", value):
                levels.append(value)
    return list(dict.fromkeys(levels))


def reasoning_metadata(model):
    explicit = ("supported_reasoning_levels", "reasoning_levels", "reasoning_efforts",
                "supported_reasoning_efforts", "thinking_levels", "supported_thinking_levels")
    params = model.get("supported_parameters")
    supported = params if isinstance(params, (list, dict)) else ()
    reasoning = model.get("reasoning")
    schema = model.get("parameters")
    schema = schema.get("properties", schema) if isinstance(schema, dict) else {}
    reasoning_schema = schema.get("reasoning")
    reasoning_schema = reasoning_schema.get("properties", reasoning_schema) if isinstance(reasoning_schema, dict) else {}
    effort_schema = next((item.get("reasoning_effort") for item in (schema, params)
                          if isinstance(item, dict) and "reasoning_effort" in item), None)
    levels = next((levels for field in explicit if (levels := levels_from(model.get(field)))), [])
    if not levels:
        sources = [effort_schema, reasoning_schema.get("effort")]
        if isinstance(reasoning, dict):
            sources.extend([reasoning.get("supported_efforts"), reasoning.get("effort"), reasoning])
        levels = next((levels for source in sources if (levels := levels_from(source))), [])
    result = {}
    if reasoning is True or isinstance(reasoning, dict) or levels or {"reasoning", "reasoning_effort"}.intersection(supported):
        result["reasoning"] = True
    elif reasoning is False:
        result["reasoning"] = False
    if levels:
        result["thinking_levels"] = levels
        if (model.get("reasoning_parameter") == "reasoning"
                or ("reasoning_effort" not in supported and effort_schema is None
                    and ("reasoning" in supported or "effort" in reasoning_schema))):
            result["reasoning_parameter"] = "reasoning"
    return result
