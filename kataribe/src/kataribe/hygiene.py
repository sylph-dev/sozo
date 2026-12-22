"""Repository hygiene, clean-room, and zero-copyright-content scanner."""

from __future__ import annotations

import re
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

IGNORED_DIRS = frozenset(
    {
        ".git",
        ".gradle",
        ".idea",
        ".vscode",
        ".venv",
        "venv",
        "__pycache__",
        ".pytest_cache",
        ".mypy_cache",
        ".ruff_cache",
        ".kintsugi",
        ".kataribe",
        "build",
        "dist",
        "out",
        "data",
        "lifted",
        "mods_out",
        "verify_out",
        "screenshots",
        "bundle",
        "bundles",
        "tmp",
        "golden",
        "private-testdata",
    }
)

BANNED_EXTENSIONS = frozenset(
    {
        "db",
        "db-wal",
        "db-shm",
        "db-journal",
        "sqlite",
        "sqlite3",
        "sqlite-wal",
        "sqlite-shm",
        "sqlite-journal",
        "sqlite3-wal",
        "sqlite3-shm",
        "sqlite3-journal",
        "sfc",
        "smc",
        "swc",
        "fig",
        "srm",
        "state",
        "gstate",
        "spc",
        "brr",
        "chr",
        "chr8",
        "pal",
        "ipl",
        "kgb",
        "bin",
        "rom",
        "kasm",
        "tsv",
        "bps",
        "zip",
        "npy",
        "npz",
        "faiss",
        "hnsw",
    }
)

# Optional external-tool or plugin-specific banned identifier rules (empty in core).
BANNED_TERM_RULES: tuple[tuple[str, re.Pattern[str]], ...] = ()

# Generic absolute local-path hygiene rules (constructed without embedding literal paths).
INTERNAL_PATH_RULES: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("local-home-unix", re.compile(r"/" + "home" + r"/[A-Za-z0-9_.-]+")),
    ("local-home-macos", re.compile(r"/" + "Users" + r"/[A-Za-z0-9_.-]+")),
    ("local-home-win", re.compile(r"[A-Za-z]:\\" + "Users" + r"\\[A-Za-z0-9_.-]+")),
)

LARGE_BLOB_RE = re.compile(r'"[A-Za-z0-9+/=]{2048,}"')
LONG_NUMBER_RUN_RE = re.compile(
    r"(?:0x[0-9a-fA-F]{1,8}|-?\d{1,5})\s*(?:,\s*(?:0x[0-9a-fA-F]{1,8}|-?\d{1,5})\s*){512,}"
)
WHITESPACE_RE = re.compile(r"\s+")

ROM_WINDOW_BYTES = 64
ROM_INDEX_STRIDE = 8
MIN_DIALOGUE_LINE_CHARS = 48


@dataclass(frozen=True)
class HygieneReport:
    files_checked: int
    rom_slice_checked: bool
    dialogue_lines_indexed: int
    violations: tuple[str, ...]

    @property
    def ok(self) -> bool:
        return not self.violations


def _is_trivial_window(buf: bytes) -> bool:
    counts = Counter(buf)
    top2 = sum(v for _, v in counts.most_common(2))
    return top2 >= 56


def _load_rom_windows(rom_path: Path) -> set[bytes]:
    raw = rom_path.read_bytes()
    if len(raw) >= 0x8000 + 512 and len(raw) % 1024 == 512:
        raw = raw[512:]
    windows: set[bytes] = set()
    limit = len(raw) - ROM_WINDOW_BYTES + 1
    for pos in range(0, max(0, limit), ROM_INDEX_STRIDE):
        win = raw[pos : pos + ROM_WINDOW_BYTES]
        if not _is_trivial_window(win):
            windows.add(win)
    return windows


def _find_rom_match(data: bytes, windows: set[bytes]) -> int:
    if len(data) < ROM_WINDOW_BYTES or not windows:
        return -1
    limit = len(data) - ROM_WINDOW_BYTES + 1
    for pos in range(limit):
        win = data[pos : pos + ROM_WINDOW_BYTES]
        if win in windows:
            return pos
    return -1


def _normalize_text(text: str) -> str:
    return WHITESPACE_RE.sub(" ", text).strip().lower()


