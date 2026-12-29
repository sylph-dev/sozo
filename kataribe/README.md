# Kataribe

Game-agnostic canon database, story-timeline retrieval, 5-stage lore consistency checking, clean-room hygiene scanning, and stdio MCP server for the **Sozo** SNES modding platform.

Kataribe uses only Python 3 standard library (`sqlite3` + FTS5, `json`, `re`, `unittest`) with zero third-party runtime dependencies.

## Architecture

- **Clean-room BYOR (Bring Your Own ROM):** Core `kataribe` ships **zero** copyrighted ROM dumps, extracted scripts, dialogue corpora, or game-specific lore packs.
- **`KataribeGamePlugin` SPI (`kataribe.plugins`):** External game plugins live in `--plugin-dir <dir>/<slug>/plugin.py` (or local `games/<slug>/plugin.py`) and register their own schemas, namespace prefixes, ROM matchers, text extractors, script attributers, and optional flag WRAM base addresses (`event_flag_wram_base` / `room_flag_wram_base`, defaulting to `$7E:0A00` and `$7E:0A80`).
- **Canonical SQLite (+ FTS5) Schema (`schemas/canon_db_v0.sql`):** Deterministic, reproducible relational schema modeling story beat DAGs (`v_beat_reach`), dual-layer facts (`canon_jp` vs. `surface_us`), entity aliases, character voice styles, epistemic knowledge ledgers, lifted text lines, script/flag attribution, and lore invariants.
- **5-Stage Hybrid Lore Checker (`kataribe.lore_check`):** Deterministic alias, terminology, timeline-order, optional-flag precondition, epistemic secrecy, and markup checks plus Stage-3 grounded LLM judge evidence packets and strict citation validation.
- **MCP Stdio Server (`kataribe mcp`):** Exposes `kataribe_lore_query`, `kataribe_lore_timeline`, and `kataribe_lore_check` (and dotted aliases `lore.query`, `lore.timeline`, `lore.check`) over newline-delimited JSON-RPC 2.0.

## CLI Usage

```bash
# Inspect environment & SQLite FTS5 support
PYTHONPATH=src python3 -m kataribe info

# List discovered game plugins
PYTHONPATH=src python3 -m kataribe plugins --plugin-dir /path/to/plugins --json

# Build a deterministic local canon SQLite DB from a lifted Kintsugi project
PYTHONPATH=src python3 -m kataribe build-db /path/to/lifted_project \
  --plugin-dir /path/to/plugins --game example_rpg -o out/canon.sqlite

# Query lines, entities, dual-layer facts, and voice styles
PYTHONPATH=src python3 -m kataribe lore-query out/canon.sqlite "Harbor" --json

# Check a draft dialogue line at a specific story beat
PYTHONPATH=src python3 -m kataribe check out/canon.sqlite \
  "{stdbox}Draft line here.{wait}{close}" --beat beat.01_intro --speaker char.hero

# Run clean-room repository hygiene checks
PYTHONPATH=src python3 -m kataribe hygiene --root /path/to/repo

# Start the stdio MCP lore server
PYTHONPATH=src python3 -m kataribe mcp --db out/canon.sqlite
```

## Tests

```bash
python3 -m unittest discover -s tests
```
