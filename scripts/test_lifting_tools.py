"""Unit tests for Sozo's L0-L6 lifting milestone scripts.

All fixtures are strictly synthetic and created inside temporary directories.
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import kb_audit  # noqa: E402
import lift_status  # noqa: E402
import parity_diff  # noqa: E402


def _run_script(name: str, *args: str, cwd: Path | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPTS_DIR / name), *args],
        cwd=str(cwd) if cwd else None,
        text=True,
        capture_output=True,
        check=False,
    )


def _write_json(path: Path, payload: object) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    return path


def _write_jsonl(path: Path, rows: list[object]) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        "\n".join(json.dumps(r) for r in rows) + ("\n" if rows else ""),
        encoding="utf-8",
    )
    return path


def _make_full_l6_manifest(slug: str = "demo_rpg") -> dict:
    m = lift_status.make_initial_manifest(
        slug,
        "Demo RPG",
        mapper="HiROM",
        rom_size_bytes=0x200000,
        revisions=[f"{slug}-1.0"],
        updated="2026-06-01",
    )
    m["claimed_level"] = "L6"
    m["vm_ownership"] = {
        "owns": ["dialogue text flow", "flag checks", "branch prompts"],
        "does_not_own": ["actor AI", "collision math", "combat RNG"],
        "notes": "Script VM handles dialogue and event prompts; physics/AI stay in 65C816.",
        "hook_catalog": "docs/vm-hooks.md",
    }
    m["evidence"] = {
        "roundtrip": ["docs/roundtrip.md"],
        "shuffle_lockstep": ["docs/shuffle.md"],
        "engine_probes": ["docs/probes.md"],
        "parity_reports": ["parity/scene.report.json"],
        "kb_audit": "docs/kb-audit.json",
        "notes": "All checks passing.",
    }
    for key in lift_status.SUBSYSTEM_KEYS:
        m["subsystems"][key]["status"] = "verified"
    m["subsystems"]["tables"]["status"] = "relocatable"
    m["subsystems"]["text"]["status"] = "relocatable"
    m["subsystems"]["lore"]["status"] = "opaque"  # Optional for L1-L6
    m["subsystems"]["maps"]["status"] = "relocatable"
    m["subsystems"]["tiles"]["status"] = "relocatable"
    m["subsystems"]["sprites"]["status"] = "relocatable"
    m["subsystems"]["audio"]["status"] = "relocatable"
    return m


def _materialize_evidence(root: Path, *, parity_verdict: str = "PASS") -> None:
    for rel in (
        "docs/roundtrip.md",
        "docs/shuffle.md",
        "docs/probes.md",
        "docs/vm-hooks.md",
        "docs/kb-audit.json",
    ):
        p = root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text("ok\n", encoding="utf-8")
    _write_json(
        root / "parity/scene.report.json",
        {
            "schema": "sozo-parity-report/1",
            "verdict": parity_verdict,
        },
    )


class LiftStatusTests(unittest.TestCase):
    def test_init_stdout_and_file_force(self) -> None:
        res = _run_script("lift_status.py", "init", "--slug", "alpha_quest", "--name", "Alpha Quest")
        self.assertEqual(res.returncode, 0, res.stderr)
        data = json.loads(res.stdout)
        self.assertEqual(data["schema"], "sozo-lift-status/1")
        self.assertEqual(data["claimed_level"], "none")
        self.assertEqual(set(data["subsystems"].keys()), set(lift_status.SUBSYSTEM_KEYS))

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "lift-status.json"
            r1 = _run_script(
                "lift_status.py",
                "init",
                "--slug",
                "alpha_quest",
                "--name",
                "Alpha Quest",
                "--out",
                str(out),
            )
            self.assertEqual(r1.returncode, 0, r1.stderr)
            self.assertTrue(out.is_file())

            # Refuses overwrite without --force.
            r2 = _run_script(
                "lift_status.py",
                "init",
                "--slug",
                "alpha_quest",
                "--name",
                "Alpha Quest 2",
                "--out",
                str(out),
            )
            self.assertEqual(r2.returncode, 1)

            # Overwrites with --force.
            r3 = _run_script(
                "lift_status.py",
                "init",
                "--slug",
                "alpha_quest",
                "--name",
                "Alpha Quest 2",
                "--out",
                str(out),
                "--force",
            )
            self.assertEqual(r3.returncode, 0, r3.stderr)
            self.assertEqual(json.loads(out.read_text(encoding="utf-8"))["name"], "Alpha Quest 2")

            # Starter manifest validates cleanly (including --strict).
            rv = _run_script("lift_status.py", "validate", str(out), "--strict")
            self.assertEqual(rv.returncode, 0, rv.stderr)

    def test_schema_rejections(self) -> None:
        base = lift_status.make_initial_manifest("demo_rpg", "Demo RPG")
        cases: list[tuple[str, dict]] = []

        bad_schema = json.loads(json.dumps(base))
        bad_schema["schema"] = "sozo-lift-status/999"
        cases.append(("bad schema", bad_schema))

        bad_slug = json.loads(json.dumps(base))
        bad_slug["slug"] = "BadSlug!"
        cases.append(("bad slug", bad_slug))

        bad_level = json.loads(json.dumps(base))
        bad_level["claimed_level"] = "L9"
        cases.append(("bad level", bad_level))

        missing_sub = json.loads(json.dumps(base))
        del missing_sub["subsystems"]["combat"]
        cases.append(("missing subsystem", missing_sub))

        extra_sub = json.loads(json.dumps(base))
        extra_sub["subsystems"]["mystery"] = {"status": "opaque", "owner": "rom_data"}
        cases.append(("extra subsystem", extra_sub))

        bad_status = json.loads(json.dumps(base))
        bad_status["subsystems"]["tables"]["status"] = "done"
        cases.append(("bad status", bad_status))

        bad_owner = json.loads(json.dumps(base))
        bad_owner["subsystems"]["tables"]["owner"] = "unknown"
        cases.append(("bad owner", bad_owner))

        na_owner_active = json.loads(json.dumps(base))
        na_owner_active["subsystems"]["tables"]["status"] = "decoded"
        na_owner_active["subsystems"]["tables"]["owner"] = "n/a"
        cases.append(("n/a owner with active status", na_owner_active))

        abs_ev = json.loads(json.dumps(base))
        abs_ev["evidence"]["roundtrip"] = ["/etc/passwd"]
        cases.append(("absolute evidence path", abs_ev))

        traversal_ev = json.loads(json.dumps(base))
        traversal_ev["evidence"]["roundtrip"] = ["../outside.md"]
        cases.append(("traversal evidence path", traversal_ev))

        bool_size = json.loads(json.dumps(base))
        bool_size["rom_profile"]["rom_size_bytes"] = True
        cases.append(("bool rom_size_bytes", bool_size))

        with tempfile.TemporaryDirectory() as tmp:
            for label, doc in cases:
                with self.subTest(label=label):
                    p = _write_json(Path(tmp) / f"{label.replace(' ', '_').replace('/', '_')}.json", doc)
                    res = _run_script("lift_status.py", "validate", str(p))
                    self.assertEqual(res.returncode, 1, f"Expected failure for {label}")

    def test_monotonic_ladder_and_strict_mode(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            m = _make_full_l6_manifest()
            mp = _write_json(root / "lift-status.json", m)

            # Non-strict passes without evidence files on disk.
            r_ns = _run_script("lift_status.py", "validate", str(mp))
            self.assertEqual(r_ns.returncode, 0, r_ns.stderr)

            # Strict fails when evidence files are missing.
            r_s_miss = _run_script("lift_status.py", "validate", str(mp), "--strict")
            self.assertEqual(r_s_miss.returncode, 1)

            # Strict fails when parity report verdict is FAIL.
            _materialize_evidence(root, parity_verdict="FAIL")
            r_s_fail = _run_script("lift_status.py", "validate", str(mp), "--strict")
            self.assertEqual(r_s_fail.returncode, 1)
            self.assertIn("FAIL", r_s_fail.stderr)

            # Strict passes when parity report verdict is PASS.
            _materialize_evidence(root, parity_verdict="PASS")
            r_s_ok = _run_script("lift_status.py", "validate", str(mp), "--strict")
            self.assertEqual(r_s_ok.returncode, 0, r_s_ok.stderr)

            # Breaking L3b vm_ownership caps effective level at L3a.
            broken_vm = json.loads(json.dumps(m))
            broken_vm["vm_ownership"]["does_not_own"] = []
            _write_json(root / "broken_vm.json", broken_vm)
            r_vm = _run_script("lift_status.py", "validate", str(root / "broken_vm.json"))
            self.assertEqual(r_vm.returncode, 1)
            self.assertIn("effective level 'L3a'", r_vm.stderr)

            # Conservative claim (claimed L2a when effective L6) passes.
            conservative = json.loads(json.dumps(m))
            conservative["claimed_level"] = "L2a"
            _write_json(root / "conservative.json", conservative)
            r_con = _run_script("lift_status.py", "validate", str(root / "conservative.json"))
            self.assertEqual(r_con.returncode, 0, r_con.stderr)
            self.assertIn("qualifies for L6", r_con.stdout)

            # engine_code cannot be n/a for L5.
            no_engine = json.loads(json.dumps(m))
            no_engine["subsystems"]["engine_code"] = {"status": "n/a", "owner": "n/a"}
            _write_json(root / "no_engine.json", no_engine)
            r_eng = _run_script("lift_status.py", "validate", str(root / "no_engine.json"))
            self.assertEqual(r_eng.returncode, 1)
            self.assertIn("effective level 'L4'", r_eng.stderr)

            # Missing engine_probes drops L5 -> L4.
            no_probes = json.loads(json.dumps(m))
            no_probes["evidence"]["engine_probes"] = []
            _write_json(root / "no_probes.json", no_probes)
            r_pr = _run_script("lift_status.py", "validate", str(root / "no_probes.json"))
            self.assertEqual(r_pr.returncode, 1)
            self.assertIn("engine_probes", r_pr.stderr)

            # dialogue_vm == n/a still passes L3b if notes explain absence of VM.
            no_vm = json.loads(json.dumps(m))
            no_vm["subsystems"]["dialogue_vm"] = {"status": "n/a", "owner": "n/a"}
            no_vm["vm_ownership"] = {"owns": [], "does_not_own": [], "notes": "No script VM; all native."}
            _write_json(root / "no_vm.json", no_vm)
            r_nvm = _run_script("lift_status.py", "validate", str(root / "no_vm.json"))
            self.assertEqual(r_nvm.returncode, 0, r_nvm.stderr)

    def test_summary_readiness_and_formats(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # L1 manifest with editable text -> localization ready only.
            m_l1 = lift_status.make_initial_manifest(
                "loc_game", "Loc Game", mapper="LoROM", rom_size_bytes=0x80000, revisions=["1.0"]
            )
            m_l1["evidence"]["roundtrip"] = ["rt.md"]
            m_l1["subsystems"]["tables"]["status"] = "decoded"
            m_l1["subsystems"]["text"]["status"] = "editable"
            m_l1["claimed_level"] = "L1"
            p1 = _write_json(root / "l1.json", m_l1)

            # L6 manifest -> all readiness flags true.
            p2 = _write_json(root / "l6.json", _make_full_l6_manifest("port_game"))

            rj = _run_script("lift_status.py", "summary", str(p1), str(p2), "--target", "L5", "--format", "json")
            self.assertEqual(rj.returncode, 0, rj.stderr)
            payload = json.loads(rj.stdout)
            self.assertEqual(payload["schema"], "sozo-lift-summary/1")
            r1, r2 = payload["manifests"]
            self.assertEqual(r1["effective_level"], "L1")
            self.assertEqual(
                r1["readiness"],
                {"localization": True, "studio": False, "rom_hack": False, "native_port": False},
            )
            self.assertTrue(any(g["level"] == "L2a" for g in r1["unmet_gates"]))
            self.assertEqual(r2["effective_level"], "L6")
            self.assertEqual(r2["unmet_gates"], [])
            self.assertTrue(all(r2["readiness"].values()))

            for fmt in ("text", "markdown"):
                rf = _run_script("lift_status.py", "summary", str(p1), "--format", fmt)
                self.assertEqual(rf.returncode, 0, rf.stderr)
                self.assertIn("loc_game", rf.stdout)

    def test_render_update_and_check_readme(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            m = lift_status.make_initial_manifest("render_game", "Render Game")
            mp = _write_json(root / "lift-status.json", m)
            readme = root / "README.md"
            readme.write_text(
                "# Title\n\n<!-- sozo:lift-status:start -->\nstale\n<!-- sozo:lift-status:end -->\n\nFooter\n",
                encoding="utf-8",
            )

            # Check fails on stale block.
            rc1 = _run_script("lift_status.py", "render", str(mp), "--check-readme", str(readme))
            self.assertEqual(rc1.returncode, 1)

            # Update syncs it cleanly while preserving surrounding text.
            ru = _run_script("lift_status.py", "render", str(mp), "--update-readme", str(readme))
            self.assertEqual(ru.returncode, 0, ru.stderr)
            text = readme.read_text(encoding="utf-8")
            self.assertIn("# Title", text)
            self.assertIn("Footer", text)
            self.assertIn("`engine_code`", text)

            # Check now passes.
            rc2 = _run_script("lift_status.py", "render", str(mp), "--check-readme", str(readme))
            self.assertEqual(rc2.returncode, 0, rc2.stderr)

            # Missing markers fail.
            no_mark = root / "NO_MARK.md"
            no_mark.write_text("# No markers\n", encoding="utf-8")
            rm = _run_script("lift_status.py", "render", str(mp), "--check-readme", str(no_mark))
            self.assertEqual(rm.returncode, 1)


class KbAuditTests(unittest.TestCase):
    def _build_synthetic_kb(self, root: Path) -> Path:
        kb = root / "kb_sample"
        (kb / "world").mkdir(parents=True)
        (kb / "code").mkdir(parents=True)
        (kb / "state").mkdir(parents=True)
        (kb / "states").mkdir(parents=True)

        (kb / "game.toml").write_text(
            'schema_version = 1\n\n[rom]\nslug = "sample-hi"\ntitle = "SAMPLE HIROM"\nmapper = "HiROM"\n',
            encoding="utf-8",
        )
        # 2 banks of 64 KiB = 131072 bytes (0x20000).
        # Region 1: 0x00000..0x07FFF (32768 B) CODE manual
        # Region 2: 0x07F00..0x080FF (512 B) DATA overlap of 256 B with Region 1!
        # Region 3: 0x10000..0x1FFFF (65536 B) PADDING
        (kb / "world" / "rom_map.toml").write_text(
            """# Regions
