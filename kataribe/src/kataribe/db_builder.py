"""Deterministic SQLite (+ FTS5) canon database builder over Kintsugi IR."""

from __future__ import annotations

import hashlib
import json
import os
import re
import sqlite3
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import CANON_DB_SCHEMA_VERSION, DEFAULT_NAMESPACE, __version__
from .normalize import has_inline_table, normalize_line
from .paths import resolve_paths
from .plugins import (
    DEFAULT_EVENT_FLAG_WRAM_BASE,
    DEFAULT_ROOM_FLAG_WRAM_BASE,
    KataribePluginRegistry,
    format_wram_addr,
)

DB_FORMAT = "kataribe-db/0"
DDL_FILENAME = "canon_db_v0.sql"
EVENT_FLAGS_REL = Path("notes") / "event_flags_and_beats.json"
TEXT_BOX_METRICS_REL = Path("notes") / "text_box_metrics.json"
EVENT_WRAM_BASE = 0x0A00
ROOM_WRAM_BASE = 0x0A80
ROOM_FLAG_COUNT = 256
BANNER_PARENT_ATOM_ID = "table.entity_spawns.data"

VALID_SPEAKER_CONFS = frozenset(
    {"verified", "inferred", "ambiguous", "narrator", "ui", "unknown"}
)
_FLAG_ID_RE = re.compile(r"^flag\.(ev|rm)\.([0-9a-fA-F]{2})\.b([0-7])$")
_RANGE_RE = re.compile(
    r"^\s*(0x[0-9a-fA-F]+|\d+)(?:\s*\.\.\s*(0x[0-9a-fA-F]+|\d+))?"
)
_LEADING_INT_RE = re.compile(r"^\s*(\d+)")


@dataclass(frozen=True)
class BuildReport:
    """Summary returned by :func:`build_canon_db`."""

    out_path: Path
    sha256: str
    size_bytes: int
    counts: dict[str, int]

    def to_dict(self) -> dict[str, Any]:
        return {
            "out_path": str(self.out_path),
            "sha256": self.sha256,
            "size_bytes": self.size_bytes,
            "counts": dict(self.counts),
        }


@dataclass(frozen=True)
class _AtomProv:
    parent_atom_id: str
    rom_offset: int | None
    bus_addr: str | None
    orig_byte_len: int | None


@dataclass(frozen=True)
class _CompiledAlias:
    entity_id: str
    text: str
    case_sensitive: bool
    homograph_warning: bool
    pattern_cs: re.Pattern[str]
    pattern_ci: re.Pattern[str] | None


def _canonical_json(value: Any) -> str:
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def _read_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def _read_optional_json(path: Path) -> Any | None:
    if not path.is_file():
        return None
    return _read_json(path)


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _sha256_schemas_dir(schemas_dir: Path) -> str:
    h = hashlib.sha256()
    files = sorted(
        p
        for p in schemas_dir.iterdir()
        if p.is_file() and p.suffix.lower() in {".sql", ".json"}
    )
    for path in files:
        data = path.read_bytes()
        h.update(path.name.encode("utf-8"))
        h.update(b"\x00")
        h.update(str(len(data)).encode("ascii"))
        h.update(b"\x00")
        h.update(data)
    return h.hexdigest()


def _parse_int(value: Any) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        text = value.strip()
        if not text:
            return None
        return int(text, 0)
    raise ValueError(f"Expected int or numeric string, got {value!r}")


def _parse_map_id(value: Any) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if 0 <= value <= 255 else None
    if isinstance(value, str):
        text = value.strip().lower()
        if not text:
            return None
        if text.startswith("map.0x"):
            mid = int(text[4:], 16)
        elif text.startswith("map."):
            mid = int(text[4:], 16)
        else:
            mid = int(text, 0)
        return mid if 0 <= mid <= 255 else None
    return None


def _parse_flag_bit_index(flag_id: str) -> tuple[str, int] | None:
    match = _FLAG_ID_RE.match(flag_id)
    if not match:
        return None
    prefix, hex_byte, bit_str = match.groups()
    space = "event" if prefix == "ev" else "room"
    return space, int(hex_byte, 16) * 8 + int(bit_str)


def _format_event_flag(
    bit_index: int,
    wram_base: int = DEFAULT_EVENT_FLAG_WRAM_BASE,
) -> tuple[str, int, int, str]:
    byte_offset = bit_index >> 3
    bit = bit_index & 7
    return (
        f"flag.ev.{byte_offset:02x}.b{bit}",
        byte_offset,
        bit,
        format_wram_addr(wram_base, byte_offset),
    )


def _format_room_flag(
    bit_index: int,
    wram_base: int = DEFAULT_ROOM_FLAG_WRAM_BASE,
) -> tuple[str, int, int, str]:
    byte_offset = bit_index >> 3
    bit = bit_index & 7
    return (
        f"flag.rm.{byte_offset:02x}.b{bit}",
        byte_offset,
        bit,
        format_wram_addr(wram_base, byte_offset),
    )


def _parse_range_bounds(entry: dict[str, Any]) -> tuple[int, int] | None:
    if "start_bit" in entry and "end_bit" in entry:
        start = _parse_int(entry["start_bit"])
        end = _parse_int(entry["end_bit"])
        if start is not None and end is not None and start <= end:
            return start, end
    raw = entry.get("range")
    if isinstance(raw, str):
        match = _RANGE_RE.match(raw)
        if match:
            start = int(match.group(1), 0)
            end = int(match.group(2), 0) if match.group(2) is not None else start
            if start <= end:
                return start, end
    return None


def _sorted_unique_strs(record: dict[str, Any], keys: tuple[str, ...]) -> list[str]:
    items: set[str] = set()
    for key in keys:
        vals = record.get(key)
        if isinstance(vals, list):
            for val in vals:
                if val is not None:
                    items.add(str(val))
    return sorted(items)


def _load_sources(con: sqlite3.Connection, data: dict[str, Any] | None) -> set[str]:
    if not data:
        return set()
    rows = []
    valid: set[str] = set()
    for src in sorted(data.get("sources", []), key=lambda s: str(s["source_id"])):
        sid = str(src["source_id"])
        valid.add(sid)
        rows.append(
            (
                sid,
                str(src["title"]),
                str(src["publisher"]),
                str(src["pub_date"]),
                str(src["region"]),
                str(src["language"]),
                str(src["kind"]),
                str(src["tier"]),
                str(src["subtier"]),
                str(src["reliability"]),
                src.get("url"),
                src.get("isbn"),
                str(src.get("notes", "")),
            )
        )
    con.executemany(
        "INSERT INTO source ("
        "  source_id, title, publisher, pub_date, region, language, kind, "
        "  tier, subtier, reliability, url, isbn, notes"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        rows,
    )
    return valid


