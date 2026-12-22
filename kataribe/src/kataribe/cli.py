"""Command-line interface for Kataribe."""

from __future__ import annotations

import argparse
import json
import sys
import tempfile
from contextlib import closing
from pathlib import Path
from typing import Any, Sequence

from . import CANON_DB_SCHEMA_VERSION, DEFAULT_NAMESPACE, __version__
from .db import build_canon_db, open_readonly, probe_sqlite
from .hygiene import scan_tree
from .kintsugi import KintsugiCli
from .mcp import serve_stdio
from .paths import resolve_paths
from .pipeline import KataribePipeline
from .plugins import KataribePluginRegistry
from .query import db_stats, get_line, list_flags, list_zones, search_lines


def _parse_map_arg(raw: str | None) -> int | None:
    if raw is None:
        return None
    s = raw.strip().lower()
    if s.startswith("map."):
        return int(s[4:], 16)
    if s.startswith(("0x", "$")):
        return int(s.lstrip("$"), 16)
    return int(s, 10)


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="kataribe",
        description="Kataribe — lore-only canon DB, attribution, and consistency-checking tooling for Sozo.",
    )
    sub = parser.add_subparsers(dest="command")

    sub.add_parser("version", help="Print Kataribe version.")
    sub.add_parser("info", help="Inspect Python/SQLite capabilities and resolved paths.")
    plg = sub.add_parser("plugins", help="List discovered Kataribe game plugins.")
    plg.add_argument("--plugin-dir", type=Path, default=None, help="Optional extra plugin directory.")
    plg.add_argument("--json", action="store_true", help="Emit JSON output.")

    hyg = sub.add_parser(
        "hygiene",
        help="Scan the repository for banned terms, internal paths, and copyrighted content.",
    )
    hyg.add_argument("--root", type=Path, default=None, help="Root directory to scan (default: kataribe/).")
    hyg.add_argument("--rom", type=Path, default=None, help="Optional ROM file for 64-byte slice check.")
    hyg.add_argument("--lifted-tsv", type=Path, default=None, help="Optional `kintsugi text export` TSV.")
    hyg.add_argument("--extra-file", type=Path, action="append", default=[], help="Extra file to scan.")
    hyg.add_argument(
        "--include-ignored",
        action="store_true",
        help="Also scan normally ignored directories (e.g. out/, data/).",
    )

    bdb = sub.add_parser(
        "build-db",
        help="Build a deterministic local SQLite (+ FTS5) canon DB from a lifted project or ROM.",
    )
    bdb.add_argument("source", nargs="?", type=Path, default=None, help="Lifted project dir or SNES ROM.")
    bdb.add_argument("--lifted", type=Path, default=None, help="Alias for positional source directory.")
    bdb.add_argument("-o", "--out", type=Path, required=True, help="Output SQLite DB path (must be gitignored).")
    bdb.add_argument("--game", default=None, help="Explicit game plugin ID (e.g. generic or an installed plugin).")
    bdb.add_argument("--plugin-dir", type=Path, default=None, help="Optional extra plugin directory.")
    bdb.add_argument("--no-attribution", action="store_true", help="Skip static .kasm script/flag attribution.")
    bdb.add_argument("--json", action="store_true", help="Print build report as JSON.")

    qry = sub.add_parser("query", help="Query a local canon SQLite database (FTS5, IDs, flags, zones, stats).")
    qry.add_argument("db", type=Path, help="Path to local canon SQLite DB.")
    qry.add_argument("q", nargs="?", default="", help="FTS5 search query text.")
    qry.add_argument("--stats", action="store_true", help="Print DB metadata and row counts.")
    qry.add_argument("--line-id", default=None, help="Fetch a single line with refs, flags, and mentions.")
    qry.add_argument("--engine", choices=("dialogue", "menu", "credits", "sprite"), default=None)
    qry.add_argument("--map", dest="map_arg", default=None, help="Filter by map ID (e.g. 1, 0x01, map.01).")
    qry.add_argument("--zone", default=None, help="Filter by extension zone ID.")
    qry.add_argument("--speaker", default=None, help="Filter by speaker entity ID.")
    qry.add_argument("--flags", choices=("used", "free", "reserved", "unknown"), default=None, help="List flags by status.")
    qry.add_argument("--space", choices=("event", "room"), default=None, help="Filter --flags by space.")
    qry.add_argument("--zones", action="store_true", help="List curated safe extension zones.")
    qry.add_argument("--limit", type=int, default=20)
    qry.add_argument("--json", action="store_true", help="Emit JSON output.")

    lq = sub.add_parser("lore-query", help="Search lines, dual-layer facts, entities, aliases, and styles.")
    lq.add_argument("db", type=Path, help="Path to local canon SQLite DB.")
    lq.add_argument("q", help="Search query text.")
    lq.add_argument("--beat", dest="beat_id", default=None, help="Upper-bound beat ID (DAG-scoped).")
    lq.add_argument("--entity", dest="entity_id", default=None, help="Filter by entity ID.")
    lq.add_argument("--map", dest="map_arg", default=None, help="Filter by map ID (e.g. map.01).")
    lq.add_argument(
        "--kind",
        action="append",
        choices=("line", "fact", "entity", "alias", "style"),
        default=None,
        help="Restrict result kinds (repeatable).",
    )
    lq.add_argument("--limit", type=int, default=20)
    lq.add_argument("--json", action="store_true", help="Emit JSON output.")

    tl = sub.add_parser("timeline", help="Inspect ordered story beats, flags, facts, and knowledge snapshots.")
    tl.add_argument("db", type=Path, help="Path to local canon SQLite DB.")
    tl.add_argument("--entity", dest="entity_id", default=None)
    tl.add_argument("--from-beat", default=None)
    tl.add_argument("--to-beat", default=None)
    tl.add_argument("--include-knowledge", action="store_true")
    tl.add_argument("--json", action="store_true", help="Emit JSON output.")

    chk = sub.add_parser("check", help="Run the 5-stage lore consistency & epistemic checker on draft text.")
    chk.add_argument("db", type=Path, help="Path to local canon SQLite DB.")
    chk.add_argument("draft_pos", nargs="?", default=None, help="Draft markup string.")
    chk.add_argument("--draft-file", type=Path, default=None, help="Read draft markup from a UTF-8 file.")
    chk.add_argument("--beat", dest="beat_id", required=True, help="Target story beat ID.")
    chk.add_argument("--speaker", dest="speaker_id", default=None)
    chk.add_argument("--listener", dest="listener_ids", action="append", default=[])
    chk.add_argument("--flag", dest="flags_set", action="append", default=[])
    chk.add_argument("--line-id", dest="target_line_id", default=None)
    chk.add_argument("--layer", choices=("surface_us", "canon_jp", "both"), default="surface_us")
    chk.add_argument("--mode", choices=("deterministic", "hybrid"), default="deterministic")
    chk.add_argument("--judge-response", type=Path, default=None, help="Optional Stage 3b JSON file.")
    chk.add_argument("--json", action="store_true", help="Emit JSON output.")

    mcp = sub.add_parser("mcp", help="Run the newline-delimited stdio JSON-RPC 2.0 lore MCP server.")
    mcp.add_argument("--db", type=Path, default=None, help="Optional path to local canon SQLite DB.")
    mcp.add_argument(
        "--tool-style",
        choices=("underscore", "dotted"),
        default="underscore",
        help="Wire naming style advertised by tools/list (default: underscore; both accepted on tools/call).",
    )

    return parser


