"""Read-only SQLite query helpers for the Kataribe CLI and pipeline."""

from __future__ import annotations

import re
import sqlite3
from typing import Any

_FTS_SIMPLE_TOKEN_RE = re.compile(r"[^\w]+", re.UNICODE)


def _quote_fts_query(raw: str) -> str:
    tokens = [tok for tok in _FTS_SIMPLE_TOKEN_RE.split(raw.strip()) if tok]
    if not tokens:
        return ""
    return " ".join(f'"{tok}"' for tok in tokens)


def db_stats(con: sqlite3.Connection) -> dict[str, Any]:
    """Return metadata keys and deterministic row counts across tables and views."""
    meta = {
        str(row["key"]): str(row["value"])
        for row in con.execute("SELECT key, value FROM meta ORDER BY key")
    }
    objects = [
        str(row["name"])
        for row in con.execute(
            "SELECT name FROM sqlite_master "
            "WHERE type IN ('table', 'view') "
            "  AND name NOT LIKE 'sqlite_%' "
            "  AND name NOT LIKE 'line_fts_%' "
            "ORDER BY name"
        )
    ]
    counts: dict[str, int] = {}
    for name in objects:
        row = con.execute(f'SELECT COUNT(*) AS n FROM "{name}"').fetchone()
        counts[name] = int(row["n"]) if row is not None else 0
    return {"meta": meta, "counts": counts}


def get_line(con: sqlite3.Connection, line_id: str) -> dict[str, Any] | None:
    """Fetch a single line row together with its callsites, flag guards, and mentions."""
    row = con.execute("SELECT * FROM line WHERE line_id = ?", (line_id,)).fetchone()
    if row is None:
        return None
    refs = [
        dict(r)
        for r in con.execute(
            "SELECT * FROM line_ref WHERE line_id = ? "
            "ORDER BY script_id, op_kind, site_snes24, ref_id",
            (line_id,),
        )
    ]
    flags = [
        dict(r)
        for r in con.execute(
            "SELECT * FROM line_flag WHERE line_id = ? "
            "ORDER BY ref_id, flag_id, polarity",
            (line_id,),
        )
    ]
    mentions = [
        dict(r)
        for r in con.execute(
            "SELECT * FROM line_entity_mention WHERE line_id = ? "
            "ORDER BY entity_id, alias_text",
            (line_id,),
        )
    ]
    out = dict(row)
    out["refs"] = refs
    out["flags"] = flags
    out["mentions"] = mentions
    return out


def search_lines(
    con: sqlite3.Connection,
    q: str,
    *,
    engine: str | None = None,
    map_id: int | None = None,
    zone_id: str | None = None,
    speaker_id: str | None = None,
    limit: int = 20,
) -> list[dict[str, Any]]:
    """Run a BM25-ranked FTS5 query (or filtered browse when ``q`` is empty)."""
    capped = max(1, min(int(limit), 500))
    where: list[str] = []
    params: list[Any] = []
    if engine is not None:
        where.append("l.engine = ?")
        params.append(engine)
    if map_id is not None:
        where.append("l.map_id = ?")
        params.append(map_id)
    if zone_id is not None:
        where.append("l.zone_id = ?")
        params.append(zone_id)
    if speaker_id is not None:
        where.append("l.speaker_entity_id = ?")
        params.append(speaker_id)

    stripped = q.strip()
    if not stripped:
        clause = f"WHERE {' AND '.join(where)}" if where else ""
        sql = (
            "SELECT l.line_id, l.engine, l.pool, l.catalog_path, l.map_id, l.script_id, "
            "       l.speaker_entity_id, l.zone_id, l.orig_byte_len, l.plain_text, 0.0 AS rank "
            f"FROM line l {clause} ORDER BY l.line_id LIMIT ?"
        )
        return [dict(r) for r in con.execute(sql, (*params, capped))]

    def _run_fts(expr: str) -> list[dict[str, Any]]:
        all_where = ["line_fts MATCH ?", *where]
        sql = (
            "SELECT l.line_id, l.engine, l.pool, l.catalog_path, l.map_id, l.script_id, "
            "       l.speaker_entity_id, l.zone_id, l.orig_byte_len, l.plain_text, "
            "       bm25(line_fts) AS rank "
            "FROM line_fts "
            "JOIN line l ON l.rowid = line_fts.rowid "
            f"WHERE {' AND '.join(all_where)} "
            "ORDER BY rank ASC, l.line_id ASC LIMIT ?"
        )
        return [dict(r) for r in con.execute(sql, (expr, *params, capped))]

    try:
        return _run_fts(stripped)
    except sqlite3.OperationalError:
        quoted = _quote_fts_query(stripped)
        if not quoted:
            return []
        return _run_fts(quoted)


def list_flags(
    con: sqlite3.Connection,
    *,
    status: str | None = None,
    space: str | None = None,
    limit: int = 100,
) -> list[dict[str, Any]]:
    """List flag rows filtered by optional ``status`` and ``space``."""
    capped = max(1, min(int(limit), 2000))
    where: list[str] = []
    params: list[Any] = []
    if status is not None:
        where.append("status = ?")
        params.append(status)
    if space is not None:
        where.append("space = ?")
        params.append(space)
    clause = f"WHERE {' AND '.join(where)}" if where else ""
    sql = (
        "SELECT flag_id, space, byte_offset, bit, bit_index, wram_addr, status, first_state, notes "
        f"FROM flag {clause} ORDER BY space, bit_index LIMIT ?"
    )
    return [dict(r) for r in con.execute(sql, (*params, capped))]


def list_zones(con: sqlite3.Connection) -> list[dict[str, Any]]:
    """Return all curated safe extension zones ordered by ``zone_id``."""
    return [
        dict(r)
        for r in con.execute(
            "SELECT zone_id, name, risk, min_beat_id, max_beat_id, "
            "       free_flag_budget, free_byte_budget, map_ids_json "
            "FROM extension_zone ORDER BY zone_id"
        )
    ]