def _load_maps(
    con: sqlite3.Connection,
    lifted_dir: Path,
) -> tuple[dict[str, str], set[int]]:
    ppu = _read_optional_json(lifted_dir / "tables" / "ppu_presets.json")
    ppu_rec_by_id: dict[str, dict[str, Any]] = {}
    ppu_slot_refs: list[str] = []
    if isinstance(ppu, dict):
        for rec in ppu.get("records", []):
            if isinstance(rec, dict) and "id" in rec:
                ppu_rec_by_id[str(rec["id"])] = rec
        raw_slots = ppu.get("slot_refs", [])
        if isinstance(raw_slots, list):
            ppu_slot_refs = [str(x) for x in raw_slots]

    spawns = _read_optional_json(lifted_dir / "tables" / "entity_spawns.json")
    map_refs: list[str | None] = []
    list_by_id: dict[str, dict[str, Any]] = {}
    banner_to_spawn_list: dict[str, str] = {}
    used_room_flags: set[int] = set()
    if isinstance(spawns, dict):
        raw_refs = spawns.get("map_refs", [])
        if isinstance(raw_refs, list):
            map_refs = [str(x) if x is not None else None for x in raw_refs]
        for lst in sorted(
            spawns.get("lists", []), key=lambda item: str(item.get("id", ""))
        ):
            lid = str(lst["id"])
            list_by_id[lid] = lst
            banner_ref = lst.get("banner_ref")
            if banner_ref:
                banner_to_spawn_list[str(banner_ref)] = lid
            for entry in lst.get("spawns", []):
                rf = _parse_int(entry.get("reward_flag"))
                if rf is not None and 1 <= rf < ROOM_FLAG_COUNT:
                    used_room_flags.add(rf)

    maps_dir = lifted_dir / "maps"
    rows = []
    for mid in range(256):
        bg_mode: int | None = None
        is_mode7 = 0
        map_data = _read_optional_json(maps_dir / f"map_{mid:02x}.json")
        if isinstance(map_data, dict):
            for cmd in map_data.get("commands", []):
                if cmd.get("op") == "set_ppu_preset":
                    preset_id = _parse_int(cmd.get("preset_id"))
                    if preset_id is not None and 0 <= preset_id < len(ppu_slot_refs):
                        preset = ppu_rec_by_id.get(ppu_slot_refs[preset_id])
                        if preset is not None:
                            bg_mode = _parse_int(preset.get("bg_mode"))
                            break
        if bg_mode is not None and (bg_mode & 0x07) == 7:
            is_mode7 = 1
        spawn_list = map_refs[mid] if mid < len(map_refs) else None
        banner_line_id: str | None = None
        if spawn_list and spawn_list in list_by_id:
            raw_banner = list_by_id[spawn_list].get("banner_ref")
            banner_line_id = str(raw_banner) if raw_banner else None
        rows.append(
            (
                mid,
                f"map.{mid:02x}",
                bg_mode,
                is_mode7,
                spawn_list,
                banner_line_id,
                None,
                None,
            )
        )
    con.executemany(
        "INSERT INTO map ("
        "  map_id, map_key, bg_mode, is_mode7, entity_spawn_list, "
        "  banner_line_id, location_entity_id, notes"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        rows,
    )
    return banner_to_spawn_list, used_room_flags


def _load_flags(
    con: sqlite3.Connection,
    ef_data: dict[str, Any] | None,
    used_room_flags: set[int],
    *,
    event_flag_wram_base: int = DEFAULT_EVENT_FLAG_WRAM_BASE,
    room_flag_wram_base: int = DEFAULT_ROOM_FLAG_WRAM_BASE,
) -> set[str]:
    if not ef_data:
        return set()

    flag_rows: dict[str, tuple[Any, ...]] = {}
    event_bits_seen: set[int] = set()

    for rec in sorted(
        ef_data.get("event_flags", []), key=lambda item: int(item["bit_index"])
    ):
        bit_index = int(rec["bit_index"])
        flag_id, byte_offset, bit, wram_addr = _format_event_flag(
            bit_index, event_flag_wram_base
        )
        if "flag_id" in rec:
            flag_id = str(rec["flag_id"])
        writers = _sorted_unique_strs(
            rec, ("set_scripts", "clear_scripts", "core_set_refs", "core_clear_refs")
        )
        readers = _sorted_unique_strs(
            rec,
            (
                "test_scripts",
                "wait_scripts",
                "core_test_refs",
                "core_wait_refs",
                "indirect_refs",
            ),
        )
        first_state = rec.get("first_state")
        flag_rows[flag_id] = (
            flag_id,
            "event",
            byte_offset,
            bit,
            bit_index,
            wram_addr,
            str(rec.get("status", "unknown")),
            str(first_state) if first_state is not None else None,
            _canonical_json(writers),
            _canonical_json(readers),
            str(rec.get("notes") or ""),
        )
        event_bits_seen.add(bit_index)

    def _add_compact_event(bit_index: int, status: str, notes: str) -> None:
        if bit_index in event_bits_seen:
            return
        flag_id, byte_offset, bit, wram_addr = _format_event_flag(
            bit_index, event_flag_wram_base
        )
        flag_rows[flag_id] = (
            flag_id,
            "event",
            byte_offset,
            bit,
            bit_index,
            wram_addr,
            status,
            None,
            "[]",
            "[]",
            notes,
        )
        event_bits_seen.add(bit_index)

    free_ranges = ef_data.get("free_event_flag_ranges")
    if isinstance(free_ranges, dict):
        for tier_name in sorted(free_ranges):
            tier = free_ranges[tier_name]
            if not isinstance(tier, dict):
                continue
            tier_notes = str(tier.get("notes") or "")
            for rng in tier.get("ranges", []):
                if not isinstance(rng, dict):
                    continue
                bounds = _parse_range_bounds(rng)
                if bounds is None:
                    continue
                for bi in range(bounds[0], bounds[1] + 1):
                    _add_compact_event(bi, "free", tier_notes)
            for raw_fid in tier.get("flag_ids", []):
                parsed = _parse_flag_bit_index(str(raw_fid))
                if parsed and parsed[0] == "event":
                    _add_compact_event(parsed[1], "free", tier_notes)
    elif isinstance(free_ranges, list):
        for rng in free_ranges:
            if not isinstance(rng, dict):
                continue
            bounds = _parse_range_bounds(rng)
            if bounds is None:
                continue
            notes = str(rng.get("notes") or rng.get("reason") or "")
            for bi in range(bounds[0], bounds[1] + 1):
                _add_compact_event(bi, "free", notes)

    reserved_ranges = ef_data.get("reserved_event_flag_ranges", [])
    if isinstance(reserved_ranges, list):
        for rng in reserved_ranges:
            if not isinstance(rng, dict):
                continue
            bounds = _parse_range_bounds(rng)
            if bounds is None:
                continue
            reason = str(rng.get("reason") or rng.get("notes") or "")
            for bi in range(bounds[0], bounds[1] + 1):
                _add_compact_event(bi, "reserved", reason)

    for bi in range(ROOM_FLAG_COUNT):
        flag_id, byte_offset, bit, wram_addr = _format_room_flag(
            bi, room_flag_wram_base
        )
        status = "used" if bi in used_room_flags else "unknown"
        flag_rows[flag_id] = (
            flag_id,
            "room",
            byte_offset,
            bit,
            bi,
            wram_addr,
            status,
            None,
            "[]",
            "[]",
            "",
        )

    ordered = [flag_rows[fid] for fid in sorted(flag_rows)]
    con.executemany(
        "INSERT INTO flag ("
        "  flag_id, space, byte_offset, bit, bit_index, wram_addr, "
        "  status, first_state, writers_json, readers_json, notes"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        ordered,
    )
    return set(flag_rows)


def _resolve_beat_ids(
    raw_id: str | None,
    crosswalk: dict[str, list[str]],
    valid_beats: set[str],
) -> list[str]:
    if not raw_id:
        return []
    if raw_id in crosswalk:
        return [cid for cid in crosswalk[raw_id] if cid in valid_beats]
    if raw_id in valid_beats:
        return [raw_id]
    return []


