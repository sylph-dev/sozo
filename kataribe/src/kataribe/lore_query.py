"""Beat-scoped lore retrieval and timeline queries over the canon SQLite DB."""

from __future__ import annotations

import json
import re
import sqlite3
from collections.abc import Sequence
from typing import Any

from .normalize import fold_diacritics

VALID_KINDS = frozenset({"line", "fact", "entity", "alias", "style"})
DEFAULT_KINDS: tuple[str, ...] = ("line", "fact", "entity", "alias", "style")
_TOKEN_RE = re.compile(r"[^\w]+", re.UNICODE)


def _rows_as_dicts(cursor: sqlite3.Cursor) -> list[dict[str, Any]]:
    cols = [col[0] for col in (cursor.description or ())]
    return [dict(zip(cols, row)) for row in cursor.fetchall()]


def _fold_lower(text: str) -> str:
    return fold_diacritics(text).lower()


def _tokenize(text: str) -> tuple[str, ...]:
    return tuple(tok for tok in _TOKEN_RE.split(text.strip()) if tok)


def _quote_fts_query(raw: str) -> str:
    tokens = _tokenize(raw)
    if not tokens:
        return ""
    return " ".join(f'"{tok}"' for tok in tokens)


def _parse_map_id(value: int | str | None) -> int | None:
    if value is None:
        return None
    if isinstance(value, bool):
        raise ValueError(f"Invalid map_id: {value!r}")
    if isinstance(value, int):
        mid = value
    elif isinstance(value, str):
        text = value.strip().lower()
        if not text:
            return None
        try:
            if text.startswith("map.0x"):
                mid = int(text[4:], 16)
            elif text.startswith("map."):
                mid = int(text[4:], 16)
            else:
                mid = int(text, 0)
        except ValueError as exc:
            raise ValueError(f"Invalid map_id: {value!r}") from exc
    else:
        raise ValueError(f"Invalid map_id: {value!r}")
    if not (0 <= mid <= 255):
        raise ValueError(f"map_id out of range 0..255: {value!r}")
    return mid


def _normalize_kinds(kinds: Sequence[str] | None) -> set[str]:
    if kinds is None:
        return set(VALID_KINDS)
    if isinstance(kinds, (str, bytes)):
        raise ValueError("kinds must be a sequence of kind names, not a string")
    selected = {str(k) for k in kinds}
    unknown = selected - VALID_KINDS
    if unknown:
        raise ValueError(
            f"Unsupported kinds: {sorted(unknown)} (valid: {sorted(VALID_KINDS)})"
        )
    return selected


def _clamp_limit(limit: int, *, maximum: int = 500) -> int:
    return max(1, min(int(limit), maximum))


def _require_beat(con: sqlite3.Connection, beat_id: str) -> dict[str, Any]:
    rows = _rows_as_dicts(
        con.execute(
            "SELECT beat_id, ord, act, name, is_optional FROM beat WHERE beat_id = ?",
            (beat_id,),
        )
    )
    if not rows:
        raise ValueError(f"Unknown beat_id: {beat_id!r}")
    return rows[0]


def _reachable_ancestors(con: sqlite3.Connection, beat_id: str) -> set[str]:
    _require_beat(con, beat_id)
    return {
        str(row[0])
        for row in con.execute(
            "SELECT ancestor_id FROM v_beat_reach WHERE descendant_id = ?",
            (beat_id,),
        )
    }


def _reachable_descendants(con: sqlite3.Connection, beat_id: str) -> set[str]:
    _require_beat(con, beat_id)
    return {
        str(row[0])
        for row in con.execute(
            "SELECT descendant_id FROM v_beat_reach WHERE ancestor_id = ?",
            (beat_id,),
        )
    }


