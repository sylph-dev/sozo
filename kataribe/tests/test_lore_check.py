"""Unit tests for ``kataribe.lore_check`` (5-stage hybrid checker + citation gate)."""

from __future__ import annotations

import sqlite3
import tempfile
import unittest
from pathlib import Path

from _synthetic_fixture import create_synthetic_world
from kataribe.db import open_readonly
from kataribe.lore_check import (
    CITATION_GATE_REF,
    build_evidence_packet,
    check_lore,
    validate_judge_response,
)
from kataribe.models import VALID_CITATION_PREFIXES, CheckResult


def _citation_exists_in_db(con: sqlite3.Connection, cite: str) -> bool:
    prefix, ident = cite.split(":", 1)
    tag = prefix + ":"
    if tag not in VALID_CITATION_PREFIXES:
        return False
    if tag == "knowledge:":
        return (
            con.execute("SELECT 1 FROM knowledge WHERE knowledge_id = ?", (int(ident),)).fetchone()
            is not None
        )
    mapping = {
        "line:": ("line", "line_id"),
        "fact:": ("fact", "fact_id"),
        "beat:": ("beat", "beat_id"),
        "rule:": ("lore_constraint", "constraint_id"),
        "src:": ("source", "source_id"),
        "flag:": ("flag", "flag_id"),
        "entity:": ("entity", "entity_id"),
    }
    table, col = mapping[tag]
    return con.execute(f"SELECT 1 FROM {table} WHERE {col} = ?", (ident,)).fetchone() is not None