def _cmd_build_db(args: argparse.Namespace, paths: Any) -> int:
    source = args.source or args.lifted
    if source is None:
        print("Error: build-db requires a lifted project directory or ROM path.", file=sys.stderr)
        return 2
    source = source.expanduser().resolve()
    if not source.exists():
        print(f"Error: input path not found: {source}", file=sys.stderr)
        return 1

    try:
        if source.is_file():
            reg = KataribePluginRegistry.discover(
                kataribe_root=paths.kataribe_root,
                plugin_dir=args.plugin_dir,
            )
            plugin = reg.resolve(game_id=args.game, rom_bytes=source.read_bytes())
            if plugin.text_extractor is not None:
                report = build_canon_db(
                    source,
                    args.out,
                    game_id=plugin.game_id,
                    plugin_dir=args.plugin_dir,
                    include_attribution=not args.no_attribution,
                )
            else:
                kcli = KintsugiCli(paths.kintsugi_bin)
                with tempfile.TemporaryDirectory(prefix="kataribe-lift-") as tmp:
                    lifted = Path(tmp) / "proj"
                    res = kcli.lift(source, lifted)
                    if res.returncode != 0:
                        print(f"Error: kintsugi lift failed (rc={res.returncode}): {res.stderr.strip()}", file=sys.stderr)
                        return 1
                    report = build_canon_db(
                        lifted,
                        args.out,
                        game_id=args.game,
                        plugin_dir=args.plugin_dir,
                        include_attribution=not args.no_attribution,
                    )
        else:
            report = build_canon_db(
                source,
                args.out,
                game_id=args.game,
                plugin_dir=args.plugin_dir,
                include_attribution=not args.no_attribution,
            )
    except (NotImplementedError, OSError, ValueError, RuntimeError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1

    if args.json:
        payload = {
            "out_path": str(report.out_path),
            "sha256": report.sha256,
            "size_bytes": report.size_bytes,
            "counts": report.counts,
        }
        print(json.dumps(payload, indent=2, sort_keys=True))
    else:
        print(f"output: {report.out_path}")
        print(f"size_bytes: {report.size_bytes}")
        print(f"sha256: {report.sha256}")
        for key in sorted(report.counts):
            print(f"  {key}: {report.counts[key]}")
    return 0


def _cmd_query(args: argparse.Namespace) -> int:
    try:
        map_id = _parse_map_arg(args.map_arg)
    except ValueError as exc:
        print(f"Error: invalid --map value: {exc}", file=sys.stderr)
        return 2
    try:
        with closing(open_readonly(args.db)) as con:
            if args.stats:
                data: Any = db_stats(con)
                if args.json:
                    print(json.dumps(data, indent=2, sort_keys=True))
                else:
                    print("meta:")
                    for k, v in data["meta"].items():
                        print(f"  {k}: {v}")
                    print("counts:")
                    for k, v in data["counts"].items():
                        print(f"  {k}: {v}")
                return 0
            if args.line_id is not None:
                row = get_line(con, args.line_id)
                if row is None:
                    print(f"Line not found: {args.line_id}", file=sys.stderr)
                    return 1
                print(json.dumps(row, indent=2, sort_keys=True, ensure_ascii=False))
                return 0
            if args.flags is not None:
                rows = list_flags(con, status=args.flags, space=args.space, limit=args.limit)
                if args.json:
                    print(json.dumps(rows, indent=2, sort_keys=True))
                else:
                    for r in rows:
                        print(f"{r['flag_id']}\t{r['wram_addr']}\tbit={r['bit_index']}\t{r['status']}\t{r['first_state'] or '-'}")
                return 0
            if args.zones:
                rows = list_zones(con)
                if args.json:
                    print(json.dumps(rows, indent=2, sort_keys=True))
                else:
                    for r in rows:
                        print(f"{r['zone_id']}\t{r['risk']}\t{r['min_beat_id'] or '-'}..{r['max_beat_id'] or '-'}\t{r['map_ids_json']}")
                return 0
            rows = search_lines(
                con,
                args.q,
                engine=args.engine,
                map_id=map_id,
                zone_id=args.zone,
                speaker_id=args.speaker,
                limit=args.limit,
            )
            if args.json:
                print(json.dumps(rows, indent=2, sort_keys=True, ensure_ascii=False))
            else:
                for r in rows:
                    print(
                        f"{r['line_id']}\t{r['engine']}\t"
                        f"{'map.%02x' % r['map_id'] if r['map_id'] is not None else '-'}\t"
                        f"{r['speaker_entity_id'] or '-'}\t{r['plain_text']}"
                    )
            return 0
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1


def _cmd_lore_query(args: argparse.Namespace, paths: Any) -> int:
    pipeline = KataribePipeline(db_path=args.db, paths=paths)
    try:
        res = pipeline.lore_query(
            {
                "q": args.q,
                "beat_id": args.beat_id,
                "entity_id": args.entity_id,
                "map_id": args.map_arg,
                "kinds": args.kind,
                "limit": args.limit,
            }
        )
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps(res, indent=2, sort_keys=True, ensure_ascii=False))
    else:
        print(
            f"lore-query q={args.q!r} beat={args.beat_id or '-'} "
            f"lines={len(res.get('lines', []))} facts={len(res.get('facts', []))} "
            f"entities={len(res.get('entities', []))} aliases={len(res.get('aliases', []))} "
            f"styles={len(res.get('styles', []))}"
        )
        for ent in res.get("entities", []):
            print(f"  [entity] {ent['entity_id']} ({ent['surface_us']} / {ent['canon_jp']})")
        for fact in res.get("facts", []):
            v = "verified" if fact.get("verified") else "unverified"
            print(f"  [fact]   {fact['fact_id']} [{v}] {fact['surface_us']}")
        for line in res.get("lines", []):
            print(f"  [line]   {line['line_id']} {line['plain_text']}")
    return 0


