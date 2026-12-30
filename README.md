# Sozo

A **game-agnostic, clean-room Super Famicom (SNES) modding, localization, and research platform**.

Sozo provides reusable binary lifting/repacking infrastructure, canonical map/sprite/script IRs, a Lua 5.3 DSL & CFG compiler core, an embedded Studio web SDK with live emulator preview, and a canon lore-checking engine — completely decoupled from individual games via pluggable SPIs (`SozoGamePlugin`, `SozoStudioPlugin`, and `KataribeGamePlugin`).

## Modules

| Module | What it provides |
| :--- | :--- |
| [sozo-plugin-api/](sozo-plugin-api/) | Core Java 17 plugin SPI (`SozoGamePlugin`, `SozoPluginRegistry` via `ServiceLoader` + `--plugin-dir` JAR loading, `RomProfileAdapter`, `MapLiftAdapter`, `SpriteLiftAdapter`, `AudioLiftAdapter`, `TextAdapter`, `ScriptLiftAdapter`, `CompressionCodec`), SNES header helpers (`RomHeaderUtils`), and game-agnostic compiler optimization infrastructure (`GenericBankPartitioner`, `GenericCfg`, `GenericCfgStructurer` with `Switch` structuring). See [DESIGN.md](sozo-plugin-api/DESIGN.md). |
| [kintsugi/](kintsugi/) | Deterministic SNES ROM lifter, linker, and repacker CLI (Java 17): plugin-driven ROM detection (`--plugin-dir`, `kintsugi plugins`), canonical JSON/provenance IR, relocation & bank-packing linker, SNES tile/palette/BRR/PNG codecs, clean-room mod stack (`diff`/`squash`/`apply`), BPS v1 & IPS patch codecs (`BpsCodec`, `IpsCodec`), and reusable localization helpers (`sozo.kintsugi.text`: `DteOptimizer`, `VwfTextFitter`, `GlossaryChecker`). See [README.md](kintsugi/README.md) and [DESIGN.md](kintsugi/docs/DESIGN.md). |
| [luascript/](luascript/) | Game-agnostic Lua 5.3 DSL frontend & compiler core (Java 17): lexer/parser/AST, `@block` preprocessor, `StructuredLuaEmitter` bridging `GenericCfgStructurer` (`StructuredStmt`) to Lua 5.3, `ViewportContext` & `CollisionBoundsValidator`, and standalone 65C816 mini-CPU (`MiniCpu65816`). See [README.md](luascript/README.md) and [DESIGN.md](luascript/docs/DESIGN.md). |
| [sozomap/](sozomap/) | Canonical Tiled (`.tmj`/`.tsj`) map IR, sparse `.map.patch.json` differ/patcher/validator, pure-Java metatile & room PNG renderer (`MapRenderer`), and reachability linter (`SozoMapValidator`). See [README.md](sozomap/README.md). |
| [sozosprite/](sozosprite/) | Canonical SNES OAM metasprite IR, pure-Java `.aseprite` & indexed PNG codec (`AsepriteCodec`, `AsepriteBridge`), OAM tiler & VRAM atlas packer (`OamTiler`, `VramAtlasPacker`), CGRAM palette-XOR contact-sheet preview & scanline budget analyzer (`SpriteBudgetAnalyzer`), sparse `.sprite.patch.json` differ/patcher, and LuaLS stub exporter. See [README.md](sozosprite/README.md). |
| [sozostudio/](sozostudio/) | Pure game-agnostic local Web Studio SDK & embedded HTTP host (`SozoStudioPlugin` + `StudioSession` SPI): generic BGR555 Palette & Lighting Lab plus dual-instance Sylph live playtest & A/B visual comparator proxy. See [README.md](sozostudio/README.md). |
| [kataribe/](kataribe/) | Multi-game canon SQLite (+ FTS5) DB builder, story-beat DAG retrieval, static script attribution, 5-stage hybrid lore consistency checker, clean-room hygiene scanner, and stdio JSON-RPC 2.0 MCP server (`KataribeGamePlugin` SPI, Python 3 stdlib). See [README.md](kataribe/README.md) and [DESIGN.md](kataribe/docs/DESIGN.md). |
| [docs/LIFTING_MILESTONES.md](docs/LIFTING_MILESTONES.md) | Canonical `L0`–`L7` per-title lifting maturity specification, 20-subsystem coverage matrix, goal-to-tier readiness gates, JSON/JSONL schemas (`sozo-lift-status/2` plus legacy `sozo-lift-status/1`, `sozo-parity-spec/1`, `sozo-parity-trace/1`, `sozo-parity-report/1`), and end-to-end Sylph + Sozo workflow. |
| [docs/WIDESCREEN_VIEWPORT_PORTING.md](docs/WIDESCREEN_VIEWPORT_PORTING.md) | Architecture guide for porting `256×224` SNES games to arbitrary landscape widescreen viewports (`16:9` / `20:9`) using map-provided `MAP.*` / `ROOM.*` cutscene constants, center-anchored cameras, and safe-area HUD layouts. |
| [scripts/fetch_sylph.sh](scripts/fetch_sylph.sh) | Downloads and strictly SHA-256 verifies the pinned **Sylph** release binary (`v0.3.0`, `github.com/sylph-dev/sylph`) into `.cache/sylph/` for live playtesting and emulator integration tests. Custom `SYLPH_VERSION` overrides require `SHA256SUMS.txt` from that release or an explicit `SYLPH_JAR_SHA256`. |
| [scripts/check_all.sh](scripts/check_all.sh) | Single-command local verification runner executing hygiene checks, `scripts/` Python unit tests, all 6 Gradle modules (`check`, `sozostudio` `jsTest` + `installDist`), Kataribe Python tests, and a plugin scaffolder smoke test (pass `--publish-local` to stage `publishToMavenLocal`). |
| [scripts/hygiene_check.sh](scripts/hygiene_check.sh) | Automated clean-room, anonymity, artifact, and public-terminology scanner over tracked repository files (`git ls-files`). |
| [scripts/new_plugin.py](scripts/new_plugin.py) | Scaffolds a compiling external plugin workspace implementing `SozoGamePlugin`, `SozoStudioPlugin`, and `KataribeGamePlugin`, plus starter `lift-status.json` and `parity/trace-spec.example.json` files. |
| [scripts/lift_status.py](scripts/lift_status.py) | Python 3 stdlib CLI to `init` (`--schema {1,2}`, default `2`), `validate` (with `--strict` evidence & parity checks), `summary`, and `render` (`--update-readme` / `--check-readme`) `sozo-lift-status/2` and legacy `sozo-lift-status/1` manifests. |
| [scripts/kb_audit.py](scripts/kb_audit.py) | Python 3 stdlib CLI auditing a Sylph knowledge base (`world/rom_map.toml`, optional `world/cdl.bin`, `code/routines.toml`, `state/memory.toml`, `states/*.state`) for coverage, overlaps, and top unannotated executed-code runs. |
| [scripts/parity_diff.py](scripts/parity_diff.py) | Python 3 stdlib CLI comparing reference vs. candidate `sozo-parity-trace/1` JSONL traces against a `sozo-parity-spec/1` rule file (`exact`, `abs_tol`, `wrap_mod`, `bitmask`, `ignore`) and emitting a `sozo-parity-report/1` JSON verdict. |
| [.github/workflows/ci.yml](.github/workflows/ci.yml) | GitHub Actions CI running hygiene checks, `scripts/` Python unit tests, all 6 Gradle modules, Node.js IDE tests, Kataribe unit tests, scaffolder smoke test, and staged Maven local publication on `push` / `pull_request` to `main`. |

