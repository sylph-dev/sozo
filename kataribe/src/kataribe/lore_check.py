"""Five-stage hybrid lore checker (``kataribe_lore_check``) and citation gate.

Implements ``docs/research/03-lore-db-and-checking.md`` §5 strictly in Python stdlib
against the SQLite (+ FTS5) canon database (no embedded LLM SDK):

- Stage 0: Normalization via ``normalize.normalize_line`` and ``fold_diacritics``.
- Stage 1: Deterministic SQLite-driven rules from ``lore_constraint`` (plus candidate
  ``warn`` markers for hybrid rules so Stage 3 can clear valid framing or escalate).
- Stage 2: Dual-bucket scoped evidence packet (``speaker_believes_or_knows`` vs.
  ``speaker_must_not_know``) with an exact DB-verified ``allowed_citations`` list.
- Stage 3a/3b: Structured ``judge_prompt`` payload for the calling agent when
  ``mode == "hybrid"`` and ``judge_response is None``; strict citation grounding gate
  downgrading ungrounded judge ``error`` objections to ``warn`` (``[ungrounded]``).
- Stage 4: Deterministic merge, deduplication, and ``CheckResult`` aggregation.
"""

from __future__ import annotations

import json
import re
import sqlite3
import unicodedata
from dataclasses import dataclass
from typing import Any, Collection, Mapping, Sequence

from .models import VALID_CITATION_PREFIXES, VALID_LAYERS, CheckResult, LoreObjection
from .normalize import fold_diacritics, normalize_line

__all__ = [
    "CITATION_GATE_RULE_ID",
    "VALID_CHECK_MODES",
    "build_evidence_packet",
    "check_lore",
    "validate_judge_response",
]

VALID_CHECK_MODES = frozenset({"deterministic", "hybrid"})
CITATION_GATE_RULE_ID = "rule.judge_objections_must_cite_valid_db_ids"
CITATION_GATE_REF = f"rule:{CITATION_GATE_RULE_ID}"

_KNOWING_STATES = frozenset({"knows", "witnessed"})
_BELIEF_BUCKET_STATES = frozenset({"knows", "witnessed", "suspects", "believes_false"})
_DISALLOWED_DEFAULT_STATES = frozenset({"unaware", "believes_false", "forgot"})
_FTS_TOKEN_RE = re.compile(r"[^\w]+", re.UNICODE)
_ASCII_WORD_RE = re.compile(r"^[a-z]{3,}$")
_STOPWORDS = frozenset(
    {
        "the", "and", "for", "that", "this", "with", "from", "have", "will", "would",
        "there", "their", "what", "when", "where", "which", "about", "after", "again",
        "here", "into", "over", "just", "still", "even", "very", "more", "some", "such",
        "all", "but", "not", "you", "your", "are", "was", "were", "has", "had", "been",
        "can", "did", "does", "her", "his", "she", "him", "they", "them", "our", "out",
    }
)


def _rows(con: sqlite3.Connection, sql: str, params: Sequence[Any] = ()) -> list[dict[str, Any]]:
    cur = con.execute(sql, params)
    cols = [d[0] for d in (cur.description or ())]
    return [dict(zip(cols, row)) for row in cur.fetchall()]


def _one(con: sqlite3.Connection, sql: str, params: Sequence[Any] = ()) -> dict[str, Any] | None:
    items = _rows(con, sql, params)
    return items[0] if items else None


def _load_json(raw: Any, default: Any) -> Any:
    if isinstance(raw, (dict, list)):
        return raw
    if not raw:
        return default
    try:
        return json.loads(raw)
    except (TypeError, json.JSONDecodeError):
        return default


def _has_latin_diacritic(text: str) -> bool:
    if any(ord(ch) >= 0x3000 for ch in text):
        return False
    return fold_diacritics(text) != text


def _compile_word_pattern(term: str, *, case_sensitive: bool, word_boundary: bool, inflect: bool = False) -> re.Pattern[str]:
    escaped = re.escape(term)
    if inflect and _ASCII_WORD_RE.match(term):
        escaped = f"{escaped}(?:s|es|ed|ing)?"
    expr = rf"(?<!\w){escaped}(?!\w)" if word_boundary else escaped
    flags = 0 if case_sensitive else re.IGNORECASE
    return re.compile(expr, flags)


def _citation_exists(con: sqlite3.Connection, citation: str) -> bool:
    if ":" not in citation:
        return False
    prefix, ident = citation.split(":", 1)
    tag = prefix + ":"
    if not ident or tag not in VALID_CITATION_PREFIXES:
        return False
    table_col = {
        "line:": ("line", "line_id"),
        "fact:": ("fact", "fact_id"),
        "beat:": ("beat", "beat_id"),
        "rule:": ("lore_constraint", "constraint_id"),
        "src:": ("source", "source_id"),
        "flag:": ("flag", "flag_id"),
        "entity:": ("entity", "entity_id"),
    }
    if tag == "knowledge:":
        try:
            kid = int(ident)
        except ValueError:
            return False
        if kid <= 0:
            return False
        return con.execute("SELECT 1 FROM knowledge WHERE knowledge_id = ?", (kid,)).fetchone() is not None
    spec = table_col.get(tag)
    if spec is None:
        return False
    table, col = spec
    return con.execute(f"SELECT 1 FROM {table} WHERE {col} = ?", (ident,)).fetchone() is not None


def _existing_citations(con: sqlite3.Connection, candidates: Collection[str | None]) -> tuple[str, ...]:
    out = sorted({c for c in candidates if c and _citation_exists(con, c)})
    return tuple(out)


@dataclass(frozen=True)
class _AliasMatch:
    entity_id: str
    alias_text: str
    matched_text: str
    alias_kind: str
    forbidden_in_us: bool
    forbidden_in_jp: bool
    case_sensitive: bool
    word_boundary: bool
    homograph_warning: bool


@dataclass
class _DbContext:
    beat: dict[str, Any]
    reach_ancestors: set[str]
    active_ancestors: set[str]
    unlocked_optional_beats: set[str]
    effective_flags: set[str]
    optional_beat_flags: dict[str, set[str]]
    entities: dict[str, dict[str, Any]]
    aliases: list[dict[str, Any]]
    constraints: list[dict[str, Any]]
    facts: dict[str, dict[str, Any]]
    target_line: dict[str, Any] | None


