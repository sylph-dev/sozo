#!/usr/bin/env python3
"""Compare reference and candidate frame traces for Sozo L5/L6 parity checks.

Implements:
  - ``sozo-parity-spec/1`` (tolerance & field rule specification)
  - ``sozo-parity-trace/1`` (JSONL per-frame traces)
  - ``sozo-parity-report/1`` (JSON parity verdict & diagnostics)

Uses Python 3 stdlib only. Exit codes: 0 PASS, 1 FAIL, 2 usage/parse error.
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

SPEC_SCHEMA = "sozo-parity-spec/1"
TRACE_SCHEMA = "sozo-parity-trace/1"
REPORT_SCHEMA = "sozo-parity-report/1"

ALLOWED_RULE_MODES = frozenset({"exact", "abs_tol", "wrap_mod", "bitmask", "ignore"})
ALLOWED_DEFAULT_MODES = frozenset({"exact", "abs_tol", "ignore"})

ALLOWED_SPEC_KEYS = frozenset(
    {
        "schema",
        "name",
        "description",
        "min_frames",
        "default_mode",
        "default_tol",
        "required_fields",
        "fields",
    }
)


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _is_number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def _display_path(raw: str) -> str:
    p = Path(raw)
    if p.is_absolute():
        return p.name
    return p.as_posix()


def _parse_mask(value: Any, field_name: str) -> int:
    if _is_strict_int(value) and value >= 0:
        return int(value)
    if isinstance(value, str):
        s = value.strip()
        try:
            parsed = int(s, 0)
        except ValueError as exc:
            raise ValueError(f"fields.{field_name}.mask is not a valid integer/hex mask: {value!r}") from exc
        if parsed < 0:
            raise ValueError(f"fields.{field_name}.mask must be non-negative")
        return parsed
    raise ValueError(f"fields.{field_name}.mask must be a non-negative integer or hex string")


@dataclass(frozen=True)
class FieldRule:
    mode: str
    tol: float = 0.0
    mod: float = 0.0
    mask: int = 0


@dataclass(frozen=True)
class ParitySpec:
    name: str
    description: str
    min_frames: int
    default_rule: FieldRule
    required_fields: tuple[str, ...]
    rules: dict[str, FieldRule]


def make_example_spec(name: str = "example-scene") -> dict[str, Any]:
    """Return a clean, starter ``sozo-parity-spec/1`` document."""
    return {
        "schema": SPEC_SCHEMA,
        "name": name,
        "description": "Compare core gameplay state fields against a golden emulator trace.",
        "min_frames": 60,
        "default_mode": "exact",
        "required_fields": [
            "player.x",
            "player.y",
            "game.mode",
        ],
        "fields": {
            "player.x": {"mode": "abs_tol", "tol": 0},
            "player.y": {"mode": "abs_tol", "tol": 0},
            "game.mode": {"mode": "exact"},
            "camera.angle": {"mode": "wrap_mod", "mod": 256, "tol": 1},
            "player.flags": {"mode": "bitmask", "mask": "0x0F"},
            "debug.tick_ms": {"mode": "ignore"},
        },
    }


def parse_spec(data: Any) -> ParitySpec:
    if not isinstance(data, dict):
        raise ValueError("spec root must be a JSON object")
    unknown = sorted(set(data.keys()) - ALLOWED_SPEC_KEYS)
    if unknown:
        raise ValueError(f"spec has unknown key(s): {', '.join(unknown)}")
    if data.get("schema") != SPEC_SCHEMA:
        raise ValueError(f"spec.schema must be {SPEC_SCHEMA!r} (got {data.get('schema')!r})")

    name = data.get("name", "unnamed")
    if not isinstance(name, str) or not name.strip():
        raise ValueError("spec.name must be a non-empty string")
    description = data.get("description", "")
    if not isinstance(description, str):
        raise ValueError("spec.description must be a string")

    min_frames = data.get("min_frames", 1)
    if not _is_strict_int(min_frames) or min_frames < 0:
        raise ValueError("spec.min_frames must be a non-negative integer")

    default_mode = data.get("default_mode", "exact")
    if not isinstance(default_mode, str) or default_mode not in ALLOWED_DEFAULT_MODES:
        raise ValueError(
            f"spec.default_mode must be one of {', '.join(sorted(ALLOWED_DEFAULT_MODES))}"
        )
    default_tol = 0.0
    if "default_tol" in data:
        dt = data["default_tol"]
        if not _is_number(dt) or dt < 0:
            raise ValueError("spec.default_tol must be a finite number >= 0")
        default_tol = float(dt)
    default_rule = FieldRule(mode=default_mode, tol=default_tol)

    req_raw = data.get("required_fields", [])
    if not isinstance(req_raw, list) or any(not isinstance(x, str) or not x for x in req_raw):
        raise ValueError("spec.required_fields must be a list of non-empty strings")

    fields_raw = data.get("fields", {})
    if not isinstance(fields_raw, dict):
        raise ValueError("spec.fields must be an object mapping field names to rule objects")

    rules: dict[str, FieldRule] = {}
    for fname, rule_obj in fields_raw.items():
        if not isinstance(fname, str) or not fname:
            raise ValueError("spec.fields keys must be non-empty strings")
        if not isinstance(rule_obj, dict):
            raise ValueError(f"spec.fields.{fname} must be an object")
        mode = rule_obj.get("mode")
        if not isinstance(mode, str) or mode not in ALLOWED_RULE_MODES:
            raise ValueError(
                f"spec.fields.{fname}.mode must be one of {', '.join(sorted(ALLOWED_RULE_MODES))}"
            )
        if mode == "exact":
            extra = set(rule_obj.keys()) - {"mode"}
            if extra:
                raise ValueError(f"spec.fields.{fname} (exact) has unexpected key(s): {sorted(extra)}")
            rules[fname] = FieldRule(mode="exact")
        elif mode == "ignore":
            extra = set(rule_obj.keys()) - {"mode"}
            if extra:
                raise ValueError(f"spec.fields.{fname} (ignore) has unexpected key(s): {sorted(extra)}")
            rules[fname] = FieldRule(mode="ignore")
        elif mode == "abs_tol":
            extra = set(rule_obj.keys()) - {"mode", "tol"}
            if extra:
                raise ValueError(f"spec.fields.{fname} (abs_tol) has unexpected key(s): {sorted(extra)}")
            tol = rule_obj.get("tol")
            if not _is_number(tol) or tol < 0:
                raise ValueError(f"spec.fields.{fname}.tol must be a finite number >= 0")
            rules[fname] = FieldRule(mode="abs_tol", tol=float(tol))
        elif mode == "wrap_mod":
            extra = set(rule_obj.keys()) - {"mode", "mod", "tol"}
            if extra:
                raise ValueError(f"spec.fields.{fname} (wrap_mod) has unexpected key(s): {sorted(extra)}")
            mod = rule_obj.get("mod")
            tol = rule_obj.get("tol", 0)
            if not _is_number(mod) or mod <= 0:
                raise ValueError(f"spec.fields.{fname}.mod must be a finite number > 0")
            if not _is_number(tol) or tol < 0:
                raise ValueError(f"spec.fields.{fname}.tol must be a finite number >= 0")
            rules[fname] = FieldRule(mode="wrap_mod", mod=float(mod), tol=float(tol))
        elif mode == "bitmask":
            extra = set(rule_obj.keys()) - {"mode", "mask"}
            if extra:
                raise ValueError(f"spec.fields.{fname} (bitmask) has unexpected key(s): {sorted(extra)}")
            if "mask" not in rule_obj:
                raise ValueError(f"spec.fields.{fname} (bitmask) requires 'mask'")
            rules[fname] = FieldRule(mode="bitmask", mask=_parse_mask(rule_obj["mask"], fname))

    return ParitySpec(
        name=name.strip(),
        description=description,
        min_frames=min_frames,
        default_rule=default_rule,
        required_fields=tuple(dict.fromkeys(req_raw)),
        rules=rules,
    )


def default_spec() -> ParitySpec:
    return ParitySpec(
        name="default",
        description="Default exact comparison on union of fields.",
        min_frames=1,
        default_rule=FieldRule(mode="exact"),
        required_fields=(),
        rules={},
    )


def _flatten_fields(
    obj: dict[str, Any],
    prefix: str,
    out: dict[str, Any],
    source_desc: str,
) -> None:
    for key, val in obj.items():
        if not isinstance(key, str) or not key:
            raise ValueError(f"{source_desc}: field key must be a non-empty string")
        full = f"{prefix}.{key}" if prefix else key
        if isinstance(val, dict):
            if not val:
                if full in out:
                    raise ValueError(f"{source_desc}: duplicate flattened field {full!r}")
                out[full] = {}
            else:
                _flatten_fields(val, full, out, source_desc)
        else:
            if full in out:
                raise ValueError(f"{source_desc}: duplicate flattened field {full!r}")
            out[full] = val


def load_trace(path: Path) -> dict[int, dict[str, Any]]:
    """Load a ``sozo-parity-trace/1`` JSONL file into ``{frame: flat_fields}``."""
    frames: dict[int, dict[str, Any]] = {}
    text = path.read_text(encoding="utf-8")
    for line_no, raw_line in enumerate(text.splitlines(), start=1):
        line = raw_line.strip()
        if not line:
            continue
        loc = f"{path}:{line_no}"
        try:
            obj = json.loads(line)
        except json.JSONDecodeError as exc:
            raise ValueError(f"{loc}: invalid JSON: {exc}") from exc
        if not isinstance(obj, dict):
            raise ValueError(f"{loc}: trace line must be a JSON object")
        if "schema" in obj and obj["schema"] != TRACE_SCHEMA:
            raise ValueError(
                f"{loc}: trace schema must be {TRACE_SCHEMA!r} (got {obj['schema']!r})"
            )
        frame = obj.get("frame")
        if not _is_strict_int(frame) or frame < 0:
            raise ValueError(f"{loc}: 'frame' must be a non-negative integer")
        if frame in frames:
            raise ValueError(f"{loc}: duplicate frame {frame}")
        fields_obj = obj.get("fields")
        if not isinstance(fields_obj, dict):
            raise ValueError(f"{loc}: 'fields' must be a JSON object")
        flat: dict[str, Any] = {}
        _flatten_fields(fields_obj, "", flat, loc)
        frames[frame] = flat
    return frames


def _same_exact(expected: Any, actual: Any) -> bool:
    if isinstance(expected, bool) or isinstance(actual, bool):
        return type(expected) is type(actual) and expected == actual
    if isinstance(expected, (int, float)) and isinstance(actual, (int, float)):
        if not (math.isfinite(expected) and math.isfinite(actual)):
            return False
        return expected == actual
    if isinstance(expected, list) and isinstance(actual, list):
        return len(expected) == len(actual) and all(
            _same_exact(a, b) for a, b in zip(expected, actual)
        )
    if isinstance(expected, dict) and isinstance(actual, dict):
        return expected.keys() == actual.keys() and all(
            _same_exact(expected[k], actual[k]) for k in expected
        )
    return type(expected) is type(actual) and expected == actual


def _compare_value(
    expected: Any,
    actual: Any,
    rule: FieldRule,
) -> tuple[bool, float | None, str | None]:
    """Return ``(matched, numeric_delta_or_none, failure_reason_or_none)``."""
    mode = rule.mode
    if mode == "ignore":
        return True, None, None
    if mode == "exact":
        delta: float | None = None
        if _is_number(expected) and _is_number(actual):
            delta = float(abs(actual - expected))
        if _same_exact(expected, actual):
            return True, delta, None
        return False, delta, f"expected {expected!r}, got {actual!r}"
    if mode == "abs_tol":
        if not (_is_number(expected) and _is_number(actual)):
            return False, None, f"abs_tol requires finite numbers (got {expected!r} vs {actual!r})"
        delta = float(abs(actual - expected))
        if delta <= rule.tol:
            return True, delta, None
        return False, delta, f"delta {delta:g} > tol {rule.tol:g}"
    if mode == "wrap_mod":
        if not (_is_number(expected) and _is_number(actual)):
            return False, None, f"wrap_mod requires finite numbers (got {expected!r} vs {actual!r})"
        raw = float((actual - expected) % rule.mod)
        delta = min(raw, rule.mod - raw)
        if delta <= rule.tol:
            return True, delta, None
        return False, delta, f"wrap delta {delta:g} (mod {rule.mod:g}) > tol {rule.tol:g}"
    if mode == "bitmask":
        if not (_is_strict_int(expected) and _is_strict_int(actual)):
            return False, None, f"bitmask requires integers (got {expected!r} vs {actual!r})"
        xor_val = (int(expected) & rule.mask) ^ (int(actual) & rule.mask)
        if xor_val == 0:
            return True, 0.0, None
        return (
            False,
            float(xor_val),
            f"masked diff 0x{xor_val:X} under mask 0x{rule.mask:X}",
        )
    return False, None, f"unsupported rule mode {mode!r}"


def compare_traces(
    ref_frames: dict[int, dict[str, Any]],
    cand_frames: dict[int, dict[str, Any]],
    spec: ParitySpec,
    *,
    ref_label: str = "reference.jsonl",
    cand_label: str = "candidate.jsonl",
    spec_label: str | None = None,
) -> dict[str, Any]:
    """Compare two loaded frame maps and return a ``sozo-parity-report/1`` dict."""
    all_frame_ids = sorted(set(ref_frames.keys()) | set(cand_frames.keys()))
    common_count = 0
    matched_count = 0
    mismatched_count = 0
    missing_in_cand: list[int] = []
    extra_in_cand: list[int] = []

    missing_required: dict[str, int] = {}
    stats: dict[str, dict[str, Any]] = {}
    first_divergence: dict[str, Any] | None = None

    def _stat_for(fname: str, mode: str) -> dict[str, Any]:
        entry = stats.get(fname)
        if entry is None:
            entry = {
                "mode": mode,
                "comparisons": 0,
                "mismatches": 0,
                "numeric_comparisons": 0,
                "delta_sum": 0.0,
                "max_delta": None,
            }
            stats[fname] = entry
        return entry

    def _record_divergence(
        frame: int,
        field: str,
        expected: Any,
        actual: Any,
        delta: float | None,
        reason: str,
    ) -> None:
        nonlocal first_divergence
        if first_divergence is None:
            first_divergence = {
                "frame": frame,
                "field": field,
                "expected": expected,
                "actual": actual,
                "delta": delta,
                "reason": reason,
            }

    for fid in all_frame_ids:
        in_ref = fid in ref_frames
        in_cand = fid in cand_frames
        if not in_cand:
            missing_in_cand.append(fid)
            mismatched_count += 1
            _record_divergence(fid, "<frame>", "present", "missing", None, "frame missing in candidate")
            continue
        if not in_ref:
            extra_in_cand.append(fid)
            mismatched_count += 1
            _record_divergence(fid, "<frame>", "missing", "present", None, "extra frame in candidate")
            continue

        common_count += 1
        rf = ref_frames[fid]
        cf = cand_frames[fid]
        frame_ok = True

        # Check required fields first in deterministic order.
        for req in spec.required_fields:
            r_has = req in rf
            c_has = req in cf
            if not r_has or not c_has:
                missing_required[req] = missing_required.get(req, 0) + 1
                frame_ok = False
                rule = spec.rules.get(req, spec.default_rule)
                st = _stat_for(req, rule.mode)
                st["comparisons"] += 1
                st["mismatches"] += 1
                if not r_has and not c_has:
                    reason = "required field missing in both reference and candidate"
                elif not r_has:
                    reason = "required field missing in reference"
                else:
                    reason = "required field missing in candidate"
                _record_divergence(
                    fid,
                    req,
                    rf.get(req, "<missing>"),
                    cf.get(req, "<missing>"),
                    None,
                    reason,
                )

        field_names = sorted(set(rf.keys()) | set(cf.keys()))
        for fname in field_names:
            rule = spec.rules.get(fname, spec.default_rule)
            if rule.mode == "ignore":
                continue
            r_has = fname in rf
            c_has = fname in cf
            if not r_has or not c_has:
                if fname in spec.required_fields:
                    continue  # Already recorded above.
                frame_ok = False
                st = _stat_for(fname, rule.mode)
                st["comparisons"] += 1
                st["mismatches"] += 1
                reason = "field missing in candidate" if r_has else "unexpected extra field in candidate"
                _record_divergence(
                    fid,
                    fname,
                    rf.get(fname, "<missing>"),
                    cf.get(fname, "<missing>"),
                    None,
                    reason,
                )
                continue

            st = _stat_for(fname, rule.mode)
            st["comparisons"] += 1
            exp_val = rf[fname]
            act_val = cf[fname]
            ok, delta, reason = _compare_value(exp_val, act_val, rule)
            if delta is not None:
                st["numeric_comparisons"] += 1
                st["delta_sum"] += delta
                if st["max_delta"] is None or delta > st["max_delta"]:
                    st["max_delta"] = delta
            if not ok:
                frame_ok = False
                st["mismatches"] += 1
                _record_divergence(
                    fid, fname, exp_val, act_val, delta, reason or "mismatch"
                )

        if frame_ok:
            matched_count += 1
        else:
            mismatched_count += 1

    min_frames_met = (
        len(ref_frames) >= spec.min_frames
        and len(cand_frames) >= spec.min_frames
        and common_count >= spec.min_frames
    )

    failure_reasons: list[str] = []
    if not min_frames_met:
        failure_reasons.append(
            f"min_frames not met: common={common_count}, ref={len(ref_frames)}, "
            f"cand={len(cand_frames)}, required>={spec.min_frames}"
        )
    if missing_in_cand:
        failure_reasons.append(f"{len(missing_in_cand)} frame(s) missing in candidate")
    if extra_in_cand:
        failure_reasons.append(f"{len(extra_in_cand)} extra frame(s) in candidate")
    if missing_required:
        failure_reasons.append(
            "missing required field(s): "
            + ", ".join(f"{k} ({v} frame(s))" for k, v in sorted(missing_required.items()))
        )
    if mismatched_count > 0:
        failure_reasons.append(f"{mismatched_count} of {len(all_frame_ids)} frame(s) mismatched")

    verdict = "PASS" if (min_frames_met and mismatched_count == 0 and not missing_required) else "FAIL"

    fields_report: dict[str, dict[str, Any]] = {}
    for fname in sorted(stats.keys()):
        st = stats[fname]
        nc = st["numeric_comparisons"]
        fields_report[fname] = {
            "mode": st["mode"],
            "comparisons": st["comparisons"],
            "mismatches": st["mismatches"],
            "max_delta": st["max_delta"],
            "mean_delta": round(st["delta_sum"] / nc, 6) if nc > 0 else None,
        }

    return {
        "schema": REPORT_SCHEMA,
        "verdict": verdict,
        "spec": {
            "name": spec.name,
            "min_frames": spec.min_frames,
            "default_mode": spec.default_rule.mode,
            "path": spec_label,
        },
        "reference": {
            "path": ref_label,
            "frames": len(ref_frames),
        },
        "candidate": {
            "path": cand_label,
            "frames": len(cand_frames),
        },
        "frames": {
            "total": len(all_frame_ids),
            "common": common_count,
            "matched": matched_count,
            "mismatched": mismatched_count,
            "missing_in_candidate": len(missing_in_cand),
            "extra_in_candidate": len(extra_in_cand),
            "min_frames": spec.min_frames,
            "min_frames_met": min_frames_met,
        },
        "missing_required_fields": dict(sorted(missing_required.items())),
        "fields": fields_report,
        "first_divergence": first_divergence,
        "failure_reasons": failure_reasons,
    }


def _fmt_delta(val: float | None) -> str:
    if val is None:
        return "-"
    return f"{val:g}"


def _format_text(report: dict[str, Any]) -> str:
    fr = report["frames"]
    lines = [
        f"Parity Diff: {report['verdict']} (spec={report['spec']['name']})",
        f"  reference: {report['reference']['path']} ({report['reference']['frames']} frames)",
        f"  candidate: {report['candidate']['path']} ({report['candidate']['frames']} frames)",
        f"  frames:    matched={fr['matched']} mismatched={fr['mismatched']} total={fr['total']} "
        f"(common={fr['common']}, missing={fr['missing_in_candidate']}, extra={fr['extra_in_candidate']})",
        f"  min_frames: {fr['min_frames']} ({'met' if fr['min_frames_met'] else 'NOT MET'})",
    ]
    if report["missing_required_fields"]:
        items = ", ".join(
            f"{k}={v}" for k, v in report["missing_required_fields"].items()
        )
        lines.append(f"  missing_required_fields: {items}")
    div = report["first_divergence"]
    if div is not None:
        lines.append(
            f"  first_divergence: frame={div['frame']} field={div['field']} "
            f"expected={div['expected']!r} actual={div['actual']!r} "
            f"delta={_fmt_delta(div['delta'])} ({div['reason']})"
        )
    if report["fields"]:
        lines.append("  fields:")
        for fname, info in report["fields"].items():
            lines.append(
                f"    {fname:<24} mode={info['mode']:<8} cmp={info['comparisons']:<5} "
                f"mismatch={info['mismatches']:<5} max_delta={_fmt_delta(info['max_delta']):<10} "
                f"mean_delta={_fmt_delta(info['mean_delta'])}"
            )
    if report["failure_reasons"]:
        lines.append("  failures:")
        for reason in report["failure_reasons"]:
            lines.append(f"    - {reason}")
    return "\n".join(lines)


def _format_markdown(report: dict[str, Any]) -> str:
    fr = report["frames"]
    lines = [
        f"## Parity Diff: `{report['verdict']}` (`{report['spec']['name']}`)",
        "",
        "| Metric | Value |",
        "| :--- | :--- |",
        f"| Verdict | `{report['verdict']}` |",
        f"| Reference | `{report['reference']['path']}` ({report['reference']['frames']} frames) |",
        f"| Candidate | `{report['candidate']['path']}` ({report['candidate']['frames']} frames) |",
        f"| Frames (matched / mismatched / total) | `{fr['matched']} / {fr['mismatched']} / {fr['total']}` |",
        f"| Min frames | `{fr['min_frames']}` ({'met' if fr['min_frames_met'] else 'NOT MET'}) |",
    ]
    div = report["first_divergence"]
    if div is not None:
        lines.append(
            f"| First divergence | frame `{div['frame']}`, `{div['field']}`: "
            f"expected `{div['expected']!r}`, actual `{div['actual']!r}` "
            f"(delta `{_fmt_delta(div['delta'])}`) |"
        )
    if report["fields"]:
        lines += [
            "",
            "| Field | Mode | Comparisons | Mismatches | Max Delta | Mean Delta |",
            "| :--- | :--- | ---: | ---: | ---: | ---: |",
        ]
        for fname, info in report["fields"].items():
            lines.append(
                f"| `{fname}` | `{info['mode']}` | {info['comparisons']} "
                f"| {info['mismatches']} | {_fmt_delta(info['max_delta'])} "
                f"| {_fmt_delta(info['mean_delta'])} |"
            )
    if report["failure_reasons"]:
        lines += ["", "### Failure Reasons", ""]
        for reason in report["failure_reasons"]:
            lines.append(f"- {reason}")
    return "\n".join(lines)


def _cmd_init_spec(args: argparse.Namespace) -> int:
    payload = json.dumps(make_example_spec(name=args.name), indent=2) + "\n"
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


def _cmd_diff(args: argparse.Namespace) -> int:
    try:
        if args.spec:
            spec_raw = json.loads(Path(args.spec).read_text(encoding="utf-8"))
            spec = parse_spec(spec_raw)
            spec_label: str | None = _display_path(args.spec)
        else:
            spec = default_spec()
            spec_label = None
        ref_frames = load_trace(Path(args.reference))
        cand_frames = load_trace(Path(args.candidate))
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    report = compare_traces(
        ref_frames,
        cand_frames,
        spec,
        ref_label=_display_path(args.reference),
        cand_label=_display_path(args.candidate),
        spec_label=spec_label,
    )

    if args.out:
        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    if args.format == "json":
        sys.stdout.write(json.dumps(report, indent=2) + "\n")
    elif args.format == "markdown":
        sys.stdout.write(_format_markdown(report) + "\n")
    else:
        sys.stdout.write(_format_text(report) + "\n")

    return 0 if report["verdict"] == "PASS" else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Compare reference and candidate JSONL frame traces (sozo-parity-trace/1). "
        "Defaults to the 'diff' subcommand when invoked directly with flags."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_diff = sub.add_parser("diff", help="Diff a candidate trace against a reference trace.")
    p_diff.add_argument("--reference", required=True, help="Golden reference trace JSONL.")
    p_diff.add_argument("--candidate", required=True, help="Candidate runtime trace JSONL.")
    p_diff.add_argument("--spec", default=None, help="Optional sozo-parity-spec/1 JSON file.")
    p_diff.add_argument("--out", default=None, help="Optional output path for sozo-parity-report/1 JSON.")
    p_diff.add_argument(
        "--format",
        choices=("text", "markdown", "json"),
        default="text",
        help="Stdout summary format (default: text).",
    )
    p_diff.set_defaults(func=_cmd_diff)

    p_init = sub.add_parser("init-spec", help="Emit an example sozo-parity-spec/1 JSON file.")
    p_init.add_argument("--out", default=None, help="Output JSON path (default: stdout).")
    p_init.add_argument("--name", default="example-scene", help="Scenario name in the spec.")
    p_init.add_argument("--force", action="store_true", help="Overwrite existing output file.")
    p_init.set_defaults(func=_cmd_init_spec)

    return parser


def main(argv: list[str] | None = None) -> int:
    raw_argv = list(sys.argv[1:] if argv is None else argv)
    if raw_argv and raw_argv[0].startswith("-") and raw_argv[0] not in ("-h", "--help"):
        raw_argv = ["diff"] + raw_argv
    parser = build_parser()
    args = parser.parse_args(raw_argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
