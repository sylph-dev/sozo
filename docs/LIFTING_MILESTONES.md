# Sozo Lifting Milestones (`L0`–`L6`)

This specification defines the canonical, machine-checkable maturity ladder (`L0`–`L6`) for lifting, analyzing, modding, and porting a Super Famicom (SNES) title with Sozo plugins and Sylph.

Every external plugin repository should track its progress in a root `lift-status.json` manifest (`sozo-lift-status/1`), validated with `scripts/lift_status.py`.

---

## 1. Separation from Historical `M0`–`M5` Project Milestones

`L0`–`L6` is **not** a schedule or sprint numbering scheme and is intentionally separate from historical `M0`–`M5` project-delivery milestones:

- **`M0`–`M5`** tracked one-time engineering phases (bootstrapping a repo, wiring a UI tab, shipping a build milestone).
- **`L0`–`L6`** measures **verifiable, per-title technical lifting maturity** (what can be decoded, edited, relocated, or executed in lockstep with reproducible evidence).

| Historical Phase | Approximate `L0`–`L6` Counterpart |
| :--- | :--- |
| `M0` (scaffold & ROM identity) | `L0` |
| `M1` (tables, text & encoding) | `L1` |
| `M2` (world & graphics/audio assets) | `L2a` / `L2b` |
| `M3` (script decompiler & compiler) | `L3a` / `L3b` |
| `M4` (relocation, linker & mod stack) | `L4` |
| `M5` (engine analysis & native runtime) | `L5` / `L6` |

---

## 2. The `L0`–`L6` Ladder

