# Sozo Lifting Milestones (`L0`–`L7`)

This specification defines the canonical, machine-checkable maturity ladder (`L0`–`L7`) for lifting, analyzing, modding, and porting a Super Famicom (SNES) title with Sozo plugins and Sylph.

Every external plugin repository should track its progress in a root `lift-status.json` manifest using **`sozo-lift-status/2`**, validated with `scripts/lift_status.py`. Legacy **`sozo-lift-status/1`** manifests (`L0`–`L6`, 18 subsystems) remain accepted for backwards compatibility while existing repositories migrate.

---

## 1. Separation from Historical `M0`–`M5` Project Milestones

`L0`–`L7` is **not** a schedule or sprint numbering scheme and is intentionally separate from historical `M0`–`M5` project-delivery milestones:

- **`M0`–`M5`** tracked one-time engineering phases (bootstrapping a repo, wiring a UI tab, shipping a build milestone).
- **`L0`–`L7`** measures **verifiable, per-title technical lifting maturity** (what can be decoded, inspected and edited in Studio, named, relocated, executed in lockstep, or played natively with reproducible evidence).

| Historical Phase | Approximate `L0`–`L7` Counterpart |
| :--- | :--- |
| `M0` (scaffold & ROM identity) | `L0` |
| `M1` (tables, text & encoding) | `L1` |
| `M2` (world & graphics/audio assets) | `L2a` / `L2b` |
| `M3` (script decompiler & compiler) | `L3a` / `L3b` |
| `M4` (relocation, linker & mod stack) | `L4` |
| `M5` (engine analysis & native runtime) | `L5` / `L6` |
| *(beyond `M5`)* playable native frontend | `L7` |

---

## 2. The `L0`–`L7` Ladder

