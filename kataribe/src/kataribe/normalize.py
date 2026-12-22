"""Stage-0 normalization for Kintsugi lossless text markup and previews."""

from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass

_TAG_RE = re.compile(r"\{([^{}]*)\}")
_WHITESPACE_RE = re.compile(r"\s+")


@dataclass(frozen=True)
class NormalizedText:
    """Normalized plain text plus extracted semantic markup metadata."""

    plain_text: str
    color_tags: tuple[int, ...]
    voice_tags: tuple[int, ...]
    has_jump_or_call: bool
    is_empty: bool


def fold_diacritics(text: str) -> str:
    """Return ``text`` with combining diacritical marks stripped via NFKD."""
    decomposed = unicodedata.normalize("NFKD", text)
    return "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")


def _scan_tags(
    text: str,
    colors: set[int],
    voices: set[int],
) -> tuple[bool, bool]:
    has_jump_or_call = False
    has_table = False
    if "{" not in text:
        return has_jump_or_call, has_table
    for match in _TAG_RE.finditer(text):
        body = match.group(1)
        if ":" in body:
            raw_name, raw_arg = body.split(":", 1)
            name = raw_name.strip()
            arg = raw_arg.strip()
        else:
            name = body.strip()
            arg = ""
        if name == "color" and arg:
            try:
                colors.add(int(arg, 0))
            except ValueError:
                pass
        elif name == "voice" and arg:
            try:
                voices.add(int(arg, 0))
            except ValueError:
                pass
        elif name in ("jump", "call"):
            has_jump_or_call = True
        elif name in ("tbl", "mtbl"):
            has_table = True
    return has_jump_or_call, has_table


def has_inline_table(markup: str) -> bool:
    """Return True if ``markup`` contains a ``{tbl:...}`` or ``{mtbl:...}`` tag."""
    if "{" not in markup:
        return False
    for match in _TAG_RE.finditer(markup):
        body = match.group(1)
        name = body.split(":", 1)[0].strip()
        if name in ("tbl", "mtbl"):
            return True
    return False


def normalize_line(markup: str, preview: str) -> NormalizedText:
    """Normalize a Kintsugi string into plain text and extracted tag metadata.

    Extracts ``{color:N}``, ``{voice:N}``, and ``{jump:...}``/``{call:...}`` tags
    from ``markup`` (and ``preview`` if any tags appear there). Plain text is
    derived from dictionary-expanded ``preview`` when non-empty, falling back to
    ``markup`` (for draft markup without a precomputed preview): all ``{...}``
    tags are replaced with spaces, Unicode NFC is applied, and runs of
    whitespace are collapsed to a single space so multi-word aliases match across
    line wraps.
    """
    colors: set[int] = set()
    voices: set[int] = set()
    jc_m, _ = _scan_tags(markup, colors, voices)
    jc_p, _ = _scan_tags(preview, colors, voices)

    source = preview if preview != "" else markup
    stripped = _TAG_RE.sub(" ", source)
    nfc = unicodedata.normalize("NFC", stripped)
    plain_text = _WHITESPACE_RE.sub(" ", nfc).strip()

    return NormalizedText(
        plain_text=plain_text,
        color_tags=tuple(sorted(colors)),
        voice_tags=tuple(sorted(voices)),
        has_jump_or_call=jc_m or jc_p,
        is_empty=plain_text == "",
    )