def _load_context(
    con: sqlite3.Connection,
    *,
    beat_id: str,
    flags_set: Sequence[str],
    target_line_id: str | None,
) -> _DbContext:
    beat = _one(con, "SELECT * FROM beat WHERE beat_id = ?", (beat_id,))
    if beat is None:
        raise ValueError(f"Unknown beat_id: {beat_id!r}")

    reach_ancestors = {
        str(r["ancestor_id"])
        for r in _rows(con, "SELECT ancestor_id FROM v_beat_reach WHERE descendant_id = ?", (beat_id,))
    }

    effective_flags = {str(f) for f in flags_set if f}
    target_line: dict[str, Any] | None = None
    if target_line_id:
        target_line = _one(con, "SELECT * FROM line WHERE line_id = ?", (target_line_id,))
        for r in _rows(
            con,
            "SELECT flag_id FROM line_flag WHERE line_id = ? AND polarity = 1",
            (target_line_id,),
        ):
            effective_flags.add(str(r["flag_id"]))

    # Gather guard flags for each optional beat from beat.entry_flag_id, beat_flag, and knowledge.
    optional_beat_flags: dict[str, set[str]] = {}
    for r in _rows(con, "SELECT beat_id, entry_flag_id FROM beat WHERE is_optional = 1 ORDER BY beat_id"):
        bid = str(r["beat_id"])
        s = optional_beat_flags.setdefault(bid, set())
        if r["entry_flag_id"]:
            s.add(str(r["entry_flag_id"]))
    for r in _rows(
        con,
        "SELECT beat_id, flag_id FROM beat_flag WHERE role IN ('entry_set', 'required_set') ORDER BY beat_id, flag_id",
    ):
        optional_beat_flags.setdefault(str(r["beat_id"]), set()).add(str(r["flag_id"]))
    for r in _rows(
        con,
        "SELECT since_beat_id, required_flag_id FROM knowledge WHERE required_flag_id IS NOT NULL ORDER BY knowledge_id",
    ):
        optional_beat_flags.setdefault(str(r["since_beat_id"]), set()).add(str(r["required_flag_id"]))

    unlocked_optional: set[str] = set()
    for opt_id, req_flags in sorted(optional_beat_flags.items()):
        if opt_id in reach_ancestors:
            continue
        if req_flags and (req_flags & effective_flags):
            unlocked_optional.add(opt_id)

    active_ancestors = set(reach_ancestors)
    for opt_id in sorted(unlocked_optional):
        active_ancestors.add(opt_id)
        for r in _rows(con, "SELECT ancestor_id FROM v_beat_reach WHERE descendant_id = ?", (opt_id,)):
            active_ancestors.add(str(r["ancestor_id"]))

    entities = {str(r["entity_id"]): r for r in _rows(con, "SELECT * FROM entity ORDER BY entity_id")}
    aliases = _rows(con, "SELECT * FROM alias ORDER BY entity_id, text, alias_kind")
    constraints = _rows(con, "SELECT * FROM lore_constraint ORDER BY constraint_id")
    facts = {str(r["fact_id"]): r for r in _rows(con, "SELECT * FROM fact ORDER BY fact_id")}

    return _DbContext(
        beat=beat,
        reach_ancestors=reach_ancestors,
        active_ancestors=active_ancestors,
        unlocked_optional_beats=unlocked_optional,
        effective_flags=effective_flags,
        optional_beat_flags=optional_beat_flags,
        entities=entities,
        aliases=aliases,
        constraints=constraints,
        facts=facts,
        target_line=target_line,
    )


def _scan_aliases(
    plain_text: str,
    folded_text: str,
    aliases: Sequence[dict[str, Any]],
) -> list[_AliasMatch]:
    # Prevent diacritic-folded regional aliases from falsely matching canonical
    # non-forbidden ASCII spellings.
    non_forbidden_us_folded = {
        fold_diacritics(str(a["text"])).casefold()
        for a in aliases
        if not a["forbidden_in_us"] and not any(ord(c) >= 0x3000 for c in str(a["text"]))
    }
    non_forbidden_jp_folded = {
        fold_diacritics(str(a["text"])).casefold()
        for a in aliases
        if not a["forbidden_in_jp"] and not any(ord(c) >= 0x3000 for c in str(a["text"]))
    }

    matches: list[_AliasMatch] = []
    seen: set[tuple[str, str, str]] = set()
    for a in aliases:
        text = str(a["text"])
        if not text:
            continue
        cs = bool(a["case_sensitive"])
        wb = bool(a["word_boundary"])
        pat = _compile_word_pattern(text, case_sensitive=cs, word_boundary=wb)
        m = pat.search(plain_text)
        matched_str: str | None = m.group(0) if m is not None else None

        if matched_str is None and _has_latin_diacritic(text):
            f_alias = fold_diacritics(text)
            f_key = f_alias.casefold()
            collides = (bool(a["forbidden_in_us"]) and f_key in non_forbidden_us_folded) or (
                bool(a["forbidden_in_jp"]) and f_key in non_forbidden_jp_folded
            )
            if not collides:
                f_pat = _compile_word_pattern(f_alias, case_sensitive=cs, word_boundary=wb)
                fm = f_pat.search(folded_text)
                if fm is not None:
                    matched_str = fm.group(0)

        if matched_str is not None:
            key = (str(a["entity_id"]), text, str(a["alias_kind"]))
            if key not in seen:
                seen.add(key)
                matches.append(
                    _AliasMatch(
                        entity_id=str(a["entity_id"]),
                        alias_text=text,
                        matched_text=matched_str,
                        alias_kind=str(a["alias_kind"]),
                        forbidden_in_us=bool(a["forbidden_in_us"]),
                        forbidden_in_jp=bool(a["forbidden_in_jp"]),
                        case_sensitive=cs,
                        word_boundary=wb,
                        homograph_warning=bool(a["homograph_warning"]),
                    )
                )
    return matches


def _is_proper_noun_homograph_hit(m: _AliasMatch) -> bool:
    if not m.homograph_warning:
        return True
    if m.case_sensitive:
        return True
    # For case-insensitive homographs (e.g. 'Teapot', 'comet', 'flute'), require uppercase start.
    return bool(m.matched_text) and unicodedata.category(m.matched_text[0]) == "Lu"


def _active_knowledge_for(
    con: sqlite3.Connection,
    entity_id: str,
    ctx: _DbContext,
) -> list[dict[str, Any]]:
    rows = _rows(
        con,
        "SELECT * FROM knowledge WHERE entity_id = ? ORDER BY fact_id, knowledge_id",
        (entity_id,),
    )
    active: list[dict[str, Any]] = []
    for r in rows:
        since_b = str(r["since_beat_id"])
        until_b = str(r["until_beat_id"]) if r["until_beat_id"] is not None else None
        req_flag = str(r["required_flag_id"]) if r["required_flag_id"] is not None else None
        if since_b not in ctx.active_ancestors:
            continue
        if req_flag is not None and req_flag not in ctx.effective_flags:
            continue
        if until_b is not None and until_b in ctx.active_ancestors:
            continue
        active.append(r)
    return active


