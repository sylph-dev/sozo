-- Kataribe Canon Database DDL (schema_version = 0, format = "kataribe-db/0")
-- Target runtime: SQLite 3.37+ (verified on 3.54.1) with FTS5 and built-in JSON.
--
-- LEGAL / BYOR BOUNDARY:
--   This DDL lives in git; any instantiated *.sqlite / *.db file is generated
--   locally from the user's own Kintsugi-lifted ROM and MUST stay gitignored.
--
-- DETERMINISM CONTRACT:
--   build-db inserts all rows in sorted primary-key order with explicit integer
--   rowids / text IDs, stores canonical JSON (UTF-8, sorted keys) in *_json
--   columns, omits wall-clock timestamps from hashed/content rows, and sets
--   PRAGMA page_size = 4096 before creating tables.
--
-- NOTE ON RESERVED KEYWORD:
--   The constraint/invariant table is named `lore_constraint` rather than
--   `constraint` because CONSTRAINT is an SQLite reserved keyword (avoids
--   mandatory double-quoting in every SQL query).

PRAGMA page_size = 4096;
PRAGMA encoding = 'UTF-8';
PRAGMA foreign_keys = ON;
PRAGMA user_version = 0;

-- ---------------------------------------------------------------------------
-- 1. Build provenance & reproducibility metadata
-- ---------------------------------------------------------------------------
CREATE TABLE meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
) STRICT;
-- Required keys (written in sorted order):
--   base_rom_sha256, db_format ("kataribe-db/0"), event_flags_sha256,
--   file_inventory_sha256, kataribe_version, kintsugi_schema_sig,
--   kintsugi_version, namespace ("generic-1.0"), schema_version ("0"),
--   schemas_sha256, text_box_metrics_sha256.

-- ---------------------------------------------------------------------------
-- 2. Bibliography / external & in-game sources
-- ---------------------------------------------------------------------------
CREATE TABLE source (
    source_id     TEXT PRIMARY KEY,               -- src.<slug>
    title         TEXT NOT NULL,
    publisher     TEXT NOT NULL,
    pub_date      TEXT NOT NULL,                  -- ISO YYYY, YYYY-MM, or YYYY-MM-DD
    region        TEXT NOT NULL CHECK (region IN ('JP', 'US', 'PAL', 'INTL')),
    language      TEXT NOT NULL,                  -- BCP-47 tag (ja, en, fr, de, es, multi)
    kind          TEXT NOT NULL CHECK (kind IN (
                      'rom', 'manual', 'guide', 'interview', 'packaging',
                      'website', 'magazine', 'art', 'soundtrack', 'secondary'
                  )),
    tier          TEXT NOT NULL CHECK (tier IN ('A', 'B', 'C', 'D')),
    subtier       TEXT NOT NULL CHECK (subtier IN (
                      'A-JP', 'A-US', 'A-EU', 'B-JP', 'B-US', 'B-EU', 'C', 'D'
                  )),
    reliability   TEXT NOT NULL CHECK (reliability IN ('high', 'medium', 'low', 'never_canon')),
    url           TEXT,
    isbn          TEXT,
    notes         TEXT NOT NULL
) STRICT;

-- ---------------------------------------------------------------------------
-- 3. Structural map, flag, and extension-zone tables
-- ---------------------------------------------------------------------------
CREATE TABLE map (
    map_id            INTEGER PRIMARY KEY CHECK (map_id BETWEEN 0 AND 255),
    map_key           TEXT NOT NULL UNIQUE,       -- map.<hex2> lowercase
    bg_mode           INTEGER,
    is_mode7          INTEGER NOT NULL DEFAULT 0 CHECK (is_mode7 IN (0, 1)),
    entity_spawn_list TEXT,                       -- spawn.list_<NNN> or SNES24
    banner_line_id    TEXT,                       -- banner.spawn.list_<NNN> (nullable)
    location_entity_id TEXT,                      -- FK to entity (loc.*), populated via seed/K1
    notes             TEXT
) STRICT;

