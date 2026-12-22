"""Static Kintsugi IR -> script, map, trigger, choice, and flag attribution.

Reads a locally lifted Kintsugi project directory (``provenance.json``,
``symbols.json``, ``text/*.json``, ``tables/*.json``, ``scripts/**/*.kasm``,
and optional ``opaque/*.bin``) plus ``notes/event_flags_and_beats.json``
to emit deterministic provenance records matching ``schemas/canon_db_v0.sql``.

Pure Python 3.11+ standard library; requires neither the ROM nor Kintsugi CLI.
"""

from __future__ import annotations

import bisect
import json
import re
from collections import defaultdict, deque
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

from .paths import resolve_paths

__all__ = [
    "AttributionResult",
    "LineAttribution",
    "LineFlagRecord",
    "LineRefRecord",
    "attribute_project",
]

EVENT_FLAG_COUNT = 1024
ROOM_FLAG_COUNT = 256
_EPHEMERAL_EVENT_BITS = frozenset(range(0, 16)) | frozenset({0xFF})

_BLOCK_HDR_RE = re.compile(r"^(entity|proc|aux|raw)\s+(\S+)(.*)$")
_HEX_LABEL_RE = re.compile(r"^@l([0-9a-fA-F]{4})$")
_HEX_ADDR_RE = re.compile(r"^\$([0-9a-fA-F]{4,6})$")
_HEX_NUM_RE = re.compile(r"^\$([0-9a-fA-F]+)$")
_ANIM_RE = re.compile(r"\banim=\$([0-9a-fA-F]+)")
_FLAGS_RE = re.compile(r"\bflags=\$([0-9a-fA-F]+)")
_ARGS_ANN_RE = re.compile(r"@args=\S+\s*")
_BRACKET_RE = re.compile(r"\[([^\]]*)\]")
_RAW_BYTES_RE = re.compile(r"raw\s*\[([^\]]*)\]")
_MARKUP_REF_RE = re.compile(r"\{(call|jump|tbl):([^}]+)\}")
_HEX_LITERAL_RE = re.compile(r"([0-9a-fA-F]{4,6})")
_CHOICE_MENU_RE = re.compile(
    r"^cop\.choice_menu\s+\$([0-9a-fA-F]+),\s*\$([0-9a-fA-F]+),\s*(\S+)"
)
_INLINE_DLG_RE = re.compile(r"^cop\.(?:dialogue_inline(?:_now)?)\s+(\S+)")

_DLG_OP_KINDS = {
    "cop.dialogue_inline": "cop_bf",
    "cop.dialogue_inline_now": "cop_6b",
    "cop.spawn_fanfare_dialogue": "cop_19",
    "cop.draw_hud_window": "cop_bd",
}

_CB_COPS = {
    "cop.set_talk_callback": "talk",
    "cop.set_touch_callback": "touch",
    "cop.set_hit_callback": "hit",
    "cop.set_death_callback": "death",
    "cop.set_push_callback": "push",
    "cop.set_dodge_callback": "dodge",
}

_SPAWN_COPS = frozenset(
    {
        "cop.spawn_after",
        "cop.spawn_after_abs_flags",
        "cop.spawn_after_flags",
        "cop.spawn_after_rel_flags",
        "cop.spawn_before",
        "cop.spawn_before_flags",
        "cop.spawn_child_abs_flags",
        "cop.spawn_child_after",
        "cop.spawn_child_after_rel_flags",
        "cop.spawn_child_before",
        "cop.spawn_tail_rel_flags",
        "cop.spawn_aux_task",
        "cop.spawn_aux_task_param",
    }
)

_JMP_COPS = frozenset(
    {
        "cop.goto_long_wait",
        "cop.goto_long_yield",
        "cop.jmp_long",
        "cop.jsr_local",
        "cop.jsr_local_yield",
        "cop.set_next_script_ptr",
        "cop.redirect_next_entity",
        "cop.set_ret_addr",
    }
)

_TERM_OPS = frozenset(
    {
        "rtl",
        "rts",
        "cop.destroy_self_yield",
        "cop.script_ret",
        "cop.script_ret_ffff",
    }
)

_COND_BRANCH_65816 = frozenset(
    {"jsr.abs", "jsl", "beq", "bne", "bcc", "bcs", "bmi", "bpl"}
)
_COND_COP_PREFIXES = ("cop.beq_", "cop.bne_", "cop.cmp_", "cop.wait_counter_gt")

# Bank-$83 inventory helper sites returning bank-$81 dialogue template offsets in Y.
_BANK81_RET_LDY_SITES = (
    (0x03F07A, 0x01FF1F),
    (0x03F087, 0x01FF02),
)


@dataclass(frozen=True)
class LineRefRecord:
    """Single static reference site targeting a corpus line."""

    line_id: str
    map_id: int | None
    script_id: str
    op_kind: str
    site_snes24: str
    actor_entity_id: str | None = None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True)
class LineFlagRecord:
    """Static MUST flag precondition guarding a callsite or line."""

    line_id: str
    ref_key: tuple[str, str, str] | None
    flag_id: str
    polarity: int

    def to_dict(self) -> dict[str, Any]:
        data = asdict(self)
        if self.ref_key is not None:
            data["ref_key"] = list(self.ref_key)
        return data


@dataclass(frozen=True)
class LineAttribution:
    """Aggregated static provenance and beat bounds for one corpus line."""

    line_id: str
    primary_map_id: int | None
    primary_script_id: str | None
    trigger_kind: str
    reachability: str
    zone_id: str | None
    has_choice: bool
    speaker_entity_id: str | None
    speaker_conf: str
    min_state_beat: str | None
    max_state_beat: str | None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True)
class AttributionResult:
    """Complete deterministic output of :func:`attribute_project`."""

    refs: tuple[LineRefRecord, ...]
    flags: tuple[LineFlagRecord, ...]
    line_meta: dict[str, LineAttribution]
    choice_specs: dict[str, dict[str, int]]

    def to_dict(self) -> dict[str, Any]:
        return {
            "refs": [r.to_dict() for r in self.refs],
            "flags": [f.to_dict() for f in self.flags],
            "line_meta": {k: v.to_dict() for k, v in self.line_meta.items()},
            "choice_specs": {k: dict(v) for k, v in self.choice_specs.items()},
        }


def _event_flag_id(bit: int) -> str | None:
    if 0 <= bit < EVENT_FLAG_COUNT:
        return f"flag.ev.{bit >> 3:02x}.b{bit & 7}"
    return None


def _snes_to_pc(snes24: int) -> int:
    bank = (snes24 >> 16) & 0xFF
    addr = snes24 & 0xFFFF
    if bank >= 0xC0:
        return (bank - 0xC0) * 0x10000 + addr
    if 0x80 <= bank <= 0xBF and addr >= 0x8000:
        return (bank - 0x80) * 0x10000 + addr
    if bank <= 0x3F and addr >= 0x8000:
        return bank * 0x10000 + addr
    return -1