def _effective_severity(rule: dict[str, Any], layer: str) -> str | None:
    policy = _load_json(rule.get("layer_policy_json"), {})
    val = policy.get(layer) if isinstance(policy, dict) else None
    if val == "off":
        return None
    if val in ("error", "warn"):
        return str(val)
    base = str(rule.get("severity", "warn"))
    return base if base in ("error", "warn") else "warn"


def _match_term(term: str, plain_text: str, folded_text: str, *, inflect: bool = False) -> str | None:
    if not term:
        return None
    # Keep short all-caps acronyms (XP/MP/HP/GPS) case-sensitive.
    cs = len(term) <= 3 and term.isupper()
    pat = _compile_word_pattern(term, case_sensitive=cs, word_boundary=True, inflect=inflect)
    m = pat.search(plain_text)
    if m is not None:
        return m.group(0)
    if not any(ord(c) >= 0x3000 for c in term):
        f_term = fold_diacritics(term)
        f_pat = _compile_word_pattern(f_term, case_sensitive=cs, word_boundary=True, inflect=inflect)
        fm = f_pat.search(folded_text)
        if fm is not None:
            return fm.group(0)
    return None


def _run_stage1(
    con: sqlite3.Connection,
    ctx: _DbContext,
    *,
    plain_text: str,
    folded_text: str,
    color_tags: tuple[int, ...],
    voice_tags: tuple[int, ...],
    alias_matches: Sequence[_AliasMatch],
    speaker_id: str | None,
    listener_ids: Sequence[str],
    layer: str,
    target_line_id: str | None,
) -> tuple[list[LoreObjection], list[LoreObjection]]:
    """Return ``(hard_or_det_objections, hybrid_candidate_warnings)``."""
    det_objections: list[LoreObjection] = []
    hybrid_candidates: list[LoreObjection] = []
    beat_id = str(ctx.beat["beat_id"])

    speaker_knowledge = _active_knowledge_for(con, speaker_id, ctx) if speaker_id else []
    speaker_state_by_fact = {str(k["fact_id"]): k for k in speaker_knowledge}
    public_knowledge = _active_knowledge_for(con, "concept.public_common", ctx)
    public_state_by_fact = {str(k["fact_id"]): k for k in public_knowledge}

    def src_ref(rule: dict[str, Any]) -> str | None:
        sid = rule.get("source_id")
        return f"src:{sid}" if sid else None

    for rule in ctx.constraints:
        rid = str(rule["constraint_id"])
        rkind = str(rule["rule_kind"])
        sev = _effective_severity(rule, layer)
        if sev is None:
            continue
        payload = _load_json(rule.get("payload_json"), {})
        if not isinstance(payload, dict):
            payload = {}
        rref = f"rule:{rid}"

        if rkind == "alias_scan_forbidden":
            # Single-term variant (e.g. rule.no_karen_typo_propagation).
            if "term" in payload:
                excluded = set(payload.get("excluded_vanilla_line_ids", ()))
                if target_line_id and target_line_id in excluded:
                    continue
                term = str(payload["term"])
                if _compile_word_pattern(term, case_sensitive=True, word_boundary=True).search(plain_text):
                    cites = [rref, src_ref(rule)]
                    for lid in sorted(excluded):
                        cites.append(f"line:{lid}")
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            f"Forbidden leftover term {term!r} found under layer {layer!r}.",
                            _existing_citations(con, cites),
                        )
                    )
                continue

            for m in alias_matches:
                is_bad = (
                    (layer == "surface_us" and m.forbidden_in_us)
                    or (layer == "canon_jp" and m.forbidden_in_jp)
                    or (layer == "both" and (m.forbidden_in_us or m.forbidden_in_jp))
                )
                if not is_bad:
                    continue
                det_objections.append(
                    LoreObjection(
                        sev,
                        rid,
                        (
                            f"Alias leak {m.matched_text!r} ({m.alias_kind} for {m.entity_id}) "
                            f"is disallowed under layer {layer!r}."
                        ),
                        _existing_citations(con, (rref, f"entity:{m.entity_id}", src_ref(rule))),
                    )
                )

        elif rkind == "alias_scan_guide_only":
            kinds = set(payload.get("alias_kinds", ()))
            for m in alias_matches:
                if m.alias_kind in kinds:
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            (
                                f"Guide-only alias {m.matched_text!r} ({m.alias_kind} for "
                                f"{m.entity_id}) does not appear in vanilla dialogue."
                            ),
                            _existing_citations(con, (rref, f"entity:{m.entity_id}", src_ref(rule))),
                        )
                    )

        elif rkind == "alias_scan_preferred":
            for pair in payload.get("preferred_pairs", ()):
                if not isinstance(pair, (list, tuple)) or len(pair) != 2:
                    continue
                pref, alt = str(pair[0]), str(pair[1])
                hit = _match_term(alt, plain_text, folded_text)
                if hit is not None:
                    ent_cites = [
                        f"entity:{a['entity_id']}"
                        for a in ctx.aliases
                        if str(a["text"]).casefold() in (pref.casefold(), alt.casefold())
                    ]
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            f"Prefer {pref!r} over {hit!r} under layer {layer!r}.",
                            _existing_citations(con, (rref, src_ref(rule), *ent_cites)),
                        )
                    )

        elif rkind in ("term_blocklist", "term_blocklist_except_beats", "term_register_scan"):
            if rkind == "term_blocklist_except_beats":
                if beat_id in set(payload.get("exempt_beats", ())):
                    continue
            inflect = rkind == "term_blocklist_except_beats"
            fact_id = payload.get("fact_id")
            for term in payload.get("terms", ()):
                hit = _match_term(str(term), plain_text, folded_text, inflect=inflect)
                if hit is not None:
                    cites: list[str | None] = [rref, src_ref(rule)]
                    if fact_id:
                        cites.append(f"fact:{fact_id}")
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            f"Term {hit!r} violates {rid} (layer={layer}).",
                            _existing_citations(con, cites),
                        )
                    )

        elif rkind == "public_secret_term_guard":
            fact_id = str(payload.get("fact_id", ""))
            public_knower = str(payload.get("public_knower", "concept.public_common"))
            exempt_speakers = {str(s) for s in payload.get("exempt_speakers", ())}
            # Meta-knowers (other than public_knower) and explicitly exempt speakers
            # may reference secret terms without raising an epistemic leak objection.
            speaker_ent = ctx.entities.get(speaker_id) if speaker_id else None
            is_narrator = (
                speaker_id is not None
                and speaker_id != public_knower
                and speaker_ent is not None
                and bool(speaker_ent.get("is_meta_knower"))
            )
            knows_secret = is_narrator or (speaker_id in exempt_speakers)
            if not knows_secret and speaker_id and speaker_id != public_knower:
                krow = speaker_state_by_fact.get(fact_id)
                if krow is not None and str(krow["state"]) in _KNOWING_STATES:
                    knows_secret = True
            if knows_secret:
                continue
            for term in payload.get("terms", ()):
                hit = _match_term(str(term), plain_text, folded_text)
                if hit is not None:
                    cites = [rref, f"beat:{beat_id}", src_ref(rule)]
                    if fact_id:
                        cites.append(f"fact:{fact_id}")
                    if speaker_id:
                        cites.append(f"entity:{speaker_id}")
                    krow = speaker_state_by_fact.get(fact_id) or public_state_by_fact.get(fact_id)
                    if krow is not None:
                        cites.append(f"knowledge:{krow['knowledge_id']}")
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            (
                                f"Speaker {speaker_id or public_knower!r} cannot refer to secret "
                                f"term {hit!r} at {beat_id}."
                            ),
                            _existing_citations(con, cites),
                        )
                    )

        elif rkind == "entity_intro_before_beat":
            exempt_kinds = set(payload.get("exempt_kinds", ()))
            respect_hw = bool(payload.get("respect_homograph_warning", True))
            flagged_entities: set[str] = set()
            for m in alias_matches:
                ent = ctx.entities.get(m.entity_id)
                if ent is None or m.entity_id in flagged_entities:
                    continue
                if str(ent["kind"]) in exempt_kinds:
                    continue
                if respect_hw and not _is_proper_noun_homograph_hit(m):
                    continue
                intro = ent.get("introduced_beat_id")
                if not intro:
                    continue
                intro_s = str(intro)
                if intro_s not in ctx.active_ancestors:
                    flagged_entities.add(m.entity_id)
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            (
                                f"Entity {m.entity_id} (matched {m.matched_text!r}) is not "
                                f"introduced until {intro_s} (not reachable at {beat_id})."
                            ),
                            _existing_citations(
                                con, (rref, f"entity:{m.entity_id}", f"beat:{intro_s}", f"beat:{beat_id}")
                            ),
                        )
                    )

        elif rkind == "optional_flag_precondition":
            opt_beats = [str(b) for b in payload.get("optional_beats", ())]
            for opt_id in opt_beats:
                if opt_id in ctx.reach_ancestors or opt_id in ctx.unlocked_optional_beats:
                    continue
                req_flags = sorted(ctx.optional_beat_flags.get(opt_id, set()))
                flagged_eids: set[str] = set()
                for m in alias_matches:
                    ent = ctx.entities.get(m.entity_id)
                    if ent is None or m.entity_id in flagged_eids:
                        continue
                    if str(ent["kind"]) == "concept":
                        continue
                    if not _is_proper_noun_homograph_hit(m):
                        continue
                    if str(ent.get("introduced_beat_id") or "") == opt_id:
                        flagged_eids.add(m.entity_id)
                        cites = [rref, f"beat:{opt_id}", f"beat:{beat_id}", f"entity:{m.entity_id}"]
                        for fid in req_flags:
                            cites.append(f"flag:{fid}")
                        det_objections.append(
                            LoreObjection(
                                sev,
                                rid,
                                (
                                    f"Reference to {m.entity_id} requires optional beat {opt_id} "
                                    f"flag guard ({req_flags or ['<none>']}) in flags_set."
                                ),
                                _existing_citations(con, cites),
                            )
                        )

        elif rkind == "party_presence_guard":
            tracked = set(payload.get("tracked_companions", ()))
            check_intro = bool(payload.get("check_intro_beat", True))
            check_depart = bool(payload.get("check_depart_beat", True))
            allow_revisit = bool(payload.get("allow_revisit_at_depart_location", True))
            participants: list[tuple[str, str]] = []
            if speaker_id:
                participants.append(("speaker", speaker_id))
            for lid in listener_ids:
                participants.append(("listener", str(lid)))
            seen_part: set[tuple[str, str]] = set()
            for role, pid in participants:
                if pid not in tracked or (role, pid) in seen_part:
                    continue
                seen_part.add((role, pid))
                ent = ctx.entities.get(pid)
                if ent is None:
                    continue
                intro = ent.get("introduced_beat_id")
                if check_intro and intro and str(intro) not in ctx.active_ancestors:
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            f"Companion {pid} cannot be {role} before introduction at {intro}.",
                            _existing_citations(
                                con, (rref, f"entity:{pid}", f"beat:{intro}", f"beat:{beat_id}")
                            ),
                        )
                    )
                depart = ent.get("depart_beat_id")
                if check_depart and depart:
                    dep_s = str(depart)
                    if dep_s != beat_id and dep_s in ctx.active_ancestors:
                        if allow_revisit and ctx.target_line and ctx.target_line.get("map_id") is not None:
                            dep_beat = _one(con, "SELECT map_id, verified_maps_json FROM beat WHERE beat_id = ?", (dep_s,))
                            if dep_beat is not None:
                                dep_maps = set(_load_json(dep_beat.get("verified_maps_json"), []))
                                if dep_beat.get("map_id") is not None:
                                    dep_maps.add(dep_beat["map_id"])
                                if ctx.target_line["map_id"] in dep_maps:
                                    continue
                        det_objections.append(
                            LoreObjection(
                                sev,
                                rid,
                                f"Companion {pid} departed at {dep_s} and cannot be {role} at {beat_id}.",
                                _existing_citations(
                                    con, (rref, f"entity:{pid}", f"beat:{dep_s}", f"beat:{beat_id}")
                                ),
                            )
                        )

        elif rkind == "entity_blocklist":
            forbidden_e = set(payload.get("forbidden_entities", ()))
            restricted_e = set(payload.get("restricted_entities", ()))
            for m in alias_matches:
                if not _is_proper_noun_homograph_hit(m):
                    continue
                if m.entity_id in forbidden_e:
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            f"Forbidden external-universe entity {m.entity_id} (matched {m.matched_text!r}).",
                            _existing_citations(con, (rref, f"entity:{m.entity_id}", src_ref(rule))),
                        )
                    )
                elif m.entity_id in restricted_e:
                    r_sev = sev if m.alias_kind == "forbidden_leak" else "warn"
                    det_objections.append(
                        LoreObjection(
                            r_sev,
                            rid,
                            f"Restricted trilogy reference {m.entity_id} (matched {m.matched_text!r}).",
                            _existing_citations(con, (rref, f"entity:{m.entity_id}", src_ref(rule))),
                        )
                    )

        elif rkind == "markup_tag_check":
            allowed_colors = {int(v) for v in payload.get("allowed_colors", ())}
            allowed_voices = {int(v) for v in payload.get("allowed_voices", ())}
            for cv in color_tags:
                if cv not in allowed_colors:
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            f"Unexpected {{color:{cv}}} (allowed: {sorted(allowed_colors)}).",
                            _existing_citations(con, (rref, src_ref(rule))),
                        )
                    )
            for vv in voice_tags:
                if vv not in allowed_voices:
                    det_objections.append(
                        LoreObjection(
                            sev,
                            rid,
                            f"Unexpected {{voice:{vv}}} (allowed: {sorted(allowed_voices)}).",
                            _existing_citations(con, (rref, src_ref(rule))),
                        )
                    )
            if speaker_id:
                style = _one(con, "SELECT color_tags_json, voice_tags_json FROM style WHERE entity_id = ?", (speaker_id,))
                if style is not None:
                    s_colors = {int(v) for v in _load_json(style.get("color_tags_json"), [])}
                    s_voices = {int(v) for v in _load_json(style.get("voice_tags_json"), [])}
                    for cv in color_tags:
                        if s_colors and cv not in s_colors:
                            det_objections.append(
                                LoreObjection(
                                    sev,
                                    rid,
                                    f"{{color:{cv}}} mismatches {speaker_id} style colors {sorted(s_colors)}.",
                                    _existing_citations(con, (rref, f"entity:{speaker_id}", src_ref(rule))),
                                )
                            )
                    for vv in voice_tags:
                        if s_voices and vv not in s_voices:
                            det_objections.append(
                                LoreObjection(
                                    sev,
                                    rid,
                                    f"{{voice:{vv}}} mismatches {speaker_id} style voices {sorted(s_voices)}.",
                                    _existing_citations(con, (rref, f"entity:{speaker_id}", src_ref(rule))),
                                )
                            )

        elif rkind == "death_beat_guard":
            # Stage-1 candidate warning so Stage 3 judge can clear memory/spirit/false-belief
            # framing (e.g. eval.05) or escalate live depiction (e.g. eval.10) to error.
            tracked = set(payload.get("tracked_entities", ()))
            flagged: set[str] = set()
            for m in alias_matches:
                if m.entity_id not in tracked or m.entity_id in flagged:
                    continue
                if not _is_proper_noun_homograph_hit(m):
                    continue
                ent = ctx.entities.get(m.entity_id)
                if ent is None or not ent.get("death_beat_id"):
                    continue
                d_beat = str(ent["death_beat_id"])
                if d_beat in ctx.active_ancestors:
                    flagged.add(m.entity_id)
                    cites = [rref, f"entity:{m.entity_id}", f"beat:{d_beat}", f"beat:{beat_id}"]
                    for f in ctx.facts.values():
                        if f.get("subject_entity_id") == m.entity_id and f.get("category") == "mortality":
                            cites.append(f"fact:{f['fact_id']}")
                    hybrid_candidates.append(
                        LoreObjection(
                            "warn",
                            rid,
                            (
                                f"Candidate: deceased entity {m.entity_id} (died {d_beat}) "
                                f"mentioned at {beat_id}; verify memory/spirit/false-belief framing."
                            ),
                            _existing_citations(con, cites),
                        )
                    )

        elif rkind == "knowledge_state_check":
            disallowed = set(payload.get("disallowed_states", _DISALLOWED_DEFAULT_STATES))
            if not speaker_id:
                continue
            matched_eids = {
                m.entity_id for m in alias_matches if _is_proper_noun_homograph_hit(m) and not m.homograph_warning
            }
            for krow in speaker_knowledge:
                state = str(krow["state"])
                if state not in disallowed:
                    continue
                fid = str(krow["fact_id"])
                fact = ctx.facts.get(fid)
                if fact is None:
                    continue
                subj = fact.get("subject_entity_id")
                if not subj or str(subj) == speaker_id or str(subj) not in matched_eids:
                    continue
                cites = [
                    rref,
                    f"entity:{speaker_id}",
                    f"entity:{subj}",
                    f"fact:{fid}",
                    f"knowledge:{krow['knowledge_id']}",
                    f"beat:{beat_id}",
                ]
                hybrid_candidates.append(
                    LoreObjection(
                        "warn",
                        rid,
                        (
                            f"Candidate: {speaker_id} has state={state!r} on {fid} at {beat_id} "
                            f"while mentioning {subj}; verify draft does not leak restricted fact."
                        ),
                        _existing_citations(con, cites),
                    )
                )

    return det_objections, hybrid_candidates