def _match_score(
    q_folded: str,
    q_tokens: tuple[str, ...],
    fields: Sequence[tuple[str, float]],
) -> float:
    if not q_folded:
        return 1.0
    score = 0.0
    folded_parts: list[str] = []
    for raw_val, weight in fields:
        if not raw_val:
            continue
        folded = _fold_lower(raw_val)
        if not folded:
            continue
        folded_parts.append(folded)
        if folded == q_folded:
            score += 100.0 * weight
        elif folded.startswith(q_folded):
            score += 50.0 * weight
        elif q_folded in folded:
            score += 20.0 * weight
        elif q_tokens and all(tok in folded for tok in q_tokens):
            score += 10.0 * weight
    if score == 0.0 and len(q_tokens) >= 2 and folded_parts:
        combined = " ".join(folded_parts)
        if all(tok in combined for tok in q_tokens):
            score = 5.0
    return score


def _in_clause(column: str, values: set[str]) -> tuple[str, list[str]]:
    ordered = sorted(values)
    if not ordered:
        return "0 = 1", []
    placeholders = ", ".join("?" for _ in ordered)
    return f"{column} IN ({placeholders})", ordered


def _fact_citations(row: dict[str, Any]) -> list[str]:
    cites = {f"fact:{row['fact_id']}"}
    if row.get("source_id"):
        cites.add(f"src:{row['source_id']}")
    if row.get("established_beat_id"):
        cites.add(f"beat:{row['established_beat_id']}")
    if row.get("subject_entity_id"):
        cites.add(f"entity:{row['subject_entity_id']}")
    return sorted(cites)


def _format_fact(row: dict[str, Any], *, include_evidence: bool = True) -> dict[str, Any]:
    cites = _fact_citations(row)
    out: dict[str, Any] = {
        "fact_id": row["fact_id"],
        "subject_entity_id": row["subject_entity_id"],
        "category": row["category"],
        "canon_jp": row["canon_jp"],
        "surface_us": row["surface_us"],
        "divergence": row["divergence"],
        "source_tier": row["source_tier"],
        "source_region": row["source_region"],
        "verified": bool(row["verified"]),
        "in_world_era": row["in_world_era"],
        "established_beat_id": row["established_beat_id"],
        "retracted_beat_id": row["retracted_beat_id"],
        "source_id": row["source_id"],
        "notes": row["notes"],
        "citations": cites,
    }
    if include_evidence:
        raw_ev = row.get("evidence_line_ids_json") or "[]"
        try:
            out["evidence_line_ids"] = list(json.loads(raw_ev))
        except (TypeError, ValueError):
            out["evidence_line_ids"] = []
    return out