## Plugin Architecture

Sozo ships **zero** game-specific ROM tables, compression quirks, script dialects, lore seeds, or copyrighted assets. External game plugins extend Sozo cleanly without modifying core modules:

- **ROM & Asset Plugins (`SozoGamePlugin`):** Package a JAR implementing `sozo.plugin.api.SozoGamePlugin` (with `META-INF/services/sozo.plugin.api.SozoGamePlugin`) and load it via `--plugin-dir` or `~/.sozo/plugins/`.
- **Web Studio Plugins (`SozoStudioPlugin`):** Package a standalone studio module implementing `sozo.sozostudio.plugin.SozoStudioPlugin` to mount custom map/sprite/script editors, REST APIs, and ROM pack hooks onto the core `sozostudio` server (with optional isolated `URLClassLoader` hot-reload via `--plugin-classpath` / `--watch-plugin` and live `/plugin/*` overrides via `--plugin-web-dir`; see [sozostudio/README.md](sozostudio/README.md#plugin-hot-reload--live-web-overrides)).
- **Lore & Localization Plugins (`KataribeGamePlugin`):** Place a `<slug>/plugin.py` exporting `create_plugin(kataribe_root)` in `--plugin-dir` to register per-game canon schemas, text extractors, and script attributers.

Keep each title inside a single sibling `<slug>-studio/` workspace (`mods/`, `kataribe/`, `parity/`, optional `android/`/`runtime/`, and `lift-status.json`); see [docs/LIFTING_MILESTONES.md](docs/LIFTING_MILESTONES.md#recommended-per-title-workspace-layout).

To bootstrap a new external plugin workspace:

```bash
python3 scripts/new_plugin.py sample_rpg --out /path/to/sample-rpg-studio --display-name "Sample RPG"
```

### Tracking Lifting Progress (`L0`–`L7`)

See [docs/LIFTING_MILESTONES.md](docs/LIFTING_MILESTONES.md) for the full ladder, subsystem matrix, and schemas:

```bash
# Validate a plugin's lift-status.json, summarize unmet gates, and sync README markers
python3 scripts/lift_status.py validate /path/to/plugin/lift-status.json --strict
python3 scripts/lift_status.py summary /path/to/plugin/lift-status.json --target L5
python3 scripts/lift_status.py render /path/to/plugin/lift-status.json --check-readme /path/to/plugin/README.md

# Audit a Sylph knowledge base for ROM coverage, overlaps, and unannotated executed code
python3 scripts/kb_audit.py --kb-dir /path/to/kb/sample-rpg --top 20 --format text

# Diff a candidate runtime trace against a golden emulator trace
python3 scripts/parity_diff.py diff --reference golden.jsonl --candidate runtime.jsonl \
  --spec parity/trace-spec.example.json --out parity/report.json
```

## Build, Test & Local Publishing

Every Java module is aligned to `0.2.0-SNAPSHOT`, preserves its standalone `sozo.*` composite-build coordinate, and builds and passes with Java 17 (Node.js 22+ for `sozostudio` JS tests; Python 3 stdlib for `kataribe`) and **zero ROM dependencies**:

```bash
# Run everything (hygiene, all 6 Gradle modules, Node IDE tests, Kataribe, scaffolder smoke test)
./scripts/check_all.sh

# Also verify publishToMavenLocal into a temporary staging directory
./scripts/check_all.sh --publish-local

# Or run a single module directly (or publish it to ~/.m2/repository)
(cd sozo-plugin-api && ./gradlew check publishToMavenLocal)
(cd kintsugi        && ./gradlew check publishToMavenLocal)
(cd luascript       && ./gradlew check publishToMavenLocal)
(cd sozomap         && ./gradlew check publishToMavenLocal)
(cd sozosprite      && ./gradlew check publishToMavenLocal)
(cd sozostudio      && ./gradlew check installDist publishToMavenLocal)
(cd kataribe        && python3 -m unittest discover -s tests)
```

## Clean-Room & BYOR Policy

This repository contains **no** copyrighted ROMs, extracted game scripts, dialogue dumps, tilesets, sprites, or save states. Mods and localization projects built on Sozo operate strictly as clean-room patches applied against a user-supplied ROM at build time.