def _fetch_relevant_lines(
    con: sqlite3.Connection,
    ctx: _DbContext,
    *,
    plain_text: str,
    matched_entities: Sequence[str],
    extra_line_ids: Collection[str],
    limit: int,
) -> list[dict[str, Any]]:
    lines_by_id: dict[str, dict[str, Any]] = {}

    def add_line(row: dict[str, Any], *, privileged: bool) -> None:
        lid = str(row["line_id"])
        if lid in lines_by_id:
            return
        lines_by_id[lid] = {
            "line_id": lid,
            "speaker_entity_id": row.get("speaker_entity_id"),
            "min_beat_id": row.get("min_beat_id"),
            "max_beat_id": row.get("max_beat_id"),
            "plain_text": str(row.get("plain_text") or ""),
            "privileged": privileged,
        }

    for lid in sorted(extra_line_ids):
        row = _one(con, "SELECT * FROM line WHERE line_id = ?", (lid,))
        if row is not None:
            min_b = row.get("min_beat_id")
            priv = bool(min_b and str(min_b) not in ctx.active_ancestors)
            add_line(row, privileged=priv)

    if len(lines_by_id) >= limit:
        return [lines_by_id[k] for k in sorted(lines_by_id)[:limit]]

    for eid in sorted(matched_entities):
        for row in _rows(
            con,
            "SELECT l.* FROM line_entity_mention m JOIN line l ON l.line_id = m.line_id "
            "WHERE m.entity_id = ? AND l.is_empty = 0 ORDER BY l.line_id LIMIT ?",
            (eid, limit),
        ):
            min_b = row.get("min_beat_id")
            if min_b and str(min_b) not in ctx.active_ancestors:
                continue
            add_line(row, privileged=False)
            if len(lines_by_id) >= limit:
                break

    if len(lines_by_id) < limit:
        tokens = [
            tok.lower()
            for tok in _FTS_TOKEN_RE.split(plain_text)
            if len(tok) >= 4 and tok.lower() not in _STOPWORDS
        ]
        uniq_tokens = sorted(set(tokens))[:8]
        if uniq_tokens:
            expr = " OR ".join(f'"{t}"' for t in uniq_tokens)
            try:
                for row in _rows(
                    con,
                    "SELECT l.*, bm25(line_fts) AS rank FROM line_fts "
                    "JOIN line l ON l.rowid = line_fts.rowid "
                    "WHERE line_fts MATCH ? ORDER BY rank ASC, l.line_id ASC LIMIT ?",
                    (expr, limit),
                ):
                    min_b = row.get("min_beat_id")
                    if min_b and str(min_b) not in ctx.active_ancestors:
                        continue
                    add_line(row, privileged=False)
                    if len(lines_by_id) >= limit:
                        break
            except sqlite3.OperationalError:
                pass

    return [lines_by_id[k] for k in sorted(lines_by_id)[:limit]]