def _pc_to_snes24(pc: int) -> str:
    bank = pc // 0x10000
    addr = pc % 0x10000
    if addr >= 0x8000:
        return f"${0x80 + bank:02x}:{addr:04x}"
    return f"${0xC0 + bank:02x}:{addr:04x}"


def _parse_int(value: Any) -> int | None:
    if isinstance(value, int) and not isinstance(value, bool):
        return value
    if isinstance(value, str):
        s = value.strip()
        if s.startswith("$"):
            return int(s[1:], 16)
        if s.lower().startswith("0x"):
            return int(s, 16)
        if s.isdigit():
            return int(s, 10)
    return None


def _read_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def _atom_pc_len(atom: dict[str, Any]) -> tuple[int | None, int]:
    spans = atom.get("spans") or []
    if not spans:
        return None, 0
    first = _parse_int(spans[0].get("offset"))
    total = sum(int(sp.get("length", 0)) for sp in spans)
    return first, total


def _parse_kasm_bank_from_path(rel_path: str) -> int | None:
    m = re.search(r"bank_([0-9a-fA-F]{2})(?:/|$)", rel_path)
    return int(m.group(1), 16) if m else None


def _parse_hex_bytes(text: str) -> bytes:
    tokens = text.split()
    if not tokens:
        return b""
    return bytes(int(tok, 16) for tok in tokens)


def _load_kb_flags(kb_dir: Path | None) -> dict[str, Any] | None:
    if kb_dir is not None:
        candidate = kb_dir / "notes" / "event_flags_and_beats.json"
        if candidate.is_file():
            return _read_json(candidate)
        return None
    default_kb = resolve_paths().kb_dir / "notes" / "event_flags_and_beats.json"
    if default_kb.is_file():
        return _read_json(default_kb)
    return None


def _pc_in_sorted_ranges(
    ranges: list[tuple[int, int, str]], pc: int
) -> tuple[str | None, int]:
    if pc < 0 or not ranges:
        return None, 0
    idx = bisect.bisect_right(ranges, (pc, 1 << 30, "")) - 1
    if idx >= 0:
        start, end, key = ranges[idx]
        if start <= pc < end:
            return key, pc - start
    return None, 0


def _parse_kasm_files(
    lifted_dir: Path,
    script_info: dict[str, dict[str, Any]],
    label_to_script: dict[tuple[int, int], tuple[str, str]],
) -> None:
    """Parse all ``scripts/**/*.kasm`` files, collapsing multiline tables."""
    scripts_dir = lifted_dir / "scripts"
    if not scripts_dir.is_dir():
        return

    for kasm_path in sorted(scripts_dir.rglob("*.kasm")):
        rel_path = kasm_path.relative_to(lifted_dir).as_posix()
        path_bank = _parse_kasm_bank_from_path(rel_path)
        cur: str | None = None
        bracket_buf: str | None = None

        for raw_line in kasm_path.read_text(encoding="utf-8").splitlines():
            stripped = raw_line.strip()
            if not stripped or stripped.startswith(";"):
                continue

            if cur is None:
                m = _BLOCK_HDR_RE.match(stripped)
                if m and stripped.endswith("{"):
                    decl, sym, rest = m.group(1), m.group(2), m.group(3)
                    cur = sym
                    info = script_info.get(sym)
                    if info is None:
                        info = {
                            "sym": sym,
                            "kind": "SCRIPT_RAW" if decl == "raw" else "SCRIPT_CODE",
                            "file": rel_path,
                            "bank": path_bank,
                            "pc": None,
                            "length": 0,
                            "decl": decl,
                            "init_anim": None,
                            "init_flags": None,
                            "lines": [],
                            "labels": {},
                            "raw_bytes": b"",
                        }
                        script_info[sym] = info
                    else:
                        info["decl"] = decl
                        info["file"] = rel_path
                        if info["bank"] is None:
                            info["bank"] = path_bank
                    am = _ANIM_RE.search(rest)
                    fm = _FLAGS_RE.search(rest)
                    if am:
                        info["init_anim"] = int(am.group(1), 16)
                    if fm:
                        info["init_flags"] = int(fm.group(1), 16)
                continue

            if stripped == "}" and bracket_buf is None:
                info = script_info[cur]
                if info["decl"] == "raw":
                    rm = _RAW_BYTES_RE.search(" ".join(info["lines"]))
                    if rm:
                        info["raw_bytes"] = _parse_hex_bytes(rm.group(1))
                else:
                    bank = info["bank"]
                    for idx, stmt in enumerate(info["lines"]):
                        if stmt.endswith(":") and stmt.startswith("@"):
                            lbl = stmt[:-1]
                            info["labels"][lbl] = idx
                            if bank is not None:
                                lm = _HEX_LABEL_RE.match(lbl)
                                if lm:
                                    label_to_script[(bank, int(lm.group(1), 16))] = (
                                        cur,
                                        lbl,
                                    )
                cur = None
                continue

            if bracket_buf is not None:
                bracket_buf = f"{bracket_buf} {stripped}"
                if "]" in stripped:
                    script_info[cur]["lines"].append(bracket_buf)
                    bracket_buf = None
            elif (
                (stripped.startswith("table.u16_local") or stripped.startswith("raw ["))
                and "[" in stripped
                and "]" not in stripped
            ):
                bracket_buf = stripped
            else:
                script_info[cur]["lines"].append(stripped)


