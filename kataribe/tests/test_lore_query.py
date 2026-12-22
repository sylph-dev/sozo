"""Unit tests for ``kataribe.lore_query`` using strictly synthetic canon data."""

from __future__ import annotations

import sqlite3
import tempfile
import unittest
from pathlib import Path

from _synthetic_fixture import create_synthetic_world
from kataribe.db import open_readonly
from kataribe.lore_query import get_timeline, query_lore


class LoreQueryTests(unittest.TestCase):
    _tmpdir: tempfile.TemporaryDirectory[str]
    con: sqlite3.Connection

    @classmethod
    def setUpClass(cls) -> None:
        cls._tmpdir = tempfile.TemporaryDirectory()
        _, _, _, db_path = create_synthetic_world(Path(cls._tmpdir.name))
        cls.con = open_readonly(db_path)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.con.close()
        cls._tmpdir.cleanup()

    def test_query_lines_entities_facts_and_styles(self) -> None:
        res = query_lore(self.con, q="Harbor")
        self.assertGreaterEqual(len(res["lines"]), 1)
        self.assertGreaterEqual(len(res["entities"]), 1)

        styles = query_lore(self.con, q="Rowan", kinds=["style"])
        self.assertEqual(len(styles["styles"]), 1)
        self.assertEqual(styles["styles"][0]["style_id"], "style.rowan")

        facts = query_lore(self.con, q="Astral Vault", beat_id="beat.03_citadel", kinds=["fact"])
        self.assertEqual(len(facts["facts"]), 1)
        self.assertEqual(facts["facts"][0]["fact_id"], "fact.astral_vault_secret")

    def test_query_timeline_respects_dag_range(self) -> None:
        tl = get_timeline(
            self.con,
            from_beat="beat.01_harbor",
            to_beat="beat.03_citadel",
        )
        beat_ids = [b["beat_id"] for b in tl["beats"]]
        self.assertIn("beat.01_harbor", beat_ids)
        self.assertIn("beat.03_citadel", beat_ids)
        self.assertNotIn("beat.02_opt_vault", beat_ids)


if __name__ == "__main__":
    unittest.main()
