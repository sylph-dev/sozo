# Sozo Studio Core

Pure game-agnostic SNES authoring IDE, Studio SDK, and embedded HTTP host (`sozo.sozostudio`).

## Studio 0.2 workflow

1. Open a resource with **Ctrl+P** or **Ctrl+K**. Use **Ctrl+Shift+P** to find commands and **Ctrl+B** to toggle Explorer. Move between tabs with the arrow keys and close a tab with **Delete**.
2. Choose **Split script** or select a map object with a script link to study the script alongside the map. Use **F12** for definitions and **Shift+F12** for references. Navigation depends on the symbols and relationships in the project index.
3. Open Search with **Ctrl+Shift+F**. Preview project replacements before applying them. Save dirty tabs first. Replacements are saved per resource, not as a single project transaction. If a revision changed, review the current contents and repeat the search rather than overwriting the newer edit.
4. In **Analysis** (internal view ID `research`), select a symbol or inspect an address. Compare the byte view with disassembly and IR where available. Record the address space, type, confidence, evidence and reproduction steps. A note about a field does not change its bytes or implement native compilation.
5. With Sylph attached, use the lab to watch memory or compare an isolated trial against a control. Check that the emulator is running the intended build before interpreting results. Review evidence before saving it. The AI handoff is manual: inspect the request before sharing it and verify suggested explanations independently.

Use **⇄** in a panel header to change docking. Drag a divider or focus it and press the arrow keys to resize it. **Home** and **End** jump to the size limits; **Enter** resets the divider. The browser remembers the layout and open tabs. Use **Reset layout** from the command palette to start over. Save edits before reloading.

## Access and sign-in

Studio listens on `127.0.0.1` by default. Without a Studio password, any local process
can use the editor and its configured emulator connections. For local sign-in, provide a
strong, unique `SOZO_STUDIO_PASSWORD` through your launcher's protected environment.
`--password` overrides it but command-line arguments may be visible to other users.
`--sylph-password` is independent: it authorizes outbound emulator requests only.
Never put credentials in URLs. Trust only the configured plugins and upstreams.

Open `/` to sign in. A form POST to `/login` creates a random server-side session
with an eight-hour lifetime. The IDE's **Sign out** button posts to `/logout`;
restarting also invalidates sessions. Existing streams stop forwarding new chunks
once their session is invalid. Sign-out does not erase local editor history. Local
CLI clients can POST form-encoded `password` and use a private cookie jar; only direct
loopback clients without browser origin metadata may omit `Origin` on writes.

**Network access requires an approved identity-restricted HTTPS ingress.** Studio
itself speaks plain HTTP. Restrict backend access to the trusted ingress, secure the
backend transport and rate-limit login there. Do not expose the listener directly.
A non-loopback bind additionally requires both a password and `--public-origin`
(e.g. `https://studio.example.org`, no path). Mount at `/`, preserve the public
`Host` and exact `Origin` on writes, and disable buffering for event and video streams.
Studio ignores forwarded headers. Public-origin cookies require HTTPS and use the
`__Host-` prefix. All session cookies are HttpOnly and SameSite=Strict. Port-specific
cookie names prevent collisions, **not isolation**: browsers share cookies across
ports. Use distinct, dedicated HTTPS hostnames for separate instances and never
share a hostname with an untrusted service.

## Architecture
`sozostudio` contains **zero** game-specific classes, routes, presets, or hardcoded game tabs. Game-specific studios plug in via Java `ServiceLoader` implementing `sozo.sozostudio.plugin.SozoStudioPlugin` and `StudioSession`.

