#!/usr/bin/env python3
"""Audit a Sylph persistent knowledge base directory for Sozo lifting progress.

Reads ``world/rom_map.toml`` (required) plus optional ``world/cdl.bin``,
``code/routines.toml``, ``state/memory.toml``, ``states/*.state``,
``states/state_tree.toml``, and ``game.toml``.

Uses Python 3 stdlib only (``tomllib`` on Python 3.11+ with a minimal pure-Python
fallback for earlier 3.x releases).
"""

from __future__ import annotations

import argparse
import bisect
import json
import math
import re
import sys
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Any

try:
    import tomllib  # type: ignore[import-not-found]
except ModuleNotFoundError:  # pragma: no cover - exercised directly via fallback tests
    tomllib = None  # type: ignore[assignment]

AUDIT_SCHEMA_VERSION = "sozo-kb-audit/1"

# CDL byte bitflags matching sylph.debug.DebugTracer.
CDL_EXEC_OPCODE = 0x01
CDL_EXEC_OPERAND = 0x02
CDL_EXEC_MASK = CDL_EXEC_OPCODE | CDL_EXEC_OPERAND
CDL_READ_DATA = 0x04
CDL_M_8BIT = 0x08
CDL_X_8BIT = 0x10
CDL_DMA_SOURCE = 0x20
CDL_APU_SOURCE = 0x40

_EXEC_TRANS = bytes(1 if (b & CDL_EXEC_MASK) else 0 for b in range(256))
_OPCODE_TRANS = bytes(1 if (b & CDL_EXEC_OPCODE) else 0 for b in range(256))
_RUN_RE = re.compile(rb"\x01+")


# ---------------------------------------------------------------------------
# Minimal TOML parser fallback (for Python < 3.11)
# ---------------------------------------------------------------------------


def _strip_toml_comment(line: str) -> str:
    in_double = False
    in_single = False
    escaped = False
    for idx, ch in enumerate(line):
        if in_double:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_double = False
        elif in_single:
            if ch == "'":
                in_single = False
        else:
            if ch == '"':
                in_double = True
            elif ch == "'":
                in_single = True
            elif ch == "#":
                return line[:idx]
    return line


def _unescape_basic_string(raw: str) -> str:
    out: list[str] = []
    i = 0
    n = len(raw)
    simple = {
        "b": "\b",
        "t": "\t",
        "n": "\n",
        "f": "\f",
        "r": "\r",
        '"': '"',
        "\\": "\\",
    }
    while i < n:
        ch = raw[i]
        if ch == "\\" and i + 1 < n:
            nxt = raw[i + 1]
            if nxt in simple:
                out.append(simple[nxt])
                i += 2
            elif nxt == "u" and i + 6 <= n:
                out.append(chr(int(raw[i + 2 : i + 6], 16)))
                i += 6
            elif nxt == "U" and i + 10 <= n:
                out.append(chr(int(raw[i + 2 : i + 10], 16)))
                i += 10
            else:
                out.append(nxt)
                i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def _split_top_level(text: str, sep: str = ",") -> list[str]:
    parts: list[str] = []
    buf: list[str] = []
    depth = 0
    in_double = False
    in_single = False
    escaped = False
    for ch in text:
        if in_double:
            buf.append(ch)
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_double = False
        elif in_single:
            buf.append(ch)
            if ch == "'":
                in_single = False
        else:
            if ch == '"':
                in_double = True
                buf.append(ch)
            elif ch == "'":
                in_single = True
                buf.append(ch)
            elif ch in "[{":
                depth += 1
                buf.append(ch)
            elif ch in "]}":
                depth -= 1
                buf.append(ch)
            elif ch == sep and depth == 0:
                parts.append("".join(buf).strip())
                buf = []
            else:
                buf.append(ch)
    tail = "".join(buf).strip()
    if tail:
        parts.append(tail)
    return parts


def _split_key_value(line: str) -> tuple[str, str]:
    in_double = False
    in_single = False
    escaped = False
    for idx, ch in enumerate(line):
        if in_double:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_double = False
        elif in_single:
            if ch == "'":
                in_single = False
        else:
            if ch == '"':
                in_double = True
            elif ch == "'":
                in_single = True
            elif ch == "=":
                return line[:idx].strip(), line[idx + 1 :].strip()
    raise ValueError(f"Expected '=' in TOML assignment: {line!r}")


def _unquote_key(raw: str) -> str:
    s = raw.strip()
    if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
        return _unescape_basic_string(s[1:-1])
    if len(s) >= 2 and s[0] == "'" and s[-1] == "'":
        return s[1:-1]
    return s


def _parse_dotted_key(raw: str) -> list[str]:
    return [_unquote_key(part) for part in _split_top_level(raw, ".") if part]


def _parse_toml_value(raw: str) -> Any:
    s = raw.strip()
    if not s:
        raise ValueError("Empty TOML value")
    if s.startswith('"""') and s.endswith('"""') and len(s) >= 6:
        inner = s[3:-3]
        if inner.startswith("\r\n"):
            inner = inner[2:]
        elif inner.startswith("\n"):
            inner = inner[1:]
        return _unescape_basic_string(inner)
    if s.startswith("'''") and s.endswith("'''") and len(s) >= 6:
        inner = s[3:-3]
        if inner.startswith("\r\n"):
            inner = inner[2:]
        elif inner.startswith("\n"):
            inner = inner[1:]
        return inner
    if s.startswith('"') and s.endswith('"') and len(s) >= 2:
        return _unescape_basic_string(s[1:-1])
    if s.startswith("'") and s.endswith("'") and len(s) >= 2:
        return s[1:-1]
    if s == "true":
        return True
    if s == "false":
        return False
    if s.startswith("[") and s.endswith("]"):
        inner = s[1:-1].strip()
        if not inner:
            return []
        return [_parse_toml_value(item) for item in _split_top_level(inner, ",") if item]
    if s.startswith("{") and s.endswith("}"):
        inner = s[1:-1].strip()
        table: dict[str, Any] = {}
        if not inner:
            return table
        for item in _split_top_level(inner, ","):
            if not item:
                continue
            k, v = _split_key_value(item)
            parts = _parse_dotted_key(k)
            cur = table
            for seg in parts[:-1]:
                nxt = cur.setdefault(seg, {})
                if not isinstance(nxt, dict):
                    raise ValueError(f"Key conflict in inline table at {seg!r}")
                cur = nxt
            cur[parts[-1]] = _parse_toml_value(v)
        return table
    cleaned = s.replace("_", "")
    if cleaned.startswith(("0x", "0X", "0o", "0O", "0b", "0B")):
        return int(cleaned, 0)
    if re.fullmatch(r"[+-]?\d+", cleaned):
        return int(cleaned, 10)
    if re.fullmatch(r"[+-]?(\d+\.\d*|\.\d+|\d+)([eE][+-]?\d+)?", cleaned):
        return float(cleaned)
    raise ValueError(f"Unsupported TOML value: {s!r}")