def _load_beats_and_zones(
    con: sqlite3.Connection,
    beats_data: dict[str, Any] | None,
    ef_data: dict[str, Any] | None,
    valid_flags: set[str],
) -> tuple[dict[str, int], dict[str, list[str]], set[str]]:
    raw_crosswalk = ef_data.get("lore_seed_crosswalk", {}) if ef_data else {}
    crosswalk: dict[str, list[str]] = {
        str(k): [str(x) for x in v]
        for k, v in raw_crosswalk.items()
        if isinstance(v, list)
    }

    beat_items = list(beats_data.get("beats", [])) if beats_data else []
    beat_ord = {str(b["beat_id"]): int(b["ord"]) for b in beat_items}
    valid_beats = set(beat_ord)

    canon_entry_flag: dict[str, str] = {}
    canon_primary_map: dict[str, int] = {}
    beat_maps: dict[tuple[str, int], str] = {}
    beat_flags: set[tuple[str, str, str]] = set()

    if ef_data and valid_beats:
        track2_beats = sorted(
            ef_data.get("beats", []),
            key=lambda b: (int(b.get("ord", 0)), str(b.get("beat_id", ""))),
        )
        for tb in track2_beats:
            tb_id = str(tb["beat_id"])
            mapped = _resolve_beat_ids(tb_id, crosswalk, valid_beats)
            if not mapped:
                continue
            entry_fid = tb.get("entry_flag_id")
            if entry_fid is not None:
                entry_fid = str(entry_fid)
                if entry_fid not in valid_flags:
                    entry_fid = None
            primary_mid = _parse_map_id(tb.get("map_id"))
            extra_mids = [
                mid
                for raw in tb.get("map_ids", [])
                if (mid := _parse_map_id(raw)) is not None
            ]
            flags_set = [
                str(fid) for fid in tb.get("flags_set", []) if str(fid) in valid_flags
            ]
            for cid in mapped:
                if entry_fid and cid not in canon_entry_flag:
                    canon_entry_flag[cid] = entry_fid
                if entry_fid:
                    beat_flags.add((cid, entry_fid, "entry_set"))
                for fid in flags_set:
                    if fid != entry_fid:
                        beat_flags.add((cid, fid, "exit_set"))
                if primary_mid is not None:
                    if cid not in canon_primary_map:
                        canon_primary_map[cid] = primary_mid
                    beat_maps[(cid, primary_mid)] = "primary"
                for mid in extra_mids:
                    beat_maps.setdefault((cid, mid), "active")

    beat_rows = []
    for b in sorted(beat_items, key=lambda item: str(item["beat_id"])):
        cid = str(b["beat_id"])
        verified_maps_raw = list(b.get("verified_maps", []))
        verified_mids = [
            mid for raw in verified_maps_raw if (mid := _parse_map_id(raw)) is not None
        ]
        map_id = _parse_map_id(b.get("map_id"))
        if map_id is None and verified_mids:
            map_id = verified_mids[0]
        if map_id is None:
            map_id = canon_primary_map.get(cid)
        if map_id is not None:
            beat_maps[(cid, map_id)] = "primary"
        for mid in verified_mids:
            beat_maps.setdefault((cid, mid), "active")

        raw_entry = b.get("entry_flag_id")
        entry_flag_id = (
            str(raw_entry) if raw_entry and str(raw_entry) in valid_flags else None
        )
        if entry_flag_id is None:
            entry_flag_id = canon_entry_flag.get(cid)

        sample_state = b.get("sample_state")
        beat_rows.append(
            (
                cid,
                int(b["ord"]),
                int(b["act"]),
                str(b["name"]),
                str(b["in_world_era"]),
                int(bool(b.get("is_optional", False))),
                int(bool(b.get("revisitable", False))),
                map_id,
                _canonical_json(verified_maps_raw),
                str(sample_state) if sample_state is not None else None,
                _canonical_json(list(b.get("save_states", []))),
                entry_flag_id,
                _canonical_json(list(b.get("party_present", []))),
                str(b.get("summary", "")),
            )
        )
    con.executemany(
        "INSERT INTO beat ("
        "  beat_id, ord, act, name, in_world_era, is_optional, revisitable, "
        "  map_id, verified_maps_json, sample_state, save_states_json, "
        "  entry_flag_id, party_present_json, summary"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        beat_rows,
    )

    if beats_data:
        edge_rows = [
            (
                str(e["from_beat_id"]),
                str(e["to_beat_id"]),
                str(e.get("edge_kind", "precedes")),
            )
            for e in sorted(
                beats_data.get("edges", []),
                key=lambda item: (str(item["from_beat_id"]), str(item["to_beat_id"])),
            )
        ]
        con.executemany(
            "INSERT INTO beat_edge (from_beat_id, to_beat_id, edge_kind) "
            "VALUES (?, ?, ?)",
            edge_rows,
        )

    con.executemany(
        "INSERT INTO beat_map (beat_id, map_id, role) VALUES (?, ?, ?)",
        [(cid, mid, beat_maps[(cid, mid)]) for cid, mid in sorted(beat_maps)],
    )
    con.executemany(
        "INSERT INTO beat_flag (beat_id, flag_id, role) VALUES (?, ?, ?)",
        sorted(beat_flags),
    )

    valid_zones: set[str] = set()
    if ef_data:
        zone_rows = []
        for z in sorted(
            ef_data.get("extension_zones", []), key=lambda item: str(item["zone_id"])
        ):
            zid = str(z["zone_id"])
            valid_zones.add(zid)
            from_raw = z.get("available_from_beat") or z.get("min_beat_id")
            until_raw = z.get("available_until_beat") or z.get("max_beat_id")
            from_cids = _resolve_beat_ids(
                str(from_raw) if from_raw else None, crosswalk, valid_beats
            )
            until_cids = _resolve_beat_ids(
                str(until_raw) if until_raw else None, crosswalk, valid_beats
            )
            min_beat = (
                min(from_cids, key=lambda c: (beat_ord[c], c)) if from_cids else None
            )
            max_beat = (
                max(until_cids, key=lambda c: (beat_ord[c], c)) if until_cids else None
            )
            raw_fb = z.get("free_flag_budget", 0)
            if isinstance(raw_fb, int) and not isinstance(raw_fb, bool):
                free_flag_budget = raw_fb
            elif isinstance(raw_fb, str):
                match = _LEADING_INT_RE.match(raw_fb)
                free_flag_budget = int(match.group(1)) if match else 0
            else:
                free_flag_budget = 0

            raw_bb = z.get("free_byte_budget", 0)
            if isinstance(raw_bb, int) and not isinstance(raw_bb, bool):
                free_byte_budget = raw_bb
            elif isinstance(raw_bb, dict):
                free_byte_budget = sum(int(v) for v in raw_bb.values())
            else:
                free_byte_budget = 0

            map_ids = sorted(
                mid
                for raw in z.get("map_ids", [])
                if (mid := _parse_map_id(raw)) is not None
            )
            script_ids = sorted(str(s) for s in z.get("script_ids", []))
            zone_rows.append(
                (
                    zid,
                    str(z.get("label") or z.get("name") or zid),
                    _canonical_json(map_ids),
                    _canonical_json(script_ids),
                    min_beat,
                    max_beat,
                    str(z["risk"]),
                    max(0, free_flag_budget),
                    max(0, free_byte_budget),
                    str(z.get("notes") or ""),
                )
            )
        con.executemany(
            "INSERT INTO extension_zone ("
            "  zone_id, name, map_ids_json, script_ids_json, min_beat_id, "
            "  max_beat_id, risk, free_flag_budget, free_byte_budget, notes"
            ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            zone_rows,
        )

    return beat_ord, crosswalk, valid_zones