### Routes & Web Surface
- **`/` & `/index.html`** — Modular desktop **Sozo IDE** (`web/ide/index.html`) importing `/ide/{shell,editor,play,assist,search,research}.{js,css}` and `/ide/research-lab.js` as standard browser ES modules with shared CSS variables (`--bg`, `--panel`, `--text`, `--muted`, `--accent`, `--line`).
- **`/classic/`** — Preserves the classic Studio UI (including game-specific `loadWebResource(...)` overrides) with automatic `/classic/style.css` and `/classic/app.js` path rewriting, also accessible embedded inside the IDE.
- **`/plugin/<file>` & plugin workspace views** — Serves optional plugin Web UI files returned by `SozoStudioPlugin.loadWebResource(fileName)` (single safe filename segment, `X-Frame-Options: SAMEORIGIN`). Plugins may also override `SozoStudioPlugin.workspaceViews()` with `WorkspaceViewSpec(id, label, url, title)` records (`id` matching `[a-z0-9-]+` and distinct from built-in views; `url` under `/plugin/` without `..`, `//`, backslashes, or whitespace) to add lazily loaded same-origin iframe views to the IDE top bar before **Classic**. Embedded `/plugin/*` views and `/classic/` can message the IDE shell via same-origin `window.parent.postMessage(...)` using `{type: "sozo:open", id, line?}`, `{type: "sozo:notify", message, kind?}`, and `{type: "sozo:refresh"}`.
- **`/api/ide/resources`, `/api/ide/resource`, `/api/ide/map`, `/api/ide/map-preview`** — Integration Contract v1 endpoints: delegates to the active `StudioSession.handleApi(...)` first, with `CoreIdeResourceProvider` fallback in generic mode (discovers real workspace files, restricts writes to `mods/` overlays, enforces SHA-256 `revision` checks with `409 Conflict` on stale saves, validates that saved `.map.patch.json` overlays parse as JSON objects, and optionally serves or atlas-composites confined PNG previews via `GET /api/ide/map-preview?id=…`). Read-only resources routed to the fallback viewer (such as `data`, `stats`, `audio`, or static `sprite`) may include `table: { caption?, columns, rows }` (sortable, filterable HTML table), `audio: { src, title?, kind?, loop?, downloadUrl?, downloadName?, mime? }` (inline native `<audio>` player with a `Loop` toggle and optional download link), and `gallery: [{ src, label?, caption?, id? }]` (responsive pixelated grid where non-empty `id` entries open that resource via a button); `audio.src`, `audio.downloadUrl`, and `gallery[].src` must be safe root-relative URLs (starting with `/`, not `//`, with no whitespace, backslashes, or control characters). Any valid `table`, `audio`, or `gallery` composes alongside `details`/`imageUrl` and suppresses the raw `text` `<pre>` block while keeping `text` searchable via `/api/ide/search`. Resources with `kind: "sprite"` and `detail.grid` route to `assist.js` alongside `map` and `room` (using the same `editable: true`, `id`, `revision`, and `grid` payload contract, including `grid.animations` and pixelated zoom). Plugin endpoints serving seekable media (such as `.wav`) can call `StudioHttpUtil.sendBytesWithRange(...)` for single-range `bytes=` (`206` / `416` / `Accept-Ranges: bytes`) responses.
- **`GET /api/ide/search?q=…`** — Optional plugin accelerator for literal, case-insensitive text search. Return `{results:[{id,line,text}]}` with one-based line numbers and the matching line text. Set `truncated:true` for partial results.
- **`/api/research`** — GET the current snapshot and POST JSON `{revision,entry}` or `{revision,delete:id}`. A stale revision returns `409`. Records live under `.sozo/research/` in the project, scoped by the base ROM’s SHA-256 (excluding a detected copier header). Without a base ROM, the project path selects a separate notebook. Back up this directory with your project; it may contain private notes or traces. See the [Analysis guide](RESEARCH.md) for details.
- **`/api/replays`** — GET the current replay snapshot (`{version,rom,revision,cases,history}`) and POST JSON with `{revision}` plus one of `case`, `deleteCase`, `appendHistory` (capped at 200 persisted entries), or `clearHistory:true`. A stale revision returns `409 Conflict` with `{current}` so clients can reload cleanly. Records live under `.sozo/replays/`, scoped by the same base ROM SHA-256 (or project path when no base ROM is configured) as `.sozo/research/`.
- **`/api/palettes/*`** — Generic 15-bit BGR555 Palette & Lighting Lab with live 0 ms CGRAM poke via `sylph_poke` (`space: "cgram"`, `address` byte offset; `sylph_mem` remains accepted as a legacy alias in `SAFE_SYLPH_TOOLS`). Resource index entries of kind `palette` can set a top-level string `paletteId` matching a palette list ID independently of `label`. Without it the shell uses the legacy label lookup. An unknown explicit ID does not open another palette.
- **`/api/sylph/*`, `/api/sylph-b/*`, `/embed/sylph-a/*`, `/embed/sylph-b/*`** — Hardened Sylph Web reverse proxy with automatic `X-Sylph-Password` header injection, unbuffered streaming for `/events` and `/api/play/stream`, on-demand ROM/patch reload/swap, bidirectional A/B state sync, and strict server-side argument allowlisting:
  - `POST /api/sylph/rom/swap` & `POST /api/sylph-b/rom/swap`: supports `application/json` `{source: "current"|"base"|"packed", mode?: "keep_state"|"load_state"|"cold_boot", slot?, allow_rom_mismatch?}` (server-side path resolution only; rejects client-supplied paths) and `application/octet-stream` raw `.sfc`/`.smc` upload (capped at 16 MiB with `413` on overflow) or `.bps`/`.ips` patch upload (capped at 4 MiB, applied in-memory server-side against `--base-rom` with optional 512-byte copier header stripping via `BpsCodec`/`IpsCodec`, rejecting with `400` if no base ROM is configured or patch is malformed, `409` on BPS CRC/size mismatch, and forwarding the patched `.sfc` bytes plus sanitized headers and `X-Sylph-Password` to Sylph).
  - `POST /api/sylph/sync-state` (and legacy `POST /api/sylph/sync-ab`): safely transfers save-state bytes between Sylph A and B through a private server-managed temp file (deleted immediately; never accepts or exposes paths). Accepts `{from?: "a"|"b", to?: "a"|"b", allow_rom_mismatch?: boolean, align_pause?: boolean, step_frames?: 0..8}` so both instances land paused on the same checkpoint.
  - `POST /api/pack-and-reload`: accepts optional `{target, mode, slot, allow_rom_mismatch}`, validates before packing, tracks the latest packed ROM for `source: "packed"`, and returns reloaded ROM metadata (`rom_name`, `mode`, `loaded_slot`, `frame`, `state_hash`) when reported by Sylph.
  - `sylph_state`: allows only named `save`/`list`/`load`/`delete`/`info` slots (`isSafeSegment`, no arbitrary filesystem import/export paths).
  - `sylph_sim`: enforces non-committing replay via `SAFE_SYLPH_SIM_ARGS` allowlist (`commit` must be omitted or `"none"`; rejects `auto_commit`, `commit_handle`, `commit_best`, `commit_index`, etc. with `403`).
  - `sylph_reload_rom`: allows omitted/blank `path` (reload current ROM from disk) or paths inside `buildDir` / equal to `baseRomPath`, and validates `mode` (`keep_state`, `load_state`, `cold_boot`) and safe named `slot`.
  - `sylph_lockstep`: allows `status`, `regions`, `configure`, `step`, `save_pair`, `load_pair`, `list_pairs`, `delete_pair`, and `diff` (`screen|wram|rom|symbols`), rejecting `path`/`file` keys and unsafe slot identifiers.