CREATE TABLE flag (
    flag_id      TEXT PRIMARY KEY,                -- flag.ev.<hex2>.b<0..7> | flag.rm.<hex2>.b<0..7>
    space        TEXT NOT NULL CHECK (space IN ('event', 'room')),
    byte_offset  INTEGER NOT NULL CHECK (byte_offset >= 0),
    bit          INTEGER NOT NULL CHECK (bit BETWEEN 0 AND 7),
    bit_index    INTEGER NOT NULL CHECK (bit_index >= 0),
    wram_addr    TEXT NOT NULL,                   -- e.g. $7e:0a00
    status       TEXT NOT NULL CHECK (status IN ('used', 'free', 'reserved', 'unknown')),
    first_state  TEXT,                            -- progression save-state slot name (nullable)
    writers_json TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(writers_json)),
    readers_json TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(readers_json)),
    notes        TEXT NOT NULL DEFAULT ''
) STRICT;

CREATE INDEX idx_flag_space_status ON flag(space, status);

CREATE TABLE extension_zone (
    zone_id          TEXT PRIMARY KEY,            -- zone.<slug>
    name             TEXT NOT NULL,
    map_ids_json     TEXT NOT NULL CHECK (json_valid(map_ids_json)),
    script_ids_json  TEXT NOT NULL CHECK (json_valid(script_ids_json)),
    min_beat_id      TEXT REFERENCES beat(beat_id),
    max_beat_id      TEXT REFERENCES beat(beat_id),
    risk             TEXT NOT NULL CHECK (risk IN ('low', 'medium')),
    free_flag_budget INTEGER NOT NULL DEFAULT 0 CHECK (free_flag_budget >= 0),
    free_byte_budget INTEGER NOT NULL DEFAULT 0 CHECK (free_byte_budget >= 0),
    notes            TEXT NOT NULL
) STRICT;

-- ---------------------------------------------------------------------------
-- 4. Story-beat DAG (narrative valid-time & reveal-time backbone)
-- ---------------------------------------------------------------------------
CREATE TABLE beat (
    beat_id            TEXT PRIMARY KEY,          -- beat.<nn>_<slug>
    ord                INTEGER NOT NULL UNIQUE,   -- deterministic topological order
    act                INTEGER NOT NULL CHECK (act BETWEEN 0 AND 6),
    name               TEXT NOT NULL,
    in_world_era       TEXT NOT NULL CHECK (in_world_era IN (
                           'ancient_past', 'pre_journey', 'main_journey', 'epilogue'
                       )),
    is_optional        INTEGER NOT NULL DEFAULT 0 CHECK (is_optional IN (0, 1)),
    revisitable        INTEGER NOT NULL DEFAULT 0 CHECK (revisitable IN (0, 1)),
    map_id             INTEGER REFERENCES map(map_id),
    verified_maps_json TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(verified_maps_json)),
    sample_state       TEXT,                      -- primary progression save-state slot
    save_states_json   TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(save_states_json)),
    entry_flag_id      TEXT REFERENCES flag(flag_id),
    party_present_json TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(party_present_json)),
    summary            TEXT NOT NULL
) STRICT;

CREATE TABLE beat_edge (
    from_beat_id TEXT NOT NULL REFERENCES beat(beat_id),
    to_beat_id   TEXT NOT NULL REFERENCES beat(beat_id),
    edge_kind    TEXT NOT NULL DEFAULT 'precedes' CHECK (edge_kind IN (
                     'precedes', 'unlocks_optional', 'exclusive_branch'
                 )),
    PRIMARY KEY (from_beat_id, to_beat_id),
    CHECK (from_beat_id <> to_beat_id)
) STRICT;