[[regions]]
start_offset = "0x000000"
end_offset = "0x007FFF"
snes_span = "C0:0000..C0:7FFF"
kind = "CODE"
role = "engine"
custom_label = "Core Bank 0"
status = "manual"

[[regions]]
start_offset = "0x007F00"
end_offset = "0x0080FF"
kind = "CPU_DATA"
role = "tables"
status = "confirmed"

[[regions]]
start_offset = 0x10000
end_offset = 0x1FFFF
kind = "PADDING"
""",
            encoding="utf-8",
        )

        cdl = bytearray(0x20000)
        # Executed run A: 0x00100..0x0013F (64 B) — covered by entry-only routine at C0:0100
        for i in range(0x100, 0x140):
            cdl[i] = kb_audit.CDL_EXEC_OPCODE if i % 2 == 0 else kb_audit.CDL_EXEC_OPERAND
        # Executed run B: 0x00200..0x0027F (128 B) — unannotated (largest)
        for i in range(0x200, 0x280):
            cdl[i] = kb_audit.CDL_EXEC_OPCODE
        # Executed run C: 0x00300..0x0035F (96 B) — first 32 B covered by explicit routine span -> 64 B left unannotated
        for i in range(0x300, 0x360):
            cdl[i] = kb_audit.CDL_EXEC_OPCODE
        # Executed run D: 0x00400..0x0040F (16 B) — unannotated (smallest)
        for i in range(0x400, 0x410):
            cdl[i] = kb_audit.CDL_EXEC_OPERAND
        # Data / DMA / APU bytes
        cdl[0x08000] = kb_audit.CDL_READ_DATA
        cdl[0x08001] = kb_audit.CDL_DMA_SOURCE
        cdl[0x08002] = kb_audit.CDL_APU_SOURCE
        (kb / "world" / "cdl.bin").write_bytes(bytes(cdl))

        (kb / "code" / "routines.toml").write_text(
            """[[routines]]