def _load_dialogue_snippets(tsv_path: Path) -> tuple[str, ...]:
    snippets: set[str] = set()
    lines = tsv_path.read_text(encoding="utf-8", errors="replace").splitlines()
    if not lines:
        return ()
    header = lines[0].split("\t")
    try:
        preview_idx = header.index("preview")
    except ValueError:
        preview_idx = len(header) - 1
    for row in lines[1:]:
        cols = row.split("\t")
        if preview_idx >= len(cols):
            continue
        norm = _normalize_text(cols[preview_idx].replace("\\n", " ").replace("\\t", " "))
        if len(norm) < MIN_DIALOGUE_LINE_CHARS:
            continue
        if len({ch for ch in norm if ch.isalpha()}) < 6:
            continue
        snippets.add(norm)
    return tuple(sorted(snippets))


def _iter_repo_files(root: Path, include_ignored: bool = False) -> Iterable[Path]:
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        rel_parts = path.relative_to(root).parts
        if not include_ignored and any(
            part in IGNORED_DIRS or part.startswith(".kintsugi-lift-") or part.endswith(".egg-info")
            for part in rel_parts[:-1]
        ):
            continue
        name = path.name
        if not include_ignored and (
            name.endswith((".pyc", ".pyo", ".pyd", ".log", "~", ".un~"))
            or name == ".DS_Store"
            or (name.startswith("._"))
            or (name.startswith(".") and ".sw" in name)
        ):
            continue
        yield path


def _extension_of(path: Path) -> str:
    return path.suffix[1:].lower() if path.suffix else ""


def scan_tree(
    root: Path,
    *,
    rom_path: Path | None = None,
    lifted_tsv: Path | None = None,
    extra_files: Iterable[Path] = (),
    include_ignored: bool = False,
) -> HygieneReport:
    """Scan ``root`` (plus optional ``extra_files``) for hygiene and copyright violations."""
    resolved_root = root.resolve()
    resolved_rom = rom_path.expanduser().resolve() if rom_path else None
    rom_windows = _load_rom_windows(resolved_rom) if resolved_rom and resolved_rom.is_file() else set()
    snippets = _load_dialogue_snippets(lifted_tsv) if lifted_tsv and lifted_tsv.is_file() else ()

    targets: list[tuple[Path, str]] = []
    seen: set[Path] = set()
    for path in _iter_repo_files(resolved_root, include_ignored=include_ignored):
        rp = path.resolve()
        if rp not in seen:
            seen.add(rp)
            targets.append((rp, path.relative_to(resolved_root).as_posix()))
    for extra in extra_files:
        rp = extra.expanduser().resolve()
        if rp.is_file() and rp not in seen:
            seen.add(rp)
            targets.append((rp, str(rp)))

    violations: list[str] = []
    for path, label in targets:
        if resolved_rom and path == resolved_rom:
            continue
        ext = _extension_of(path)
        if ext in BANNED_EXTENSIONS:
            violations.append(f"{label}: banned extension '.{ext}'")
            continue

        raw = path.read_bytes()
        if rom_windows:
            hit = _find_rom_match(raw, rom_windows)
            if hit >= 0:
                violations.append(f"{label}: matched 64-byte ROM slice at byte offset {hit}")

        if ext in {"png", "jpg", "jpeg", "gif", "webp", "ico", "pdf", "woff", "woff2"}:
            continue

        text = raw.decode("utf-8", errors="replace")
        for line_no, line in enumerate(text.splitlines(), start=1):
            for rule_name, pattern in BANNED_TERM_RULES:
                if pattern.search(line):
                    violations.append(f"{label}:{line_no}: disallowed identifier ({rule_name})")
            for rule_name, pattern in INTERNAL_PATH_RULES:
                if pattern.search(line):
                    violations.append(f"{label}:{line_no}: internal/host reference ({rule_name})")

        if ext in {"py", "json", "sql"}:
            if LARGE_BLOB_RE.search(text):
                violations.append(f"{label}: large encoded blob literal (>= 2048 chars)")
            if ext == "py" and LONG_NUMBER_RUN_RE.search(text):
                violations.append(f"{label}: large numeric array literal (> 512 entries)")

        if snippets and len(text) >= MIN_DIALOGUE_LINE_CHARS:
            norm_file = _normalize_text(text)
            for snippet in snippets:
                if snippet in norm_file:
                    violations.append(
                        f"{label}: verbatim lifted dialogue match ({len(snippet)} chars)"
                    )
                    break

    return HygieneReport(
        files_checked=len(targets),
        rom_slice_checked=bool(rom_windows),
        dialogue_lines_indexed=len(snippets),
        violations=tuple(violations),
    )
