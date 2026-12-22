"""Unit tests for kataribe.attribution using strictly synthetic lifted IR."""

from __future__ import annotations

import json
import os
import re
import sqlite3
import sys
import tempfile
import unittest
from collections import Counter
from dataclasses import FrozenInstanceError
from pathlib import Path
from typing import Any

_SRC_DIR = str(Path(__file__).resolve().parents[1] / "src")
if _SRC_DIR not in sys.path:
    sys.path.insert(0, _SRC_DIR)

from kataribe.attribution import (
    AttributionResult,
    LineAttribution,
    LineFlagRecord,
    LineRefRecord,
    attribute_project,
)

_FLAG_ID_RE = re.compile(r"^flag\.(ev\.[0-7][0-9a-f]|rm\.[01][0-9a-f])\.b[0-7]$")
_VALID_SPEAKER_CONF = frozenset(
    {"verified", "inferred", "ambiguous", "narrator", "ui", "unknown"}
)
_KATARIBE_ROOT = Path(__file__).resolve().parents[1]


def _write_json(path: Path, obj: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(obj, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def _write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def _build_synthetic_project(root: Path) -> tuple[Path, Path]:
    """Create a strictly synthetic lifted project + KB fixture (zero game text)."""
    proj = root / "proj"
    kb = root / "kb"

    # Synthetic text catalogs (including dictionaries.json which must be skipped).
    _write_json(
        proj / "text" / "dictionaries.json",
        {"dict0": [], "dict1": [], "dict2": [], "menu_dict": []},
    )
    _write_json(
        proj / "text" / "bank_84_dialogue.json",
        {
            "strings": {
                "str.syn.talk": {"engine": "dialogue", "markup": "SYN_TALK", "preview": "SYN_TALK", "terminator": "0xc0"},
                "str.syn.init": {"engine": "dialogue", "markup": "SYN_INIT", "preview": "SYN_INIT", "terminator": "0xc0"},
                "str.syn.dual": {"engine": "dialogue", "markup": "SYN_DUAL", "preview": "SYN_DUAL", "terminator": "0xc0"},
                "str.syn.hit": {"engine": "dialogue", "markup": "SYN_HIT", "preview": "SYN_HIT", "terminator": "0xc0"},
                "str.syn.death": {"engine": "dialogue", "markup": "SYN_DEATH", "preview": "SYN_DEATH", "terminator": "0xc0"},
                "str.syn.fanfare": {"engine": "dialogue", "markup": "SYN_FANFARE", "preview": "SYN_FANFARE", "terminator": "0xc0"},
                "str.syn.now": {"engine": "dialogue", "markup": "SYN_NOW", "preview": "SYN_NOW", "terminator": "0xca"},
                "str.syn.multi_tbl": {"engine": "dialogue", "markup": "SYN_MTBL", "preview": "SYN_MTBL", "terminator": "0xc0"},
                "str.syn.choice_yes": {"engine": "dialogue", "markup": "SYN_YES", "preview": "SYN_YES", "terminator": "0xc0"},
                "str.syn.choice_no": {"engine": "dialogue", "markup": "SYN_NO", "preview": "SYN_NO", "terminator": "0xc0"},
                "str.syn.flag_set": {"engine": "dialogue", "markup": "SYN_FSET", "preview": "SYN_FSET", "terminator": "0xc0"},
                "str.syn.flag_clr": {"engine": "dialogue", "markup": "SYN_FCLR", "preview": "SYN_FCLR", "terminator": "0xc0"},
                "str.syn.flag_merge": {"engine": "dialogue", "markup": "SYN_FMERGE", "preview": "SYN_FMERGE", "terminator": "0xc0"},
                "str.syn.flag_wait": {"engine": "dialogue", "markup": "SYN_FWAIT", "preview": "SYN_FWAIT", "terminator": "0xc0"},
                "str.syn.flag_u16": {"engine": "dialogue", "markup": "SYN_FU16", "preview": "SYN_FU16", "terminator": "0xc0"},
                "str.syn.flag_ovf": {"engine": "dialogue", "markup": "SYN_FOVF", "preview": "SYN_FOVF", "terminator": "0xc0"},
                "str.syn.shared": {"engine": "dialogue", "markup": "SYN_SHARED", "preview": "SYN_SHARED", "terminator": "0xc0"},
                "str.syn.dup": {"engine": "dialogue", "markup": "SYN_DUP", "preview": "SYN_DUP", "terminator": "0xc0"},
                "str.syn.raw_only": {"engine": "dialogue", "markup": "SYN_RAW", "preview": "SYN_RAW", "terminator": "0xc0"},
                "str.syn.gap_only": {"engine": "dialogue", "markup": "SYN_GAP", "preview": "SYN_GAP", "terminator": "0xc0"},
                "str.syn.call_src": {"engine": "dialogue", "markup": "A{call:0x849020}B", "preview": "AB", "terminator": "0xc0"},
                "str.syn.call_tgt": {"engine": "dialogue", "markup": "SYN_CTGT", "preview": "SYN_CTGT", "terminator": "0xca"},
                "str.syn.ft_head": {"engine": "dialogue", "markup": "SYN_FTH", "preview": "SYN_FTH", "terminator": "none", "continues_into": "str.syn.ft_tail"},
                "str.syn.ft_tail": {"engine": "dialogue", "markup": "SYN_FTT", "preview": "SYN_FTT", "terminator": "0xc0"},
                "str.syn.tbl_src": {"engine": "dialogue", "markup": "{tbl:0x9100,0x0db8}", "preview": "T", "terminator": "0xc0"},
                "str.syn.tbl_item": {"engine": "dialogue", "markup": "SYN_TITEM", "preview": "SYN_TITEM", "terminator": "0xca"},
                "str.syn.empty": {"engine": "dialogue", "markup": "", "preview": "", "terminator": "0xca"},
                "str.syn.stub3": {"engine": "dialogue", "markup": "{color:0}", "preview": "", "terminator": "0xc0"},
                "str.syn.orphan": {"engine": "dialogue", "markup": "SYN_ORPHAN", "preview": "SYN_ORPHAN", "terminator": "0xc0"},
                "str.syn.remapped": {"engine": "dialogue", "markup": "SYN_REMAP", "preview": "SYN_REMAP", "terminator": "0xc0"},
                "str.syn.b81_tpl": {"engine": "dialogue", "markup": "SYN_B81", "preview": "SYN_B81", "terminator": "0xc0"},
                "str.syn.opt_clr": {"engine": "dialogue", "markup": "SYN_OPTCLR", "preview": "SYN_OPTCLR", "terminator": "0xc0"},
                "str.syn.scratch": {"engine": "dialogue", "markup": "SYN_SCR", "preview": "SYN_SCR", "terminator": "0xc0"},
            }
        },
    )
    _write_json(
        proj / "text" / "banners.json",
        {
            "strings": {
                "banner.spawn.list_000": {"engine": "dialogue", "markup": "B0", "preview": "B0", "terminator": "0xca"},
                "banner.spawn.list_001": {"engine": "dialogue", "markup": "B1", "preview": "B1", "terminator": "0xca"},
            }
        },
    )
    _write_json(
        proj / "text" / "menu_labels.json",
        {
            "strings": {
                "str.syn.menu": {"engine": "menu", "markup": "M", "preview": "M", "terminator": "0x00"},
            }
        },
    )
    _write_json(
        proj / "tables" / "text_ptr_syn.json",
        {"bank": "0x84", "entries": ["str.syn.tbl_item", "str.syn.tbl_item"]},
    )

    # Provenance atoms for strings needing offsets, raw/gap/core atoms, and ptrtbl.
    atoms = [
        {"id": "str.syn.raw_only", "codec": "text_string", "codec_params": {"key": "str.syn.raw_only"}, "spans": [{"offset": "0x049000", "length": 8}]},
        {"id": "str.syn.gap_only", "codec": "text_string", "codec_params": {"key": "str.syn.gap_only"}, "spans": [{"offset": "0x049010", "length": 8}]},
        {"id": "str.syn.call_tgt", "codec": "text_string", "codec_params": {"key": "str.syn.call_tgt"}, "spans": [{"offset": "0x049020", "length": 8}]},
        {"id": "str.syn.call_src", "codec": "text_string", "codec_params": {"key": "str.syn.call_src"}, "spans": [{"offset": "0x049030", "length": 8}]},
        {"id": "str.syn.tbl_src", "codec": "text_string", "codec_params": {"key": "str.syn.tbl_src"}, "spans": [{"offset": "0x049040", "length": 8}]},
        {"id": "str.syn.empty", "codec": "text_string", "codec_params": {"key": "str.syn.empty"}, "spans": [{"offset": "0x049050", "length": 1}]},
        {"id": "str.syn.stub3", "codec": "text_string", "codec_params": {"key": "str.syn.stub3"}, "spans": [{"offset": "0x049060", "length": 3}]},
        {"id": "str.syn.orphan", "codec": "text_string", "codec_params": {"key": "str.syn.orphan"}, "spans": [{"offset": "0x049070", "length": 10}]},
        {"id": "raw.bank84.r9080", "codec": "text_string", "codec_params": {"key": "str.syn.remapped"}, "spans": [{"offset": "0x049080", "length": 10}]},
        {"id": "str.syn.now", "codec": "text_string", "codec_params": {"key": "str.syn.now"}, "spans": [{"offset": "0x049090", "length": 8}]},
        {"id": "str.syn.b81_tpl", "codec": "text_string", "codec_params": {"key": "str.syn.b81_tpl"}, "spans": [{"offset": "0x01ff40", "length": 8}]},
        {"id": "str.syn.talk", "codec": "text_string", "codec_params": {"key": "str.syn.talk"}, "spans": [{"offset": "0x0490a0", "length": 8}]},
        {"id": "ptrtbl.049100", "codec": "text_ptr_table", "content_ref": "tables/text_ptr_syn.json", "spans": [{"offset": "0x049100", "length": 4}]},
        {"id": "sc.bank84.e8000", "kind": "SCRIPT_CODE", "codec": "kasm", "spans": [{"offset": "0x048000", "length": 64}]},
        {"id": "sc.bank84.e8200", "kind": "SCRIPT_CODE", "codec": "kasm", "spans": [{"offset": "0x048200", "length": 32}]},
        {"id": "sc.bank84.e8300", "kind": "SCRIPT_CODE", "codec": "kasm", "spans": [{"offset": "0x048300", "length": 16}]},
        {"id": "raw.bank84.r8f00", "kind": "SCRIPT_RAW", "codec": "kasm", "spans": [{"offset": "0x048f00", "length": 10}]},
        {"id": "gap.048f20", "kind": "CPU_DATA", "codec": "opaque", "content_ref": "opaque/gap_048f20.bin", "spans": [{"offset": "0x048f20", "length": 5}]},
        {"id": "code.02a172", "kind": "CODE", "codec": "opaque", "content_ref": "opaque/code_02a172.bin", "spans": [{"offset": "0x02a172", "length": 8}]},
    ]
    _write_json(proj / "provenance.json", {"atoms": atoms})
    _write_json(
        proj / "symbols.json",
        {
            "symbols": [
                {"id": "str.syn.now_alias", "atom_id": "str.syn.now", "local_offset": 0},
            ]
        },
    )

    # Opaque binary wrappers: COP #$BF $9010 (gap) and LDY #$FF40; JSL $82:F048 (core).
    (proj / "opaque").mkdir(parents=True, exist_ok=True)
    (proj / "opaque" / "gap_048f20.bin").write_bytes(bytes([0x02, 0xBF, 0x10, 0x90, 0x6B]))
    (proj / "opaque" / "code_02a172.bin").write_bytes(bytes([0xA0, 0x40, 0xFF, 0x22, 0x48, 0xF0, 0x82, 0x60]))

    # Entity spawns: map 0 & map 2 share banner.spawn.list_000 and sc.bank84.e8300;
    # map 1 owns banner.spawn.list_001 and sc.bank84.e8000.
    _write_json(
        proj / "tables" / "entity_spawns.json",
        {
            "lists": [
                {"id": "spawn.list_000", "banner_ref": "banner.spawn.list_000", "spawns": [{"script_snes24": "0x848300"}]},
                {"id": "spawn.list_001", "banner_ref": "banner.spawn.list_001", "spawns": [{"script_snes24": "0x848000"}]},
            ],
            "map_refs": ["spawn.list_000", "spawn.list_001", "spawn.list_000"],
        },
    )
    _write_json(
        proj / "tables" / "aux_tasks.json",
        {
            "lists": [{"id": "aux.list_00", "tasks": []}],
            "map_refs": [{"list_id": "aux.list_00", "start_index": 0}],
        },
    )

    # Synthetic .kasm scripts (including multiline table.u16_local, flags, overflow, choice).
    _write_text(
        proj / "scripts" / "bank_84" / "map_01.kasm",
        """
entity sc.bank84.e8000 anim=$01 flags=$1000 {
  .cpu m16, x16
@l8003:
  cop.set_talk_callback @l8020
  cop.set_hit_callback @l8030
  cop.set_death_callback @l8035
  cop.dialogue_inline str.syn.init
  cop.spawn_fanfare_dialogue $17, str.syn.fanfare
  cop.draw_hud_window str.syn.menu
  cop.dialogue_inline str.syn.call_src
  cop.dialogue_inline str.syn.ft_head
  cop.dialogue_inline str.syn.tbl_src
  cop.jump_indexed $0aa6, @l8010
@l8010:
  table.u16_local [
    sc.bank84.p8100,
    @l8040
  ]
@l8020:
  cop.dialogue_inline str.syn.talk
  cop.dialogue_inline_now str.syn.now_alias
  lda.imm #$0001
  cop.choice_menu $02, $01, @l8028
@l8028:
  table.u16_local [@l802c, @l802e]
@l802c:
  cop.dialogue_inline str.syn.choice_yes
  bra @l8040
@l802e:
  cop.dialogue_inline str.syn.choice_no
  bra @l8040
@l8030:
  cop.dialogue_inline str.syn.hit
  rtl
@l8035:
  cop.dialogue_inline str.syn.death
  rtl
@l8040:
  cop.dialogue_inline str.syn.dual
  cop.branch_flag_u8 $15, $01, @l8050
  cop.dialogue_inline str.syn.flag_clr
  bra @l8055
@l8050:
  cop.dialogue_inline str.syn.flag_set
@l8055:
  cop.dialogue_inline str.syn.flag_merge
  cop.wait_flag_u8 $20, $01
  cop.dialogue_inline str.syn.flag_wait
  cop.branch_flag_u16 $011a, $01, @l8060
  rtl
@l8060:
  cop.dialogue_inline str.syn.flag_u16
  cop.branch_flag_u16 $0510, $01, @l8065
  cop.branch_flag_u16 $0400, $01, @l8065
  rtl
@l8065:
  cop.dialogue_inline str.syn.flag_ovf
  rtl
}

proc sc.bank84.p8100 {
@l8100:
  cop.dialogue_inline str.syn.multi_tbl
  cop.branch_flag_u8 $e9, $00, @l8110
  rtl
@l8110:
  cop.dialogue_inline str.syn.opt_clr
  rtl
}

entity sc.bank84.e8200 anim=$02 flags=$1000 {
  cop.branch_flag_u8 $01, $01, @unlabeled_branch
  rtl
@unlabeled_branch:
  cop.dialogue_inline str.syn.scratch
  rtl
}

entity sc.bank84.e8300 anim=$03 flags=$1000 {
@l8300:
  cop.dialogue_inline str.syn.shared
  rtl
}

entity sc.syn.nospan anim=$04 flags=$1000 {
  cop.dialogue_inline str.syn.dup
  cop.dialogue_inline str.syn.dup
  rtl
}

raw raw.bank84.r8f00 {
  raw [02 bf 00 90 6b 02 bf a0 90 6b]
}
""".lstrip(),
    )

    # Synthetic KB event_flags_and_beats.json.
    _write_json(
        kb / "notes" / "event_flags_and_beats.json",
        {
            "beats": [
                {"beat_id": "beat.00_start", "ord": 0, "anchor_states": ["s0"], "map_ids": [0, 1], "optional": False},
                {"beat_id": "beat.01_mid", "ord": 1, "anchor_states": ["s1"], "map_ids": [1], "optional": False},
                {"beat_id": "beat.02_opt", "ord": 2, "anchor_states": ["s_opt"], "map_ids": [], "optional": True},
                {"beat_id": "beat.03_end", "ord": 3, "anchor_states": ["s2"], "map_ids": [2], "optional": False},
            ],
            "event_flags": [
                {"flag_id": "flag.ev.00.b1", "first_state": "s2"},
                {"flag_id": "flag.ev.02.b5", "first_state": "s1"},
                {"flag_id": "flag.ev.04.b0", "first_state": "s2"},
                {"flag_id": "flag.ev.1d.b1", "first_state": "s_opt"},
            ],
            "extension_zones": [
                {
                    "zone_id": "zone.syn_town",
                    "available_from_beat": "beat.00_start",
                    "available_until_beat": "beat.03_end",
                    "line_ids": ["str.syn.talk"],
                }
            ],
        },
    )
    return proj, kb


def _assert_db_invariants(case: unittest.TestCase, res: AttributionResult) -> None:
    case.assertIsInstance(res.refs, tuple)
    case.assertIsInstance(res.flags, tuple)
    case.assertIsInstance(res.line_meta, dict)
    case.assertIsInstance(res.choice_specs, dict)
    case.assertEqual(list(res.line_meta.keys()), sorted(res.line_meta.keys()))
    case.assertEqual(list(res.choice_specs.keys()), sorted(res.choice_specs.keys()))

    ref_keys: set[tuple[str, str, str, str]] = set()
    for ref in res.refs:
        case.assertIsInstance(ref, LineRefRecord)
        case.assertIsInstance(ref.site_snes24, str)
        case.assertIn(ref.line_id, res.line_meta)
        if ref.map_id is not None:
            case.assertTrue(0 <= ref.map_id <= 255)
        key = (ref.line_id, ref.script_id, ref.op_kind, ref.site_snes24)
        case.assertNotIn(key, ref_keys, f"duplicate line_ref key: {key}")
        ref_keys.add(key)

    flag_keys: set[tuple[str, tuple[str, str, str] | None, str, int]] = set()
    for fl in res.flags:
        case.assertIsInstance(fl, LineFlagRecord)
        case.assertIn(fl.line_id, res.line_meta)
        case.assertRegex(fl.flag_id, _FLAG_ID_RE)
        case.assertIn(fl.polarity, (0, 1))
        if fl.ref_key is not None:
            rk = (fl.line_id, fl.ref_key[0], fl.ref_key[1], fl.ref_key[2])
            case.assertIn(rk, ref_keys, f"dangling LineFlagRecord.ref_key: {fl}")
        fk = (fl.line_id, fl.ref_key, fl.flag_id, fl.polarity)
        case.assertNotIn(fk, flag_keys, f"duplicate line_flag key: {fk}")
        flag_keys.add(fk)

    for line_id, meta in res.line_meta.items():
        case.assertIsInstance(meta, LineAttribution)
        case.assertEqual(meta.line_id, line_id)
        case.assertIn(meta.speaker_conf, _VALID_SPEAKER_CONF)
        if meta.primary_map_id is not None:
            case.assertTrue(0 <= meta.primary_map_id <= 255)
        case.assertEqual(meta.has_choice, line_id in res.choice_specs)


class TestAttributionSynthetic(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.proj, self.kb = _build_synthetic_project(self.root)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_triggers_multiline_table_and_reachability(self) -> None:
        res = attribute_project(self.proj, self.kb)
        _assert_db_invariants(self, res)
        lm = res.line_meta

        # Triggers & direct reachability.
        self.assertEqual(lm["str.syn.talk"].trigger_kind, "talk")
        self.assertEqual(lm["str.syn.init"].trigger_kind, "init")
        self.assertEqual(lm["str.syn.dual"].trigger_kind, "init+talk")
        self.assertEqual(lm["str.syn.hit"].trigger_kind, "hit")
        self.assertEqual(lm["str.syn.death"].trigger_kind, "death")
        self.assertEqual(lm["str.syn.multi_tbl"].trigger_kind, "init")
        self.assertEqual(lm["str.syn.multi_tbl"].primary_map_id, 1)
        self.assertEqual(lm["str.syn.fanfare"].reachability, "kasm_direct")
        self.assertEqual(lm["str.syn.menu"].reachability, "kasm_direct")
        self.assertEqual(lm["str.syn.menu"].speaker_conf, "ui")

        # Duplicate raw stub must not erase unique primary_script_id from live .kasm.
        self.assertEqual(lm["str.syn.talk"].reachability, "kasm_direct")
        self.assertEqual(lm["str.syn.talk"].primary_script_id, "sc.bank84.e8000")

        # Non-kasm reachability classes.
        self.assertEqual(lm["str.syn.raw_only"].reachability, "raw_kasm")
        self.assertEqual(lm["str.syn.gap_only"].reachability, "core_gap_wrapper")
        self.assertEqual(lm["str.syn.b81_tpl"].reachability, "core_code_direct")
        self.assertEqual(lm["str.syn.call_tgt"].reachability, "text_ref_call")
        self.assertEqual(lm["str.syn.call_tgt"].primary_map_id, 1)
        self.assertEqual(lm["str.syn.ft_tail"].reachability, "text_ref_continues_into")
        self.assertEqual(lm["str.syn.tbl_item"].reachability, "text_ref_tbl")
        self.assertEqual(lm["str.syn.empty"].reachability, "empty_terminator_only")
        self.assertEqual(lm["str.syn.stub3"].reachability, "unreached_3byte_stub")
        self.assertEqual(lm["str.syn.orphan"].reachability, "unreached_orphan")
        self.assertIn("str.syn.remapped", lm)
        self.assertNotIn("raw.bank84.r9080", lm)

        # Shared multi-map script & banners.
        self.assertIsNone(lm["str.syn.shared"].primary_map_id)
        self.assertEqual(lm["banner.spawn.list_001"].primary_map_id, 1)
        self.assertEqual(lm["banner.spawn.list_001"].speaker_conf, "ui")
        self.assertIsNone(lm["banner.spawn.list_000"].primary_map_id)

        # Choice menu pairing through alias + gap instruction.
        self.assertEqual(res.choice_specs, {"str.syn.now": {"cfg_lo": 2, "start_row": 1}})
        self.assertTrue(lm["str.syn.now"].has_choice)
        self.assertFalse(lm["str.syn.choice_yes"].has_choice)
        self.assertNotIn("str.syn.now_alias", lm)

    def test_flags_overflow_exclusion_and_beats(self) -> None:
        res = attribute_project(self.proj, self.kb)
        flags_by_line: dict[str, set[tuple[str, int]]] = {}
        for fl in res.flags:
            flags_by_line.setdefault(fl.line_id, set()).add((fl.flag_id, fl.polarity))

        self.assertIn(("flag.ev.02.b5", 1), flags_by_line["str.syn.flag_set"])
        self.assertIn(("flag.ev.02.b5", 0), flags_by_line["str.syn.flag_clr"])
        # Diamond merge removes contradictory polarity on $15.
        merge_fids = {fid for fid, _ in flags_by_line.get("str.syn.flag_merge", set())}
        self.assertNotIn("flag.ev.02.b5", merge_fids)
        self.assertIn(("flag.ev.04.b0", 1), flags_by_line["str.syn.flag_wait"])
        self.assertIn(("flag.ev.23.b2", 1), flags_by_line["str.syn.flag_u16"])

        # Overflow bits $0400 and $0510 must never be emitted.
        for fl in res.flags:
            self.assertNotIn(fl.flag_id, ("flag.ev.80.b0", "flag.ev.a2.b0"))
            self.assertTrue(fl.flag_id.startswith("flag.ev."))

        # Beat bounds & extension zone.
        lm = res.line_meta
        self.assertEqual(lm["str.syn.talk"].zone_id, "zone.syn_town")
        self.assertEqual(lm["str.syn.talk"].min_state_beat, "beat.00_start")
        self.assertEqual(lm["str.syn.talk"].max_state_beat, "beat.03_end")
        self.assertEqual(lm["str.syn.flag_set"].min_state_beat, "beat.01_mid")
        self.assertEqual(lm["str.syn.flag_clr"].max_state_beat, "beat.01_mid")
        # Optional beat must not cap max_state_beat on a mainline-reachable line.
        self.assertIsNone(lm["str.syn.opt_clr"].max_state_beat)
        # Ephemeral scratch $01 is recorded as a flag FK but does not set min_state_beat.
        self.assertIn(("flag.ev.00.b1", 1), flags_by_line["str.syn.scratch"])
        self.assertIsNone(lm["str.syn.scratch"].min_state_beat)

    def test_synthetic_sites_immutability_determinism_and_missing_kb(self) -> None:
        res1 = attribute_project(self.proj, self.kb)
        res2 = attribute_project(self.proj, self.kb)
        self.assertEqual(res1, res2)
        self.assertEqual(
            json.dumps(res1.to_dict(), sort_keys=True),
            json.dumps(res2.to_dict(), sort_keys=True),
        )

        # Synthetic block with no provenance span gets "" first, then "#2" disambiguator.
        dup_refs = [r for r in res1.refs if r.line_id == "str.syn.dup"]
        self.assertEqual([r.site_snes24 for r in dup_refs], ["", "#2"])

        with self.assertRaises(FrozenInstanceError):
            res1.refs[0].site_snes24 = "mutated"  # type: ignore[misc]
        with self.assertRaises(FrozenInstanceError):
            res1.line_meta["str.syn.talk"].zone_id = None  # type: ignore[misc]

        res_nokb = attribute_project(self.proj, self.root / "missing_kb")
        _assert_db_invariants(self, res_nokb)
        self.assertTrue(all(v.zone_id is None for v in res_nokb.line_meta.values()))
        self.assertTrue(all(v.min_state_beat is None for v in res_nokb.line_meta.values()))

    def test_sqlite_ddl_insertion_fk_clean(self) -> None:
        ddl_path = _KATARIBE_ROOT / "schemas" / "canon_db_v0.sql"
        if not ddl_path.is_file():
            self.skipTest("canon_db_v0.sql absent")
        res = attribute_project(self.proj, self.kb)
        conn = sqlite3.connect(":memory:")
        try:
            conn.executescript(ddl_path.read_text(encoding="utf-8"))
            conn.execute("PRAGMA foreign_keys = ON")
            for mid in range(3):
                conn.execute(
                    "INSERT INTO map(map_id, map_key) VALUES (?, ?)",
                    (mid, f"map.{mid:02x}"),
                )
            for bit in range(1024):
                conn.execute(
                    "INSERT INTO flag(flag_id, space, byte_offset, bit, bit_index, wram_addr, status) "
                    "VALUES (?, 'event', ?, ?, ?, ?, 'used')",
                    (f"flag.ev.{bit >> 3:02x}.b{bit & 7}", bit >> 3, bit & 7, bit, f"$7e:{0x0a00 + (bit >> 3):04x}"),
                )
            for line_id, meta in res.line_meta.items():
                eng = "menu" if meta.reachability == "kasm_direct" and line_id == "str.syn.menu" else "dialogue"
                conn.execute(
                    "INSERT INTO line(line_id, catalog_path, pool, engine, terminator, is_banner, is_empty, "
                    "markup, preview, plain_text, has_choice, speaker_conf, map_id, script_id) "
                    "VALUES (?, 'text/syn.json', 'syn', ?, '0xc0', ?, 0, 'X', 'X', 'X', ?, ?, ?, ?)",
                    (
                        line_id,
                        eng,
                        1 if meta.reachability == "banner" else 0,
                        1 if meta.has_choice else 0,
                        meta.speaker_conf,
                        meta.primary_map_id,
                        meta.primary_script_id,
                    ),
                )
            ref_id_by_key: dict[tuple[str, str, str, str], int] = {}
            for ref in res.refs:
                cur = conn.execute(
                    "INSERT INTO line_ref(line_id, map_id, script_id, op_kind, site_snes24, actor_entity_id) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    (ref.line_id, ref.map_id, ref.script_id, ref.op_kind, ref.site_snes24, ref.actor_entity_id),
                )
                ref_id_by_key[(ref.line_id, ref.script_id, ref.op_kind, ref.site_snes24)] = int(cur.lastrowid)
            for fl in res.flags:
                rid = 0 if fl.ref_key is None else ref_id_by_key[(fl.line_id, *fl.ref_key)]
                conn.execute(
                    "INSERT INTO line_flag(line_id, ref_id, flag_id, polarity) VALUES (?, ?, ?, ?)",
                    (fl.line_id, rid, fl.flag_id, fl.polarity),
                )
            self.assertEqual(conn.execute("PRAGMA foreign_key_check").fetchall(), [])
        finally:
            conn.close()


if __name__ == "__main__":
    unittest.main()
