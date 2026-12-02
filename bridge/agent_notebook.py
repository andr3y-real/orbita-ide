"""Prepare NotebookEdit through the existing versioned text checkpoint flow."""

import copy
import json
import re
import uuid

from agent_checkpoints import version


def notebook_edit_plan(checkpoints, scope, args):
    name, expected = args.get("notebook_path"), args.get("version")
    if not isinstance(name, str) or not name.endswith(".ipynb"):
        raise ValueError("NotebookEdit requires an existing .ipynb path.")
    if not isinstance(expected, str) or not expected:
        raise ValueError("Read the notebook first and provide its version.")
    _, path = checkpoints.path(scope, name)
    original = checkpoints.read(path)["text"]
    if original is None or version(original) != expected:
        raise ValueError("Notebook is missing or changed since it was opened. Read again.")
    updated = edit_notebook(original, args)
    plan = checkpoints.edit_plan(scope, [{
        "path": name, "version": expected, "text": updated,
    }])
    if isinstance(plan, dict):
        plan["notebook_summary"] = {"path": name, **notebook_cell_summary(original, updated, args)}
    return plan


def notebook_cell_summary(original, updated, args):
    try:
        old_cells = json.loads(original).get("cells", [])
        new_cells = json.loads(updated).get("cells", [])
    except Exception:
        return {}
    mode = args.get("edit_mode", "replace")
    cell_id = args.get("cell_id")
    def _src(cell):
        s = cell.get("source", "")
        return "".join(s) if isinstance(s, list) else str(s)
    before = next((c for c in old_cells if c.get("id") == cell_id), None) if cell_id else None
    after = next((c for c in new_cells if c.get("id") == cell_id), None) if cell_id else None
    if mode == "insert":
        index = old_cells.index(before) + 1 if before is not None else 0
        before, after = None, new_cells[index]
    return {
        "edit_mode": mode,
        "cell_id": (after or before or {}).get("id") or cell_id,
        "cell_type": (after or before or {}).get("cell_type") or args.get("cell_type"),
        "total_cells_before": len(old_cells),
        "total_cells_after": len(new_cells),
        "before_source": _src(before) if before else "",
        "after_source": _src(after) if after else "",
    }


def _json_object(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate JSON keys in notebook.")
    return result


def edit_notebook(original, args):
    mode = args.get("edit_mode", "replace")
    cell_id, source, kind = (args.get(key) for key in ("cell_id", "new_source", "cell_type"))
    if mode not in ("replace", "insert", "delete"):
        raise ValueError("Unknown notebook edit mode.")
    if mode != "delete" and not isinstance(source, str):
        raise ValueError("Provide new_source as text.")
    if mode == "insert" and kind not in ("code", "markdown"):
        raise ValueError("Insert requires cell_type code or markdown.")
    if cell_id is not None and (not isinstance(cell_id, str) or not cell_id):
        raise ValueError("Provide a non-empty cell_id.")
    if mode != "insert" and cell_id is None:
        raise ValueError("Replace and delete require a cell_id.")

    notebook = json.loads(original, object_pairs_hook=_json_object)
    if (not isinstance(notebook, dict) or type(notebook.get("nbformat")) is not int
            or notebook["nbformat"] != 4 or type(notebook.get("nbformat_minor")) is not int
            or notebook["nbformat_minor"] < 0 or not isinstance(notebook.get("metadata"), dict)
            or not isinstance(notebook.get("cells"), list)):
        raise ValueError("Expected a Jupyter notebook in nbformat 4.")
    cells = notebook["cells"]
    positions = {}
    for index, cell in enumerate(cells):
        if not isinstance(cell, dict) or not isinstance(cell.get("cell_type"), str):
            raise ValueError("Invalid notebook cell.")
        if "id" in cell:
            identifier = cell["id"]
            if (not isinstance(identifier, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", identifier)
                    or identifier in positions):
                raise ValueError("Invalid or duplicate notebook cell ID.")
            positions[identifier] = index
    if cell_id is not None and cell_id not in positions:
        raise ValueError("Notebook cell ID not found.")
    index = positions.get(cell_id, -1)

    if mode == "insert":
        cell = {"cell_type": kind, "metadata": {}, "source": source.splitlines(keepends=True)}
        if notebook["nbformat_minor"] >= 5:
            identifier = uuid.uuid4().hex
            while identifier in positions:
                identifier = uuid.uuid4().hex
            cell["id"] = identifier
        if kind == "code":
            cell.update(outputs=[], execution_count=None)
        cells.insert(index + 1, cell)
    elif mode == "delete":
        del cells[index]
    else:
        cell = cells[index]
        before = copy.copy(cell)
        if kind is not None and kind != cell["cell_type"]:
            raise ValueError("Replace changes source, not cell_type.")
        old_source = cell.get("source")
        if isinstance(old_source, list) and all(isinstance(line, str) for line in old_source):
            if "".join(old_source) != source:
                cell["source"] = source.splitlines(keepends=True)
        elif isinstance(old_source, str):
            cell["source"] = source
        else:
            raise ValueError("Invalid notebook cell source.")
        if cell["cell_type"] == "code":
            cell.update(outputs=[], execution_count=None)
        if cell == before:
            return original

    indent_match = re.search(r"\n([ \t]+)\"", original)
    indent = indent_match[1] if indent_match else (1 if "\n" in original.strip() else None)
    rendered = json.dumps(notebook, ensure_ascii=False, allow_nan=False, indent=indent)
    if "\r\n" in original:
        rendered = rendered.replace("\n", "\r\n")
    return rendered + original[len(original.rstrip()):]