def _build_packet_from_ctx(
    con: sqlite3.Connection,
    ctx: _DbContext,
    *,
    plain_text: str,
    alias_matches: Sequence[_AliasMatch],
    speaker_id: str | None,
    listener_ids: Sequence[str],
    layer: str,
    target_line_id: str | None,
    line_limit: int,
) -> dict[str, Any]:
    beat_id = str(ctx.beat["beat_id"])
    allowed: set[str] = {f"beat:{beat_id}", CITATION_GATE_REF}
    for fid in ctx.effective_flags:
        allowed.add(f"flag:{fid}")
    if target_line_id:
        allowed.add(f"line:{target_line_id}")

    aliases_by_entity: dict[str, set[str]] = {}
    for m in alias_matches:
        aliases_by_entity.setdefault(m.entity_id, set()).add(m.matched_text)
    focus_eids = set(aliases_by_entity.keys())
    if speaker_id:
        focus_eids.add(speaker_id)
    for lid in listener_ids:
        focus_eids.add(str(lid))

    matched_entities: list[dict[str, Any]] = []
    for eid in sorted(focus_eids):
        ent = ctx.entities.get(eid)
        if ent is None:
            continue
        allowed.add(f"entity:{eid}")
        for bcol in ("introduced_beat_id", "death_beat_id", "depart_beat_id"):
            if ent.get(bcol):
                allowed.add(f"beat:{ent[bcol]}")
        d_beat = ent.get("death_beat_id")
        matched_entities.append(
            {
                "entity_id": eid,
                "kind": ent["kind"],
                "surface_us": ent["surface_us"],
                "canon_jp": ent["canon_jp"],
                "introduced_beat_id": ent.get("introduced_beat_id"),
                "death_beat_id": d_beat,
                "depart_beat_id": ent.get("depart_beat_id"),
                "is_deceased": bool(d_beat and str(d_beat) in ctx.active_ancestors),
                "matched_aliases": sorted(aliases_by_entity.get(eid, ())),
            }
        )

    speaker_knowledge = _active_knowledge_for(con, speaker_id, ctx) if speaker_id else []
    believes_or_knows: list[dict[str, Any]] = []
    must_not_know: list[dict[str, Any]] = []
    relevant_fact_ids: set[str] = set()
    extra_line_ids: set[str] = set()
    if target_line_id:
        extra_line_ids.add(target_line_id)

    for k in speaker_knowledge:
        kid = int(k["knowledge_id"])
        fid = str(k["fact_id"])
        state = str(k["state"])
        fact = ctx.facts.get(fid)
        relevant_fact_ids.add(fid)
        allowed.add(f"knowledge:{kid}")
        allowed.add(f"fact:{fid}")
        if k.get("since_beat_id"):
            allowed.add(f"beat:{k['since_beat_id']}")
        if k.get("until_beat_id"):
            allowed.add(f"beat:{k['until_beat_id']}")
        if k.get("required_flag_id"):
            allowed.add(f"flag:{k['required_flag_id']}")
        if k.get("evidence_line_id"):
            extra_line_ids.add(str(k["evidence_line_id"]))
        if state in _BELIEF_BUCKET_STATES:
            entry = {
                "knowledge_id": kid,
                "fact_id": fid,
                "state": state,
                "since_beat_id": k["since_beat_id"],
                "until_beat_id": k.get("until_beat_id"),
                "verified": bool(k["verified"]),
                "false_belief": k.get("false_belief"),
            }
            if state != "believes_false" and fact is not None:
                entry["surface_us"] = fact["surface_us"]
                entry["canon_jp"] = fact["canon_jp"]
            believes_or_knows.append(entry)
        if state in _DISALLOWED_DEFAULT_STATES:
            entry = {
                "knowledge_id": kid,
                "fact_id": fid,
                "state": state,
                "false_belief": k.get("false_belief"),
                "verified": bool(k["verified"]),
            }
            if fact is not None:
                entry["surface_us"] = fact["surface_us"]
                entry["canon_jp"] = fact["canon_jp"]
                entry["source_id"] = fact.get("source_id")
            must_not_know.append(entry)

    # Also include facts tied to focus entities and relevant optional-beat guard flags.
    for f in ctx.facts.values():
        subj = f.get("subject_entity_id")
        if subj and str(subj) in focus_eids:
            relevant_fact_ids.add(str(f["fact_id"]))

    relevant_facts: list[dict[str, Any]] = []
    for fid in sorted(relevant_fact_ids):
        f = ctx.facts.get(fid)
        if f is None:
            continue
        allowed.add(f"fact:{fid}")
        if f.get("source_id"):
            allowed.add(f"src:{f['source_id']}")
        if f.get("established_beat_id"):
            allowed.add(f"beat:{f['established_beat_id']}")
        if f.get("retracted_beat_id"):
            allowed.add(f"beat:{f['retracted_beat_id']}")
        if f.get("subject_entity_id"):
            allowed.add(f"entity:{f['subject_entity_id']}")
        ev_lines = _load_json(f.get("evidence_line_ids_json"), [])
        for lid in ev_lines:
            extra_line_ids.add(str(lid))
        relevant_facts.append(
            {
                "fact_id": fid,
                "subject_entity_id": f.get("subject_entity_id"),
                "category": f["category"],
                "canon_jp": f["canon_jp"],
                "surface_us": f["surface_us"],
                "divergence": f["divergence"],
                "source_tier": f["source_tier"],
                "source_id": f.get("source_id"),
                "verified": bool(f["verified"]),
                "established_beat_id": f.get("established_beat_id"),
                "retracted_beat_id": f.get("retracted_beat_id"),
            }
        )

    relations: list[dict[str, Any]] = []
    if focus_eids:
        placeholders = ",".join("?" for _ in focus_eids)
        ordered = sorted(focus_eids)
        for r in _rows(
            con,
            f"SELECT * FROM entity_relation "
            f"WHERE from_entity_id IN ({placeholders}) OR to_entity_id IN ({placeholders}) "
            f"ORDER BY from_entity_id, relation, to_entity_id",
            ordered + ordered,
        ):
            allowed.add(f"entity:{r['from_entity_id']}")
            allowed.add(f"entity:{r['to_entity_id']}")
            relations.append(
                {
                    "from_entity_id": r["from_entity_id"],
                    "relation": r["relation"],
                    "to_entity_id": r["to_entity_id"],
                    "is_secret": bool(r["is_secret"]),
                    "verified": bool(r["verified"]),
                }
            )

    relevant_rules: list[dict[str, Any]] = []
    for rule in ctx.constraints:
        rid = str(rule["constraint_id"])
        allowed.add(f"rule:{rid}")
        if rule.get("source_id"):
            allowed.add(f"src:{rule['source_id']}")
        relevant_rules.append(
            {
                "constraint_id": rid,
                "check_mode": rule["check_mode"],
                "severity": _effective_severity(rule, layer) or "off",
                "rule_kind": rule["rule_kind"],
                "rationale": rule["rationale"],
            }
        )

    speaker_style = (
        _one(
            con,
            "SELECT style_id, entity_id, tone, formality, pov, speech_patterns, avoid_notes "
            "FROM style WHERE entity_id = ?",
            (speaker_id,),
        )
        if speaker_id
        else None
    )

    lines = _fetch_relevant_lines(
        con,
        ctx,
        plain_text=plain_text,
        matched_entities=sorted(aliases_by_entity.keys()),
        extra_line_ids=extra_line_ids,
        limit=line_limit,
    )
    for ln in lines:
        allowed.add(f"line:{ln['line_id']}")

    for opt_id, req_flags in sorted(ctx.optional_beat_flags.items()):
        allowed.add(f"beat:{opt_id}")
        for fid in req_flags:
            allowed.add(f"flag:{fid}")

    verified_allowed = list(_existing_citations(con, allowed))
    return {
        "beat": {
            "beat_id": beat_id,
            "ord": int(ctx.beat["ord"]),
            "act": int(ctx.beat["act"]),
            "name": ctx.beat["name"],
            "in_world_era": ctx.beat["in_world_era"],
            "is_optional": bool(ctx.beat["is_optional"]),
            "revisitable": bool(ctx.beat["revisitable"]),
            "summary": ctx.beat["summary"],
        },
        "layer": layer,
        "speaker_id": speaker_id,
        "listener_ids": [str(x) for x in listener_ids],
        "flags_set": sorted(ctx.effective_flags),
        "target_line_id": target_line_id,
        "plain_text": plain_text,
        "speaker_style": speaker_style,
        "speaker_believes_or_knows": believes_or_knows,
        "speaker_must_not_know": must_not_know,
        "matched_entities": matched_entities,
        "relations": relations,
        "relevant_facts": relevant_facts,
        "relevant_rules": relevant_rules,
        "relevant_lines": lines,
        "allowed_citations": verified_allowed,
    }