Levels are **strictly monotonic**: achieving a tier requires satisfying every tier below it. A manifest with no completed tier uses `none`. Use the [subsystem coverage matrix](#3-subsystem-coverage-matrix) to record partial progress ahead of the current monotonic tier.

| Level | Name | Core Definition | Exit Gate (enforced by `lift_status.py`) |
| :--- | :--- | :--- | :--- |
| `none` | Unstarted | Below `L0`. | Valid `sozo-lift-status/1` schema. |
| `L0` | Container / Identity | ROM profile & mapper detection (`LoROM`/`HiROM`/`ExHiROM`), optional SMC header handling, SHA-256/CRC32 provenance, and deterministic **byte-exact** `pack(lift(rom)) == rom`. | `rom_profile.mapper`, `rom_profile.revisions` (non-empty), `rom_profile.rom_size_bytes > 0`, and non-empty `evidence.roundtrip`. |
| `L1` | Tables, Text & Lore | Static database tables, BGR555 palettes, fonts/character codecs, DTE/dictionary tables, lossless text decode, and optional Kataribe canon DB (`KataribeGamePlugin`). | `L0` + `tables`, `text` `>= decoded` (allowing `n/a`, at least one active). `lore` is tracked but optional. |
| `L2a` | Assets & World (Decoded / Viewable) | Non-destructive decoding and preview of maps, collision layers, object/entity descriptors, planar tiles/CHR, metasprites/OAM, and SPC700 audio/BRR. | `L1` + `maps`, `collision`, `descriptors`, `tiles`, `sprites`, `audio` `>= decoded` (allowing `n/a`, at least one active). |
| `L2b` | Assets & World (Editable / Repackable) | Dirty-atom re-encoding and clean-room patch round-trip (e.g., `.map.patch.json`, `.sprite.patch.json`, tiles/palettes/audio) staying within the original cartridge footprint by default. | `L2a` + all active `L2` subsystems `>= editable`. |
| `L3a` | Script VM (Syntactic) | Bytecode & CFG parsing, lossless IR or Lua 5.3 DSL round-trip (`GenericCfgStructurer` + `StructuredLuaEmitter`), and symbolic relinking of branch/jump targets. | `L2b` + `dialogue_vm >= editable` (allowing `n/a` when no script VM exists). |
| `L3b` | Script VM (Semantic) | Native `CALL`/`COP`/syscall hooks classified and documented (arguments, stack/register contract, side effects, coroutine yield semantics), with an **explicit ownership boundary** stating what the VM does and does **not** own. | `L3a` + `vm_ownership.notes` non-empty; when `dialogue_vm != n/a`, both `vm_ownership.owns` and `vm_ownership.does_not_own` must be non-empty. |
| `L4` | Relocation & Mods | Complete pointer/relocation graph for all unpinned spans, deterministic linking/compaction & optional expansion, clean-room BPS / stacked mod packages (`kintsugi-mod/0`), and **seeded shuffle + emulator lockstep** proving no hidden pointers remain. | `L3b` + all active `tables`, `text`, `maps`, `collision`, `descriptors`, `tiles`, `sprites`, `audio`, `dialogue_vm` `>= relocatable`, plus non-empty `evidence.shuffle_lockstep`. |
| `L5` | Engine & Behavior | The 65C816 systems *outside* the script VM — actor/NPC AI, map-descriptor opcodes, physics/collision, cutscene choreography, combat/RNG math, menus/UI, and core loop — specified and verified via execution probes, differential traces, or lockstep. | `L4` + `engine_code == verified` (cannot be `n/a`) + all active `descriptors`, `collision`, `cutscenes`, `actor_ai`, `physics`, `combat`, `menus` `== verified`, plus non-empty `evidence.engine_probes`. |
| `L6` | Portable Runtime Parity | Portable clean-room data bundle (such as `.kgb` built from a user-supplied ROM) plus a clean-room runtime/VM reproducing the game's core loop in emulator lockstep **without** 65C816 CPU emulation. | `L5` + `runtime_bundle == verified`, `runtime_core == verified` (neither may be `n/a`), `dialogue_vm == verified` (if active), and non-empty `evidence.parity_reports` (all `"verdict": "PASS"` under `--strict`). |

---

## 3. Subsystem Coverage Matrix

Every `lift-status.json` must declare all **18** canonical subsystem keys:

| Key | Scope | Typical Owner | Gate Tiers |
| :--- | :--- | :--- | :--- |
| `tables` | Static database/parameter tables, palettes | `rom_data` | `L1` (`decoded`), `L4` (`relocatable`) |
| `text` | Fonts, encoding tables, DTE/dictionaries, strings | `rom_data` | `L1` (`decoded`), `L4` (`relocatable`); `editable` for localization |
| `lore` | Optional Kataribe canon DB & attribution | `rom_data` | Optional (not a blocker) |
| `maps` | Tilemaps, metatiles, room headers & layers | `rom_data` | `L2a` (`decoded`), `L2b` (`editable`), `L4` (`relocatable`) |
| `collision` | Tile/mask collision layers & runtime queries | `rom_data` / `mixed` | `L2a`, `L2b`, `L4`, `L5` (`verified`) |
| `descriptors` | Object, warp, trigger & map-descriptor opcodes | `rom_data` / `mixed` | `L2a`, `L2b`, `L4`, `L5` (`verified`) |
| `tiles` | Planar 2bpp/4bpp/8bpp CHR tilesets | `rom_data` | `L2a`, `L2b`, `L4` |
| `sprites` | Metasprites, OAM frames, animation tables | `rom_data` | `L2a`, `L2b`, `L4` |
| `audio` | SPC700 driver payloads, sequences, BRR samples | `rom_data` | `L2a`, `L2b`, `L4` |
| `dialogue_vm` | Script bytecode VM (text, flags, event hooks) | `script_vm` | `L3a`/`L3b` (`editable`), `L4` (`relocatable`), `L6` (`verified`) |
| `cutscenes` | Cutscene choreography, camera paths, staging | `mixed` | `L5` (`verified`) |
| `actor_ai` | Actor, NPC, enemy & boss state machines | `native_65c816` | `L5` (`verified`) |
| `physics` | Movement, velocity, gravity, subpixels, pushback | `native_65c816` | `L5` (`verified`) |
| `combat` | Damage formulas, hitboxes, status, RNG math | `native_65c816` | `L5` (`verified`) |
| `menus` | Title, HUD, inventory, shop & save/load UI | `native_65c816` | `L5` (`verified`) |
| `engine_code` | Main loop, NMI/IRQ scheduler, room loader, RNG | `native_65c816` | `L5` (`verified`, mandatory) |
| `runtime_bundle` | Portable clean-room asset/script bundle (e.g. `.kgb`) | `rom_data` | `L6` (`verified`, mandatory) |
| `runtime_core` | Clean-room runtime/VM executing the core loop | `hybrid` | `L6` (`verified`, mandatory) |

### Allowed `status` Values

| Status | Meaning |
| :--- | :--- |
| `opaque` | Not yet decoded (passed through as raw bytes). |
| `decoded` | Parsed and viewable/inspectable without mutating bytes. |
| `editable` | Re-encoded and round-tripped via clean-room edits/patches. |
| `relocatable` | All pointers/relocations tracked; survives linker movement/compaction. |
| `verified` | Behavior or parity confirmed via probes, differential traces, or lockstep. |
| `n/a` | Subsystem does not exist in this title (disallowed for `engine_code` at `L5`, and `runtime_bundle`/`runtime_core` at `L6`). |

### Allowed `owner` Values

| Owner | Meaning |
| :--- | :--- |
| `rom_data` | Declarative data table or binary asset. |
| `script_vm` | Executed inside the game's interpreted script bytecode VM. |
| `native_65c816` | Implemented directly in 65C816 machine code. |
| `mixed` | Split between declarative data, `script_vm`, and/or `native_65c816` (explain in `notes`). |
| `hybrid` | VM bytecode or portable runtime core cooperatively delegating to native hooks/shims. |
| `n/a` | Only permitted when `status` is `n/a`. |

---

## 4. Goal-to-Tier Mapping

| Goal | Readiness Requirement | Practical Notes |
| :--- | :--- | :--- |
| `localization` | Effective `>= L1` and `text >= editable` (or `n/a`) | Use `sozo.kintsugi.text` (`DteOptimizer`, `VwfTextFitter`, `GlossaryChecker`). Reach `L4` when translated strings outgrow vanilla banks. |
| `studio` | Effective `>= L2b` | Enables interactive inspection, editing, and clean-room patch export in `sozostudio`. |
| `rom_hack` | Effective `>= L4` | Full script semantics plus verified pointer relocation, shuffle lockstep, and stacked BPS mods. |
| `native_port` | Effective `>= L5` | **Never start a native port on `L3a` alone.** A syntactic script VM round-trip leaves AI, physics, map descriptors, combat, and menus unverified in 65C816 code. Require `L5` verified across the core loop first; `L6` then certifies parity of the resulting runtime. |

---

## 5. Schemas

All file paths stored inside manifests must be **clean POSIX relative paths** (no leading `/`, `~`, drive letters, backslashes, or `..` segments) so repositories remain portable and anonymous.

### 5.1 `sozo-lift-status/1` (`lift-status.json`)

```json
{
  "schema": "sozo-lift-status/1",
  "slug": "sample_rpg",
  "name": "Sample RPG",
  "claimed_level": "L0",
  "target_level": "L6",
  "updated": "2026-01-01",
  "rom_profile": {
    "mapper": "LoROM",
    "revisions": ["sample_rpg-1.0"],
    "rom_size_bytes": 1048576
  },
  "vm_ownership": {
    "owns": [],
    "does_not_own": [],
    "notes": "",
    "hook_catalog": null
  },
  "evidence": {
    "roundtrip": ["src/test/java/io/github/sylphdev/sozo/plugin/samplerpg/RoundtripTest.java"],
    "shuffle_lockstep": [],
    "engine_probes": [],
    "parity_reports": [],
    "kb_audit": null,
    "notes": ""
  },
  "subsystems": {
    "tables": { "status": "opaque", "owner": "rom_data", "notes": "", "evidence": [] }
  }
}
```

- `updated` (optional) is `""` or `YYYY-MM-DD`.
- `vm_ownership.hook_catalog`, `evidence.kb_audit`, and per-subsystem `evidence` are optional.
- `claimed_level` must be `<=` the computed effective level (conservative claims are valid).
- Under `lift_status.py validate --strict`, every referenced relative path (resolved against the manifest's directory) must exist, and every path in `evidence.parity_reports` must be a valid `sozo-parity-report/1` JSON object with `"verdict": "PASS"`.

### 5.2 `sozo-parity-spec/1`

```json
{
  "schema": "sozo-parity-spec/1",
  "name": "field-walk",
  "description": "Compare player movement and state flags against a golden emulator trace.",
  "min_frames": 60,
  "default_mode": "exact",
  "required_fields": ["player.x", "player.y", "game.mode"],
  "fields": {
    "player.x": { "mode": "abs_tol", "tol": 1 },
    "player.y": { "mode": "abs_tol", "tol": 1 },
    "camera.angle": { "mode": "wrap_mod", "mod": 256, "tol": 1 },
    "player.flags": { "mode": "bitmask", "mask": "0x0F" },
    "debug.tick_ms": { "mode": "ignore" }
  }
}
```

Supported rule modes:
- `exact` — equal value and scalar kind (`true != 1`).
- `abs_tol` — finite numeric `|actual - expected| <= tol`.
- `wrap_mod` — circular numeric `min((actual - expected) mod mod, mod - ((actual - expected) mod mod)) <= tol` (`tol` defaults to `0`).
- `bitmask` — integer `((expected & mask) ^ (actual & mask)) == 0` (`mask` accepts int or hex string).
- `ignore` — skip comparison for this field.

### 5.3 `sozo-parity-trace/1` (JSONL)

One JSON object per non-empty line, keyed by unique non-negative integer `frame` with a flat or nested `fields` object (nested objects flatten with `.` separators, e.g. `{"player": {"x": 64}}` → `"player.x"`). `"schema": "sozo-parity-trace/1"` is optional per line (validated when present).

```json
{"schema": "sozo-parity-trace/1", "frame": 0, "fields": {"player": {"x": 64, "y": 96, "flags": 3}, "game": {"mode": 1}}}
{"frame": 1, "fields": {"player": {"x": 65, "y": 96, "flags": 3}, "game": {"mode": 1}}}
```

### 5.4 `sozo-parity-report/1`

Emitted by `scripts/parity_diff.py --out <report.json>`:

```json
{
  "schema": "sozo-parity-report/1",
  "verdict": "PASS",
  "spec": { "name": "field-walk", "min_frames": 60, "default_mode": "exact", "path": "parity/field-walk.spec.json" },
  "reference": { "path": "golden.jsonl", "frames": 60 },
  "candidate": { "path": "runtime.jsonl", "frames": 60 },
  "frames": {
    "total": 60,
    "common": 60,
    "matched": 60,
    "mismatched": 0,
    "missing_in_candidate": 0,
    "extra_in_candidate": 0,
    "min_frames": 60,
    "min_frames_met": true
  },
  "missing_required_fields": {},
  "fields": {
    "player.x": { "mode": "abs_tol", "comparisons": 60, "mismatches": 0, "max_delta": 0.0, "mean_delta": 0.0 }
  },
  "first_divergence": null,
  "failure_reasons": []
}
```

When `verdict` is `"FAIL"`, `first_divergence` records `{"frame", "field", "expected", "actual", "delta", "reason"}` for the earliest failing frame/field.

---

## 6. End-to-End Lifting Workflow

### Recommended Per-Title Workspace Layout

Keep each title's files inside a single sibling `<slug>-studio/` repository outside `sozo/`:

- `src/` / `engine/` — Sozo game and Studio plugin (`SozoGamePlugin`, `SozoStudioPlugin`).
- `lift-status.json` — `sozo-lift-status/1` lifting maturity manifest (`L0`–`L6`).
- `mods/` — clean-room BYOR mod stacks, patches, and localization overlays.
- `kataribe/<slug>/` — `KataribeGamePlugin` and clean-room lore schemas.
- `parity/` — `sozo-parity-spec/1` specs and `sozo-parity-report/1` reports.
- `runtime/` or `android/` — optional clean-room native port or standalone runtime.

Keep copyrighted and user-derived binaries (`*.sfc`, `*.smc`, `*.state`, `*.srm`, `*.kgb`, `*.sqlite`) git-ignored (BYOR only).

### Workflow Steps

1. **Scaffold (`L0`):**
   - Generate the external plugin workspace with `python3 scripts/new_plugin.py <slug> --out /path/to/<slug>-studio`.
   - Implement `SozoGamePlugin` / `RomProfileAdapter` and confirm byte-exact round-trip via `kintsugi lift` + `kintsugi pack --verify`.
   - Record `evidence.roundtrip` in `lift-status.json` and run `python3 scripts/lift_status.py validate lift-status.json --strict`.
2. **Map the ROM (`L1`–`L2a`):**
   - In Sylph, run Frame-0 static mapping (`sylph_prescan`), container discovery (`sylph_rom_map op="scan_containers"`), and pointer-table lookup (`sylph_rom_map op="find_pointer_tables"`), then persist `world/rom_map.toml` and `world/cdl.bin`.
   - Audit coverage, overlaps, and unannotated executed-code runs:
     ```bash
     python3 scripts/kb_audit.py --kb-dir /path/to/kb/<slug> --top 20 --format markdown
     ```
3. **Decode, Edit & Lift Scripts (`L2b`–`L3b`):**
   - Implement asset lifters (`sozomap`, `sozosprite`, `AudioLiftAdapter`, `TextAdapter`) and `ScriptLiftAdapter` / `luascript` CFG round-trip.
   - Classify native `CALL`/`COP` hooks and populate `vm_ownership.owns`, `vm_ownership.does_not_own`, and `vm_ownership.notes`.
4. **Relocate & Prove No Hidden Pointers (`L4`):**
   - Emit complete typed relocations in `kintsugi`, run deterministic bank packing + seeded shuffle, and verify the shuffled ROM (or exported BPS mod stack) in Sylph via `LockstepSession`.
5. **Analyze Native 65C816 Systems (`L5`):**
   - Work down the `kb_audit.py` unannotated executed-code backlog.
   - Profile dispatch hotspots and WRAM writers with `sylph_probe op="profile"`, and write deterministic subroutine micro-tests with `ExecSession` / `SylphTestHarness` (`callSubroutine`, `WriteJournal`).
   - Record probe/lockstep evidence in `evidence.engine_probes` and advance verified subsystems to `verified`.
6. **Verify Portable Runtime Parity (`L6`):**
   - Build the portable bundle (`.kgb`) from the user-supplied ROM and capture synchronized golden (`LockstepSession`) and candidate runtime traces (`sozo-parity-trace/1`).
   - Compare traces against a `sozo-parity-spec/1` file:
     ```bash
     python3 scripts/parity_diff.py diff \
       --reference golden.jsonl \
       --candidate runtime.jsonl \
       --spec parity/field-walk.spec.json \
       --out parity/field-walk.report.json
     ```
   - Link the passing report in `evidence.parity_reports`, re-run `lift_status.py validate --strict`, and refresh the README status table:
     ```bash
     python3 scripts/lift_status.py render lift-status.json --update-readme README.md
     ```
   - **Direct `LockstepSession` runner checklist:**
     - Write each title's own game-specific headless runner directly against Sylph's `sylph.harness.LockstepSession` (in test/tools scope only — never on the runtime classpath) and diff traces via `scripts/parity_diff.py`.
     - Read **every** reference field directly from `LockstepSession.wram()` / `sram()` / PPU buffers — never copy unmapped fields from the candidate runtime.
     - Include a **mutation control** (e.g., inject a 1-frame input or 1-byte WRAM perturbation and assert `parity_diff.py` returns `FAIL`).
     - Enforce **zero 65C816 execution** in the candidate runtime (no `sylph.core.*`, no `MiniCpu65816`, no raw 65C816 opcode fallback interpreter, no un-lowered `OP_CPU` chunks at runtime) and forbid silent opcode-skip stubs during certification.