def _scan_opaque_core_refs(
    lifted_dir: Path,
    atoms_list: list[dict[str, Any]],
    pc_to_str_key: dict[int, str],
    str_meta: dict[str, dict[str, Any]],
) -> dict[str, list[tuple[str, str, str]]]:
    """Scan lifted ``opaque/*.bin`` code/data atoms in banks $80..$8B."""
    core_refs: dict[str, list[tuple[str, str, str]]] = defaultdict(list)

    for atom in atoms_list:
        if atom.get("codec") != "opaque":
            continue
        if atom.get("kind") not in ("CODE", "CPU_DATA"):
            continue
        content_ref = atom.get("content_ref")
        if not isinstance(content_ref, str) or not content_ref:
            continue
        pc_start, _ = _atom_pc_len(atom)
        if pc_start is None:
            continue
        bank = pc_start // 0x10000
        addr_start = pc_start % 0x10000
        if not (0x00 <= bank <= 0x0B and addr_start >= 0x8000):
            continue
        bin_path = lifted_dir / content_ref
        if not bin_path.is_file():
            continue
        data = bin_path.read_bytes()
        n = len(data)
        atom_id = str(atom["id"])

        for i in range(n):
            b0 = data[i]
            pc = pc_start + i
            if b0 == 0x02 and i + 3 < n and data[i + 1] in (0xBF, 0x6B):
                a16 = data[i + 2] | (data[i + 3] << 8)
                if a16 >= 0x8000:
                    tk = pc_to_str_key.get(bank * 0x10000 + a16)
                    if tk and str_meta[tk]["engine"] == "dialogue":
                        core_refs[tk].append(
                            (_pc_to_snes24(pc), f"core_cop_{data[i + 1]:02x}", atom_id)
                        )
            elif b0 == 0x02 and i + 5 < n and data[i + 1] == 0x19:
                a24 = data[i + 3] | (data[i + 4] << 8) | (data[i + 5] << 16)
                tk = pc_to_str_key.get(_snes_to_pc(a24))
                if tk and str_meta[tk]["engine"] == "dialogue":
                    core_refs[tk].append((_pc_to_snes24(pc), "core_cop_19", atom_id))
            elif (
                b0 == 0x22
                and i + 3 < n
                and data[i + 1] == 0x55
                and data[i + 2] == 0xE2
                and data[i + 3] == 0x83
            ):
                for back in range(3, min(18, i + 1)):
                    if data[i - back] == 0xA0:
                        a16 = data[i - back + 1] | (data[i - back + 2] << 8)
                        if a16 >= 0x8000:
                            tk = pc_to_str_key.get(bank * 0x10000 + a16)
                            if tk and str_meta[tk]["engine"] == "dialogue":
                                core_refs[tk].append(
                                    (_pc_to_snes24(pc), "core_jsl_e255", atom_id)
                                )
            elif (
                b0 == 0x22
                and i + 3 < n
                and data[i + 1] == 0x48
                and data[i + 2] == 0xF0
                and data[i + 3] == 0x82
                and i >= 3
                and data[i - 3] == 0xA0
            ):
                a16 = data[i - 2] | (data[i - 1] << 8)
                tk = pc_to_str_key.get(0x010000 + a16)
                if tk and str_meta[tk]["engine"] == "dialogue":
                    core_refs[tk].append(
                        (_pc_to_snes24(pc - 3), "core_ldy_82f048", atom_id)
                    )

        # Bank-$83 inventory helper LDY #imm16 sites returning bank-$81 pointers.
        if bank == 0x03:
            for site_pc, target_pc in _BANK81_RET_LDY_SITES:
                rel = site_pc - pc_start
                if 0 <= rel and rel + 2 < n and data[rel] == 0xA0:
                    a16 = data[rel + 1] | (data[rel + 2] << 8)
                    if a16 == (target_pc & 0xFFFF):
                        tk = pc_to_str_key.get(target_pc)
                        if tk and str_meta[tk]["engine"] == "dialogue":
                            snes = _pc_to_snes24(site_pc)
                            if not any(r[0] == snes for r in core_refs[tk]):
                                core_refs[tk].append(
                                    (snes, "core_ldy_82f048", atom_id)
                                )

    for tk in core_refs:
        core_refs[tk] = sorted(set(core_refs[tk]))
    return core_refs


def _extract_choice_specs(
    script_info: dict[str, dict[str, Any]],
    resolve_str: Any,
) -> dict[str, dict[str, int]]:
    """Pair each ``cop.choice_menu`` with its preceding inline dialogue prompt."""
    specs: dict[str, dict[str, int]] = {}
    for sym in sorted(script_info):
        info = script_info[sym]
        if info["decl"] == "raw":
            continue
        lines = info["lines"]
        for i, stmt in enumerate(lines):
            cm = _CHOICE_MENU_RE.match(stmt)
            if not cm:
                continue
            cfg_lo = int(cm.group(1), 16)
            start_row = int(cm.group(2), 16)
            for back in range(1, min(10, i + 1)):
                prev = lines[i - back]
                if prev in ("rtl", "rts") or prev.startswith("cop.choice_menu"):
                    break
                dm = _INLINE_DLG_RE.match(prev)
                if dm:
                    line_id = resolve_str(dm.group(1))
                    if line_id is not None and line_id not in specs:
                        specs[line_id] = {"cfg_lo": cfg_lo, "start_row": start_row}
                    break
    return {k: specs[k] for k in sorted(specs)}


def _format_kasm_site(
    info: dict[str, Any],
    stmt_idx: int,
    label_at_or_before: tuple[str, int] | None,
) -> str:
    """Return a deterministic ``site_snes24`` (``""`` if no address info)."""
    bank = info["bank"]
    if bank is not None and label_at_or_before is not None:
        lbl, lbl_idx = label_at_or_before
        lm = _HEX_LABEL_RE.match(lbl)
        if lm:
            addr16 = int(lm.group(1), 16)
            delta = stmt_idx - lbl_idx - 1
            if delta <= 0:
                return f"${bank:02x}:{addr16:04x}"
            return f"${bank:02x}:{addr16:04x}+{delta}"
    pc = info.get("pc")
    if bank is not None and pc is not None:
        addr16 = pc % 0x10000
        if stmt_idx <= 0:
            return f"${bank:02x}:{addr16:04x}"
        return f"${bank:02x}:{addr16:04x}+{stmt_idx}"
    return ""


def _resolve_trigger_kind(
    triggers: set[str], reachability: str, is_banner: bool, engine: str
) -> str:
    if is_banner:
        return "banner"
    if triggers:
        cleaned = triggers - {"unreached_block"}
        if cleaned:
            return "+".join(sorted(cleaned))
    if reachability == "kasm_direct":
        return "init"
    if reachability.startswith("core_"):
        return "core"
    if reachability == "raw_kasm":
        return "raw"
    if reachability.startswith("text_ref_") or reachability == "text_ptr":
        return "text_ref"
    if engine in ("menu", "credits", "sprite"):
        return engine
    return "none"


