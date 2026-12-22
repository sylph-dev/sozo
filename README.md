# Sozo

A **game-agnostic, clean-room Super Famicom (SNES) modding, localization, and reverse-engineering platform**.

Sozo provides reusable binary lifting/repacking infrastructure, canonical map/sprite/script IRs, a Lua 5.3 DSL & CFG compiler core, an embedded Studio web SDK with live emulator preview, and a canon lore-checking engine — completely decoupled from individual games via pluggable SPIs (`SozoGamePlugin`, `SozoStudioPlugin`, and `KataribeGamePlugin`).

## Modules

| Module | What it provides |
| :--- | :--- |
| [sozo-plugin-api/](sozo-plugin-api/) | Core Java 17 plugin SPI (`SozoGamePlugin`, `SozoPluginRegistry` via `ServiceLoader` + `--plugin-dir` JAR loading, `RomProfileAdapter`, `MapLiftAdapter`, `SpriteLiftAdapter`, `TextAdapter`, `ScriptLiftAdapter`, `CompressionCodec`), SNES header & BPS patch codecs (`RomHeaderUtils`, `BpsCodec`), and game-agnostic compiler optimization infrastructure (`GenericBankPartitioner`, `GenericCfg`, `GenericCfgStructurer` with `Switch` structuring). See [DESIGN.md](sozo-plugin-api/DESIGN.md). |
| [kintsugi/](kintsugi/) | Deterministic SNES ROM lifter, linker, and repacker CLI (Java 17): plugin-driven ROM detection (`--plugin-dir`, `kintsugi plugins`), canonical JSON/provenance IR, relocation & bank-packing linker, SNES tile/palette/BRR/PNG codecs, clean-room mod stack (`diff`/`squash`/`apply`), and BPS patch export. See [README.md](kintsugi/README.md) and [DESIGN.md](kintsugi/docs/DESIGN.md). |
| [luascript/](luascript/) | Game-agnostic Lua 5.3 DSL frontend & compiler core (Java 17): lexer/parser/AST, `@block` preprocessor, `StructuredLuaEmitter` bridging `GenericCfgStructurer` (`StructuredStmt`) to Lua 5.3, `ViewportContext` & `CollisionBoundsValidator`, and standalone 65C816 mini-CPU (`MiniCpu65816`). See [README.md](luascript/README.md) and [DESIGN.md](luascript/docs/DESIGN.md). |
| [sozomap/](sozomap/) | Canonical Tiled (`.tmj`/`.tsj`) map IR, sparse `.map.patch.json` differ/patcher/validator, pure-Java metatile & room PNG renderer (`MapRenderer`), and reachability linter (`SozoMapValidator`). See [README.md](sozomap/README.md). |
| [sozosprite/](sozosprite/) | Canonical SNES OAM metasprite IR, pure-Java `.aseprite` & indexed PNG codec (`AsepriteCodec`, `AsepriteBridge`), OAM tiler & VRAM atlas packer (`OamTiler`, `VramAtlasPacker`), CGRAM palette-XOR contact-sheet preview & scanline budget analyzer (`SpriteBudgetAnalyzer`), sparse `.sprite.patch.json` differ/patcher, and LuaLS stub exporter. See [README.md](sozosprite/README.md). |
| [sozostudio/](sozostudio/) | Pure game-agnostic local Web Studio SDK & embedded HTTP host (`SozoStudioPlugin` + `StudioSession` SPI): generic BGR555 Palette & Lighting Lab plus dual-instance Sylph live playtest & A/B visual comparator proxy. See [README.md](sozostudio/README.md). |
| [kataribe/](kataribe/) | Multi-game canon SQLite (+ FTS5) DB builder, story-beat DAG retrieval, static script attribution, 5-stage hybrid lore consistency checker, clean-room hygiene scanner, and stdio JSON-RPC 2.0 MCP server (`KataribeGamePlugin` SPI, Python 3 stdlib). See [README.md](kataribe/README.md) and [DESIGN.md](kataribe/docs/DESIGN.md). |
| [docs/WIDESCREEN_VIEWPORT_PORTING.md](docs/WIDESCREEN_VIEWPORT_PORTING.md) | Architecture guide for porting `256×224` SNES games to arbitrary landscape widescreen viewports (`16:9` / `20:9`) using map-provided `MAP.*` / `ROOM.*` cutscene constants, center-anchored cameras, and safe-area HUD layouts. |
| [scripts/fetch_sylph.sh](scripts/fetch_sylph.sh) | Downloads and SHA-256 verifies the pinned **Sylph** release binary (`github.com/sylph-dev/sylph`) into `.cache/sylph/` for live playtesting and emulator integration tests. |

## Plugin Architecture

Sozo ships **zero** game-specific ROM tables, compression quirks, script dialects, lore seeds, or copyrighted assets. External game plugins extend Sozo cleanly without modifying core modules:

- **ROM & Asset Plugins (`SozoGamePlugin`):** Package a JAR implementing `sozo.plugin.api.SozoGamePlugin` (with `META-INF/services/sozo.plugin.api.SozoGamePlugin`) and load it via `--plugin-dir` or `~/.sozo/plugins/`.
- **Web Studio Plugins (`SozoStudioPlugin`):** Package a standalone studio module implementing `sozo.sozostudio.plugin.SozoStudioPlugin` to mount custom map/sprite/script editors, REST APIs, and ROM pack hooks onto the core `sozostudio` server.
- **Lore & Localization Plugins (`KataribeGamePlugin`):** Place a `<slug>/plugin.py` exporting `create_plugin(kataribe_root)` in `--plugin-dir` to register per-game canon schemas, text extractors, and script attributers.

## Build & Test

Every module builds and passes standalone with Java 17 (or Python 3 stdlib for `kataribe`) and **zero ROM dependencies**:

```bash
(cd sozo-plugin-api && ./gradlew check)
(cd kintsugi        && ./gradlew check)
(cd luascript       && ./gradlew check)
(cd sozomap         && ./gradlew check)
(cd sozosprite      && ./gradlew check)
(cd sozostudio      && ./gradlew check installDist)
(cd kataribe        && python3 -m unittest discover -s tests)
```

## Clean-Room & BYOR Policy

This repository contains **no** copyrighted ROMs, extracted game scripts, dialogue dumps, tilesets, sprites, or save states. Mods and localization projects built on Sozo operate strictly as clean-room patches applied against a user-supplied ROM at build time.