- **`/api/regions*`, `/api/sylph-region/{id}/*`, `/embed/sylph-region/{id}/*`, `/api/sylph/lockstep`, `/api/sylph/regions`** — Multi-region localization metadata, bounded ROM read/diff (`1..65536` bytes), cross-region import verification, and per-region Sylph proxy/embed routes (details below).

## Multi-Region & Localization Projects

Studio supports clean-room, multi-ROM localization workflows while keeping single-ROM projects completely unchanged. Region IDs are lowercase slugs matching `^[a-z0-9][a-z0-9_-]{0,31}$` (default primary: `main`; `imports`, `all`, and `lockstep` are reserved).

### CLI flags & local overrides
```bash
sozostudio --project /path/to/project \
  --region us --rom /path/to/region_a.sfc \
  --region-rom jp=/path/to/region_b.sfc \
  --region-sylph-region jp=jp \
  --region-project jp=/path/to/region_b_project \
  --sylph-url http://127.0.0.1:9999 \
  --sylph-password <password>
```
- `--region <id>` — names the primary region (default `main`).
- `--region-rom <id>=<path>` — repeatable; binds an additional local BYOR ROM image.
- `--region-sylph-url <id>=<url|none>` — repeatable; binds a dedicated Sylph Web base URL for `<id>` instead of sharing `--sylph-url` (`none` clears a local override).
- `--region-sylph-region <id>=<sylphRegionId>` — repeatable; maps `<id>` to a Sylph region ID on the shared `--sylph-url` (defaults to `<id>`).
- `--region-project <id>=<dir>` — repeatable; binds an optional secondary lifted project directory for read-only resource and palette inspection (`?region=<id>`).

Optional machine-local defaults can be stored in the git-ignored `<project>/.sozo/local-regions.json` (`schema: "sozo-local-regions/1"`, optional `primary_region`, and `regions.<id>.{rom, sylph_url, sylph_region, project_dir}`; relative paths resolve against `<project>`). Explicit CLI flags always take precedence.