def _load_entities(
    con: sqlite3.Connection,
    entities_data: dict[str, Any] | None,
    speakers_data: dict[str, Any] | None,
) -> tuple[set[str], list[_CompiledAlias]]:
    by_id: dict[str, dict[str, Any]] = {}
    if entities_data:
        for ent in entities_data.get("entities", []):
            eid = str(ent["entity_id"])
            if eid in by_id:
                raise ValueError(f"Duplicate entity_id in entities_seed: {eid!r}")
            by_id[eid] = ent
    if speakers_data:
        for ent in speakers_data.get("entities_extra", []):
            eid = str(ent["entity_id"])
            if eid in by_id:
                raise ValueError(
                    f"Duplicate entity_id in speakers_seed entities_extra: {eid!r}"
                )
            by_id[eid] = ent

    entity_rows = []
    alias_items: list[tuple[str, str, str, dict[str, Any]]] = []
    for eid in sorted(by_id):
        ent = by_id[eid]
        entity_rows.append(
            (
                eid,
                str(ent["kind"]),
                str(ent["surface_us"]),
                str(ent["canon_jp"]),
                str(ent["canon_jp_gloss"]),
                str(ent.get("divergence", "none")),
                str(ent["source_tier"]),
                str(ent["source_region"]),
                int(bool(ent.get("verified", False))),
                ent.get("introduced_beat_id"),
                ent.get("death_beat_id"),
                ent.get("depart_beat_id"),
                int(bool(ent.get("is_meta_knower", False))),
                str(ent.get("summary", "")),
                str(ent.get("notes") or ""),
            )
        )
        for alias in ent.get("aliases", []):
            alias_items.append(
                (eid, str(alias["text"]), str(alias["alias_kind"]), alias)
            )
    con.executemany(
        "INSERT INTO entity ("
        "  entity_id, kind, surface_us, canon_jp, canon_jp_gloss, divergence, "
        "  source_tier, source_region, verified, introduced_beat_id, "
        "  death_beat_id, depart_beat_id, is_meta_knower, summary, notes"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        entity_rows,
    )

    alias_items.sort(key=lambda item: (item[0], item[1], item[2]))
    alias_rows = []
    mention_specs: dict[tuple[str, str], tuple[bool, bool, bool]] = {}
    for alias_id, (eid, text, alias_kind, alias) in enumerate(alias_items, start=1):
        cs = bool(alias.get("case_sensitive", False))
        wb = bool(alias.get("word_boundary", True))
        hom = bool(alias.get("homograph_warning", False))
        alias_rows.append(
            (
                alias_id,
                eid,
                text,
                alias_kind,
                int(bool(alias.get("is_us_surface", False))),
                int(bool(alias.get("forbidden_in_us", False))),
                int(bool(alias.get("forbidden_in_jp", False))),
                int(cs),
                int(wb),
                int(hom),
                str(alias.get("notes") or ""),
            )
        )
        if text and text != "(none)":
            key = (eid, text)
            prev = mention_specs.get(key)
            if prev is None:
                mention_specs[key] = (cs, wb, hom)
            else:
                mention_specs[key] = (prev[0] and cs, prev[1] or wb, prev[2] or hom)
    con.executemany(
        "INSERT INTO alias ("
        "  alias_id, entity_id, text, alias_kind, is_us_surface, "
        "  forbidden_in_us, forbidden_in_jp, case_sensitive, word_boundary, "
        "  homograph_warning, notes"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        alias_rows,
    )

    if entities_data:
        rel_rows = [
            (
                str(r["from_entity_id"]),
                str(r["relation"]),
                str(r["to_entity_id"]),
                r.get("valid_from_beat"),
                r.get("valid_until_beat"),
                int(bool(r.get("is_secret", False))),
                str(r["source_tier"]),
                int(bool(r.get("verified", False))),
            )
            for r in sorted(
                entities_data.get("relations", []),
                key=lambda item: (
                    str(item["from_entity_id"]),
                    str(item["relation"]),
                    str(item["to_entity_id"]),
                ),
            )
        ]
        con.executemany(
            "INSERT INTO entity_relation ("
            "  from_entity_id, relation, to_entity_id, valid_from_beat, "
            "  valid_until_beat, is_secret, source_tier, verified"
            ") VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            rel_rows,
        )

    compiled: list[_CompiledAlias] = []
    for (eid, text) in sorted(mention_specs):
        cs, wb, hom = mention_specs[(eid, text)]
        escaped = re.escape(text)
        expr = rf"(?<!\w){escaped}(?!\w)" if wb else escaped
        pat_cs = re.compile(expr)
        pat_ci = None if cs else re.compile(expr, re.IGNORECASE)
        compiled.append(
            _CompiledAlias(
                entity_id=eid,
                text=text,
                case_sensitive=cs,
                homograph_warning=hom,
                pattern_cs=pat_cs,
                pattern_ci=pat_ci,
            )
        )
    return set(by_id), compiled


def _load_styles(con: sqlite3.Connection, styles_data: dict[str, Any] | None) -> None:
    if not styles_data:
        return
    rows = []
    for s in sorted(styles_data.get("styles", []), key=lambda item: str(item["style_id"])):
        rows.append(
            (
                str(s["style_id"]),
                str(s["entity_id"]),
                str(s["tone"]),
                str(s["formality"]),
                str(s["sentence_length"]),
                str(s.get("pov", "first_person")),
                str(s["speech_patterns"]),
                str(s["vocabulary_notes"]),
                str(s["avoid_notes"]),
                _canonical_json(list(s.get("color_tags", []))),
                _canonical_json(list(s.get("voice_tags", []))),
                s.get("dict0_preset"),
                _canonical_json(list(s.get("arc_shifts", []))),
                _canonical_json(list(s.get("sample_line_ids", []))),
                _canonical_json(dict(s.get("sample_query", {}))),
            )
        )
    con.executemany(
        "INSERT INTO style ("
        "  style_id, entity_id, tone, formality, sentence_length, pov, "
        "  speech_patterns, vocabulary_notes, avoid_notes, color_tags_json, "
        "  voice_tags_json, dict0_preset, arc_shifts_json, "
        "  sample_line_ids_json, sample_query_json"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        rows,
    )


def _index_provenance(lifted_dir: Path) -> dict[str, _AtomProv]:
    prov = _read_optional_json(lifted_dir / "provenance.json")
    if not isinstance(prov, dict):
        return {}
    out: dict[str, _AtomProv] = {}
    for atom in prov.get("atoms", []):
        codec = str(atom.get("codec") or "")
        if not codec.endswith("text_string"):
            continue
        atom_id = str(atom["id"])
        params = atom.get("codec_params") or {}
        key = str(params.get("key") or atom_id)
        spans = atom.get("spans") or []
        rom_offset = _parse_int(spans[0].get("offset")) if spans else None
        raw_bus = spans[0].get("bus_addr") if spans else None
        bus_addr = str(raw_bus).lower() if raw_bus is not None else None
        orig_len = (
            sum(int(s["length"]) for s in spans if s.get("length") is not None)
            if spans
            else None
        )
        out[key] = _AtomProv(
            parent_atom_id=atom_id,
            rom_offset=rom_offset,
            bus_addr=bus_addr,
            orig_byte_len=orig_len,
        )
    return out