def attribute_project(
    lifted_dir: Path, kb_dir: Path | None = None
) -> AttributionResult:
    """Extract deterministic static provenance for a lifted Kintsugi project.

    Parameters
    ----------
    lifted_dir:
        Root directory of a ``kintsugi lift`` output (or synthetic test fixture).
    kb_dir:
        Optional game KB root (containing ``notes/event_flags_and_beats.json``).
        When ``None``, falls back to :func:`kataribe.paths.resolve_paths().kb_dir`
        if present; missing KB metadata degrades cleanly to ``None`` zones/beats.
    """
    lifted_path = Path(lifted_dir).expanduser().resolve()
    kb_path = Path(kb_dir).expanduser().resolve() if kb_dir is not None else None
    kb_data = _load_kb_flags(kb_path)

    # 1. Load provenance & symbols (optional for minimal synthetic fixtures).
    prov_path = lifted_path / "provenance.json"
    atoms_list: list[dict[str, Any]] = []
    if prov_path.is_file():
        atoms_list = sorted(
            _read_json(prov_path).get("atoms", []),
            key=lambda a: str(a.get("id", "")),
        )

    symbols_path = lifted_path / "symbols.json"
    symbols: dict[str, dict[str, Any]] = {}
    if symbols_path.is_file():
        for entry in _read_json(symbols_path).get("symbols", []):
            sid = entry.get("id")
            if isinstance(sid, str):
                symbols[sid] = entry

    atom_to_str_key: dict[str, str] = {}
    str_key_to_atom: dict[str, dict[str, Any]] = {}
    pc_to_str_key: dict[int, str] = {}
    str_ranges: list[tuple[int, int, str]] = []
    ptrtbl_pc_to_file: dict[int, str] = {}
    ptrtbl_atom_to_file: dict[str, str] = {}
    script_info: dict[str, dict[str, Any]] = {}
    pc_to_script: dict[int, str] = {}
    script_ranges: list[tuple[int, int, str]] = []

    for atom in atoms_list:
        codec = str(atom.get("codec") or "")
        aid = str(atom["id"])
        pc, length = _atom_pc_len(atom)
        if codec.endswith("text_string"):
            params = atom.get("codec_params") or {}
            key = str(params.get("key") or aid)
            atom_to_str_key[aid] = key
            str_key_to_atom[key] = atom
            if pc is not None:
                pc_to_str_key[pc] = key
                str_ranges.append((pc, pc + length, key))
        elif codec.endswith("text_ptr_table"):
            cref = str(atom.get("content_ref") or aid)
            fname = Path(cref).name
            ptrtbl_atom_to_file[aid] = fname
            if pc is not None:
                ptrtbl_pc_to_file[pc] = fname
        elif codec == "kasm":
            bank = (0x80 + pc // 0x10000) if pc is not None else None
            script_info[aid] = {
                "sym": aid,
                "kind": str(atom.get("kind") or "SCRIPT_CODE"),
                "file": str(atom.get("content_ref") or ""),
                "bank": bank,
                "pc": pc,
                "length": length,
                "decl": None,
                "init_anim": None,
                "init_flags": None,
                "lines": [],
                "labels": {},
                "raw_bytes": b"",
            }
            if pc is not None:
                pc_to_script[pc] = aid
                script_ranges.append((pc, pc + length, aid))

    str_ranges.sort()
    script_ranges.sort()

    sym_to_str_key: dict[str, str] = {}
    for sid, entry in symbols.items():
        aid = entry.get("atom_id")
        if aid in atom_to_str_key:
            sym_to_str_key[sid] = atom_to_str_key[aid]

    # 2. Load all text catalogs (excluding dictionaries.json).
    str_meta: dict[str, dict[str, Any]] = {}
    text_dir = lifted_path / "text"
    if text_dir.is_dir():
        for tpath in sorted(text_dir.glob("*.json")):
            if tpath.name == "dictionaries.json":
                continue
            data = _read_json(tpath)
            strings_obj = data.get("strings") if isinstance(data, dict) else None
            if not isinstance(strings_obj, dict):
                continue
            for key in sorted(strings_obj):
                rec = strings_obj[key]
                if not isinstance(rec, dict):
                    continue
                atom = str_key_to_atom.get(key)
                pc, length = _atom_pc_len(atom) if atom is not None else (None, 0)
                is_banner = tpath.name == "banners.json"
                str_meta[key] = {
                    "line_id": key,
                    "catalog": tpath.name,
                    "engine": str(rec.get("engine") or "dialogue"),
                    "terminator": rec.get("terminator"),
                    "continues_into": rec.get("continues_into"),
                    "pc": pc,
                    "length": length,
                    "is_banner": is_banner,
                    "is_empty_term": (length <= 1) and (atom is not None),
                    "markup": str(rec.get("markup") or ""),
                }

    def resolve_str(tok: str) -> str | None:
        cleaned = tok.strip().rstrip(",")
        if cleaned in str_meta:
            return cleaned
        if cleaned in sym_to_str_key:
            mapped = sym_to_str_key[cleaned]
            if mapped in str_meta:
                return mapped
        return None

    # 3. Load text_ptr_*.json tables.
    ptrtbl_entries: dict[str, list[str | None]] = {}
    str_in_ptrtbl: dict[str, list[tuple[str, int]]] = defaultdict(list)
    tables_dir = lifted_path / "tables"
    if tables_dir.is_dir():
        for ppath in sorted(tables_dir.glob("text_ptr_*.json")):
            tdata = _read_json(ppath)
            entries = tdata.get("entries", []) if isinstance(tdata, dict) else []
            resolved_list: list[str | None] = []
            for idx, ent in enumerate(entries):
                raw_ref: str | None = None
                if isinstance(ent, str):
                    raw_ref = ent
                elif isinstance(ent, dict):
                    for field_name in ("target", "ref", "string_ref", "id", "symbol"):
                        val = ent.get(field_name)
                        if isinstance(val, str):
                            raw_ref = val
                            break
                target = resolve_str(raw_ref) if raw_ref else None
                resolved_list.append(target)
                if target is not None:
                    str_in_ptrtbl[target].append((ppath.name, idx))
            ptrtbl_entries[ppath.name] = resolved_list

    # 4. Parse scripts/**/*.kasm (with multiline table.u16_local collapsing).
    label_to_script: dict[tuple[int, int], tuple[str, str]] = {}
    _parse_kasm_files(lifted_path, script_info, label_to_script)

    def resolve_code(cur_sym: str, tok: str) -> tuple[str, int] | None:
        cleaned = tok.strip().rstrip(",")
        if not cleaned or cleaned == "null":
            return None
        cur_info = script_info[cur_sym]
        if cleaned.startswith("@"):
            idx = cur_info["labels"].get(cleaned)
            return (cur_sym, idx) if idx is not None else None
        if "::" in cleaned:
            ts, tl = cleaned.split("::", 1)
            tinfo = script_info.get(ts)
            if tinfo is not None:
                idx = tinfo["labels"].get(tl)
                return (ts, idx) if idx is not None else None
            return None
        if cleaned in script_info:
            return (cleaned, 0)
        if cleaned in symbols:
            aid = str(symbols[cleaned].get("atom_id") or "")
            if aid in script_info:
                return (aid, 0)
        hm = _HEX_ADDR_RE.match(cleaned)
        if hm:
            hv = int(hm.group(1), 16)
            bank = cur_info["bank"]
            if hv >= 0x800000:
                pc = _snes_to_pc(hv)
                if pc in pc_to_script:
                    return (pc_to_script[pc], 0)
                ts, _ = _pc_in_sorted_ranges(script_ranges, pc)
                if ts is not None:
                    lbl = f"@l{hv & 0xFFFF:04x}"
                    idx = script_info[ts]["labels"].get(lbl)
                    if idx is not None:
                        return (ts, idx)
            elif bank is not None:
                hit = label_to_script.get((bank, hv))
                if hit is not None:
                    ts, tl = hit
                    return (ts, script_info[ts]["labels"][tl])
                pc = (bank - 0x80) * 0x10000 + hv
                if pc in pc_to_script:
                    return (pc_to_script[pc], 0)
        return None

    # 5. Build intra-script CFG, inter-script edges, and collect string calls.
    cfg_edges: dict[tuple[str, int], list[tuple[str, int, str, tuple[str, int, int] | None]]] = defaultdict(list)
    script_out: dict[str, set[str]] = defaultdict(set)
    spawn_targets: set[tuple[str, int]] = set()
    cb_targets: set[tuple[str, int]] = set()
    # (sym, stmt_idx, op_name, line_id, site_snes24)
    kasm_call_sites: list[tuple[str, int, str, str, str]] = []
    # (raw_sym, op_kind, site_snes24, line_id)
    raw_call_sites: list[tuple[str, str, str, str]] = []

    for sym in sorted(script_info):
        info = script_info[sym]
        if info["decl"] == "raw":
            bs: bytes = info["raw_bytes"]
            bank = info["bank"]
            pc_base = info["pc"]
            if bank is None:
                continue
            blen = len(bs)
            for i in range(blen - 3):
                if bs[i] == 0x02 and bs[i + 1] in (0xBF, 0x6B):
                    a16 = bs[i + 2] | (bs[i + 3] << 8)
                    if a16 >= 0x8000:
                        tpc = (bank - 0x80) * 0x10000 + a16
                        tk = pc_to_str_key.get(tpc)
                        if tk is not None and tk in str_meta:
                            site = _pc_to_snes24(pc_base + i) if pc_base is not None else ""
                            raw_call_sites.append((sym, f"raw_cop_{bs[i + 1]:02x}", site, tk))
                elif bs[i] == 0x02 and bs[i + 1] == 0x19 and i + 5 < blen:
                    a24 = bs[i + 3] | (bs[i + 4] << 8) | (bs[i + 5] << 16)
                    tk = pc_to_str_key.get(_snes_to_pc(a24))
                    if tk is not None and tk in str_meta:
                        site = _pc_to_snes24(pc_base + i) if pc_base is not None else ""
                        raw_call_sites.append((sym, "raw_cop_19", site, tk))
            continue

        lines = info["lines"]
        n = len(lines)
        cur_label: tuple[str, int] | None = None

        for i, stmt in enumerate(lines):
            if stmt.endswith(":") or stmt.startswith("."):
                if stmt.endswith(":") and stmt.startswith("@"):
                    cur_label = (stmt[:-1], i)
                if i + 1 < n:
                    cfg_edges[(sym, i)].append((sym, i + 1, "fall", None))
                continue
            if stmt.startswith("table.u16_local"):
                continue

            parts = stmt.split(None, 1)
            op = parts[0]
            astr = _ARGS_ANN_RE.sub("", parts[1]) if len(parts) > 1 else ""
            args = [a.strip() for a in astr.split(",") if a.strip()] if astr else []
            fall = True

            if op in ("cop.dialogue_inline", "cop.dialogue_inline_now", "cop.draw_hud_window") and args:
                sk = resolve_str(args[0])
                if sk is not None:
                    kasm_call_sites.append(
                        (sym, i, op, sk, _format_kasm_site(info, i, cur_label))
                    )
            elif op == "cop.spawn_fanfare_dialogue" and len(args) >= 2:
                sk = resolve_str(args[1])
                if sk is not None:
                    kasm_call_sites.append(
                        (sym, i, op, sk, _format_kasm_site(info, i, cur_label))
                    )
            elif op in ("cop.branch_flag_u8", "cop.branch_flag_u16") and len(args) >= 3:
                bm = _HEX_NUM_RE.match(args[0])
                em = _HEX_NUM_RE.match(args[1])
                if bm and em:
                    bit = int(bm.group(1), 16)
                    exp = 1 if int(em.group(1), 16) != 0 else 0
                    tn = resolve_code(sym, args[2])
                    if tn is not None:
                        cfg_edges[(sym, i)].append((tn[0], tn[1], "br", ("flag", bit, exp)))
                        if tn[0] != sym:
                            script_out[sym].add(tn[0])
                    if i + 1 < n:
                        cfg_edges[(sym, i)].append(
                            (sym, i + 1, "fall", ("flag", bit, 1 - exp))
                        )
                    fall = False
            elif op in ("cop.wait_flag_u8", "cop.wait_flag_u16") and len(args) >= 2:
                bm = _HEX_NUM_RE.match(args[0])
                em = _HEX_NUM_RE.match(args[1])
                if bm and em:
                    bit = int(bm.group(1), 16)
                    exp = 1 if int(em.group(1), 16) != 0 else 0
                    if i + 1 < n:
                        cfg_edges[(sym, i)].append(
                            (sym, i + 1, "wait", ("flag", bit, exp))
                        )
                    fall = False
            elif op in _CB_COPS and args:
                tn = resolve_code(sym, args[0])
                if tn is not None:
                    cfg_edges[(sym, i)].append(
                        (tn[0], tn[1], "cb:" + _CB_COPS[op], None)
                    )
                    cb_targets.add(tn)
                    if tn[0] != sym:
                        script_out[sym].add(tn[0])
            elif op in _SPAWN_COPS and args:
                tn = resolve_code(sym, args[0])
                if tn is not None:
                    spawn_targets.add(tn)
                    if tn[0] != sym:
                        script_out[sym].add(tn[0])
            elif op == "cop.choice_menu" and len(args) >= 3:
                tn = resolve_code(sym, args[2])
                if (
                    tn is not None
                    and tn[0] == sym
                    and tn[1] + 1 < n
                    and lines[tn[1] + 1].startswith("table.u16_local")
                ):
                    tm = _BRACKET_RE.search(lines[tn[1] + 1])
                    if tm:
                        for ctok in tm.group(1).split(","):
                            cn = resolve_code(sym, ctok)
                            if cn is not None:
                                cfg_edges[(sym, i)].append(
                                    (cn[0], cn[1], "choice", None)
                                )
                                if cn[0] != sym:
                                    script_out[sym].add(cn[0])
                fall = False
            elif op == "cop.jump_indexed" and len(args) >= 2:
                tn = resolve_code(sym, args[1])
                if (
                    tn is not None
                    and tn[0] == sym
                    and tn[1] + 1 < n
                    and lines[tn[1] + 1].startswith("table.u16_local")
                ):
                    tm = _BRACKET_RE.search(lines[tn[1] + 1])
                    if tm:
                        for ctok in tm.group(1).split(","):
                            cn = resolve_code(sym, ctok)
                            if cn is not None:
                                cfg_edges[(sym, i)].append(
                                    (cn[0], cn[1], "jump_idx", None)
                                )
                                if cn[0] != sym:
                                    script_out[sym].add(cn[0])
                fall = False
            elif op in _JMP_COPS and args:
                tn = resolve_code(sym, args[0])
                if tn is not None:
                    cfg_edges[(sym, i)].append((tn[0], tn[1], "jmp", None))
                    if tn[0] != sym:
                        script_out[sym].add(tn[0])
                if op in ("cop.goto_long_yield", "cop.jmp_long"):
                    fall = False
            elif op in ("jmp.abs", "bra", "jml") and args:
                tn = resolve_code(sym, args[0])
                if tn is not None:
                    cfg_edges[(sym, i)].append((tn[0], tn[1], "jmp", None))
                    if tn[0] != sym:
                        script_out[sym].add(tn[0])
                fall = False
            elif op in _COND_BRANCH_65816 and args:
                tn = resolve_code(sym, args[0])
                if tn is not None:
                    cfg_edges[(sym, i)].append((tn[0], tn[1], "br", None))
                    if tn[0] != sym:
                        script_out[sym].add(tn[0])
            elif op in _TERM_OPS:
                fall = False
            elif op.startswith(_COND_COP_PREFIXES) or op == "cop.give_item":
                for atok in args[1:]:
                    if atok.startswith(("@", "sc.")) or "::" in atok:
                        tn = resolve_code(sym, atok)
                        if tn is not None:
                            cfg_edges[(sym, i)].append((tn[0], tn[1], "br", None))
                            if tn[0] != sym:
                                script_out[sym].add(tn[0])

            if fall and i + 1 < n:
                cfg_edges[(sym, i)].append((sym, i + 1, "fall", None))

    # 6. Map entity_spawns.json & aux_tasks.json -> root scripts & banners.
    script_maps: dict[str, set[int]] = defaultdict(set)
    spawn_roots: set[tuple[str, int]] = set()
    banner_maps: dict[str, list[int]] = defaultdict(list)
    banner_spawn_list: dict[str, str] = {}

    def _spawn_entry_sym(entry: dict[str, Any]) -> str | None:
        s_sym = entry.get("script_symbol") or entry.get("script_id")
        if isinstance(s_sym, str) and s_sym in script_info:
            return s_sym
        s24 = _parse_int(entry.get("script_snes24"))
        if s24 is None:
            return None
        pc = _snes_to_pc(s24)
        return pc_to_script.get(pc) or _pc_in_sorted_ranges(script_ranges, pc)[0]

    es_path = tables_dir / "entity_spawns.json"
    if es_path.is_file():
        es = _read_json(es_path)
        lists_by_id = {
            str(lst["id"]): lst for lst in es.get("lists", []) if "id" in lst
        }
        for mid, lid in enumerate(es.get("map_refs", [])):
            lst = lists_by_id.get(str(lid))
            if not lst:
                continue
            bref = lst.get("banner_ref")
            if isinstance(bref, str) and bref in str_meta:
                banner_maps[bref].append(mid)
                banner_spawn_list.setdefault(bref, str(lid))
            for sp_ent in lst.get("spawns", []):
                sym = _spawn_entry_sym(sp_ent)
                if sym is not None:
                    script_maps[sym].add(mid)
                    spawn_roots.add((sym, 0))

    aux_path = tables_dir / "aux_tasks.json"
    if aux_path.is_file():
        aux = _read_json(aux_path)
        aux_by_id = {
            str(lst["id"]): lst for lst in aux.get("lists", []) if "id" in lst
        }
        for mid, ref in enumerate(aux.get("map_refs", [])):
            if not isinstance(ref, dict):
                continue
            lst = aux_by_id.get(str(ref.get("list_id") or ""))
            if not lst:
                continue
            start_idx = int(ref.get("start_index", 0))
            for task in lst.get("tasks", [])[start_idx:]:
                sym = _spawn_entry_sym(task)
                if sym is not None:
                    script_maps[sym].add(mid)
                    spawn_roots.add((sym, 0))

    # Propagate map ownership across inter-script edges (deterministic order).
    map_queue: deque[tuple[str, int]] = deque(
        (sym, mid)
        for sym in sorted(script_maps)
        for mid in sorted(script_maps[sym])
    )
    while map_queue:
        u, mid = map_queue.popleft()
        for v in sorted(script_out.get(u, ())):
            if mid not in script_maps[v]:
                script_maps[v].add(mid)
                map_queue.append((v, mid))

    # 7. Worklist dataflow: trigger kinds & MUST flag guards.
    for sym in sorted(script_info):
        info = script_info[sym]
        if info["decl"] in ("entity", "aux") and (sym, 0) not in cb_targets:
            spawn_roots.add((sym, 0))

    roots = sorted(
        r
        for r in (spawn_roots | spawn_targets)
        if r[0] in script_info and script_info[r[0]]["decl"] != "raw"
    )

    node_trig: dict[tuple[str, int], set[str]] = defaultdict(set)
    node_must: dict[tuple[str, int], set[tuple[str, int, int]]] = {}
    work: deque[tuple[str, int]] = deque()
    for root in roots:
        node_trig[root].add("init")
        node_must[root] = set()
        work.append(root)

    steps = 0
    max_steps = 1_000_000
    while work and steps < max_steps:
        steps += 1
        u = work.popleft()
        ut = node_trig[u]
        umust = node_must[u]
        for vs, vi, ek, cond in cfg_edges.get(u, ()):
            v = (vs, vi)
            nt = {ek[3:]} if ek.startswith("cb:") else set(ut)
            if cond is not None:
                nmust = {
                    c for c in umust if not (c[0] == cond[0] and c[1] == cond[1])
                } | {cond}
            else:
                nmust = set(umust)
            changed = False
            if not nt.issubset(node_trig[v]):
                node_trig[v] |= nt
                changed = True
            if v not in node_must:
                node_must[v] = nmust
                changed = True
            else:
                inter = node_must[v] & nmust
                if inter != node_must[v]:
                    node_must[v] = inter
                    changed = True
            if changed:
                work.append(v)

    # 8. In-text references ({call}, {jump}, {tbl}, continues_into).
    text_out: dict[str, list[tuple[str, str]]] = defaultdict(list)
    text_in: dict[str, list[tuple[str, str]]] = defaultdict(list)
    tbl_in_text: dict[str, list[str]] = defaultdict(list)

    for key in sorted(str_meta):
        meta = str_meta[key]
        if meta["engine"] != "dialogue" or meta["is_banner"]:
            continue
        for tm in _MARKUP_REF_RE.finditer(meta["markup"]):
            kd, arg = tm.group(1), tm.group(2).strip()
            if kd in ("call", "jump"):
                target = resolve_str(arg)
                if target is None:
                    hm = _HEX_LITERAL_RE.search(arg)
                    if hm:
                        hv = int(hm.group(1), 16)
                        if hv < 0x10000 and meta["pc"] is not None:
                            tpc = (meta["pc"] // 0x10000) * 0x10000 + hv
                        elif hv >= 0x800000:
                            tpc = _snes_to_pc(hv)
                        else:
                            tpc = hv
                        target, _ = _pc_in_sorted_ranges(str_ranges, tpc)
                if target is not None and target in str_meta:
                    text_out[key].append((kd, target))
                    text_in[target].append((key, kd))
            else:
                tbl_in_text[arg].append(key)
        ci = meta["continues_into"]
        if isinstance(ci, str) and ci in str_meta:
            text_out[key].append(("continues_into", ci))
            text_in[ci].append((key, "continues_into"))

    tbl_arg_to_file: dict[str, str] = {}
    for arg in sorted(tbl_in_text):
        srcs = tbl_in_text[arg]
        first = arg.split(",", 1)[0].strip()
        if first in ptrtbl_atom_to_file:
            tbl_arg_to_file[arg] = ptrtbl_atom_to_file[first]
            continue
        if first in ptrtbl_entries:
            tbl_arg_to_file[arg] = first
            continue
        hm = _HEX_LITERAL_RE.search(first)
        if hm:
            hv = int(hm.group(1), 16)
            src_pc = str_meta[srcs[0]]["pc"]
            src_bank = (src_pc // 0x10000) if src_pc is not None else None
            for pc in sorted(ptrtbl_pc_to_file):
                if pc == hv or (
                    (pc % 0x10000) == hv
                    and (src_bank is None or pc // 0x10000 == src_bank)
                ):
                    tbl_arg_to_file[arg] = ptrtbl_pc_to_file[pc]
                    break

    # 9. Opaque core/gap references & choice specs.
    core_refs = _scan_opaque_core_refs(lifted_path, atoms_list, pc_to_str_key, str_meta)
    choice_specs = _extract_choice_specs(script_info, resolve_str)

    # 10. Assemble deduplicated LineRefRecord & LineFlagRecord + per-line bags.
    per_line: dict[str, dict[str, Any]] = {
        k: {
            "kasm": [],
            "raw": [],
            "core": list(core_refs.get(k, ())),
            "ptrtbl": sorted(str_in_ptrtbl.get(k, ())),
            "tparent": sorted(text_in.get(k, ())),
            "maps": set(),
            "scripts": set(),
            "trigs": set(),
            "must_bits": [],  # list of (bit, pol) per callsite for intersection
        }
        for k in sorted(str_meta)
    }

    # Disambiguate rare duplicate (line_id, script_id, op_kind, site_snes24) sites.
    ref_map: dict[tuple[str, str, str, str], LineRefRecord] = {}
    flag_set: set[LineFlagRecord] = set()

    def _add_ref(
        line_id: str,
        map_id: int | None,
        script_id: str,
        op_kind: str,
        site_snes24: str,
    ) -> tuple[str, str, str]:
        site = site_snes24
        key = (line_id, script_id, op_kind, site)
        if key in ref_map:
            suffix = 2
            while (line_id, script_id, op_kind, f"{site}#{suffix}") in ref_map:
                suffix += 1
            site = f"{site}#{suffix}"
            key = (line_id, script_id, op_kind, site)
        ref_map[key] = LineRefRecord(
            line_id=line_id,
            map_id=map_id,
            script_id=script_id,
            op_kind=op_kind,
            site_snes24=site,
            actor_entity_id=None,
        )
        return (script_id, op_kind, site)

    for sym, stmt_idx, op, line_id, site in sorted(
        kasm_call_sites, key=lambda x: (x[3], x[0], x[2], x[1])
    ):
        op_kind = _DLG_OP_KINDS[op]
        maps = script_maps.get(sym, set())
        ref_mid = next(iter(maps)) if len(maps) == 1 else None
        ref_key = _add_ref(line_id, ref_mid, sym, op_kind, site)
        bag = per_line[line_id]
        bag["kasm"].append((sym, stmt_idx, op))
        bag["scripts"].add(sym)
        bag["maps"] |= maps
        bag["trigs"] |= node_trig.get((sym, stmt_idx), {"unreached_block"})
        site_bits: set[tuple[int, int]] = set()
        for cond in sorted(node_must.get((sym, stmt_idx), ())):
            if cond[0] != "flag":
                continue
            _, bit, pol = cond
            fid = _event_flag_id(bit)
            if fid is None or pol not in (0, 1):
                continue
            site_bits.add((bit, pol))
            flag_set.add(
                LineFlagRecord(
                    line_id=line_id,
                    ref_key=ref_key,
                    flag_id=fid,
                    polarity=pol,
                )
            )
        bag["must_bits"].append(site_bits)

    for raw_sym, op_kind, site, line_id in sorted(set(raw_call_sites)):
        maps = script_maps.get(raw_sym, set())
        ref_mid = next(iter(maps)) if len(maps) == 1 else None
        _add_ref(line_id, ref_mid, raw_sym, op_kind, site)
        bag = per_line[line_id]
        bag["raw"].append((raw_sym, site))
        bag["scripts"].add(raw_sym)
        bag["maps"] |= maps

    for line_id in sorted(core_refs):
        for site, op_kind, owner_id in core_refs[line_id]:
            _add_ref(line_id, None, owner_id, op_kind, site)

    for line_id in sorted(str_in_ptrtbl):
        for tbl_name, idx in sorted(set(str_in_ptrtbl[line_id])):
            _add_ref(line_id, None, tbl_name, "text_ptr", f"idx:{idx}")

    for line_id in sorted(str_meta):
        if not str_meta[line_id]["is_banner"]:
            continue
        mids = sorted(set(banner_maps.get(line_id, ())))
        ref_mid = mids[0] if len(mids) == 1 else None
        sl_id = banner_spawn_list.get(line_id, line_id.removeprefix("banner."))
        _add_ref(line_id, ref_mid, sl_id, "banner", "")
        per_line[line_id]["maps"].update(mids)

    # Record in-text parent edges ({call}, {jump}, continues_into) & {tbl}.
    for src in sorted(text_out):
        for kd, tgt in text_out[src]:
            op_kind = "continues_into" if kd == "continues_into" else f"text_{kd}"
            _add_ref(tgt, None, src, op_kind, "")

    for arg in sorted(tbl_in_text):
        fname = tbl_arg_to_file.get(arg)
        if not fname or fname not in ptrtbl_entries:
            continue
        for ref in ptrtbl_entries[fname]:
            if ref is None or ref not in per_line:
                continue
            for src in tbl_in_text[arg]:
                pair = (src, f"tbl:{fname}")
                if pair not in per_line[ref]["tparent"]:
                    per_line[ref]["tparent"].append(pair)

    # Propagate maps & scripts along text-to-text and {tbl} edges to fixed point.
    changed = True
    while changed:
        changed = False
        for src in sorted(str_meta):
            sbag = per_line[src]
            for _, tgt in text_out.get(src, ()):
                tbag = per_line[tgt]
                for field_name in ("maps", "scripts"):
                    before = len(tbag[field_name])
                    tbag[field_name] |= sbag[field_name]
                    if len(tbag[field_name]) > before:
                        changed = True
        for arg in sorted(tbl_in_text):
            fname = tbl_arg_to_file.get(arg)
            if not fname or fname not in ptrtbl_entries:
                continue
            for ref in ptrtbl_entries[fname]:
                if ref is None or ref not in per_line:
                    continue
                tbag = per_line[ref]
                for src in tbl_in_text[arg]:
                    sbag = per_line[src]
                    for field_name in ("maps", "scripts"):
                        before = len(tbag[field_name])
                        tbag[field_name] |= sbag[field_name]
                        if len(tbag[field_name]) > before:
                            changed = True

    # 11. Build KB lookups (zones, flag -> first beat, map -> beats).
    line_to_zone: dict[str, dict[str, Any]] = {}
    beat_ord: dict[str, int] = {}
    optional_beats: set[str] = set()
    state_to_beat: dict[str, str] = {}
    map_beats: dict[int, list[str]] = defaultdict(list)
    flag_first_beat: dict[str, str] = {}
    transient_flags: set[str] = set()

    if isinstance(kb_data, dict):
        for beat in kb_data.get("beats", []):
            bid = str(beat["beat_id"])
            ord_val = int(beat["ord"])
            beat_ord[bid] = ord_val
            if beat.get("optional") or beat.get("is_optional"):
                optional_beats.add(bid)
            for st in beat.get("anchor_states", []):
                state_to_beat.setdefault(str(st), bid)
            for mid in beat.get("map_ids", []):
                map_beats[int(mid)].append(bid)
        for mid in map_beats:
            map_beats[mid] = sorted(set(map_beats[mid]), key=lambda b: beat_ord[b])
        for rec in kb_data.get("event_flags", []):
            fid = str(rec["flag_id"])
            fs = rec.get("first_state")
            if isinstance(fs, str) and fs in state_to_beat:
                flag_first_beat[fid] = state_to_beat[fs]
            if rec.get("transient_or_cleared"):
                transient_flags.add(fid)
        for zone in kb_data.get("extension_zones", []):
            for lid in zone.get("line_ids", []):
                line_to_zone.setdefault(str(lid), zone)

    # 12. Build LineAttribution for every corpus line.
    line_meta: dict[str, LineAttribution] = {}
    for key in sorted(str_meta):
        meta = str_meta[key]
        bag = per_line[key]
        engine = meta["engine"]
        is_banner = meta["is_banner"]

        if is_banner:
            reach = "banner"
        elif engine == "dialogue":
            if bag["kasm"]:
                reach = "kasm_direct"
            elif bag["tparent"]:
                kinds = {kd.split(":", 1)[0] for _, kd in bag["tparent"]}
                if "tbl" in kinds and "continues_into" in kinds:
                    reach = "text_ref_tbl_and_fallthrough"
                elif "tbl" in kinds:
                    reach = "text_ref_tbl"
                elif "continues_into" in kinds:
                    reach = "text_ref_continues_into"
                elif "call" in kinds:
                    reach = "text_ref_call"
                else:
                    reach = "text_ref_other"
            elif bag["ptrtbl"]:
                reach = "text_ptr"
            elif bag["raw"]:
                reach = "raw_kasm"
            elif bag["core"]:
                owners = {owner for _, _, owner in bag["core"]}
                if any(o.startswith("raw.bank89.") for o in owners):
                    reach = "core_split_raw_bank89"
                elif any(o.startswith("gap.") for o in owners):
                    reach = "core_gap_wrapper"
                else:
                    reach = "core_code_direct"
            elif meta["is_empty_term"]:
                reach = "empty_terminator_only"
            elif meta["length"] == 3:
                reach = "unreached_3byte_stub"
            else:
                reach = "unreached_orphan"
        elif bag["kasm"]:
            reach = "kasm_direct"
        elif bag["ptrtbl"]:
            reach = "text_ptr"
        else:
            reach = f"{engine}_pool"

        maps_sorted = sorted(bag["maps"])
        kasm_scripts = sorted({sym for sym, _, _ in bag["kasm"]})
        scripts_sorted = sorted(bag["scripts"])
        primary_map = maps_sorted[0] if len(maps_sorted) == 1 else None
        if len(kasm_scripts) == 1:
            primary_script = kasm_scripts[0]
        elif len(scripts_sorted) == 1:
            primary_script = scripts_sorted[0]
        else:
            primary_script = None
        trigger_kind = _resolve_trigger_kind(bag["trigs"], reach, is_banner, engine)

        zone = line_to_zone.get(key)
        zone_id = str(zone["zone_id"]) if zone is not None else None
        has_choice = key in choice_specs
        speaker_conf = "ui" if (is_banner or engine == "menu") else "unknown"

        # Compute conservative state-beat window from persistent MUST guards, zone, and map.
        min_beat: str | None = None
        max_beat: str | None = None
        if bag["must_bits"] and beat_ord:
            common = set.intersection(*bag["must_bits"])
            set_beats: list[str] = []
            clr_beats: list[str] = []
            for bit, pol in sorted(common):
                if bit in _EPHEMERAL_EVENT_BITS:
                    continue
                fid = _event_flag_id(bit)
                if fid is None or fid not in flag_first_beat:
                    continue
                if pol == 1:
                    set_beats.append(flag_first_beat[fid])
                elif (
                    pol == 0
                    and fid not in transient_flags
                    and flag_first_beat[fid] not in optional_beats
                ):
                    clr_beats.append(flag_first_beat[fid])
            if set_beats:
                min_beat = max(set_beats, key=lambda b: beat_ord[b])
            if clr_beats:
                max_beat = min(clr_beats, key=lambda b: beat_ord[b])

        if zone is not None and beat_ord:
            z_from = zone.get("available_from_beat")
            z_until = zone.get("available_until_beat")
            if isinstance(z_from, str) and z_from in beat_ord:
                if min_beat is None or beat_ord[z_from] > beat_ord[min_beat]:
                    min_beat = z_from
            if isinstance(z_until, str) and z_until in beat_ord:
                if max_beat is None or beat_ord[z_until] < beat_ord[max_beat]:
                    max_beat = z_until
        elif primary_map is not None and primary_map in map_beats and min_beat is None:
            min_beat = map_beats[primary_map][0]

        if (
            min_beat is not None
            and max_beat is not None
            and beat_ord.get(min_beat, 0) > beat_ord.get(max_beat, 0)
        ):
            max_beat = None

        line_meta[key] = LineAttribution(
            line_id=key,
            primary_map_id=primary_map,
            primary_script_id=primary_script,
            trigger_kind=trigger_kind,
            reachability=reach,
            zone_id=zone_id,
            has_choice=has_choice,
            speaker_entity_id=None,
            speaker_conf=speaker_conf,
            min_state_beat=min_beat,
            max_state_beat=max_beat,
        )

    sorted_refs = tuple(ref_map[k] for k in sorted(ref_map))
    sorted_flags = tuple(
        sorted(
            flag_set,
            key=lambda f: (
                f.line_id,
                f.ref_key is not None,
                f.ref_key if f.ref_key is not None else ("", "", ""),
                f.flag_id,
                f.polarity,
            ),
        )
    )
    return AttributionResult(
        refs=sorted_refs,
        flags=sorted_flags,
        line_meta=line_meta,
        choice_specs=choice_specs,
    )
