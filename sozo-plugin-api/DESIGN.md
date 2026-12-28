# Sozo Multi-Game Plugin Architecture & Shared Compiler Core (`sozo-plugin-api`)

This standalone Java 17 library defines Sozo's **Service Provider Interface (SPI)** for supporting any Super Famicom (SNES) game alongside a **game-agnostic compiler optimization core** that external game plugins reuse without duplicating graph, bin-packing, or control-flow structuring logic.

---

## 1. Unified `SozoGamePlugin` SPI (`sozo.plugin.api`)

Game-specific modules implement `SozoGamePlugin` and register themselves via standard Java `ServiceLoader` (`META-INF/services/sozo.plugin.api.SozoGamePlugin`). `SozoPluginRegistry` supports both classpath discovery (`loadDefault()`) and external plugin JAR directories (`loadFromDirectory(Path, boolean)` via an isolated `URLClassLoader`).

### Incremental Capability Model
Only `RomProfileAdapter` is required; all other lifters are returned as `Optional<...>` so a newly mapped game can onboard incrementally (starting with ROM detection + archive extraction, then adding scripts, maps, sprites, audio, and text over time):

| Capability | Required? | Responsibility |
|---|---|---|
| `RomProfileAdapter` | **Required** | SNES mapper (`RomMapper`), default ROM size (e.g. 2 MiB / 2.5 MiB / 4 MiB), header offset, `MemoryPoolSpec` bank pools, and `CompressionCodec` registry (`decompress`/`compress`). |
| `MapLiftAdapter` | Optional | Lifts game-specific rooms/tilemaps/collision into canonical `MapIr` and lowers edits back to ROM bytes. |
| `SpriteLiftAdapter` | Optional | Lifts game-specific 2bpp/4bpp/8bpp tiles, OAM metasprites, and RGB555 palettes into canonical `SpriteSheetIr` and lowers edits back. |
| `AudioLiftAdapter` | Optional | Lists and lifts game-specific audio track metadata into canonical `AudioTrackIr`, with optional SPC export and WAV rendering. |
| `TextAdapter` | Optional | Game-specific glyph/control-code/dictionary `decode` and `encode`. |
| `ScriptLiftAdapter` | Optional | Lifts game-specific bytecode/ASM into `GenericCfg` and prepares `GenericBankPartitioner.PartitionInput` so any game reuses Sozo's shared compiler core. |

`SozoPluginRegistry.detect(byte[] romBytes)` automatically strips an optional 512-byte SMC copier header (`RomHeaderUtils.stripSmcHeader`) before querying `plugin.matchesRom(...)`.

---

## 2. Shared Compiler Core vs. Plugin-Specific Logic

`sozo.plugin.compiler` keeps **zero game-specific dependencies** so every external game plugin gets battle-tested optimization passes for free:

| Layer | Shared in `sozo.plugin.compiler` (Game-Agnostic) | Game-Specific in External `SozoGamePlugin` |
|---|---|---|
| **Bank Partitioning & Linking** | `GenericBankPartitioner`: Union-Find contraction of hard `SAME_BANK` edges, weighted soft-affinity graph (cross-block calls + shared literals), `PoolScarcity`-aware FFD across bank pockets, deterministic 1-move / 2-swap local rebalancing, and exact call-shrinking & literal-dedup savings accounting. | Declaring `MemoryPoolSpec` bank pockets & scarcity tiers, identifying hard `SAME_BANK` constraints (e.g., 65C816 `jsr.abs`/jump tables or bank-local dialogue tables), and emitting final target bytes. |
| **Control-Flow Structuring** | `GenericCfg` + `GenericCfgStructurer`: RPO traversal, Cooper-Harvey-Kennedy immediate dominators (`idom`), reversed-CFG post-dominators (`ipdom`), natural loop detection, multi-way `Terminator.Switch` dispatch, and recursive structuring into `Seq` / `If` / `While` / `Switch` / `Return` / `LeafBlock` (with `Label`/`Goto` fallback strictly for irreducible multi-entry graphs). | Decoding game bytecode opcodes into `GenericCfg.BasicBlock` statements & terminators, and emitting game-specific DSL idioms or bytecode. |
| **Compression & Containers** | `CompressionCodec` SPI (`decompress`, `decompressWithLength`, `compress`). | Concrete codecs (LZSS, LZ77, RLE, Huffman) and game archive layouts. |
| **Canonical Media IR** | `MapIr`, `SpriteSheetIr`, `OamPiece`, `AudioTrackIr` records. | Room pointer tables, metatile formats, OAM descriptor layouts, CGRAM palette tables, and audio driver track tables. |

---

## 3. External Plugin Integration Across Sozo Modules

1. **`kintsugi` (ROM Lift / Pack / Link):** Routes `lift`/`pack` through `SozoPluginRegistry` (`--plugin-dir` or `~/.sozo/plugins/`).
2. **`luascript` (Generic Lua 5.3 DSL & 65C816 Toolkit):** Integrates with `GenericBankPartitioner` and `GenericCfgStructurer` alongside the generic `MiniCpu65816` engine and Lua 5.3 AST/parser/emitter.
3. **`sozomap` & `sozosprite` (Map & Sprite Toolchains):** Operate on canonical `MapIr` / `SpriteSheetIr` (Tiled `.tmj`/`.tsj`, Aseprite `.aseprite`/PNG, pure-Java renderers, reachability lint, OAM tiler, VRAM atlas packer, and `.patch.json` engines).
4. **`sozostudio` (Unified Web Studio):** Queries `SozoPluginRegistry` and `SozoStudioPluginRegistry` on launch and dynamically renders plugin-contributed editor tabs and palette/asset handlers.