def _index_speakers_seed(
    speakers_data: dict[str, Any] | None,
    valid_entities: set[str],
) -> tuple[
    dict[tuple[str, int | None], tuple[str | None, str]],
    dict[str, tuple[str | None, str]],
]:
    script_map: dict[tuple[str, int | None], tuple[str | None, str]] = {}
    line_map: dict[str, tuple[str | None, str]] = {}
    if not speakers_data:
        return script_map, line_map

    def _validate(raw_eid: Any, raw_conf: Any, ctx: str) -> tuple[str | None, str]:
        eid = str(raw_eid) if raw_eid is not None else None
        if eid is not None and eid not in valid_entities:
            raise ValueError(f"Unknown entity_id {eid!r} in speakers_seed ({ctx})")
        conf = str(raw_conf or "unknown")
        if conf not in VALID_SPEAKER_CONFS:
            raise ValueError(f"Invalid speaker_conf {conf!r} in speakers_seed ({ctx})")
        return eid, conf

    for entry in speakers_data.get("script_speakers", []):
        sid = str(entry["script_id"])
        mid = _parse_map_id(entry.get("map_id"))
        script_map[(sid, mid)] = _validate(
            entry.get("entity_id"), entry.get("speaker_conf"), f"script={sid}"
        )
    for entry in speakers_data.get("line_speakers", []):
        lid = str(entry["line_id"])
        line_map[lid] = _validate(
            entry.get("entity_id"), entry.get("speaker_conf"), f"line={lid}"
        )
    return script_map, line_map


def _compute_logical_roots(
    line_ids: list[str],
    continues_into: dict[str, str],
) -> dict[str, str]:
    preds: dict[str, list[str]] = {}
    for src, dst in continues_into.items():
        preds.setdefault(dst, []).append(src)
    for dst in preds:
        preds[dst].sort()

    roots: dict[str, str] = {}
    for lid in line_ids:
        cur = lid
        seen = {cur}
        while cur in preds:
            nxt = preds[cur][0]
            if nxt in seen or len(seen) >= 64:
                cur = min(seen)
                break
            seen.add(nxt)
            cur = nxt
        roots[lid] = cur
    return roots


def _maybe_run_attribution(
    lifted_dir: Path,
    kb_dir: Path | None,
    include_attribution: bool,
) -> Any | None:
    if not include_attribution:
        return None
    try:
        from . import attribution as _attribution  # type: ignore[attr-defined]
    except ImportError:
        return None
    fn = getattr(_attribution, "attribute_project", None)
    if fn is None:
        return None
    return fn(lifted_dir, kb_dir=kb_dir)