address = "rom:c00100"
name = "main_tick"
status = "confirmed"
reads = ["wram:000010"]

[[routines]]
address = "$C0:0300"
name = "helper_init"
status = "hypothesis"
size = 32

[[routines]]
address = "rom:c09000"
name = "unused_stub"
status = "refuted"
""",
            encoding="utf-8",
        )

        (kb / "state" / "memory.toml").write_text(
            """[[symbols]]
address = "wram:000010"
name = "player.x"
type = "u16"
status = "confirmed"
confidence = 1.00

[[symbols]]
address = "wram:000100"
name = "actors"
type = "struct[4x8]"
count = 4
stride = 8
fields = { active = "0:u8", x = "2:u16" }
status = "hypothesis"
""",
            encoding="utf-8",
        )

        (kb / "states" / "01_boot.state").write_bytes(b"state1")
        (kb / "states" / "02_field.state").write_bytes(b"state2")
        (kb / "states" / "state_tree.toml").write_text(
            '[[states]]\nslot = "01_boot"\nframe = 10\n', encoding="utf-8"
        )
        return kb

    def test_missing_rom_map_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            res = _run_script("kb_audit.py", "--kb-dir", tmp)
            self.assertEqual(res.returncode, 1)

    def test_full_kb_audit_and_formats(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            kb = self._build_synthetic_kb(root)
            out_json = root / "audit.json"
            res = _run_script(
                "kb_audit.py",
                "--kb-dir",
                str(kb),
                "--top",
                "2",
                "--format",
                "json",
                "--out",
                str(out_json),
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(report["schema"], "sozo-kb-audit/1")
            self.assertEqual(report["mapper"], "HiROM")
            self.assertEqual(report["rom_size_bytes"], 0x20000)
            self.assertEqual(report["bank_count"], 2)

            # Overlap of 256 B detected; merged active = 0x0000..0x80FF = 33024 B (not double counted).
            self.assertEqual(report["regions"]["overlap_pairs"], 1)
            self.assertEqual(report["regions"]["overlap_bytes"], 256)
            cov = report["coverage"]
            self.assertEqual(cov["padding_bytes"], 0x10000)
            self.assertEqual(cov["active_rom_bytes"], 0x10000)
            self.assertEqual(cov["mapped_active_bytes"], 0x8100)
            self.assertEqual(cov["unmapped_active_bytes"], 0x10000 - 0x8100)
            self.assertEqual(cov["manual_mapped_bytes"], 0x8000)
            self.assertIn("CODE", report["by_kind"])
            self.assertIn("engine", report["by_role"])

            # CDL stats: 64 + 128 + 96 + 16 = 304 exec bytes.
            cdl = report["cdl"]
            self.assertTrue(cdl["present"])
            self.assertEqual(cdl["exec_bytes"], 304)
            self.assertEqual(cdl["explicit_routine_exec_bytes"], 32)
            self.assertEqual(cdl["exec_runs_with_routine"], 1)
            self.assertEqual(cdl["exec_runs_with_routine_bytes"], 64)
            self.assertEqual(cdl["exec_runs_unannotated"], 3)
            self.assertEqual(cdl["exec_runs_unannotated_bytes"], 128 + 64 + 16)
            self.assertEqual(cdl["routines_hitting_exec"], 2)
            self.assertEqual(cdl["confirmed_routines_hitting_exec"], 1)
            self.assertEqual(cdl["hypothesis_routines_hitting_exec"], 1)
            self.assertEqual(cdl["read_data_bytes"], 1)
            self.assertEqual(cdl["dma_source_bytes"], 1)
            self.assertEqual(cdl["apu_source_bytes"], 1)

            # Top 2 unannotated runs: 128 B at 0x200, then 64 B at 0x320.
            top = cdl["top_unannotated_runs"]
            self.assertEqual(len(top), 2)
            self.assertEqual((top[0]["start"], top[0]["size"]), (0x200, 128))
            self.assertEqual((top[1]["start"], top[1]["size"]), (0x320, 64))

            self.assertEqual(report["routines"]["confirmed"], 1)
            self.assertEqual(report["routines"]["hypothesis"], 1)
            self.assertEqual(report["routines"]["refuted"], 1)
            self.assertEqual(report["memory"]["confirmed"], 1)
            self.assertEqual(report["memory"]["hypothesis"], 1)
            self.assertEqual(report["states"]["checkpoint_count"], 2)
            self.assertEqual(report["states"]["state_tree_entries"], 1)

            for fmt in ("text", "markdown"):
                rf = _run_script("kb_audit.py", "--kb-dir", str(kb), "--format", fmt)
                self.assertEqual(rf.returncode, 0, rf.stderr)
                self.assertIn("sample-hi", rf.stdout)

    def test_lorom_and_cdl_mirror_folding(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            kb = Path(tmp) / "kb_lo"
            (kb / "world").mkdir(parents=True)
            (kb / "code").mkdir(parents=True)
            (kb / "game.toml").write_text('[rom]\nmapper = "LoROM"\n', encoding="utf-8")
            (kb / "world" / "rom_map.toml").write_text(
                '[[regions]]\nstart_offset = "0x000000"\nend_offset = "0x007FFF"\nkind = "CODE"\n',
                encoding="utf-8",
            )
            # Physical size 0x18000 (96 KiB), legacy power-of-two cdl.bin 0x20000 (128 KiB).
            # Mirror step duplicates [0x10000..0x17FFF] to [0x18000..0x1FFFF].
            cdl = bytearray(0x20000)
            cdl[0x00010] = kb_audit.CDL_EXEC_OPCODE
            cdl[0x18005] = kb_audit.CDL_EXEC_OPCODE  # folds to 0x10005
            (kb / "world" / "cdl.bin").write_bytes(bytes(cdl))
            # LoROM $00:8010 -> physical 0x00010
            (kb / "code" / "routines.toml").write_text(
                '[[routines]]\naddress = "rom:008010"\nname = "reset_vec"\nstatus = "confirmed"\n',
                encoding="utf-8",
            )
            report = kb_audit.audit_kb(kb, rom_size_override=0x18000, bank_size=0x8000)
            self.assertEqual(report["cdl"]["folded_mirror_bytes"], 1)
            self.assertEqual(report["cdl"]["exec_bytes"], 2)
            self.assertEqual(report["cdl"]["routines_hitting_exec"], 1)
            self.assertEqual(report["cdl"]["top_unannotated_runs"][0]["start"], 0x10005)
            self.assertEqual(report["cdl"]["top_unannotated_runs"][0]["snes_start"], "02:8005")

    def test_fallback_toml_parser_matches_stdlib(self) -> None:
        if kb_audit.tomllib is None:
            self.skipTest("tomllib not available")
        with tempfile.TemporaryDirectory() as tmp:
            kb = self._build_synthetic_kb(Path(tmp))
            for rel in (
                "game.toml",
                "world/rom_map.toml",
                "code/routines.toml",
                "state/memory.toml",
                "states/state_tree.toml",
            ):
                text = (kb / rel).read_text(encoding="utf-8")
                expected = kb_audit.tomllib.loads(text)
                actual = kb_audit._parse_toml_fallback(text)
                self.assertEqual(actual, expected, f"Mismatch on {rel}")


class ParityDiffTests(unittest.TestCase):
    def test_init_spec_and_default_exact_diff(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sp = root / "spec.json"
            ri = _run_script("parity_diff.py", "init-spec", "--out", str(sp))
            self.assertEqual(ri.returncode, 0, ri.stderr)
            parity_diff.parse_spec(json.loads(sp.read_text(encoding="utf-8")))

            ref = _write_jsonl(
                root / "ref.jsonl",
                [
                    {"schema": "sozo-parity-trace/1", "frame": 0, "fields": {"a": 1, "flag": True}},
                    {"frame": 1, "fields": {"a": 2, "flag": False}},
                ],
            )
            cand_ok = _write_jsonl(
                root / "cand_ok.jsonl",
                [
                    {"frame": 1, "fields": {"a": 2, "flag": False}},  # unsorted ok
                    {"frame": 0, "fields": {"a": 1, "flag": True}},
                ],
            )
            # Implicit default subcommand (no 'diff' token) and no --spec.
            r_ok = _run_script("parity_diff.py", "--reference", str(ref), "--candidate", str(cand_ok))
            self.assertEqual(r_ok.returncode, 0, r_ok.stderr)
            self.assertIn("PASS", r_ok.stdout)

            # Bool vs int must FAIL exact comparison.
            cand_bool = _write_jsonl(
                root / "cand_bool.jsonl",
                [
                    {"frame": 0, "fields": {"a": 1, "flag": 1}},
                    {"frame": 1, "fields": {"a": 2, "flag": False}},
                ],
            )
            r_fail = _run_script("parity_diff.py", "diff", "--reference", str(ref), "--candidate", str(cand_bool))
            self.assertEqual(r_fail.returncode, 1)

    def test_all_rules_and_divergence_report(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            spec = {
                "schema": "sozo-parity-spec/1",
                "name": "rules-test",
                "min_frames": 2,
                "default_mode": "exact",
                "required_fields": ["player.x", "player.flags"],
                "fields": {
                    "player.x": {"mode": "abs_tol", "tol": 2},
                    "camera.angle": {"mode": "wrap_mod", "mod": 256, "tol": 1},
                    "player.flags": {"mode": "bitmask", "mask": "0x0F"},
                    "debug.ms": {"mode": "ignore"},
                },
            }
            sp = _write_json(root / "spec.json", spec)
            ref = _write_jsonl(
                root / "ref.jsonl",
                [
                    {
                        "frame": 0,
                        "fields": {"player": {"x": 10, "flags": 0xF3}, "camera": {"angle": 255}, "debug": {"ms": 1.2}},
                    },
                    {
                        "frame": 1,
                        "fields": {"player": {"x": 12, "flags": 0xA5}, "camera": {"angle": 0}, "debug": {"ms": 1.5}},
                    },
                ],
            )
            cand_pass = _write_jsonl(
                root / "cand_pass.jsonl",
                [
                    {
                        "frame": 0,
                        "fields": {"player": {"x": 12, "flags": 0x13}, "camera": {"angle": 0}, "debug": {"ms": 99.0}},
                    },
                    {
                        "frame": 1,
                        "fields": {"player": {"x": 11, "flags": 0x25}, "camera": {"angle": 255}, "debug": {"ms": 0.1}},
                    },
                ],
            )
            rep_path = root / "report.json"
            rp = _run_script(
                "parity_diff.py",
                "diff",
                "--reference",
                str(ref),
                "--candidate",
                str(cand_pass),
                "--spec",
                str(sp),
                "--out",
                str(rep_path),
                "--format",
                "markdown",
            )
            self.assertEqual(rp.returncode, 0, rp.stderr)
            rep = json.loads(rep_path.read_text(encoding="utf-8"))
            self.assertEqual(rep["schema"], "sozo-parity-report/1")
            self.assertEqual(rep["verdict"], "PASS")
            self.assertIsNone(rep["first_divergence"])
            self.assertEqual(rep["fields"]["player.x"]["max_delta"], 2.0)
            self.assertEqual(rep["fields"]["player.x"]["mean_delta"], 1.5)
            self.assertEqual(rep["fields"]["camera.angle"]["max_delta"], 1.0)
            self.assertNotIn("debug.ms", rep["fields"])

            # Divergence on frame 1 (player.flags low nibble differs + missing player.x on frame 2).
            cand_fail = _write_jsonl(
                root / "cand_fail.jsonl",
                [
                    {
                        "frame": 0,
                        "fields": {"player": {"x": 10, "flags": 0x03}, "camera": {"angle": 255}},
                    },
                    {
                        "frame": 1,
                        "fields": {"player": {"x": 12, "flags": 0x06}, "camera": {"angle": 0}},
                    },
                ],
            )
            rf = _run_script(
                "parity_diff.py",
                "diff",
                "--reference",
                str(ref),
                "--candidate",
                str(cand_fail),
                "--spec",
                str(sp),
                "--format",
                "json",
            )
            self.assertEqual(rf.returncode, 1)
            frep = json.loads(rf.stdout)
            self.assertEqual(frep["verdict"], "FAIL")
            self.assertEqual(frep["first_divergence"]["frame"], 1)
            self.assertEqual(frep["first_divergence"]["field"], "player.flags")

    def test_min_frames_missing_required_and_errors(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            spec = _write_json(
                root / "spec.json",
                {
                    "schema": "sozo-parity-spec/1",
                    "min_frames": 5,
                    "required_fields": ["hp"],
                },
            )
            ref = _write_jsonl(root / "ref.jsonl", [{"frame": 0, "fields": {"hp": 10}}])
            cand = _write_jsonl(root / "cand.jsonl", [{"frame": 0, "fields": {}}])
            res = _run_script(
                "parity_diff.py",
                "--reference",
                str(ref),
                "--candidate",
                str(cand),
                "--spec",
                str(spec),
                "--format",
                "json",
            )
            self.assertEqual(res.returncode, 1)
            rep = json.loads(res.stdout)
            self.assertFalse(rep["frames"]["min_frames_met"])
            self.assertEqual(rep["missing_required_fields"], {"hp": 1})

            # Duplicate frame returns exit 2.
            dup = _write_jsonl(
                root / "dup.jsonl",
                [{"frame": 0, "fields": {}}, {"frame": 0, "fields": {}}],
            )
            rdup = _run_script("parity_diff.py", "--reference", str(dup), "--candidate", str(cand))
            self.assertEqual(rdup.returncode, 2)

            # Empty traces fail default min_frames=1.
            empty = _write_jsonl(root / "empty.jsonl", [])
            remp = _run_script("parity_diff.py", "--reference", str(empty), "--candidate", str(empty))
            self.assertEqual(remp.returncode, 1)

    def test_parity_report_integrates_with_lift_status_strict(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _materialize_evidence(root)
            ref = _write_jsonl(root / "ref.jsonl", [{"frame": 0, "fields": {"x": 5}}])
            cand = _write_jsonl(root / "cand.jsonl", [{"frame": 0, "fields": {"x": 5}}])
            rep = root / "parity/scene.report.json"
            rp = _run_script("parity_diff.py", "--reference", str(ref), "--candidate", str(cand), "--out", str(rep))
            self.assertEqual(rp.returncode, 0, rp.stderr)

            mp = _write_json(root / "lift-status.json", _make_full_l6_manifest())
            rv = _run_script("lift_status.py", "validate", str(mp), "--strict")
            self.assertEqual(rv.returncode, 0, rv.stderr)


class NewPluginIntegrationTests(unittest.TestCase):
    def test_scaffold_generates_valid_manifest_readme_and_parity_spec(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "tiny_quest_plugin"
            rs = _run_script(
                "new_plugin.py",
                "tiny_quest",
                "--out",
                str(out),
                "--display-name",
                "Tiny Quest",
            )
            self.assertEqual(rs.returncode, 0, rs.stderr)
            manifest_path = out / "lift-status.json"
            readme_path = out / "README.md"
            spec_path = out / "parity/trace-spec.example.json"
            self.assertTrue(manifest_path.is_file())
            self.assertTrue(spec_path.is_file())

            rv = _run_script("lift_status.py", "validate", str(manifest_path), "--strict")
            self.assertEqual(rv.returncode, 0, rv.stderr)

            rc = _run_script(
                "lift_status.py",
                "render",
                str(manifest_path),
                "--check-readme",
                str(readme_path),
            )
            self.assertEqual(rc.returncode, 0, rc.stderr)

            # Confirm the example parity spec parses and runs cleanly.
            spec_obj = json.loads(spec_path.read_text(encoding="utf-8"))
            parsed = parity_diff.parse_spec(spec_obj)
            self.assertEqual(parsed.name, "tiny_quest-example")
            rows = [
                {
                    "frame": i,
                    "fields": {"player": {"x": i, "y": 10, "flags": 1}, "game": {"mode": 1}},
                }
                for i in range(parsed.min_frames)
            ]
            trace = _write_jsonl(Path(tmp) / "t.jsonl", rows)
            rp = _run_script(
                "parity_diff.py",
                "--reference",
                str(trace),
                "--candidate",
                str(trace),
                "--spec",
                str(spec_path),
            )
            self.assertEqual(rp.returncode, 0, rp.stderr)

            # Verify no absolute local path leaked into scaffolded manifest/spec/README.
            for f in (manifest_path, readme_path, spec_path):
                content = f.read_text(encoding="utf-8")
                self.assertNotIn(str(Path.home()), content)
                self.assertNotIn(str(out), content)


if __name__ == "__main__":
    unittest.main()