CREATE TABLE beat_flag (
    beat_id   TEXT NOT NULL REFERENCES beat(beat_id),
    flag_id   TEXT NOT NULL REFERENCES flag(flag_id),
    role      TEXT NOT NULL CHECK (role IN ('entry_set', 'exit_set', 'required_set', 'required_clear')),
    PRIMARY KEY (beat_id, flag_id, role)
) STRICT;

CREATE TABLE beat_map (
    beat_id TEXT NOT NULL REFERENCES beat(beat_id),
    map_id  INTEGER NOT NULL REFERENCES map(map_id),
    role    TEXT NOT NULL DEFAULT 'active' CHECK (role IN ('primary', 'active', 'hub', 'cutscene')),
    PRIMARY KEY (beat_id, map_id)
) STRICT;

-- ---------------------------------------------------------------------------
-- 5. Entities, aliases, relations, and character voice styles
-- ---------------------------------------------------------------------------
CREATE TABLE entity (
    entity_id          TEXT PRIMARY KEY,          -- <kind>.<slug>
    kind               TEXT NOT NULL CHECK (kind IN (
                           'char', 'npc', 'boss', 'species', 'loc', 'item', 'org', 'concept'
                       )),
    surface_us         TEXT NOT NULL,             -- preferred label for localized target ROM mods
    canon_jp           TEXT NOT NULL,             -- JP katakana/kanji or exact romaji (or '(none)')
    canon_jp_gloss     TEXT NOT NULL,             -- English gloss of JP name/term
    divergence         TEXT NOT NULL DEFAULT 'none' CHECK (divergence IN (
                           'none', 'rename', 'mistranslation', 'censorship_religion',
                           'censorship_slavery', 'censorship_cannibalism',
                           'censorship_alcohol', 'censorship_violence_blood',
                           'tone_edit', 'guide_only', 'non_canon', 'meta'
                       )),
    source_tier        TEXT NOT NULL CHECK (source_tier IN ('A', 'B', 'C', 'D')),
    source_region      TEXT NOT NULL CHECK (source_region IN ('JP', 'US', 'PAL', 'EXT')),
    verified           INTEGER NOT NULL DEFAULT 0 CHECK (verified IN (0, 1)),
    introduced_beat_id TEXT REFERENCES beat(beat_id),
    death_beat_id      TEXT REFERENCES beat(beat_id),
    depart_beat_id     TEXT REFERENCES beat(beat_id),
    is_meta_knower     INTEGER NOT NULL DEFAULT 0 CHECK (is_meta_knower IN (0, 1)),
    summary            TEXT NOT NULL,             -- original prose, never copied text
    notes              TEXT NOT NULL DEFAULT ''
) STRICT;

CREATE INDEX idx_entity_kind ON entity(kind);
CREATE INDEX idx_entity_intro ON entity(introduced_beat_id);

CREATE TABLE alias (
    alias_id          INTEGER PRIMARY KEY,        -- deterministic insertion order
    entity_id         TEXT NOT NULL REFERENCES entity(entity_id),
    text              TEXT NOT NULL,
    alias_kind        TEXT NOT NULL CHECK (alias_kind IN (
                          'canonical_us', 'canonical_jp', 'canonical_jp_roman',
                          'variant_us', 'proto_us', 'eu_fr', 'eu_de', 'eu_es',
                          'typo_in_game', 'guide_only_us', 'guide_only_jp',
                          'guide_only_fr', 'forbidden_leak', 'fan_term'
                      )),
    is_us_surface     INTEGER NOT NULL DEFAULT 0 CHECK (is_us_surface IN (0, 1)),
    forbidden_in_us   INTEGER NOT NULL DEFAULT 0 CHECK (forbidden_in_us IN (0, 1)),
    forbidden_in_jp   INTEGER NOT NULL DEFAULT 0 CHECK (forbidden_in_jp IN (0, 1)),
    case_sensitive    INTEGER NOT NULL DEFAULT 0 CHECK (case_sensitive IN (0, 1)),
    word_boundary     INTEGER NOT NULL DEFAULT 1 CHECK (word_boundary IN (0, 1)),
    homograph_warning INTEGER NOT NULL DEFAULT 0 CHECK (homograph_warning IN (0, 1)),
    notes             TEXT NOT NULL DEFAULT '',
    UNIQUE (entity_id, text, alias_kind)
) STRICT;

