"""Unit tests for the game-agnostic KataribeGamePlugin discovery and resolution SPI."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

_SRC_DIR = str(Path(__file__).resolve().parents[1] / "src")
if _SRC_DIR not in sys.path:
    sys.path.insert(0, _SRC_DIR)

from kataribe.plugins import (
    DEFAULT_EVENT_FLAG_WRAM_BASE,
    DEFAULT_ROOM_FLAG_WRAM_BASE,
    KataribePluginRegistry,
    format_wram_addr,
)


class KataribePluginRegistryTest(unittest.TestCase):
    def test_empty_core_falls_back_to_generic_plugin(self) -> None:
        reg = KataribePluginRegistry.discover()
        self.assertEqual(reg.list_plugins(), [])
        fallback = reg.resolve()
        self.assertEqual(fallback.game_id, "generic")
        self.assertEqual(fallback.default_namespace, "generic-1.0")
        self.assertEqual(fallback.event_flag_wram_base, DEFAULT_EVENT_FLAG_WRAM_BASE)
        self.assertEqual(fallback.room_flag_wram_base, DEFAULT_ROOM_FLAG_WRAM_BASE)
        self.assertEqual(format_wram_addr(fallback.event_flag_wram_base, 0), "$7e:0a00")
        self.assertEqual(format_wram_addr(fallback.room_flag_wram_base, 0), "$7e:0a80")
        self.assertEqual(format_wram_addr(0x0A00, 5), "$7e:0a05")
        self.assertEqual(format_wram_addr(0x7F0000, 0x10), "$7f:0010")
        for bad in (-1, True, 0x1000000):
            with self.assertRaises(ValueError):
                format_wram_addr(bad, 0)
        self.assertEqual(reg.resolve(game_id="generic").game_id, "generic")

        with self.assertRaises(ValueError):
            reg.resolve(game_id="nonexistent_game")

    def test_external_plugin_dir_discovery_and_resolution(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            ext_dir = root / "plugins"
            slug_dir = ext_dir / "example_rpg"
            schemas_dir = slug_dir / "schemas"
            schemas_dir.mkdir(parents=True)

            (slug_dir / "plugin.py").write_text(
                "\n".join(
                    [
                        "from pathlib import Path",
                        "from kataribe.plugins import KataribeGamePlugin",
                        "",
                        "def create_plugin(kataribe_root: Path) -> KataribeGamePlugin:",
                        "    return KataribeGamePlugin(",
                        "        game_id='example_rpg',",
                        "        display_name='Example RPG',",
                        "        namespace_prefixes=('example-rpg-',),",
                        "        default_namespace='example-rpg-us-1.0',",
                        "        schemas_dir=Path(__file__).resolve().parent / 'schemas',",
                        "        rom_matcher=lambda raw: raw.startswith(b'EXRPG'),",
                        "    )",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )

            reg = KataribePluginRegistry.discover(plugin_dir=ext_dir)
            self.assertEqual([p.game_id for p in reg.list_plugins()], ["example_rpg"])
            self.assertEqual(reg.resolve(game_id="example_rpg").display_name, "Example RPG")
            self.assertEqual(
                reg.resolve(manifest_namespace="example-rpg-jp-1.0").game_id, "example_rpg"
            )
            self.assertEqual(reg.resolve(rom_bytes=b"EXRPG\x00\x01").game_id, "example_rpg")
            self.assertEqual(reg.resolve(rom_bytes=b"OTHER").game_id, "generic")


if __name__ == "__main__":
    unittest.main()
