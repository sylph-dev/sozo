# SozoMap — Game-Agnostic SNES Map IR, Tiled Bridge, Patching & Renderer

**SozoMap** is Sozo's pure-Java 17 canonical map toolchain for Super Famicom (SNES) games:

- **Canonical Map IR (`sozo.sozomap.ir`):** `MapSceneIr`, `Metatile`, `CollisionType`, `MapPatchIr`, `MapPatchJson`, `MapSymbolIndex`, and `BudgetReport`.
- **Tiled `.tmj` / `.tsj` Bridge (`sozo.sozomap.lift`, `pack`):** Bidirectional emission and parsing of Tiled JSON rooms, tilesets, worlds, and 16x16 metatile atlases (`TiledEmitter`, `TiledParser`, `MetatileAtlasRenderer`, `MapCoordsExporter`).
- **Clean-Room `.map.patch.json` Engine (`sozo.sozomap.patch`):** Structural differ, patch applier (tile/stamp/auto-BG2/object ops), and static + reachability validator (`SozoMapDiffer`, `SozoMapPatchApplier`, `SozoMapValidator`).
- **Pure-Java Room PNG Renderer (`sozo.sozomap.render.MapRenderer`):** Zero-AWT indexed PNG renderer with BG1/BG2 layering, collision overlays, and object annotations.

Game-specific ROM lifters and packers live in external `SozoGamePlugin` (`MapLiftAdapter`) modules.

## Build & Test
```bash
./gradlew check
```