def _load_lines_and_relations(
    con: sqlite3.Connection,
    lifted_dir: Path,
    kb_dir: Path | None,
    *,
    include_attribution: bool,
    banner_to_spawn_list: dict[str, str],
    valid_flags: set[str],
    valid_entities: set[str],
    valid_zones: set[str],
    beat_ord: dict[str, int],
    crosswalk: dict[str, list[str]],
    speakers_data: dict[str, Any] | None,
    compiled_aliases: list[_CompiledAlias],
) -> tuple[set[str], bool]:
    valid_beats = set(beat_ord)
    prov_by_key = _index_provenance(lifted_dir)
    script_speakers, line_speakers = _index_speakers_seed(speakers_data, valid_entities)
    attr_result = _maybe_run_attribution(lifted_dir, kb_dir, include_attribution)
    attr_meta: dict[str, Any] = attr_result.line_meta if attr_result is not None else {}
    unanimous_ref_speaker: dict[str, tuple[str | None, str]] = {}
    if attr_result is not None and script_speakers:
        refs_by_line: dict[str, list[Any]] = {}
        for ref in attr_result.refs:
            refs_by_line.setdefault(str(ref.line_id), []).append(ref)
        for lid, refs in refs_by_line.items():
            resolved: set[tuple[str | None, str]] = set()
            all_matched = True
            for ref in refs:
                rsid = str(ref.script_id)
                rmid = _parse_map_id(ref.map_id)
                hit = (
                    script_speakers.get((rsid, rmid))
                    if rmid is not None
                    else None
                )
                if hit is None:
                    hit = script_speakers.get((rsid, None))
                if hit is None:
                    all_matched = False
                    break
                resolved.add(hit)
            if all_matched and len(resolved) == 1:
                unanimous_ref_speaker[lid] = next(iter(resolved))

    text_dir = lifted_dir / "text"
    parsed_lines: dict[str, dict[str, Any]] = {}
    continues_map: dict[str, str] = {}

    if text_dir.is_dir():
        for path in sorted(text_dir.glob("*.json")):
            if path.name == "dictionaries.json":
                continue
            catalog_path = f"text/{path.name}"
            pool = path.stem
            is_banner_file = path.name == "banners.json"
            data = _read_json(path)
            strings = data.get("strings", {})
            if not isinstance(strings, dict):
                continue
            for line_id, rec in sorted(strings.items()):
                lid = str(line_id)
                if lid in parsed_lines:
                    raise ValueError(f"Duplicate line_id {lid!r} in {catalog_path}")
                markup = str(rec.get("markup", ""))
                preview = str(rec.get("preview", ""))
                norm = normalize_line(markup, preview)
                is_banner = 1 if (is_banner_file or lid.startswith("banner.")) else 0
                raw_term = rec.get("terminator", "none")
                terminator = "none" if raw_term is None else str(raw_term)
                cont = rec.get("continues_into")
                if cont is not None and str(cont):
                    continues_map[lid] = str(cont)

                if is_banner:
                    parent_atom_id: str | None = BANNER_PARENT_ATOM_ID
                    spawn_list_id = banner_to_spawn_list.get(lid)
                    rom_offset = None
                    bus_addr = None
                    orig_byte_len = None
                else:
                    info = prov_by_key.get(lid)
                    parent_atom_id = info.parent_atom_id if info else lid
                    spawn_list_id = None
                    rom_offset = info.rom_offset if info else None
                    bus_addr = info.bus_addr if info else None
                    orig_byte_len = info.orig_byte_len if info else None

                parsed_lines[lid] = {
                    "catalog_path": catalog_path,
                    "pool": pool,
                    "engine": str(rec["engine"]),
                    "terminator": terminator,
                    "is_banner": is_banner,
                    "is_empty": 1 if norm.is_empty else 0,
                    "parent_atom_id": parent_atom_id,
                    "spawn_list_id": spawn_list_id,
                    "rom_offset": rom_offset,
                    "bus_addr": bus_addr,
                    "orig_byte_len": orig_byte_len,
                    "markup": markup,
                    "preview": preview,
                    "plain_text": norm.plain_text,
                    "color_tags_json": _canonical_json(list(norm.color_tags)),
                    "voice_tags_json": _canonical_json(list(norm.voice_tags)),
                    "has_inline_tbl": has_inline_table(markup),
                    "has_jump_or_call": 1 if norm.has_jump_or_call else 0,
                }

    ordered_ids = sorted(parsed_lines)
    valid_lines = set(ordered_ids)
    for src, dst in sorted(continues_map.items()):
        if dst not in valid_lines:
            raise ValueError(f"Line {src!r} continues_into unknown line {dst!r}")
    roots = _compute_logical_roots(ordered_ids, continues_map)

    def _map_attr_beat(raw_beat: str | None, *, pick_min: bool) -> str | None:
        cids = _resolve_beat_ids(raw_beat, crosswalk, valid_beats)
        if not cids:
            return None
        if pick_min:
            return min(cids, key=lambda c: (beat_ord[c], c))
        return max(cids, key=lambda c: (beat_ord[c], c))

    line_rows = []
    non_empty_lines: list[tuple[str, str]] = []
    for lid in ordered_ids:
        item = parsed_lines[lid]
        meta = attr_meta.get(lid)
        map_id: int | None = None
        script_id: str | None = None
        zone_id: str | None = None
        min_beat_id: str | None = None
        max_beat_id: str | None = None
        attr_has_choice = False
        speaker_entity_id: str | None = None
        speaker_conf = "unknown"

        if meta is not None:
            map_id = _parse_map_id(meta.primary_map_id)
            script_id = str(meta.primary_script_id) if meta.primary_script_id else None
            if meta.zone_id and str(meta.zone_id) in valid_zones:
                zone_id = str(meta.zone_id)
            attr_has_choice = bool(meta.has_choice)
            min_beat_id = _map_attr_beat(meta.min_state_beat, pick_min=True)
            max_beat_id = _map_attr_beat(meta.max_state_beat, pick_min=False)
            if meta.speaker_entity_id and str(meta.speaker_entity_id) in valid_entities:
                speaker_entity_id = str(meta.speaker_entity_id)
            raw_conf = str(meta.speaker_conf or "unknown")
            if raw_conf not in VALID_SPEAKER_CONFS:
                raise ValueError(
                    f"Invalid speaker_conf {raw_conf!r} from attribution for {lid!r}"
                )
            speaker_conf = raw_conf

        if lid in line_speakers:
            speaker_entity_id, speaker_conf = line_speakers[lid]
        elif script_id is not None and map_id is not None and (script_id, map_id) in script_speakers:
            speaker_entity_id, speaker_conf = script_speakers[(script_id, map_id)]
        elif script_id is not None and (script_id, None) in script_speakers:
            speaker_entity_id, speaker_conf = script_speakers[(script_id, None)]
        elif lid in unanimous_ref_speaker:
            speaker_entity_id, speaker_conf = unanimous_ref_speaker[lid]

        has_choice = 1 if (item["has_inline_tbl"] or attr_has_choice) else 0
        line_rows.append(
            (
                lid,
                item["catalog_path"],
                item["pool"],
                item["engine"],
                item["terminator"],
                None,  # continues_into updated in pass 2 for self-FK safety
                roots[lid],
                item["is_banner"],
                item["is_empty"],
                item["parent_atom_id"],
                item["spawn_list_id"],
                item["rom_offset"],
                item["bus_addr"],
                item["orig_byte_len"],
                item["markup"],
                item["preview"],
                item["plain_text"],
                "",
                item["color_tags_json"],
                item["voice_tags_json"],
                has_choice,
                item["has_jump_or_call"],
                speaker_entity_id,
                speaker_conf,
                map_id,
                script_id,
                min_beat_id,
                max_beat_id,
                zone_id,
                1,
            )
        )
        if item["is_empty"] == 0:
            non_empty_lines.append((lid, item["plain_text"]))

    # Pass 1: insert all line rows (fires line_ai trigger for FTS5).
    con.executemany(
        "INSERT INTO line ("
        "  line_id, catalog_path, pool, engine, terminator, continues_into, "
        "  logical_root_id, is_banner, is_empty, parent_atom_id, spawn_list_id, "
        "  rom_offset, bus_addr, orig_byte_len, markup, preview, plain_text, "
        "  jp_gloss, color_tags_json, voice_tags_json, has_choice, "
        "  has_jump_or_call, speaker_entity_id, speaker_conf, map_id, script_id, "
        "  min_beat_id, max_beat_id, zone_id, editable"
        ") VALUES ("
        "  ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
        "  ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?"
        ")",
        line_rows,
    )

    # Pass 2: wire continues_into self-FK edges (does not trigger line_au).
    if continues_map:
        con.executemany(
            "UPDATE line SET continues_into = ? WHERE line_id = ?",
            [(continues_map[src], src) for src in sorted(continues_map)],
        )

    # Attribution callsites and flag guards.
    if attr_result is not None:
        ref_id_map: dict[tuple[str, str, str, str], int] = {}
        dedup_refs: dict[tuple[str, str, str, str], Any] = {}
        for ref in sorted(
            attr_result.refs,
            key=lambda r: (
                str(r.line_id),
                str(r.script_id),
                str(r.op_kind),
                str(r.site_snes24 or ""),
            ),
        ):
            lid = str(ref.line_id)
            if lid not in valid_lines:
                continue
            key = (lid, str(ref.script_id), str(ref.op_kind), str(ref.site_snes24 or ""))
            dedup_refs.setdefault(key, ref)

        ref_rows = []
        for ref_id, key in enumerate(sorted(dedup_refs), start=1):
            lid, sid, op_kind, site = key
            ref = dedup_refs[key]
            mid = _parse_map_id(ref.map_id)
            actor: str | None = None
            if ref.actor_entity_id and str(ref.actor_entity_id) in valid_entities:
                actor = str(ref.actor_entity_id)
            elif mid is not None and (sid, mid) in script_speakers:
                actor = script_speakers[(sid, mid)][0]
            elif (sid, None) in script_speakers:
                actor = script_speakers[(sid, None)][0]
            ref_id_map[key] = ref_id
            ref_rows.append((ref_id, lid, mid, sid, op_kind, site, actor, None, None))
        con.executemany(
            "INSERT INTO line_ref ("
            "  ref_id, line_id, map_id, script_id, op_kind, site_snes24, "
            "  actor_entity_id, min_beat_id, max_beat_id"
            ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ref_rows,
        )

        flag_guard_rows: set[tuple[str, int, str, int]] = set()
        for lf in attr_result.flags:
            lid = str(lf.line_id)
            fid = str(lf.flag_id)
            if lid not in valid_lines or fid not in valid_flags:
                continue
            if lf.ref_key is None:
                ref_id = 0
            else:
                sk, ok, site = lf.ref_key
                ref_id = ref_id_map.get((lid, str(sk), str(ok), str(site or "")), 0)
            flag_guard_rows.add((lid, ref_id, fid, int(lf.polarity)))
        con.executemany(
            "INSERT INTO line_flag (line_id, ref_id, flag_id, polarity) "
            "VALUES (?, ?, ?, ?)",
            sorted(flag_guard_rows),
        )

    # Precompute line_entity_mention rows.
    mentions: list[tuple[str, str, str, str]] = []
    for lid, plain_text in non_empty_lines:
        for alias in compiled_aliases:
            if alias.case_sensitive:
                if alias.pattern_cs.search(plain_text) is None:
                    continue
                conf = "ambiguous" if alias.homograph_warning else "exact"
            else:
                assert alias.pattern_ci is not None
                if alias.pattern_ci.search(plain_text) is None:
                    continue
                if alias.homograph_warning:
                    conf = "ambiguous"
                elif alias.pattern_cs.search(plain_text) is not None:
                    conf = "exact"
                else:
                    conf = "case_only"
            mentions.append((lid, alias.entity_id, alias.text, conf))
    # non_empty_lines is sorted by line_id; compiled_aliases by (entity_id, text).
    con.executemany(
        "INSERT INTO line_entity_mention (line_id, entity_id, alias_text, confidence) "
        "VALUES (?, ?, ?, ?)",
        mentions,
    )

    return valid_lines, attr_result is not None