def _brackets_balanced(text: str) -> bool:
    depth = 0
    in_double = False
    in_single = False
    escaped = False
    for ch in text:
        if in_double:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_double = False
        elif in_single:
            if ch == "'":
                in_single = False
        else:
            if ch == '"':
                in_double = True
            elif ch == "'":
                in_single = True
            elif ch in "[{":
                depth += 1
            elif ch in "]}":
                depth -= 1
    return depth <= 0 and not in_double and not in_single


def _parse_toml_fallback(text: str) -> dict[str, Any]:
    root: dict[str, Any] = {}
    current: dict[str, Any] = root
    lines = text.splitlines()
    idx = 0
    while idx < len(lines):
        stripped = _strip_toml_comment(lines[idx]).strip()
        idx += 1
        if not stripped:
            continue
        if stripped.startswith("[[") and stripped.endswith("]]"):
            keys = _parse_dotted_key(stripped[2:-2].strip())
            target: Any = root
            for seg in keys[:-1]:
                target = target.setdefault(seg, {})
                if isinstance(target, list):
                    target = target[-1]
            arr = target.setdefault(keys[-1], [])
            if not isinstance(arr, list):
                raise ValueError(f"Key {keys[-1]!r} is not an array of tables")
            new_table: dict[str, Any] = {}
            arr.append(new_table)
            current = new_table
            continue
        if stripped.startswith("[") and stripped.endswith("]"):
            keys = _parse_dotted_key(stripped[1:-1].strip())
            target = root
            for seg in keys:
                nxt = target.setdefault(seg, {})
                if isinstance(nxt, list):
                    nxt = nxt[-1]
                target = nxt
            if not isinstance(target, dict):
                raise ValueError(f"Key {keys!r} is not a table")
            current = target
            continue

        key_raw, val_raw = _split_key_value(stripped)
        while not _brackets_balanced(val_raw) and idx < len(lines):
            val_raw += "\n" + _strip_toml_comment(lines[idx]).strip()
            idx += 1
        keys = _parse_dotted_key(key_raw)
        target = current
        for seg in keys[:-1]:
            nxt = target.setdefault(seg, {})
            if not isinstance(nxt, dict):
                raise ValueError(f"Key conflict at {seg!r}")
            target = nxt
        target[keys[-1]] = _parse_toml_value(val_raw)
    return root


def load_toml_text(text: str) -> dict[str, Any]:
    """Parse TOML using stdlib ``tomllib`` when available, else the fallback."""
    if tomllib is not None:
        return dict(tomllib.loads(text))
    return _parse_toml_fallback(text)


def load_toml_file(path: Path) -> dict[str, Any]:
    return load_toml_text(path.read_text(encoding="utf-8"))


# ---------------------------------------------------------------------------
# SNES address mapping & interval helpers
# ---------------------------------------------------------------------------


def _normalize_mapper(raw: str | None) -> str | None:
    if not raw:
        return None
    low = raw.strip().lower()
    if "exhirom" in low:
        return "ExHiROM"
    if "hirom" in low:
        return "HiROM"
    if "lorom" in low:
        return "LoROM"
    return None


def _compute_mirror_steps(physical_size: int) -> tuple[int, list[tuple[int, int]]]:
    """Match ``sylph.core.Cart.expandToPowerOfTwo`` mirror steps."""
    if physical_size <= 0:
        return 0, []
    bus_size = 0x8000
    while physical_size > bus_size:
        bus_size <<= 1
    length = physical_size
    steps: list[tuple[int, int]] = []
    test = 1
    while length < bus_size:
        if length & test:
            steps.append((length, test))
            length += test
        test <<= 1
    return bus_size, steps


def _fold_offset(off: int, physical_size: int, steps: list[tuple[int, int]]) -> int:
    if off < 0 or off < physical_size:
        return off
    cur = off
    for dst, length in reversed(steps):
        if dst <= cur < dst + length:
            cur -= length
    if cur >= physical_size and physical_size > 0:
        cur %= physical_size
    return cur


def _parse_rom_offset(value: Any) -> int:
    if isinstance(value, bool):
        raise ValueError(f"Boolean is not a valid offset: {value!r}")
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        s = value.strip()
        if s.startswith(("0x", "0X")):
            return int(s[2:], 16)
        if s.startswith("$"):
            return int(s[1:], 16)
        # Sylph KnowledgeBase.java parses region offset strings as unsigned hex.
        return int(s, 16)
    raise ValueError(f"Unsupported offset value: {value!r}")


def _parse_snes_address(raw: Any) -> int | None:
    """Parse ``rom:c08fea``, ``$C0:8FEA``, ``C0:8FEA``, ``0xC08FEA``, or int to 24-bit CPU addr."""
    if isinstance(raw, bool):
        return None
    if isinstance(raw, int):
        return raw & 0xFFFFFF if raw >= 0 else None
    if not isinstance(raw, str):
        return None
    s = raw.strip().lower()
    if s.startswith(("wram:", "sram:", "vram:", "cgram:", "oam:", "aram:")):
        return None
    if s.startswith("rom:"):
        s = s[4:]
    s = s.lstrip("$")
    if s.startswith("0x"):
        s = s[2:]
    s = s.replace(":", "")
    if not s or not re.fullmatch(r"[0-9a-f]{1,6}", s):
        return None
    return int(s, 16)


def cpu_to_rom_offset(
    cpu24: int,
    mapper: str,
    physical_size: int,
    bus_size: int,
    mirror_steps: list[tuple[int, int]],
) -> int | None:
    """Convert a 24-bit SNES CPU address to a physical ROM offset, or ``None``."""
    if physical_size <= 0 or bus_size <= 0:
        return None
    bank = (cpu24 >> 16) & 0xFF
    adr = cpu24 & 0xFFFF
    if bank in (0x7E, 0x7F):
        return None
    mask = bus_size - 1
    bus_off: int | None = None
    if mapper == "LoROM":
        if ((0x70 <= bank < 0x7E) or bank >= 0xF0) and adr < 0x8000:
            return None
        b = bank & 0x7F
        if adr >= 0x8000 or b >= 0x40:
            bus_off = ((b << 15) | (adr & 0x7FFF)) & mask
    elif mapper == "ExHiROM":
        if 0x80 <= bank <= 0xBF and 0x6000 <= adr < 0x8000:
            return None
        second_half = bank < 0x80
        b7 = bank & 0x7F
        if adr >= 0x8000 or b7 >= 0x40:
            bus_off = (((b7 & 0x3F) << 16) | (0x400000 if second_half else 0) | adr) & mask
    else:  # HiROM
        b = bank & 0x7F
        if b < 0x40 and 0x6000 <= adr < 0x8000:
            return None
        if adr >= 0x8000 or b >= 0x40:
            bus_off = (((b & 0x3F) << 16) | adr) & mask
    if bus_off is None:
        return None
    return _fold_offset(bus_off, physical_size, mirror_steps)