CREATE INDEX idx_alias_text_nocase ON alias(text COLLATE NOCASE);
CREATE INDEX idx_alias_entity ON alias(entity_id);

CREATE TABLE entity_relation (
    from_entity_id TEXT NOT NULL REFERENCES entity(entity_id),
    relation       TEXT NOT NULL,                 -- e.g. child_of, pet_of, form_of, located_in, member_of, alias_of_secret
    to_entity_id   TEXT NOT NULL REFERENCES entity(entity_id),
    valid_from_beat TEXT REFERENCES beat(beat_id),
    valid_until_beat TEXT REFERENCES beat(beat_id),
    is_secret      INTEGER NOT NULL DEFAULT 0 CHECK (is_secret IN (0, 1)),
    source_tier    TEXT NOT NULL CHECK (source_tier IN ('A', 'B', 'C', 'D')),
    verified       INTEGER NOT NULL DEFAULT 0 CHECK (verified IN (0, 1)),
    PRIMARY KEY (from_entity_id, relation, to_entity_id)
) STRICT;

CREATE TABLE style (
    style_id              TEXT PRIMARY KEY,       -- style.<entity_slug>
    entity_id             TEXT NOT NULL UNIQUE REFERENCES entity(entity_id),
    tone                  TEXT NOT NULL,
    formality             TEXT NOT NULL CHECK (formality IN (
                              'very_casual', 'casual', 'neutral', 'formal', 'archaic_solemn'
                          )),
    sentence_length       TEXT NOT NULL CHECK (sentence_length IN ('short', 'medium', 'mixed', 'long')),
    pov                   TEXT NOT NULL DEFAULT 'first_person' CHECK (pov IN (
                              'first_person', 'second_person', 'third_person', 'narrator_mixed'
                          )),
    speech_patterns       TEXT NOT NULL,
    vocabulary_notes      TEXT NOT NULL,
    avoid_notes           TEXT NOT NULL,
    color_tags_json       TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(color_tags_json)),
    voice_tags_json       TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(voice_tags_json)),
    dict0_preset          TEXT,                   -- optional Kintsugi dict0 header macro ID/note
    arc_shifts_json       TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(arc_shifts_json)),
    sample_line_ids_json  TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(sample_line_ids_json)),
    sample_query_json     TEXT NOT NULL DEFAULT '{}' CHECK (json_valid(sample_query_json))
) STRICT;