def build_evidence_packet(
    con: sqlite3.Connection,
    *,
    draft_markup: str,
    beat_id: str,
    speaker_id: str | None = None,
    listener_ids: Sequence[str] = (),
    flags_set: Sequence[str] = (),
    layer: str = "surface_us",
    target_line_id: str | None = None,
    line_limit: int = 8,
) -> dict[str, Any]:
    """Build a Stage-2 dual-bucket scoped evidence packet for ``lore.check``."""
    if layer not in VALID_LAYERS:
        raise ValueError(f"Invalid layer {layer!r}; expected one of {sorted(VALID_LAYERS)}.")
    ctx = _load_context(con, beat_id=beat_id, flags_set=flags_set, target_line_id=target_line_id)
    norm = normalize_line(draft_markup, "")
    folded = fold_diacritics(norm.plain_text)
    matches = _scan_aliases(norm.plain_text, folded, ctx.aliases)
    return _build_packet_from_ctx(
        con,
        ctx,
        plain_text=norm.plain_text,
        alias_matches=matches,
        speaker_id=speaker_id,
        listener_ids=listener_ids,
        layer=layer,
        target_line_id=target_line_id,
        line_limit=line_limit,
    )


def _build_judge_prompt(
    packet: dict[str, Any],
    candidates: Sequence[LoreObjection],
) -> dict[str, Any]:
    system = (
        "You are Kataribe's grounded lore judge. Decompose the draft dialogue into atomic claims "
        "and evaluate them strictly against the supplied evidence packet. Distinguish what the "
        "speaker believes or knows (including false_belief for dramatic irony) from "
        "speaker_must_not_know. Permit memory, spirit, flashback, or false-belief references to "
        "deceased characters; block live-present depiction of deceased characters. Do not issue "
        "hard 'error' blocks solely on verified=false JP nuances. Every objection MUST cite only "
        "exact IDs from allowed_citations; list any Stage-1 hybrid candidate rules cleared by "
        "framing in cleared_rules."
    )
    user_payload = {
        "draft_plain_text": packet["plain_text"],
        "beat_id": packet["beat"]["beat_id"],
        "layer": packet["layer"],
        "speaker_id": packet["speaker_id"],
        "listener_ids": packet["listener_ids"],
        "stage1_hybrid_candidates": [
            {
                "rule": c.rule,
                "message": c.message,
                "citations": list(c.citations),
            }
            for c in candidates
        ],
        "evidence_packet": {
            k: v for k, v in packet.items() if k != "allowed_citations"
        },
        "allowed_citations": packet["allowed_citations"],
    }
    response_schema = {
        "type": "object",
        "properties": {
            "objections": {
                "type": "array",
                "items": {
                    "type": "object",
                    "properties": {
                        "severity": {"type": "string", "enum": ["error", "warn"]},
                        "rule": {"type": "string"},
                        "message": {"type": "string"},
                        "citations": {"type": "array", "items": {"type": "string"}},
                    },
                    "required": ["severity", "rule", "message", "citations"],
                },
            },
            "cleared_rules": {"type": "array", "items": {"type": "string"}},
        },
        "required": ["objections"],
    }
    return {
        "system": system,
        "user": json.dumps(user_payload, sort_keys=True, ensure_ascii=False, indent=2),
        "response_schema": response_schema,
        "evidence_packet": packet,
        "allowed_citations": list(packet["allowed_citations"]),
    }


