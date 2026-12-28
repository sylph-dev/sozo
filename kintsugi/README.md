# Kintsugi — Game-Agnostic SNES ROM Lifter, Linker, and Mod Packager

**Kintsugi** is Sozo's Java 17 core engine for lifting Super Famicom (SNES) ROM images into a deterministic, human-editable Intermediate Representation (IR), applying clean-room stacked mod packages (`kintsugi-mod/0`), linking relocatable atoms across SNES memory pools, and exporting verified BPS v1 delta patches.

Game-specific profiles, codecs, and asset lifters live in external `SozoGamePlugin` / `KintsugiGamePlugin` JARs loaded via `--plugin-dir` or `~/.sozo/plugins/`.

## Capabilities
- **ROM Loader & Checksum Engine (`sozo.kintsugi.rom`, `pack.RomChecksumUtil`):** LoROM, HiROM, Fast HiROM, ExHiROM header parsing, optional 512-byte SMC copier header stripping, and power-of-two / non-power-of-two mirrored checksum recomputation.
- **Lifted Format v0 IR (`sozo.kintsugi.ir`, `lift`, `json`):** Canonical JSON manifest, provenance, symbols, typed relocations (`ABS16`, `LONG24`, `REL8`, `REL16`, `VIRTUAL_PTR24`, etc.), shared-byte tracking, and content-addressed `.kintsugi/raw.pack` caching.
- **Whole-ROM Linker (`sozo.kintsugi.pack.link`):** Deterministic best-fit FFD placement, `PoolScarcity` bank protection, bank compaction, optional ROM expansion tiers, branch relaxation (`BNE`/`BRA` to `BRL`), per-bank cloning, RATS tags, `.sym`/`.map` sidecars, and seeded shuffle verification.
- **Clean-Room Mod Stack (`sozo.kintsugi.mod`):** RFC 6902 JSON Patch, RFC 7396 Merge Patch, record patches, file overlays, dependency/cycle resolution, deterministic ZIP/dir diffing, and squashing.
- **Generic SNES Codecs (`sozo.kintsugi.codec`, `bps`, `ips`, `bundle`, `script`):** Indexed PNG + 2bpp/4bpp/8bpp planar tile codec, BGR555 palette codec, S-DSP 4-bit ADPCM BRR codec, 65C816 instruction tables (`Cpu65816`), KGB binary container codec, BPS v1 patch encoder/decoder (`BpsCodec`), and IPS patch encoder/decoder (`IpsCodec`, with RLE hunks, optional 3-byte truncation suffix, safe `0x454F46` `EOF`-offset handling, and configurable target-size caps).
- **Reusable Localization Toolkit (`sozo.kintsugi.text`):**
  - `ControlTagScanner` & `TagDelimiter` — lossless splitting of plain text and delimited inline control tags (such as `[PAGE]`, `[VAR:00]`, `{color:0}`).
  - `DteOptimizer` — deterministic frequency-driven Dual-Tile Encoding (DTE) and optional tiered/recursive dictionary compressor & decompressor with exact non-overlapping pair counts, configurable slot IDs and overhead, byte-savings report, and strict lossless round-trip assertion.
  - `VwfTextFitter` — pixel-width variable-width-font word wrapper and box/page fitter with configurable glyph widths, zero-width (or custom-width) control tags, explicit line/page-break tags, and structured overflow diagnostics.
  - `GlossaryChecker` — deterministic translation-table linter enforcing preferred glossary pairs, forbidden terms, and preserved placeholder/control-code tags (with optional count, order, and ignored layout-tag controls).

## Build, Test & Publish
```bash
./gradlew check
./gradlew publishToMavenLocal
```

## CLI Quick Reference
```bash
./gradlew run --args="plugins [--plugin-dir /path/to/plugins]"
./gradlew run --args="info /path/to/game.sfc [--plugin-dir /path/to/plugins]"
./gradlew run --args="lift /path/to/game.sfc -o /path/to/project [--plugin-dir /path/to/plugins]"
./gradlew run --args="pack /path/to/project -o /path/to/out.sfc [--mod mod.zip] [--verify]"
./gradlew run --args="export-bps /path/to/base.sfc /path/to/modded.sfc -o /path/to/mod.bps"
```
