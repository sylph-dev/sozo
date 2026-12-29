#!/usr/bin/env python3
"""Validate, summarize, initialize, and render Sozo lifting status manifests.

Implements the ``sozo-lift-status/1`` schema defined in
``docs/LIFTING_MILESTONES.md``. Uses Python 3 stdlib only.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Any

SCHEMA_VERSION = "sozo-lift-status/1"
SUMMARY_SCHEMA_VERSION = "sozo-lift-summary/1"
PARITY_REPORT_SCHEMA = "sozo-parity-report/1"

README_START_MARKER = "<!-- sozo:lift-status:start -->"
README_END_MARKER = "<!-- sozo:lift-status:end -->"

LEVEL_ORDER: tuple[str, ...] = (
    "none",
    "L0",
    "L1",
    "L2a",
    "L2b",
    "L3a",
    "L3b",
    "L4",
    "L5",
    "L6",
)
LEVEL_RANK: dict[str, int] = {lvl: idx for idx, lvl in enumerate(LEVEL_ORDER)}

STATUS_ORDER: tuple[str, ...] = (
    "opaque",
    "decoded",
    "editable",
    "relocatable",
    "verified",
    "n/a",
)
STATUS_RANK: dict[str, int] = {
    "opaque": 0,
    "decoded": 1,
    "editable": 2,
    "relocatable": 3,
    "verified": 4,
}
ALLOWED_STATUSES = frozenset(STATUS_ORDER)

ALLOWED_OWNERS = frozenset(
    {
        "rom_data",
        "script_vm",
        "native_65c816",
        "mixed",
        "hybrid",
        "n/a",
    }
)

SUBSYSTEM_KEYS: tuple[str, ...] = (
    "tables",
    "text",
    "lore",
    "maps",
    "collision",
    "descriptors",
    "tiles",
    "sprites",
    "audio",
    "dialogue_vm",
    "cutscenes",
    "actor_ai",
    "physics",
    "combat",
    "menus",
    "engine_code",
    "runtime_bundle",
    "runtime_core",
)
SUBSYSTEM_KEY_SET = frozenset(SUBSYSTEM_KEYS)

DEFAULT_SUBSYSTEM_OWNERS: dict[str, str] = {
    "tables": "rom_data",
    "text": "rom_data",
    "lore": "rom_data",
    "maps": "rom_data",
    "collision": "rom_data",
    "descriptors": "rom_data",
    "tiles": "rom_data",
    "sprites": "rom_data",
    "audio": "rom_data",
    "dialogue_vm": "script_vm",
    "cutscenes": "mixed",
    "actor_ai": "native_65c816",
    "physics": "native_65c816",
    "combat": "native_65c816",
    "menus": "native_65c816",
    "engine_code": "native_65c816",
    "runtime_bundle": "rom_data",
    "runtime_core": "hybrid",
}

L1_SUBSYSTEMS: tuple[str, ...] = ("tables", "text")
L2_SUBSYSTEMS: tuple[str, ...] = (
    "maps",
    "collision",
    "descriptors",
    "tiles",
    "sprites",
    "audio",
)
L4_RELOC_SUBSYSTEMS: tuple[str, ...] = L1_SUBSYSTEMS + L2_SUBSYSTEMS + ("dialogue_vm",)
L5_ENGINE_SUBSYSTEMS: tuple[str, ...] = (
    "descriptors",
    "collision",
    "cutscenes",
    "actor_ai",
    "physics",
    "combat",
    "menus",
    "engine_code",
)

ALLOWED_TOP_KEYS = frozenset(
    {
        "schema",
        "slug",
        "name",
        "claimed_level",
        "target_level",
        "updated",
        "rom_profile",
        "vm_ownership",
        "evidence",
        "subsystems",
    }
)
ALLOWED_ROM_PROFILE_KEYS = frozenset({"mapper", "revisions", "rom_size_bytes"})
ALLOWED_VM_OWNERSHIP_KEYS = frozenset({"owns", "does_not_own", "notes", "hook_catalog"})
ALLOWED_EVIDENCE_KEYS = frozenset(
    {"roundtrip", "shuffle_lockstep", "engine_probes", "parity_reports", "kb_audit", "notes"}
)
ALLOWED_SUBSYSTEM_KEYS = frozenset({"status", "owner", "notes", "evidence"})

SLUG_RE = re.compile(r"^[a-z][a-z0-9_-]{1,47}$")
DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _is_safe_relative_path(raw: str) -> bool:
    if not raw or not raw.strip() or raw != raw.strip():
        return False
    if raw.startswith(("/", "\\", "~")):
        return False
    if PureWindowsPath(raw).is_absolute():
        return False
    # Reject drive prefixes such as "C:foo" as well as backslashes for cross-platform paths.
    if "\\" in raw or re.match(r"^[A-Za-z]:", raw):
        return False
    posix = PurePosixPath(raw)
    if posix.is_absolute():
        return False
    if any(part == ".." for part in posix.parts):
        return False
    return True


def make_initial_manifest(
    slug: str,
    name: str,
    *,
    mapper: str = "LoROM",
    rom_size_bytes: int = 0,
    revisions: list[str] | None = None,
    target_level: str = "L6",
    updated: str = "",
) -> dict[str, Any]:
    """Return a clean, deterministic starter ``sozo-lift-status/1`` manifest."""
    if not SLUG_RE.match(slug):
        raise ValueError(
            f"Invalid slug {slug!r}: must match {SLUG_RE.pattern}"
        )
    if not name.strip():
        raise ValueError("Display name must not be blank")
    if target_level not in LEVEL_RANK:
        raise ValueError(f"Invalid target level {target_level!r}")
    if not _is_strict_int(rom_size_bytes) or rom_size_bytes < 0:
        raise ValueError("rom_size_bytes must be a non-negative integer")
    rev_list = list(revisions) if revisions is not None else []
    return {
        "schema": SCHEMA_VERSION,
        "slug": slug,
        "name": name.strip(),
        "claimed_level": "none",
        "target_level": target_level,
        "updated": updated,
        "rom_profile": {
            "mapper": mapper,
            "revisions": rev_list,
            "rom_size_bytes": rom_size_bytes,
        },
        "vm_ownership": {
            "owns": [],
            "does_not_own": [],
            "notes": "",
        },
        "evidence": {
            "roundtrip": [],
            "shuffle_lockstep": [],
            "engine_probes": [],
            "parity_reports": [],
            "kb_audit": None,
            "notes": "",
        },
        "subsystems": {
            key: {
                "status": "opaque",
                "owner": DEFAULT_SUBSYSTEM_OWNERS[key],
                "notes": "",
            }
            for key in SUBSYSTEM_KEYS
        },
    }


def _check_str_list(value: Any, field_name: str, errors: list[str]) -> list[str]:
    if not isinstance(value, list):
        errors.append(f"{field_name} must be a list of strings")
        return []
    out: list[str] = []
    for idx, item in enumerate(value):
        if not isinstance(item, str) or not item.strip():
            errors.append(f"{field_name}[{idx}] must be a non-empty string")
        else:
            out.append(item)
    return out


def _check_rel_path_list(
    value: Any,
    field_name: str,
    errors: list[str],
    collected: list[tuple[str, str]],
) -> list[str]:
    items = _check_str_list(value, field_name, errors)
    valid: list[str] = []
    for idx, item in enumerate(items):
        if not _is_safe_relative_path(item):
            errors.append(
                f"{field_name}[{idx}] must be a safe POSIX relative path (got {item!r})"
            )
        else:
            valid.append(item)
            collected.append((f"{field_name}[{idx}]", item))
    return valid


def _check_schema(data: Any) -> tuple[list[str], list[tuple[str, str]], list[tuple[str, str]]]:
    """Validate structural schema.

    Returns ``(errors, evidence_paths, parity_report_paths)``.
    """
    errors: list[str] = []
    evidence_paths: list[tuple[str, str]] = []
    parity_paths: list[tuple[str, str]] = []

    if not isinstance(data, dict):
        return (["manifest root must be a JSON object"], [], [])

    unknown_top = sorted(set(data.keys()) - ALLOWED_TOP_KEYS)
    if unknown_top:
        errors.append(f"unknown top-level key(s): {', '.join(unknown_top)}")

    if data.get("schema") != SCHEMA_VERSION:
        errors.append(
            f"schema must be {SCHEMA_VERSION!r} (got {data.get('schema')!r})"
        )

    slug = data.get("slug")
    if not isinstance(slug, str) or not SLUG_RE.match(slug):
        errors.append(f"slug must match {SLUG_RE.pattern} (got {slug!r})")

    name = data.get("name")
    if not isinstance(name, str) or not name.strip():
        errors.append("name must be a non-empty string")

    claimed = data.get("claimed_level")
    if not isinstance(claimed, str) or claimed not in LEVEL_RANK:
        errors.append(
            f"claimed_level must be one of {', '.join(LEVEL_ORDER)} (got {claimed!r})"
        )

    if "target_level" in data:
        target = data["target_level"]
        if not isinstance(target, str) or target not in LEVEL_RANK:
            errors.append(
                f"target_level must be one of {', '.join(LEVEL_ORDER)} (got {target!r})"
            )

    if "updated" in data:
        updated = data["updated"]
        if not isinstance(updated, str) or (updated and not DATE_RE.match(updated)):
            errors.append("updated must be empty or YYYY-MM-DD")

    if "rom_profile" in data:
        rp = data["rom_profile"]
        if not isinstance(rp, dict):
            errors.append("rom_profile must be an object")
        else:
            unknown_rp = sorted(set(rp.keys()) - ALLOWED_ROM_PROFILE_KEYS)
            if unknown_rp:
                errors.append(f"rom_profile has unknown key(s): {', '.join(unknown_rp)}")
            if "mapper" in rp and not isinstance(rp["mapper"], str):
                errors.append("rom_profile.mapper must be a string")
            if "revisions" in rp:
                _check_str_list(rp["revisions"], "rom_profile.revisions", errors)
            if "rom_size_bytes" in rp:
                rsb = rp["rom_size_bytes"]
                if not _is_strict_int(rsb) or rsb < 0:
                    errors.append("rom_profile.rom_size_bytes must be a non-negative integer")

    if "vm_ownership" in data:
        vo = data["vm_ownership"]
        if not isinstance(vo, dict):
            errors.append("vm_ownership must be an object")
        else:
            unknown_vo = sorted(set(vo.keys()) - ALLOWED_VM_OWNERSHIP_KEYS)
            if unknown_vo:
                errors.append(f"vm_ownership has unknown key(s): {', '.join(unknown_vo)}")
            if "owns" in vo:
                _check_str_list(vo["owns"], "vm_ownership.owns", errors)
            if "does_not_own" in vo:
                _check_str_list(vo["does_not_own"], "vm_ownership.does_not_own", errors)
            if "notes" in vo and not isinstance(vo["notes"], str):
                errors.append("vm_ownership.notes must be a string")
            if "hook_catalog" in vo and vo["hook_catalog"] is not None:
                hc = vo["hook_catalog"]
                if not isinstance(hc, str) or not _is_safe_relative_path(hc):
                    errors.append(
                        f"vm_ownership.hook_catalog must be null or a safe relative path (got {hc!r})"
                    )
                else:
                    evidence_paths.append(("vm_ownership.hook_catalog", hc))

    if "evidence" in data:
        ev = data["evidence"]
        if not isinstance(ev, dict):
            errors.append("evidence must be an object")
        else:
            unknown_ev = sorted(set(ev.keys()) - ALLOWED_EVIDENCE_KEYS)
            if unknown_ev:
                errors.append(f"evidence has unknown key(s): {', '.join(unknown_ev)}")
            for list_key in ("roundtrip", "shuffle_lockstep", "engine_probes"):
                if list_key in ev:
                    _check_rel_path_list(ev[list_key], f"evidence.{list_key}", errors, evidence_paths)
            if "parity_reports" in ev:
                pr_items = _check_rel_path_list(
                    ev["parity_reports"], "evidence.parity_reports", errors, evidence_paths
                )
                for idx, item in enumerate(pr_items):
                    parity_paths.append((f"evidence.parity_reports[{idx}]", item))
            if "kb_audit" in ev and ev["kb_audit"] is not None:
                ka = ev["kb_audit"]
                if not isinstance(ka, str) or not _is_safe_relative_path(ka):
                    errors.append(
                        f"evidence.kb_audit must be null or a safe relative path (got {ka!r})"
                    )
                else:
                    evidence_paths.append(("evidence.kb_audit", ka))
            if "notes" in ev and not isinstance(ev["notes"], str):
                errors.append("evidence.notes must be a string")

    subs = data.get("subsystems")
    if not isinstance(subs, dict):
        errors.append("subsystems must be an object")
    else:
        missing = [k for k in SUBSYSTEM_KEYS if k not in subs]
        if missing:
            errors.append(f"subsystems missing required key(s): {', '.join(missing)}")
        extra = sorted(set(subs.keys()) - SUBSYSTEM_KEY_SET)
        if extra:
            errors.append(f"subsystems has unknown key(s): {', '.join(extra)}")
        for key in SUBSYSTEM_KEYS:
            if key not in subs:
                continue
            entry = subs[key]
            if not isinstance(entry, dict):
                errors.append(f"subsystems.{key} must be an object")
                continue
            unknown_sub = sorted(set(entry.keys()) - ALLOWED_SUBSYSTEM_KEYS)
            if unknown_sub:
                errors.append(
                    f"subsystems.{key} has unknown key(s): {', '.join(unknown_sub)}"
                )
            status = entry.get("status")
            owner = entry.get("owner")
            if not isinstance(status, str) or status not in ALLOWED_STATUSES:
                errors.append(
                    f"subsystems.{key}.status must be one of {', '.join(STATUS_ORDER)} (got {status!r})"
                )
            if not isinstance(owner, str) or owner not in ALLOWED_OWNERS:
                errors.append(
                    f"subsystems.{key}.owner must be one of {', '.join(sorted(ALLOWED_OWNERS))} (got {owner!r})"
                )
            if status in ALLOWED_STATUSES and status != "n/a" and owner == "n/a":
                errors.append(
                    f"subsystems.{key}.owner cannot be 'n/a' when status is {status!r}"
                )
            if "notes" in entry and not isinstance(entry["notes"], str):
                errors.append(f"subsystems.{key}.notes must be a string")
            if "evidence" in entry:
                _check_rel_path_list(
                    entry["evidence"], f"subsystems.{key}.evidence", errors, evidence_paths
                )

    return errors, evidence_paths, parity_paths


def _status_of(data: dict[str, Any], key: str) -> str:
    return str(data["subsystems"][key]["status"])


def _check_min_status(
    data: dict[str, Any],
    key: str,
    min_status: str,
    *,
    allow_na: bool = True,
) -> str | None:
    status = _status_of(data, key)
    if status == "n/a":
        if allow_na:
            return None
        return f"subsystem '{key}' is 'n/a' (requires >= '{min_status}')"
    if STATUS_RANK[status] < STATUS_RANK[min_status]:
        return f"subsystem '{key}' is '{status}' (requires >= '{min_status}')"
    return None


def evaluate_gates(data: dict[str, Any]) -> dict[str, list[str]]:
    """Return unmet gate messages for each level ``L0``..``L6``."""
    rp = data.get("rom_profile") or {}
    vo = data.get("vm_ownership") or {}
    ev = data.get("evidence") or {}

    unmet: dict[str, list[str]] = {lvl: [] for lvl in LEVEL_ORDER if lvl != "none"}

    # L0: Container / Identity
    if not str(rp.get("mapper", "")).strip():
        unmet["L0"].append("rom_profile.mapper must be set")
    if not rp.get("revisions"):
        unmet["L0"].append("rom_profile.revisions must list at least one revision")
    if not _is_strict_int(rp.get("rom_size_bytes", 0)) or rp.get("rom_size_bytes", 0) <= 0:
        unmet["L0"].append("rom_profile.rom_size_bytes must be > 0")
    if not ev.get("roundtrip"):
        unmet["L0"].append(
            "evidence.roundtrip must reference byte-exact pack(lift(rom)) == rom proof"
        )

    # L1: Tables, Text & Lore (lore is optional)
    for key in L1_SUBSYSTEMS:
        msg = _check_min_status(data, key, "decoded", allow_na=True)
        if msg:
            unmet["L1"].append(msg)
    if all(_status_of(data, k) == "n/a" for k in L1_SUBSYSTEMS):
        unmet["L1"].append("at least one of tables, text must not be 'n/a'")

    # L2a: Assets & World (Decoded / Viewable)
    for key in L2_SUBSYSTEMS:
        msg = _check_min_status(data, key, "decoded", allow_na=True)
        if msg:
            unmet["L2a"].append(msg)
    if all(_status_of(data, k) == "n/a" for k in L2_SUBSYSTEMS):
        unmet["L2a"].append(
            f"at least one of {', '.join(L2_SUBSYSTEMS)} must not be 'n/a'"
        )

    # L2b: Assets & World (Editable / Repackable)
    for key in L2_SUBSYSTEMS:
        msg = _check_min_status(data, key, "editable", allow_na=True)
        if msg:
            unmet["L2b"].append(msg)

    # L3a: Script VM (Syntactic)
    msg = _check_min_status(data, "dialogue_vm", "editable", allow_na=True)
    if msg:
        unmet["L3a"].append(msg)

    # L3b: Script VM (Semantic)
    vm_status = _status_of(data, "dialogue_vm")
    owns = vo.get("owns") or []
    does_not_own = vo.get("does_not_own") or []
    vm_notes = str(vo.get("notes", "")).strip()
    if vm_status != "n/a":
        if not owns:
            unmet["L3b"].append("vm_ownership.owns must list responsibilities owned by the VM")
        if not does_not_own:
            unmet["L3b"].append(
                "vm_ownership.does_not_own must list systems outside the VM"
            )
    if not vm_notes:
        unmet["L3b"].append(
            "vm_ownership.notes must summarize the VM boundary (or note absence of a VM)"
        )

    # L4: Relocation & Mods
    for key in L4_RELOC_SUBSYSTEMS:
        msg = _check_min_status(data, key, "relocatable", allow_na=True)
        if msg:
            unmet["L4"].append(msg)
    if not ev.get("shuffle_lockstep"):
        unmet["L4"].append(
            "evidence.shuffle_lockstep must reference relocation/shuffle lockstep proof"
        )

    # L5: Engine & Behavior (65C816 outside the script VM)
    for key in L5_ENGINE_SUBSYSTEMS:
        allow_na = key != "engine_code"
        msg = _check_min_status(data, key, "verified", allow_na=allow_na)
        if msg:
            unmet["L5"].append(msg)
    if not ev.get("engine_probes"):
        unmet["L5"].append(
            "evidence.engine_probes must reference execution-probe or differential-trace evidence"
        )

    # L6: Portable Runtime Parity
    for key in ("runtime_bundle", "runtime_core"):
        msg = _check_min_status(data, key, "verified", allow_na=False)
        if msg:
            unmet["L6"].append(msg)
    if vm_status != "n/a" and vm_status != "verified":
        unmet["L6"].append(
            f"subsystem 'dialogue_vm' is '{vm_status}' (requires 'verified' for L6 parity)"
        )
    if not ev.get("parity_reports"):
        unmet["L6"].append(
            "evidence.parity_reports must reference at least one sozo-parity-report/1 file"
        )

    return unmet


def compute_effective_level(unmet_by_level: dict[str, list[str]]) -> str:
    """Return the highest contiguous level satisfied starting from ``L0``."""
    effective = "none"
    for lvl in LEVEL_ORDER:
        if lvl == "none":
            continue
        if unmet_by_level[lvl]:
            break
        effective = lvl
    return effective


def compute_readiness(data: dict[str, Any], effective_level: str) -> dict[str, bool]:
    """Compute goal readiness flags from effective level and subsystem status."""
    rank = LEVEL_RANK[effective_level]
    text_status = _status_of(data, "text")
    text_editable = text_status in STATUS_RANK and STATUS_RANK[text_status] >= STATUS_RANK["editable"]
    return {
        "localization": rank >= LEVEL_RANK["L1"] and (text_editable or text_status == "n/a"),
        "studio": rank >= LEVEL_RANK["L2b"],
        "rom_hack": rank >= LEVEL_RANK["L4"],
        "native_port": rank >= LEVEL_RANK["L5"],
    }


def _check_strict_evidence(
    manifest_dir: Path,
    evidence_paths: list[tuple[str, str]],
    parity_paths: list[tuple[str, str]],
) -> list[str]:
    errors: list[str] = []
    seen_missing: set[str] = set()
    for field_name, rel in evidence_paths:
        target = manifest_dir / PurePosixPath(rel)
        if not target.exists():
            key = f"{field_name}:{rel}"
            if key not in seen_missing:
                seen_missing.add(key)
                errors.append(f"[strict] {field_name}: referenced path does not exist: {rel}")

    for field_name, rel in parity_paths:
        target = manifest_dir / PurePosixPath(rel)
        if not target.exists():
            continue  # Already reported above.
        if not target.is_file():
            errors.append(f"[strict] {field_name}: parity report is not a file: {rel}")
            continue
        try:
            report = json.loads(target.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            errors.append(f"[strict] {field_name}: failed to parse parity report {rel}: {exc}")
            continue
        if not isinstance(report, dict) or report.get("schema") != PARITY_REPORT_SCHEMA:
            errors.append(
                f"[strict] {field_name}: {rel} must have schema {PARITY_REPORT_SCHEMA!r}"
            )
            continue
        verdict = report.get("verdict")
        if verdict != "PASS":
            errors.append(
                f"[strict] {field_name}: {rel} verdict is {verdict!r} (expected 'PASS')"
            )
    return errors


def validate_manifest(
    path: Path,
    *,
    strict: bool = False,
) -> tuple[bool, list[str], dict[str, Any] | None, str | None, dict[str, list[str]] | None]:
    """Load and validate a manifest file.

    Returns ``(ok, errors, data, effective_level, unmet_by_level)``.
    """
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except OSError as exc:
        return False, [f"cannot read file: {exc}"], None, None, None
    except json.JSONDecodeError as exc:
        return False, [f"invalid JSON: {exc}"], None, None, None

    errors, evidence_paths, parity_paths = _check_schema(raw)
    if errors:
        return False, errors, raw if isinstance(raw, dict) else None, None, None

    unmet = evaluate_gates(raw)
    effective = compute_effective_level(unmet)
    claimed = raw["claimed_level"]
    claim_errors: list[str] = []
    if LEVEL_RANK[claimed] > LEVEL_RANK[effective]:
        claim_errors.append(
            f"claimed_level '{claimed}' exceeds effective level '{effective}'"
        )
        for lvl in LEVEL_ORDER:
            if lvl == "none":
                continue
            if LEVEL_RANK[lvl] <= LEVEL_RANK[claimed] and unmet[lvl]:
                for msg in unmet[lvl]:
                    claim_errors.append(f"  [{lvl}] {msg}")

    strict_errors: list[str] = []
    if strict:
        strict_errors = _check_strict_evidence(
            path.resolve().parent, evidence_paths, parity_paths
        )

    all_errors = claim_errors + strict_errors
    return len(all_errors) == 0, all_errors, raw, effective, unmet


def _escape_md_cell(value: str) -> str:
    return value.replace("\\", "\\\\").replace("|", "\\|").replace("\r\n", " ").replace("\n", " ").strip()


def render_markdown_block(data: dict[str, Any]) -> str:
    """Render the bounded Markdown lift-status block for a validated manifest."""
    unmet = evaluate_gates(data)
    effective = compute_effective_level(unmet)
    claimed = data["claimed_level"]
    target = data.get("target_level", "L6")
    readiness = compute_readiness(data, effective)
    readiness_str = " | ".join(
        f"{k}: {'yes' if v else 'no'}" for k, v in readiness.items()
    )
    counts = {s: 0 for s in STATUS_ORDER}
    for key in SUBSYSTEM_KEYS:
        counts[_status_of(data, key)] += 1
    counts_str = ", ".join(f"{s}: {counts[s]}" for s in STATUS_ORDER if counts[s] > 0)

    lines = [
        README_START_MARKER,
        f"**Claimed level:** `{claimed}` | **Effective level:** `{effective}` | **Target:** `{target}`",
        "",
        f"**Readiness:** {readiness_str}",
        "",
        f"**Subsystems ({len(SUBSYSTEM_KEYS)}):** {counts_str}",
        "",
        "| Subsystem | Status | Owner | Notes |",
        "| :--- | :--- | :--- | :--- |",
    ]
    for key in SUBSYSTEM_KEYS:
        entry = data["subsystems"][key]
        status = entry["status"]
        owner = entry["owner"]
        notes = _escape_md_cell(entry.get("notes", ""))
        lines.append(f"| `{key}` | `{status}` | `{owner}` | {notes} |")
    lines.append(README_END_MARKER)
    return "\n".join(lines)


def _find_marker_span(text: str, readme_path: Path) -> tuple[int, int]:
    start_count = text.count(README_START_MARKER)
    end_count = text.count(README_END_MARKER)
    if start_count != 1 or end_count != 1:
        raise ValueError(
            f"{readme_path}: expected exactly 1 start and 1 end marker "
            f"(found {start_count} start, {end_count} end)"
        )
    start_idx = text.index(README_START_MARKER)
    end_idx = text.index(README_END_MARKER)
    if end_idx < start_idx:
        raise ValueError(f"{readme_path}: end marker appears before start marker")
    return start_idx, end_idx + len(README_END_MARKER)


def _cmd_init(args: argparse.Namespace) -> int:
    revisions = [r for r in (args.revision or []) if r]
    try:
        manifest = make_initial_manifest(
            args.slug.strip(),
            args.name.strip(),
            mapper=args.mapper,
            rom_size_bytes=args.rom_size,
            revisions=revisions,
            target_level=args.target,
        )
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    payload = json.dumps(manifest, indent=2) + "\n"
    if not args.out:
        sys.stdout.write(payload)
        return 0

    out_path = Path(args.out)
    if out_path.exists() and not args.force:
        print(f"error: {out_path} already exists (pass --force to overwrite)", file=sys.stderr)
        return 1
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(payload, encoding="utf-8")
    print(f"Wrote {out_path}")
    return 0


def _cmd_validate(args: argparse.Namespace) -> int:
    overall_ok = True
    for raw_path in args.manifests:
        path = Path(raw_path)
        ok, errors, data, effective, _ = validate_manifest(path, strict=args.strict)
        if ok and data is not None:
            claimed = data["claimed_level"]
            extra = "" if claimed == effective else f" (qualifies for {effective})"
            print(f"OK    {raw_path}  claimed={claimed} effective={effective}{extra}")
        else:
            overall_ok = False
            print(f"FAIL  {raw_path}", file=sys.stderr)
            for err in errors:
                print(f"  - {err}", file=sys.stderr)
    return 0 if overall_ok else 1


def _cmd_summary(args: argparse.Namespace) -> int:
    target = args.target
    records: list[dict[str, Any]] = []
    structural_error = False

    for raw_path in args.manifests:
        path = Path(raw_path)
        ok, errors, data, effective, unmet = validate_manifest(path, strict=False)
        if data is None or effective is None or unmet is None:
            structural_error = True
            print(f"error: {raw_path}: invalid manifest", file=sys.stderr)
            for err in errors:
                print(f"  - {err}", file=sys.stderr)
            continue

        status_counts = {s: 0 for s in STATUS_ORDER}
        owner_counts: dict[str, int] = {}
        for key in SUBSYSTEM_KEYS:
            st = _status_of(data, key)
            ow = str(data["subsystems"][key]["owner"])
            status_counts[st] += 1
            owner_counts[ow] = owner_counts.get(ow, 0) + 1

        unmet_gates: list[dict[str, str]] = []
        for lvl in LEVEL_ORDER:
            if lvl == "none":
                continue
            if LEVEL_RANK[lvl] <= LEVEL_RANK[target]:
                for msg in unmet[lvl]:
                    unmet_gates.append({"level": lvl, "message": msg})

        records.append(
            {
                "path": raw_path,
                "slug": data["slug"],
                "name": data["name"],
                "claimed_level": data["claimed_level"],
                "effective_level": effective,
                "target_level": target,
                "claim_valid": ok,
                "errors": errors,
                "readiness": compute_readiness(data, effective),
                "status_counts": status_counts,
                "owner_counts": dict(sorted(owner_counts.items())),
                "unmet_gates": unmet_gates,
            }
        )

    if structural_error:
        return 1

    if args.format == "json":
        payload = {
            "schema": SUMMARY_SCHEMA_VERSION,
            "target": target,
            "manifests": records,
        }
        print(json.dumps(payload, indent=2))
        return 0

    if args.format == "markdown":
        lines = [
            f"| Slug | Name | Claimed | Effective | Target ({target}) | Localization | Studio | ROM Hack | Native Port | Unmet Gates |",
            "| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |",
        ]
        for rec in records:
            r = rec["readiness"]
            reached = (
                "met"
                if LEVEL_RANK[rec["effective_level"]] >= LEVEL_RANK[target]
                else f"{len(rec['unmet_gates'])} remaining"
            )
            lines.append(
                f"| `{rec['slug']}` | {_escape_md_cell(rec['name'])} | `{rec['claimed_level']}` "
                f"| `{rec['effective_level']}` | {reached} "
                f"| {'yes' if r['localization'] else 'no'} "
                f"| {'yes' if r['studio'] else 'no'} "
                f"| {'yes' if r['rom_hack'] else 'no'} "
                f"| {'yes' if r['native_port'] else 'no'} "
                f"| {len(rec['unmet_gates'])} |"
            )
        for rec in records:
            if rec["unmet_gates"]:
                lines.append("")
                lines.append(f"### Unmet gates for `{rec['slug']}` (target `{target}`)")
                for gate in rec["unmet_gates"]:
                    lines.append(f"- **[{gate['level']}]** {gate['message']}")
        print("\n".join(lines))
        return 0

    # text
    out_blocks: list[str] = []
    for rec in records:
        r = rec["readiness"]
        counts = ", ".join(f"{k}={v}" for k, v in rec["status_counts"].items())
        block = [
            f"{rec['slug']} ({rec['name']}) — {rec['path']}",
            f"  claimed:   {rec['claimed_level']}"
            + ("" if rec["claim_valid"] else " [EXCEEDS EFFECTIVE]"),
            f"  effective: {rec['effective_level']} (target: {target})",
            "  readiness: "
            + ", ".join(f"{k}={'yes' if v else 'no'}" for k, v in r.items()),
            f"  statuses:  {counts}",
        ]
        if rec["unmet_gates"]:
            block.append(f"  unmet gates to reach {target} ({len(rec['unmet_gates'])}):")
            for gate in rec["unmet_gates"]:
                block.append(f"    - [{gate['level']}] {gate['message']}")
        else:
            block.append(f"  unmet gates to reach {target}: none")
        out_blocks.append("\n".join(block))
    print("\n\n".join(out_blocks))
    return 0


def _cmd_render(args: argparse.Namespace) -> int:
    manifest_path = Path(args.manifest)
    _, errors, data, effective, _ = validate_manifest(manifest_path, strict=False)
    if data is None or effective is None:
        print(f"error: {manifest_path}: invalid manifest", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    rendered = render_markdown_block(data)

    if not args.update_readme and not args.check_readme:
        print(rendered)
        return 0

    readme_path = Path(args.update_readme or args.check_readme)
    try:
        content = readme_path.read_text(encoding="utf-8")
        start_idx, end_idx = _find_marker_span(content, readme_path)
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    existing = content[start_idx:end_idx]
    if args.check_readme:
        if existing != rendered:
            print(
                f"error: {readme_path}: lift-status block is out of date; "
                f"run lift_status.py render {args.manifest} --update-readme {args.check_readme}",
                file=sys.stderr,
            )
            return 1
        print(f"OK    {readme_path} lift-status block is up to date")
        return 0

    updated = content[:start_idx] + rendered + content[end_idx:]
    if updated != content:
        readme_path.write_text(updated, encoding="utf-8")
        print(f"Updated {readme_path}")
    else:
        print(f"Unchanged {readme_path}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Manage Sozo lifting milestone manifests (sozo-lift-status/1)."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_init = sub.add_parser("init", help="Create a starter sozo-lift-status/1 manifest.")
    p_init.add_argument("--slug", required=True, help="Lowercase game/plugin slug.")
    p_init.add_argument("--name", required=True, help="Human-readable display name.")
    p_init.add_argument("--out", default=None, help="Output JSON path (default: stdout).")
    p_init.add_argument("--force", action="store_true", help="Overwrite existing output file.")
    p_init.add_argument("--mapper", default="LoROM", help="ROM mapper label (default: LoROM).")
    p_init.add_argument(
        "--rom-size", type=int, default=0, help="Headerless ROM size in bytes (default: 0)."
    )
    p_init.add_argument(
        "--revision", action="append", default=[], help="Supported revision tag (repeatable)."
    )
    p_init.add_argument(
        "--target", choices=LEVEL_ORDER, default="L6", help="Target level (default: L6)."
    )
    p_init.set_defaults(func=_cmd_init)

    p_val = sub.add_parser("validate", help="Validate one or more lift-status manifests.")
    p_val.add_argument("manifests", nargs="+", help="Path(s) to lift-status.json.")
    p_val.add_argument(
        "--strict",
        action="store_true",
        help="Verify referenced relative evidence files exist and parity reports have verdict PASS.",
    )
    p_val.set_defaults(func=_cmd_validate)

    p_sum = sub.add_parser("summary", help="Summarize lifting level, readiness, and unmet gates.")
    p_sum.add_argument("manifests", nargs="+", help="Path(s) to lift-status.json.")
    p_sum.add_argument(
        "--target", choices=LEVEL_ORDER, default="L6", help="Target level for gate gaps (default: L6)."
    )
    p_sum.add_argument(
        "--format",
        choices=("text", "markdown", "json"),
        default="text",
        help="Output format (default: text).",
    )
    p_sum.set_defaults(func=_cmd_summary)

    p_ren = sub.add_parser("render", help="Render the bounded Markdown lift-status table.")
    p_ren.add_argument("manifest", help="Path to lift-status.json.")
    mode = p_ren.add_mutually_exclusive_group()
    mode.add_argument("--update-readme", default=None, help="Update README markers in place.")
    mode.add_argument("--check-readme", default=None, help="Fail (exit 1) if README block drifted.")
    p_ren.set_defaults(func=_cmd_render)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
