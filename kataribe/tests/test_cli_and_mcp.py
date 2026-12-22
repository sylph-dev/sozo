"""Unit tests for Kataribe CLI dispatch, MCP stdio wire protocol, paths, and hygiene."""

from __future__ import annotations

import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from _synthetic_fixture import create_synthetic_world
from kataribe.cli import main
from kataribe.db import probe_sqlite
from kataribe.hygiene import scan_tree
from kataribe.mcp import handle_request, list_tools, serve_stdio
from kataribe.paths import resolve_paths
from kataribe.pipeline import KataribePipeline
from kataribe.query import db_stats, get_line, search_lines


class CliAndMcpTest(unittest.TestCase):
    def test_sqlite_capabilities(self) -> None:
        caps = probe_sqlite()
        self.assertTrue(caps.has_fts5)
        self.assertTrue(caps.has_json)

    def test_mcp_protocol_and_live_db_queries(self) -> None:
        tools = [t["name"] for t in list_tools()]
        self.assertEqual(
            tools,
            [
                "kataribe_lore_query",
                "kataribe_lore_timeline",
                "kataribe_lore_check",
            ],
        )
        dotted = [t["name"] for t in list_tools(tool_style="dotted")]
        self.assertEqual(dotted, ["lore.query", "lore.timeline", "lore.check"])

        pipeline_no_db = KataribePipeline()
        r_init = handle_request(
            '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}', pipeline_no_db
        )
        assert r_init is not None
        self.assertEqual(r_init["result"]["protocolVersion"], "2024-11-05")
        self.assertEqual(r_init["result"]["serverInfo"]["name"], "kataribe-mcp")

        self.assertIsNone(
            handle_request(
                '{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}',
                pipeline_no_db,
            )
        )

        # Unconfigured canon DB returns explicit JSON-RPC error.
        for name in ("kataribe_lore_check", "lore.check"):
            resp = handle_request(
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": 2,
                        "method": "tools/call",
                        "params": {
                            "name": name,
                            "arguments": {"draft_markup": "hi", "beat_id": "beat.01_harbor"},
                        },
                    }
                ),
                pipeline_no_db,
            )
            assert resp is not None
            self.assertEqual(resp["error"]["code"], -32000)
            self.assertIn("canon DB", resp["error"]["message"])

        # Live synthetic DB works via MCP stdio server.
        with tempfile.TemporaryDirectory() as td:
            _, _, _, db_path = create_synthetic_world(Path(td))
            pipeline = KataribePipeline(db_path=db_path)

            q_resp = handle_request(
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": 10,
                        "method": "tools/call",
                        "params": {
                            "name": "kataribe_lore_query",
                            "arguments": {"q": "Harbor", "beat_id": "beat.03_citadel"},
                        },
                    }
                ),
                pipeline,
            )
            assert q_resp is not None
            self.assertIn("result", q_resp)

            c_resp = handle_request(
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": 11,
                        "method": "tools/call",
                        "params": {
                            "name": "kataribe_lore_check",
                            "arguments": {
                                "draft_markup": "{stdbox}Rowan waits at Harbor Pier.{wait}{close}",
                                "beat_id": "beat.01_harbor",
                                "speaker_id": "char.rowan",
                            },
                        },
                    }
                ),
                pipeline,
            )
            assert c_resp is not None
            payload = json.loads(c_resp["result"]["content"][0]["text"])
            self.assertEqual(payload["verdict"], "pass")

            # Stdio framing keeps diagnostics strictly on stderr.
            req_line = '{"jsonrpc":"2.0","id":12,"method":"tools/list","params":{}}\n'
            out_buf = io.StringIO()
            err_buf = io.StringIO()
            serve_stdio(pipeline, stdin=io.StringIO(req_line), stdout=out_buf, stderr=err_buf)
            parsed = json.loads(out_buf.getvalue().strip())
            self.assertEqual(parsed["id"], 12)
            self.assertEqual(len(parsed["result"]["tools"]), 3)

    def test_cli_subcommands_and_query_helpers(self) -> None:
        self.assertEqual(main(["version"]), 0)
        self.assertEqual(main(["info"]), 0)
        self.assertEqual(main(["plugins", "--json"]), 0)

        with tempfile.TemporaryDirectory() as td:
            _, _, _, db_path = create_synthetic_world(Path(td))
            self.assertEqual(main(["query", str(db_path), "--stats", "--json"]), 0)
            self.assertEqual(main(["query", str(db_path), "Harbor", "--json"]), 0)
            self.assertEqual(
                main(["lore-query", str(db_path), "Rowan", "--beat", "beat.03_citadel", "--json"]),
                0,
            )
            self.assertEqual(
                main(
                    [
                        "check",
                        str(db_path),
                        "Rowan waits at Harbor Pier.",
                        "--beat",
                        "beat.01_harbor",
                        "--speaker",
                        "char.rowan",
                    ]
                ),
                0,
            )

            import sqlite3

            con = sqlite3.connect(str(db_path))
            con.row_factory = sqlite3.Row
            try:
                stats = db_stats(con)
                self.assertEqual(stats["counts"]["line"], 3)
                line = get_line(con, "str.000100")
                self.assertIsNotNone(line)
                hits = search_lines(con, "Harbor")
                self.assertGreaterEqual(len(hits), 1)
            finally:
                con.close()

    def test_hygiene_scanner_catches_banned_extensions_and_local_paths(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "clean.txt").write_text("Clean documentation.\n", encoding="utf-8")
            self.assertTrue(scan_tree(root).ok)

            (root / "dump.sfc").write_bytes(b"\x00" * 16)
            (root / "leak.md").write_text(
                "local path: " + "/" + "Users" + "/alice/rom.sfc\n", encoding="utf-8"
            )
            rep = scan_tree(root)
            self.assertFalse(rep.ok)
            self.assertTrue(any("banned extension '.sfc'" in v for v in rep.violations))
            self.assertTrue(any("local-home-macos" in v for v in rep.violations))

    def test_paths_default_rom_and_env_override(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            sozo_root = Path(td)
            kroot = sozo_root / "kataribe"
            kroot.mkdir(parents=True)
            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop("KINTSUGI_ROM_PATH", None)
                self.assertEqual(
                    resolve_paths(kroot).default_rom,
                    (sozo_root / "roms" / "game.sfc").resolve(),
                )
            custom = sozo_root / "custom.sfc"
            with mock.patch.dict(os.environ, {"KINTSUGI_ROM_PATH": str(custom)}):
                self.assertEqual(resolve_paths(kroot).default_rom, custom.resolve())


if __name__ == "__main__":
    unittest.main()