-- ---------------------------------------------------------------------------
-- 6. Local-only lifted text corpus (hydrated from Kintsugi IR; NEVER in git)
-- ---------------------------------------------------------------------------
CREATE TABLE line (
    line_id           TEXT NOT NULL,              -- str.<hex6> | str.bank<XX>.<sym> | banner.spawn.list_<NNN>
    -- Note: implicit integer rowid is preserved for external-content FTS5 (no WITHOUT ROWID).
    catalog_path      TEXT NOT NULL,              -- e.g. text/bank_84_dialogue.json
    pool              TEXT NOT NULL,              -- basename without .json
    engine            TEXT NOT NULL CHECK (engine IN ('dialogue', 'menu', 'credits', 'sprite')),
    terminator        TEXT NOT NULL,              -- "0x00" | "0xc0" | "0xca" | "none"
    continues_into    TEXT REFERENCES line(line_id),
    logical_root_id   TEXT,                       -- head of continues_into chain (self if not a tail)
    is_banner         INTEGER NOT NULL DEFAULT 0 CHECK (is_banner IN (0, 1)),
    is_empty          INTEGER NOT NULL DEFAULT 0 CHECK (is_empty IN (0, 1)),
    parent_atom_id    TEXT,                       -- self for text_string atoms; table atom ID for inline banners
    spawn_list_id     TEXT,                       -- spawn.list_<NNN> for banners (nullable)
    rom_offset        INTEGER,                    -- headerless ROM byte offset (nullable for banners)
    bus_addr          TEXT,                       -- e.g. $84:80ff (nullable for banners)
    orig_byte_len     INTEGER,                    -- raw encoded bytes (nullable for banners)
    markup            TEXT NOT NULL,              -- exact Kintsugi lossless inline markup
    preview           TEXT NOT NULL,              -- Kintsugi dictionary-expanded preview
    plain_text        TEXT NOT NULL,              -- tag-stripped normalized text for FTS5/checks
    jp_gloss          TEXT NOT NULL DEFAULT '',   -- optional local-only JP gloss when aligned
    color_tags_json   TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(color_tags_json)),
    voice_tags_json   TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(voice_tags_json)),
    has_choice        INTEGER NOT NULL DEFAULT 0 CHECK (has_choice IN (0, 1)),
    has_jump_or_call  INTEGER NOT NULL DEFAULT 0 CHECK (has_jump_or_call IN (0, 1)),
    speaker_entity_id TEXT REFERENCES entity(entity_id),
    speaker_conf      TEXT NOT NULL DEFAULT 'unknown' CHECK (speaker_conf IN (
                          'verified', 'inferred', 'ambiguous', 'narrator', 'ui', 'unknown'
                      )),
    map_id            INTEGER REFERENCES map(map_id),
    script_id         TEXT,                       -- primary Kintsugi .kasm symbol
    min_beat_id       TEXT REFERENCES beat(beat_id),
    max_beat_id       TEXT REFERENCES beat(beat_id),
    zone_id           TEXT REFERENCES extension_zone(zone_id),
    editable          INTEGER NOT NULL DEFAULT 0 CHECK (editable IN (0, 1)),
    PRIMARY KEY (line_id),
    CHECK (is_empty = 0 OR (plain_text = '' AND jp_gloss = ''))
) STRICT;

CREATE INDEX idx_line_engine_pool ON line(engine, pool);
CREATE INDEX idx_line_map ON line(map_id);
CREATE INDEX idx_line_speaker ON line(speaker_entity_id);
CREATE INDEX idx_line_beats ON line(min_beat_id, max_beat_id);
CREATE INDEX idx_line_root ON line(logical_root_id);

-- External-content FTS5 index over `line` (indexed on plain_text + optional jp_gloss).
CREATE VIRTUAL TABLE line_fts USING fts5(
    plain_text,
    jp_gloss,
    content='line',
    content_rowid='rowid',
    tokenize='unicode61 remove_diacritics 2'
);

CREATE TRIGGER line_ai AFTER INSERT ON line WHEN new.is_empty = 0 BEGIN
    INSERT INTO line_fts(rowid, plain_text, jp_gloss)
    VALUES (new.rowid, new.plain_text, new.jp_gloss);
END;

CREATE TRIGGER line_ad AFTER DELETE ON line WHEN old.is_empty = 0 BEGIN
    INSERT INTO line_fts(line_fts, rowid, plain_text, jp_gloss)
    VALUES ('delete', old.rowid, old.plain_text, old.jp_gloss);
END;

CREATE TRIGGER line_au AFTER UPDATE OF plain_text, jp_gloss, is_empty ON line BEGIN
    INSERT INTO line_fts(line_fts, rowid, plain_text, jp_gloss)
    SELECT 'delete', old.rowid, old.plain_text, old.jp_gloss WHERE old.is_empty = 0;
    INSERT INTO line_fts(rowid, plain_text, jp_gloss)
    SELECT new.rowid, new.plain_text, new.jp_gloss WHERE new.is_empty = 0;
END;

