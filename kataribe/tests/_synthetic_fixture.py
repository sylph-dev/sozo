"""Shared strictly synthetic game fixture for Kataribe unit tests."""

from __future__ import annotations

import json
import shutil
import sys
from pathlib import Path
from typing import Any

_SRC_DIR = str(Path(__file__).resolve().parents[1] / "src")
if _SRC_DIR not in sys.path:
    sys.path.insert(0, _SRC_DIR)

from kataribe.db_builder import build_canon_db
from kataribe.paths import resolve_paths


def write_json(path: Path, obj: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(obj, indent=2, sort_keys=True, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )


def create_synthetic_world(root: Path) -> tuple[Path, Path, Path, Path]:
    """Create a complete synthetic lifted project, schemas dir, KB dir, and built SQLite DB."""
    lifted = root / "lifted"
    schemas = root / "schemas"
    kb = root / "kb"
    schemas.mkdir(parents=True, exist_ok=True)
    shutil.copy2(resolve_paths().schemas_dir / "canon_db_v0.sql", schemas / "canon_db_v0.sql")
    shutil.copy2(resolve_paths().schemas_dir / "canon_tiers.json", schemas / "canon_tiers.json")

    write_json(
        lifted / "manifest.json",
        {
            "format": "kintsugi-project/0",
            "schema_version": 0,
            "namespace": "synth-us-1.0",
            "kintsugi_version": "0.1.0-test",
            "schema_sig": "sig-synth",
            "base_rom_sha256": "a" * 64,
            "file_inventory_sha256": "b" * 64,
        },
    )
    write_json(
        lifted / "provenance.json",
        {
            "atoms": [
                {
                    "id": "str.000100",
                    "codec": "text_string",
                    "codec_params": {"key": "str.000100"},
                    "spans": [{"offset": "0x000100", "bus_addr": "$84:8100", "length": 36}],
                },
                {
                    "id": "str.000140",
                    "codec": "text_string",
                    "codec_params": {"key": "str.000140"},
                    "spans": [{"offset": "0x000140", "bus_addr": "$84:8140", "length": 44}],
                },
                {
                    "id": "str.000180",
                    "codec": "text_string",
                    "codec_params": {"key": "str.000180"},
                    "spans": [{"offset": "0x000180", "bus_addr": "$84:8180", "length": 42}],
                },
            ]
        },
    )
    write_json(
        lifted / "tables" / "ppu_presets.json",
        {"records": [{"id": "ppu.preset_00", "bg_mode": "0x01"}]},
    )
    write_json(
        lifted / "tables" / "map_headers.json",
        {
            "records": [
                {
                    "id": "map.01",
                    "index": 1,
                    "tileset_index": 0,
                    "arrangement_index": 0,
                    "palette_index": 0,
                    "bgm_index": 1,
                    "spawn_list_index": 0,
                    "ppu_preset": "ppu.preset_00",
                },
                {
                    "id": "map.02",
                    "index": 2,
                    "tileset_index": 1,
                    "arrangement_index": 1,
                    "palette_index": 1,
                    "bgm_index": 2,
                    "spawn_list_index": 1,
                    "ppu_preset": "ppu.preset_00",
                },
            ]
        },
    )
    write_json(
        lifted / "text" / "bank_84_dialogue.json",
        {
            "strings": {
                "str.000100": {
                    "engine": "dialogue",
                    "markup": "{stdbox}Rowan waits at Harbor Pier.{wait}{close}",
                    "preview": "Rowan waits at Harbor Pier.",
                    "terminator": "0xc0",
                },
                "str.000140": {
                    "engine": "dialogue",
                    "markup": "{stdbox}The Beacon Tower watches the eastern sea.{wait}{close}",
                    "preview": "The Beacon Tower watches the eastern sea.",
                    "terminator": "0xc0",
                },
                "str.000180": {
                    "engine": "dialogue",
                    "markup": "{stdbox}The Star Key opens the Astral Vault.{wait}{close}",
                    "preview": "The Star Key opens the Astral Vault.",
                    "terminator": "0xc0",
                },
            }
        },
    )

    write_json(
        schemas / "sources_seed.json",
        {
            "sources": [
                {
                    "source_id": "src.synth_rom_us",
                    "title": "Synthetic Adventure US ROM",
                    "publisher": "Example Soft",
                    "pub_date": "1994",
                    "region": "US",
                    "language": "en",
                    "kind": "rom",
                    "tier": "A",
                    "subtier": "A-US",
                    "reliability": "high",
                    "notes": "Synthetic unit-test source.",
                },
                {
                    "source_id": "src.synth_rom_jp",
                    "title": "Synthetic Adventure JP ROM",
                    "publisher": "Example Soft",
                    "pub_date": "1993",
                    "region": "JP",
                    "language": "ja",
                    "kind": "rom",
                    "tier": "A",
                    "subtier": "A-JP",
                    "reliability": "high",
                    "notes": "Synthetic original-language source.",
                },
            ]
        },
    )
    write_json(
        schemas / "beats_seed.json",
        {
            "beats": [
                {
                    "beat_id": "beat.01_harbor",
                    "ord": 10,
                    "act": 1,
                    "name": "Harbor Pier",
                    "in_world_era": "main_journey",
                    "is_optional": False,
                    "revisitable": True,
                    "verified_maps": ["map.01"],
                    "sample_state": "01_harbor",
                    "save_states": ["01_harbor"],
                    "party_present": ["char.rowan", "char.mira"],
                    "summary": "Rowan and Mira meet at Harbor Pier.",
                },
                {
                    "beat_id": "beat.02_opt_vault",
                    "ord": 20,
                    "act": 2,
                    "name": "Astral Vault",
                    "in_world_era": "main_journey",
                    "is_optional": True,
                    "revisitable": False,
                    "verified_maps": ["map.02"],
                    "sample_state": None,
                    "save_states": [],
                    "party_present": ["char.rowan"],
                    "summary": "Optional hidden Astral Vault.",
                },
                {
                    "beat_id": "beat.03_citadel",
                    "ord": 30,
                    "act": 3,
                    "name": "Sky Citadel",
                    "in_world_era": "main_journey",
                    "is_optional": False,
                    "revisitable": False,
                    "verified_maps": ["map.02"],
                    "sample_state": None,
                    "save_states": [],
                    "party_present": ["char.rowan"],
                    "summary": "Final climb to the Sky Citadel.",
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
                    "to_beat_id": "beat.03_citadel",
                    "edge_kind": "precedes",
                },
            ],
        },
    )
    write_json(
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
                    "summary": "Protagonist navigator.",
                    "aliases": [
                        {
                            "text": "Rowan",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": False,
                        },
                        {
                            "text": "Rohan",
                            "alias_kind": "eu_fr",
                            "is_us_surface": False,
                            "forbidden_in_us": True,
                            "forbidden_in_jp": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": False,
                        },
                    ],
                },
                {
                    "entity_id": "char.mira",
                    "kind": "char",
                    "surface_us": "Mira",
                    "canon_jp": "Mira",
                    "canon_jp_gloss": "Mira",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "summary": "Navigator companion.",
                    "aliases": [
                        {
                            "text": "Mira",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": False,
                        }
                    ],
                },
                {
                    "entity_id": "char.orin",
                    "kind": "npc",
                    "surface_us": "Elder Orin",
                    "canon_jp": "Orin",
                    "canon_jp_gloss": "Elder Orin",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "is_meta_knower": False,
                    "summary": "Keeper of the Harbor Pier.",
                    "aliases": [
                        {
                            "text": "Orin",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": False,
                        }
                    ],
                },
                {
                    "entity_id": "char.aida",
                    "kind": "char",
                    "surface_us": "Aida",
                    "canon_jp": "Aida",
                    "canon_jp_gloss": "Aida",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "is_meta_knower": True,
                    "summary": "Oracle of the Astral Vault.",
                    "aliases": [
                        {
                            "text": "Aida",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": False,
                        },
                        {
                            "text": "A\u00efda",
                            "alias_kind": "eu_fr",
                            "is_us_surface": False,
                            "forbidden_in_us": True,
                            "forbidden_in_jp": True,
                            "case_sensitive": True,
                            "word_boundary": True,
                            "homograph_warning": False,
                        },
                    ],
                },
                {
                    "entity_id": "loc.harbor",
                    "kind": "loc",
                    "surface_us": "Harbor Pier",
                    "canon_jp": "Minato",
                    "canon_jp_gloss": "Harbor Pier",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "summary": "Starting coastal harbor.",
                    "aliases": [
                        {
                            "text": "Harbor Pier",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": False,
                            "word_boundary": True,
                            "homograph_warning": False,
                        },
                        {
                            "text": "Port Minato",
                            "alias_kind": "canonical_jp_roman",
                            "is_us_surface": False,
                            "forbidden_in_us": True,
                            "forbidden_in_jp": False,
                            "case_sensitive": False,
                            "word_boundary": True,
                            "homograph_warning": False,
                        },
                    ],
                },
                {
                    "entity_id": "loc.citadel",
                    "kind": "loc",
                    "surface_us": "Sky Citadel",
                    "canon_jp": "Sora no Shiro",
                    "canon_jp_gloss": "Sky Castle",
                    "divergence": "rename",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.03_citadel",
                    "summary": "Floating final fortress.",
                    "aliases": [
                        {
                            "text": "Sky Citadel",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": False,
                            "word_boundary": True,
                            "homograph_warning": False,
                        }
                    ],
                },
                {
                    "entity_id": "item.star_key",
                    "kind": "item",
                    "surface_us": "Star Key",
                    "canon_jp": "Hoshi no Kagi",
                    "canon_jp_gloss": "Star Key",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.02_opt_vault",
                    "summary": "Relic key for the Astral Vault.",
                    "aliases": [
                        {
                            "text": "Star Key",
                            "alias_kind": "canonical_us",
                            "is_us_surface": True,
                            "case_sensitive": False,
                            "word_boundary": True,
                            "homograph_warning": False,
                        }
                    ],
                },
                {
                    "entity_id": "concept.public_common",
                    "kind": "concept",
                    "surface_us": "Public Common Knowledge",
                    "canon_jp": "Public Common Knowledge",
                    "canon_jp_gloss": "Public Common Knowledge",
                    "divergence": "meta",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "introduced_beat_id": "beat.01_harbor",
                    "is_meta_knower": True,
                    "summary": "Baseline public knowledge across townsfolk.",
                    "aliases": [],
                },
            ],
            "relations": [
                {
                    "from_entity_id": "char.rowan",
                    "relation": "ally_of",
                    "to_entity_id": "char.mira",
                    "source_tier": "A",
                    "verified": True,
                }
            ],
        },
    )
    write_json(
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
                    "speech_patterns": "Measured maritime phrasing.",
                    "vocabulary_notes": "Uses compass and tide metaphors.",
                    "avoid_notes": "Avoid modern slang.",
                    "color_tags": [4],
                    "voice_tags": [16],
                    "dict0_preset": None,
                    "arc_shifts": [],
                    "sample_line_ids": ["str.000100"],
                    "sample_query": {"entity_id": "char.rowan", "limit": 4},
                }
            ]
        },
    )
    write_json(
        schemas / "facts_seed.json",
        {
            "facts": [
                {
                    "fact_id": "fact.astral_vault_secret",
                    "subject_entity_id": "loc.harbor",
                    "category": "geography",
                    "canon_jp": "The Astral Vault lies hidden beneath the pier.",
                    "surface_us": "The Astral Vault lies hidden beneath the pier.",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "in_world_era": "main_journey",
                    "established_beat_id": "beat.01_harbor",
                    "source_id": "src.synth_rom_us",
                    "evidence_line_ids": ["str.000180"],
                },
                {
                    "fact_id": "fact.orin_departed",
                    "subject_entity_id": "char.orin",
                    "category": "mortality",
                    "canon_jp": "Elder Orin sacrifices himself before the Sky Citadel.",
                    "surface_us": "Elder Orin sacrifices himself before the Sky Citadel.",
                    "divergence": "none",
                    "source_tier": "A",
                    "source_region": "US",
                    "verified": True,
                    "in_world_era": "main_journey",
                    "established_beat_id": "beat.03_citadel",
                    "source_id": "src.synth_rom_us",
                    "evidence_line_ids": ["str.000140"],
                },
            ],
            "knowledge": [
                {
                    "entity_id": "char.rowan",
                    "fact_id": "fact.astral_vault_secret",
                    "state": "witnessed",
                    "since_beat_id": "beat.02_opt_vault",
                    "until_beat_id": None,
                    "required_flag_id": "flag.ev.05.b1",
                    "source_tier": "A",
                    "verified": True,
                },
                {
                    "entity_id": "char.mira",
                    "fact_id": "fact.astral_vault_secret",
                    "state": "unaware",
                    "since_beat_id": "beat.01_harbor",
                    "until_beat_id": None,
                    "source_tier": "A",
                    "verified": True,
                },
                {
                    "entity_id": "concept.public_common",
                    "fact_id": "fact.astral_vault_secret",
                    "state": "unaware",
                    "since_beat_id": "beat.01_harbor",
                    "until_beat_id": None,
                    "source_tier": "A",
                    "verified": True,
                },
            ],
        },
    )
    write_json(
        schemas / "invariants.json",
        {
            "invariants": [
                {
                    "constraint_id": "rule.no_cross_region_alias_leak",
                    "category": "alias_consistency",
                    "check_mode": "deterministic",
                    "severity": "error",
                    "scope": "global",
                    "rationale": "Reject forbidden regional aliases in active layer.",
                    "rule_kind": "alias_scan_forbidden",
                    "payload": {},
                    "layer_policy": {"surface_us": "error", "canon_jp": "error", "both": "warn"},
                    "source_id": "src.synth_rom_us",
                },
                {
                    "constraint_id": "rule.no_modern_anachronism",
                    "category": "register_policy",
                    "check_mode": "deterministic",
                    "severity": "error",
                    "scope": "global",
                    "rationale": "Disallow modern technology terms.",
                    "rule_kind": "term_blocklist",
                    "payload": {"terms": ["smartphone", "GPS", "internet"]},
                    "layer_policy": {"surface_us": "error", "canon_jp": "error", "both": "error"},
                    "source_id": "src.synth_rom_us",
                },
                {
                    "constraint_id": "rule.astral_vault_secrecy",
                    "category": "epistemic_safety",
                    "check_mode": "deterministic",
                    "severity": "error",
                    "scope": "global",
                    "rationale": "Ordinary speakers cannot reference the hidden Astral Vault.",
                    "rule_kind": "public_secret_term_guard",
                    "payload": {
                        "fact_id": "fact.astral_vault_secret",
                        "public_knower": "concept.public_common",
                        "exempt_speakers": ["char.aida"],
                        "terms": ["Astral Vault"],
                    },
                    "layer_policy": {"surface_us": "error", "canon_jp": "error", "both": "error"},
                    "source_id": "src.synth_rom_us",
                },
                {
                    "constraint_id": "rule.no_early_citadel_spoilers",
                    "category": "timeline_order",
                    "check_mode": "deterministic",
                    "severity": "error",
                    "scope": "global",
                    "rationale": "Do not mention Sky Citadel before beat.03_citadel.",
                    "rule_kind": "entity_intro_before_beat",
                    "payload": {},
                    "layer_policy": {"surface_us": "error", "canon_jp": "error", "both": "error"},
                    "source_id": "src.synth_rom_us",
                },
                {
                    "constraint_id": "rule.optional_vault_flag",
                    "category": "flag_precondition",
                    "check_mode": "deterministic",
                    "severity": "error",
                    "scope": "global",
                    "rationale": "Referencing optional Star Key requires flag.ev.05.b1.",
                    "rule_kind": "optional_flag_precondition",
                    "payload": {
                        "optional_beats": ["beat.02_opt_vault"],
                    },
                    "layer_policy": {"surface_us": "error", "canon_jp": "error", "both": "error"},
                    "source_id": "src.synth_rom_us",
                },
                {
                    "constraint_id": "rule.markup_balanced",
                    "category": "markup_voice",
                    "check_mode": "deterministic",
                    "severity": "error",
                    "scope": "global",
                    "rationale": "Validate balanced markup tags.",
                    "rule_kind": "markup_tag_check",
                    "payload": {},
                    "layer_policy": {"surface_us": "error", "canon_jp": "error", "both": "error"},
                    "source_id": "src.synth_rom_us",
                },
            ]
        },
    )
    write_json(
        schemas / "speakers_seed.json",
        {
            "defaults": {"by_engine": {"dialogue": ["char.rowan", "inferred"]}},
            "by_line_id": {
                "str.000100": ["char.rowan", "verified"],
                "str.000140": ["char.orin", "verified"],
                "str.000180": ["char.aida", "verified"],
            },
        },
    )
    write_json(
        kb / "notes" / "event_flags_and_beats.json",
        {
            "event_flags": [
                {
                    "flag_id": "flag.ev.05.b1",
                    "bit_index": 41,
                    "byte_offset": 5,
                    "bit": 1,
                    "status": "used",
                    "first_state": "01_harbor",
                    "set_scripts": ["sc.bank84.keeper"],
                    "notes": "Set when player unlocks the Astral Vault.",
                }
            ],
            "beats": [
                {
                    "beat_id": "tb.01_harbor",
                    "ord": 0,
                    "entry_flag_id": "flag.ev.05.b1",
                    "flags_set": ["flag.ev.05.b1"],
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
                    "zone_id": "zone.harbor_sidequest",
                    "label": "Harbor Sidequest",
                    "map_ids": [1],
                    "script_ids": ["sc.bank84.keeper"],
                    "available_from_beat": "tb.01_harbor",
                    "available_until_beat": "tb.02_vault",
                    "risk": "low",
                    "free_flag_budget": "1-2 free flags",
                    "free_byte_budget": {"$84": 512},
                    "notes": "Safe sidequest zone.",
                }
            ],
        },
    )

    db_path = root / "canon.sqlite"
    build_canon_db(
        lifted,
        db_path,
        schemas_dir=schemas,
        kb_dir=kb,
        include_attribution=False,
    )
    return lifted, schemas, kb, db_path
