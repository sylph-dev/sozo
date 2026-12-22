# Sozo Studio Core

Pure game-agnostic SNES authoring Studio SDK and embedded HTTP host (`sozo.sozostudio`).

## Architecture
`sozostudio` contains **zero** game-specific classes, routes, presets, or UI tabs. External game-specific studios plug in via Java `ServiceLoader` implementing `sozo.sozostudio.plugin.SozoStudioPlugin`.

### Provided by Sozo Studio Core
- **`SozoStudioPlugin` & `StudioSession` SPI**: Register game-specific REST endpoints, status enrichment, Web UI bundles, featured BGR555 palettes, and ROM packing hooks.
- **Generic BGR555 Palette & Lighting Lab**: Edit `ir/kintsugi/palettes/pal_*.json` swatches + saturation/brightness/warmth sliders and live-poke CGRAM (`sylph_mem`) at 0 ms.
- **Embedded Sylph Live Play & A/B Art-Style Comparator**: Authenticated reverse proxy (`/embed/sylph-a/*`, `/embed/sylph-b/*`, `/api/sylph/*`, `/api/sylph-b/*`) with SSE streaming, Split-Wipe Slider, Side-by-Side, Tab A/B Flip, lockstep keyboard forwarding, `Sync State A → B`, `Pack & Hot-Reload`, and side-by-side PNG snapshot export.

## Build & Test
```bash
./gradlew check installDist
```