def rom_offset_to_snes(offset: int, mapper: str) -> str:
    """Format a linear physical ROM offset as canonical ``BB:AAAA``."""
    if mapper == "LoROM":
        bank = (offset >> 15) & 0x7F
        adr = 0x8000 | (offset & 0x7FFF)
        return f"{bank:02X}:{adr:04X}"
    if mapper == "ExHiROM":
        adr = offset & 0xFFFF
        bank6 = (offset >> 16) & 0x3F
        if offset & 0x400000:
            if bank6 >= 0x3E:
                return f"{bank6:02X}:{adr:04X}" if adr >= 0x8000 else f"unmapped(0x{offset:06X})"
            return f"{0x40 | bank6:02X}:{adr:04X}"
        return f"{0xC0 | bank6:02X}:{adr:04X}"
    bank = 0xC0 | ((offset >> 16) & 0x3F)
    adr = offset & 0xFFFF
    return f"{bank:02X}:{adr:04X}"


def _merge_intervals(intervals: list[tuple[int, int]]) -> list[tuple[int, int]]:
    """Merge inclusive ``(start, end)`` intervals."""
    if not intervals:
        return []
    ordered = sorted(intervals)
    merged: list[tuple[int, int]] = [ordered[0]]
    for s, e in ordered[1:]:
        ps, pe = merged[-1]
        if s <= pe + 1:
            if e > pe:
                merged[-1] = (ps, e)
        else:
            merged.append((s, e))
    return merged


def _intervals_len(intervals: list[tuple[int, int]]) -> int:
    return sum(e - s + 1 for s, e in intervals)


def _subtract_intervals(
    base: list[tuple[int, int]],
    cut: list[tuple[int, int]],
) -> list[tuple[int, int]]:
    """Subtract merged inclusive intervals ``cut`` from merged ``base``."""
    if not base or not cut:
        return list(base)
    out: list[tuple[int, int]] = []
    j = 0
    m = len(cut)
    for bs, be in base:
        cur = bs
        while j < m and cut[j][1] < cur:
            j += 1
        k = j
        while k < m and cut[k][0] <= be:
            cs, ce = cut[k]
            if cs > cur:
                out.append((cur, cs - 1))
            if ce + 1 > cur:
                cur = ce + 1
            if cur > be:
                break
            k += 1
        if cur <= be:
            out.append((cur, be))
    return out


def _clip_intervals_len(
    merged: list[tuple[int, int]],
    lo: int,
    hi: int,
) -> int:
    """Return total overlap length of sorted merged intervals with inclusive ``[lo, hi]``."""
    if not merged or lo > hi:
        return 0
    starts = [iv[0] for iv in merged]
    idx = max(0, bisect.bisect_right(starts, lo) - 1)
    total = 0
    n = len(merged)
    while idx < n:
        s, e = merged[idx]
        if s > hi:
            break
        if e >= lo:
            total += min(e, hi) - max(s, lo) + 1
        idx += 1
    return total


@dataclass(frozen=True)
class Region:
    start: int
    end: int
    kind: str
    role: str
    status: str
    label: str
    snes_span: str


def _detect_overlaps(regions: list[Region]) -> tuple[list[dict[str, Any]], int]:
    ordered = sorted(regions, key=lambda r: (r.start, r.end, r.label))
    active: list[Region] = []
    overlaps: list[dict[str, Any]] = []
    overlap_spans: list[tuple[int, int]] = []
    for cur in ordered:
        active = [r for r in active if r.end >= cur.start]
        for prev in active:
            os_ = max(prev.start, cur.start)
            oe_ = min(prev.end, cur.end)
            overlap_spans.append((os_, oe_))
            overlaps.append(
                {
                    "start": os_,
                    "end": oe_,
                    "length": oe_ - os_ + 1,
                    "first": {
                        "start": prev.start,
                        "end": prev.end,
                        "kind": prev.kind,
                        "label": prev.label,
                    },
                    "second": {
                        "start": cur.start,
                        "end": cur.end,
                        "kind": cur.kind,
                        "label": cur.label,
                    },
                }
            )
        active.append(cur)
    return overlaps, _intervals_len(_merge_intervals(overlap_spans))


def _fold_cdl(raw: bytes, physical_size: int) -> tuple[bytes, int]:
    """Fold a legacy power-of-two ``cdl.bin`` down to ``physical_size`` bytes."""
    if physical_size <= 0 or len(raw) <= physical_size:
        return raw, 0
    _, steps = _compute_mirror_steps(physical_size)
    folded = bytearray(raw[:physical_size])
    folded_bytes = 0
    for i in range(physical_size, len(raw)):
        b = raw[i]
        if b:
            dst = _fold_offset(i, physical_size, steps)
            folded[dst] |= b
            folded_bytes += 1
    return bytes(folded), folded_bytes


def _count_statuses(entries: list[dict[str, Any]]) -> dict[str, int]:
    counts = {"total": 0, "confirmed": 0, "hypothesis": 0, "refuted": 0, "other": 0}
    for entry in entries:
        counts["total"] += 1
        st = str(entry.get("status", "hypothesis")).strip().lower()
        if st in ("confirmed", "hypothesis", "refuted"):
            counts[st] += 1
        else:
            counts["other"] += 1
    return counts


def _infer_mapper(
    explicit: str,
    game_mapper: str | None,
    regions: list[Region],
    bank_size: int,
) -> str:
    if explicit != "auto":
        return explicit
    if game_mapper:
        norm = _normalize_mapper(game_mapper)
        if norm:
            return norm
    for reg in regions:
        if reg.snes_span:
            m = re.match(r"^\$?([0-9A-Fa-f]{2}):([0-9A-Fa-f]{4})", reg.snes_span.strip())
            if m:
                bank = int(m.group(1), 16)
                adr = int(m.group(2), 16)
                if bank >= 0xC0 or adr < 0x8000:
                    return "HiROM"
                return "LoROM"
    return "LoROM" if bank_size == 0x8000 else "HiROM"


