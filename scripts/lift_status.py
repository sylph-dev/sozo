#!/usr/bin/env python3
"""Validate, summarize, initialize, and render Sozo lifting status manifests.

Implements the ``sozo-lift-status/2`` (``L0``–``L7``, 20 subsystems) and legacy
``sozo-lift-status/1`` (``L0``–``L6``, 18 subsystems) schemas defined in
``docs/LIFTING_MILESTONES.md``. Uses Python 3 stdlib only.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Any

SCHEMA_V1 = "sozo-lift-status/1"
SCHEMA_V2 = "sozo-lift-status/2"
SCHEMA_VERSION = SCHEMA_V1
SUPPORTED_SCHEMAS = frozenset({SCHEMA_V1, SCHEMA_V2})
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

LEVEL_ORDER_V2: tuple[str, ...] = LEVEL_ORDER + ("L7",)
LEVEL_RANK_V2: dict[str, int] = {lvl: idx for idx, lvl in enumerate(LEVEL_ORDER_V2)}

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

SUBSYSTEM_KEYS_V2: tuple[str, ...] = SUBSYSTEM_KEYS + (
    "native_frontend",
    "audio_playback",
)
SUBSYSTEM_KEY_SET_V2 = frozenset(SUBSYSTEM_KEYS_V2)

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

DEFAULT_SUBSYSTEM_OWNERS_V2: dict[str, str] = {
    **DEFAULT_SUBSYSTEM_OWNERS,
    "native_frontend": "hybrid",
    "audio_playback": "hybrid",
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
L2B_EDITABLE_SUBSYSTEMS_V2: tuple[str, ...] = L1_SUBSYSTEMS + L2_SUBSYSTEMS
L2A_VIEWABLE_SUBSYSTEMS_V2: tuple[str, ...] = ("maps", "sprites", "audio")
PALETTE_SUBSYSTEMS_V2: tuple[str, ...] = ("tiles", "sprites", "maps")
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
L7_SUBSYSTEMS_V2: tuple[str, ...] = ("native_frontend", "audio_playback")

STUDIO_VIEWABLE_VALUES = frozenset(
    {
        "tables",
        "text",
        "maps",
        "overworld",
        "sprites",
        "audio",
        "palettes",
        "fonts",
        "opening",
    }
)
STUDIO_EDITABLE_VALUES = frozenset(
    {
        "tables",
        "text",
        "maps",
        "collision",
        "descriptors",
        "tiles",
        "sprites",
        "audio",
        "palettes",
        "scripts",
    }
)
STUDIO_INTERACTIVE_ORDER: tuple[str, ...] = (
    "play_at_selection",
    "cross_refs",
    "research_seeds",
    "port_view",
)
STUDIO_INTERACTIVE_VALUES = frozenset(STUDIO_INTERACTIVE_ORDER)
STUDIO_REQUIRED_KEYS = frozenset(
    {
        "viewable",
        "editable",
        "interactive",
        "zero_dead_routes",
        "lore_attributions_exposed",
    }
)
STUDIO_ALLOWED_KEYS = STUDIO_REQUIRED_KEYS | {"notes"}

NAMING_CATEGORIES: tuple[str, ...] = (
    "scripts",
    "maps",
    "audio",
    "flags",
    "objects",
)
L3B_NAMING_CATEGORIES: tuple[str, ...] = ("scripts", "flags")
NAMING_REQUIRED_KEYS = frozenset(NAMING_CATEGORIES) | {
    "grouped_by_area",
    "cdl_unannotated_runs",
}
NAMING_ALLOWED_KEYS = NAMING_REQUIRED_KEYS | {"notes"}

SECONDARY_VM_REQUIRED_KEYS = frozenset(
    {
        "id",
        "name",
        "dispatcher",
        "opcode_count",
        "lifted",
        "executed_in_runtime",
        "status",
    }
)
SECONDARY_VM_ALLOWED_KEYS = SECONDARY_VM_REQUIRED_KEYS | {"notes"}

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
ALLOWED_TOP_KEYS_V2 = ALLOWED_TOP_KEYS | {"studio", "naming"}
ALLOWED_ROM_PROFILE_KEYS = frozenset({"mapper", "revisions", "rom_size_bytes"})
ALLOWED_ROM_PROFILE_KEYS_V2 = ALLOWED_ROM_PROFILE_KEYS | {"multi_revision_verified"}
ALLOWED_VM_OWNERSHIP_KEYS = frozenset({"owns", "does_not_own", "notes", "hook_catalog"})
ALLOWED_VM_OWNERSHIP_KEYS_V2 = ALLOWED_VM_OWNERSHIP_KEYS | {"secondary_vms"}
ALLOWED_EVIDENCE_KEYS = frozenset(
    {"roundtrip", "shuffle_lockstep", "engine_probes", "parity_reports", "kb_audit", "notes"}
)
ALLOWED_EVIDENCE_KEYS_V2 = ALLOWED_EVIDENCE_KEYS | {
    "studio_checks",
    "symbol_catalog",
    "frontend_verification",
    "open_opcode_divergences",
}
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


def _is_v2(data: dict[str, Any]) -> bool:
    return data.get("schema") == SCHEMA_V2


def _level_order(data: dict[str, Any]) -> tuple[str, ...]:
    return LEVEL_ORDER_V2 if _is_v2(data) else LEVEL_ORDER


def _subsystem_keys(data: dict[str, Any]) -> tuple[str, ...]:
    return SUBSYSTEM_KEYS_V2 if _is_v2(data) else SUBSYSTEM_KEYS


def make_initial_manifest(
    slug: str,
    name: str,
    *,
    mapper: str = "LoROM",
    rom_size_bytes: int = 0,
    revisions: list[str] | None = None,
    target_level: str = "L6",
    updated: str = "",
    schema: int = 2,
) -> dict[str, Any]:
    """Return a clean, deterministic starter lift-status manifest (v1 or v2)."""
    if isinstance(schema, bool) or schema not in (1, 2):
        raise ValueError(f"Invalid schema version {schema!r}: expected 1 or 2")
    if not SLUG_RE.match(slug):
        raise ValueError(
            f"Invalid slug {slug!r}: must match {SLUG_RE.pattern}"
        )
    if not name.strip():
        raise ValueError("Display name must not be blank")
    valid_levels = LEVEL_RANK_V2 if schema == 2 else LEVEL_RANK
    if target_level not in valid_levels:
        raise ValueError(f"Invalid target level {target_level!r} for schema v{schema}")
    if not _is_strict_int(rom_size_bytes) or rom_size_bytes < 0:
        raise ValueError("rom_size_bytes must be a non-negative integer")
    rev_list = list(revisions) if revisions is not None else []
    if schema == 1:
        return {
            "schema": SCHEMA_V1,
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

    rom_profile: dict[str, Any] = {
        "mapper": mapper,
        "revisions": rev_list,
        "rom_size_bytes": rom_size_bytes,
    }
    if len(rev_list) > 1:
        rom_profile["multi_revision_verified"] = False
    return {
        "schema": SCHEMA_V2,
        "slug": slug,
        "name": name.strip(),
        "claimed_level": "none",
        "target_level": target_level,
        "updated": updated,
        "rom_profile": rom_profile,
        "vm_ownership": {
            "owns": [],
            "does_not_own": [],
            "notes": "",
            "secondary_vms": [],
        },
        "studio": {
            "viewable": [],
            "editable": [],
            "interactive": [],
            "zero_dead_routes": False,
            "lore_attributions_exposed": False,
            "notes": "",
        },
        "naming": {
            "scripts": {"named": 0, "total": 0},
            "maps": {"named": 0, "total": 0},
            "audio": {"named": 0, "total": 0},
            "flags": {"named": 0, "total": 0},
            "objects": {"named": 0, "total": 0},
            "grouped_by_area": False,
            "cdl_unannotated_runs": None,
            "notes": "",
        },
        "evidence": {
            "roundtrip": [],
            "shuffle_lockstep": [],
            "engine_probes": [],
            "parity_reports": [],
            "studio_checks": [],
            "symbol_catalog": [],
            "frontend_verification": [],
            "open_opcode_divergences": [],
            "kb_audit": None,
            "notes": "",
        },
        "subsystems": {
            key: {
                "status": "opaque",
                "owner": DEFAULT_SUBSYSTEM_OWNERS_V2[key],
                "notes": "",
            }
            for key in SUBSYSTEM_KEYS_V2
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


def _check_enum_list(
    value: Any,
    field_name: str,
    allowed: frozenset[str],
    errors: list[str],
) -> list[str]:
    items = _check_str_list(value, field_name, errors)
    seen: set[str] = set()
    valid: list[str] = []
    for idx, item in enumerate(items):
        if item not in allowed:
            errors.append(
                f"{field_name}[{idx}] must be one of {', '.join(sorted(allowed))} (got {item!r})"
            )
        elif item in seen:
            errors.append(f"{field_name}[{idx}] contains duplicate value {item!r}")
        else:
            seen.add(item)
            valid.append(item)
    return valid


def _check_secondary_vms(value: Any, errors: list[str]) -> None:
    if not isinstance(value, list):
        errors.append("vm_ownership.secondary_vms must be a list of objects")
        return
    seen_ids: set[str] = set()
    for idx, entry in enumerate(value):
        prefix = f"vm_ownership.secondary_vms[{idx}]"
        if not isinstance(entry, dict):
            errors.append(f"{prefix} must be an object")
            continue
        unknown = sorted(set(entry.keys()) - SECONDARY_VM_ALLOWED_KEYS)
        if unknown:
            errors.append(f"{prefix} has unknown key(s): {', '.join(unknown)}")
        missing = sorted(SECONDARY_VM_REQUIRED_KEYS - set(entry.keys()))
        if missing:
            errors.append(f"{prefix} missing required key(s): {', '.join(missing)}")
        for str_key in ("id", "name", "dispatcher"):
            if str_key in entry:
                val = entry[str_key]
                if not isinstance(val, str) or not val.strip():
                    errors.append(f"{prefix}.{str_key} must be a non-empty string")
        vm_id = entry.get("id")
        if isinstance(vm_id, str) and vm_id.strip():
            if vm_id in seen_ids:
                errors.append(f"{prefix}.id duplicates secondary VM id {vm_id!r}")
            else:
                seen_ids.add(vm_id)
        if "opcode_count" in entry:
            oc = entry["opcode_count"]
            if not _is_strict_int(oc) or oc < 0:
                errors.append(f"{prefix}.opcode_count must be a non-negative integer")
        for bool_key in ("lifted", "executed_in_runtime"):
            if bool_key in entry and not isinstance(entry[bool_key], bool):
                errors.append(f"{prefix}.{bool_key} must be a boolean")
        if "status" in entry:
            st = entry["status"]
            if not isinstance(st, str) or st not in ALLOWED_STATUSES:
                errors.append(
                    f"{prefix}.status must be one of {', '.join(STATUS_ORDER)} (got {st!r})"
                )
        if "notes" in entry and not isinstance(entry["notes"], str):
            errors.append(f"{prefix}.notes must be a string")


def _check_studio(data: dict[str, Any], errors: list[str]) -> None:
    if "studio" not in data:
        errors.append(f"studio is required in {SCHEMA_V2}")
        return
    studio = data["studio"]
    if not isinstance(studio, dict):
        errors.append("studio must be an object")
        return
    unknown = sorted(set(studio.keys()) - STUDIO_ALLOWED_KEYS)
    if unknown:
        errors.append(f"studio has unknown key(s): {', '.join(unknown)}")
    missing = sorted(STUDIO_REQUIRED_KEYS - set(studio.keys()))
    if missing:
        errors.append(f"studio missing required key(s): {', '.join(missing)}")
    if "viewable" in studio:
        _check_enum_list(studio["viewable"], "studio.viewable", STUDIO_VIEWABLE_VALUES, errors)
    if "editable" in studio:
        _check_enum_list(studio["editable"], "studio.editable", STUDIO_EDITABLE_VALUES, errors)
    if "interactive" in studio:
        _check_enum_list(
            studio["interactive"], "studio.interactive", STUDIO_INTERACTIVE_VALUES, errors
        )
    if "zero_dead_routes" in studio and not isinstance(studio["zero_dead_routes"], bool):
        errors.append("studio.zero_dead_routes must be a boolean")
    if "lore_attributions_exposed" in studio and not isinstance(
        studio["lore_attributions_exposed"], bool
    ):
        errors.append("studio.lore_attributions_exposed must be a boolean")
    if "notes" in studio and not isinstance(studio["notes"], str):
        errors.append("studio.notes must be a string")


def _check_naming(data: dict[str, Any], errors: list[str]) -> None:
    if "naming" not in data:
        errors.append(f"naming is required in {SCHEMA_V2}")
        return
    naming = data["naming"]
    if not isinstance(naming, dict):
        errors.append("naming must be an object")
        return
    unknown = sorted(set(naming.keys()) - NAMING_ALLOWED_KEYS)
    if unknown:
        errors.append(f"naming has unknown key(s): {', '.join(unknown)}")
    missing = sorted(NAMING_REQUIRED_KEYS - set(naming.keys()))
    if missing:
        errors.append(f"naming missing required key(s): {', '.join(missing)}")
    for cat in NAMING_CATEGORIES:
        if cat not in naming:
            continue
        entry = naming[cat]
        prefix = f"naming.{cat}"
        if not isinstance(entry, dict):
            errors.append(f"{prefix} must be an object with 'named' and 'total'")
            continue
        extra = sorted(set(entry.keys()) - {"named", "total"})
        if extra:
            errors.append(f"{prefix} has unknown key(s): {', '.join(extra)}")
        req_missing = sorted({"named", "total"} - set(entry.keys()))
        if req_missing:
            errors.append(f"{prefix} missing required key(s): {', '.join(req_missing)}")
            continue
        named = entry["named"]
        total = entry["total"]
        if not _is_strict_int(named) or named < 0:
            errors.append(f"{prefix}.named must be a non-negative integer")
        if not _is_strict_int(total) or total < 0:
            errors.append(f"{prefix}.total must be a non-negative integer")
        if _is_strict_int(named) and _is_strict_int(total) and named > total:
            errors.append(f"{prefix}.named ({named}) cannot exceed {prefix}.total ({total})")
    if "grouped_by_area" in naming and not isinstance(naming["grouped_by_area"], bool):
        errors.append("naming.grouped_by_area must be a boolean")
    if "cdl_unannotated_runs" in naming:
        cdl = naming["cdl_unannotated_runs"]
        if cdl is not None and (not _is_strict_int(cdl) or cdl < 0):
            errors.append("naming.cdl_unannotated_runs must be null or a non-negative integer")
    if "notes" in naming and not isinstance(naming["notes"], str):
        errors.append("naming.notes must be a string")


def _check_schema(data: Any) -> tuple[list[str], list[tuple[str, str]], list[tuple[str, str]]]:
    """Validate structural schema (v1 or v2).

    Returns ``(errors, evidence_paths, parity_report_paths)``.
    """
    errors: list[str] = []
    evidence_paths: list[tuple[str, str]] = []
    parity_paths: list[tuple[str, str]] = []

    if not isinstance(data, dict):
        return (["manifest root must be a JSON object"], [], [])

    schema = data.get("schema")
    if schema not in SUPPORTED_SCHEMAS:
        errors.append(
            f"schema must be {SCHEMA_V1!r} or {SCHEMA_V2!r} (got {schema!r})"
        )
    is_v2 = schema == SCHEMA_V2

    allowed_top = ALLOWED_TOP_KEYS_V2 if is_v2 else ALLOWED_TOP_KEYS
    level_order = LEVEL_ORDER_V2 if is_v2 else LEVEL_ORDER
    level_rank = LEVEL_RANK_V2 if is_v2 else LEVEL_RANK
    subsystem_keys = SUBSYSTEM_KEYS_V2 if is_v2 else SUBSYSTEM_KEYS
    subsystem_key_set = SUBSYSTEM_KEY_SET_V2 if is_v2 else SUBSYSTEM_KEY_SET
    allowed_rp = ALLOWED_ROM_PROFILE_KEYS_V2 if is_v2 else ALLOWED_ROM_PROFILE_KEYS
    allowed_vo = ALLOWED_VM_OWNERSHIP_KEYS_V2 if is_v2 else ALLOWED_VM_OWNERSHIP_KEYS
    allowed_ev = ALLOWED_EVIDENCE_KEYS_V2 if is_v2 else ALLOWED_EVIDENCE_KEYS

    unknown_top = sorted(set(data.keys()) - allowed_top)
    if unknown_top:
        errors.append(f"unknown top-level key(s): {', '.join(unknown_top)}")

    slug = data.get("slug")
    if not isinstance(slug, str) or not SLUG_RE.match(slug):
        errors.append(f"slug must match {SLUG_RE.pattern} (got {slug!r})")

    name = data.get("name")
    if not isinstance(name, str) or not name.strip():
        errors.append("name must be a non-empty string")

    claimed = data.get("claimed_level")
    if not isinstance(claimed, str) or claimed not in level_rank:
        errors.append(
            f"claimed_level must be one of {', '.join(level_order)} (got {claimed!r})"
        )

    if "target_level" in data:
        target = data["target_level"]
        if not isinstance(target, str) or target not in level_rank:
            errors.append(
                f"target_level must be one of {', '.join(level_order)} (got {target!r})"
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
            unknown_rp = sorted(set(rp.keys()) - allowed_rp)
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
            if is_v2 and "multi_revision_verified" in rp and not isinstance(
                rp["multi_revision_verified"], bool
            ):
                errors.append("rom_profile.multi_revision_verified must be a boolean")

    if "vm_ownership" in data:
        vo = data["vm_ownership"]
        if not isinstance(vo, dict):
            errors.append("vm_ownership must be an object")
        else:
            unknown_vo = sorted(set(vo.keys()) - allowed_vo)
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
            if is_v2:
                if "secondary_vms" not in vo:
                    errors.append(f"vm_ownership.secondary_vms is required in {SCHEMA_V2}")
                else:
                    _check_secondary_vms(vo["secondary_vms"], errors)
    elif is_v2:
        errors.append(f"vm_ownership is required in {SCHEMA_V2}")

    if is_v2:
        _check_studio(data, errors)
        _check_naming(data, errors)

    if "evidence" in data:
        ev = data["evidence"]
        if not isinstance(ev, dict):
            errors.append("evidence must be an object")
        else:
            unknown_ev = sorted(set(ev.keys()) - allowed_ev)
            if unknown_ev:
                errors.append(f"evidence has unknown key(s): {', '.join(unknown_ev)}")
            for list_key in ("roundtrip", "shuffle_lockstep", "engine_probes"):
                if list_key in ev:
                    _check_rel_path_list(ev[list_key], f"evidence.{list_key}", errors, evidence_paths)
            if is_v2:
                for list_key in ("studio_checks", "symbol_catalog", "frontend_verification"):
                    if list_key in ev:
                        _check_rel_path_list(
                            ev[list_key], f"evidence.{list_key}", errors, evidence_paths
                        )
                if "open_opcode_divergences" in ev:
                    _check_str_list(
                        ev["open_opcode_divergences"],
                        "evidence.open_opcode_divergences",
                        errors,
                    )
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
        missing = [k for k in subsystem_keys if k not in subs]
        if missing:
            errors.append(f"subsystems missing required key(s): {', '.join(missing)}")
        extra = sorted(set(subs.keys()) - subsystem_key_set)
        if extra:
            errors.append(f"subsystems has unknown key(s): {', '.join(extra)}")
        for key in subsystem_keys:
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
    """Return unmet gate messages for each level in the manifest's ladder."""
    is_v2 = _is_v2(data)
    level_order = _level_order(data)
    rp = data.get("rom_profile") or {}
    vo = data.get("vm_ownership") or {}
    ev = data.get("evidence") or {}
    studio = data.get("studio") or {}
    naming = data.get("naming") or {}

    viewable = set(studio.get("viewable") or [])
    editable = set(studio.get("editable") or [])
    interactive = set(studio.get("interactive") or [])
    secondary_vms = list(vo.get("secondary_vms") or [])
    open_divergences = list(ev.get("open_opcode_divergences") or [])
    has_palette_asset = any(_status_of(data, k) != "n/a" for k in PALETTE_SUBSYSTEMS_V2)

    unmet: dict[str, list[str]] = {lvl: [] for lvl in level_order if lvl != "none"}

    # L0: Container / Identity
    if not str(rp.get("mapper", "")).strip():
        unmet["L0"].append("rom_profile.mapper must be set")
    revisions = rp.get("revisions") or []
    if not revisions:
        unmet["L0"].append("rom_profile.revisions must list at least one revision")
    if not _is_strict_int(rp.get("rom_size_bytes", 0)) or rp.get("rom_size_bytes", 0) <= 0:
        unmet["L0"].append("rom_profile.rom_size_bytes must be > 0")
    if not ev.get("roundtrip"):
        unmet["L0"].append(
            "evidence.roundtrip must reference byte-exact pack(lift(rom)) == rom proof"
        )

    # L1: Tables, Text, Palettes & Lore (lore is optional)
    for key in L1_SUBSYSTEMS:
        msg = _check_min_status(data, key, "decoded", allow_na=True)
        if msg:
            unmet["L1"].append(msg)
    if all(_status_of(data, k) == "n/a" for k in L1_SUBSYSTEMS):
        unmet["L1"].append("at least one of tables, text must not be 'n/a'")
    if is_v2:
        for key in L1_SUBSYSTEMS:
            if _status_of(data, key) != "n/a" and key not in viewable:
                unmet["L1"].append(
                    f"studio.viewable must include '{key}' while subsystem '{key}' is active"
                )

    # L2a: Assets & World (Decoded & Viewable in Studio)
    for key in L2_SUBSYSTEMS:
        msg = _check_min_status(data, key, "decoded", allow_na=True)
        if msg:
            unmet["L2a"].append(msg)
    if all(_status_of(data, k) == "n/a" for k in L2_SUBSYSTEMS):
        unmet["L2a"].append(
            f"at least one of {', '.join(L2_SUBSYSTEMS)} must not be 'n/a'"
        )
    if is_v2:
        for key in L2A_VIEWABLE_SUBSYSTEMS_V2:
            if _status_of(data, key) != "n/a" and key not in viewable:
                unmet["L2a"].append(
                    f"studio.viewable must include '{key}' while subsystem '{key}' is active"
                )
        if has_palette_asset and "palettes" not in viewable:
            unmet["L2a"].append(
                "studio.viewable must include 'palettes' while tiles, sprites, or maps are active"
            )
        if studio.get("zero_dead_routes") is not True:
            unmet["L2a"].append("studio.zero_dead_routes must be true")
        if not ev.get("studio_checks"):
            unmet["L2a"].append(
                "evidence.studio_checks must reference Studio viewer/route verification"
            )

    # L2b: Assets & World (Editable & Repackable End-to-End)
    l2b_keys = L2B_EDITABLE_SUBSYSTEMS_V2 if is_v2 else L2_SUBSYSTEMS
    for key in l2b_keys:
        msg = _check_min_status(data, key, "editable", allow_na=True)
        if msg:
            unmet["L2b"].append(msg)
    if is_v2:
        for key in L2B_EDITABLE_SUBSYSTEMS_V2:
            if _status_of(data, key) != "n/a" and key not in editable:
                unmet["L2b"].append(
                    f"studio.editable must include '{key}' while subsystem '{key}' is active"
                )
        if has_palette_asset and "palettes" not in editable:
            unmet["L2b"].append(
                "studio.editable must include 'palettes' while tiles, sprites, or maps are active"
            )
        if not ev.get("studio_checks"):
            unmet["L2b"].append(
                "evidence.studio_checks must reference end-to-end Studio edit/pack verification"
            )

    # L3a: Script VM (Syntactic)
    msg = _check_min_status(data, "dialogue_vm", "editable", allow_na=True)
    if msg:
        unmet["L3a"].append(msg)
    vm_status = _status_of(data, "dialogue_vm")
    if is_v2 and vm_status != "n/a" and "scripts" not in editable:
        unmet["L3a"].append(
            "studio.editable must include 'scripts' while subsystem 'dialogue_vm' is active"
        )

    # L3b: Script VM (Semantic, Secondary VMs & Naming)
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
    if is_v2:
        for vm in secondary_vms:
            st = vm["status"]
            if st == "n/a":
                continue
            vm_id = vm["id"]
            if vm["lifted"] is not True:
                unmet["L3b"].append(
                    f"secondary VM '{vm_id}' must have lifted=true"
                )
            if STATUS_RANK[st] < STATUS_RANK["decoded"]:
                unmet["L3b"].append(
                    f"secondary VM '{vm_id}' status is '{st}' (requires >= 'decoded')"
                )
        scripts_total = naming["scripts"]["total"]
        flags_total = naming["flags"]["total"]
        if (scripts_total > 0 or flags_total > 0) and not ev.get("symbol_catalog"):
            unmet["L3b"].append(
                "evidence.symbol_catalog must reference a readable symbol catalog when scripts or flags exist"
            )
        for cat in L3B_NAMING_CATEGORIES:
            named = naming[cat]["named"]
            total = naming[cat]["total"]
            if total > 0 and named * 2 < total:
                unmet["L3b"].append(
                    f"naming.{cat} is {named}/{total} (requires >= 50% readable names for L3b)"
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
    if is_v2 and len(revisions) > 1 and rp.get("multi_revision_verified") is not True:
        unmet["L4"].append(
            f"rom_profile.multi_revision_verified must be true when {len(revisions)} revisions are declared"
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
    if is_v2:
        for vm in secondary_vms:
            st = vm["status"]
            if st != "n/a" and st != "verified":
                unmet["L5"].append(
                    f"secondary VM '{vm['id']}' status is '{st}' (requires 'verified')"
                )
        if open_divergences:
            unmet["L5"].append(
                f"evidence.open_opcode_divergences must be empty ({len(open_divergences)} open)"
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
    if is_v2:
        for vm in secondary_vms:
            st = vm["status"]
            if st == "n/a":
                continue
            vm_id = vm["id"]
            if st != "verified":
                unmet["L6"].append(
                    f"secondary VM '{vm_id}' status is '{st}' (requires 'verified')"
                )
            if vm["executed_in_runtime"] is not True:
                unmet["L6"].append(
                    f"secondary VM '{vm_id}' must have executed_in_runtime=true"
                )
        if open_divergences:
            unmet["L6"].append(
                f"evidence.open_opcode_divergences must be empty ({len(open_divergences)} open)"
            )
        for cat in NAMING_CATEGORIES:
            named = naming[cat]["named"]
            total = naming[cat]["total"]
            if total > 0 and named != total:
                unmet["L6"].append(
                    f"naming.{cat} is {named}/{total} (requires 100% readable names for L6)"
                )
        if (
            naming["scripts"]["total"] > 0 or naming["maps"]["total"] > 0
        ) and naming["grouped_by_area"] is not True:
            unmet["L6"].append(
                "naming.grouped_by_area must be true when scripts or maps exist"
            )
        for feature in STUDIO_INTERACTIVE_ORDER:
            if feature not in interactive:
                unmet["L6"].append(f"studio.interactive must include '{feature}'")
        if studio.get("zero_dead_routes") is not True:
            unmet["L6"].append("studio.zero_dead_routes must be true")
        if not ev.get("studio_checks"):
            unmet["L6"].append(
                "evidence.studio_checks must reference Studio parity verification"
            )
        if (
            _status_of(data, "lore") not in ("opaque", "n/a")
            and studio.get("lore_attributions_exposed") is not True
        ):
            unmet["L6"].append(
                "studio.lore_attributions_exposed must be true when subsystem 'lore' is active"
            )

        # L7: Playable Native Frontend
        for key in L7_SUBSYSTEMS_V2:
            msg = _check_min_status(data, key, "verified", allow_na=False)
            if msg:
                unmet["L7"].append(msg)
        if not ev.get("frontend_verification"):
            unmet["L7"].append(
                "evidence.frontend_verification must reference playable frontend verification"
            )

    return unmet


def compute_effective_level(unmet_by_level: dict[str, list[str]]) -> str:
    """Return the highest contiguous level satisfied starting from ``L0``."""
    effective = "none"
    for lvl in LEVEL_ORDER_V2:
        if lvl == "none":
            continue
        if lvl not in unmet_by_level or unmet_by_level[lvl]:
            break
        effective = lvl
    return effective


def compute_readiness(data: dict[str, Any], effective_level: str) -> dict[str, bool]:
    """Compute goal readiness flags from effective level and subsystem status."""
    rank = LEVEL_RANK_V2[effective_level]
    text_status = _status_of(data, "text")
    text_editable = text_status in STATUS_RANK and STATUS_RANK[text_status] >= STATUS_RANK["editable"]
    readiness = {
        "localization": rank >= LEVEL_RANK_V2["L1"] and (text_editable or text_status == "n/a"),
        "studio": rank >= LEVEL_RANK_V2["L2b"],
        "rom_hack": rank >= LEVEL_RANK_V2["L4"],
        "native_port": rank >= LEVEL_RANK_V2["L5"],
    }
    if _is_v2(data):
        readiness["playable_frontend"] = rank >= LEVEL_RANK_V2["L7"]
    return readiness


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
    if LEVEL_RANK_V2[claimed] > LEVEL_RANK_V2[effective]:
        claim_errors.append(
            f"claimed_level '{claimed}' exceeds effective level '{effective}'"
        )
        for lvl in _level_order(raw):
            if lvl == "none":
                continue
            if LEVEL_RANK_V2[lvl] <= LEVEL_RANK_V2[claimed] and unmet[lvl]:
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
    subsystem_keys = _subsystem_keys(data)
    counts = {s: 0 for s in STATUS_ORDER}
    for key in subsystem_keys:
        counts[_status_of(data, key)] += 1
    counts_str = ", ".join(f"{s}: {counts[s]}" for s in STATUS_ORDER if counts[s] > 0)

    if not _is_v2(data):
        lines = [
            README_START_MARKER,
            f"**Claimed level:** `{claimed}` | **Effective level:** `{effective}` | **Target:** `{target}`",
            "",
            f"**Readiness:** {readiness_str}",
            "",
            f"**Subsystems ({len(subsystem_keys)}):** {counts_str}",
            "",
            "| Subsystem | Status | Owner | Notes |",
            "| :--- | :--- | :--- | :--- |",
        ]
    else:
        studio = data["studio"]
        naming = data["naming"]
        secondary_vms = data["vm_ownership"]["secondary_vms"]
        divergences = (data.get("evidence") or {}).get("open_opcode_divergences") or []

        view_items = sorted(studio["viewable"])
        edit_items = sorted(studio["editable"])
        inter_items = [k for k in STUDIO_INTERACTIVE_ORDER if k in studio["interactive"]]
        studio_summary = (
            f"viewable {len(view_items)} ({', '.join(view_items) if view_items else 'none'})"
            f" | editable {len(edit_items)} ({', '.join(edit_items) if edit_items else 'none'})"
            f" | interactive {len(inter_items)}/{len(STUDIO_INTERACTIVE_ORDER)}"
            f" ({', '.join(inter_items) if inter_items else 'none'})"
            f" | zero dead routes: {'yes' if studio['zero_dead_routes'] else 'no'}"
            f" | lore attributions: {'yes' if studio['lore_attributions_exposed'] else 'no'}"
        )

        naming_parts = []
        for cat in NAMING_CATEGORIES:
            named = naming[cat]["named"]
            total = naming[cat]["total"]
            if total > 0:
                pct = (named * 100) // total
                naming_parts.append(f"{cat}: {named}/{total} ({pct}%)")
            else:
                naming_parts.append(f"{cat}: 0/0")
        cdl_runs = naming["cdl_unannotated_runs"]
        cdl_str = "n/a" if cdl_runs is None else str(cdl_runs)
        naming_summary = (
            " | ".join(naming_parts)
            + f" | grouped by area: {'yes' if naming['grouped_by_area'] else 'no'}"
            + f" | CDL unannotated runs: {cdl_str}"
        )

        if not secondary_vms:
            svm_summary = "none"
        else:
            active_vms = [vm for vm in secondary_vms if vm["status"] != "n/a"]
            lifted_vms = sum(1 for vm in active_vms if vm["lifted"])
            verified_vms = sum(1 for vm in active_vms if vm["status"] == "verified")
            exec_vms = sum(1 for vm in active_vms if vm["executed_in_runtime"])
            svm_summary = (
                f"{len(secondary_vms)} total ({len(active_vms)} active: "
                f"{lifted_vms} lifted, {verified_vms} verified, {exec_vms} executed in runtime)"
            )

        lines = [
            README_START_MARKER,
            f"**Schema:** `{SCHEMA_V2}` (`L0`–`L7`) | **Claimed level:** `{claimed}` | **Effective level:** `{effective}` | **Target:** `{target}`",
            "",
            f"**Readiness:** {readiness_str}",
            "",
            f"**Studio parity:** {studio_summary}",
            "",
            f"**Naming coverage:** {naming_summary}",
            "",
            f"**Secondary VMs:** {svm_summary} | **Open opcode divergences:** {len(divergences)}",
            "",
            f"**Subsystems ({len(subsystem_keys)}):** {counts_str}",
            "",
            "| Subsystem | Status | Owner | Notes |",
            "| :--- | :--- | :--- | :--- |",
        ]

    for key in subsystem_keys:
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
            schema=args.schema,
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
        for key in _subsystem_keys(data):
            st = _status_of(data, key)
            ow = str(data["subsystems"][key]["owner"])
            status_counts[st] += 1
            owner_counts[ow] = owner_counts.get(ow, 0) + 1

        unmet_gates: list[dict[str, str]] = []
        for lvl in _level_order(data):
            if lvl == "none":
                continue
            if LEVEL_RANK_V2[lvl] <= LEVEL_RANK_V2[target]:
                for msg in unmet[lvl]:
                    unmet_gates.append({"level": lvl, "message": msg})
        if not _is_v2(data) and target == "L7":
            unmet_gates.append(
                {
                    "level": "L7",
                    "message": f"manifest uses {SCHEMA_V1}; migrate to {SCHEMA_V2} to evaluate L7",
                }
            )

        records.append(
            {
                "path": raw_path,
                "schema": data["schema"],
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
        has_frontend = any("playable_frontend" in rec["readiness"] for rec in records)
        if has_frontend:
            lines = [
                f"| Slug | Name | Claimed | Effective | Target ({target}) | Localization | Studio | ROM Hack | Native Port | Playable Frontend | Unmet Gates |",
                "| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |",
            ]
        else:
            lines = [
                f"| Slug | Name | Claimed | Effective | Target ({target}) | Localization | Studio | ROM Hack | Native Port | Unmet Gates |",
                "| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |",
            ]
        for rec in records:
            r = rec["readiness"]
            reached = (
                "met"
                if LEVEL_RANK_V2[rec["effective_level"]] >= LEVEL_RANK_V2[target]
                else f"{len(rec['unmet_gates'])} remaining"
            )
            row = (
                f"| `{rec['slug']}` | {_escape_md_cell(rec['name'])} | `{rec['claimed_level']}` "
                f"| `{rec['effective_level']}` | {reached} "
                f"| {'yes' if r['localization'] else 'no'} "
                f"| {'yes' if r['studio'] else 'no'} "
                f"| {'yes' if r['rom_hack'] else 'no'} "
                f"| {'yes' if r['native_port'] else 'no'} "
            )
            if has_frontend:
                pf = r.get("playable_frontend")
                row += f"| {'n/a' if pf is None else ('yes' if pf else 'no')} "
            row += f"| {len(rec['unmet_gates'])} |"
            lines.append(row)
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
        description="Manage Sozo lifting milestone manifests (sozo-lift-status/2 and legacy v1)."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_init = sub.add_parser("init", help="Create a starter lift-status manifest (default: v2).")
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
        "--schema",
        type=int,
        choices=(1, 2),
        default=2,
        help="Manifest schema version: 2 (default, L0-L7) or 1 (legacy, L0-L6).",
    )
    p_init.add_argument(
        "--target", choices=LEVEL_ORDER_V2, default="L6", help="Target level (default: L6)."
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
        "--target", choices=LEVEL_ORDER_V2, default="L6", help="Target level for gate gaps (default: L6)."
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