### Trackable BYOR manifest (`ir/kintsugi/localization.json`)
Created only on write; projects without it behave identically to before. Stores strictly zero filesystem paths and zero ROM bytes (unknown keys are rejected):
- `schema`: `"sozo-localization/1"`
- `primary_region`: primary region slug
- `regions`: `[{id, label, role, expected_sha256?, size_bytes?, mapper?, notes?}]`
- `imports`: `[{id, target_resource, source_region, kind, source_resource?, source_span?, mode?, notes?}]` where `kind` is `asset|code|palette|text|map|sprite|audio|raw`, `mode` is `reference|overlay|patch` (default `reference`), and `source_span` accepts `"0xSTART..0xEND"` (inclusive), `"0xSTART+0xLEN"`, or `{"offset": ..., "length": ...}` (mutually exclusive with `source_resource`).

### REST endpoints & proxy routing
All state-changing routes inherit `StudioAuth` (`Host`/`Origin`/`Sec-Fetch-Site` and session cookie checks) and bounded JSON body reads. Region JSON responses never expose host filesystem paths (`rom_name` carries the basename only).
- `GET /api/regions` — merged declared/bound region statuses (also echoed compactly as `primary_region`, `multi_region`, and `regions` on `GET /api/status`) plus `imports_count`.
- `PUT /api/regions/{id}` / `DELETE /api/regions/{id}` — create/update metadata (pass `"capture_sha256": true` to pin the loaded local ROM's headerless SHA-256, size, and mapper) or remove a non-primary declared region.
- `GET /api/regions/{id}/read?offset=0x...&length=...` — bounded (`1..65536` bytes) read-only slice returning `hex`, `base64`, and `sha256`.
- `GET /api/regions/{id}/diff?other=<id2>&offset=0x...&other_offset=0x...&length=...[&limit=...]` — bounded (`1..65536` bytes) byte diff returning `diff_count`, `truncated`, and `diffs`.
- `GET /api/regions/imports`, `POST /api/regions/imports`, `DELETE /api/regions/imports/{id}`, `POST /api/regions/imports/resolve` — manage and verify imports (returns `{id, ok, status, bytes, sha256?, error?}` metadata only, never raw ROM blobs).
- `/api/sylph-region/{id}/*` & `/embed/sylph-region/{id}/*` — routes to a dedicated `--region-sylph-url` when set, otherwise forwards to the shared `--sylph-url` enforcing `?region=<sylphRegion>` and injecting `"region"` into `POST /api/tool` JSON bodies (with `SAFE_SYLPH_TOOLS` enforcement, HTML path rewriting, and `X-Accel-Buffering: no` + `Cache-Control: no-store` on `/events` and `/api/play/stream`).
- `GET/POST /api/sylph/lockstep` & `GET /api/sylph/regions` — proxies to the primary Sylph server and degrades gracefully to `{ok: false, supported: false, ...}` when Sylph is offline or predates multi-ROM support.
- `?region=<id>` on `/api/ide/*`, `/api/palettes/*`, and `/api/research/*` — reads from the bound secondary project directory (read-only) or targets that region's ROM and Sylph stream; returns `404` JSON instead of silently falling back to the primary region when an explicitly requested secondary region has no bound project directory.

### Plugin SPI
`SozoStudioServer.Config` remains source-compatible with its 11-, 14-, 16-, and 18-argument constructors and adds `RegionBinding`, `primaryRegion()`, `regions()`, `regionIds()`, `regionBinding(id)`, `regionRomPath(id)`, `hasMultipleRegions()`, and `PluginReloadConfig` (`pluginReload()`). `CoreStudioHost` exposes `LocalizationStore` and `CrossRegionResolver` (with headerless ROM slicing and strict `ProjectPaths` / symlink-escape confinement), and `StudioSession` extends `AutoCloseable` with optional default hooks `attachRegions(RegionContext)`, `supportsRegionIde()`, and `close()`.

## Plugin Hot-Reload & Live Web Overrides

Development-time hot-reload is **off by default** and activates only when `--plugin-classpath` (or `-Dsozo.pluginClasspath`) is configured. Each reload loads the plugin into a fresh, parallel-capable `ChildFirstPluginClassLoader` (copying `.jar`/`.zip` entries into a per-generation temp directory so Gradle overwrites never corrupt open archives; directory entries are read directly), atomically swaps the active generation while draining in-flight requests (up to 5 s), and rolls back automatically on any `Throwable` without restarting the HTTP server, dropping the Sylph proxy, or invalidating active login cookies.

### CLI flags & system properties
```bash
# Pair with continuous Gradle builds in another terminal:
#   ./gradlew -t :jar      (when pointing at build/libs/*.jar)
#   ./gradlew -t :classes  (when pointing at build/classes/java/main:build/resources/main)
sozostudio --project /path/to/project \
  --plugin-classpath /path/to/sample-plugin/build/libs/sample-plugin.jar \
  --plugin-web-dir /path/to/sample-plugin/src/main/resources/sozo/sample/web \
  --watch-plugin --watch-interval-ms 500
```
- `--plugin-classpath <entries>` — repeatable; platform path-separator-delimited (`:` on Unix, `;` on Windows) JAR/ZIP or directory entries (default fallback: `-Dsozo.pluginClasspath`).
- `--plugin-class <fqcn>` — optional `SozoStudioPlugin` implementation class name (default: `ServiceLoader` discovery inside the plugin classpath, or the `pluginOverride` class when constructed programmatically; fallback: `-Dsozo.pluginClass`).
- `--plugin-parent-packages <pkgs>` — repeatable; comma-separated additional package prefixes delegated parent-first (e.g. `com.example.shared.*`).
- `--plugin-web-dir <dir>` — optional on-disk directory checked before the plugin classloader for `/plugin/*` and `/classic/plugin/*` requests (works standalone or alongside `--plugin-classpath`; fallback: `-Dsozo.pluginWebDir`). Strictly symlink-confined via `toRealPath()`, rejects traversal and NUL/encoded separators, and emits `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`.
- `--watch-plugin` — runs a daemon metadata poller over `--plugin-classpath` and reloads after a `400 ms` quiet window once files finish changing (requires `--plugin-classpath`).
- `--watch-interval-ms <ms>` — poll interval in milliseconds (default `500`, clamped to `100..60000`).

### Control endpoints
Both routes sit behind `StudioAuth` (session cookie + same-origin/CSRF checks) and return **`404`** when hot-reload is disabled:
- `GET /api/dev/plugin` — returns `{enabled, generation, plugin_class, loaded_at, watching, web_dir_enabled, classpath_entries_count, last_reload_ms, reload_count, last_error}` (never exposes raw host filesystem paths).
- `POST /api/dev/plugin/reload` — triggers a serialized reload and returns `200` `{ok: true, generation, elapsed_ms, plugin_class}` or `500` `{ok: false, generation, error}` (sanitized) while keeping the previous generation live.

### Parent-first SPI boundary
`ChildFirstPluginClassLoader` delegates standard JDK and Sozo core/SPI packages parent-first so SPI interfaces share one defining loader across host and plugin:
`java.*`, `javax.*`, `jdk.*`, `sun.*`, `com.sun.*`, `org.w3c.dom.*`, `org.xml.sax.*`, `sozo.plugin.*`, `sozo.kintsugi.*`, `sozo.luascript.*`, `sozo.sozomap.*`, `sozo.sozosprite.*`, and `sozo.sozostudio.*` (plus any `--plugin-parent-packages` entries). All other classes and resources resolve child-first before falling back to the parent classloader, so newly built plugin bytecode reloads cleanly even when an older plugin JAR is also present on the JVM application classpath.

### Plugin cleanup contract
Override `StudioSession.close()` to shut down background threads, executors, file watchers, open archive/file handles, and any static or global references held by your plugin. Studio invokes `close()` after in-flight requests drain (and before closing the old `URLClassLoader` and deleting its temp copy directory) to prevent Metaspace leaks across repeated reloads.

### Lockstep UI
Single-ROM workspaces hide all extra multi-region controls (leaving a brief hint inside **Analysis → Regions**). When multiple regions are present, the IDE adds a compact top-bar **Region** selector (collapsing its text label below `1400px`), **Analysis → Regions** (region table with SHA-256 capture, cross-region imports table with **Verify All**, and quick ROM byte diff), and **A/B Compare** / **Play & Tests** controls for Region A/B pickers, **Lockstep** (using `POST /api/sylph/lockstep` on shared multi-ROM Sylph and `postMessage` input mirroring for dedicated servers), audio source (`A` / `B` / `Mute`), paired checkpoints (`Save Pair` / `Load Pair`), and **Diff Screen**.

### Workspace modules
- **Workbench (`shell.js`)**: Keyboard-accessible folder Explorer, kind filters, open tabs with dirty dot + discard confirmation + `beforeunload` guard, Back/Forward navigation history (`Alt+Left`/`Alt+Right`), contextual `?` Help popovers, bidirectional Outbound Refs & computed Inbound Backlinks with `:line` jumps, built-in Palette Lab, Live A/B Compare (with 3-way `Both` / `A only` / `B only` input routing and compact ROM Reload / Swap controls), and embedded `/classic/`.
- **Authoring (`editor.js`)**: Lua 5.3 syntax highlighting, live static diagnostics (strings, brackets, block balance), `Ctrl+Space` inline completions, symbols outline, Find (`Ctrl+F`), Go to Line (`Ctrl+G` & `ctx.line`), side-by-side Original/Source vs. Working/Translation diff, and revision-safe save (`Ctrl+S`, `409 Conflict` banner).
- **Play & Isolated Replay (`play.js`)**: Embedded live 60 FPS Sylph Play Mode (with forwarded `Space` play/pause, hold `Tab` 2× fast-forward, `Backspace` rewind, and `ESDF`/Arrows + `IJKL`/`A`/`;`/`V`/`N` pad keys), compact ROM/Patch Reload & Swap strip (Target A/B, `Keep state` / `Load state` / `Cold boot`, independent `Allow ROM mismatch (size/mapper)` checkbox, `Reload ROM`, `Pack & Reload`, and `.sfc`/`.smc`/`.bps`/`.ips` upload), 1-click **Sync A → B** / **Sync B → A** (when both targets are configured, also available in the A/B Compare toolbar), named checkpoint save/list/load, explicit `Resume A`/`Pause A`/`Step 1f` controls synced with iframe overlay state, optional replay `allow_rom_mismatch` toggle (default `false`, SRAM compatibility required), and isolated non-committing v2 replay tests persisted to `.sozo/replays/` (with `409 Conflict` reload recovery, run-history clear, and in-memory fallback when offline).
- **Assisted Map Editor (`assist.js`)**: Keyboard/drag region selection (up to 256 cells), deterministic offline 4-neighbor tile widening, explicit manual structured AI JSON request/response handoff with one-time nonce token (zero silent network uploads), rendered pixel-art room/tileset preview (when `imageUrl`/`previewUrl` or `tilesetUrl`/`grid.tileset` is supplied by the provider, including live proposed target-tile artwork under a translucent amber tint, falling back cleanly to solid amber diff overlays and HSL tile colors when no artwork is provided), atomic approve, discard, and revision-aware undo/redo. Plugins can expose selectable geometry, terrain brushes, animation frames and checkpoint-backed play. A checkpoint restores recorded state, not an arbitrary coordinate warp. Check the plugin’s warnings before capturing or restoring state.

### Editing and history

- **Text:** Undo and redo track up to 100 steps (four million characters, retaining at least one step). History stores up to 20 snapshots and 500,000 characters per project file in this browser. Restoring a snapshot changes the buffer, not the file on disk. Use History to clear saved text on shared devices.
- **Maps:** Use **Inspect/move** to select objects or **Select cells** to bypass objects. Use arrows and Shift+arrows to adjust a selection, then Enter to preview and **Approve** to apply. A terrain brush paints a rectangle; collision swaps move both tiles and their artwork. Use **Ctrl+Z** and **Ctrl+Y** or the toolbar for undo and redo. Frame overlays, zoom and animation previews depend on the map and provider.

### Current Limitations
- Assisted map editing caps selections at 256 cells per edit; when a provider supplies neither a rendered preview image (`imageUrl`/`previewUrl`) nor a tile atlas (`tilesetUrl`/`grid.tileset`), it falls back to hashed HSL cells and solid amber tile-diff overlays.
- Generic fallback mode (`CoreIdeResourceProvider`) does not support `POST /api/ide/map` (`501`) and only allows text saves under `mods/` (`.map.patch.json` files are validated as JSON objects on save).

## Build & Test
```bash
# Java unit & HTTP integration tests + Node.js ES module check/test (jsTest) + CLI distribution
./gradlew check installDist

# Or run the Node.js checks standalone (Node 22.7+)
for f in src/main/resources/sozo/sozostudio/web/ide/*.js; do
  node --check "$f" || exit 1
done
node --test src/test/js/*.test.mjs
```