def audit_kb(
    kb_dir: Path,
    *,
    rom_size_override: int | None = None,
    bank_size: int = 65536,
    top_n: int = 20,
    mapper_arg: str = "auto",
) -> dict[str, Any]:
    """Audit ``kb_dir`` and return a ``sozo-kb-audit/1`` dict."""
    if bank_size <= 0:
        raise ValueError("--bank-size must be > 0")
    if top_n < 0:
        raise ValueError("--top must be >= 0")
    if rom_size_override is not None and rom_size_override <= 0:
        raise ValueError("--rom-size must be > 0")

    rom_map_path = kb_dir / "world" / "rom_map.toml"
    if not rom_map_path.is_file():
        raise FileNotFoundError(f"Required KB file not found: {rom_map_path}")

    rom_map_doc = load_toml_file(rom_map_path)
    raw_regions = rom_map_doc.get("regions", [])
    if not isinstance(raw_regions, list):
        raise ValueError(f"{rom_map_path}: 'regions' must be an array of tables")

    warnings: list[str] = []
    game_meta: dict[str, Any] = {}
    game_toml_path = kb_dir / "game.toml"
    if game_toml_path.is_file():
        game_doc = load_toml_file(game_toml_path)
        rom_sec = game_doc.get("rom")
        if isinstance(rom_sec, dict):
            game_meta = {
                "slug": str(rom_sec.get("slug", "")),
                "title": str(rom_sec.get("title", "")).strip(),
                "mapper": str(rom_sec.get("mapper", "")),
                "sha256": str(rom_sec.get("sha256", "")),
                "crc32": str(rom_sec.get("crc32", "")),
            }
            for size_key in ("rom_size_bytes", "size_bytes", "physical_rom_size"):
                val = rom_sec.get(size_key)
                if isinstance(val, int) and not isinstance(val, bool) and val > 0:
                    game_meta["rom_size_bytes"] = val
                    break

    regions: list[Region] = []
    malformed_regions = 0
    for idx, entry in enumerate(raw_regions):
        if not isinstance(entry, dict):
            malformed_regions += 1
            warnings.append(f"regions[{idx}] is not a table")
            continue
        if "start_offset" not in entry or "end_offset" not in entry:
            malformed_regions += 1
            warnings.append(f"regions[{idx}] missing start_offset or end_offset")
            continue
        try:
            start = _parse_rom_offset(entry["start_offset"])
            end = _parse_rom_offset(entry["end_offset"])
        except ValueError as exc:
            malformed_regions += 1
            warnings.append(f"regions[{idx}] invalid offset: {exc}")
            continue
        if start < 0 or end < start:
            malformed_regions += 1
            warnings.append(
                f"regions[{idx}] invalid span start=0x{start:X} end=0x{end:X}"
            )
            continue
        kind = str(entry.get("kind") or "UNMAPPED").strip() or "UNMAPPED"
        role = str(entry.get("role") or "").strip()
        status = str(entry.get("status") or "").strip()
        label = str(
            entry.get("custom_label") or entry.get("name") or role or kind
        ).strip()
        snes_span = str(entry.get("snes_span") or "").strip()
        regions.append(
            Region(
                start=start,
                end=end,
                kind=kind,
                role=role,
                status=status,
                label=label,
                snes_span=snes_span,
            )
        )

    cdl_path = kb_dir / "world" / "cdl.bin"
    cdl_raw: bytes | None = cdl_path.read_bytes() if cdl_path.is_file() else None

    max_region_end = max((r.end for r in regions), default=-1)
    rom_size_source = "inferred"
    if rom_size_override is not None:
        rom_size = rom_size_override
        rom_size_source = "cli"
    elif cdl_raw is not None and len(cdl_raw) > 0:
        rom_size = len(cdl_raw)
        rom_size_source = "cdl.bin"
        if max_region_end >= rom_size:
            warnings.append(
                f"regions extend to 0x{max_region_end:X}, beyond cdl.bin length 0x{rom_size:X}; "
                "using max(cdl.bin, max_region_end + 1)"
            )
            rom_size = max_region_end + 1
    elif "rom_size_bytes" in game_meta:
        rom_size = int(game_meta["rom_size_bytes"])
        rom_size_source = "game.toml"
    elif max_region_end >= 0:
        rom_size = int(math.ceil((max_region_end + 1) / bank_size) * bank_size)
        rom_size_source = "rom_map.toml (rounded to bank_size)"
    else:
        rom_size = 0
        rom_size_source = "empty"

    out_of_range_regions = 0
    clipped_regions: list[Region] = []
    for reg in regions:
        if rom_size > 0 and reg.start >= rom_size:
            out_of_range_regions += 1
            continue
        end = min(reg.end, rom_size - 1) if rom_size > 0 else reg.end
        if end != reg.end:
            out_of_range_regions += 1
        clipped_regions.append(
            Region(
                start=reg.start,
                end=end,
                kind=reg.kind,
                role=reg.role,
                status=reg.status,
                label=reg.label,
                snes_span=reg.snes_span,
            )
        )
    if out_of_range_regions:
        warnings.append(
            f"{out_of_range_regions} region(s) extended past rom_size=0x{rom_size:X} and were clipped/ignored"
        )

    overlaps, overlap_bytes = _detect_overlaps(clipped_regions)

    active_spans: list[tuple[int, int]] = []
    padding_spans: list[tuple[int, int]] = []
    manual_spans: list[tuple[int, int]] = []
    code_region_spans: list[tuple[int, int]] = []
    by_kind_spans: dict[str, list[tuple[int, int]]] = {}
    by_kind_counts: Counter[str] = Counter()
    by_role_spans: dict[str, list[tuple[int, int]]] = {}
    by_role_counts: Counter[str] = Counter()

    for reg in clipped_regions:
        span = (reg.start, reg.end)
        by_kind_spans.setdefault(reg.kind, []).append(span)
        by_kind_counts[reg.kind] += 1
        role_key = reg.role if reg.role else "(none)"
        by_role_spans.setdefault(role_key, []).append(span)
        by_role_counts[role_key] += 1
        if reg.status.lower() == "manual":
            manual_spans.append(span)
        upper_kind = reg.kind.upper()
        if upper_kind == "PADDING":
            padding_spans.append(span)
        elif upper_kind != "UNMAPPED":
            active_spans.append(span)
            if upper_kind == "CODE":
                code_region_spans.append(span)

    merged_active = _merge_intervals(active_spans)
    merged_padding = _subtract_intervals(_merge_intervals(padding_spans), merged_active)
    merged_manual = _merge_intervals(manual_spans)
    merged_code_regions = _merge_intervals(code_region_spans)

    mapped_active_bytes = _intervals_len(merged_active)
    padding_bytes = _intervals_len(merged_padding)
    manual_mapped_bytes = _intervals_len(merged_manual)
    active_rom_bytes = max(0, rom_size - padding_bytes)
    unmapped_active_bytes = max(0, active_rom_bytes - mapped_active_bytes)
    mapped_total_bytes = mapped_active_bytes + padding_bytes
    mapped_pct = round((mapped_total_bytes * 100.0) / rom_size, 2) if rom_size > 0 else 0.0
    active_coverage_pct = (
        round((mapped_active_bytes * 100.0) / active_rom_bytes, 2)
        if active_rom_bytes > 0
        else (100.0 if rom_size > 0 else 0.0)
    )

    by_kind = {
        k: {
            "bytes": _intervals_len(_merge_intervals(by_kind_spans[k])),
            "regions": by_kind_counts[k],
        }
        for k in sorted(by_kind_spans, key=lambda k: (-_intervals_len(_merge_intervals(by_kind_spans[k])), k))
    }
    by_role = {
        r: {
            "bytes": _intervals_len(_merge_intervals(by_role_spans[r])),
            "regions": by_role_counts[r],
        }
        for r in sorted(by_role_spans, key=lambda r: (-_intervals_len(_merge_intervals(by_role_spans[r])), r))
    }

    mapper = _infer_mapper(mapper_arg, game_meta.get("mapper"), clipped_regions, bank_size)
    bus_size, mirror_steps = _compute_mirror_steps(rom_size)

    # Routines (optional)
    routines_path = kb_dir / "code" / "routines.toml"
    routines_entries: list[dict[str, Any]] = []
    if routines_path.is_file():
        rt_doc = load_toml_file(routines_path)
        raw_rt = rt_doc.get("routines", [])
        if isinstance(raw_rt, list):
            routines_entries = [r for r in raw_rt if isinstance(r, dict)]
    routines_counts = _count_statuses(routines_entries)

    routine_entry_offsets: list[tuple[int, str]] = []
    explicit_routine_records: list[tuple[int, int, str]] = []
    unmapped_routine_addrs = 0
    for rt in routines_entries:
        cpu24 = _parse_snes_address(rt.get("address"))
        if cpu24 is None:
            unmapped_routine_addrs += 1
            continue
        off = cpu_to_rom_offset(cpu24, mapper, rom_size, bus_size, mirror_steps)
        if off is None or off < 0 or (rom_size > 0 and off >= rom_size):
            unmapped_routine_addrs += 1
            continue
        status = str(rt.get("status", "hypothesis")).strip().lower()
        size_val = rt.get("size")
        end_addr_val = rt.get("end_address")
        if isinstance(size_val, int) and not isinstance(size_val, bool) and size_val > 0:
            end_off = min(off + size_val - 1, rom_size - 1) if rom_size > 0 else off + size_val - 1
            explicit_routine_records.append((off, end_off, status))
        elif end_addr_val is not None:
            end_cpu = _parse_snes_address(end_addr_val)
            end_off_opt = (
                cpu_to_rom_offset(end_cpu, mapper, rom_size, bus_size, mirror_steps)
                if end_cpu is not None
                else None
            )
            if end_off_opt is not None and end_off_opt >= off:
                explicit_routine_records.append((off, end_off_opt, status))
            else:
                routine_entry_offsets.append((off, status))
        else:
            routine_entry_offsets.append((off, status))

    merged_explicit_routines = _merge_intervals(
        [(s, e) for s, e, _ in explicit_routine_records]
    )
    sorted_entry_offsets = sorted({off for off, _ in routine_entry_offsets})

    # Memory symbols (optional)
    memory_path = kb_dir / "state" / "memory.toml"
    memory_entries: list[dict[str, Any]] = []
    if memory_path.is_file():
        mem_doc = load_toml_file(memory_path)
        raw_mem = mem_doc.get("symbols", [])
        if isinstance(raw_mem, list):
            memory_entries = [m for m in raw_mem if isinstance(m, dict)]
    memory_counts = _count_statuses(memory_entries)

    # Save states (optional)
    states_dir = kb_dir / "states"
    state_files = sorted(p.name for p in states_dir.glob("*.state")) if states_dir.is_dir() else []
    state_tree_count = 0
    state_tree_path = states_dir / "state_tree.toml"
    if state_tree_path.is_file():
        st_doc = load_toml_file(state_tree_path)
        raw_st = st_doc.get("states", [])
        if isinstance(raw_st, list):
            state_tree_count = len(raw_st)

    # CDL (optional)
    cdl_summary: dict[str, Any] = {"present": False}
    exec_bin: bytes | None = None
    if cdl_raw is not None:
        cdl_folded, folded_mirror_bytes = _fold_cdl(cdl_raw, rom_size)
        if folded_mirror_bytes:
            warnings.append(
                f"folded {folded_mirror_bytes} non-zero mirror byte(s) from legacy cdl.bin "
                f"(0x{len(cdl_raw):X}) into physical ROM size 0x{rom_size:X}"
            )
        if len(cdl_folded) < rom_size:
            warnings.append(
                f"cdl.bin length (0x{len(cdl_folded):X}) is shorter than rom_size (0x{rom_size:X})"
            )

        hist = Counter(cdl_folded)
        opcode_bytes = sum(c for b, c in hist.items() if b & CDL_EXEC_OPCODE)
        operand_bytes = sum(c for b, c in hist.items() if b & CDL_EXEC_OPERAND)
        exec_bytes = sum(c for b, c in hist.items() if b & CDL_EXEC_MASK)
        read_data_bytes = sum(c for b, c in hist.items() if b & CDL_READ_DATA)
        dma_source_bytes = sum(c for b, c in hist.items() if b & CDL_DMA_SOURCE)
        apu_source_bytes = sum(c for b, c in hist.items() if b & CDL_APU_SOURCE)
        any_flag_bytes = sum(c for b, c in hist.items() if b != 0)

        exec_bin = cdl_folded.translate(_EXEC_TRANS)
        raw_exec_runs: list[tuple[int, int]] = [
            (m.start(), m.end() - 1) for m in _RUN_RE.finditer(exec_bin)
        ]

        # Subtract explicit routine spans first.
        remaining_runs = _subtract_intervals(raw_exec_runs, merged_explicit_routines)
        remaining_bytes = _intervals_len(remaining_runs)
        explicit_routine_exec_bytes = exec_bytes - remaining_bytes

        # Partition remaining contiguous pieces by whether they hold any routine entry point.
        with_entry_runs: list[tuple[int, int]] = []
        unannotated_runs: list[tuple[int, int]] = []
        for rs, re_ in remaining_runs:
            pos = bisect.bisect_left(sorted_entry_offsets, rs)
            if pos < len(sorted_entry_offsets) and sorted_entry_offsets[pos] <= re_:
                with_entry_runs.append((rs, re_))
            else:
                unannotated_runs.append((rs, re_))

        routines_hitting_exec = 0
        confirmed_hitting_exec = 0
        hypothesis_hitting_exec = 0
        for off, st in routine_entry_offsets:
            if off < len(exec_bin) and exec_bin[off]:
                routines_hitting_exec += 1
                if st == "confirmed":
                    confirmed_hitting_exec += 1
                elif st == "hypothesis":
                    hypothesis_hitting_exec += 1
        for s_off, e_off, st in explicit_routine_records:
            if s_off < len(exec_bin) and b"\x01" in exec_bin[s_off : min(e_off + 1, len(exec_bin))]:
                routines_hitting_exec += 1
                if st == "confirmed":
                    confirmed_hitting_exec += 1
                elif st == "hypothesis":
                    hypothesis_hitting_exec += 1

        # Build quick lookup for overlapping rom_map kinds on top unannotated runs.
        ordered_regions = sorted(clipped_regions, key=lambda r: (r.start, r.end))
        region_starts = [r.start for r in ordered_regions]

        def _kinds_overlapping(lo: int, hi: int) -> list[str]:
            found: set[str] = set()
            i = max(0, bisect.bisect_right(region_starts, lo) - 1)
            # Scan backwards slightly in case an earlier region spans across lo.
            while i > 0 and ordered_regions[i - 1].end >= lo:
                i -= 1
            while i < len(ordered_regions) and ordered_regions[i].start <= hi:
                if ordered_regions[i].end >= lo:
                    found.add(ordered_regions[i].kind)
                i += 1
            return sorted(found) if found else ["UNMAPPED"]

        opcode_bin = cdl_folded.translate(_OPCODE_TRANS)
        top_sorted = sorted(unannotated_runs, key=lambda iv: (-(iv[1] - iv[0] + 1), iv[0]))[:top_n]
        top_items = [
            {
                "start": s,
                "end": e,
                "size": e - s + 1,
                "start_hex": f"0x{s:06X}",
                "end_hex": f"0x{e:06X}",
                "snes_start": rom_offset_to_snes(s, mapper),
                "snes_end": rom_offset_to_snes(e, mapper),
                "bank": s // bank_size,
                "opcode_bytes": opcode_bin[s : e + 1].count(1),
                "rom_map_kinds": _kinds_overlapping(s, e),
            }
            for s, e in top_sorted
        ]

        exec_runs_with_routine_bytes = _intervals_len(with_entry_runs)
        exec_runs_unannotated_bytes = _intervals_len(unannotated_runs)
        exec_in_code_region_bytes = sum(
            _clip_intervals_len(merged_code_regions, s, e) for s, e in raw_exec_runs
        )

        cdl_summary = {
            "present": True,
            "raw_size_bytes": len(cdl_raw),
            "effective_size_bytes": len(cdl_folded),
            "folded_mirror_bytes": folded_mirror_bytes,
            "any_flag_bytes": any_flag_bytes,
            "exec_bytes": exec_bytes,
            "opcode_bytes": opcode_bytes,
            "operand_bytes": operand_bytes,
            "read_data_bytes": read_data_bytes,
            "dma_source_bytes": dma_source_bytes,
            "apu_source_bytes": apu_source_bytes,
            "exec_in_code_region_bytes": exec_in_code_region_bytes,
            "exec_runs_total": len(raw_exec_runs),
            "explicit_routine_exec_bytes": explicit_routine_exec_bytes,
            "exec_runs_with_routine": len(with_entry_runs),
            "exec_runs_with_routine_bytes": exec_runs_with_routine_bytes,
            "exec_runs_unannotated": len(unannotated_runs),
            "exec_runs_unannotated_bytes": exec_runs_unannotated_bytes,
            "unannotated_exec_pct": (
                round((exec_runs_unannotated_bytes * 100.0) / exec_bytes, 2)
                if exec_bytes > 0
                else 0.0
            ),
            "routines_hitting_exec": routines_hitting_exec,
            "confirmed_routines_hitting_exec": confirmed_hitting_exec,
            "hypothesis_routines_hitting_exec": hypothesis_hitting_exec,
            "top_unannotated_runs": top_items,
        }

    # Per-bank breakdown
    banks: list[dict[str, Any]] = []
    num_banks = int(math.ceil(rom_size / bank_size)) if rom_size > 0 else 0
    for b in range(num_banks):
        bs = b * bank_size
        be = min(bs + bank_size - 1, rom_size - 1)
        b_size = be - bs + 1
        b_active_mapped = _clip_intervals_len(merged_active, bs, be)
        b_pad = _clip_intervals_len(merged_padding, bs, be)
        b_active_rom = max(0, b_size - b_pad)
        b_unmapped = max(0, b_active_rom - b_active_mapped)
        b_entry: dict[str, Any] = {
            "bank": b,
            "start": bs,
            "end": be,
            "size": b_size,
            "mapped_active_bytes": b_active_mapped,
            "padding_bytes": b_pad,
            "unmapped_bytes": b_unmapped,
            "mapped_pct": round(((b_active_mapped + b_pad) * 100.0) / b_size, 2),
            "active_coverage_pct": (
                round((b_active_mapped * 100.0) / b_active_rom, 2)
                if b_active_rom > 0
                else 100.0
            ),
        }
        if exec_bin is not None:
            if bs < len(exec_bin):
                b_entry["cdl_exec_bytes"] = exec_bin[bs : min(be + 1, len(exec_bin))].count(1)
            else:
                b_entry["cdl_exec_bytes"] = 0
        banks.append(b_entry)

    return {
        "schema": AUDIT_SCHEMA_VERSION,
        "kb_dir": kb_dir.name,
        "game": game_meta,
        "mapper": mapper,
        "rom_size_bytes": rom_size,
        "rom_size_source": rom_size_source,
        "bank_size_bytes": bank_size,
        "bank_count": num_banks,
        "regions": {
            "total": len(clipped_regions),
            "malformed": malformed_regions,
            "out_of_range": out_of_range_regions,
            "overlap_pairs": len(overlaps),
            "overlap_bytes": overlap_bytes,
            "overlaps": overlaps,
        },
        "coverage": {
            "rom_size_bytes": rom_size,
            "padding_bytes": padding_bytes,
            "active_rom_bytes": active_rom_bytes,
            "mapped_active_bytes": mapped_active_bytes,
            "unmapped_active_bytes": unmapped_active_bytes,
            "manual_mapped_bytes": manual_mapped_bytes,
            "mapped_pct": mapped_pct,
            "active_coverage_pct": active_coverage_pct,
        },
        "by_kind": by_kind,
        "by_role": by_role,
        "banks": banks,
        "cdl": cdl_summary,
        "routines": {
            "present": routines_path.is_file(),
            **routines_counts,
            "mapped_entries": len(routine_entry_offsets),
            "explicit_span_entries": len(explicit_routine_records),
            "unmapped_addresses": unmapped_routine_addrs,
        },
        "memory": {
            "present": memory_path.is_file(),
            **memory_counts,
        },
        "states": {
            "checkpoint_count": len(state_files),
            "state_tree_entries": state_tree_count,
        },
        "warnings": warnings,
    }