Levels are **strictly monotonic**: achieving a tier requires satisfying every tier below it. A manifest with no completed tier uses `none`. Use the [subsystem coverage matrix](#3-subsystem-coverage-matrix) to record partial progress ahead of the current monotonic tier.

**No claim inflation:** A title **must not** set `claimed_level` above its computed `effective_level`. Conservative claims (`claimed_level < effective_level`) are permitted; inflated claims fail `scripts/lift_status.py validate`.

In `sozo-lift-status/2`, the gates tighten `L0`–`L6` so a title cannot reach `L6` with metadata-only Studio tables, dead Classic tabs or routes, Lua-only packing (while asset encoders sit unused), raw generic asset names, unexecuted secondary gameplay VMs, or open opcode divergences.

| Level | Name | Core Definition | Exit Gate in `sozo-lift-status/2` (enforced by `lift_status.py`) |
| :--- | :--- | :--- | :--- |
| `none` | Unstarted | Below `L0`. | Valid `sozo-lift-status/2` schema (or legacy `sozo-lift-status/1`). |
| `L0` | Container / Identity | ROM profile & mapper detection (`LoROM`/`HiROM`/`ExHiROM`), optional SMC header handling, SHA-256/CRC32 provenance, and deterministic **byte-exact** `pack(lift(rom)) == rom`. `SozoGamePlugin` must support every revision declared in `rom_profile.revisions` (no hardcoded single-revision adapter or pool defaults when multiple revisions are declared; track `rom_profile.multi_revision_verified: true` when `len(revisions) > 1`, optional/`true` for 1 revision). | `rom_profile.mapper`, `rom_profile.revisions` (non-empty), `rom_profile.rom_size_bytes > 0`, and non-empty `evidence.roundtrip`. |
| `L1` | Tables, Text, Palettes & Lore | Static database tables, BGR555 palettes, fonts/character codecs, DTE/dictionary tables, lossless text decode, inspectable in Sozo Studio, plus optional Kataribe canon DB (`KataribeGamePlugin`). | `L0` + `tables`, `text` `>= decoded` (allowing `n/a`, at least one active) + each active key in `("tables", "text")` listed in `studio.viewable`. `lore` is optional at `L1`. |
| `L2a` | Assets & World (Decoded & Viewable in Studio) | Non-destructive decoding of maps, collision layers, object/entity descriptors, planar tiles/CHR, metasprites/OAM, and SPC700 audio/BRR, **and** every active asset is actually **viewable/rendered** in Sozo Studio (no dead/404 declared Classic tabs or routes, real `map`/`sprite`/`audio` resources & PNG/WAV previews, palettes populated, plus font atlases and overworld/opening/credits previews when applicable). | `L1` + `maps`, `collision`, `descriptors`, `tiles`, `sprites`, `audio` `>= decoded` (allowing `n/a`, at least one active) + each active key in `("maps", "sprites", "audio")` in `studio.viewable` + `"palettes"` in `studio.viewable` when any of `("tiles", "sprites", "maps")` is active + `studio.zero_dead_routes == true` + non-empty `evidence.studio_checks`. |
| `L2b` | Assets & World (Editable & Repackable End-to-End) | Dirty-atom re-encoding and clean-room patch round-trip for **all** active `L1`/`L2` subsystems (`tables`, `text`, `maps`, `collision`, `descriptors`, `tiles`, `sprites`, `audio`, and palettes) wired end-to-end through Studio/workspace `pack()` (not Lua-only packing while Java encoders sit unused), staying within the original cartridge footprint by default. | `L2a` + all active `L1`/`L2` subsystems `>= editable` + matching keys in `studio.editable` + `"palettes"` in `studio.editable` when any of `("tiles", "sprites", "maps")` is active + non-empty `evidence.studio_checks`. |
| `L3a` | Script VM (Syntactic) | Bytecode & CFG parsing, lossless IR or Lua 5.3 DSL round-trip (`GenericCfgStructurer` + `StructuredLuaEmitter`), and symbolic relinking of branch/jump targets. | `L2b` + `dialogue_vm >= editable` (allowing `n/a` when no script VM exists) + `"scripts"` in `studio.editable` when `dialogue_vm != n/a`. |
| `L3b` | Script VM (Semantic, Secondary VMs & Naming) | Native `CALL`/`COP`/syscall hooks classified and documented (arguments, stack/register contract, side effects, coroutine yield semantics) with an **explicit ownership boundary** (`owns`, `does_not_own`, `notes`); **all secondary gameplay bytecode VMs** (e.g., enemy/boss AI VMs, animation VMs) cataloged and lifted in `vm_ownership.secondary_vms` (`[]` only if the title truly has none); and a clean-room [readable symbol catalog](#21-readable-clean-room-naming) established. | `L3a` + `vm_ownership.notes` non-empty (and both `owns` and `does_not_own` non-empty when `dialogue_vm != n/a`) + every active (`status != n/a`) secondary VM has `lifted == true` and `status >= decoded` + when `naming.scripts.total > 0` or `naming.flags.total > 0`, non-empty `evidence.symbol_catalog` and `named / total >= 0.50` for each non-zero category in `("scripts", "flags")`. |
| `L4` | Relocation & Mods | Complete pointer/relocation graph for all unpinned spans, deterministic linking/compaction & optional expansion, clean-room BPS / stacked mod packages (`kintsugi-mod/0`), and **seeded shuffle + emulator lockstep** proving no hidden pointers remain — verified across every declared revision. | `L3b` + all active `tables`, `text`, `maps`, `collision`, `descriptors`, `tiles`, `sprites`, `audio`, `dialogue_vm` `>= relocatable` + non-empty `evidence.shuffle_lockstep` + `rom_profile.multi_revision_verified == true` whenever `len(rom_profile.revisions) > 1`. |
| `L5` | Engine & Behavior | The 65C816 systems *outside* the script VM — actor/NPC AI, map-descriptor opcodes, physics/collision, cutscene choreography, combat/RNG math, menus/UI, and core loop — specified and verified via execution probes, differential traces, or lockstep. **No "structurally verified only" loophole:** every secondary gameplay VM must be execution-verified, with zero open opcode divergences. Deep internal executed-code CDL sub-runs inside verified `CODE` banks remain tracked as backlog (`naming.cdl_unannotated_runs`), **not** a hard `L5`/`L6` blocker. | `L4` + `engine_code == verified` (cannot be `n/a`) + all active `descriptors`, `collision`, `cutscenes`, `actor_ai`, `physics`, `combat`, `menus` `== verified` + non-empty `evidence.engine_probes` + every active secondary VM has `status == verified` + `evidence.open_opcode_divergences` empty (`[]`). |
| `L6` | Portable Runtime Parity (Full-Fidelity & Studio-Complete) | Portable clean-room data bundle (such as `.kgb` built from a user-supplied ROM) plus a clean-room runtime/VM reproducing the game's core loop (and all secondary gameplay VMs) in emulator lockstep **without** 65C816 CPU emulation (`Zero65816RuntimeAudit` 0 findings), paired with mutation-controlled passing parity reports, 100% readable clean-room naming, full interactive Studio parity, and per-event lore speaker attributions when lore is active. | `L5` + `runtime_bundle == verified`, `runtime_core == verified` (neither may be `n/a`), `dialogue_vm == verified` (if active) + every active secondary VM has `executed_in_runtime == true` and `status == verified` + non-empty `evidence.parity_reports` (all `"verdict": "PASS"` under `--strict`, with mutation controls) + `named == total` for all 5 naming categories where `total > 0` + `naming.grouped_by_area == true` (when `scripts.total > 0` or `maps.total > 0`) + all 4 `studio.interactive` features (`play_at_selection`, `cross_refs`, `research_seeds`, `port_view`) + `studio.zero_dead_routes == true` + non-empty `evidence.studio_checks` + `evidence.open_opcode_divergences` empty (`[]`) + `studio.lore_attributions_exposed == true` when `subsystems.lore.status` is not in `("opaque", "n/a")`. |
| `L7` | Playable Native Frontend | Playable graphical desktop and/or Android frontend (`app/`) plus synchronized, isolated SPC700/audio playback built on top of the `L6` `.kgb` bundle + `:runtime`, with zero 65C816 CPU execution. | `L6` + `native_frontend == verified` + `audio_playback == verified` (neither may be `n/a`) + non-empty `evidence.frontend_verification`. |

### 2.1 Readable Clean-Room Naming

`naming` counts (`scripts`, `maps`, `audio`, `flags`, `objects`) must reflect **meaningful, human-readable, clean-room identifiers** — not auto-generated or opaque placeholders.

- **Counts as named:** concise, descriptive identifiers naming the location, role, or purpose in clean-room terms — for example `Village_Elder_Intro`, `Harbor_Gate_Guard`, `Overworld_Theme`, `Boss_Door_Unlocked`, or structured `Area_Role_01` when multiple similar entries share a room.
- **Does NOT count as named:** raw address/index stubs or generic placeholders — for example `ev_0123_c9`, `script_0042`, `BGM Track $04`, `map_0F`, `flag_12`, `obj_03`, or bare hex IDs (`0x0042`, `$C9:8100`).
- **Grouping (`naming.grouped_by_area`):** user-facing scripts and maps are organized by logical area/region in the symbol catalog and Studio tree rather than dumped into a single flat numeric list.
- **CDL backlog (`naming.cdl_unannotated_runs`):** tracks remaining unannotated executed-code sub-runs inside verified `CODE` banks (as reported by `scripts/kb_audit.py`). It is recorded for visibility and ongoing study and does **not** block `L5` or `L6`.

---

## 3. Subsystem Coverage Matrix

Every `sozo-lift-status/2` manifest must declare all **20** canonical subsystem keys (legacy `sozo-lift-status/1` manifests declare the first **18** keys, omitting `native_frontend` and `audio_playback`):

| Key | Scope | Typical Owner | Gate Tiers (`v2`) |
| :--- | :--- | :--- | :--- |
| `tables` | Static database/parameter tables, palettes | `rom_data` | `L1` (`decoded`), `L2b` (`editable`), `L4` (`relocatable`) |
| `text` | Fonts, encoding tables, DTE/dictionaries, strings | `rom_data` | `L1` (`decoded`), `L2b` (`editable`), `L4` (`relocatable`); `editable` for localization |
| `lore` | Optional Kataribe canon DB & per-event speaker attribution | `rom_data` | Optional (when active at `L6`, requires `studio.lore_attributions_exposed`) |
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
| `native_frontend` | Playable graphical desktop/Android `app/` frontend *(v2)* | `hybrid` | `L7` (`verified`, mandatory) |
| `audio_playback` | Synchronized isolated SPC700/audio playback *(v2)* | `hybrid` | `L7` (`verified`, mandatory) |

### Allowed `status` Values

| Status | Meaning |
| :--- | :--- |
| `opaque` | Not yet decoded (passed through as raw bytes). |
| `decoded` | Parsed and viewable/inspectable without mutating bytes. |
| `editable` | Re-encoded and round-tripped via clean-room edits/patches. |
| `relocatable` | All pointers/relocations tracked; survives linker movement/compaction. |
| `verified` | Behavior or parity confirmed via probes, differential traces, or lockstep. |
| `n/a` | Subsystem does not exist in this title (disallowed for `engine_code` at `L5`, `runtime_bundle`/`runtime_core` at `L6`, and `native_frontend`/`audio_playback` at `L7`). |

### Allowed `owner` Values

| Owner | Meaning |
| :--- | :--- |
| `rom_data` | Declarative data table or binary asset. |
| `script_vm` | Executed inside the game's interpreted script bytecode VM. |
| `native_65c816` | Implemented directly in 65C816 machine code. |
| `mixed` | Split between declarative data, `script_vm`, and/or `native_65c816` (explain in `notes`). |
| `hybrid` | VM bytecode, portable runtime core, or native frontend cooperatively delegating to native hooks/shims. |
| `n/a` | Only permitted when `status` is `n/a`. |

---

## 4. Goal-to-Tier Mapping

| Goal | Readiness Requirement | Practical Notes |
| :--- | :--- | :--- |
| `localization` | Effective `>= L1` and `text >= editable` (or `n/a`) | Use `sozo.kintsugi.text` (`DteOptimizer`, `VwfTextFitter`, `GlossaryChecker`). Reach `L4` when translated strings outgrow vanilla banks. |
| `studio` | Effective `>= L2b` | Enables interactive inspection, editing, and end-to-end clean-room pack/patch export in `sozostudio` with zero dead routes. |
| `rom_hack` | Effective `>= L4` | Full script semantics, lifted secondary VMs, readable symbol catalog, verified pointer relocation, shuffle lockstep, multi-revision verification, and stacked BPS mods. |
| `native_port` | Effective `>= L5` | **Never start a native port on `L3a` alone.** A syntactic script VM round-trip leaves AI, physics, map descriptors, combat, menus, and secondary VMs unverified in 65C816 code. Require `L5` verified across the core loop first; `L6` then certifies parity of the resulting runtime. |
| `playable_frontend` | Effective `>= L7` *(v2)* | Graphical desktop/Android frontend `app/` and synchronized isolated SPC700/audio playback over the verified `L6` `.kgb` + `:runtime`, with zero 65C816 execution. |

---

## 5. Schemas

All file paths stored inside manifests must be **clean POSIX relative paths** (no leading `/`, `~`, drive letters, backslashes, or `..` segments) so repositories remain portable and anonymous.

### 5.1 `sozo-lift-status/2` (`lift-status.json`)

```json
{
  "schema": "sozo-lift-status/2",
  "slug": "sample_rpg",
  "name": "Sample RPG",
  "claimed_level": "L0",
  "target_level": "L7",
  "updated": "2026-01-01",
  "rom_profile": {
    "mapper": "LoROM",
    "revisions": ["sample_rpg-us-1.0", "sample_rpg-jp-1.0"],
    "rom_size_bytes": 1048576,
    "multi_revision_verified": false
  },
  "vm_ownership": {
    "owns": [],
    "does_not_own": [],
    "notes": "",
    "hook_catalog": null,
    "secondary_vms": [
      {
        "id": "enemy_ai",
        "name": "Enemy AI Bytecode VM",
        "dispatcher": "$82:9400",
        "opcode_count": 32,
        "lifted": false,
        "executed_in_runtime": false,
        "status": "opaque",
        "notes": ""
      }
    ]
  },
  "studio": {
    "viewable": ["tables", "text"],
    "editable": [],
    "interactive": [],
    "zero_dead_routes": false,
    "lore_attributions_exposed": false,
    "notes": ""
  },
  "naming": {
    "scripts": { "named": 0, "total": 0 },
    "maps": { "named": 0, "total": 0 },
    "audio": { "named": 0, "total": 0 },
    "flags": { "named": 0, "total": 0 },
    "objects": { "named": 0, "total": 0 },
    "grouped_by_area": false,
    "cdl_unannotated_runs": null,
    "notes": ""
  },
  "evidence": {
    "roundtrip": ["src/test/java/io/github/sylphdev/sozo/plugin/samplerpg/RoundtripTest.java"],
    "shuffle_lockstep": [],
    "engine_probes": [],
    "parity_reports": [],
    "studio_checks": [],
    "symbol_catalog": [],
    "frontend_verification": [],
    "open_opcode_divergences": [],
    "kb_audit": null,
    "notes": ""
  },
  "subsystems": {
    "tables": { "status": "opaque", "owner": "rom_data", "notes": "", "evidence": [] }
  }
}
```

Key `sozo-lift-status/2` rules and extensions over v1:

- `updated` (optional) is `""` or `YYYY-MM-DD`.
- `rom_profile.multi_revision_verified` (optional boolean): must be `true` at `L4` (and above) whenever `len(rom_profile.revisions) > 1`; optional when only 1 revision is declared.
- `vm_ownership.secondary_vms` (required list; `[]` when no secondary VMs exist): each entry requires non-empty `id` (unique), `name`, `dispatcher`, `opcode_count` (strict integer `>= 0`), `lifted` (boolean), `executed_in_runtime` (boolean), and `status` (valid subsystem status); `notes` is optional.
- `studio` (required object):
  - `viewable`: unique strings from `{"tables", "text", "maps", "overworld", "sprites", "audio", "palettes", "fonts", "opening"}`.
  - `editable`: unique strings from `{"tables", "text", "maps", "collision", "descriptors", "tiles", "sprites", "audio", "palettes", "scripts"}`.
  - `interactive`: unique strings from `{"play_at_selection", "cross_refs", "research_seeds", "port_view"}`.
  - `zero_dead_routes`: boolean (required `true` at `L2a` and `L6`).
  - `lore_attributions_exposed`: boolean (required `true` at `L6` when `subsystems.lore.status` is not in `("opaque", "n/a")`).
  - `notes`: optional string.
- `naming` (required object):
  - `scripts`, `maps`, `audio`, `flags`, `objects`: each `{"named": int, "total": int}` with strict integers and `0 <= named <= total`.
  - `grouped_by_area`: boolean (required `true` at `L6` when `scripts.total > 0` or `maps.total > 0`).
  - `cdl_unannotated_runs`: strict integer `>= 0` or `null` (backlog metric only; does not block `L5`/`L6`).
  - `notes`: optional string.
- `evidence` (extended optional-by-schema, gate-checked fields):
  - `studio_checks`: list of safe relative paths verifying Studio routes, previews, and end-to-end packing (required non-empty at `L2a`, `L2b`, `L6`).
  - `symbol_catalog`: list of safe relative paths referencing the readable clean-room symbol catalog (required non-empty at `L3b` when `scripts.total > 0` or `flags.total > 0`).
  - `frontend_verification`: list of safe relative paths verifying the playable native frontend and synchronized audio playback (required non-empty at `L7`).
  - `open_opcode_divergences`: list of non-empty strings describing unresolved opcode divergences (omitted is treated as `[]`; must be empty at `L5` and `L6`).
  - `vm_ownership.hook_catalog`, `evidence.kb_audit`, and per-subsystem `evidence` remain optional.
- `subsystems`: must contain all **20** canonical keys (the 18 v1 keys plus `native_frontend` and `audio_playback`).
- `claimed_level` must be `<=` the computed effective level (`none`–`L7`).
- Under `lift_status.py validate --strict`, every referenced relative path (including `studio_checks`, `symbol_catalog`, and `frontend_verification`, resolved against the manifest's directory) must exist on disk, and every path in `evidence.parity_reports` must be a valid `sozo-parity-report/1` JSON object with `"verdict": "PASS"`.

### 5.2 Legacy `sozo-lift-status/1` (Compatibility)

`scripts/lift_status.py` continues to accept `sozo-lift-status/1` manifests unchanged until external repositories migrate:

- Uses the 18-subsystem matrix (omitting `native_frontend` and `audio_playback`) and the `none`–`L6` ladder.
- Omits `studio`, `naming`, `rom_profile.multi_revision_verified`, `vm_ownership.secondary_vms`, and the v2 `evidence` keys (`studio_checks`, `symbol_catalog`, `frontend_verification`, `open_opcode_divergences`), and checks `L2b` only over `L2` asset subsystems.
- Emits the original 4-key readiness object (`localization`, `studio`, `rom_hack`, `native_port`) and unchanged Markdown `render` output.
- To generate a legacy manifest explicitly, pass `init --schema 1` (the default is `--schema 2`).

### 5.3 `sozo-parity-spec/1`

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

### 5.4 `sozo-parity-trace/1` (JSONL)

One JSON object per non-empty line, keyed by unique non-negative integer `frame` with a flat or nested `fields` object (nested objects flatten with `.` separators, e.g. `{"player": {"x": 64}}` → `"player.x"`). `"schema": "sozo-parity-trace/1"` is optional per line (validated when present).

```json
{"schema": "sozo-parity-trace/1", "frame": 0, "fields": {"player": {"x": 64, "y": 96, "flags": 3}, "game": {"mode": 1}}}
{"frame": 1, "fields": {"player": {"x": 65, "y": 96, "flags": 3}, "game": {"mode": 1}}}
```

### 5.5 `sozo-parity-report/1`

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
- `lift-status.json` — `sozo-lift-status/2` lifting maturity manifest (`L0`–`L7`).
- `mods/` — clean-room BYOR mod stacks, patches, and localization overlays.
- `kataribe/<slug>/` — `KataribeGamePlugin` and clean-room lore schemas.
- `parity/` — `sozo-parity-spec/1` specs and `sozo-parity-report/1` reports.
- `runtime/` or `android/` — clean-room native port or standalone `:runtime` module (`L6`).
- `app/` — playable graphical desktop/Android frontend + synchronized isolated SPC700/audio playback (`L7`).

Keep copyrighted and user-derived binaries (`*.sfc`, `*.smc`, `*.state`, `*.srm`, `*.kgb`, `*.sqlite`) git-ignored (BYOR only).

### Workflow Steps

1. **Scaffold (`L0`):**
   - Generate the external plugin workspace with `python3 scripts/new_plugin.py <slug> --out /path/to/<slug>-studio`.
   - Implement `SozoGamePlugin` / `RomProfileAdapter` covering every revision in `rom_profile.revisions` and confirm byte-exact round-trip via `kintsugi lift` + `kintsugi pack --verify`.
   - Record `evidence.roundtrip` in `lift-status.json` and run `python3 scripts/lift_status.py validate lift-status.json --strict`.
2. **Map the ROM & Wire Studio Viewers (`L1`–`L2a`):**
   - In Sylph, run Frame-0 static mapping (`sylph_prescan`), container discovery (`sylph_rom_map op="scan_containers"`), and pointer-table lookup (`sylph_rom_map op="find_pointer_tables"`), then persist `world/rom_map.toml` and `world/cdl.bin`.
   - Audit coverage, overlaps, and unannotated executed-code runs:
     ```bash
     python3 scripts/kb_audit.py --kb-dir /path/to/kb/<slug> --top 20 --format markdown
     ```
   - Wire real Studio previews (tables, text, maps, sprites, audio PNG/WAV previews, palettes) and verify zero dead routes; record proof in `evidence.studio_checks` and update `studio.viewable` and `studio.zero_dead_routes`.
3. **Edit, Repack, Lift Scripts & Name Assets (`L2b`–`L3b`):**
   - Implement asset encoders (`sozomap`, `sozosprite`, `AudioLiftAdapter`, `TextAdapter`) wired end-to-end through Studio/workspace `pack()` and update `studio.editable`.
   - Implement `ScriptLiftAdapter` / `luascript` CFG round-trip.
   - Classify native `CALL`/`COP` hooks (`vm_ownership.owns`, `does_not_own`, `notes`), catalog and lift every secondary gameplay bytecode VM in `vm_ownership.secondary_vms`, and build the clean-room readable symbol catalog (`evidence.symbol_catalog` + `naming`).
4. **Relocate & Prove No Hidden Pointers (`L4`):**
   - Emit complete typed relocations in `kintsugi`, run deterministic bank packing + seeded shuffle, and verify the shuffled ROM (or exported BPS mod stack) in Sylph via `LockstepSession`.
   - When multiple revisions are declared, verify all revisions and set `rom_profile.multi_revision_verified: true`.
5. **Analyze Native 65C816 Systems & Secondary VMs (`L5`):**
   - Track remaining unannotated executed-code runs from `kb_audit.py` in `naming.cdl_unannotated_runs` (backlog, not a hard blocker).
   - Profile dispatch hotspots and WRAM writers with `sylph_probe op="profile"`, and write deterministic subroutine micro-tests with `ExecSession` / `SylphTestHarness` (`callSubroutine`, `WriteJournal`).
   - Execution-verify every active secondary gameplay VM (`status: "verified"`), eliminate all entries in `evidence.open_opcode_divergences`, record `evidence.engine_probes`, and advance verified subsystems to `verified`.
6. **Verify Portable Runtime Parity & Studio Completeness (`L6`):**
   - Build the portable bundle (`.kgb`) from the user-supplied ROM and execute both the primary loop and every active secondary gameplay VM (`executed_in_runtime: true`) inside `:runtime`.
   - Complete 100% readable clean-room naming across `scripts`, `maps`, `audio`, `flags`, and `objects` (with `grouped_by_area: true`), wire all interactive Studio features (`play_at_selection`, `cross_refs`, `research_seeds`, `port_view`), and expose per-event speaker attributions when `lore` is active.
   - Capture synchronized golden (`LockstepSession`) and candidate runtime traces (`sozo-parity-trace/1`) and compare against a `sozo-parity-spec/1` file:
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
     - Enforce **zero 65C816 execution** in the candidate runtime (`Zero65816RuntimeAudit` 0 findings: no `sylph.core.*`, no `MiniCpu65816`, no raw 65C816 opcode fallback interpreter, no un-lowered `OP_CPU` chunks at runtime) and forbid silent opcode-skip stubs during certification.
7. **Ship Playable Native Frontend & Audio (`L7`):**
   - Build a playable graphical desktop/Android frontend in `app/` consuming only the `L6` `.kgb` bundle and `:runtime` (zero 65C816), paired with synchronized isolated SPC700/audio playback.
   - Verify rendering, input, state transitions, and audio playback, record proof in `evidence.frontend_verification`, mark `native_frontend` and `audio_playback` as `verified`, and re-run `lift_status.py validate --strict`.
