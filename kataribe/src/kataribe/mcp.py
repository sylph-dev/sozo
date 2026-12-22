"""Newline-delimited stdio JSON-RPC 2.0 MCP server modeled on Sylph's MCP transport."""

from __future__ import annotations

import json
import sys
from dataclasses import dataclass
from typing import Any, Callable, TextIO

from . import MCP_PROTOCOL_VERSION, __version__
from .pipeline import KataribePipeline

SERVER_NAME = "kataribe-mcp"
ERROR_TOOL = -32000


@dataclass(frozen=True)
class ToolSpec:
    name: str
    alias: str
    description: str
    input_schema: dict[str, Any]
    handler_attr: str


TOOL_SPECS: tuple[ToolSpec, ...] = (
    ToolSpec(
        name="lore.query",
        alias="kataribe_lore_query",
        description=(
            "Search the local canon DB (FTS5 dialogue lines, dual-layer canon_jp/surface_us "
            "facts, entities, and aliases), optionally scoped to <= beat_id, entity_id, or map_id."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "q": {"type": "string", "description": "Search query text."},
                "beat_id": {"type": "string", "description": "Optional upper-bound story beat ID."},
                "entity_id": {"type": "string", "description": "Optional canonical entity ID."},
                "map_id": {"type": "string", "description": "Optional map ID (e.g. map.01)."},
                "kinds": {
                    "type": "array",
                    "items": {"type": "string", "enum": ["line", "fact", "entity", "alias", "style"]},
                },
                "limit": {"type": "integer", "minimum": 1, "maximum": 100, "default": 20},
            },
            "required": ["q"],
            "additionalProperties": False,
        },
        handler_attr="lore_query",
    ),
    ToolSpec(
        name="lore.timeline",
        alias="kataribe_lore_timeline",
        description=(
            "Return ordered story beats, flipped event flags, established facts, and optional "
            "character knowledge snapshots across a beat range."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "entity_id": {"type": "string"},
                "from_beat": {"type": "string"},
                "to_beat": {"type": "string"},
                "include_knowledge": {"type": "boolean", "default": False},
            },
            "additionalProperties": False,
        },
        handler_attr="lore_timeline",
    ),
    ToolSpec(
        name="lore.check",
        alias="kataribe_lore_check",
        description=(
            "Check draft text against beat-scoped epistemic knowledge, entity surface aliases, "
            "and hard canon invariants; every blocking objection includes DB citations."
        ),
        input_schema={
            "type": "object",
            "properties": {
                "draft_markup": {"type": "string"},
                "beat_id": {"type": "string"},
                "target_line_id": {"type": "string"},
                "speaker_id": {"type": "string"},
                "listener_ids": {"type": "array", "items": {"type": "string"}},
                "flags_set": {"type": "array", "items": {"type": "string"}},
                "layer": {"type": "string", "enum": ["surface_us", "canon_jp", "both"], "default": "surface_us"},
                "mode": {"type": "string", "enum": ["deterministic", "hybrid"], "default": "deterministic"},
                "judge_response": {"type": "object", "description": "Optional Stage 3b response from the calling agent."},
            },
            "required": ["draft_markup", "beat_id"],
            "additionalProperties": False,
        },
        handler_attr="lore_check",
    ),
)

_TOOL_BY_KEY: dict[str, ToolSpec] = {}
for _spec in TOOL_SPECS:
    _TOOL_BY_KEY[_spec.name] = _spec
    _TOOL_BY_KEY[_spec.alias] = _spec


def list_tools(*, tool_style: str = "underscore") -> list[dict[str, Any]]:
    """Return MCP ``tools/list`` definitions in underscored (default) or dotted style."""
    if tool_style not in ("dotted", "underscore"):
        raise ValueError(f"Unsupported tool_style: {tool_style}")
    out: list[dict[str, Any]] = []
    for spec in TOOL_SPECS:
        wire_name = spec.name if tool_style == "dotted" else spec.alias
        out.append(
            {
                "name": wire_name,
                "description": spec.description,
                "inputSchema": spec.input_schema,
            }
        )
    return out