def _format_text(report: dict[str, Any]) -> str:
    cov = report["coverage"]
    reg = report["regions"]
    cdl = report["cdl"]
    rt = report["routines"]
    mem = report["memory"]
    st = report["states"]
    game = report["game"]

    title_bits = [report["kb_dir"]]
    if game.get("slug"):
        title_bits = [game["slug"]]
    if game.get("title"):
        title_bits.append(f"({game['title']})")
    lines = [
        f"KB Audit: {' '.join(title_bits)}",
        f"  mapper:      {report['mapper']}",
        f"  rom_size:    {report['rom_size_bytes']:,} bytes (0x{report['rom_size_bytes']:X}) [{report['rom_size_source']}]",
        f"  bank_size:   {report['bank_size_bytes']:,} bytes ({report['bank_count']} bank(s))",
        f"  mapped:      {cov['mapped_active_bytes']:,} / {cov['active_rom_bytes']:,} active bytes ({cov['active_coverage_pct']:.2f}%)",
        f"  total:       {cov['mapped_active_bytes'] + cov['padding_bytes']:,} / {cov['rom_size_bytes']:,} bytes incl. {cov['padding_bytes']:,} padding ({cov['mapped_pct']:.2f}%)",
        f"  unmapped:    {cov['unmapped_active_bytes']:,} bytes | manual: {cov['manual_mapped_bytes']:,} bytes",
        f"  regions:     {reg['total']} valid, {reg['malformed']} malformed, {reg['overlap_pairs']} overlap pair(s) ({reg['overlap_bytes']:,} bytes)",
        f"  routines:    total={rt['total']} (confirmed={rt['confirmed']}, hypothesis={rt['hypothesis']}, refuted={rt['refuted']}, other={rt['other']})",
        f"  memory:      total={mem['total']} (confirmed={mem['confirmed']}, hypothesis={mem['hypothesis']}, refuted={mem['refuted']}, other={mem['other']})",
        f"  checkpoints: {st['checkpoint_count']} .state file(s) (state_tree entries={st['state_tree_entries']})",
    ]

    if report["warnings"]:
        lines.append("")
        lines.append("Warnings:")
        for w in report["warnings"]:
            lines.append(f"  - {w}")

    if report["by_kind"]:
        lines.append("")
        lines.append("By Kind:")
        for k, info in report["by_kind"].items():
            lines.append(f"  {k:<24} {info['bytes']:>10,} bytes  ({info['regions']} region(s))")

    non_empty_roles = {k: v for k, v in report["by_role"].items() if k != "(none)"}
    if non_empty_roles:
        lines.append("")
        lines.append("By Role:")
        for r, info in report["by_role"].items():
            lines.append(f"  {r:<24} {info['bytes']:>10,} bytes  ({info['regions']} region(s))")

    if reg["overlaps"]:
        lines.append("")
        lines.append(f"Overlaps (showing up to 20 of {reg['overlap_pairs']}):")
        for ov in reg["overlaps"][:20]:
            lines.append(
                f"  0x{ov['start']:06X}..0x{ov['end']:06X} ({ov['length']} B): "
                f"{ov['first']['kind']}:{ov['first']['label']} vs {ov['second']['kind']}:{ov['second']['label']}"
            )

    if cdl.get("present"):
        lines.append("")
        lines.append("CDL & Executed Code:")
        lines.append(
            f"  any_flag={cdl['any_flag_bytes']:,}  exec={cdl['exec_bytes']:,} "
            f"(opcode={cdl['opcode_bytes']:,}, operand={cdl['operand_bytes']:,})"
        )
        lines.append(
            f"  read_data={cdl['read_data_bytes']:,}  dma_src={cdl['dma_source_bytes']:,}  "
            f"apu_src={cdl['apu_source_bytes']:,}  exec_in_CODE={cdl['exec_in_code_region_bytes']:,}"
        )
        lines.append(
            f"  exec_runs={cdl['exec_runs_total']}  with_routine={cdl['exec_runs_with_routine']} "
            f"({cdl['exec_runs_with_routine_bytes']:,} B)  explicit_spans={cdl['explicit_routine_exec_bytes']:,} B  "
            f"unannotated={cdl['exec_runs_unannotated']} ({cdl['exec_runs_unannotated_bytes']:,} B, {cdl['unannotated_exec_pct']:.2f}%)"
        )
        lines.append(
            f"  routines_hitting_exec={cdl['routines_hitting_exec']} "
            f"(confirmed={cdl['confirmed_routines_hitting_exec']}, hypothesis={cdl['hypothesis_routines_hitting_exec']})"
        )
        top_runs = cdl["top_unannotated_runs"]
        if top_runs:
            lines.append(f"  Top {len(top_runs)} Unannotated Executed-Code Runs:")
            for item in top_runs:
                kinds = ",".join(item["rom_map_kinds"])
                lines.append(
                    f"    bank {item['bank']:02X}  {item['start_hex']}..{item['end_hex']}  "
                    f"({item['snes_start']}..{item['snes_end']})  {item['size']:>6,} B  "
                    f"opcodes={item['opcode_bytes']:<5}  [{kinds}]"
                )
    else:
        lines.append("")
        lines.append("CDL: world/cdl.bin not present")

    if report["banks"]:
        lines.append("")
        lines.append("Per-Bank Coverage:")
        has_cdl = cdl.get("present", False)
        for b in report["banks"]:
            cdl_part = f"  cdl_exec={b['cdl_exec_bytes']:>6,}" if has_cdl else ""
            lines.append(
                f"  bank {b['bank']:02X} (0x{b['start']:06X}..0x{b['end']:06X}): "
                f"active={b['active_coverage_pct']:6.2f}%  mapped={b['mapped_active_bytes']:>6,}  "
                f"pad={b['padding_bytes']:>6,}  unmapped={b['unmapped_bytes']:>6,}{cdl_part}"
            )
    return "\n".join(lines)


