# SozoSprite — Game-Agnostic SNES Sprite IR, Aseprite Bridge, OAM Tiler & Atlas Packer

**SozoSprite** is Sozo's pure-Java 17 (zero-AWT, Android API 28+ safe) sprite editing, OAM tiling, VRAM atlas packing, and clean-room `.sprite.patch.json` toolchain for Super Famicom (SNES) games:

- **Canonical Sprite IR (`sozo.sozosprite.ir`):** `SpriteIr`, `SpriteGeometry` (`Anchor`, `Footprint`, `Hurtbox`, `Piece`, `Frame`), `SpritePatchIr`, `SpritePatchJson`, `SpriteBudgetReport`.
- **Aseprite Binary & PNG Bridge (`sozo.sozosprite.aseprite`, `lift`):** Lossless `.aseprite` reader/writer (`AsepriteCodec`, `AsepriteBridge`), actor JSON serializer (`SpriteActorJson`), and pure-Java frame renderer with palette-XOR preview and OAM scanline heatmap (`SpriteFrameRenderer`).
- **OAM Tiler & VRAM Atlas Packer (`sozo.sozosprite.compile`):** 8x8/16x16 OAM cover tiler (`OamTiler`), 16-tile-wide 4bpp OBJ VRAM packer (`VramAtlasPacker`), hardware budget analyzer (`SpriteBudgetAnalyzer`), and Lua animation stub exporter (`LuaSpriteStubExporter`).
- **Clean-Room `.sprite.patch.json` Engine (`sozo.sozosprite.patch`):** Structural differ, patch applier, and directional palette-consistency / OAM validator (`SozoSpriteDiffer`, `SozoSpritePatchApplier`, `SozoSpriteValidator`).

Game-specific ROM sprite lifters and packers live in external `SozoGamePlugin` (`SpriteLiftAdapter`) modules.

## Build & Test
```bash
./gradlew check
```
