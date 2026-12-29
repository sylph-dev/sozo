"""Unit and optional full-corpus tests for normalize and db_builder."""

from __future__ import annotations

import json
import os
import shutil
import sqlite3
import sys
import tempfile
import types
import unittest
from dataclasses import dataclass
from pathlib import Path
from unittest import mock

_SRC_DIR = str(Path(__file__).resolve().parents[1] / "src")
if _SRC_DIR not in sys.path:
    sys.path.insert(0, _SRC_DIR)

from kataribe.db_builder import BuildReport, build_canon_db
from kataribe.normalize import NormalizedText, fold_diacritics, has_inline_table, normalize_line
from kataribe.paths import resolve_paths

REQUIRED_META_KEYS = {
    "base_rom_sha256",
    "db_format",
    "event_flags_sha256",
    "file_inventory_sha256",
    "kataribe_version",
    "kintsugi_schema_sig",
    "kintsugi_version",
    "namespace",
    "schema_version",
    "schemas_sha256",
    "text_box_metrics_sha256",
}


def _write_json(path: Path, data: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(data, indent=2, sort_keys=True, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )


def _create_synthetic_fixture(root: Path, *, with_speakers: bool = True) -> tuple[Path, Path, Path]:
    """Create a minimal synthetic lifted project, schemas dir, and KB dir."""
    lifted = root / "lifted"
    schemas = root / "schemas"
    kb = root / "kb"
    schemas.mkdir(parents=True)
    shutil.copy2(resolve_paths().schemas_dir / "canon_db_v0.sql", schemas / "canon_db_v0.sql")

    _write_json(
        lifted / "manifest.json",
        {
            "format": "kintsugi-project/0",
            "schema_version": 0,
            "namespace": "test-us-1.0",
            "kintsugi_version": "0.1.0-test",
            "schema_sig": "sig-001",
            "base_rom_sha256": "a" * 64,
            "file_inventory_sha256": "b" * 64,
        },
    )
    _write_json(
        lifted / "provenance.json",
        {
            "atoms": [
                {
                    "id": "str.000100",
                    "codec": "text_string",
                    "codec_params": {"key": "str.000100"},
                    "spans": [{"offset": "0x000100", "bus_addr": "$84:8100", "length": 18}],
                },
                {
                    "id": "str.000112",
                    "codec": "text_string",
                    "codec_params": {"key": "str.000112"},
                    "spans": [{"offset": "0x000112", "bus_addr": "$84:8112", "length": 14}],
                },
                {
                    "id": "str.000120",
                    "codec": "text_string",
                    "codec_params": {"key": "str.000120"},
                    "spans": [{"offset": "0x000120", "bus_addr": "$84:8120", "length": 3}],
                },
                {
                    "id": "str.000130",
                    "codec": "text_string",
                    "codec_params": {"key": "str.000130"},
                    "spans": [{"offset": "0x000130", "bus_addr": "$84:8130", "length": 22}],
                },
            ]
        },
    )
    _write_json(
        lifted / "tables" / "ppu_presets.json",
        {
            "records": [
                {"id": "ppu.preset_00", "bg_mode": "0x09"},
                {"id": "ppu.preset_01", "bg_mode": "0x07"},
            ],
            "slot_refs": ["ppu.preset_00", "ppu.preset_01"],
        },
    )
    _write_json(
        lifted / "maps" / "map_01.json",
        {"map_id": "0x01", "commands": [{"op": "set_ppu_preset", "preset_id": 0}]},
    )
    _write_json(
        lifted / "maps" / "map_02.json",
        {"map_id": "0x02", "commands": [{"op": "set_ppu_preset", "preset_id": 1}]},
    )
    map_refs = [None] * 256
    map_refs[1] = "spawn.list_001"
    _write_json(
        lifted / "tables" / "entity_spawns.json",
        {
            "map_refs": map_refs,
            "lists": [
                {
                    "id": "spawn.list_001",
                    "banner_ref": "banner.spawn.list_001",
                    "spawns": [{"reward_flag": "0x03"}],
                }
            ],
        },
    )
    _write_json(
        lifted / "text" / "dictionaries.json",
        {"dict0": [{"index": 0, "markup": "IGNORED", "preview": "IGNORED"}]},
    )
    _write_json(
        lifted / "text" / "bank_84_dialogue.json",
        {
            "strings": {
                "str.000100": {
                    "engine": "dialogue",
                    "markup": "{stdbox}{color:4}{voice:16}Rowan greets{nl}the lantern keeper.",
                    "preview": "Rowan greets\nthe lantern keeper.",
                    "terminator": "none",
                    "continues_into": "str.000112",
                },
                "str.000112": {
                    "engine": "dialogue",
                    "markup": "Will the Harbor{nl}bell ring?{wait}{close}",
                    "preview": "Will the Harbor\nbell ring?",
                    "terminator": "0xc0",
                },
                "str.000120": {
                    "engine": "dialogue",
                    "markup": "{stdbox}{wait}{close}",
                    "preview": "",
                    "terminator": "0xc0",
                },
                "str.000130": {
                    "engine": "dialogue",
                    "markup": "A willow will guide you{call:0x8400}{tbl:0x8500}",
                    "preview": "A willow will guide you",
                    "terminator": "0xca",
                },
            }
        },
    )
    _write_json(
        lifted / "text" / "banners.json",
        {
            "strings": {
                "banner.spawn.list_001": {
                    "engine": "dialogue",
                    "markup": "NORTH HARBOR",
                    "preview": "NORTH HARBOR",
                    "terminator": "0xca",
                }
            }
        },
    )

    _write_json(
        schemas / "sources_seed.json",
        {
            "sources": [
                {
                    "source_id": "src.test_rom",
                    "title": "Test ROM",
                    "publisher": "Synth",
                    "pub_date": "1994",
                    "region": "US",
                    "language": "en",
                    "kind": "rom",
                    "tier": "A",
                    "subtier": "A-US",
                    "reliability": "high",
                    "url": None,
                    "isbn": None,
                    "notes": "Synthetic source.",
                }
            ]
        },
    )
    _write_json(
        schemas / "beats_seed.json",
        {
            "beats": [
                {
                    "beat_id": "beat.01_harbor",
                    "ord": 10,
                    "act": 1,
                    "name": "Harbor Arrival",
                    "in_world_era": "main_journey",
                    "is_optional": False,
                    "revisitable": True,
                    "verified_maps": ["map.01"],
                    "sample_state": "01_harbor",
                    "save_states": ["01_harbor"],
                    "party_present": ["char.rowan"],
                    "summary": "Arrival at the harbor.",
                },
                {
                    "beat_id": "beat.02_opt_vault",
                    "ord": 20,
                    "act": 2,
                    "name": "Optional Vault",
                    "in_world_era": "main_journey",
                    "is_optional": True,
                    "revisitable": False,
                    "verified_maps": [],
                    "sample_state": None,
                    "save_states": [],
                    "party_present": ["char.rowan"],
                    "summary": "Optional hidden vault.",
                },
                {
                    "beat_id": "beat.03_finale",
                    "ord": 30,
                    "act": 3,
                    "name": "Finale",
                    "in_world_era": "main_journey",
                    "is_optional": False,
                    "revisitable": False,
                    "verified_maps": ["map.02"],
                    "sample_state": None,
                    "save_states": [],
                    "party_present": ["char.rowan"],
                    "summary": "Final crossing.",
                },
            ],
            "edges": [
                {
                    "from_beat_id": "beat.01_harbor",
                    "to_beat_id": "beat.02_opt_vault",
                    "edge_kind": "unlocks_optional",
                },
                {
                    "from_beat_id": "beat.01_harbor",
                    "to_beat_id": "beat.03_finale",
                    "edge_kind": "precedes",
                },
            ],
        },
    )
    _write_json(
        schemas / "entities_seed.json",
        {
            "entities": [
                {
                    "entity_id": "char.rowan",
                    "kind": "char",
                    "surface_us": "Rowan",
                    "canon_jp": "Rowan",
                    "canon_jp_gloss": "Rowan",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "summary": "Traveler.",
                    "aliases": [
                        {
                            "text": "Rowan",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": False,
                        }
                    ],
                },
                {
                    "entity_id": "char.will",
                    "kind": "char",
                    "surface_us": "Will",
                    "canon_jp": "Will",
                    "canon_jp_gloss": "Will",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "summary": "Homograph test entity.",
                    "aliases": [
                        {
                            "text": "Will",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": True,
                        }
                    ],
                },
                {
                    "entity_id": "loc.harbor",
                    "kind": "loc",
                    "surface_us": "Harbor",
                    "canon_jp": "Minato",
                    "canon_jp_gloss": "Harbor",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "summary": "Harbor town.",
                    "aliases": [
                        {
                            "text": "harbor",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": False,
                            "word_boundary": True,
                            "homograph_warning": False,
                        }
                    ],
                },
            ],
            "relations": [
                {
                    "from_entity_id": "char.rowan",
                    "relation": "located_in",
                    "to_entity_id": "loc.harbor",
                    "source_tier": "A",
                    "verified": True,
                }
            ],
        },
    )
    _write_json(
        schemas / "styles_seed.json",
        {
            "styles": [
                {
                    "style_id": "style.rowan",
                    "entity_id": "char.rowan",
                    "tone": "calm",
                    "formality": "neutral",
                    "sentence_length": "medium",
                    "pov": "first_person",
                    "speech_patterns": "Measured and polite.",
                    "vocabulary_notes": "Nautical terms.",
                    "avoid_notes": "Avoid slang.",
                    "color_tags": [4],
                    "voice_tags": [16],
                    "dict0_preset": None,
                    "arc_shifts": [],
                    "sample_line_ids": [],
                    "sample_query": {"entity_id": "char.rowan", "limit": 4},
                }
            ]
        },
    )
    _write_json(
        schemas / "facts_seed.json",
        {
            "facts": [
                {
                    "fact_id": "fact.vault_secret",
                    "subject_entity_id": "loc.harbor",
                    "category": "artifact",
                    "canon_jp": "The vault holds a lantern.",
                    "surface_us": "The vault holds a lantern.",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "in_world_era": "main_journey",
                    "established_beat_id": "beat.02_opt_vault",
                    "source_id": "src.test_rom",
                    "evidence_line_ids": ["str.000100", "str.missing"],
                }
            ],
            "knowledge": [
                {
                    "entity_id": "char.rowan",
                    "fact_id": "fact.vault_secret",
                    "state": "witnessed",
                    "since_beat_id": "beat.02_opt_vault",
                    "until_beat_id": None,
                    "required_flag_id": "flag.ev.05.b1",
                    "source_tier": "A",
                    "verified": True,
                },
                {
                    "entity_id": "char.rowan",
                    "fact_id": "fact.vault_secret",
                    "state": "unaware",
                    "since_beat_id": "beat.01_harbor",
                    "until_beat_id": "beat.02_opt_vault",
                    "source_tier": "A",
                    "verified": True,
                },
            ],
        },
    )
    _write_json(
        schemas / "invariants.json",
        {
            "invariants": [
                {
                    "constraint_id": "rule.test_rule",
                    "category": "markup_voice",
                    "check_mode": "deterministic",
                    "severity": "warn",
                    "scope": "global",
                    "rule_kind": "markup_tag_check",
                    "layer_policy": {"surface_us": "warn", "canon_jp": "warn", "both": "warn"},
                    "payload": {"allowed_colors": [0, 4]},
                    "rationale": "Synthetic test rule.",
                    "source_id": "src.test_rom",
                }
            ]
        },
    )
    if with_speakers:
        _write_json(
            schemas / "speakers_seed.json",
            {
                "format": "kataribe-seed/0",
                "kind": "speakers",
                "namespace": "test-us-1.0",
                "schema_version": 0,
                "dict0_presets": [],
                "entities_extra": [
                    {
                        "entity_id": "npc.keeper",
                        "kind": "npc",
                        "surface_us": "Keeper",
                        "canon_jp": "Keeper",
                        "canon_jp_gloss": "Keeper",
                        "divergence": "none",
                        "source_tier": "A",
                        "source_region": "US",
                        "verified": True,
                        "introduced_beat_id": "beat.01_harbor",
                        "summary": "Lantern keeper.",
                        "aliases": [],
                    }
                ],
                "script_speakers": [
                    {
                        "script_id": "sc.bank84.keeper",
                        "map_id": 1,
                        "entity_id": "npc.keeper",
                        "speaker_conf": "verified",
                    }
                ],
                "line_speakers": [
                    {
                        "line_id": "str.000100",
                        "entity_id": "char.rowan",
                        "speaker_conf": "inferred",
                    }
                ],
            },
        )

    _write_json(
        kb / "notes" / "event_flags_and_beats.json",
        {
            "event_flags": [
                {
                    "flag_id": "flag.ev.00.b0",
                    "bit_index": 0,
                    "byte_offset": 0,
                    "bit": 0,
                    "status": "reserved",
                    "set_scripts": ["sc.bank84.keeper"],
                    "test_scripts": ["sc.bank84.keeper"],
                    "notes": "Scratch bit.",
                },
                {
                    "flag_id": "flag.ev.05.b1",
                    "bit_index": 41,
                    "byte_offset": 5,
                    "bit": 1,
                    "status": "used",
                    "first_state": "01_harbor",
                    "set_scripts": ["sc.bank84.keeper"],
                    "notes": "Optional vault unlock.",
                },
                {
                    "flag_id": "flag.ev.60.b0",
                    "bit_index": 768,
                    "byte_offset": 96,
                    "bit": 0,
                    "status": "used",
                    "notes": "Used reward bit.",
                },
            ],
            "free_event_flag_ranges": {
                "tier1_primary_u8_or_u16": {
                    "count": 2,
                    "notes": "Free range.",
                    "ranges": [{"start_bit": 1, "end_bit": 2}],
                }
            },
            "reserved_event_flag_ranges": [
                {
                    "range": "0x300..0x302 (maps with room_rewards=0)",
                    "reason": "Reserved reward slot.",
                }
            ],
            "beats": [
                {
                    "beat_id": "tb.01_harbor",
                    "ord": 0,
                    "entry_flag_id": "flag.ev.05.b1",
                    "flags_set": ["flag.ev.05.b1", "flag.ev.60.b0"],
                    "map_id": 1,
                    "map_ids": [1, 2],
                },
                {
                    "beat_id": "tb.02_vault",
                    "ord": 1,
                    "entry_flag_id": "flag.ev.05.b1",
                    "flags_set": ["flag.ev.05.b1"],
                    "map_id": 2,
                    "map_ids": [2],
                },
            ],
            "lore_seed_crosswalk": {
                "tb.01_harbor": ["beat.01_harbor"],
                "tb.02_vault": ["beat.02_opt_vault"],
            },
            "extension_zones": [
                {
                    "zone_id": "zone.harbor_pier",
                    "label": "Harbor Pier",
                    "map_ids": [1],
                    "script_ids": ["sc.bank84.keeper"],
                    "available_from_beat": "tb.01_harbor",
                    "available_until_beat": "tb.02_vault",
                    "risk": "low",
                    "free_flag_budget": "0 for text-only edits; 1-2 from Tier 1",
                    "free_byte_budget": {"$84": 512, "$85": 128},
                    "notes": "Safe pier.",
                }
            ],
        },
    )
    _write_json(kb / "notes" / "text_box_metrics.json", {"format": "text-box-metrics/0"})
    return lifted, schemas, kb


class NormalizeTests(unittest.TestCase):
    def test_normalize_extracts_tags_and_collapses_whitespace(self) -> None:
        res = normalize_line(
            "{stdbox}{color:4}{voice:16}Cafe\u0301{nl}{color:0}{jump:0x1234}line",
            "Cafe\u0301\n  line\t!",
        )
        self.assertEqual(
            res,
            NormalizedText(
                plain_text="Caf\u00e9 line !",
                color_tags=(0, 4),
                voice_tags=(16,),
                has_jump_or_call=True,
                is_empty=False,
            ),
        )

    def test_normalize_empty_and_draft_fallback(self) -> None:
        empty = normalize_line("{stdbox}{wait}{close}", "")
        self.assertTrue(empty.is_empty)
        self.assertEqual(empty.plain_text, "")
        self.assertFalse(empty.has_jump_or_call)

        draft = normalize_line("{stdbox}Hello{nl}world{call:0x99}", "")
        self.assertEqual(draft.plain_text, "Hello world")
        self.assertTrue(draft.has_jump_or_call)
        self.assertFalse(draft.is_empty)

        self.assertTrue(has_inline_table("Pick {tbl:0x8000}"))
        self.assertTrue(has_inline_table("Pick {mtbl:0x8000}"))
        self.assertFalse(has_inline_table("No table {color:0}"))

    def test_fold_diacritics(self) -> None:
        self.assertEqual(fold_diacritics("Tour Pand\u00e9mone"), "Tour Pandemone")
        self.assertEqual(fold_diacritics("Ch\u00e2teau A\u00efda"), "Chateau Aida")


class DbBuilderSyntheticTests(unittest.TestCase):
    def test_deterministic_build_and_schema_semantics(self) -> None:
        with tempfile.TemporaryDirectory(prefix="kataribe-test-") as td:
            root = Path(td)
            lifted, schemas, kb = _create_synthetic_fixture(root)
            db1 = root / "out_a" / "alpha.sqlite"
            db2 = root / "out_b" / "beta.sqlite"

            r1 = build_canon_db(
                lifted, db1, schemas_dir=schemas, kb_dir=kb, include_attribution=False
            )
            r2 = build_canon_db(
                lifted, db2, schemas_dir=schemas, kb_dir=kb, include_attribution=False
            )
            self.assertIsInstance(r1, BuildReport)
            self.assertEqual(r1.sha256, r2.sha256)
            self.assertEqual(r1.size_bytes, r2.size_bytes)
            self.assertEqual(db1.read_bytes(), db2.read_bytes())
            for suffix in ("-wal", "-shm", "-journal"):
                self.assertFalse(Path(f"{db1}{suffix}").exists())

            con = sqlite3.connect(str(db1))
            con.row_factory = sqlite3.Row
            try:
                self.assertEqual(con.execute("PRAGMA page_size").fetchone()[0], 4096)
                self.assertEqual(
                    con.execute("PRAGMA journal_mode").fetchone()[0].lower(), "delete"
                )
                self.assertEqual(con.execute("PRAGMA foreign_key_check").fetchall(), [])
                con.execute("INSERT INTO line_fts(line_fts) VALUES ('integrity-check')")

                meta = {
                    row["key"]: row["value"]
                    for row in con.execute("SELECT key, value FROM meta")
                }
                self.assertTrue(REQUIRED_META_KEYS.issubset(meta))
                self.assertEqual(meta["db_format"], "kataribe-db/0")
                self.assertEqual(meta["attribution_applied"], "false")
                self.assertEqual(meta["speakers_seed_loaded"], "true")

                # Maps: 256 rows, map 2 is Mode 7, map 1 carries banner link.
                self.assertEqual(con.execute("SELECT COUNT(*) FROM map").fetchone()[0], 256)
                m1 = con.execute("SELECT * FROM map WHERE map_id = 1").fetchone()
                self.assertEqual(m1["banner_line_id"], "banner.spawn.list_001")
                self.assertEqual(m1["is_mode7"], 0)
                m2 = con.execute("SELECT * FROM map WHERE map_id = 2").fetchone()
                self.assertEqual(m2["is_mode7"], 1)

                # Flags: 3 detailed + 2 free (1..2) + 2 reserved (769..770; 768 kept used) + 256 room.
                ev_statuses = {
                    row["flag_id"]: row["status"]
                    for row in con.execute(
                        "SELECT flag_id, status FROM flag WHERE space = 'event'"
                    )
                }
                self.assertEqual(
                    ev_statuses,
                    {
                        "flag.ev.00.b0": "reserved",
                        "flag.ev.00.b1": "free",
                        "flag.ev.00.b2": "free",
                        "flag.ev.05.b1": "used",
                        "flag.ev.60.b0": "used",
                        "flag.ev.60.b1": "reserved",
                        "flag.ev.60.b2": "reserved",
                    },
                )
                self.assertEqual(
                    con.execute(
                        "SELECT COUNT(*) FROM flag WHERE space = 'room'"
                    ).fetchone()[0],
                    256,
                )
                rm3 = con.execute(
                    "SELECT status, wram_addr FROM flag WHERE flag_id = 'flag.rm.00.b3'"
                ).fetchone()
                self.assertEqual((rm3["status"], rm3["wram_addr"]), ("used", "$7e:0a80"))

                # Extension zone crosswalk & budget parsing.
                zone = con.execute(
                    "SELECT * FROM extension_zone WHERE zone_id = 'zone.harbor_pier'"
                ).fetchone()
                self.assertEqual(zone["min_beat_id"], "beat.01_harbor")
                self.assertEqual(zone["max_beat_id"], "beat.02_opt_vault")
                self.assertEqual(zone["free_flag_budget"], 0)
                self.assertEqual(zone["free_byte_budget"], 640)

                # Beat reach: optional beat does not leak into finale.
                reach = {
                    (r["ancestor_id"], r["descendant_id"])
                    for r in con.execute("SELECT ancestor_id, descendant_id FROM v_beat_reach")
                }
                self.assertIn(("beat.01_harbor", "beat.02_opt_vault"), reach)
                self.assertIn(("beat.01_harbor", "beat.03_finale"), reach)
                self.assertNotIn(("beat.02_opt_vault", "beat.03_finale"), reach)

                # Lines: 4 strings + 1 banner (dictionaries.json excluded); 1 empty excluded from FTS5.
                self.assertEqual(con.execute("SELECT COUNT(*) FROM line").fetchone()[0], 5)
                l100 = con.execute("SELECT * FROM line WHERE line_id = 'str.000100'").fetchone()
                self.assertEqual(l100["continues_into"], "str.000112")
                self.assertEqual(l100["logical_root_id"], "str.000100")
                self.assertEqual(l100["color_tags_json"], "[4]")
                self.assertEqual(l100["voice_tags_json"], "[16]")
                self.assertEqual(l100["speaker_entity_id"], "char.rowan")
                self.assertEqual(l100["speaker_conf"], "inferred")
                self.assertEqual(l100["rom_offset"], 0x100)
                self.assertEqual(l100["orig_byte_len"], 18)

                l130 = con.execute("SELECT * FROM line WHERE line_id = 'str.000130'").fetchone()
                self.assertEqual(l130["has_choice"], 1)
                self.assertEqual(l130["has_jump_or_call"], 1)

                banner = con.execute(
                    "SELECT * FROM line WHERE line_id = 'banner.spawn.list_001'"
                ).fetchone()
                self.assertEqual(banner["is_banner"], 1)
                self.assertEqual(banner["parent_atom_id"], "table.entity_spawns.data")
                self.assertEqual(banner["spawn_list_id"], "spawn.list_001")
                self.assertIsNone(banner["rom_offset"])

                # FTS5 query finds non-empty lines and ignores empty lines.
                hits = [
                    r["line_id"]
                    for r in con.execute(
                        "SELECT l.line_id FROM line_fts JOIN line l ON l.rowid = line_fts.rowid "
                        "WHERE line_fts MATCH 'lantern'"
                    )
                ]
                self.assertEqual(hits, ["str.000100"])

                # v_logical_utterance stitches continues_into chain.
                utt = con.execute(
                    "SELECT * FROM v_logical_utterance WHERE root_id = 'str.000100'"
                ).fetchone()
                self.assertEqual(utt["tail_id"], "str.000112")
                self.assertEqual(utt["segment_count"], 2)
                self.assertEqual(utt["member_ids_json"], '["str.000100","str.000112"]')

                # Mentions honor case_sensitive, word_boundary, homograph_warning.
                mentions = [
                    (r["line_id"], r["entity_id"], r["alias_text"], r["confidence"])
                    for r in con.execute(
                        "SELECT line_id, entity_id, alias_text, confidence "
                        "FROM line_entity_mention ORDER BY line_id, entity_id, alias_text"
                    )
                ]
                self.assertEqual(
                    mentions,
                    [
                        ("banner.spawn.list_001", "loc.harbor", "harbor", "case_only"),
                        ("str.000100", "char.rowan", "Rowan", "exact"),
                        ("str.000112", "char.will", "Will", "ambiguous"),
                        ("str.000112", "loc.harbor", "harbor", "case_only"),
                    ],
                )

                # Explicit required_flag_id on optional branch knowledge is preserved.
                k_rows = {
                    r["state"]: r["required_flag_id"]
                    for r in con.execute("SELECT state, required_flag_id FROM knowledge")
                }
                self.assertEqual(k_rows["witnessed"], "flag.ev.05.b1")
                self.assertIsNone(k_rows["unaware"])

                # fact_evidence skips missing line str.missing.
                ev = [
                    (r["ref_kind"], r["ref_id"])
                    for r in con.execute(
                        "SELECT ref_kind, ref_id FROM fact_evidence ORDER BY ref_kind, ref_id"
                    )
                ]
                self.assertEqual(ev, [("line", "str.000100"), ("source", "src.test_rom")])
            finally:
                con.close()

    def test_attribution_integration_and_speaker_precedence(self) -> None:
        @dataclass(frozen=True)
        class FakeRef:
            line_id: str
            map_id: int | None
            script_id: str
            op_kind: str
            site_snes24: str
            actor_entity_id: str | None

        @dataclass(frozen=True)
        class FakeFlag:
            line_id: str
            ref_key: tuple[str, str, str] | None
            flag_id: str
            polarity: int

        @dataclass(frozen=True)
        class FakeMeta:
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

        @dataclass(frozen=True)
        class FakeResult:
            refs: tuple[FakeRef, ...]
            flags: tuple[FakeFlag, ...]
            line_meta: dict[str, FakeMeta]
            choice_specs: dict[str, dict[str, int]]

        fake_res = FakeResult(
            refs=(
                FakeRef("str.000112", 1, "sc.bank84.keeper", "cop_bf", "$84:9000", None),
                FakeRef("str.000100", 1, "sc.bank84.keeper", "cop_bf", "", None),
                FakeRef("str.000130", 1, "sc.bank84.keeper", "cop_bf", "$84:9010", None),
                FakeRef("str.000130", 1, "sc.bank84.keeper", "cop_bf", "$84:9020", None),
            ),
            flags=(
                FakeFlag("str.000112", ("sc.bank84.keeper", "cop_bf", "$84:9000"), "flag.ev.05.b1", 1),
                FakeFlag("str.000100", None, "flag.ev.00.b0", 0),
                FakeFlag("str.000100", None, "flag.ov.00.b0", 1),  # ignored overflow bit
            ),
            line_meta={
                "str.000100": FakeMeta(
                    "str.000100", 1, "sc.bank84.keeper", "talk", "kasm_direct",
                    "zone.harbor_pier", False, None, "unknown", "tb.01_harbor", "tb.02_vault",
                ),
                "str.000112": FakeMeta(
                    "str.000112", 1, "sc.bank84.keeper", "talk", "kasm_direct",
                    "zone.harbor_pier", True, None, "unknown", "tb.01_harbor", None,
                ),
            },
            choice_specs={},
        )
        fake_mod = types.SimpleNamespace(attribute_project=lambda *a, **kw: fake_res)

        with tempfile.TemporaryDirectory(prefix="kataribe-test-") as td:
            root = Path(td)
            lifted, schemas, kb = _create_synthetic_fixture(root)
            out = root / "canon.sqlite"
            with mock.patch("kataribe.db_builder._maybe_run_attribution", return_value=fake_mod.attribute_project(lifted)):
                build_canon_db(lifted, out, schemas_dir=schemas, kb_dir=kb)

            con = sqlite3.connect(str(out))
            con.row_factory = sqlite3.Row
            try:
                # line_speakers beats script_speakers for str.000100.
                l100 = con.execute("SELECT * FROM line WHERE line_id = 'str.000100'").fetchone()
                self.assertEqual((l100["speaker_entity_id"], l100["speaker_conf"]), ("char.rowan", "inferred"))
                self.assertEqual(l100["min_beat_id"], "beat.01_harbor")
                self.assertEqual(l100["max_beat_id"], "beat.02_opt_vault")
                self.assertEqual(l100["zone_id"], "zone.harbor_pier")

                # script_speakers fills npc.keeper for str.000112.
                l112 = con.execute("SELECT * FROM line WHERE line_id = 'str.000112'").fetchone()
                self.assertEqual((l112["speaker_entity_id"], l112["speaker_conf"]), ("npc.keeper", "verified"))
                self.assertEqual(l112["has_choice"], 1)

                # Unanimous all-ref fallback fills npc.keeper when primary_script_id is None.
                l130 = con.execute("SELECT * FROM line WHERE line_id = 'str.000130'").fetchone()
                self.assertEqual((l130["speaker_entity_id"], l130["speaker_conf"]), ("npc.keeper", "verified"))

                refs = con.execute(
                    "SELECT ref_id, line_id, site_snes24, actor_entity_id FROM line_ref ORDER BY ref_id"
                ).fetchall()
                self.assertEqual(len(refs), 4)
                self.assertEqual(refs[0]["line_id"], "str.000100")
                self.assertEqual(refs[0]["site_snes24"], "")
                self.assertEqual(refs[1]["actor_entity_id"], "npc.keeper")

                guards = [
                    (r["line_id"], r["ref_id"], r["flag_id"], r["polarity"])
                    for r in con.execute(
                        "SELECT line_id, ref_id, flag_id, polarity FROM line_flag ORDER BY line_id, ref_id"
                    )
                ]
                self.assertEqual(
                    guards,
                    [
                        ("str.000100", 0, "flag.ev.00.b0", 0),
                        ("str.000112", refs[1]["ref_id"], "flag.ev.05.b1", 1),
                    ],
                )
            finally:
                con.close()

    def test_missing_attribution_import_fallback(self) -> None:
        with tempfile.TemporaryDirectory(prefix="kataribe-test-") as td:
            root = Path(td)
            lifted, schemas, kb = _create_synthetic_fixture(root, with_speakers=False)
            out = root / "canon.sqlite"
            real_import = __import__

            def _blocking_import(name: str, *args: object, **kwargs: object) -> object:
                fromlist = kwargs.get("fromlist") or (args[2] if len(args) > 2 else ())
                if name == "kataribe.attribution" or (
                    fromlist and "attribution" in fromlist
                ):
                    raise ImportError("simulated missing attribution")
                return real_import(name, *args, **kwargs)  # type: ignore[arg-type]

            with mock.patch("builtins.__import__", side_effect=_blocking_import):
                report = build_canon_db(
                    lifted, out, schemas_dir=schemas, kb_dir=kb, include_attribution=True
                )
            self.assertEqual(report.counts["line"], 5)
            self.assertEqual(report.counts["line_ref"], 0)
            self.assertEqual(report.counts["line_flag"], 0)

    def test_atomic_failure_preserves_existing_db(self) -> None:
        with tempfile.TemporaryDirectory(prefix="kataribe-test-") as td:
            root = Path(td)
            lifted, schemas, kb = _create_synthetic_fixture(root)
            out = root / "canon.sqlite"
            out.write_bytes(b"original-content")
            # Introduce a dangling continues_into target.
            path = lifted / "text" / "bank_84_dialogue.json"
            data = json.loads(path.read_text(encoding="utf-8"))
            data["strings"]["str.000100"]["continues_into"] = "str.does_not_exist"
            _write_json(path, data)
            with self.assertRaises(ValueError):
                build_canon_db(
                    lifted, out, schemas_dir=schemas, kb_dir=kb, include_attribution=False
                )
            self.assertEqual(out.read_bytes(), b"original-content")
            leftovers = [p.name for p in root.iterdir() if p.name.startswith(".canon.sqlite.")]
            self.assertEqual(leftovers, [])

    def test_plugin_custom_flag_wram_bases(self) -> None:
        with tempfile.TemporaryDirectory(prefix="kataribe-test-") as td:
            root = Path(td)
            lifted, schemas, kb = _create_synthetic_fixture(root)
            plugin_dir = root / "plugins"
            slug_dir = plugin_dir / "custom_rpg"
            slug_dir.mkdir(parents=True)
            (slug_dir / "plugin.py").write_text(
                "\n".join(
                    [
                        "from pathlib import Path",
                        "from kataribe.plugins import KataribeGamePlugin",
                        "",
                        "def create_plugin(kataribe_root: Path) -> KataribeGamePlugin:",
                        "    return KataribeGamePlugin(",
                        "        game_id='custom_rpg',",
                        "        display_name='Custom RPG',",
                        "        namespace_prefixes=('custom-',),",
                        "        default_namespace='custom-1.0',",
                        "        schemas_dir=kataribe_root / 'schemas',",
                        "        event_flag_wram_base=0x7F1200,",
                        "        room_flag_wram_base=0x3400,",
                        "    )",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            out = root / "custom.sqlite"
            build_canon_db(
                lifted,
                out,
                schemas_dir=schemas,
                kb_dir=kb,
                include_attribution=False,
                game_id="custom_rpg",
                plugin_dir=plugin_dir,
            )
            con = sqlite3.connect(str(out))
            con.row_factory = sqlite3.Row
            try:
                addrs = {
                    r["flag_id"]: r["wram_addr"]
                    for r in con.execute(
                        "SELECT flag_id, wram_addr FROM flag "
                        "WHERE flag_id IN ('flag.ev.00.b0', 'flag.ev.00.b1', 'flag.ev.05.b1', 'flag.ev.60.b0', 'flag.rm.00.b3', 'flag.rm.02.b0')"
                    )
                }
                self.assertEqual(
                    addrs,
                    {
                        "flag.ev.00.b0": "$7f:1200",
                        "flag.ev.00.b1": "$7f:1200",
                        "flag.ev.05.b1": "$7f:1205",
                        "flag.ev.60.b0": "$7f:1260",
                        "flag.rm.00.b3": "$7e:3400",
                        "flag.rm.02.b0": "$7e:3402",
                    },
                )
            finally:
                con.close()


if __name__ == "__main__":
    unittest.main()