def _load_facts_and_knowledge(
    con: sqlite3.Connection,
    facts_data: dict[str, Any] | None,
    valid_lines: set[str],
    valid_sources: set[str],
    valid_flags: set[str],
) -> None:
    if not facts_data:
        return
    fact_rows = []
    evidence_rows: set[tuple[str, str, str, str]] = set()
    for f in sorted(facts_data.get("facts", []), key=lambda item: str(item["fact_id"])):
        fid = str(f["fact_id"])
        ev_lines = [str(x) for x in f.get("evidence_line_ids", [])]
        source_id = f.get("source_id")
        fact_rows.append(
            (
                fid,
                f.get("subject_entity_id"),
                str(f["category"]),
                str(f["canon_jp"]),
                str(f["surface_us"]),
                str(f.get("divergence", "none")),
                str(f["source_tier"]),
                str(f["source_region"]),
                int(bool(f.get("verified", False))),
                str(f["in_world_era"]),
                f.get("established_beat_id"),
                f.get("retracted_beat_id"),
                source_id,
                _canonical_json(ev_lines),
                str(f.get("notes") or ""),
            )
        )
        for lid in ev_lines:
            if lid in valid_lines:
                evidence_rows.add((fid, "line", lid, ""))
        if source_id and str(source_id) in valid_sources:
            evidence_rows.add((fid, "source", str(source_id), ""))

    con.executemany(
        "INSERT INTO fact ("
        "  fact_id, subject_entity_id, category, canon_jp, surface_us, divergence, "
        "  source_tier, source_region, verified, in_world_era, "
        "  established_beat_id, retracted_beat_id, source_id, "
        "  evidence_line_ids_json, notes"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        fact_rows,
    )
    con.executemany(
        "INSERT INTO fact_evidence (fact_id, ref_kind, ref_id, note) "
        "VALUES (?, ?, ?, ?)",
        sorted(evidence_rows),
    )

    k_items = sorted(
        facts_data.get("knowledge", []),
        key=lambda item: (
            str(item["entity_id"]),
            str(item["fact_id"]),
            str(item["state"]),
            str(item["since_beat_id"]),
        ),
    )
    k_rows = []
    for kid, k in enumerate(k_items, start=1):
        since_beat = str(k["since_beat_id"])
        raw_req = k.get("required_flag_id")
        req_flag = str(raw_req) if raw_req is not None else None
        raw_ev = k.get("evidence_line_id")
        ev_line = str(raw_ev) if raw_ev is not None and str(raw_ev) in valid_lines else None
        k_rows.append(
            (
                kid,
                str(k["entity_id"]),
                str(k["fact_id"]),
                str(k["state"]),
                since_beat,
                k.get("until_beat_id"),
                req_flag,
                k.get("false_belief"),
                str(k["source_tier"]),
                int(bool(k.get("verified", False))),
                ev_line,
                str(k.get("notes") or ""),
            )
        )
    con.executemany(
        "INSERT INTO knowledge ("
        "  knowledge_id, entity_id, fact_id, state, since_beat_id, "
        "  until_beat_id, required_flag_id, false_belief, source_tier, "
        "  verified, evidence_line_id, notes"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        k_rows,
    )


def _load_constraints(
    con: sqlite3.Connection,
    invariants_data: dict[str, Any] | None,
) -> None:
    if not invariants_data:
        return
    rows = [
        (
            str(r["constraint_id"]),
            str(r["category"]),
            str(r["check_mode"]),
            str(r["severity"]),
            str(r["scope"]),
            str(r["rule_kind"]),
            _canonical_json(dict(r.get("layer_policy", {}))),
            _canonical_json(dict(r.get("payload", {}))),
            str(r["rationale"]),
            r.get("source_id"),
        )
        for r in sorted(
            invariants_data.get("invariants", []),
            key=lambda item: str(item["constraint_id"]),
        )
    ]
    con.executemany(
        "INSERT INTO lore_constraint ("
        "  constraint_id, category, check_mode, severity, scope, rule_kind, "
        "  layer_policy_json, payload_json, rationale, source_id"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        rows,
    )


