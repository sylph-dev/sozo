# Kintsugi Architecture (`Lifted Format v0`)

Kintsugi decouples **how a SNES ROM is stored and linked** (game-agnostic core) from **how a specific game formats its assets** (external `KintsugiGamePlugin` JARs).

## Pipeline Stages
1. **Lift (`ProjectLifter`):** Detects the matching `GameProfile` via `ProfileRegistry` (populated by `KintsugiGamePlugin`s), runs prioritized `LiftContributor`s and `RegionCodec`s, emits canonical IR JSON (`manifest.json`, `provenance.json`, `symbols.json`, `relocations.json`), and caches original raw bytes in `.kintsugi/raw.pack`.
2. **Mod Overlay (`ModApplier`, `ModResolver`, `ModStack`):** Resolves dependency order (`requires`, `load_after`), rejects conflicts and binary/ROM leaks, and applies clean-room patches onto an in-memory copy-on-write `ProjectFileOverlay`.
3. **Pack & Link (`ProjectPacker`, `RomLinker`):** Re-encodes dirty atoms via `CodecRegistry`, passes through clean non-injective atoms verbatim, enforces clean injective byte-exactness, resolves symbols and 12 typed `RelocKind`s, compacts or expands pools as configured, updates the SNES checksum, and emits `.sym`/`.map` sidecars.
4. **Distribution (`BpsCodec`):** Exports deterministic BPS v1 delta patches (`export-bps`) verified against source, target, and patch CRC32s.
