# Sozo Studio Core

Pure game-agnostic SNES authoring IDE, Studio SDK, and embedded HTTP host (`sozo.sozostudio`).

## Architecture
`sozostudio` contains **zero** game-specific classes, routes, presets, or hardcoded game tabs. Game-specific studios plug in via Java `ServiceLoader` implementing `sozo.sozostudio.plugin.SozoStudioPlugin` and `StudioSession`.

### Routes & Web Surface
- **`/` & `/index.html`** — Modular desktop **Sozo IDE** (`web/ide/index.html`) importing `/ide/{shell,editor,play,assist}.{js,css}` as standard browser ES modules with shared CSS variables (`--bg`, `--panel`, `--text`, `--muted`, `--accent`, `--line`).
- **`/classic/`** — Preserves the classic Studio UI (including game-specific `loadWebResource(...)` overrides) with automatic `/classic/style.css` and `/classic/app.js` path rewriting, also accessible embedded inside the IDE.
- **`/api/ide/resources`, `/api/ide/resource`, `/api/ide/map`** — Integration Contract v1 endpoints: delegates to the active `StudioSession.handleApi(...)` first, with `CoreIdeResourceProvider` fallback in generic mode (discovers real workspace files, restricts writes to `mods/` overlays, enforces SHA-256 `revision` checks with `409 Conflict` on stale saves).
- **`/api/palettes/*`** — Generic 15-bit BGR555 Palette & Lighting Lab with live 0 ms CGRAM poke via `sylph_mem`. Resource index entries of kind `palette` can set a top-level string `paletteId` matching a palette list ID independently of `label`. Without it the shell uses the legacy label lookup. An unknown explicit ID does not open another palette.
- **`/api/sylph/*`, `/api/sylph-b/*`, `/embed/sylph-a/*`, `/embed/sylph-b/*`** — Hardened Sylph Web reverse proxy with automatic `X-Sylph-Password` header injection, unbuffered streaming for `/events` and `/api/play/stream`, and strict server-side argument allowlisting:
  - `sylph_state`: allows only named `save`/`list`/`load`/`delete`/`info` slots (`isSafeSegment`, no arbitrary filesystem import/export paths).
  - `sylph_sim`: enforces non-committing replay via `SAFE_SYLPH_SIM_ARGS` allowlist (`commit` must be omitted or `"none"`; rejects `auto_commit`, `commit_handle`, `commit_best`, `commit_index`, etc. with `403`).
  - `sylph_reload_rom`: restricted to paths inside `buildDir` or equal to `baseRomPath`.

### Tested Capabilities
- **Workbench (`shell.js`)**: Keyboard-accessible folder Explorer, kind filters, Quick Open (`Ctrl+K`), open tabs with dirty dot + discard confirmation + `beforeunload` guard, Back/Forward navigation history (`Alt+Left`/`Alt+Right`), contextual `?` Help popovers, bidirectional Outbound Refs & computed Inbound Backlinks with `:line` jumps, built-in Palette Lab, Live A/B Compare, and embedded `/classic/`.
- **Authoring (`editor.js`)**: Lua 5.3 syntax highlighting, live static diagnostics (strings, brackets, block balance), `Ctrl+Space` inline completions, symbols outline, Find (`Ctrl+F`), Go to Line (`Ctrl+G` & `ctx.line`), side-by-side Original/Source vs. Working/Translation diff, and revision-safe save (`Ctrl+S`, `409 Conflict` banner).
- **Play & Isolated Replay (`play.js`)**: Embedded live 60 FPS Sylph Play Mode, named checkpoint save/list/load, explicit `Resume A`/`Pause A`/`Step 1f` controls synced with iframe overlay state, optional `allow_rom_mismatch` toggle (default `false`, SRAM compatibility required), hot-reload when advertised (`pack_reload_enabled`), and isolated non-committing v2 replay tests.
- **Assisted Map Editor (`assist.js`)**: Keyboard/drag region selection (up to 256 cells), deterministic offline 4-neighbor tile widening, explicit manual structured AI JSON request/response handoff with one-time nonce token (zero silent network uploads), amber diff preview, atomic approve, discard, and revision-aware undo.

### Current Limitations
- Replay test cases and run history live in browser session memory until page reload (not yet persisted to disk).
- Assisted map editing caps selections at 256 cells per edit, supports one undo step per mount, and previews amber positions + numeric tile diffs rather than re-rendering full SNES artwork client-side.
- Generic fallback mode (`CoreIdeResourceProvider`) does not support `POST /api/ide/map` (`501`) and only allows text saves under `mods/`.

## Build & Test
```bash
# Java unit & HTTP integration tests + CLI distribution
./gradlew check installDist

# Frontend ES module syntax & unit tests (Node 20+)
for f in shell.js editor.js play.js assist.js; do
  node --check "src/main/resources/sozo/sozostudio/web/ide/$f"
done
node src/test/js/ide_modules.test.mjs
node src/test/js/ide_shell.test.mjs
```
