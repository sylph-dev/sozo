"""Shared immutable data structures for Kataribe lore contracts."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Any

VALID_ENGINES = frozenset({"dialogue", "menu", "credits", "sprite"})
VALID_LAYERS = frozenset({"surface_us", "canon_jp", "both"})
VALID_CITATION_PREFIXES = frozenset(
    {"line:", "fact:", "beat:", "knowledge:", "rule:", "src:", "flag:", "entity:"}
)


@dataclass(frozen=True)
class LoreObjection:
    severity: str  # "error" | "warn"
    rule: str
    message: str
    citations: tuple[str, ...] = ()


@dataclass(frozen=True)
class CheckResult:
    ok: bool
    blocking_count: int
    objections: tuple[LoreObjection, ...] = ()
    judge_prompt: dict[str, Any] | None = None

    @property
    def verdict(self) -> str:
        if self.blocking_count > 0:
            return "block"
        if any(o.severity == "warn" for o in self.objections):
            return "warn"
        return "pass"

    def to_dict(self) -> dict[str, Any]:
        data = asdict(self)
        data["verdict"] = self.verdict
        return data