def _cmd_timeline(args: argparse.Namespace, paths: Any) -> int:
    pipeline = KataribePipeline(db_path=args.db, paths=paths)
    try:
        res = pipeline.lore_timeline(
            {
                "entity_id": args.entity_id,
                "from_beat": args.from_beat,
                "to_beat": args.to_beat,
                "include_knowledge": args.include_knowledge,
            }
        )
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps(res, indent=2, sort_keys=True, ensure_ascii=False))
    else:
        for b in res.get("beats", []):
            print(f"{b['ord']:3d}  {b['beat_id']}\t{b['name']}\tflags={len(b.get('flags', []))}\tfacts={len(b.get('facts_established', []))}")
        if args.include_knowledge:
            print(f"knowledge_snapshot: {len(res.get('knowledge', []))} rows")
    return 0


def _cmd_check(args: argparse.Namespace, paths: Any) -> int:
    draft = args.draft_pos
    if draft is None and args.draft_file is None:
        print("Error: check requires draft markup or --draft-file.", file=sys.stderr)
        return 2
    pipeline = KataribePipeline(db_path=args.db, paths=paths)
    try:
        if args.draft_file is not None:
            draft = args.draft_file.read_text(encoding="utf-8")
        judge_resp = None
        if args.judge_response is not None:
            judge_resp = json.loads(args.judge_response.read_text(encoding="utf-8"))
        assert draft is not None
        res = pipeline.lore_check(
            {
                "draft_markup": draft,
                "beat_id": args.beat_id,
                "target_line_id": args.target_line_id,
                "speaker_id": args.speaker_id,
                "listener_ids": args.listener_ids,
                "flags_set": args.flags_set,
                "layer": args.layer,
                "mode": args.mode,
                "judge_response": judge_resp,
            }
        )
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps(res.to_dict(), indent=2, sort_keys=True, ensure_ascii=False))
    else:
        print(
            f"verdict={res.verdict} ok={res.ok} blocking={res.blocking_count} "
            f"objections={len(res.objections)} judge_prompt={'yes' if res.judge_prompt else 'no'}"
        )
        for obj in res.objections:
            cites = ", ".join(obj.citations)
            print(f"  [{obj.severity}] {obj.rule}: {obj.message} ({cites})")
    return 0 if res.ok else 1