class LoreCheckTests(unittest.TestCase):
    _tmpdir: tempfile.TemporaryDirectory[str]
    db_path: Path
    con: sqlite3.Connection

    @classmethod
    def setUpClass(cls) -> None:
        cls._tmpdir = tempfile.TemporaryDirectory()
        _, _, _, cls.db_path = create_synthetic_world(Path(cls._tmpdir.name))
        cls.con = open_readonly(cls.db_path)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.con.close()
        cls._tmpdir.cleanup()

    def _assert_all_citations_valid(self, res: CheckResult, label: str) -> None:
        for obj in res.objections:
            self.assertGreaterEqual(len(obj.citations), 1, f"{label}: missing citation on {obj}")
            for c in obj.citations:
                self.assertTrue(
                    _citation_exists_in_db(self.con, c),
                    f"{label}: invalid citation {c!r} on {obj}",
                )

    def test_clean_draft_passes_and_is_deterministic(self) -> None:
        res1 = check_lore(
            self.con,
            draft_markup="{stdbox}Rowan checks the compass at Harbor Pier.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.rowan",
            layer="surface_us",
        )
        res2 = check_lore(
            self.con,
            draft_markup="{stdbox}Rowan checks the compass at Harbor Pier.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.rowan",
            layer="surface_us",
        )
        self.assertEqual(res1, res2)
        self.assertEqual(res1.verdict, "pass")
        self.assertTrue(res1.ok)

    def test_cross_region_alias_and_diacritic_collision_guard(self) -> None:
        # Forbidden EU alias 'Rohan' fails in surface_us.
        bad_eu = check_lore(
            self.con,
            draft_markup="{stdbox}Rohan set sail early.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.mira",
            layer="surface_us",
        )
        self.assertEqual(bad_eu.verdict, "block")
        self.assertIn("rule.no_cross_region_alias_leak", {o.rule for o in bad_eu.objections})
        self._assert_all_citations_valid(bad_eu, "bad_eu")

        # Canonical ASCII 'Aida' must NOT collide with forbidden EU diacritic alias 'Aïda'.
        ok_ascii = check_lore(
            self.con,
            draft_markup="{stdbox}Aida watched the lighthouse.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.aida",
            layer="surface_us",
        )
        self.assertNotIn("rule.no_cross_region_alias_leak", {o.rule for o in ok_ascii.objections})
        self.assertEqual(ok_ascii.verdict, "pass")

        # JP gloss alias 'Port Minato' fails in surface_us, allowed in canon_jp, warns in both.
        us_res = check_lore(
            self.con,
            draft_markup="{stdbox}Welcome to Port Minato.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.mira",
            layer="surface_us",
        )
        self.assertEqual(us_res.verdict, "block")

        jp_res = check_lore(
            self.con,
            draft_markup="{stdbox}Welcome to Port Minato.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.mira",
            layer="canon_jp",
        )
        self.assertEqual(jp_res.verdict, "pass")

        both_res = check_lore(
            self.con,
            draft_markup="{stdbox}Welcome to Port Minato.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.mira",
            layer="both",
        )
        self.assertEqual(both_res.verdict, "warn")

    def test_modern_anachronism_and_early_timeline_spoiler(self) -> None:
        anach = check_lore(
            self.con,
            draft_markup="{stdbox}Check your GPS before sailing.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.rowan",
        )
        self.assertEqual(anach.verdict, "block")
        self.assertIn("rule.no_modern_anachronism", {o.rule for o in anach.objections})
        self._assert_all_citations_valid(anach, "anach")

        early = check_lore(
            self.con,
            draft_markup="{stdbox}We will reach the Sky Citadel tonight.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.mira",
        )
        self.assertEqual(early.verdict, "block")
        self.assertIn("rule.no_early_citadel_spoilers", {o.rule for o in early.objections})
        self._assert_all_citations_valid(early, "early")

        late = check_lore(
            self.con,
            draft_markup="{stdbox}We finally reached the Sky Citadel.{wait}{close}",
            beat_id="beat.03_citadel",
            speaker_id="char.rowan",
        )
        self.assertEqual(late.verdict, "pass")

    def test_public_secret_guard_and_optional_flag_precondition(self) -> None:
        # Mira does not know about the Astral Vault.
        leak = check_lore(
            self.con,
            draft_markup="{stdbox}Have you visited the Astral Vault?{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.mira",
        )
        self.assertEqual(leak.verdict, "block")
        self.assertIn("rule.astral_vault_secrecy", {o.rule for o in leak.objections})
        self._assert_all_citations_valid(leak, "leak")

        # Exempt oracle char.aida may speak of the Astral Vault.
        oracle_ok = check_lore(
            self.con,
            draft_markup="{stdbox}The Astral Vault sleeps beneath the pier.{wait}{close}",
            beat_id="beat.01_harbor",
            speaker_id="char.aida",
        )
        self.assertEqual(oracle_ok.verdict, "pass")

        # Optional Star Key at beat.03_citadel without required flag fails; with flag.ev.05.b1 passes.
        no_flag = check_lore(
            self.con,
            draft_markup="{stdbox}Rowan holds the Star Key.{wait}{close}",
            beat_id="beat.03_citadel",
            speaker_id="char.rowan",
        )
        self.assertEqual(no_flag.verdict, "block")
        self.assertIn("rule.optional_vault_flag", {o.rule for o in no_flag.objections})

        with_flag = check_lore(
            self.con,
            draft_markup="{stdbox}Rowan holds the Star Key.{wait}{close}",
            beat_id="beat.03_citadel",
            speaker_id="char.rowan",
            flags_set=["flag.ev.05.b1"],
        )
        self.assertEqual(with_flag.verdict, "pass")

    def test_stage3_evidence_packet_and_citation_gate(self) -> None:
        pkt = build_evidence_packet(
            self.con,
            draft_markup="{stdbox}Elder Orin greets us at the Sky Citadel.{wait}{close}",
            beat_id="beat.03_citadel",
            speaker_id="char.rowan",
        )
        self.assertEqual(pkt["beat"]["beat_id"], "beat.03_citadel")
        self.assertGreaterEqual(len(pkt["relevant_facts"]), 1)

        gated = validate_judge_response(
            self.con,
            {
                "verdict": "block",
                "objections": [
                    {
                        "severity": "error",
                        "rule": "rule.astral_vault_secrecy",
                        "message": "Grounded objection",
                        "citations": ["entity:char.orin", "beat:beat.03_citadel"],
                    },
                    {
                        "severity": "error",
                        "rule": "rule.fabricated",
                        "message": "Hallucinated citation",
                        "citations": ["entity:char.does_not_exist"],
                    },
                ],
            },
            pkt["allowed_citations"],
        )
        self.assertEqual(len(gated), 2)
        self.assertEqual(gated[0].severity, "error")
        self.assertEqual(gated[0].message, "Grounded objection")
        self.assertEqual(gated[1].severity, "warn")
        self.assertIn("[ungrounded]", gated[1].message)
        self.assertTrue(CITATION_GATE_REF)

    def test_invalid_arguments_raise_value_error(self) -> None:
        with self.assertRaises(ValueError):
            check_lore(self.con, draft_markup="hi", beat_id="beat.01_harbor", layer="invalid")
        with self.assertRaises(ValueError):
            check_lore(self.con, draft_markup="hi", beat_id="beat.01_harbor", mode="invalid")


if __name__ == "__main__":
    unittest.main()
