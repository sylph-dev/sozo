"""Lore pipeline facade backing both CLI commands and stdio MCP tools."""

from __future__ import annotations

from contextlib import closing
from pathlib import Path
from typing import Any

from .db import open_readonly
from .models import CheckResult
from .paths import KataribePaths, resolve_paths


class KataribePipeline:
    """Facade backing Kataribe's lore-only CLI commands and MCP tools."""

    def __init__(
        self,
        *,
        db_path: Path | None = None,
        paths: KataribePaths | None = None,
    ) -> None:
        self.db_path = db_path
        self.paths = paths or resolve_paths()

    def _require_db(self, tool_name: str) -> Path:
        if self.db_path is None:
            raise ValueError(
                f"{tool_name} requires a local canon DB (pass --db <canon.sqlite> or set db_path)."
            )
        return self.db_path

    def lore_query(self, params: dict[str, Any]) -> dict[str, Any]:
        q = params.get("q")
        if not isinstance(q, str):
            raise ValueError("lore.query requires string parameter 'q'.")
        db = self._require_db("lore.query")
        from . import lore_query as lq

        with closing(open_readonly(db)) as con:
            return lq.query_lore(
                con,
                q=q,
                beat_id=params.get("beat_id"),
                entity_id=params.get("entity_id"),
                map_id=params.get("map_id"),
                kinds=params.get("kinds"),
                limit=int(params.get("limit", 20)),
            )

    def lore_timeline(self, params: dict[str, Any]) -> dict[str, Any]:
        db = self._require_db("lore.timeline")
        from . import lore_query as lq

        with closing(open_readonly(db)) as con:
            return lq.get_timeline(
                con,
                entity_id=params.get("entity_id"),
                from_beat=params.get("from_beat"),
                to_beat=params.get("to_beat"),
                include_knowledge=bool(params.get("include_knowledge", False)),
            )

    def lore_check(self, params: dict[str, Any]) -> CheckResult:
        draft_markup = params.get("draft_markup")
        beat_id = params.get("beat_id")
        if not isinstance(draft_markup, str):
            raise ValueError("lore.check requires string parameter 'draft_markup'.")
        if not isinstance(beat_id, str) or not beat_id:
            raise ValueError("lore.check requires non-empty string parameter 'beat_id'.")
        db = self._require_db("lore.check")
        from . import lore_check as lc

        with closing(open_readonly(db)) as con:
            return lc.check_lore(
                con,
                draft_markup=draft_markup,
                beat_id=beat_id,
                target_line_id=params.get("target_line_id"),
                speaker_id=params.get("speaker_id"),
                listener_ids=params.get("listener_ids") or (),
                flags_set=params.get("flags_set") or (),
                layer=str(params.get("layer", "surface_us")),
                mode=str(params.get("mode", "deterministic")),
                judge_response=params.get("judge_response"),
            )