def _error_response(req_id: Any, message: str, code: int = ERROR_TOOL) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}}


def _normalize_result(value: Any) -> dict[str, Any]:
    if hasattr(value, "to_dict") and callable(value.to_dict):
        return value.to_dict()
    if isinstance(value, dict):
        return value
    return {"value": value}


def handle_request(
    raw_line: str,
    pipeline: KataribePipeline,
    *,
    tool_style: str = "underscore",
) -> dict[str, Any] | None:
    """Process a single JSON-RPC 2.0 request line; returns ``None`` for notifications."""
    try:
        req = json.loads(raw_line)
    except json.JSONDecodeError as exc:
        return _error_response(None, f"Malformed JSON: {exc}")

    if not isinstance(req, dict):
        return _error_response(None, "JSON-RPC request must be an object.")

    req_id = req.get("id")
    method = req.get("method")
    params = req.get("params")
    if params is None:
        params = {}

    if not isinstance(method, str) or not method:
        return _error_response(req_id, "Missing or invalid JSON-RPC method.")

    if req_id is None and method.startswith("notifications/"):
        return None

    if not isinstance(params, dict):
        return _error_response(req_id, "JSON-RPC params must be an object.")

    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": SERVER_NAME, "version": __version__},
            },
        }

    if method == "ping":
        return {"jsonrpc": "2.0", "id": req_id, "result": {}}

    if method == "tools/list":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {"tools": list_tools(tool_style=tool_style)},
        }

    if method == "tools/call":
        tool_name = params.get("name")
        arguments = params.get("arguments", {})
        if not isinstance(tool_name, str) or not tool_name:
            return _error_response(req_id, "Missing tools/call params.name.")
        if not isinstance(arguments, dict):
            return _error_response(req_id, "tools/call params.arguments must be an object.")
        spec = _TOOL_BY_KEY.get(tool_name)
        if spec is None:
            return _error_response(req_id, f"Unknown tool: {tool_name}")
        try:
            fn: Callable[[dict[str, Any]], Any] = getattr(pipeline, spec.handler_attr)
            structured = _normalize_result(fn(arguments))
        except Exception as exc:  # noqa: BLE001 - mapped to JSON-RPC error payload
            return _error_response(req_id, str(exc))
        text = json.dumps(structured, sort_keys=True, ensure_ascii=False)
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "content": [{"type": "text", "text": text}],
                "structuredContent": structured,
            },
        }

    direct_spec = _TOOL_BY_KEY.get(method)
    if direct_spec is not None:
        try:
            fn = getattr(pipeline, direct_spec.handler_attr)
            structured = _normalize_result(fn(params))
        except Exception as exc:  # noqa: BLE001
            return _error_response(req_id, str(exc))
        return {"jsonrpc": "2.0", "id": req_id, "result": structured}

    return _error_response(req_id, f"Unknown method: {method}")


def serve_stdio(
    pipeline: KataribePipeline,
    *,
    tool_style: str = "underscore",
    stdin: TextIO | None = None,
    stdout: TextIO | None = None,
    stderr: TextIO | None = None,
) -> int:
    """Serve newline-delimited MCP JSON-RPC 2.0 on stdio until EOF."""
    inp = stdin or sys.stdin
    out = stdout or sys.stdout
    err = stderr or sys.stderr
    print(f"{SERVER_NAME} {__version__} listening on stdio (style={tool_style})", file=err, flush=True)
    for line in inp:
        stripped = line.strip()
        if not stripped:
            continue
        resp = handle_request(stripped, pipeline, tool_style=tool_style)
        if resp is not None:
            out.write(json.dumps(resp, ensure_ascii=False) + "\n")
            out.flush()
    return 0