def _collect_counts(con: sqlite3.Connection) -> dict[str, int]:
    objects = [
        str(row[0])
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
        row = con.execute(f'SELECT COUNT(*) FROM "{name}"').fetchone()
        counts[name] = int(row[0]) if row is not None else 0
    return counts


def _insert_extracted_plugin_lines(
    con: sqlite3.Connection,
    extracted_lines: list[dict[str, Any]],
) -> set[str]:
    """Insert lines produced by a KataribeGamePlugin.text_extractor into the `line` table."""
    valid_lines: set[str] = set()
    rows: list[tuple[Any, ...]] = []
    for rec in sorted(extracted_lines, key=lambda r: str(r["line_id"])):
        lid = str(rec["line_id"])
        valid_lines.add(lid)
        engine = str(rec.get("engine", "dialogue"))
        if engine not in {"dialogue", "menu", "credits", "sprite"}:
            engine = "dialogue"
        markup = str(rec.get("raw_markup", ""))
        preview = str(rec.get("preview_text", markup))
        norm = normalize_line(markup, preview)
        speaker_conf = str(rec.get("speaker_conf", "unknown"))
        if speaker_conf not in VALID_SPEAKER_CONFS:
            speaker_conf = "unknown"
        rows.append(
            (
                lid,
                str(rec.get("catalog_path", f"plugin/{engine}.json")),
                str(rec.get("pool", engine)),
                engine,
                "0x00",
                None,
                lid,
                0,
                1 if not norm.plain_text else 0,
                rec.get("parent_atom_id"),
                None,
                rec.get("rom_offset"),
                rec.get("bus_addr"),
                rec.get("orig_byte_len"),
                markup,
                preview,
                norm.plain_text,
                "",
                "[]",
                "[]",
                0,
                0,
                None,
                speaker_conf,
                None,
                None,
                None,
            )
        )
    if rows:
        con.executemany(
            """
            INSERT INTO line (
                line_id, catalog_path, pool, engine, terminator, continues_into,
                logical_root_id, is_banner, is_empty, parent_atom_id, spawn_list_id,
                rom_offset, bus_addr, orig_byte_len, markup, preview, plain_text,
                jp_gloss, color_tags_json, voice_tags_json, has_choice,
                has_jump_or_call, speaker_entity_id, speaker_conf, map_id,
                script_id, min_beat_id
            ) VALUES (
                ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
            )
            """,
            rows,
        )
    return valid_lines


def build_canon_db(
    lifted_dir: Path,
    out_path: Path,
    *,
    schemas_dir: Path | None = None,
    kb_dir: Path | None = None,
    include_attribution: bool = True,
    game_id: str | None = None,
    plugin_dir: Path | None = None,
) -> BuildReport:
    """Build a byte-deterministic SQLite (+ FTS5) canon DB from lifted Kintsugi IR or a ROM."""
    defaults = resolve_paths()
    resolved_lifted = Path(lifted_dir).expanduser().resolve()
    resolved_out = Path(out_path).expanduser().resolve()

    registry = KataribePluginRegistry.discover(
        kataribe_root=defaults.kataribe_root,
        plugin_dir=plugin_dir,
    )

    manifest: dict[str, Any]
    is_rom_source = resolved_lifted.is_file()
    rom_bytes: bytes | None = None
    if is_rom_source:
        rom_bytes = resolved_lifted.read_bytes()
        plugin = registry.resolve(game_id=game_id, rom_bytes=rom_bytes)
        manifest = {
            "namespace": plugin.default_namespace,
            "base_rom_sha256": hashlib.sha256(rom_bytes).hexdigest(),
            "file_inventory_sha256": "",
            "schema_sig": "",
            "kintsugi_version": "",
        }
    else:
        manifest_path = resolved_lifted / "manifest.json"
        if not manifest_path.is_file():
            raise FileNotFoundError(f"Kintsugi manifest not found: {manifest_path}")
        manifest = _read_json(manifest_path)
        plugin = registry.resolve(
            game_id=game_id,
            manifest_namespace=str(manifest.get("namespace", "")),
        )

    resolved_schemas = (
        Path(schemas_dir).expanduser().resolve()
        if schemas_dir is not None
        else plugin.schemas_dir
    )
    resolved_kb = (
        Path(kb_dir).expanduser().resolve()
        if kb_dir is not None
        else (plugin.kb_dir if plugin.kb_dir is not None else defaults.kb_dir)
    )

    ddl_path = resolved_schemas / DDL_FILENAME
    if not ddl_path.is_file():
        ddl_path = defaults.schemas_dir / DDL_FILENAME
    if not ddl_path.is_file():
        raise FileNotFoundError(f"Canon DB DDL not found: {ddl_path}")

    ddl_sql = ddl_path.read_text(encoding="utf-8")

    ef_path = resolved_kb / EVENT_FLAGS_REL
    metrics_path = resolved_kb / TEXT_BOX_METRICS_REL
    ef_data = _read_optional_json(ef_path)
    sources_data = _read_optional_json(resolved_schemas / "sources_seed.json")
    beats_data = _read_optional_json(resolved_schemas / "beats_seed.json")
    entities_data = _read_optional_json(resolved_schemas / "entities_seed.json")
    styles_data = _read_optional_json(resolved_schemas / "styles_seed.json")
    facts_data = _read_optional_json(resolved_schemas / "facts_seed.json")
    invariants_data = _read_optional_json(resolved_schemas / "invariants.json")
    speakers_data = _read_optional_json(resolved_schemas / "speakers_seed.json")

    resolved_out.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{resolved_out.name}.",
        suffix=".tmp",
        dir=str(resolved_out.parent),
    )
    os.close(fd)
    tmp_path = Path(tmp_name)

    try:
        con = sqlite3.connect(str(tmp_path), isolation_level=None)
        try:
            con.execute("PRAGMA page_size = 4096")
            con.execute("PRAGMA encoding = 'UTF-8'")
            con.execute("PRAGMA journal_mode = DELETE")
            con.execute("PRAGMA synchronous = NORMAL")
            con.execute("PRAGMA temp_store = MEMORY")
            con.execute("PRAGMA foreign_keys = ON")

            con.executescript(ddl_sql)
            con.execute("PRAGMA journal_mode = DELETE")
            con.execute("PRAGMA foreign_keys = ON")
            con.execute("BEGIN")

            valid_sources = _load_sources(con, sources_data)
            if is_rom_source:
                banner_to_spawn_list, used_room_flags = {}, set()
            else:
                banner_to_spawn_list, used_room_flags = _load_maps(con, resolved_lifted)
            valid_flags = _load_flags(
                con,
                ef_data,
                used_room_flags,
                event_flag_wram_base=plugin.event_flag_wram_base,
                room_flag_wram_base=plugin.room_flag_wram_base,
            )
            beat_ord, crosswalk, valid_zones = _load_beats_and_zones(
                con, beats_data, ef_data, valid_flags
            )
            valid_entities, compiled_aliases = _load_entities(
                con, entities_data, speakers_data
            )
            _load_styles(con, styles_data)
            has_kintsugi_text = (not is_rom_source) and (resolved_lifted / "text").is_dir()
            if has_kintsugi_text:
                valid_lines, attribution_applied = _load_lines_and_relations(
                    con,
                    resolved_lifted,
                    resolved_kb if resolved_kb.exists() else None,
                    include_attribution=include_attribution,
                    banner_to_spawn_list=banner_to_spawn_list,
                    valid_flags=valid_flags,
                    valid_entities=valid_entities,
                    valid_zones=valid_zones,
                    beat_ord=beat_ord,
                    crosswalk=crosswalk,
                    speakers_data=speakers_data,
                    compiled_aliases=compiled_aliases,
                )
            elif plugin.text_extractor is not None:
                extracted = plugin.text_extractor(resolved_lifted)
                valid_lines = _insert_extracted_plugin_lines(con, extracted)
                attribution_applied = False
            else:
                valid_lines, attribution_applied = set(), False
            _load_facts_and_knowledge(
                con, facts_data, valid_lines, valid_sources, valid_flags
            )
            _load_constraints(con, invariants_data)

            meta_map = {
                "attribution_applied": "true" if attribution_applied else "false",
                "base_rom_sha256": str(manifest.get("base_rom_sha256", "")),
                "db_format": DB_FORMAT,
                "event_flags_sha256": _sha256_file(ef_path) if ef_path.is_file() else "",
                "file_inventory_sha256": str(manifest.get("file_inventory_sha256", "")),
                "game_id": plugin.game_id,
                "kataribe_version": __version__,
                "kintsugi_schema_sig": str(manifest.get("schema_sig", "")),
                "kintsugi_version": str(manifest.get("kintsugi_version", "")),
                "namespace": str(
                    manifest.get("namespace") or plugin.default_namespace or DEFAULT_NAMESPACE
                ),
                "schema_version": str(CANON_DB_SCHEMA_VERSION),
                "schemas_sha256": _sha256_schemas_dir(resolved_schemas),
                "speakers_seed_loaded": "true" if speakers_data is not None else "false",
                "text_box_metrics_sha256": (
                    _sha256_file(metrics_path) if metrics_path.is_file() else ""
                ),
            }
            con.executemany(
                "INSERT INTO meta (key, value) VALUES (?, ?)",
                [(k, meta_map[k]) for k in sorted(meta_map)],
            )

            fk_errors = con.execute("PRAGMA foreign_key_check").fetchall()
            if fk_errors:
                raise ValueError(
                    f"PRAGMA foreign_key_check failed ({len(fk_errors)} errors): "
                    f"{fk_errors[:5]!r}"
                )
            con.execute("INSERT INTO line_fts(line_fts) VALUES ('integrity-check')")
            counts = _collect_counts(con)
            con.execute("COMMIT")
        finally:
            con.close()

        digest = _sha256_file(tmp_path)
        size_bytes = tmp_path.stat().st_size
        os.replace(tmp_path, resolved_out)
        return BuildReport(
            out_path=resolved_out,
            sha256=digest,
            size_bytes=size_bytes,
            counts=counts,
        )
    except BaseException:
        tmp_path.unlink(missing_ok=True)
        for suffix in ("-journal", "-wal", "-shm"):
            Path(f"{tmp_path}{suffix}").unlink(missing_ok=True)
        raise