-- Future optional local-only read-only JP/EU aligned strings (Step 2 of recommendation.md).
CREATE TABLE line_variant (
    line_id       TEXT NOT NULL REFERENCES line(line_id),
    namespace     TEXT NOT NULL,                  -- e.g. game-jp-1.0, game-eu-en-1.0
    variant_id    TEXT,                           -- source ROM string ID/offset
    raw_text      TEXT NOT NULL,                  -- JP/EU text (local-only, never in git)
    gloss_en      TEXT NOT NULL DEFAULT '',
    align_method  TEXT NOT NULL CHECK (align_method IN ('script_index', 'map_order', 'manual')),
    verified      INTEGER NOT NULL DEFAULT 0 CHECK (verified IN (0, 1)),
    PRIMARY KEY (line_id, namespace)
) STRICT;

-- Multi-callsite script/map provenance (hydrated from Track 2's static attribution).
CREATE TABLE line_ref (
    ref_id        INTEGER PRIMARY KEY,
    line_id       TEXT NOT NULL REFERENCES line(line_id),
    map_id        INTEGER REFERENCES map(map_id),
    script_id     TEXT NOT NULL,
    op_kind       TEXT NOT NULL,                  -- e.g. cop_bf, cop_be, cop_bd, text_ptr, banner
    site_snes24   TEXT,
    actor_entity_id TEXT REFERENCES entity(entity_id),
    min_beat_id   TEXT REFERENCES beat(beat_id),
    max_beat_id   TEXT REFERENCES beat(beat_id),
    UNIQUE (line_id, script_id, op_kind, site_snes24)
) STRICT;

CREATE INDEX idx_line_ref_line ON line_ref(line_id);
CREATE INDEX idx_line_ref_map ON line_ref(map_id);
CREATE INDEX idx_line_ref_script ON line_ref(script_id);

-- Flag preconditions/guards gating a specific callsite or line.
CREATE TABLE line_flag (
    line_id   TEXT NOT NULL REFERENCES line(line_id),
    ref_id    INTEGER NOT NULL DEFAULT 0,         -- 0 = line-wide; else line_ref.ref_id
    flag_id   TEXT NOT NULL REFERENCES flag(flag_id),
    polarity  INTEGER NOT NULL CHECK (polarity IN (0, 1)), -- 1 = must be set, 0 = must be clear
    PRIMARY KEY (line_id, ref_id, flag_id, polarity)
) STRICT;

-- Precomputed alias/entity mentions in lifted lines (enables instant entity retrieval).
CREATE TABLE line_entity_mention (
    line_id    TEXT NOT NULL REFERENCES line(line_id),
    entity_id  TEXT NOT NULL REFERENCES entity(entity_id),
    alias_text TEXT NOT NULL,
    confidence TEXT NOT NULL DEFAULT 'exact' CHECK (confidence IN ('exact', 'case_only', 'ambiguous')),
    PRIMARY KEY (line_id, entity_id, alias_text)
) STRICT;

CREATE INDEX idx_lem_entity ON line_entity_mention(entity_id);

-- ---------------------------------------------------------------------------
-- 7. Dual-layer facts, evidence, epistemic knowledge, and lore constraints
-- ---------------------------------------------------------------------------
CREATE TABLE fact (
    fact_id               TEXT PRIMARY KEY,       -- fact.<slug>
    subject_entity_id     TEXT REFERENCES entity(entity_id),
    category              TEXT NOT NULL CHECK (category IN (
                              'cosmology', 'backstory', 'character', 'relationship',
                              'geography', 'mechanics', 'event', 'mortality',
                              'institution', 'artifact', 'trilogy'
                          )),
    canon_jp              TEXT NOT NULL,          -- authorial intent (in our own words)
    surface_us            TEXT NOT NULL,          -- target-ROM NA 1.0 surface text (in our own words)
    divergence            TEXT NOT NULL DEFAULT 'none' CHECK (divergence IN (
                              'none', 'rename', 'mistranslation', 'censorship_religion',
                              'censorship_slavery', 'censorship_cannibalism',
                              'censorship_alcohol', 'censorship_violence_blood',
                              'tone_edit', 'guide_only', 'non_canon'
                          )),
    source_tier           TEXT NOT NULL CHECK (source_tier IN ('A', 'B', 'C', 'D')),
    source_region         TEXT NOT NULL CHECK (source_region IN ('JP', 'US', 'PAL', 'EXT')),
    verified              INTEGER NOT NULL DEFAULT 0 CHECK (verified IN (0, 1)),
    in_world_era          TEXT NOT NULL CHECK (in_world_era IN (
                              'ancient_past', 'pre_journey', 'main_journey', 'epilogue', 'timeless'
                          )),
    established_beat_id   TEXT REFERENCES beat(beat_id), -- when true in-world (or first established)
    retracted_beat_id     TEXT REFERENCES beat(beat_id), -- when superseded/ended in-world (nullable)
    source_id             TEXT REFERENCES source(source_id),
    evidence_line_ids_json TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(evidence_line_ids_json)),
    notes                 TEXT NOT NULL DEFAULT ''
) STRICT;

