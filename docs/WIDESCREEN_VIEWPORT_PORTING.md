# Porting SNES Games to Widescreen & Arbitrary Viewports in Sozo

When porting a classic Super Famicom (`256×224`, `8:7` / `4:3`) game to a native modern engine (e.g., Android landscape `16:9` / `20:9` at logical `426×224` or `480×240`, desktop ultrawide, or handhelds), hard-coded SNES screen assumptions break in predictable ways.

This guide documents Sozo's **game-agnostic viewport-porting pattern** — combining **Map-Provided Script Constants**, **Center-Anchored Camera Contracts**, and **Safe-Area UI Separation** — so that a single lifted Lua 5.3 script corpus can compile back to byte-accurate `256×224` SNES ROMs *and* run natively on widescreen viewports without hand-patching every cutscene.

---

## 1. Core Pattern: Map-Provided Constants for Cutscene & Event Lua Scripts

Vanilla SNES cutscene bytecode hardcodes raw pixel immediates that secretly assume a `256×224` viewport:
- Spawning an actor at `x = camX + 264` expecting it to enter from off-screen right (visibly **pops in** on a `426 px` widescreen display).
- Panning the camera to top-left `(camX, camY)` expecting an altar or NPC at `(camX + 128, camY + 112)` to land dead-center (lands **off-center** on wider/taller screens).
- Referencing fixed doors, stairs, shrines, or spawn slots by raw pixel coordinates.

### The Sozo `MAP` Constant Contract

Each lifted map (`.tmj` object layer + scene manifest) exports a `MAP` constant table to its Lua scripts:

```lua
-- Provided by the lifted map / runtime environment:
MAP.BOUNDS                 -- { width, height, clamp_rect = { x, y, w, h } }
MAP.ANCHORS.<name>         -- named semantic points (e.g. door_main, hearth, shrine_altar)
MAP.ACTORS.<name>          -- symbolic actor IDs instead of raw OAM/slot indices
MAP.OFFSCREEN.left(y)      -- runtime-resolved: camCenterX - viewportW/2 - margin
MAP.OFFSCREEN.right(y)     -- runtime-resolved: camCenterX + viewportW/2 + margin
MAP.OFFSCREEN.top(x)       -- runtime-resolved: camCenterY - viewportH/2 - margin
MAP.OFFSCREEN.bottom(x)    -- runtime-resolved: camCenterY + viewportH/2 + margin
MAP.CAM_CENTER(x, y)       -- center-anchored camera target (replaces SNES top-left camX/camY)
```

### Dual-Target Compilation & Runtime Resolution

| Target | How `MAP.*` Resolves | Result |
| :--- | :--- | :--- |
| **SNES ROM (`256×224`)** | `luascript` compiler constant-folds `MAP.OFFSCREEN.*` and `MAP.CAM_CENTER(x, y)` using `viewport = (256, 224)` into exact 16-bit SNES pixel immediates (`camX = x - 128`, `camY = y - 112`). | **100% round-trip & byte-budget compatible** with original hardware. |
| **Native Widescreen Engine (`16:9` / `20:9` Android, Desktop)** | Native VM evaluates `MAP.OFFSCREEN.*` and `MAP.CAM_CENTER(x, y)` against the **live viewport dimensions** and `MAP.BOUNDS.clamp_rect`. | **Zero pop-in, centered framing, zero per-cutscene hand-patching.** |

### Automated Decompiler Lifting Rule
During bytecode → Lua lifting:
1. Any actor spawn coordinate outside the vanilla camera window `[camX, camX + 256]` or `[camY, camY + 224]` can be automatically classified and emitted as `MAP.OFFSCREEN.left/right/top/bottom(...)`.
2. Any scripted camera pan `(tx, ty)` can be lifted to `MAP.CAM_CENTER(tx + 128, ty + 112)`.
3. For games with dynamically generated rooms (such as player-dug dungeon chambers or modular interiors), expose the exact same relative-geometry contract via `ROOM.CENTER`, `ROOM.ENTRANCE`, and `ROOM.BOUNDS` so static maps and dynamic rooms share one unified cutscene API.

---

## 2. Camera Clamping & Small-Room Handling

1. **Map Wider Than Viewport (`mapW > viewportW`):** Scroll smoothly in X/Y and clamp strictly to `MAP.BOUNDS.clamp_rect` so unfinished tiles beyond the original SNES camera border are never revealed.
2. **Room Narrower Than Viewport (`mapW <= viewportW`, e.g., `64×64`–`256×256` interiors or `1×1`–`4×4` caverns):**
   - **Center-clamp** the room horizontally/vertically.
   - Pad the outer widescreen wings with seamless room-theme void/earth/stone fill (or subtle dark vignette) instead of stretching pixels or exposing garbage tilemap memory.
3. **Direct Full-Screen Art (`256×224` title screens, story cards, static murals):**
   - Render pixel-crisp centered at integer/nearest scale with an ambient/dark pillarbox rather than cropping or distorting the artwork.

---

## 3. Widescreen HUD, Modals & Touch/Gamepad Separation

Expanding horizontally unlocks cleaner UX than the original `256×224` layout:
- **Safe-Area HUD Anchoring:** Pin status bars/counters to the far-left and far-right safe areas (respecting Android display cutouts / gesture insets), keeping the central action field unobstructed.
- **Widescreen Wings for Touch Controls:** Place semi-transparent virtual D-pad (left wing) and action buttons (right wing) in the extra horizontal margin, auto-hiding whenever a physical USB/Bluetooth gamepad is active.
- **Split-Pane Modals:** Replace cramped full-screen SNES overlays (maps, inventories, interactive room builders) with a 2-column widescreen layout (interactive tap-to-select map on the left, inspector/actions on the right).
- **World-Space Speech Bubbles:** Anchor dialogue bubbles to the speaker's projected screen coordinates and clamp to the safe-area viewport — eliminating fixed SNES tile-width ceilings and WRAM text buffer caps.

---

## 4. PPU & Rendering Parity Checklist

When building a native OpenGL ES / Vulkan / Canvas renderer for a Sozo-lifted game:
- **Indexed 4bpp Tile/Palette Shader:** Keep tiles indexed (`0..15`) + a `256×1` RGBA palette texture so SNES palette cycling, hit flashes, day/night tints, and runtime CGRAM subpalette swaps run at 0 ms with zero texture re-uploads.
- **Layer & Priority Sorting:** Preserve `BG2 (low) → OBJ (low) → BG1 (low) → BG2 (high) → OBJ (high) → BG1 (high) → Walk-Behind Mask Rects → BG3 / HUD → Color Math / Fade`.
- **Differential Testing Against Sylph:** Verify simulation formulas, collision, and cutscene state transitions against `SylphTestHarness` snapshots on the original ROM to catch subtle frame-timing drift early.
