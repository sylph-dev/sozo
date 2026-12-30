import assert from "node:assert/strict";
import test from "node:test";
import {
  isValidRegionSlug,
  isValidPairSlot,
  regionEmbedUrl,
  regionToolEndpoint,
  regionRomSwapEndpoint,
  buildCompareSources,
  formatLockstepDiff,
  saveOrLoadPair,
} from "../../main/resources/sozo/sozostudio/web/ide/play.js";
import {
  formatRegionMapping,
  formatRegionShaBadge,
} from "../../main/resources/sozo/sozostudio/web/ide/research.js";

test("region slug, pair slot, and URL builders validate and encode cleanly", () => {
  assert.equal(isValidRegionSlug("us"), true);
  assert.equal(isValidRegionSlug("jp_1-0"), true);
  assert.equal(isValidRegionSlug("a".repeat(32)), true);
  assert.equal(isValidRegionSlug("a".repeat(33)), false);
  assert.equal(isValidRegionSlug("JP"), false);
  assert.equal(isValidRegionSlug("-bad"), false);
  assert.equal(isValidRegionSlug("../x"), false);

  assert.equal(isValidPairSlot("cp_01.a"), true);
  assert.equal(isValidPairSlot("."), false);
  assert.equal(isValidPairSlot(".."), false);
  assert.equal(isValidPairSlot("a/b"), false);
  assert.equal(isValidPairSlot(""), false);

  assert.equal(
    regionEmbedUrl({ id: "jp", sylph_region: "jp_1_0" }),
    "/embed/sylph-region/jp/?view=play&embed=1&region=jp_1_0"
  );
  assert.equal(
    regionEmbedUrl({ id: "jp", sylph_region: "jp_1_0" }, { muted: true }),
    "/embed/sylph-region/jp/?view=play&embed=1&region=jp_1_0&muted=1"
  );
  assert.equal(regionEmbedUrl("INVALID"), "about:blank");
  assert.equal(regionToolEndpoint("jp"), "/api/sylph-region/jp/tool");
  assert.equal(regionRomSwapEndpoint("jp"), "/api/sylph-region/jp/rom/swap");
});

test("buildCompareSources preserves legacy A/B defaults and promotes multi-region pairs", () => {
  const legacy = buildCompareSources({ sylph_enabled: true, sylph_compare_enabled: true, regions: [] });
  assert.equal(legacy.hasMultiRegion, false);
  assert.equal(legacy.defaultA, "a");
  assert.equal(legacy.defaultB, "b");

  const multi = buildCompareSources({
    sylph_enabled: true,
    sylph_compare_enabled: false,
    regions: [
      { id: "us", label: "US", sylph_configured: true, sylph_mode: "shared", sylph_region: "us" },
      { id: "jp", label: "JP", sylph_configured: true, sylph_mode: "shared", sylph_region: "jp_1_0" },
    ],
  });
  assert.equal(multi.hasMultiRegion, true);
  assert.equal(multi.defaultA, "region:us");
  assert.equal(multi.defaultB, "region:jp");
  const jpSrc = multi.sources.find((s) => s.key === "region:jp");
  assert.equal(jpSrc.embedUrl(true), "/embed/sylph-region/jp/?view=play&embed=1&region=jp_1_0&muted=1");
});

test("saveOrLoadPair uses sylph_lockstep on shared servers and fans out for dedicated servers", async () => {
  const sharedCalls = [];
  const srcUs = {
    kind: "region",
    id: "us",
    sylphMode: "shared",
    sylphRegion: "us",
    toolEndpoint: "/api/sylph-region/us/tool",
  };
  const srcJp = {
    kind: "region",
    id: "jp",
    sylphMode: "shared",
    sylphRegion: "jp_1_0",
    toolEndpoint: "/api/sylph-region/jp/tool",
  };
  const r1 = await saveOrLoadPair({
    post: async (url, body) => {
      sharedCalls.push({ url, body });
      return { ok: true };
    },
    op: "save",
    slot: "intro_01",
    sourceA: srcUs,
    sourceB: srcJp,
    serverSupported: true,
  });
  assert.equal(r1.mode, "lockstep");
  assert.equal(sharedCalls.length, 1);
  assert.equal(sharedCalls[0].url, "/api/sylph/tool");
  assert.deepEqual(sharedCalls[0].body, {
    tool: "sylph_lockstep",
    args: { op: "save_pair", slot: "intro_01", members: ["us", "jp_1_0"] },
  });

  const fanCalls = [];
  const srcEu = { ...srcJp, id: "eu", sylphMode: "dedicated", toolEndpoint: "/api/sylph-region/eu/tool" };
  const r2 = await saveOrLoadPair({
    post: async (url, body) => {
      fanCalls.push({ url, body });
      return { ok: true };
    },
    op: "load",
    slot: "intro_01",
    sourceA: srcUs,
    sourceB: srcEu,
    serverSupported: true,
  });
  assert.equal(r2.mode, "fanout");
  assert.equal(fanCalls.length, 2);
  assert.equal(fanCalls[0].url, "/api/sylph-region/us/tool");
  assert.equal(fanCalls[1].url, "/api/sylph-region/eu/tool");
  assert.equal(fanCalls[0].body.tool, "sylph_state");
  assert.equal(fanCalls[0].body.args.op, "load");

  await assert.rejects(() =>
    saveOrLoadPair({ post: async () => ({}), op: "save", slot: "../bad", sourceA: srcUs, sourceB: srcJp })
  );
});

