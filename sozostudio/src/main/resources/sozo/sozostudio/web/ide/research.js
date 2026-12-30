// Research workspace. Keep the inspection cursor independent of saved symbol ranges.
import { mountLab } from "./research-lab.js";

const API = "/api/research";
const SPACES = ["rom", "cpu", "wram"];
const PAGE = 60;
const LIMIT = { wram: 0x20000, cpu: 0x1000000, rom: 0x7fffffff };
const hex = (value, width = 6) => value.toString(16).toUpperCase().padStart(width, "0");
const locationOf = e => e.address == null ? "Unplaced" : `${(e.space || "rom").toUpperCase()} $${hex(e.address)}`;

export function parseAddress(text, space) {
  const match = /^(?:0x|\$)?([\da-f]{1,8}|[\da-f]{2}:[\da-f]{4})$/i.exec(text.trim());
  const n = match ? parseInt(match[1].replace(":", ""), 16) : NaN;
  if (!Number.isInteger(n) || !SPACES.includes(space) || n >= LIMIT[space]) {
    throw new Error(`Enter a valid ${space.toUpperCase()} hex address.`);
  }
  return n;
}

// A structured relationship kind keeps field layouts portable in the v1 schema.
export function inspectField(entry, kind, cursor, bytes) {
  const m = /^field \+\$([a-f0-9]{1,8}) ([ui])(8|16|24|32)$/i.exec(kind.trim());
  if (!m || entry.address == null) return null;
  const offset = parseInt(m[1], 16), width = Number(m[3]) / 8;
  if (offset + width > entry.length) throw new Error("Outside symbol length");
  const address = entry.address + offset;
  const i = address - cursor.address;
  const result = { space: entry.space, address };
  if (cursor.space === entry.space && i >= 0 && i + width <= bytes.length) {
    let value = 0;
    for (let k = width - 1; k >= 0; k--) value = value * 256 + parseInt(bytes[i + k], 16);
    const range = 256 ** width;
    if (m[2].toLowerCase() === "i" && value >= range / 2) value -= range;
    result.value = value;
  }
  return result;
}

// Coverage reports file offsets, not CPU addresses (even when the bank label matches).
export function coverageItem(item) {
  const address = typeof item.start_offset === "number" ? item.start_offset : parseAddress(item.start_offset, "rom");
  const bank = item.bank_hex ?? (item.bank == null ? "" : `$${hex(item.bank, 2)}`);
  const description = item.kind
    ? [item.kind, item.name, item.status].filter(Boolean).join(" · ")
    : `Bank ${bank} · ${item.mapped_active_bytes}/${item.active_bytes} active bytes mapped`;
  return { address, label: `$${hex(address)} · ${description}` };
}

export function formatRegionMapping(imp) {
  if (!imp || typeof imp !== "object") return "";
  const src = imp.source_span || imp.source_resource || "—";
  const kind = imp.kind || "asset";
  const mode = imp.mode || "reference";
  return `${imp.target_resource || ""} ← ${imp.source_region || ""} : ${src} [${kind}/${mode}]`;
}

export function formatRegionShaBadge(region) {
  if (!region || typeof region !== "object") return { text: "Unknown", kind: "muted" };
  if (!region.rom_loaded) {
    return region.expected_sha256
      ? { text: "Missing ROM", kind: "warn" }
      : { text: "Unloaded", kind: "muted" };
  }
  if (region.sha256_match === true) return { text: "SHA-256 OK", kind: "ok" };
  if (region.sha256_match === false) return { text: "SHA-256 MISMATCH", kind: "danger" };
  return { text: "Unpinned", kind: "muted" };
}

export function researchIndex(resources, saved) {
  const index = new Map();
  for (const resource of resources) {
    for (const entry of resource.research || []) {
      if (!index.has(entry.id)) index.set(entry.id, { resource: resource.id, ...entry });
    }
  }
  for (const entry of saved) index.set(entry.id, entry);
  return index;
}

// Preserve multiline evidence (including structured regression cases) verbatim.
function makeDraft(entry) {
  return {
    ...entry, address: entry.address == null ? "" : hex(entry.address),
    space: entry.space || "rom", length: entry.length ?? 1, confidence: entry.confidence ?? "",
    relationships: (entry.relationships || []).map(r => ({ ...r })),
    evidence: [...(entry.evidence || [])], steps: [...(entry.steps || [])], regressions: [...(entry.regressions || [])],
  };
}

export function researchEntry(draft) {
  const out = { ...draft };
  for (const key of ["id", "symbol", "type"]) {
    out[key] = out[key]?.trim();
    if (!out[key]) throw new Error(`${key} is required on the Symbol tab.`);
  }
  if (/[\s\\/]/.test(out.id)) throw new Error("ID cannot contain spaces or slashes.");
  for (const key of ["resource", "nativeStatus", "notes"]) if (!out[key]?.trim()) delete out[key];
  if (out.address.trim()) out.address = parseAddress(out.address, out.space);
  else delete out.address;
  out.length = Number(out.length);
  if (!Number.isSafeInteger(out.length) || out.length < 1) throw new Error("Length must be a positive byte count.");
  parseAddress(hex((out.address ?? 0) + out.length - 1), out.space);
  if (out.confidence === "") delete out.confidence;
  else {
    out.confidence = Number(out.confidence);
    if (!Number.isInteger(out.confidence) || out.confidence < 0 || out.confidence > 100) {
      throw new Error("Confidence must be a whole percentage from 0 to 100.");
    }
  }
  for (const key of ["evidence", "steps", "regressions"]) out[key] = out[key].filter(value => value.trim());
  out.relationships = out.relationships.filter(r => r.kind.trim() || r.target.trim());
  if (out.relationships.some(r => !r.kind.trim() || !r.target.trim())) throw new Error("Complete the relationship kind and target on References.");
  return out;
}

