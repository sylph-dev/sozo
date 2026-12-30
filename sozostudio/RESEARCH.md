# Analysis workspace · format 1

Use **Analysis** (internal workspace view ID `research`) to connect a project resource to an address, record a hypothesis, then test it on a private emulator fork. Saving an entry changes only project notes. It does not patch a ROM, save a checkpoint, modify emulator knowledge, or publish information. Bind Studio to loopback on a trusted machine. Configure `--rom` with the base image and `--sylph-url` and `--sylph-password` with the primary player. Start a new Studio session if you replace the base image.

## Example: follow a byte through a program

Suppose a test loop copies WRAM offset `$10` to `$11` on every iteration. Pause the player in that loop, watch two bytes at WRAM `$10`, and inspect each address for observed reader and writer PCs. Follow the PCs to the disassembly and lifted code. In the Lab, run a one-frame experiment with mutation `2A00` and expected bytes `2A2A`. Compare the ordinary run with the mutated run; verify the live watch remains unchanged. Save the observation and regression with the entry. To reproduce later, restore the same starting state first. A run from a different state tests a different condition.

```json
{
  "id": "demo:copy",
  "symbol": "copySource",
  "type": "u8",
  "resource": "demo:loop",
  "space": "wram",
  "address": 16,
  "length": 1,
  "confidence": 60,
  "notes": "Candidate source byte, not the destination.",
  "relationships": [{"kind": "copied-to", "target": "demo:destination"}],
  "evidence": ["Observed reader at $00:8005 in the test loop."],
  "steps": ["Pause in loop", "Run one frame with WRAM $10–11 set to 2A00", "Check for 2A2A"],
  "regressions": ["test:copy-propagation"],
  "nativeStatus": "Not implemented"
}
```

## Shared records

Providers can publish an array of these objects as `research` on each resource in the IDE index. Use stable, project-unique IDs. A saved entry replaces the whole seed with that ID; removing the override reveals the original seed. Seeds are not copied to disk on first view. A relationship targets a knowledge ID first and otherwise a resource ID. External references are allowed: a missing target does not invalidate a record.

| Field | Contract |
| --- | --- |
| `id`, `symbol`, `type` | Required nonblank strings, at most 256, 512 and 128 UTF-16 code units. IDs exclude whitespace, control characters, slashes, backslashes, `.` and `..`. |
| `resource`, `nativeStatus` | Optional resource ID and native implementation status, each up to 2,048 code units. |
| `space`, `address`, `length` | Nonnegative integer byte offset and positive byte count (default 1). Omit address if unknown. `rom` (default) uses headerless file offsets, `wram` uses offsets below `0x20000`, `cpu` uses 24-bit bus addresses. A ROM record can describe a planned expansion, not necessarily readable bytes. |
| `confidence`, `notes` | Optional integer 0–100 and text up to 65,536 code units. |
| `relationships` | Up to 256 `{kind,target}` objects with nonblank strings of at most 128 and 2,048 code units. |
| `evidence`, `steps`, `regressions` | Up to 256 nonblank strings per array, at most 8,192 code units per string. Keep observations separate from instructions. The lab also recognizes `sozo.lab.v1 ` regression records. |

Use `GET /api/research` for `{version:1, rom, revision, entries}` (saved records only). Send `POST /api/research` with `{revision, entry}` to insert or replace, or `{revision, delete: id}` to remove. Both return the next snapshot. All Research POSTs require `Content-Type: application/json` and at most 1 MiB. Send only the documented fields. On HTTP 409, reload the current snapshot and reconcile changes with your draft; do not retry blindly with the new revision.

In multi-region workspaces, append `?region=<id>` to `/api/research` and `/api/research/{coverage,inspect,watch,experiment}` to target a secondary region's ROM, Sylph target, and per-region notebook (omitting `region` or naming the primary region keeps single-ROM behavior). Open the **Regions** tool tab to inspect declared/loaded regions, pin SHA-256 hashes, manage cross-region imports in `ir/kintsugi/localization.json`, and run bounded ROM byte diffs.

Storage is `<project>/.sozo/research/<SHA-256 of UTF-8 rom identity>.json`. The identity is the lowercase SHA-256 of the base ROM excluding a 512-byte copier header, or `project:` plus a digest of the absolute project path without a base ROM. Moving a ROM-less project changes that identity. Storage is capped at 16 MiB. It includes `generation` instead of `revision`; the opaque revision covers generation and content. Writers lock a sibling file, reread and validate, and atomically rename a temporary file in the same directory. Corrupt records, unsupported versions and ROM mismatches are not silently reset. Preserve the original and repair or restore a backup before saving.

## Scoped emulator operations

POST to `/api/research/` plus the operation below. Addresses in requests are JSON integers, hex in responses is byte order, and values wider than one byte on this machine are typically little-endian. No operation accepts arbitrary emulator tools, a client-supplied probe handle, or a commit option.

- **coverage** — `{}`. The live player's ROM partition map reports mapped active bytes, not the fraction of the program executed or understood. Decimal telemetry is transported as strings. Use byte counts to compute percentages.
- **inspect** — `{space,address,length}` for 1–256 bytes. `source` is `base` for a configured base image viewed by file offset and `sylph` for live bytes. With a base image, ROM hex remains available offline. CPU mapping, `lines`, `disassembly`, `ir` (lifted pseudocode) and `xrefs` use the live player. A mismatch in the selected bytes suppresses live analysis and sets `warning`; a match does not imply parity elsewhere. Lifted code is an interpretation, not original source. WRAM cross-references describe the first byte and depend on live tracing history. An empty list is not proof of no access.
- **watch** — `{space:"wram",address,length}` reads 1–256 live bytes without advancing the machine. A running player can change between samples.
- **experiment** — `{space:"wram",address,length,frames,mutation?,expected?}`. Use 1–64 bytes, 1–120 frames and exactly one hex pair per byte for each optional string. A private fork starts from the live state, runs an unmodified control, restores its own snapshot, optionally changes only that WRAM slice, and runs again. Compare `before`, `control` and `after`. `changed` compares before vs. after; `delta` compares control vs. experiment. Only `asserted:true` means `passed` evaluated an expectation. The bounded journal includes selected WRAM writes and separate I/O reads; check `truncated` before interpreting missing events. WRAM read PCs come from **live** cross-references, not fork events. Closing the fork discards the changes. No automatic pause, checkpoint restore or live write occurs.

## Manual investigation handoff

Prepare a `sozo.investigation.v1` request in the Lab. Inspect the question, draft, ROM identity and observations before copying anything to a separate agent. The workspace does not contact a model service. Paste a reply containing the same `token`, `hypothesis`, `rationale` and `steps` (one to ten suggestions). Preview and approve to append unverified evidence and untested instructions to the draft. Nothing executes automatically. Run a separate experiment and save only after reviewing the evidence.