CREATE INDEX idx_fact_subject ON fact(subject_entity_id);
CREATE INDEX idx_fact_category ON fact(category);
CREATE INDEX idx_fact_divergence ON fact(divergence);
CREATE INDEX idx_fact_beats ON fact(established_beat_id, retracted_beat_id);

-- Normalized evidence links (populated from fact.evidence_line_ids_json when lines exist).
CREATE TABLE fact_evidence (
    fact_id   TEXT NOT NULL REFERENCES fact(fact_id),
    ref_kind  TEXT NOT NULL CHECK (ref_kind IN ('line', 'source', 'beat', 'flag')),
    ref_id    TEXT NOT NULL,
    note      TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (fact_id, ref_kind, ref_id)
) STRICT;

-- Epistemic ledger: who holds what attitude toward which fact, and when.
CREATE TABLE knowledge (
    knowledge_id     INTEGER PRIMARY KEY,         -- deterministic insertion order
    entity_id        TEXT NOT NULL REFERENCES entity(entity_id),
    fact_id          TEXT NOT NULL REFERENCES fact(fact_id),
    state            TEXT NOT NULL CHECK (state IN (
                         'knows', 'witnessed', 'suspects', 'believes_false', 'unaware', 'forgot'
                     )),
    since_beat_id    TEXT NOT NULL REFERENCES beat(beat_id),
    until_beat_id    TEXT REFERENCES beat(beat_id), -- NULL = still holds through end of game
    required_flag_id TEXT REFERENCES flag(flag_id), -- for optional/missable reveals
    false_belief     TEXT,                          -- populated when state = 'believes_false'
    source_tier      TEXT NOT NULL CHECK (source_tier IN ('A', 'B', 'C', 'D')),
    verified         INTEGER NOT NULL DEFAULT 0 CHECK (verified IN (0, 1)),
    evidence_line_id TEXT,                          -- nullable; validated on import if present
    notes            TEXT NOT NULL DEFAULT '',
    UNIQUE (entity_id, fact_id, state, since_beat_id)
) STRICT;

CREATE INDEX idx_knowledge_entity_beat ON knowledge(entity_id, since_beat_id);
CREATE INDEX idx_knowledge_fact ON knowledge(fact_id);