def _search_lines_scoped(
    con: sqlite3.Connection,
    q_stripped: str,
    *,
    ancestors: set[str] | None,
    entity_id: str | None,
    map_id: int | None,
    limit: int,
) -> list[dict[str, Any]]:
    where: list[str] = ["l.is_empty = 0"]
    params: list[Any] = []
    if ancestors is not None:
        clause, clause_params = _in_clause("l.min_beat_id", ancestors)
        where.append(clause)
        params.extend(clause_params)
    if entity_id is not None:
        where.append(
            "(l.speaker_entity_id = ? OR EXISTS ("
            "  SELECT 1 FROM line_entity_mention lem "
            "  WHERE lem.line_id = l.line_id AND lem.entity_id = ?"
            "))"
        )
        params.extend([entity_id, entity_id])
    if map_id is not None:
        where.append(
            "(l.map_id = ? OR EXISTS ("
            "  SELECT 1 FROM line_ref lr "
            "  WHERE lr.line_id = l.line_id AND lr.map_id = ?"
            "))"
        )
        params.extend([map_id, map_id])

    cols = (
        "l.line_id, l.engine, l.pool, l.catalog_path, l.map_id, l.script_id, "
        "l.speaker_entity_id, l.speaker_conf, l.min_beat_id, l.max_beat_id, "
        "l.zone_id, l.is_banner, l.orig_byte_len, l.plain_text, l.jp_gloss"
    )
    if not q_stripped:
        sql = (
            f"SELECT {cols}, 0.0 AS rank FROM line l "
            f"WHERE {' AND '.join(where)} "
            "ORDER BY l.line_id ASC LIMIT ?"
        )
        rows = _rows_as_dicts(con.execute(sql, (*params, limit)))
    else:
        def _run_fts(expr: str) -> list[dict[str, Any]]:
            all_where = ["line_fts MATCH ?", *where]
            sql = (
                f"SELECT {cols}, bm25(line_fts) AS rank "
                "FROM line_fts "
                "JOIN line l ON l.rowid = line_fts.rowid "
                f"WHERE {' AND '.join(all_where)} "
                "ORDER BY rank ASC, l.line_id ASC LIMIT ?"
            )
            return _rows_as_dicts(con.execute(sql, (expr, *params, limit)))

        try:
            rows = _run_fts(q_stripped)
        except sqlite3.OperationalError:
            quoted = _quote_fts_query(q_stripped)
            if not quoted:
                return []
            try:
                rows = _run_fts(quoted)
            except sqlite3.OperationalError:
                return []

    results: list[dict[str, Any]] = []
    for r in rows:
        cites = {f"line:{r['line_id']}"}
        if r["min_beat_id"]:
            cites.add(f"beat:{r['min_beat_id']}")
        if r["speaker_entity_id"]:
            cites.add(f"entity:{r['speaker_entity_id']}")
        results.append(
            {
                "line_id": r["line_id"],
                "engine": r["engine"],
                "pool": r["pool"],
                "catalog_path": r["catalog_path"],
                "map_id": r["map_id"],
                "script_id": r["script_id"],
                "speaker_entity_id": r["speaker_entity_id"],
                "speaker_conf": r["speaker_conf"],
                "min_beat_id": r["min_beat_id"],
                "max_beat_id": r["max_beat_id"],
                "zone_id": r["zone_id"],
                "is_banner": bool(r["is_banner"]),
                "orig_byte_len": r["orig_byte_len"],
                "plain_text": r["plain_text"],
                "jp_gloss": r["jp_gloss"],
                "rank": float(r["rank"]),
                "citations": sorted(cites),
            }
        )
    return results


def _hydrate_style_samples(
    con: sqlite3.Connection,
    sample_query: dict[str, Any],
    ancestors: set[str] | None,
) -> list[dict[str, Any]]:
    if not sample_query:
        return []
    where = ["l.is_empty = 0"]
    params: list[Any] = []
    if ancestors is not None:
        clause, clause_params = _in_clause("l.min_beat_id", ancestors)
        where.append(clause)
        params.extend(clause_params)
    sq_entity = sample_query.get("entity_id")
    if sq_entity:
        where.append("l.speaker_entity_id = ?")
        params.append(str(sq_entity))
    sq_confs = sample_query.get("speaker_conf")
    if isinstance(sq_confs, list) and sq_confs:
        clause, clause_params = _in_clause("l.speaker_conf", {str(c) for c in sq_confs})
        where.append(clause)
        params.extend(clause_params)
    sq_engine = sample_query.get("engine")
    if sq_engine:
        where.append("l.engine = ?")
        params.append(str(sq_engine))
    if len(where) == (2 if ancestors is not None else 1):
        return []
    sq_limit = _clamp_limit(int(sample_query.get("limit", 8)), maximum=50)
    rows = _rows_as_dicts(
        con.execute(
            "SELECT l.line_id, l.plain_text, l.min_beat_id "
            f"FROM line l WHERE {' AND '.join(where)} "
            "ORDER BY l.line_id ASC LIMIT ?",
            (*params, sq_limit),
        )
    )
    return [
        {
            "line_id": r["line_id"],
            "plain_text": r["plain_text"],
            "min_beat_id": r["min_beat_id"],
        }
        for r in rows
    ]