def main(argv: Sequence[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)
    if not args.command:
        parser.print_help(sys.stderr)
        return 2

    paths = resolve_paths()

    if args.command == "version":
        print(f"kataribe {__version__} (schema={CANON_DB_SCHEMA_VERSION}, namespace={DEFAULT_NAMESPACE})")
        return 0

    if args.command == "info":
        caps = probe_sqlite()
        kcli = KintsugiCli(paths.kintsugi_bin)
        print(f"version: {__version__}")
        print(f"python: {sys.version.split()[0]}")
        print(f"sqlite: {caps.version} (fts5={caps.has_fts5}, json={caps.has_json})")
        print(f"schema_version: {CANON_DB_SCHEMA_VERSION}")
        print(f"namespace: {DEFAULT_NAMESPACE}")
        for key, value in paths.as_dict().items():
            exists = Path(value).exists()
            print(f"{key}: {value} (exists={exists})")
        print(f"kintsugi_cli_ready: {kcli.is_available()}")
        return 0 if (caps.has_fts5 and caps.has_json) else 1

    if args.command == "hygiene":
        root = args.root or paths.kataribe_root
        rom = args.rom if args.rom is not None else (paths.default_rom if paths.default_rom.is_file() else None)
        report = scan_tree(
            root,
            rom_path=rom,
            lifted_tsv=args.lifted_tsv,
            extra_files=args.extra_file,
            include_ignored=args.include_ignored,
        )
        print(
            f"hygiene: files={report.files_checked} "
            f"rom_slice_check={report.rom_slice_checked} "
            f"dialogue_snippets={report.dialogue_lines_indexed} "
            f"violations={len(report.violations)}"
        )
        for item in report.violations:
            print(f"  VIOLATION: {item}", file=sys.stderr)
        return 0 if report.ok else 1

    if args.command == "plugins":
        reg = KataribePluginRegistry.discover(
            kataribe_root=paths.kataribe_root,
            plugin_dir=args.plugin_dir,
        )
        rows = [p.to_dict() for p in reg.list_plugins()]
        if args.json:
            print(json.dumps(rows, indent=2, sort_keys=True))
        else:
            for r in rows:
                print(
                    f"{r['game_id']}\t{r['display_name']}\t"
                    f"default={r['default_namespace']}\t"
                    f"extractor={r['has_text_extractor']}"
                )
        return 0

    if args.command == "build-db":
        return _cmd_build_db(args, paths)

    if args.command == "query":
        return _cmd_query(args)

    if args.command == "lore-query":
        return _cmd_lore_query(args, paths)

    if args.command == "timeline":
        return _cmd_timeline(args, paths)

    if args.command == "check":
        return _cmd_check(args, paths)

    if args.command == "mcp":
        pipeline = KataribePipeline(db_path=args.db, paths=paths)
        return serve_stdio(pipeline, tool_style=args.tool_style)

    parser.print_help(sys.stderr)
    return 2
