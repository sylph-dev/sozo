"""Thin read-only subprocess wrapper around the Kintsugi CLI."""

from __future__ import annotations

import subprocess
from dataclasses import dataclass
from pathlib import Path
from typing import Sequence


@dataclass(frozen=True)
class CommandResult:
    returncode: int
    stdout: str
    stderr: str
    argv: tuple[str, ...]

    def parse_kv(self) -> dict[str, str]:
        """Parse Kintsugi's ``key: value`` stdout lines into a dictionary."""
        out: dict[str, str] = {}
        for line in self.stdout.splitlines():
            if ": " in line:
                key, value = line.split(": ", 1)
                out[key.strip()] = value.strip()
        return out


class KintsugiCli:
    """Invokes a built ``kintsugi`` executable without shell interpolation."""

    def __init__(self, binary: Path, *, timeout_seconds: int = 300) -> None:
        self.binary = binary
        self.timeout_seconds = timeout_seconds

    def is_available(self) -> bool:
        return self.binary.is_file()

    def run(self, args: Sequence[str]) -> CommandResult:
        if not self.is_available():
            raise FileNotFoundError(
                f"Kintsugi CLI not found at {self.binary}. "
                "Build it with `./gradlew --offline installDist` in ../kintsugi "
                "or set KATARIBE_KINTSUGI_BIN."
            )
        argv = (str(self.binary), *args)
        proc = subprocess.run(
            argv,
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=self.timeout_seconds,
            check=False,
        )
        return CommandResult(
            returncode=proc.returncode,
            stdout=proc.stdout,
            stderr=proc.stderr,
            argv=argv,
        )

    def version(self) -> CommandResult:
        return self.run(["version"])

    def info(self, rom_path: Path) -> CommandResult:
        return self.run(["info", str(rom_path)])

    def lift(self, rom_path: Path, out_dir: Path, *, force: bool = False) -> CommandResult:
        args = ["lift", str(rom_path), "-o", str(out_dir)]
        if force:
            args.append("--force")
        return self.run(args)

    def text_export(self, source: Path, out_tsv: Path) -> CommandResult:
        return self.run(["text", "export", str(source), "-o", str(out_tsv)])