function el(tag, cls = "", text = "") {
  const item = document.createElement(tag);
  item.className = cls;
  item.textContent = text;
  return item;
}

function button(text, action, cls = "") {
  const b = el("button", cls, text);
  b.type = "button";
  b.onclick = action;
  return b;
}

function spaceOptions(select) {
  for (const space of SPACES) select.add(new Option(space.toUpperCase(), space));
}

function tabs(host, labels, select) {
  const buttons = labels.map(name => button(name, () => select(name)));
  host.append(...buttons);
  return current => buttons.forEach(b => b.setAttribute("aria-pressed", String(b.textContent === current)));
}

export async function mountResearch(container, ctx) {
  const root = el("section", "rs");
  root.innerHTML = `<aside class="rs-explorer">
    <header class="rs-bar"><strong>Explorer</strong><button type="button" data-new>+ New</button></header>
    <div data-coverage class="rs-muted"></div>
    <input type="search" aria-label="Filter symbols" placeholder="Find symbol, ID, address…">
    <select data-type aria-label="Filter by type"><option value="">All types</option></select>
    <div class="rs-list"></div><footer class="rs-bar"></footer>
  </aside>
  <div class="rs-main">
    <form class="rs-bar">
      <select aria-label="Address space"></select>
      <input aria-label="Hex address" spellcheck="false" size="10" placeholder="Hex address" required>
      <button type="submit">Go</button>
    </form>
    <div class="rs-tabs" aria-label="Memory view"></div>
    <div class="rs-view" tabindex="0"></div>
    <div class="rs-tabs" aria-label="Analysis tools"></div>
    <div class="rs-panel"></div>
    <footer class="rs-bar"><span role="status"></span></footer>
  </div>`;
  container.replaceChildren(root);
  const q = s => root.querySelector(s);
  const form = q("form"), space = q("form select"), address = q("form input");
  const search = q("aside input"), type = q("aside select"), list = q(".rs-list");
  const view = q(".rs-view"), panel = q(".rs-panel"), status = q("[role=status]");
  const [modes, tools] = root.querySelectorAll(".rs-tabs");
  const resources = ctx.resources || [];
  const byId = new Map(resources.map(r => [r.id, r]));
  const markDirty = ctx.setDirty || ctx.markDirty || (() => {});
  const primaryRegion = ctx.primaryRegion || "main";
  let currentRegion = ctx.activeRegion || primaryRegion;
  let knownRegions = Array.isArray(ctx.regions) ? ctx.regions.slice() : [];
  const rUrl = path => (!currentRegion || currentRegion === primaryRegion)
    ? path
    : `${path}${path.includes("?") ? "&" : "?"}region=${encodeURIComponent(currentRegion)}`;
  const regionCtx = {
    ...ctx,
    get: url => ctx.get(rUrl(url)),
    post: (url, body) => ctx.post(rUrl(url), body),
  };
  const apiReq = async (method, url, body) => {
    if (method === "PUT" && typeof ctx.put === "function") return ctx.put(url, body);
    if (method === "DELETE" && typeof ctx.del === "function") return ctx.del(url);
    const res = await fetch(url, {
      method,
      headers: body !== undefined ? { "Content-Type": "application/json" } : undefined,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    const text = await res.text();
    let data;
    try { data = JSON.parse(text); } catch { data = { error: text }; }
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
    return data;
  };
  let db, index = researchIndex(resources, []), selected, draft, labCleanup, dirty = false, dead = false, page = 0;
  let cursor = { space: "rom", address: 0 }, mode = "Hex", tool = "Symbol", request = 0;
  let session = 0;
  function say(message, error = false) {
    status.textContent = message;
    status.className = error ? "rs-error" : "rs-muted";
  }
  function change(value = true) {
    dirty = value;
    markDirty(value);
    save.disabled = !dirty;
    if (dirty) say("Unsaved changes");
  }
  const discard = () => !dirty || window.confirm("Discard unsaved Analysis changes?");
  const reload = button("Reload", () => discard() && load());
  const remove = button("Delete", () => {
    if (window.confirm(`Delete the saved record for ${selected.symbol} and discard edits? Project defaults will reappear if available.`)) persist(true);
  }, "rs-danger");
  const save = button("Save", () => persist(false), "rs-primary");
  q(".rs-main footer").append(reload, remove, save);

  function refreshIndex(data) {
    if (data.version !== 1 || !Array.isArray(data.entries) || typeof data.revision !== "string") throw new Error("Unsupported analysis database.");
    db = data;
    index = researchIndex(resources, data.entries);
    const old = type.value;
    type.options.length = 1;
    const types = new Set(Array.from(index.values(), e => e.type));
    for (const t of [...types].sort()) type.add(new Option(t, t));
    if (types.has(old)) type.value = old;
  }
  function renderList(focus = false) {
    const query = search.value.trim().toLowerCase();
    const matches = Array.from(index.values()).filter(e => (!type.value || e.type === type.value) &&
      (!query || [e.id, e.symbol, e.type, e.resource, locationOf(e), e.notes].join(" ").toLowerCase().includes(query)));
    if (focus) page = Math.max(0, Math.floor(matches.indexOf(selected) / PAGE));
    const pages = Math.max(1, Math.ceil(matches.length / PAGE));
    page = Math.min(page, pages - 1);
    list.replaceChildren();
    for (const entry of matches.slice(page * PAGE, (page + 1) * PAGE)) {
      const b = button("", () => choose(entry));
      b.title = `${entry.id} · ${entry.symbol}`;
      b.setAttribute("aria-current", String(selected === entry));
      b.append(el("strong", "", entry.symbol), el("small", "", `${locationOf(entry)} · ${entry.type}`));
      list.append(b);
    }
    if (!matches.length) list.append(el("p", "rs-muted", index.size ? "No matching symbols." : "Create your first symbol at the current address."));
    const prev = button("‹", () => { page--; renderList(); });
    const next = button("›", () => { page++; renderList(); });
    prev.title = "Previous page";
    next.title = "Next page";
    prev.disabled = !page;
    next.disabled = page + 1 >= pages;
    q("aside footer").replaceChildren(prev, el("small", "", `${page + 1}/${pages} · ${matches.length} symbols`), next);
    if (focus) list.querySelector('[aria-current=true]')?.scrollIntoView({ block: "nearest" });
    else list.scrollTop = 0;
  }
  search.oninput = type.onchange = () => { page = 0; renderList(); };
  q("[data-new]").onclick = () => choose(null);

  function newDraft() {
    const base = `symbol:${cursor.space}:${hex(cursor.address)}`;
    let id = base;
    for (let n = 2; index.has(id); n++) id = `${base}:${n}`;
    return makeDraft({ ...cursor, id, symbol: "", type: "u8" });
  }
  function choose(entry, force = false) {
    if (!force && !discard()) return;
    ++session;
    labCleanup?.();
    labCleanup = null;
    selected = entry;
    draft = entry ? makeDraft(entry) : newDraft();
    remove.hidden = !entry || !db.entries.some(e => e.id === entry.id);
    change(false);
    say(entry ? `${remove.hidden ? "Project" : "Saved"} · ${entry.id}` : "New symbol");
    renderList(true);
    openPanel("Symbol");
    inspect(entry?.address == null ? cursor : { space: entry.space || "rom", address: entry.address });
  }

  async function load() {
    root.inert = true;
    coverage();
    say("Loading analysis…");
    try {
      const data = await ctx.get(rUrl(API));
      if (dead) return;
      if (!db) for (const b of root.querySelectorAll("button,input,select")) b.disabled = false;
      refreshIndex(data);
      const id = selected?.id ?? ctx.researchId ?? ctx.resource?.id;
      const focus = index.get(id) || Array.from(index.values()).find(e => id && e.resource === id);
      choose(focus || index.values().next().value || null, true);
      if (!focus && ctx.researchId) say("No matching analysis entry.");
    } catch (err) {
      if (!db) {
        for (const b of root.querySelectorAll("aside button, aside input, [data-type], .rs-main footer button, .rs-tabs[aria-label='Analysis tools'] button")) b.disabled = b !== reload;
        inspect(cursor);
        edit.textContent = "Analysis records unavailable. Browse memory or reload to retry.";
      }
      say(err.message, true);
    } finally {
      root.inert = false;
    }
  }

  async function persist(deleting) {
    try {
      const entry = deleting ? null : researchEntry(draft);
      if (entry && !selected && index.has(entry.id)) throw new Error("ID already exists. Choose another or edit the existing symbol.");
      root.inert = true;
      say("Saving…");
      const data = await ctx.post(rUrl(API), { revision: db.revision, ...(deleting ? { delete: selected.id } : { entry }) });
      if (dead) return;
      refreshIndex(data);
      choose(index.get(selected?.id ?? entry.id) || null, true);
      say(deleting ? "Saved record removed" : "Saved");
    } catch (err) {
      say(err.status === 409 ? "Changed elsewhere. Copy your edits before reloading." : err.message, true);
    } finally {
      root.inert = false;
    }
  }

  // Field edits update a private draft, never an index/seed object or the server.
  const edit = el("div", "rs-edit"), lab = el("div", "rs-lab"), regionsBox = el("div", "rs-regions");
  panel.append(edit, lab, regionsBox);
  function field(host, label, object, key, kind = "text", readOnly = false) {
    const multi = kind === "textarea";
    const wrap = el("label", multi ? "rs-wide" : "", label);
    const input = el(multi ? "textarea" : kind === "space" ? "select" : "input");
    if (kind === "space") spaceOptions(input);
    else if (multi) input.rows = 3;
    else input.type = kind;
    input.value = object[key] ?? "";
    input.readOnly = readOnly;
    input.oninput = () => { object[key] = input.value; change(); };
    wrap.append(input);
    host.append(wrap);
    return input;
  }
  function openResource(resource, line) {
    if (byId.has(resource)) ctx.open(resource, line);
    else say("Resource not in this project.", true);
  }
  function symbolPanel() {
    const fields = el("div", "rs-fields");
    field(fields, "Symbol", draft, "symbol");
    field(fields, selected ? "ID · fixed" : "ID", draft, "id", "text", !!selected);
    field(fields, "Type / structure", draft, "type");
    field(fields, "Confidence (%)", draft, "confidence", "number");
    field(fields, "Space", draft, "space", "space");
    field(fields, "Address (hex)", draft, "address");
    field(fields, "Length (bytes)", draft, "length", "number");
    field(fields, "Resource ID", draft, "resource");
    field(fields, "Native status", draft, "nativeStatus");
    field(fields, "Notes", draft, "notes", "textarea");
    const actions = el("div", "rs-bar");
    actions.append(button("Use cursor", () => {
      draft.space = cursor.space;
      draft.address = hex(cursor.address);
      change();
      openPanel("Symbol");
    }), button("Go to symbol", () => navigate(draft.space, draft.address)));
    if (draft.resource) actions.append(button("Open resource", () => openResource(draft.resource)));
    edit.append(actions, fields);
  }
  function evidencePanel() {
    for (const [key, title] of [["evidence", "Evidence"], ["steps", "Reproduction steps"], ["regressions", "Regression tests"]]) {
      const rows = draft[key];
      const header = el("div", "rs-bar");
      const group = el("div", "rs-fields");
      function add() {
        const i = rows.length;
        rows.push("");
        field(group, `${title} ${i + 1}`, rows, i, "textarea").focus();
      }
      header.append(el("h3", "", title), button("+ Add", add));
      edit.append(header, group);
      if (!rows.length) rows.push("");
      rows.forEach((_, i) => field(group, `${title} ${i + 1}`, rows, i, "textarea"));
    }
    edit.append(el("p", "rs-muted", "Clear a field to remove it on save."));
  }
  let fieldUpdates = [];
  function referencesPanel() {
    const links = draft.relationships;
    const actions = el("div", "rs-bar");
    function addLink(kind) {
      links.push({ kind, target: "" });
      change();
      openPanel("References");
      edit.querySelectorAll("input")[links.length * 2 - 2].focus();
    }
    actions.append(button("+ Link", () => addLink("")), button("+ Field", () => addLink("field +$00 u8")));
    edit.append(actions, el("p", "rs-muted", "Target a symbol or resource ID. For fields, use a name and Kind like field +$02 u16 (little-endian u/i 8, 16, 24 or 32)."));
    links.forEach((rel, i) => {
      const line = el("div", "rs-row");
      const kind = field(line, "Kind", rel, "kind");
      field(line, "Target", rel, "target");
      const output = el("span", "rs-muted");
      line.append(output);
      function updateField() {
        output.replaceChildren();
        if (!draft.address) return;
        try {
          const address = parseAddress(draft.address, draft.space);
          const bytes = inspection?.hex?.match(/[a-f\d]{2}/ig) || [];
          const f = inspectField({ ...draft, address }, rel.kind, cursor, bytes);
          if (f) output.append(button(`$${hex(f.address)}${f.value == null ? "" : ` = ${f.value}`}`, () => navigate(f.space, hex(f.address))));
        } catch (err) { output.textContent = err.message; }
      }
      kind.addEventListener("input", updateField);
      fieldUpdates.push(updateField);
      updateField();
      const follow = button("Follow", () => {
        const target = index.get(rel.target);
        if (target) choose(target);
        else openResource(rel.target);
      });
      const showLink = () => { follow.hidden = !index.has(rel.target) && !byId.has(rel.target); };
      line.addEventListener("input", showLink);
      showLink();
      line.append(follow, button("Remove", () => { links.splice(i, 1); change(); openPanel("References"); }));
      edit.append(line);
    });
    edit.append(el("h3", "", "Incoming references"));
    const refs = el("div", "rs-bar");
    for (const entry of index.values()) {
      for (const rel of entry.relationships || []) {
        if (rel.target === draft.id || rel.target === draft.resource) {
          refs.append(button(`${entry.symbol} · ${rel.kind}`, () => choose(entry)));
        }
      }
    }
    for (const resource of resources) {
      for (const ref of resource.refs || []) {
        if (ref.id === draft.resource || ref.id === draft.id) {
          refs.append(button(`${resource.label || resource.id}${ref.line ? `:${ref.line}` : ""}`, () => openResource(resource.id, ref.line)));
        }
      }
    }
    edit.append(refs.childElementCount ? refs : el("p", "rs-muted", "No incoming links."));
  }
  const showTool = tabs(tools, ["Symbol", "References", "Evidence", "Lab", "Regions"], openPanel);
  let regionsData = null;
  let importsData = [];
  const importStatusById = new Map();
  let regionsToken = 0;

  async function refreshRegionsPanel() {
    const tok = ++regionsToken;
    regionsBox.replaceChildren(el("p", "rs-muted", "Loading regions and cross-region imports…"));
    try {
      const [regRes, impRes] = await Promise.all([
        ctx.get("/api/regions"),
        ctx.get("/api/regions/imports"),
      ]);
      if (dead || tok !== regionsToken) return;
      regionsData = regRes;
      knownRegions = Array.isArray(regRes?.regions) ? regRes.regions : [];
      importsData = Array.isArray(impRes?.imports) ? impRes.imports : [];
      syncRegionSelect();
      renderRegionsPanel();
    } catch (err) {
      if (!dead && tok === regionsToken) {
        regionsBox.replaceChildren(el("p", "rs-error", `Unable to load regions: ${err.message}`));
      }
    }
  }

  function renderRegionsPanel() {
    regionsBox.replaceChildren();
    const listRegions = Array.isArray(regionsData?.regions) ? regionsData.regions : knownRegions;
    const head = el("div", "rs-bar");
    head.append(el("h3", "", "Regions & Localization"), button("Refresh", () => refreshRegionsPanel()));
    regionsBox.append(head);
    if (listRegions.length <= 1) {
      regionsBox.append(
        el(
          "p",
          "rs-muted",
          "Single-ROM workspace. Launch with --region <id> and --region-rom <id>=<path> (or add local-only entries in .sozo/local-regions.json) to attach donor regions for cross-region imports and lockstep comparison."
        )
      );
    }

    const regTableWrap = el("div", "rs-table-wrap");
    const regTable = el("table", "rs-data-table");
    const regThead = el("thead");
    const regHr = el("tr");
    for (const col of ["ID", "Label", "Role", "ROM", "SHA-256", "Sylph", "Project", "Actions"]) {
      regHr.append(el("th", "", col));
    }
    regThead.append(regHr);
    regTable.append(regThead);
    const regTbody = el("tbody");
    for (const r of listRegions) {
      const tr = el("tr");
      const idCell = el("td", "rs-mono", r.primary ? `${r.id} (primary)` : r.id);
      const labelCell = el("td", "", r.label || r.id);
      const roleCell = el("td", "", r.role || "reference");
      const romCell = el("td");
      if (r.rom_loaded) {
        const sizeText = Number.isFinite(r.size_bytes) ? ` · ${r.size_bytes.toLocaleString()} B` : "";
        romCell.append(el("span", "rs-pill rs-pill-ok", `${r.rom_name || "Loaded"}${sizeText}`));
        if (r.mapper) romCell.append(el("small", "", r.mapper));
      } else {
        romCell.append(el("span", "rs-pill rs-pill-muted", r.error ? "Error" : "Not loaded"));
        if (r.error) romCell.title = r.error;
      }
      const shaBadge = formatRegionShaBadge(r);
      const shaCell = el("td");
      const shaPill = el("span", `rs-pill rs-pill-${shaBadge.kind}`, shaBadge.text);
      const fullSha = r.rom_sha256 || r.expected_sha256 || "";
      if (fullSha) {
        shaPill.title = r.expected_sha256 && r.rom_sha256 && r.expected_sha256 !== r.rom_sha256
          ? `Expected: ${r.expected_sha256}\nActual: ${r.rom_sha256}`
          : fullSha;
      }
      shaCell.append(shaPill);
      if (fullSha) shaCell.append(el("small", "rs-mono", fullSha.slice(0, 12)));
      const sylphText = r.sylph_configured
        ? (r.sylph_mode === "shared" ? `shared:${r.sylph_region || r.id}` : r.sylph_mode)
        : "none";
      const sylphCell = el("td", "rs-mono", sylphText);
      const projCell = el("td", "", r.project_loaded ? "Loaded" : "—");
      const actCell = el("td");
      const actBar = el("div", "rs-bar");
      if (r.rom_loaded) {
        actBar.append(button("Capture SHA-256", async () => {
          try {
            await apiReq("PUT", `/api/regions/${encodeURIComponent(r.id)}`, { capture_sha256: true });
            say(`Captured SHA-256 for region ${r.id}`);
            await ctx.refreshStatus?.();
            await refreshRegionsPanel();
          } catch (e) { say(e.message, true); }
        }));
      }
      if (r.declared && !r.primary) {
        actBar.append(button("Delete", async () => {
          try {
            await apiReq("DELETE", `/api/regions/${encodeURIComponent(r.id)}`);
            say(`Removed declared region ${r.id}`);
            await ctx.refreshStatus?.();
            await refreshRegionsPanel();
          } catch (e) { say(e.message, true); }
        }, "rs-danger"));
      }
      actCell.append(actBar);
      tr.append(idCell, labelCell, roleCell, romCell, shaCell, sylphCell, projCell, actCell);
      regTbody.append(tr);
    }
    regTable.append(regTbody);
    regTableWrap.append(regTable);
    regionsBox.append(regTableWrap);

    const declDetails = el("details", "rs-reg-details");
    declDetails.append(el("summary", "", "Declare / Update Region Metadata (BYOR)"));
    const declForm = el("div", "rs-row");
    const mkInput = (parent, lbl, placeholder = "") => {
      const wrap = el("label", "", lbl);
      const inp = el("input");
      inp.placeholder = placeholder;
      wrap.append(inp);
      parent.append(wrap);
      return inp;
    };
    const dId = mkInput(declForm, "ID (slug)", "jp");
    const dLabel = mkInput(declForm, "Label", "JP 1.0");
    const dRole = mkInput(declForm, "Role", "donor");
    const dSha = mkInput(declForm, "Expected SHA-256 (optional)", "64 hex chars");
    const dNotes = mkInput(declForm, "Notes (optional)", "Clean-room notes");
    const dCapWrap = el("label", "rs-check-inline");
    const dCap = el("input");
    dCap.type = "checkbox";
    dCapWrap.append(dCap, el("span", "", "Capture loaded SHA-256"));
    declForm.append(dCapWrap);
    declForm.append(button("Save Region", async () => {
      const id = dId.value.trim();
      if (!id) { say("Enter a region ID slug.", true); return; }
      const payload = {};
      if (dLabel.value.trim()) payload.label = dLabel.value.trim();
      if (dRole.value.trim()) payload.role = dRole.value.trim();
      if (dSha.value.trim()) payload.expected_sha256 = dSha.value.trim();
      if (dNotes.value.trim()) payload.notes = dNotes.value.trim();
      if (dCap.checked) payload.capture_sha256 = true;
      try {
        await apiReq("PUT", `/api/regions/${encodeURIComponent(id)}`, payload);
        say(`Saved region ${id}`);
        await ctx.refreshStatus?.();
        await refreshRegionsPanel();
      } catch (e) { say(e.message, true); }
    }, "rs-primary"));
    declDetails.append(declForm);
    regionsBox.append(declDetails);

    // Cross-region imports
    const impHead = el("div", "rs-bar");
    const verifyAllBtn = button("Verify All", async () => {
      try {
        const res = await ctx.post("/api/regions/imports/resolve", {});
        for (const item of res?.results || []) {
          importStatusById.set(item.id, item);
        }
        say(`Verified ${res.count} import(s): ${res.passed} ok, ${res.failed} failed`, res.failed > 0);
        renderRegionsPanel();
      } catch (e) { say(e.message, true); }
    });
    impHead.append(el("h3", "", `Cross-Region Imports (${importsData.length})`), verifyAllBtn);
    regionsBox.append(impHead);

    if (importsData.length === 0) {
      regionsBox.append(el("p", "rs-muted", "No cross-region asset/code imports declared in ir/kintsugi/localization.json."));
    } else {
      const impWrap = el("div", "rs-table-wrap");
      const impTable = el("table", "rs-data-table");
      const iHead = el("thead");
      const iHr = el("tr");
      for (const col of ["ID", "Mapping", "Status", "Actions"]) iHr.append(el("th", "", col));
      iHead.append(iHr);
      impTable.append(iHead);
      const iBody = el("tbody");
      for (const imp of importsData) {
        const tr = el("tr");
        tr.append(el("td", "rs-mono", imp.id));
        tr.append(el("td", "rs-mono", formatRegionMapping(imp)));
        const stCell = el("td");
        const st = importStatusById.get(imp.id);
        if (!st) {
          stCell.append(el("span", "rs-pill rs-pill-muted", "Not verified"));
        } else if (st.ok) {
          const pill = el("span", "rs-pill rs-pill-ok", `OK · ${st.bytes.toLocaleString()} B · ${(st.sha256 || "").slice(0, 8)}`);
          if (st.sha256) pill.title = st.sha256;
          stCell.append(pill);
        } else {
          const pill = el("span", "rs-pill rs-pill-danger", st.status || "error");
          if (st.error) pill.title = st.error;
          stCell.append(pill);
        }
        tr.append(stCell);
        const aCell = el("td");
        const aBar = el("div", "rs-bar");
        aBar.append(button("Verify", async () => {
          try {
            const res = await ctx.post("/api/regions/imports/resolve", { ids: [imp.id] });
            const item = res?.results?.[0];
            if (item) importStatusById.set(imp.id, item);
            say(item?.ok ? `Import ${imp.id}: OK` : `Import ${imp.id}: ${item?.error || "failed"}`, !item?.ok);
            renderRegionsPanel();
          } catch (e) { say(e.message, true); }
        }));
        aBar.append(button("Delete", async () => {
          try {
            await apiReq("DELETE", `/api/regions/imports/${encodeURIComponent(imp.id)}`);
            importStatusById.delete(imp.id);
            say(`Deleted import ${imp.id}`);
            await refreshRegionsPanel();
          } catch (e) { say(e.message, true); }
        }, "rs-danger"));
        aCell.append(aBar);
        tr.append(aCell);
        iBody.append(tr);
      }
      impTable.append(iBody);
      impWrap.append(impTable);
      regionsBox.append(impWrap);
    }

    const addImpDetails = el("details", "rs-reg-details");
    addImpDetails.append(el("summary", "", "Add / Update Import"));
    const addForm = el("div", "rs-row");
    const iId = mkInput(addForm, "ID", "font_donor");
    const iTarget = mkInput(addForm, "Target resource", "mods/font.bin");
    const iSrcRegWrap = el("label", "", "Source region");
    const iSrcReg = el("input");
    iSrcReg.placeholder = listRegions[1]?.id || "jp";
    iSrcRegWrap.append(iSrcReg);
    addForm.append(iSrcRegWrap);
    const iKindWrap = el("label", "", "Kind");
    const iKind = el("select");
    for (const k of ["asset", "code", "palette", "text", "map", "sprite", "audio", "raw"]) {
      iKind.add(new Option(k, k));
    }
    iKindWrap.append(iKind);
    addForm.append(iKindWrap);
    const iModeWrap = el("label", "", "Mode");
    const iMode = el("select");
    for (const m of ["reference", "overlay", "patch"]) iMode.add(new Option(m, m));
    iModeWrap.append(iMode);
    addForm.append(iModeWrap);
    const iSpan = mkInput(addForm, "Source span (hex)", "0x000000..0x0000FF");
    const iRes = mkInput(addForm, "Or source resource", "ir/kintsugi/file.json");
    const iNotes = mkInput(addForm, "Notes (optional)", "");
    addForm.append(button("Save Import", async () => {
      const payload = {
        id: iId.value.trim(),
        target_resource: iTarget.value.trim(),
        source_region: iSrcReg.value.trim(),
        kind: iKind.value,
        mode: iMode.value,
      };
      if (iSpan.value.trim()) payload.source_span = iSpan.value.trim();
      if (iRes.value.trim()) payload.source_resource = iRes.value.trim();
      if (iNotes.value.trim()) payload.notes = iNotes.value.trim();
      try {
        await ctx.post("/api/regions/imports", payload);
        say(`Saved import ${payload.id}`);
        await refreshRegionsPanel();
      } catch (e) { say(e.message, true); }
    }, "rs-primary"));
    addImpDetails.append(addForm);
    regionsBox.append(addImpDetails);

    // Quick cross-region ROM byte diff tool
    regionsBox.append(el("h3", "", "Cross-Region ROM Byte Diff"));
    const diffRow = el("div", "rs-row");
    const diffAWrap = el("label", "", "Region A");
    const diffA = el("select");
    const diffBWrap = el("label", "", "Region B");
    const diffB = el("select");
    for (const r of listRegions) {
      diffA.add(new Option(`${r.label || r.id} (${r.id})`, r.id));
      diffB.add(new Option(`${r.label || r.id} (${r.id})`, r.id));
    }
    if (listRegions.length >= 2) diffB.value = listRegions[1].id;
    diffAWrap.append(diffA);
    diffBWrap.append(diffB);
    diffRow.append(diffAWrap, diffBWrap);
    const diffOffA = mkInput(diffRow, "Offset A", "0x000000");
    diffOffA.value = "0x000000";
    const diffOffB = mkInput(diffRow, "Offset B (blank = A)", "");
    const diffLen = mkInput(diffRow, "Length (1–65536)", "256");
    diffLen.value = "256";
    const diffOut = el("div", "rs-diff-out");
    diffRow.append(button("Compare", async () => {
      diffOut.replaceChildren(el("p", "rs-muted", "Comparing…"));
      const ra = diffA.value;
      const rb = diffB.value;
      if (!ra || !rb) {
        diffOut.replaceChildren(el("p", "rs-error", "Select two regions to compare."));
        return;
      }
      const params = new URLSearchParams({
        other: rb,
        offset: diffOffA.value.trim() || "0",
        length: diffLen.value.trim() || "256",
      });
      if (diffOffB.value.trim()) params.set("other_offset", diffOffB.value.trim());
      try {
        const res = await ctx.get(`/api/regions/${encodeURIComponent(ra)}/diff?${params.toString()}`);
        diffOut.replaceChildren();
        const summary = `${res.diff_count} difference(s) across ${res.length} byte(s)` +
          (res.truncated ? ` (showing first ${res.diffs.length})` : "");
        diffOut.append(el("p", "rs-muted", summary));
        if (res.diffs.length > 0) {
          const dt = el("table", "rs-data-table");
          const dh = el("thead");
          const dhr = el("tr");
          for (const c of ["+Idx", `${ra} Offset`, ra, `${rb} Offset`, rb]) dhr.append(el("th", "", c));
          dh.append(dhr);
          dt.append(dh);
          const dbd = el("tbody");
          for (const d of res.diffs) {
            const tr = el("tr");
            tr.append(
              el("td", "rs-mono", `+${d.index}`),
              el("td", "rs-mono", d.offset_hex),
              el("td", "rs-mono", d.a_hex),
              el("td", "rs-mono", d.other_offset_hex),
              el("td", "rs-mono", d.b_hex)
            );
            dbd.append(tr);
          }
          dt.append(dbd);
          const wrap = el("div", "rs-table-wrap");
          wrap.append(dt);
          diffOut.append(wrap);
        }
      } catch (e) {
        diffOut.replaceChildren(el("p", "rs-error", e.message));
      }
    }));
    regionsBox.append(diffRow, diffOut);
  }

  function openPanel(name) {
    tool = name;
    fieldUpdates = [];
    showTool(name);
    panel.scrollTop = 0;
    edit.replaceChildren();
    edit.hidden = name === "Lab" || name === "Regions";
    lab.hidden = name !== "Lab";
    regionsBox.hidden = name !== "Regions";
    if (name === "Symbol") symbolPanel();
    if (name === "References") referencesPanel();
    if (name === "Evidence") evidencePanel();
    if (name === "Regions") refreshRegionsPanel();
    if (name === "Lab" && !labCleanup) {
      const current = session;
      lab.replaceChildren();
      const getEntry = () => researchEntry(!selected && !draft.symbol.trim()
        ? { ...draft, symbol: `Unnamed · ${draft.space.toUpperCase()} $${draft.address}` }
        : draft);
      let entry;
      try { entry = getEntry(); } catch { entry = selected || null; }
      labCleanup = mountLab(lab, { ctx: regionCtx, entry, rom: db.rom, getEntry, append(patch) {
        if (current !== session || dead) return;
        for (const key of ["evidence", "steps", "regressions"]) draft[key].push(...(patch[key] || []));
        change();
        if (tool === "Evidence") openPanel(tool);
        say("Added to draft · review Evidence before saving");
      }});
    }
  }

  let inspection;
  const showMode = tabs(modes, ["Hex", "Disassembly", "IR"], name => {
    mode = name;
    showMode(name);
    if (inspection) renderInspection();
  });
  showMode(mode);
  spaceOptions(space);
  function navigate(targetSpace, text) {
    try { inspect({ space: targetSpace, address: parseAddress(text, targetSpace) }); }
    catch (err) { say(err.message, true); }
  }
  form.onsubmit = event => { event.preventDefault(); navigate(space.value, address.value); };
  const back = button("−80", () => inspect({ ...cursor, address: Math.max(0, cursor.address - 128) }));
  const forward = button("+80", () => inspect({ ...cursor, address: cursor.address + 128 }));
  back.title = "Previous 128 bytes";
  forward.title = "Next 128 bytes";
  const regionSel = el("select");
  regionSel.setAttribute("data-region", "");
  regionSel.setAttribute("aria-label", "Analysis region");
  function syncRegionSelect() {
    regionSel.hidden = knownRegions.length <= 1;
    regionSel.replaceChildren();
    for (const r of knownRegions) {
      regionSel.add(new Option(`${r.label || r.id} (${r.id})`, r.id));
    }
    regionSel.value = currentRegion;
  }
  syncRegionSelect();
  regionSel.onchange = () => {
    const next = regionSel.value || primaryRegion;
    if (next === currentRegion) return;
    if (typeof ctx.setRegion === "function") {
      Promise.resolve(ctx.setRegion(next)).then(ok => {
        if (ok === false && !dead) regionSel.value = currentRegion;
      });
      return;
    }
    currentRegion = next;
    labCleanup?.();
    labCleanup = null;
    load();
  };
  form.append(back, forward, regionSel);
  async function inspect(target) {
    const token = ++request;
    cursor = target;
    if (db && !selected && !dirty) {
      draft = newDraft();
      if (tool !== "Lab") openPanel(tool);
    }
    space.value = target.space;
    address.value = hex(target.address);
    const limit = LIMIT[target.space];
    back.disabled = target.address === 0;
    forward.disabled = target.address + 128 >= limit;
    inspection = null;
    fieldUpdates.forEach(fn => fn());
    view.textContent = "Reading…";
    try {
      if (target.address >= limit) throw new Error("Address outside this range.");
      const data = await ctx.post(rUrl(`${API}/inspect`), { ...target, length: Math.min(128, limit - target.address) });
      if (dead || token !== request) return;
      inspection = data;
      fieldUpdates.forEach(fn => fn());
      renderInspection();
    } catch (err) {
      if (!dead && token === request) view.replaceChildren(el("p", "rs-error", `Inspection unavailable: ${err.message}`));
    }
  }
  function renderInspection() {
    const data = inspection;
    view.replaceChildren();
    view.scrollTop = view.scrollLeft = 0;
    const row = el("div", "rs-bar");
    const source = data.source === "base" ? "Base ROM" : "Live Sylph";
    const analysis = mode === "IR" && data.ir ? " · Live pseudo-C" : mode === "Disassembly" && data.lines?.length ? " · Live disassembly" : "";
    row.append(el("span", "rs-muted", `${locationOf(cursor)} · ${source} bytes${analysis}`));
    for (const key of ["cpu", "rom"]) {
      if (cursor.space !== key && Number.isInteger(data[key])) {
        row.append(button(`${key.toUpperCase()} $${hex(data[key])}`, () => inspect({ space: key, address: data[key] })));
      }
    }
    const symbols = Array.from(index.values()).filter(e => (e.space || "rom") === cursor.space &&
      e.address != null && e.address <= cursor.address && e.address + (e.length || 1) > cursor.address);
    if (db) for (const symbol of symbols.slice(0, 8)) row.append(button(symbol.symbol, () => choose(symbol)));
    view.append(row);
    const table = el("table");
    if (mode === "Hex") {
      const bytes = (data.hex || "").match(/[a-f\d]{2}/gi) || [];
      for (let offset = 0; offset < bytes.length; offset += 16) {
        const tr = el("tr");
        tr.append(el("th", "", hex(cursor.address + offset)));
        let ascii = "";
        for (let i = offset; i < offset + 16; i++) {
          const td = el("td");
          if (bytes[i]) {
            const addr = cursor.address + i;
            const b = button(bytes[i].toUpperCase(), () => inspect({ space: cursor.space, address: addr }), "rs-byte");
            b.setAttribute("aria-current", String(i === 0));
            b.title = `Inspect $${hex(addr)}`;
            const n = parseInt(bytes[i], 16);
            ascii += n >= 32 && n <= 126 ? String.fromCharCode(n) : ".";
            td.append(b);
          }
          tr.append(td);
        }
        tr.append(el("td", "rs-muted", ascii));
        table.append(tr);
      }
    } else if (mode === "Disassembly" && data.lines?.length) {
      for (const line of data.lines) {
        const tr = el("tr"), addr = el("th");
        addr.append(button(`$${hex(line.address)}`, () => inspect({ space: "cpu", address: line.address })));
        tr.append(addr, el("td", "rs-muted", line.bytes), el("td", "", line.text), el("td", "rs-muted", line.executed ? "Executed" : ""));
        table.append(tr);
      }
    }
    const text = mode === "IR" ? data.ir : mode === "Disassembly" ? data.disassembly : null;
    if (table.rows.length) view.append(table);
    else if (text) view.append(el("pre", "", typeof text === "string" ? text : JSON.stringify(text, null, 2)));
    else view.append(el("p", "rs-muted", `${mode} unavailable at this address.`));
    if (data.warning) view.append(el("p", "rs-muted", data.warning));
    const refs = el("div", "rs-bar");
    const roles = { readers: "Read", writers: "Write", callers: "Caller", callees: "Callee" };
    for (const [key, role] of Object.entries(roles)) {
      for (const ref of data.xrefs?.[key] || []) {
        const pc = typeof ref === "string" ? ref : ref.pc ?? ref.address ?? ref.target ?? ref.addr;
        if (pc != null) {
          const label = typeof pc === "number" ? hex(pc) : pc;
          refs.append(button(`${role} · ${label}`, () => navigate("cpu", label)));
        }
      }
    }
    if (refs.childElementCount) view.append(refs);
  }

  function coveragePicker(box, label, items) {
    if (!items?.length) return;
    const select = el("select");
    select.setAttribute("aria-label", `Jump to ROM ${label}`);
    select.add(new Option(`${label} · ${items.length}`, ""));
    for (const item of items) {
      const option = coverageItem(item);
      select.add(new Option(option.label, String(option.address)));
    }
    select.onchange = () => {
      if (select.value !== "") inspect({ space: "rom", address: Number(select.value) });
      select.selectedIndex = 0;
    };
    box.append(select);
  }
  let coverageId = 0;
  async function coverage() {
    const id = ++coverageId;
    const box = q("[data-coverage]");
    box.textContent = "Checking ROM coverage…";
    try {
      const data = await ctx.post(rUrl(`${API}/coverage`), {});
      if (dead || id !== coverageId) return;
      const romSize = data.rom_size_bytes;
      const active = data.coverage?.active_rom_bytes;
      const mapped = data.coverage?.mapped_active_bytes;
      const text = el("small", "", `Live ${data.mapper || "ROM"} · ${romSize.toLocaleString()} bytes`);
      box.replaceChildren(text);
      if (active > 0 && Number.isFinite(mapped)) {
        const progress = el("progress");
        progress.max = active;
        progress.value = mapped;
        progress.setAttribute("aria-label", "Mapped active ROM bytes");
        box.append(progress, el("small", "", `${mapped.toLocaleString()} / ${active.toLocaleString()} active bytes mapped`));
      } else box.append(el("small", "", "No active coverage recorded."));
      coveragePicker(box, "Banks", data.banks);
      coveragePicker(box, "Regions", data.regions);
    } catch (err) {
      if (dead || id !== coverageId) return;
      box.textContent = "ROM coverage unavailable";
      box.title = err.message;
    }
  }
  await load();
  return () => {
    dead = true;
    labCleanup?.();
    root.remove();
  };
}
