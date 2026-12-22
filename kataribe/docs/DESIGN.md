# Kataribe Design Overview

## Goals

Kataribe provides a game-agnostic narrative and localization consistency engine for SNES ROM modding workflows built on Sozo and Kintsugi:

1. **Deterministic Canon DB (`kataribe.db_builder`):** Compiles a lifted Kintsugi project plus game-plugin seed schemas (`beats_seed.json`, `entities_seed.json`, `facts_seed.json`, `invariants.json`, `sources_seed.json`, `speakers_seed.json`, `styles_seed.json`) into a reproducible local SQLite (+ FTS5) database (`schemas/canon_db_v0.sql`).
2. **Dual-Layer Authority (`schemas/canon_tiers.json`):** Separates original authorial world truth (`canon_jp`, Tier `A-JP`) from localized target-ROM player terminology (`surface_us`, Tier `A-US`), supporting `surface_us`, `canon_jp`, and `both` audit layers.
3. **Static Script Attribution (`kataribe.attribution`):** Links lifted text catalogs back to script callsites, event/room flags, maps, trigger kinds, and safe extension zones without requiring live emulation.
4. **5-Stage Hybrid Lore Checker (`kataribe.lore_check`):**
   - **Stage 1 (Deterministic Invariants):** Forbidden cross-region aliases (with diacritic collision guards), anachronism/term blocklists, timeline entity-introduction checks, optional-beat flag preconditions, epistemic secrecy guards (`public_secret_term_guard` with `exempt_speakers`), party-presence checks, and markup tag validation.
   - **Stage 2 (Evidence Packet Assembly):** Builds a beat-DAG-scoped evidence packet containing active facts, speaker epistemic beliefs (`knows`, `witnessed`, `believes_false`, `unaware`), voice style guide, and relevant canon lines.
   - **Stage 3 (Grounded Citation Gate):** Validates external LLM-judge objections against strict prefix, SQLite existence, and packet allow-list checks, downgrading ungrounded claims automatically.
5. **Multi-Game Plugin SPI (`kataribe.plugins`):** Discovers game packs from `--plugin-dir` (`<slug>/plugin.py` exporting `create_plugin(kataribe_root) -> KataribeGamePlugin`), falling back to the built-in `generic` plugin for any standard Kintsugi project.
6. **Clean-Room Hygiene Scanner (`kataribe.hygiene`):** Flags banned binary/ROM/save extensions, 64-byte ROM slice matches, large encoded blobs, verbatim dialogue dumps, and local absolute home paths.
