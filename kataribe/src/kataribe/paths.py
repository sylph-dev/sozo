"""Read-only path discovery for Kataribe and sibling Sozo tooling."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class KataribePaths:
    """Resolved filesystem locations (none are required to exist at construction)."""

    kataribe_root: Path
    sozo_root: Path
    schemas_dir: Path
    kb_dir: Path
    kintsugi_bin: Path
    default_rom: Path

    def as_dict(self) -> dict[str, str]:
        return {
            "kataribe_root": str(self.kataribe_root),
            "sozo_root": str(self.sozo_root),
            "schemas_dir": str(self.schemas_dir),
            "kb_dir": str(self.kb_dir),
            "kintsugi_bin": str(self.kintsugi_bin),
            "default_rom": str(self.default_rom),
        }


def resolve_paths(kataribe_root: Path | None = None) -> KataribePaths:
    """Resolve Kataribe paths relative to the package root, honoring env overrides."""
    root = (kataribe_root or Path(__file__).resolve().parents[2]).resolve()
    sozo_root = root.parent

    def env_path(var: str, default: Path) -> Path:
        raw = os.environ.get(var, "").strip()
        return Path(raw).expanduser().resolve() if raw else default

    def default_rom() -> Path:
        raw = os.environ.get("KINTSUGI_ROM_PATH", "").strip()
        if raw:
            return Path(raw).expanduser().resolve()
        return sozo_root / "roms" / "game.sfc"

    return KataribePaths(
        kataribe_root=root,
        sozo_root=sozo_root,
        schemas_dir=env_path("KATARIBE_SCHEMAS_DIR", root / "schemas"),
        kb_dir=env_path("KATARIBE_KB_DIR", sozo_root / "kb"),
        kintsugi_bin=env_path(
            "KATARIBE_KINTSUGI_BIN",
            sozo_root / "kintsugi" / "build" / "install" / "kintsugi" / "bin" / "kintsugi",
        ),
        default_rom=default_rom(),
    )
