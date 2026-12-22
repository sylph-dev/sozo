"""SQLite runtime capability probes and canon database entry points."""

from __future__ import annotations

import sqlite3
from dataclasses import dataclass
from pathlib import Path
from typing import Any


@dataclass(frozen=True)
class SqliteCapabilities:
    version: str
    has_fts5: bool
    has_json: bool


def probe_sqlite() -> SqliteCapabilities:
    """Verify the host Python sqlite3 build exposes FTS5 and JSON functions."""
    con = sqlite3.connect(":memory:")
    try:
        try:
            con.execute("CREATE VIRTUAL TABLE _probe USING fts5(x)")
            has_fts5 = True
        except sqlite3.OperationalError:
            has_fts5 = False
        try:
            row = con.execute("SELECT json_extract('{\"k\":1}', '$.k')").fetchone()
            has_json = row == (1,)
        except sqlite3.OperationalError:
            has_json = False
        return SqliteCapabilities(
            version=sqlite3.sqlite_version,
            has_fts5=has_fts5,
            has_json=has_json,
        )
    finally:
        con.close()


def open_readonly(db_path: Path) -> sqlite3.Connection:
    """Open an existing canon SQLite database in strict read-only URI mode."""
    resolved = db_path.expanduser().resolve()
    if not resolved.is_file():
        raise FileNotFoundError(f"Canon DB not found: {resolved}")
    uri = f"{resolved.as_uri()}?mode=ro"
    con = sqlite3.connect(uri, uri=True)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA query_only = ON")
    con.execute("PRAGMA foreign_keys = ON")
    return con


def build_canon_db(
    lifted_dir: Path,
    out_path: Path,
    *,
    schemas_dir: Path | None = None,
    kb_dir: Path | None = None,
    include_attribution: bool = True,
    game_id: str | None = None,
    plugin_dir: Path | None = None,
) -> Any:
    """Build a deterministic local SQLite (+ FTS5) canon database."""
    from . import db_builder

    return db_builder.build_canon_db(
        lifted_dir,
        out_path,
        schemas_dir=schemas_dir,
        kb_dir=kb_dir,
        include_attribution=include_attribution,
        game_id=game_id,
        plugin_dir=plugin_dir,
    )