def query_lore(
    con: sqlite3.Connection,
    *,
    q: str,
    beat_id: str | None = None,
    entity_id: str | None = None,
    map_id: int | str | None = None,
    kinds: Sequence[str] | None = None,
    limit: int = 20,
) -> dict[str, Any]:
    """Search lines, facts, entities, aliases, and styles in the canon DB.

    When ``beat_id`` is given, all results are strictly scoped to ancestors of
    ``beat_id`` in ``v_beat_reach`` so future and unreachable optional beats
    never leak. Entity, alias, fact, and style matching is diacritic- and
    case-insensitive via :func:`kataribe.normalize.fold_diacritics`.
    """
    ancestors = _reachable_ancestors(con, beat_id) if beat_id is not None else None
    parsed_map_id = _parse_map_id(map_id)
    selected_kinds = _normalize_kinds(kinds)
    capped = _clamp_limit(limit)

    q_str = str(q)
    q_stripped = q_str.strip()
    q_folded = _fold_lower(q_stripped)
    q_tokens = _tokenize(q_folded)

    lines: list[dict[str, Any]] = []
    facts: list[dict[str, Any]] = []
    entities: list[dict[str, Any]] = []
    aliases: list[dict[str, Any]] = []
    styles: list[dict[str, Any]] = []
    all_citations: set[str] = set()

    if "line" in selected_kinds:
        lines = _search_lines_scoped(
            con,
            q_stripped,
            ancestors=ancestors,
            entity_id=entity_id,
            map_id=parsed_map_id,
            limit=capped,
        )
        for item in lines:
            all_citations.update(item["citations"])

    if "fact" in selected_kinds:
        known_fact_ids: set[str] | None = None
        if entity_id is not None:
            known_fact_ids = {
                str(r[0])
                for r in con.execute(
                    "SELECT DISTINCT fact_id FROM knowledge WHERE entity_id = ?",
                    (entity_id,),
                )
            }
        fact_rows = _rows_as_dicts(
            con.execute(
                "SELECT fact_id, subject_entity_id, category, canon_jp, surface_us, "
                "       divergence, source_tier, source_region, verified, in_world_era, "
                "       established_beat_id, retracted_beat_id, source_id, "
                "       evidence_line_ids_json, notes "
                "FROM fact ORDER BY fact_id ASC"
            )
        )
        scored_facts: list[tuple[float, str, dict[str, Any]]] = []
        for r in fact_rows:
            if ancestors is not None and r["established_beat_id"] is not None:
                if r["established_beat_id"] not in ancestors:
                    continue
            if entity_id is not None:
                if r["subject_entity_id"] != entity_id and (
                    known_fact_ids is None or r["fact_id"] not in known_fact_ids
                ):
                    continue
            score = _match_score(
                q_folded,
                q_tokens,
                (
                    (r["fact_id"], 1.5),
                    (r["surface_us"], 1.2),
                    (r["canon_jp"], 1.2),
                    (r["category"], 0.6),
                    (r["notes"], 0.5),
                ),
            )
            if score > 0.0:
                scored_facts.append((-score, r["fact_id"], _format_fact(r)))
        scored_facts.sort(key=lambda item: (item[0], item[1]))
        facts = [item[2] for item in scored_facts[:capped]]
        for item in facts:
            all_citations.update(item["citations"])

    need_entities = "entity" in selected_kinds
    need_aliases = "alias" in selected_kinds
    need_styles = "style" in selected_kinds

    visible_entities: dict[str, dict[str, Any]] = {}
    if need_entities or need_aliases or need_styles:
        ent_rows = _rows_as_dicts(
            con.execute(
                "SELECT entity_id, kind, surface_us, canon_jp, canon_jp_gloss, "
                "       divergence, source_tier, source_region, verified, "
                "       introduced_beat_id, death_beat_id, depart_beat_id, "
                "       is_meta_knower, summary, notes "
                "FROM entity ORDER BY entity_id ASC"
            )
        )
        for r in ent_rows:
            if ancestors is not None and r["introduced_beat_id"] is not None:
                if r["introduced_beat_id"] not in ancestors:
                    continue
            if entity_id is not None and r["entity_id"] != entity_id:
                continue
            visible_entities[r["entity_id"]] = r

    aliases_by_entity: dict[str, list[dict[str, Any]]] = {}
    if (need_entities or need_aliases) and visible_entities:
        alias_rows = _rows_as_dicts(
            con.execute(
                "SELECT alias_id, entity_id, text, alias_kind, is_us_surface, "
                "       forbidden_in_us, forbidden_in_jp, case_sensitive, "
                "       word_boundary, homograph_warning, notes "
                "FROM alias ORDER BY alias_id ASC"
            )
        )
        for r in alias_rows:
            if r["entity_id"] in visible_entities:
                aliases_by_entity.setdefault(r["entity_id"], []).append(r)

        if need_aliases:
            scored_aliases: list[tuple[float, int, dict[str, Any]]] = []
            for eid in sorted(aliases_by_entity):
                for r in aliases_by_entity[eid]:
                    score = _match_score(
                        q_folded,
                        q_tokens,
                        ((r["text"], 1.5), (r["alias_kind"], 0.4), (r["notes"], 0.4)),
                    )
                    if score > 0.0:
                        cites = [f"entity:{r['entity_id']}"]
                        scored_aliases.append(
                            (
                                -score,
                                int(r["alias_id"]),
                                {
                                    "alias_id": int(r["alias_id"]),
                                    "entity_id": r["entity_id"],
                                    "text": r["text"],
                                    "alias_kind": r["alias_kind"],
                                    "is_us_surface": bool(r["is_us_surface"]),
                                    "forbidden_in_us": bool(r["forbidden_in_us"]),
                                    "forbidden_in_jp": bool(r["forbidden_in_jp"]),
                                    "case_sensitive": bool(r["case_sensitive"]),
                                    "word_boundary": bool(r["word_boundary"]),
                                    "homograph_warning": bool(r["homograph_warning"]),
                                    "notes": r["notes"],
                                    "citations": cites,
                                },
                            )
                        )
            scored_aliases.sort(key=lambda item: (item[0], item[1]))
            aliases = [item[2] for item in scored_aliases[:capped]]
            for item in aliases:
                all_citations.update(item["citations"])

    if need_entities and visible_entities:
        scored_entities: list[tuple[float, str, dict[str, Any]]] = []
        for eid in sorted(visible_entities):
            r = visible_entities[eid]
            alias_texts = tuple(
                (a["text"], 0.8) for a in aliases_by_entity.get(eid, ())
            )
            score = _match_score(
                q_folded,
                q_tokens,
                (
                    (r["entity_id"], 1.5),
                    (r["surface_us"], 1.5),
                    (r["canon_jp"], 1.2),
                    (r["canon_jp_gloss"], 1.0),
                    (r["summary"], 0.6),
                    (r["notes"], 0.4),
                    *alias_texts,
                ),
            )
            if score > 0.0:
                cites = {f"entity:{eid}"}
                if r["introduced_beat_id"]:
                    cites.add(f"beat:{r['introduced_beat_id']}")
                scored_entities.append(
                    (
                        -score,
                        eid,
                        {
                            "entity_id": eid,
                            "kind": r["kind"],
                            "surface_us": r["surface_us"],
                            "canon_jp": r["canon_jp"],
                            "canon_jp_gloss": r["canon_jp_gloss"],
                            "divergence": r["divergence"],
                            "source_tier": r["source_tier"],
                            "source_region": r["source_region"],
                            "verified": bool(r["verified"]),
                            "introduced_beat_id": r["introduced_beat_id"],
                            "death_beat_id": r["death_beat_id"],
                            "depart_beat_id": r["depart_beat_id"],
                            "is_meta_knower": bool(r["is_meta_knower"]),
                            "summary": r["summary"],
                            "notes": r["notes"],
                            "citations": sorted(cites),
                        },
                    )
                )
        scored_entities.sort(key=lambda item: (item[0], item[1]))
        entities = [item[2] for item in scored_entities[:capped]]
        for item in entities:
            all_citations.update(item["citations"])

    if need_styles and visible_entities:
        style_rows = _rows_as_dicts(
            con.execute(
                "SELECT style_id, entity_id, tone, formality, sentence_length, pov, "
                "       speech_patterns, vocabulary_notes, avoid_notes, "
                "       color_tags_json, voice_tags_json, dict0_preset, "
                "       arc_shifts_json, sample_line_ids_json, sample_query_json "
                "FROM style ORDER BY style_id ASC"
            )
        )
        scored_styles: list[tuple[float, str, dict[str, Any]]] = []
        for r in style_rows:
            eid = r["entity_id"]
            if eid not in visible_entities:
                continue
            ent = visible_entities[eid]
            score = _match_score(
                q_folded,
                q_tokens,
                (
                    (r["style_id"], 1.5),
                    (eid, 1.4),
                    (ent["surface_us"], 1.3),
                    (ent["canon_jp_gloss"], 1.0),
                    (r["tone"], 0.8),
                    (r["speech_patterns"], 0.7),
                    (r["vocabulary_notes"], 0.5),
                    (r["avoid_notes"], 0.4),
                ),
            )
            if score > 0.0:
                sample_query = json.loads(r["sample_query_json"] or "{}")
                cites = {f"entity:{eid}"}
                scored_styles.append(
                    (
                        -score,
                        r["style_id"],
                        {
                            "style_id": r["style_id"],
                            "entity_id": eid,
                            "tone": r["tone"],
                            "formality": r["formality"],
                            "sentence_length": r["sentence_length"],
                            "pov": r["pov"],
                            "speech_patterns": r["speech_patterns"],
                            "vocabulary_notes": r["vocabulary_notes"],
                            "avoid_notes": r["avoid_notes"],
                            "color_tags": list(json.loads(r["color_tags_json"] or "[]")),
                            "voice_tags": list(json.loads(r["voice_tags_json"] or "[]")),
                            "dict0_preset": r["dict0_preset"],
                            "arc_shifts": list(json.loads(r["arc_shifts_json"] or "[]")),
                            "sample_line_ids": list(
                                json.loads(r["sample_line_ids_json"] or "[]")
                            ),
                            "sample_query": sample_query,
                            "sample_lines": _hydrate_style_samples(
                                con, sample_query, ancestors
                            ),
                            "citations": sorted(cites),
                        },
                    )
                )
        scored_styles.sort(key=lambda item: (item[0], item[1]))
        styles = [item[2] for item in scored_styles[:capped]]
        for item in styles:
            all_citations.update(item["citations"])

    return {
        "q": q_str,
        "beat_id": beat_id,
        "entity_id": entity_id,
        "map_id": parsed_map_id,
        "lines": lines,
        "facts": facts,
        "entities": entities,
        "aliases": aliases,
        "styles": styles,
        "citations": sorted(all_citations),
    }


