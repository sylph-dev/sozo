"""Multi-game plugin protocol and discovery registry for Kataribe."""

from __future__ import annotations

import importlib.util
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable


DEFAULT_EVENT_FLAG_WRAM_BASE = 0x7E0A00
DEFAULT_ROOM_FLAG_WRAM_BASE = 0x7E0A80


def format_wram_addr(base: int, byte_offset: int = 0) -> str:
    """Format a 24-bit SNES WRAM address string (e.g. ``$7e:0a00``).

    ``base`` may be either a full 24-bit address (e.g. ``0x7E0A00``,
    ``0x7F0000``) or a 16-bit offset within bank ``$7E`` (e.g. ``0x0A00``).
    """
    if isinstance(base, bool) or not isinstance(base, int) or not (0 <= base <= 0xFFFFFF):
        raise ValueError(f"Invalid WRAM base address: {base!r}")
    if isinstance(byte_offset, bool) or not isinstance(byte_offset, int) or byte_offset < 0:
        raise ValueError(f"Invalid WRAM byte offset: {byte_offset!r}")
    full = (0x7E0000 + base if base <= 0xFFFF else base) + byte_offset
    if full > 0xFFFFFF:
        raise ValueError(f"WRAM address out of 24-bit range: 0x{full:x}")
    return f"${(full >> 16) & 0xFF:02x}:{full & 0xFFFF:04x}"


@dataclass(frozen=True)
class KataribeGamePlugin:
    """Per-game lore, schema, text-extraction, and attribution plugin.

    ``event_flag_wram_base`` and ``room_flag_wram_base`` configure the base SNES
    address used to format ``flag.wram_addr`` in ``canon.sqlite`` (defaulting to
    ``$7E:0A00`` and ``$7E:0A80``). Either a 24-bit address (e.g. ``0x7F0000``)
    or a 16-bit offset in bank ``$7E`` (e.g. ``0x0A00``) is accepted.
    """

    game_id: str
    display_name: str
    namespace_prefixes: tuple[str, ...]
    default_namespace: str
    schemas_dir: Path
    kb_dir: Path | None = None
    attributer: Callable[..., Any] | None = None
    text_extractor: Callable[..., list[dict[str, Any]]] | None = None
    rom_matcher: Callable[[bytes], bool] | None = None
    event_flag_wram_base: int = DEFAULT_EVENT_FLAG_WRAM_BASE
    room_flag_wram_base: int = DEFAULT_ROOM_FLAG_WRAM_BASE

    def matches_namespace(self, namespace: str | None) -> bool:
        if not namespace:
            return False
        ns = namespace.strip().lower()
        return any(ns.startswith(prefix.lower()) for prefix in self.namespace_prefixes)

    def matches_rom(self, rom_bytes: bytes) -> bool:
        if self.rom_matcher is None:
            return False
        return bool(self.rom_matcher(rom_bytes))

    def to_dict(self) -> dict[str, Any]:
        return {
            "game_id": self.game_id,
            "display_name": self.display_name,
            "namespace_prefixes": list(self.namespace_prefixes),
            "default_namespace": self.default_namespace,
            "schemas_dir": str(self.schemas_dir),
            "kb_dir": str(self.kb_dir) if self.kb_dir is not None else None,
            "has_attributer": self.attributer is not None,
            "has_text_extractor": self.text_extractor is not None,
        }


def make_generic_fallback_plugin(kataribe_root: Path) -> KataribeGamePlugin:
    """Generic default plugin for any SNES game exporting standard Kintsugi text/*.json."""
    return KataribeGamePlugin(
        game_id="generic",
        display_name="Generic Kintsugi Game",
        namespace_prefixes=(),
        default_namespace="generic-1.0",
        schemas_dir=kataribe_root / "schemas",
        kb_dir=None,
        attributer=None,
        text_extractor=None,
        rom_matcher=None,
    )


def _load_plugin_module(plugin_py: Path, kataribe_root: Path) -> KataribeGamePlugin | None:
    module_name = f"kataribe_game_plugin_{plugin_py.parent.name}"
    spec = importlib.util.spec_from_file_location(module_name, plugin_py)
    if spec is None or spec.loader is None:
        return None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    factory = getattr(mod, "create_plugin", None)
    if not callable(factory):
        return None
    plugin = factory(kataribe_root)
    if not isinstance(plugin, KataribeGamePlugin):
        raise TypeError(
            f"{plugin_py} create_plugin() must return KataribeGamePlugin, got {type(plugin)!r}"
        )
    return plugin


class KataribePluginRegistry:
    """Discovers built-in ``kataribe/games/<slug>/plugin.py`` and external plugin dirs."""

    def __init__(
        self,
        plugins: dict[str, KataribeGamePlugin],
        kataribe_root: Path,
    ) -> None:
        self._plugins = dict(plugins)
        self._kataribe_root = kataribe_root

    @classmethod
    def discover(
        cls,
        *,
        kataribe_root: Path | None = None,
        plugin_dir: Path | None = None,
    ) -> "KataribePluginRegistry":
        root = (kataribe_root or Path(__file__).resolve().parents[2]).resolve()
        discovered: dict[str, KataribeGamePlugin] = {}

        search_dirs: list[Path] = [root / "games"]
        if plugin_dir is not None:
            search_dirs.append(Path(plugin_dir).expanduser().resolve())

        for base in search_dirs:
            if not base.is_dir():
                continue
            for child in sorted(base.iterdir(), key=lambda p: p.name):
                plugin_py = child / "plugin.py"
                if child.is_dir() and plugin_py.is_file():
                    plugin = _load_plugin_module(plugin_py, root)
                    if plugin is not None:
                        discovered[plugin.game_id] = plugin

        return cls(discovered, root)

    def list_plugins(self) -> list[KataribeGamePlugin]:
        return [self._plugins[k] for k in sorted(self._plugins)]

    def get(self, game_id: str) -> KataribeGamePlugin | None:
        return self._plugins.get(game_id)

    def resolve(
        self,
        *,
        game_id: str | None = None,
        manifest_namespace: str | None = None,
        rom_bytes: bytes | None = None,
    ) -> KataribeGamePlugin:
        if game_id:
            if game_id == "generic":
                return make_generic_fallback_plugin(self._kataribe_root)
            found = self._plugins.get(game_id)
            if found is None:
                avail = sorted(self._plugins)
                raise ValueError(
                    f"Unknown Kataribe game plugin '{game_id}' (available: {avail})"
                )
            return found

        if manifest_namespace:
            for plugin in self.list_plugins():
                if plugin.matches_namespace(manifest_namespace):
                    return plugin

        if rom_bytes is not None:
            for plugin in self.list_plugins():
                if plugin.matches_rom(rom_bytes):
                    return plugin

        return make_generic_fallback_plugin(self._kataribe_root)