def _format_markdown(report: dict[str, Any]) -> str:
    cov = report["coverage"]
    reg = report["regions"]
    cdl = report["cdl"]
    rt = report["routines"]
    mem = report["memory"]
    st = report["states"]
    game = report["game"]
    heading = game.get("slug") or report["kb_dir"]

    lines = [
        f"# KB Audit: `{heading}`",
        "",
        "| Metric | Value |",
        "| :--- | :--- |",
        f"| Mapper | `{report['mapper']}` |",
        f"| ROM size | `{report['rom_size_bytes']:,}` bytes (`0x{report['rom_size_bytes']:X}`, {report['rom_size_source']}) |",
        f"| Active coverage | `{cov['mapped_active_bytes']:,} / {cov['active_rom_bytes']:,}` (`{cov['active_coverage_pct']:.2f}%`) |",
        f"| Total coverage (incl. padding) | `{cov['mapped_active_bytes'] + cov['padding_bytes']:,} / {cov['rom_size_bytes']:,}` (`{cov['mapped_pct']:.2f}%`) |",
        f"| Unmapped / Padding / Manual | `{cov['unmapped_active_bytes']:,}` / `{cov['padding_bytes']:,}` / `{cov['manual_mapped_bytes']:,}` bytes |",
        f"| Regions / Overlaps | `{reg['total']}` regions, `{reg['overlap_pairs']}` overlap pairs (`{reg['overlap_bytes']:,}` bytes) |",
        f"| Routines | `{rt['total']}` total (`{rt['confirmed']}` confirmed, `{rt['hypothesis']}` hypothesis, `{rt['refuted']}` refuted) |",
        f"| Memory symbols | `{mem['total']}` total (`{mem['confirmed']}` confirmed, `{mem['hypothesis']}` hypothesis, `{mem['refuted']}` refuted) |",
        f"| Checkpoint states | `{st['checkpoint_count']}` `.state` files (`{st['state_tree_entries']}` tree entries) |",
    ]

    if report["by_kind"]:
        lines += ["", "## Breakdown by Kind", "", "| Kind | Bytes | Regions |", "| :--- | ---: | ---: |"]
        for k, info in report["by_kind"].items():
            lines.append(f"| `{k}` | {info['bytes']:,} | {info['regions']} |")

    if cdl.get("present"):
        lines += [
            "",
            "## CDL Executed Code",
            "",
            f"- Executed bytes: `{cdl['exec_bytes']:,}` (`{cdl['opcode_bytes']:,}` opcode, `{cdl['operand_bytes']:,}` operand)",
            f"- Unannotated executed runs: `{cdl['exec_runs_unannotated']}` (`{cdl['exec_runs_unannotated_bytes']:,}` bytes, `{cdl['unannotated_exec_pct']:.2f}%`)",
            f"- Runs containing a routine entry: `{cdl['exec_runs_with_routine']}` (`{cdl['exec_runs_with_routine_bytes']:,}` bytes); explicit routine spans: `{cdl['explicit_routine_exec_bytes']:,}` bytes",
        ]
        top_runs = cdl["top_unannotated_runs"]
        if top_runs:
            lines += [
                "",
                "| Bank | File Span | SNES Span | Bytes | Opcodes | ROM Map Kinds |",
                "| :--- | :--- | :--- | ---: | ---: | :--- |",
            ]
            for item in top_runs:
                kinds = ", ".join(item["rom_map_kinds"])
                lines.append(
                    f"| `0x{item['bank']:02X}` | `{item['start_hex']}..{item['end_hex']}` "
                    f"| `{item['snes_start']}..{item['snes_end']}` | {item['size']:,} "
                    f"| {item['opcode_bytes']:,} | `{kinds}` |"
                )

    if report["banks"]:
        has_cdl = cdl.get("present", False)
        lines += ["", "## Per-Bank Coverage", ""]
        if has_cdl:
            lines += [
                "| Bank | File Span | Active % | Mapped | Padding | Unmapped | CDL Exec |",
                "| :--- | :--- | ---: | ---: | ---: | ---: | ---: |",
            ]
        else:
            lines += [
                "| Bank | File Span | Active % | Mapped | Padding | Unmapped |",
                "| :--- | :--- | ---: | ---: | ---: | ---: |",
            ]
        for b in report["banks"]:
            row = (
                f"| `0x{b['bank']:02X}` | `0x{b['start']:06X}..0x{b['end']:06X}` "
                f"| {b['active_coverage_pct']:.2f}% | {b['mapped_active_bytes']:,} "
                f"| {b['padding_bytes']:,} | {b['unmapped_bytes']:,}"
            )
            if has_cdl:
                row += f" | {b['cdl_exec_bytes']:,}"
            row += " |"
            lines.append(row)

    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Audit a Sylph knowledge-base directory (rom_map, CDL, routines, memory, states)."
    )
    parser.add_argument("--kb-dir", required=True, help="Path to the Sylph KB directory.")
    parser.add_argument(
        "--rom-size",
        type=lambda s: int(s, 0),
        default=None,
        help="Optional physical ROM size override in bytes (decimal or 0x hex).",
    )
    parser.add_argument(
        "--bank-size",
        type=lambda s: int(s, 0),
        default=65536,
        help="Bank size in bytes for per-bank reporting (default: 65536).",
    )
    parser.add_argument(
        "--mapper",
        choices=("auto", "LoROM", "HiROM", "ExHiROM"),
        default="auto",
        help="SNES mapper used to map routine addresses (default: auto).",
    )
    parser.add_argument(
        "--top",
        type=int,
        default=20,
        help="Number of longest unannotated executed-code runs to report (default: 20).",
    )
    parser.add_argument(
        "--format",
        choices=("text", "markdown", "json"),
        default="text",
        help="Output format (default: text).",
    )
    parser.add_argument("--out", default=None, help="Optional output file path.")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        report = audit_kb(
            Path(args.kb_dir),
            rom_size_override=args.rom_size,
            bank_size=args.bank_size,
            top_n=args.top,
            mapper_arg=args.mapper,
        )
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    if args.format == "json":
        rendered = json.dumps(report, indent=2) + "\n"
    elif args.format == "markdown":
        rendered = _format_markdown(report) + "\n"
    else:
        rendered = _format_text(report) + "\n"

    if args.out:
        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(rendered, encoding="utf-8")
    else:
        sys.stdout.write(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