def get_timeline(
    con: sqlite3.Connection,
    *,
    entity_id: str | None = None,
    from_beat: str | None = None,
    to_beat: str | None = None,
    include_knowledge: bool = False,
) -> dict[str, Any]:
    """Return ordered beats, flags, maps, facts, and optional knowledge snapshot.

    Uses ``v_beat_reach`` for beat-range filtering (so unreachable optional
    beats are excluded when ``to_beat`` is given) and for active epistemic
    knowledge evaluation at ``to_beat`` (or the latest beat when omitted).
    """
    descendants_from = (
        _reachable_descendants(con, from_beat) if from_beat is not None else None
    )
    ancestors_to = _reachable_ancestors(con, to_beat) if to_beat is not None else None

    all_beats = _rows_as_dicts(
        con.execute(
            "SELECT beat_id, ord, act, name, in_world_era, is_optional, revisitable, "
            "       map_id, verified_maps_json, sample_state, save_states_json, "
            "       entry_flag_id, party_present_json, summary "
            "FROM beat ORDER BY ord ASC, beat_id ASC"
        )
    )
    selected_beats = []
    for b in all_beats:
        bid = b["beat_id"]
        if descendants_from is not None and bid not in descendants_from:
            continue
        if ancestors_to is not None and bid not in ancestors_to:
            continue
        selected_beats.append(b)
    selected_ids = {b["beat_id"] for b in selected_beats}

    edges_by_beat: dict[str, list[dict[str, str]]] = {}
    for r in _rows_as_dicts(
        con.execute(
            "SELECT from_beat_id, to_beat_id, edge_kind "
            "FROM beat_edge ORDER BY from_beat_id ASC, to_beat_id ASC"
        )
    ):
        if r["from_beat_id"] in selected_ids:
            edges_by_beat.setdefault(r["from_beat_id"], []).append(
                {"to_beat_id": r["to_beat_id"], "edge_kind": r["edge_kind"]}
            )

    flags_by_beat: dict[str, set[tuple[str, str]]] = {}
    for r in _rows_as_dicts(
        con.execute(
            "SELECT beat_id, flag_id, role "
            "FROM beat_flag ORDER BY beat_id ASC, flag_id ASC, role ASC"
        )
    ):
        if r["beat_id"] in selected_ids:
            flags_by_beat.setdefault(r["beat_id"], set()).add((r["flag_id"], r["role"]))

    maps_by_beat: dict[str, list[dict[str, Any]]] = {}
    for r in _rows_as_dicts(
        con.execute(
            "SELECT beat_id, map_id, role "
            "FROM beat_map ORDER BY beat_id ASC, map_id ASC"
        )
    ):
        if r["beat_id"] in selected_ids:
            mid = int(r["map_id"])
            maps_by_beat.setdefault(r["beat_id"], []).append(
                {"map_id": mid, "map_key": f"map.{mid:02x}", "role": r["role"]}
            )

    entity_fact_ids: set[str] | None = None
    if entity_id is not None:
        entity_fact_ids = {
            str(r[0])
            for r in con.execute(
                "SELECT DISTINCT fact_id FROM knowledge WHERE entity_id = ?",
                (entity_id,),
            )
        }

    facts_est: dict[str, list[dict[str, Any]]] = {}
    facts_ret: dict[str, list[dict[str, Any]]] = {}
    for r in _rows_as_dicts(
        con.execute(
            "SELECT fact_id, subject_entity_id, category, canon_jp, surface_us, "
            "       divergence, source_tier, source_region, verified, in_world_era, "
            "       established_beat_id, retracted_beat_id, source_id, "
            "       evidence_line_ids_json, notes "
            "FROM fact ORDER BY fact_id ASC"
        )
    ):
        if entity_id is not None:
            if r["subject_entity_id"] != entity_id and (
                entity_fact_ids is None or r["fact_id"] not in entity_fact_ids
            ):
                continue
        est = r["established_beat_id"]
        ret = r["retracted_beat_id"]
        if est in selected_ids:
            facts_est.setdefault(est, []).append(_format_fact(r, include_evidence=False))
        if ret in selected_ids:
            facts_ret.setdefault(ret, []).append(_format_fact(r, include_evidence=False))

    all_citations: set[str] = set()
    beat_entries: list[dict[str, Any]] = []
    for b in selected_beats:
        bid = b["beat_id"]
        flag_pairs = set(flags_by_beat.get(bid, ()))
        if b["entry_flag_id"]:
            flag_pairs.add((b["entry_flag_id"], "entry_set"))
        flag_list = [
            {"flag_id": fid, "role": role} for fid, role in sorted(flag_pairs)
        ]
        est_list = facts_est.get(bid, [])
        ret_list = facts_ret.get(bid, [])
        cites = {f"beat:{bid}"}
        if b["entry_flag_id"]:
            cites.add(f"flag:{b['entry_flag_id']}")
        for f in (*est_list, *ret_list):
            cites.update(f["citations"])
        all_citations.update(cites)

        beat_entries.append(
            {
                "beat_id": bid,
                "ord": int(b["ord"]),
                "act": int(b["act"]),
                "name": b["name"],
                "in_world_era": b["in_world_era"],
                "is_optional": bool(b["is_optional"]),
                "revisitable": bool(b["revisitable"]),
                "map_id": b["map_id"],
                "sample_state": b["sample_state"],
                "save_states": list(json.loads(b["save_states_json"] or "[]")),
                "entry_flag_id": b["entry_flag_id"],
                "party_present": list(json.loads(b["party_present_json"] or "[]")),
                "summary": b["summary"],
                "edges_out": edges_by_beat.get(bid, []),
                "flags": flag_list,
                "maps": maps_by_beat.get(bid, []),
                "facts_established": est_list,
                "facts_retracted": ret_list,
                "citations": sorted(cites),
            }
        )

    if to_beat is not None:
        snapshot_beat_id: str | None = to_beat
    elif all_beats:
        non_opt = [b for b in all_beats if not b["is_optional"]]
        snapshot_beat_id = (non_opt[-1] if non_opt else all_beats[-1])["beat_id"]
    else:
        snapshot_beat_id = None

    knowledge_entries: list[dict[str, Any]] = []
    if include_knowledge and snapshot_beat_id is not None:
        snap_anc = (
            ancestors_to
            if snapshot_beat_id == to_beat and ancestors_to is not None
            else _reachable_ancestors(con, snapshot_beat_id)
        )
        where = [
            "EXISTS (SELECT 1 FROM v_beat_reach r1 "
            "  WHERE r1.ancestor_id = k.since_beat_id AND r1.descendant_id = ?)",
            "(k.until_beat_id IS NULL OR NOT EXISTS ("
            "  SELECT 1 FROM v_beat_reach r2 "
            "  WHERE r2.ancestor_id = k.until_beat_id AND r2.descendant_id = ?))",
        ]
        params: list[Any] = [snapshot_beat_id, snapshot_beat_id]
        if entity_id is not None:
            where.append("k.entity_id = ?")
            params.append(entity_id)
        k_rows = _rows_as_dicts(
            con.execute(
                "SELECT k.knowledge_id, k.entity_id, k.fact_id, k.state, "
                "       k.since_beat_id, k.until_beat_id, k.required_flag_id, "
                "       k.false_belief, k.source_tier, k.verified, "
                "       k.evidence_line_id, k.notes "
                "FROM knowledge k "
                f"WHERE {' AND '.join(where)} "
                "ORDER BY k.entity_id ASC, k.fact_id ASC, k.knowledge_id ASC",
                params,
            )
        )
        for r in k_rows:
            if r["since_beat_id"] not in snap_anc:
                continue
            if r["until_beat_id"] is not None and r["until_beat_id"] in snap_anc:
                continue
            cites = {
                f"knowledge:{r['knowledge_id']}",
                f"entity:{r['entity_id']}",
                f"fact:{r['fact_id']}",
                f"beat:{r['since_beat_id']}",
            }
            if r["required_flag_id"]:
                cites.add(f"flag:{r['required_flag_id']}")
            if r["evidence_line_id"]:
                cites.add(f"line:{r['evidence_line_id']}")
            all_citations.update(cites)
            knowledge_entries.append(
                {
                    "knowledge_id": int(r["knowledge_id"]),
                    "entity_id": r["entity_id"],
                    "fact_id": r["fact_id"],
                    "state": r["state"],
                    "since_beat_id": r["since_beat_id"],
                    "until_beat_id": r["until_beat_id"],
                    "required_flag_id": r["required_flag_id"],
                    "false_belief": r["false_belief"],
                    "source_tier": r["source_tier"],
                    "verified": bool(r["verified"]),
                    "evidence_line_id": r["evidence_line_id"],
                    "notes": r["notes"],
                    "citations": sorted(cites),
                }
            )

    return {
        "entity_id": entity_id,
        "from_beat": from_beat,
        "to_beat": to_beat,
        "snapshot_beat_id": snapshot_beat_id,
        "include_knowledge": bool(include_knowledge),
        "beats": beat_entries,
        "knowledge": knowledge_entries,
        "citations": sorted(all_citations),
    }