def validate_judge_response(
    con: sqlite3.Connection,
    judge_response: Mapping[str, Any],
    allowed_citations: Collection[str],
    *,
    allowed_prefixes: Collection[str] = VALID_CITATION_PREFIXES,
) -> tuple[LoreObjection, ...]:
    """Validate Stage-3b judge objections against prefixes, SQLite, and ``allowed_citations``.

    Any objection missing citations or containing a citation failing prefix, DB existence,
    or packet allow-list checks is tagged ``[ungrounded]``, downgraded from ``error`` to
    ``warn``, and annotated with ``rule:rule.judge_objections_must_cite_valid_db_ids``.
    """
    if not isinstance(judge_response, Mapping):
        raise ValueError("judge_response must be a JSON object.")
    raw_items = judge_response.get("objections", ())
    if not isinstance(raw_items, Sequence) or isinstance(raw_items, (str, bytes)):
        raise ValueError("judge_response.objections must be a list.")

    allowed_set = set(allowed_citations)
    prefix_tuple = tuple(sorted(allowed_prefixes))
    gate_exists = _citation_exists(con, CITATION_GATE_REF)
    validated: list[LoreObjection] = []

    for item in raw_items:
        if not isinstance(item, Mapping):
            continue
        raw_sev = str(item.get("severity", "warn")).strip().lower()
        sev = "error" if raw_sev in ("error", "block") else "warn"
        rule = str(item.get("rule", "")).strip() or CITATION_GATE_RULE_ID
        msg = str(item.get("message", "")).strip()
        raw_cites = item.get("citations", ())
        if not isinstance(raw_cites, Sequence) or isinstance(raw_cites, (str, bytes)):
            raw_cites = ()

        valid_cites: list[str] = []
        invalid_cites: list[str] = []
        for raw_c in raw_cites:
            c = str(raw_c).strip()
            if (
                c
                and c.startswith(prefix_tuple)
                and c in allowed_set
                and _citation_exists(con, c)
            ):
                if c not in valid_cites:
                    valid_cites.append(c)
            else:
                invalid_cites.append(c or "<empty>")

        ungrounded = (not valid_cites) or bool(invalid_cites)
        if ungrounded:
            if sev == "error":
                sev = "warn"
            if "[ungrounded]" not in msg:
                detail = (
                    f"invalid/out-of-packet citations: {', '.join(invalid_cites)}"
                    if invalid_cites
                    else "no valid citations provided"
                )
                msg = f"[ungrounded] {msg} ({detail})" if msg else f"[ungrounded] ({detail})"
            if gate_exists and CITATION_GATE_REF not in valid_cites:
                valid_cites.append(CITATION_GATE_REF)

        validated.append(
            LoreObjection(
                severity=sev,
                rule=rule,
                message=msg,
                citations=tuple(sorted(valid_cites)),
            )
        )

    return tuple(validated)