test("formatLockstepDiff and research region formatters summarize cleanly", () => {
  assert.equal(formatLockstepDiff({ ok: true, result: { identical: true } }), "Diff: identical");
  assert.equal(formatLockstepDiff({ ok: true, result: { changed_pixels: 42 } }), "Diff: 42 px differ");
  assert.equal(formatLockstepDiff({ ok: true, result: { diff_count: 3 } }), "Diff: 3 differ");

  assert.equal(
    formatRegionMapping({
      target_resource: "mods/font.bin",
      source_region: "jp",
      source_span: "0x0010..0x001F",
      kind: "asset",
      mode: "overlay",
    }),
    "mods/font.bin ← jp : 0x0010..0x001F [asset/overlay]"
  );
  assert.deepEqual(formatRegionShaBadge({ rom_loaded: true, sha256_match: true }), {
    text: "SHA-256 OK",
    kind: "ok",
  });
  assert.deepEqual(formatRegionShaBadge({ rom_loaded: true, sha256_match: false }), {
    text: "SHA-256 MISMATCH",
    kind: "danger",
  });
  assert.deepEqual(formatRegionShaBadge({ rom_loaded: false, expected_sha256: "a".repeat(64) }), {
    text: "Missing ROM",
    kind: "warn",
  });
});

test("shell.js region selector and multi-region A/B compare lockstep flow", async (t) => {
  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const prevLoc = globalThis.location;
  const prevFetch = globalThis.fetch;
  const nodes = new Map();

  class MockEl {
    constructor(id = "", tag = "DIV") {
      this.id = id;
      this.tagName = tag;
      this.children = [];
      this.dataset = {};
      this.attrs = new Map();
      this.classes = new Set();
      this.classList = {
        add: (...xs) => xs.forEach((x) => this.classes.add(x)),
        remove: (...xs) => xs.forEach((x) => this.classes.delete(x)),
        contains: (x) => this.classes.has(x),
        toggle: (x, force) => {
          const on = force === undefined ? !this.classes.has(x) : Boolean(force);
          if (on) this.classes.add(x);
          else this.classes.delete(x);
          return on;
        },
      };
      this.style = { setProperty: (k, v) => { this.style[k] = v; } };
      this.listeners = new Map();
      this.fields = new Map();
      this.innerHTML = "";
      this.textContent = "";
      this.value = "";
      this.checked = false;
      this.src = "";
      if (tag === "IFRAME") {
        this.contentWindow = { postMessage() {}, syncPlayControlFromServer() {} };
      }
    }
    addEventListener(type, fn) {
      if (!this.listeners.has(type)) this.listeners.set(type, []);
      this.listeners.get(type).push(fn);
    }
    dispatch(type, ev = {}) {
      for (const fn of this.listeners.get(type) || []) fn({ target: this, ...ev });
    }
    click() { this.dispatch("click"); }
    setAttribute(k, v) { this.attrs.set(k, String(v)); }
    getAttribute(k) { return this.attrs.get(k) ?? null; }
    appendChild(c) { this.children.push(c); return c; }
    append(...cs) { cs.forEach((c) => this.appendChild(c)); }
    replaceChildren(...cs) { this.children = []; this.append(...cs); }
    cloneNode() { return new MockEl(this.id, this.tagName); }
    replaceWith(next) { nodes.set(this.id, next); }
    remove() {}
    closest() { return null; }
    querySelector(sel) {
      if (!this.fields.has(sel)) {
        this.fields.set(sel, new MockEl(sel, sel === "#ide-ab-fa" || sel === "#ide-ab-fb" ? "IFRAME" : "DIV"));
      }
      return this.fields.get(sel);
    }
    querySelectorAll() { return []; }
  }

  const el = (id) => (nodes.has(id) ? nodes.get(id) : nodes.set(id, new MockEl(id)).get(id));
  const viewBtns = ["workbench", "compare", "research"].map((v) => {
    const b = el(`btn-ws-${v}`);
    b.dataset.wsView = v;
    return b;
  });
  const wsPanels = ["workbench", "compare", "research"].map((v) => el(`ws-${v}`));
  const win = new MockEl("window");
  win.innerWidth = 1280;
  win.localStorage = { getItem: () => null, setItem() {} };

  globalThis.window = win;
  globalThis.location = { origin: "http://127.0.0.1:9998" };
  globalThis.document = {
    documentElement: new MockEl("html"),
    getElementById: el,
    createElement: (tag) => new MockEl("", tag.toUpperCase()),
    querySelectorAll: (sel) => (sel === ".ide-view-btn" ? viewBtns : sel === ".ide-ws-panel" ? wsPanels : []),
  };

  const calls = [];
  globalThis.fetch = async (url, opts = {}) => {
    calls.push({ url, method: opts.method || "GET", body: opts.body ? JSON.parse(opts.body) : null });
    if (url === "/api/status") {
      return Response.json({
        project_dir: "/tmp/demo",
        sylph_enabled: true,
        sylph_compare_enabled: false,
        safe_sylph_tools: ["sylph_lockstep", "sylph_state"],
        primary_region: "us",
        multi_region: true,
        regions: [
          { id: "us", primary: true, label: "US", sylph_configured: true, sylph_mode: "shared", sylph_region: "us" },
          { id: "jp", primary: false, label: "<JP>", sylph_configured: true, sylph_mode: "shared", sylph_region: "jp_1_0" },
        ],
      });
    }
    if (url === "/api/ide/resources") return Response.json({ resources: [] });
    if (url === "/api/ide/resources?region=jp") {
      return new Response(JSON.stringify({ ok: false, error: "Region 'jp' has no bound lifted project directory" }), {
        status: 404,
      });
    }
    if (url === "/api/sylph/lockstep") {
      return Response.json({ ok: true, supported: true, enabled: false });
    }
    if (url === "/api/sylph/tool") {
      return Response.json({ ok: true, result: { identical: true } });
    }
    return Response.json({ ok: true });
  };

  t.after(() => {
    globalThis.document = prevDoc;
    globalThis.window = prevWin;
    globalThis.location = prevLoc;
    globalThis.fetch = prevFetch;
  });

  const flush = () => new Promise((r) => setImmediate(r));
  await import("../../main/resources/sozo/sozostudio/web/ide/shell.js?multi-region");
  await flush();
  await flush();

  // Region selector is shown and uses safe textContent (no raw HTML injection).
  const wrap = el("ide-region-wrap");
  const sel = el("ide-region-select");
  assert.equal(wrap.classList.contains("hidden"), false);
  assert.equal(sel.children.length, 2);
  assert.equal(sel.children[1].textContent, "<JP> (jp)");
  assert.equal(sel.children[1].value, "jp");

  // Switching to region without projectDir fetches ?region=jp and handles 404 cleanly.
  sel.value = "jp";
  sel.dispatch("change");
  await flush();
  await flush();
  assert.ok(calls.some((c) => c.url === "/api/ide/resources?region=jp"));
  assert.match(el("sb-project").textContent, /\[jp\]/);

  // Opening A/B Compare wires region embed URLs, lockstep toggle, audio, pair save, and diff.
  el("btn-ws-compare").click();
  await flush();
  await flush();
  const cmp = el("ws-compare-mount");
  assert.match(cmp.innerHTML, /\/embed\/sylph-region\/us\/\?view=play&amp;embed=1&amp;region=us/);
  assert.match(cmp.innerHTML, /\/embed\/sylph-region\/jp\/\?view=play&amp;embed=1&amp;region=jp_1_0&amp;muted=1/);

  const lockEl = cmp.querySelector("#ide-ab-lockstep");
  lockEl.checked = true;
  lockEl.dispatch("change");
  await flush();
  const lockPost = calls.find((c) => c.url === "/api/sylph/lockstep" && c.method === "POST");
  assert.deepEqual(lockPost.body, { enabled: true, members: ["us", "jp_1_0"], broadcast_input: true });

  const audioEl = cmp.querySelector("#ide-ab-audio");
  audioEl.value = "b";
  audioEl.dispatch("change");
  assert.match(cmp.querySelector("#ide-ab-fa").src, /muted=1/);
  assert.doesNotMatch(cmp.querySelector("#ide-ab-fb").src, /muted=1/);

  cmp.querySelector("#ide-ab-pair-slot").value = "boss_01";
  cmp.querySelector("#ide-ab-pair-save").click();
  await flush();
  assert.ok(calls.some((c) => c.url === "/api/sylph/tool" && c.body?.args?.op === "save_pair"));

  cmp.querySelector("#ide-ab-diff-btn").click();
  await flush();
  assert.equal(cmp.querySelector("#ide-ab-lockstep-badge").textContent, "Diff: identical");
});