-- Hard and advisory lore / localization invariants (maps to DESIGN.md `constraint`).
CREATE TABLE lore_constraint (
    constraint_id     TEXT PRIMARY KEY,           -- rule.<slug>
    category          TEXT NOT NULL CHECK (category IN (
                          'canon_death', 'party_presence', 'timeline_order',
                          'world_geography', 'character_age_relation', 'world_rule',
                          'magic_form_rule', 'trilogy_boundary', 'non_canon_exclusion',
                          'alias_consistency', 'censorship_policy', 'register_policy',
                          'epistemic_safety', 'guide_only_term', 'flag_precondition',
                          'citation_grounding', 'markup_voice'
                      )),
    check_mode        TEXT NOT NULL CHECK (check_mode IN ('deterministic', 'llm_judge', 'hybrid')),
    severity          TEXT NOT NULL CHECK (severity IN ('error', 'warn')),
    scope             TEXT NOT NULL,              -- global | beat:<id> | entity:<id> | zone:<id>
    rule_kind         TEXT NOT NULL,              -- handler key for deterministic/hybrid engine
    layer_policy_json TEXT NOT NULL DEFAULT '{}' CHECK (json_valid(layer_policy_json)),
    payload_json      TEXT NOT NULL DEFAULT '{}' CHECK (json_valid(payload_json)),
    rationale         TEXT NOT NULL,
    source_id         TEXT REFERENCES source(source_id)
) STRICT;

-- ---------------------------------------------------------------------------
-- 8. Optional local-only semantic embedding hook (deferred past K2; zero deps)
-- ---------------------------------------------------------------------------
-- Note: stays empty in K1/K2. When populated locally (or replaced by external
-- gitignored *.npy / *.faiss / sqlite-vec), stores L2-normalized float32 blobs.
CREATE TABLE embedding (
    target_kind TEXT NOT NULL CHECK (target_kind IN ('line', 'fact', 'entity')),
    target_id   TEXT NOT NULL,
    model_id    TEXT NOT NULL,
    dim         INTEGER NOT NULL CHECK (dim > 0),
    vector_f32  BLOB NOT NULL,
    PRIMARY KEY (target_kind, target_id, model_id)
) STRICT;

-- ---------------------------------------------------------------------------
-- 9. Helper views (beat-DAG reachability & fallthrough utterance stitching)
-- ---------------------------------------------------------------------------
CREATE VIEW v_beat_reach AS
WITH RECURSIVE reach(ancestor_id, descendant_id, depth) AS (
    SELECT beat_id, beat_id, 0 FROM beat
    UNION
    SELECT r.ancestor_id, e.to_beat_id, r.depth + 1
    FROM reach r
    JOIN beat_edge e ON e.from_beat_id = r.descendant_id
    WHERE e.edge_kind IN ('precedes', 'unlocks_optional')
      AND r.depth < 128
)
SELECT ancestor_id, descendant_id, MIN(depth) AS min_depth
FROM reach
GROUP BY ancestor_id, descendant_id;

-- Stitches `continues_into` fallthrough chains into logical
-- utterances for reading/checking without losing per-atom identity.
CREATE VIEW v_logical_utterance AS
WITH RECURSIVE chain(root_id, cur_id, depth, full_plain_text, member_ids_json) AS (
    SELECT
        l.line_id,
        l.line_id,
        0,
        l.plain_text,
        json_array(l.line_id)
    FROM line l
    WHERE l.logical_root_id = l.line_id
    UNION ALL
    SELECT
        c.root_id,
        nxt.line_id,
        c.depth + 1,
        CASE
            WHEN c.full_plain_text = '' THEN nxt.plain_text
            WHEN nxt.plain_text = '' THEN c.full_plain_text
            ELSE c.full_plain_text || char(10) || nxt.plain_text
        END,
        json_insert(c.member_ids_json, '$[#]', nxt.line_id)
    FROM chain c
    JOIN line cur ON cur.line_id = c.cur_id
    JOIN line nxt ON nxt.line_id = cur.continues_into
    WHERE c.depth < 32
)
SELECT
    root_id,
    cur_id AS tail_id,
    depth + 1 AS segment_count,
    full_plain_text,
    member_ids_json
FROM chain c
WHERE (SELECT continues_into FROM line WHERE line_id = c.cur_id) IS NULL;