def _extract_cleared_rules(judge_response: Mapping[str, Any]) -> set[str]:
    cleared: set[str] = set()
    for key in ("cleared_rules", "cleared_candidates", "clearances"):
        raw = judge_response.get(key)
        if not isinstance(raw, Sequence) or isinstance(raw, (str, bytes)):
            continue
        for item in raw:
            if isinstance(item, str) and item.strip():
                cleared.add(item.strip())
            elif isinstance(item, Mapping) and item.get("rule"):
                cleared.add(str(item["rule"]).strip())
    return cleared


def _merge_and_sort(objections: Sequence[LoreObjection]) -> tuple[LoreObjection, ...]:
    dedup: dict[tuple[str, str, str], set[str]] = {}
    for o in objections:
        key = (o.severity, o.rule, o.message)
        dedup.setdefault(key, set()).update(o.citations)
    merged = [
        LoreObjection(sev, rule, msg, tuple(sorted(cites)))
        for (sev, rule, msg), cites in dedup.items()
    ]
    merged.sort(key=lambda o: (0 if o.severity == "error" else 1, o.rule, o.message, o.citations))
    return tuple(merged)


def check_lore(
    con: sqlite3.Connection,
    *,
    draft_markup: str,
    beat_id: str,
    target_line_id: str | None = None,
    speaker_id: str | None = None,
    listener_ids: Sequence[str] = (),
    flags_set: Sequence[str] = (),
    layer: str = "surface_us",
    mode: str = "deterministic",
    judge_response: Mapping[str, Any] | None = None,
) -> CheckResult:
    """Run the 5-stage deterministic/hybrid lore check on ``draft_markup``."""
    if layer not in VALID_LAYERS:
        raise ValueError(f"Invalid layer {layer!r}; expected one of {sorted(VALID_LAYERS)}.")
    if mode not in VALID_CHECK_MODES:
        raise ValueError(f"Invalid mode {mode!r}; expected one of {sorted(VALID_CHECK_MODES)}.")

    ctx = _load_context(con, beat_id=beat_id, flags_set=flags_set, target_line_id=target_line_id)

    # Stage 0: normalize draft markup.
    norm = normalize_line(draft_markup, "")
    folded = fold_diacritics(norm.plain_text)
    alias_matches = _scan_aliases(norm.plain_text, folded, ctx.aliases)

    # Stage 1: deterministic SQLite-driven rules + hybrid candidate warnings.
    det_objections, hybrid_candidates = _run_stage1(
        con,
        ctx,
        plain_text=norm.plain_text,
        folded_text=folded,
        color_tags=norm.color_tags,
        voice_tags=norm.voice_tags,
        alias_matches=alias_matches,
        speaker_id=speaker_id,
        listener_ids=listener_ids,
        layer=layer,
        target_line_id=target_line_id,
    )

    judge_prompt: dict[str, Any] | None = None
    all_objections: list[LoreObjection] = list(det_objections)

    if mode == "hybrid":
        packet = _build_packet_from_ctx(
            con,
            ctx,
            plain_text=norm.plain_text,
            alias_matches=alias_matches,
            speaker_id=speaker_id,
            listener_ids=listener_ids,
            layer=layer,
            target_line_id=target_line_id,
            line_limit=8,
        )
        if judge_response is None:
            judge_prompt = _build_judge_prompt(packet, hybrid_candidates)
            all_objections.extend(hybrid_candidates)
        else:
            judge_objs = validate_judge_response(con, judge_response, packet["allowed_citations"])
            cleared = _extract_cleared_rules(judge_response)
            superseded_rules = {o.rule for o in judge_objs}
            for cand in hybrid_candidates:
                if cand.rule in cleared or cand.rule in superseded_rules:
                    continue
                all_objections.append(cand)
            all_objections.extend(judge_objs)
    else:
        all_objections.extend(hybrid_candidates)

    merged = _merge_and_sort(all_objections)
    blocking_count = sum(1 for o in merged if o.severity == "error")
    return CheckResult(
        ok=(blocking_count == 0),
        blocking_count=blocking_count,
        objections=merged,
        judge_prompt=judge_prompt,
    )
