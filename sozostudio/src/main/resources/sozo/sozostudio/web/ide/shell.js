// Sozo IDE Shell — keyboard-first workbench, folder explorer, bidirectional refs,
// tabs with dirty guards, navigation history, help popovers, generic Palette Lab & A/B Compare.

import { mountEditor } from "./editor.js";
import {
  mountPlay,
  PLAY_FORWARDED_CODES,
  buildSylphKeyMessage,
  postSylphMessage,
  romSwapEndpoint,
  sylphToolEndpoint,
  postRomBinarySwap,
  formatRomSwapStatus,
  postSylphSyncState,
  formatSyncStateStatus,
  buildCompareSources,
  formatLockstepDiff,
  saveOrLoadPair,
} from "./play.js";
import { mountAssist } from "./assist.js";

const $ = (id) => document.getElementById(id);

const BUILTIN_WORKSPACE_VIEWS = new Set([
  "workbench",
  "search",
  "research",
  "play",
  "palettes",
  "compare",
  "classic",
]);
const WORKSPACE_VIEW_ID_RE = /^[a-z0-9-]+$/;
const PLUGIN_URL_PREFIX = "/plugin/";

const state = {
  status: null,
  primaryRegion: "main",
  regions: [],
  activeRegion: "main",
  resources: [],
  byId: new Map(),
  backlinks: new Map(), // targetId -> [{ fromId, fromLabel, line }]
  collapsedFolders: new Set(),
  selectedKind: "all",
  treeRows: [],
  focusedTreeIdx: -1,

  // Tabs & active mount
  openTabs: [], // [{ id, dirty }]
  activeId: null,
  activeDetail: null,
  activeMount: null,
  workspaceEpoch: 0,
  playCleanup: null,
  split: null,
  splitGeneration: 0,
  initialized: false,
  projectKey: null,
  layout: defaultLayout(),
  researchDirty: false,
  researchCleanup: null,
  searchMounted: false,

  // Navigation history
  history: [], // [{ id, line }]
  historyIdx: -1,

  // Workspace view: workbench | search | research | play | palettes | compare | classic | <plugin-id>
  wsView: "workbench",
  classicLoaded: false,
  pluginViews: new Map(), // id -> { id, label, title, url, loaded, btn, section, iframe }

  // Quick Open
  qoMatches: [],
  qoIdx: 0,

  // A/B Compare state
  cmpMode: "wipe",
  cmpWipePct: 50,
  cmpFlipB: false,
  cmpInputTarget: "both",
  cmpMounted: false,
  cmpRelease: null,
};

function esc(s) {
  return String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function isSafeRelativeUrl(url) {
  return (
    typeof url === "string" &&
    url.startsWith("/") &&
    !url.startsWith("//") &&
    !/[\u0000-\u0020\u007f-\u009f\s\\]/.test(url)
  );
}

function isSafePluginWorkspaceUrl(url) {
  return (
    isSafeRelativeUrl(url) &&
    url.startsWith(PLUGIN_URL_PREFIX) &&
    url.length > PLUGIN_URL_PREFIX.length &&
    url[PLUGIN_URL_PREFIX.length] !== "?" &&
    url[PLUGIN_URL_PREFIX.length] !== "#" &&
    !url.includes("..") &&
    !url.includes("//")
  );
}

function notify(message, kind = "ok") {
  $("sb-message").textContent = message;
  const el = document.createElement("div");
  el.className = `ide-toast ${kind}`;
  el.textContent = message;
  $("ide-toasts").appendChild(el);
  setTimeout(() => el.remove(), 3400);
}

async function apiGet(url) {
  const res = await fetch(url, { cache: "no-store" });
  const text = await res.text();
  let data;
  try { data = JSON.parse(text); } catch { data = { error: text }; }
  if (!res.ok) throw Object.assign(new Error(data.error || `HTTP ${res.status}`), { status: res.status });
  return data;
}

async function apiPost(url, body = {}) {
  return apiRequest("POST", url, body);
}

async function apiRequest(method, url, body = undefined) {
  const opts = { method };
  if (body !== undefined) {
    opts.headers = { "Content-Type": "application/json" };
    opts.body = JSON.stringify(body);
  }
  const res = await fetch(url, opts);
  const text = await res.text();
  let data;
  try { data = JSON.parse(text); } catch { data = { error: text }; }
  if (!res.ok) {
    const err = new Error(data.error || `HTTP ${res.status}`);
    err.status = res.status;
    err.payload = data;
    throw err;
  }
  return data;
}

function regionQuery(url, region = state.activeRegion) {
  if (!region || region === state.primaryRegion) return url;
  return `${url}${url.includes("?") ? "&" : "?"}region=${encodeURIComponent(region)}`;
}

function updateProjectStatusLabel() {
  const s = state.status || {};
  const projName = (s.project_dir || "").split(/[\\/]/).filter(Boolean).pop() || s.project_dir || "—";
  const suffix =
    state.activeRegion && state.activeRegion !== state.primaryRegion
      ? ` · [${state.activeRegion}]`
      : "";
  $("sb-project").textContent = `Project: ${projName}${suffix}`;
}

function renderRegionSelector() {
  const wrap = $("ide-region-wrap");
  const sel = $("ide-region-select");
  if (!wrap || !sel) return;
  const list = state.regions;
  const show = Array.isArray(list) && list.length > 1;
  wrap.classList.toggle("hidden", !show);
  if (typeof sel.replaceChildren === "function") sel.replaceChildren();
  for (const r of list) {
    if (!r || typeof r.id !== "string") continue;
    const opt = document.createElement("option");
    opt.value = r.id;
    opt.textContent = r.primary ? `${r.label || r.id} (${r.id}) ★` : `${r.label || r.id} (${r.id})`;
    sel.appendChild(opt);
  }
  sel.value = state.activeRegion;
}

async function switchActiveRegion(nextRegion) {
  const target = nextRegion || state.primaryRegion;
  if (target === state.activeRegion) return true;
  if (!canLeaveEditors()) {
    const sel = $("ide-region-select");
    if (sel) sel.value = state.activeRegion;
    return false;
  }
  closeSplit();
  state.researchDirty = false;
  state.activeRegion = target;
  state.openTabs = [];
  state.activeId = null;
  state.history = [];
  state.historyIdx = -1;
  updateHistoryButtons();
  renderRegionSelector();
  updateProjectStatusLabel();
  $("sb-resource").textContent = "";
  $("ide-res-bar").classList.add("hidden");
  const mount = resetResourceMount();
  const empty = document.createElement("div");
  empty.className = "ide-empty";
  const h2 = document.createElement("h2");
  h2.textContent = `Region: ${target}`;
  const p = document.createElement("p");
  p.textContent = "Select a resource from the Explorer or switch back to the primary region.";
  empty.appendChild(h2);
  empty.appendChild(p);
  mount.replaceChildren(empty);
  renderTabs();
  try {
    await loadResourceIndex();
  } catch (err) {
    state.resources = [];
    state.byId.clear();
    state.backlinks.clear();
    $("explorer-count").textContent = "0";
    renderKindFilterBar();
    const tree = $("explorer-tree");
    const msgWrap = document.createElement("div");
    msgWrap.className = "ide-empty";
    const mp = document.createElement("p");
    mp.textContent = err.message || `No resources available for region ${target}.`;
    msgWrap.appendChild(mp);
    tree.replaceChildren(msgWrap);
    notify(err.message, "warn");
  }
  if (state.wsView === "research" || state.wsView === "palettes") {
    switchWorkspaceView(state.wsView);
  }
  return true;
}

function isTabDirty(id) {
  const t = state.openTabs.find((x) => x.id === id);
  return Boolean(t?.dirty || (state.split?.id === id && state.split?.dirty));
}

function anyTabDirty() {
  return state.researchDirty || state.split?.dirty || state.openTabs.some((t) => t.dirty);
}

function setActiveDirty(dirty) {
  if (!state.activeId) return;
  const t = state.openTabs.find((x) => x.id === state.activeId);
  if (!t || t.dirty === Boolean(dirty)) return;
  t.dirty = Boolean(dirty);
  $("res-dirty").classList.toggle("hidden", !dirty);
  renderTabs();
}

function confirmDiscardIfDirty(id) {
  if (!isTabDirty(id)) return true;
  const res = state.byId.get(id);
  const name = res?.label || id;
  return window.confirm(`"${name}" has unsaved changes. Discard changes and continue?`);
}

// Store only stable resource identifiers and layout preferences, never draft content.
function defaultLayout() {
  return {
    explorer: { size: 248, right: false, hidden: window.innerWidth < 760 },
    inspector: { size: 240, right: true, hidden: window.innerWidth < 1050 },
    split: { size: 42, right: true },
  };
}

function persist() {
  if (!state.initialized) return;
  try {
    const split = state.split;
    window.localStorage.setItem(`sozo:layout:2:${state.projectKey}`, JSON.stringify({
      layout: state.layout, tabs: state.openTabs.map(t => t.id), active: state.activeId,
      split: split && { id: split.id, line: split.line },
    }));
  } catch { /* Private browsing and disabled storage still allow editing. */ }
}

function restore() {
  let saved;
  try { saved = JSON.parse(window.localStorage.getItem(`sozo:layout:2:${state.projectKey}`)); } catch {}
  for (const name of Object.keys(state.layout)) {
    const panel = saved?.layout?.[name];
    if (Number.isFinite(panel?.size)) {
      state.layout[name] = { size: panel.size, right: name === 'split' || !!panel.right, hidden: !!panel.hidden };
    }
    layoutPanel(name);
  }
  state.initialized = true;
  if (!Array.isArray(saved?.tabs) || state.activeId) return null;
  state.openTabs = [...new Set(saved.tabs)].filter(id => state.byId.has(id)).map(id => ({ id, dirty: false }));
  return saved;
}

function layoutPanel(name) {
  const panel = state.layout[name];
  const split = name === 'split';
  const el = $(`ide-${name}`);
  const sash = $(`resize-${name}`);
  const min = split ? 25 : 184;
  const max = split ? 75 : Math.max(min, Math.min(620, Math.floor((window.innerWidth || 1440) * 0.38)));
  panel.size = Math.round(Math.max(min, Math.min(max, panel.size)));
  el.style.setProperty('--size', panel.size + (split ? '%' : 'px'));
  sash.setAttribute('aria-valuemin', min);
  sash.setAttribute('aria-valuemax', max);
  sash.setAttribute('aria-valuenow', panel.size);
  sash.setAttribute('aria-valuetext', panel.size + (split ? '%' : ' pixels'));
  sash.setAttribute('aria-orientation', split && sash.clientHeight < sash.clientWidth ? 'horizontal' : 'vertical');
  const hidden = split ? !state.split : panel.hidden;
  for (const node of [el, sash]) node.classList.toggle('hidden', hidden);
  if (split) return;
  const side = panel.right ? 1 : -1;
  el.style.order = side * (name === 'explorer' ? 4 : 2);
  sash.style.order = Number(el.style.order) - side;
  $(`btn-toggle-${name}`).setAttribute('aria-pressed', !hidden);
  const dock = $(`dock-${name}`);
  dock.title = `Dock ${name} on the ${panel.right ? 'left' : 'right'}`;
  dock.setAttribute('aria-label', dock.title);
}

function togglePanel(name) {
  state.layout[name].hidden = !state.layout[name].hidden;
  layoutPanel(name);
  persist();
}

function bindPanel(name) {
  const sash = $(`resize-${name}`);
  const split = name === 'split';
  if (!split) {
    $(`dock-${name}`).addEventListener('click', () => {
      state.layout[name].right = !state.layout[name].right;
      layoutPanel(name);
      persist();
    });
    $(`btn-toggle-${name}`).addEventListener('click', () => togglePanel(name));
  } else if (window.ResizeObserver) {
    new ResizeObserver(() => layoutPanel(name)).observe(sash);
  }
  const horizontal = () => split && sash.clientHeight < sash.clientWidth;
  function resize(size) {
    state.layout[name].size = size;
    layoutPanel(name);
    persist();
  }
  let drag;
  const pos = e => horizontal() ? e.clientY : e.clientX;
  sash.addEventListener('pointerdown', e => {
    if (e.button !== 0) return;
    sash.setPointerCapture(e.pointerId);
    drag = { start: pos(e), size: state.layout[name].size };
  });
  sash.addEventListener('lostpointercapture', () => { drag = null; });
  sash.addEventListener('pointermove', e => {
    if (!drag || !sash.hasPointerCapture(e.pointerId)) return;
    const scale = split ? 100 / (horizontal() ? sash.parentNode.clientHeight : sash.parentNode.clientWidth) : 1;
    resize(drag.size + (pos(e) - drag.start) * scale * (state.layout[name].right ? -1 : 1));
  });
  sash.addEventListener('keydown', e => {
    const keys = horizontal() ? ['ArrowUp', 'ArrowDown'] : ['ArrowLeft', 'ArrowRight'];
    if (keys.includes(e.key)) {
      const sign = (e.key === keys[0]) === state.layout[name].right ? 1 : -1;
      resize(state.layout[name].size + sign * (split ? 5 : 16));
    } else if (e.key === 'Home' || e.key === 'End') resize(e.key === 'Home' ? 0 : 1000);
    else if (e.key === 'Enter') resize(defaultLayout()[name].size);
    else return;
    e.preventDefault();
  });
}

// ==================== WORKSPACE VIEWS ====================

function canLeaveResearch() {
  return !state.researchDirty || window.confirm('Discard unsaved Analysis changes?');
}

function switchWorkspaceView(view, researchId = null) {
  if (!canLeaveResearch()) return;
  state.researchDirty = false;
  if (state.researchCleanup) {
    state.researchCleanup();
    state.researchCleanup = null;
  }
  if (view !== "play" && state.playCleanup) {
    try { state.playCleanup(); } catch {}
    state.playCleanup = null;
  }
  if (view !== "compare" && state.cmpRelease) {
    try { state.cmpRelease(); } catch {}
  }
  const epoch = ++state.workspaceEpoch;
  const current = () => state.workspaceEpoch === epoch;
  // Keep completed editors (and unsaved edits) alive across workspace switches.
  if (view !== "workbench" && state.activeMount?.pending) {
    resetResourceMount();
  }
  state.wsView = view;
  document.querySelectorAll(".ide-view-btn").forEach((b) => {
    b.classList.toggle("active", b.dataset.wsView === view);
    b.setAttribute('aria-pressed', b.dataset.wsView === view);
  });
  document.querySelectorAll(".ide-ws-panel").forEach((p) => {
    p.classList.toggle("active", p.id === `ws-${view}`);
  });

  if (view === 'research' || view === 'search') {
    return mountTool(view, current, researchId);
  } else if (view === "play") {
    return mountWorkspacePlay(current);
  } else if (view === "palettes") {
    return mountGenericPaletteLab($("ws-palettes-mount"), null, current);
  } else if (view === "compare") {
    mountGenericAbCompare($("ws-compare-mount"));
  } else if (view === "classic" && !state.classicLoaded) {
    state.classicLoaded = true;
    $("classic-iframe").src = "/classic/";
  } else if (state.pluginViews.has(view)) {
    const spec = state.pluginViews.get(view);
    if (!spec.loaded) {
      const iframe = spec.iframe || $(`ws-${view}-iframe`);
      if (iframe) {
        spec.iframe = iframe;
        spec.loaded = true;
        iframe.src = spec.url;
      }
    }
  }
}

async function mountTool(view, current, researchId) {
  const search = view === 'search';
  if (search && state.searchMounted) {
    $('ws-search-mount').querySelector('input')?.focus();
    return;
  }
  const previous = $(`ws-${view}-mount`);
  const container = previous.cloneNode(false);
  previous.replaceWith(container);
  const ctx = makeComponentCtx(state.byId.get(state.activeId), state.activeDetail, state.activeMount?.line, current);
  try {
    if (search) {
      const { mountSearch } = await import('./search.js');
      if (!current()) return;
      // Keep results and replace history across resource visits.
      ctx.open = (id, line) => openResource(id, line);
      ctx.afterSearchEdit = afterSearchEdit;
      ctx.notify = notify;
      await mountSearch(container, ctx);
      state.searchMounted = true;
    } else {
      const { mountResearch } = await import('./research.js');
      if (!current()) return;
      ctx.researchId = researchId;
      ctx.setDirty = ctx.markDirty = dirty => { if (current()) state.researchDirty = !!dirty; };
      const cleanup = await mountResearch(container, ctx);
      if (current()) state.researchCleanup = cleanup;
      else cleanup?.();
    }
  } catch (err) {
    if (current()) container.textContent = `Unable to load ${search ? 'search' : 'analysis'}: ${err.message}`;
  }
}

function afterSearchEdit(ids) {
  const changed = new Set(ids);
  if (changed.has(state.activeId) && !isTabDirty(state.activeId) && !state.split?.dirty) {
    if (state.wsView === 'workbench') openResource(state.activeId, null, { skipHistory: true });
    else resetResourceMount();
  } else if (state.split && changed.has(state.split.id) && !state.split.dirty) {
    openSplit(state.split.id, state.split.line, true);
  }
}

async function mountWorkspacePlay(current) {
  if (state.playCleanup) {
    try { state.playCleanup(); } catch {}
    state.playCleanup = null;
  }
  const container = $("ws-play-mount");
  container.innerHTML = "";
  const ctx = makeComponentCtx(null, null, null, current);
  try {
    const cleanup = await mountPlay(container, ctx);
    if (!current()) cleanup?.();
    else state.playCleanup = cleanup;
  } catch (err) {
    if (!current()) return;
    container.innerHTML = `<div class="ide-empty"><h2>Play &amp; Tests Unavailable</h2><p>${esc(err.message)}</p></div>`;
  }
}

// ==================== RESOURCE INDEX & BACKLINKS ====================

function registerPluginWorkspaceViews(views) {
  if (!Array.isArray(views) || views.length === 0) return;
  const nav = typeof document.querySelector === "function" ? document.querySelector(".ide-views") : null;
  const main = typeof document.querySelector === "function" ? document.querySelector("main.ide-main") : null;
  const classicBtn = $("btn-ws-classic");
  const classicPanel = $("ws-classic");
  const seen = new Set();
  for (const raw of views) {
    if (!raw || typeof raw !== "object") continue;
    const id = typeof raw.id === "string" ? raw.id : "";
    const label = typeof raw.label === "string" ? raw.label.trim() : "";
    const url = typeof raw.url === "string" ? raw.url : "";
    const title = typeof raw.title === "string" && raw.title.trim() ? raw.title.trim() : label;
    if (
      !WORKSPACE_VIEW_ID_RE.test(id) ||
      BUILTIN_WORKSPACE_VIEWS.has(id) ||
      !label ||
      !isSafePluginWorkspaceUrl(url) ||
      seen.has(id)
    ) {
      continue;
    }
    seen.add(id);

    const existing = state.pluginViews.get(id);
    if (existing) {
      existing.label = label;
      existing.title = title;
      if (existing.btn) {
        existing.btn.textContent = label;
        existing.btn.title = title;
      }
      if (existing.iframe) {
        existing.iframe.title = title;
      }
      if (existing.url !== url) {
        existing.url = url;
        existing.loaded = false;
        if (state.wsView === id && existing.iframe) {
          existing.loaded = true;
          existing.iframe.src = url;
        }
      }
      continue;
    }

    const active = state.wsView === id;
    let btn = $(`btn-ws-${id}`);
    if (!btn) {
      btn = document.createElement("button");
      btn.type = "button";
      btn.className = "ide-view-btn";
      btn.id = `btn-ws-${id}`;
      (btn.dataset ||= {}).wsView = id;
      btn.setAttribute("aria-pressed", String(active));
      if (active) btn.classList.add("active");
      btn.addEventListener("click", () => switchWorkspaceView(id));
      if (nav) {
        if (classicBtn && classicBtn.parentNode === nav) nav.insertBefore(btn, classicBtn);
        else nav.appendChild(btn);
      }
    }
    btn.textContent = label;
    btn.title = title;

    let section = $(`ws-${id}`);
    let iframe = $(`ws-${id}-iframe`);
    if (!section) {
      section = document.createElement("section");
      section.id = `ws-${id}`;
      section.className = "ide-ws-panel";
      if (active) section.classList.add("active");
      if (!iframe) {
        iframe = document.createElement("iframe");
        iframe.id = `ws-${id}-iframe`;
        iframe.className = "ide-full-iframe";
      }
      section.appendChild(iframe);
      if (main) {
        if (classicPanel && classicPanel.parentNode === main) main.insertBefore(section, classicPanel);
        else main.appendChild(section);
      }
    }
    let loaded = false;
    if (iframe) {
      iframe.title = title;
      if (active) {
        loaded = true;
        iframe.src = url;
      }
    }
    state.pluginViews.set(id, { id, label, title, url, loaded, btn, section, iframe });
  }
}

function handlePluginMessage(event) {
  const expectedOrigin = window.location?.origin;
  if (!expectedOrigin || expectedOrigin === "null" || event?.origin !== expectedOrigin) return;
  const source = event.source;
  if (!source) return;
  const classicWin = $("classic-iframe")?.contentWindow;
  let trusted = classicWin != null && source === classicWin;
  if (!trusted) {
    for (const spec of state.pluginViews.values()) {
      const win = spec.iframe?.contentWindow ?? $(`ws-${spec.id}-iframe`)?.contentWindow;
      if (win != null && source === win) {
        trusted = true;
        break;
      }
    }
  }
  if (!trusted) return;
  const data = event.data;
  if (!data || typeof data !== "object") return;

  if (data.type === "sozo:open") {
    if (typeof data.id === "string" && state.byId.has(data.id)) {
      const line = Number.isInteger(data.line) && data.line > 0 ? data.line : null;
      switchWorkspaceView("workbench");
      if (state.wsView === "workbench") openResource(data.id, line);
    }
  } else if (data.type === "sozo:notify") {
    if (typeof data.message === "string") {
      const msg = data.message.slice(0, 200);
      if (msg) {
        const kind =
          data.kind === "error" || data.kind === "danger"
            ? "danger"
            : data.kind === "warn"
              ? "warn"
              : "ok";
        notify(msg, kind);
      }
    }
  } else if (data.type === "sozo:refresh") {
    const activeId = state.activeId;
    const activeMount = state.activeMount;
    loadResourceIndex()
      .then(() => {
        if (
          activeId &&
          state.activeId === activeId &&
          state.activeMount === activeMount &&
          !isTabDirty(activeId) &&
          !state.split?.dirty
        ) {
          if (state.wsView === "workbench" && state.byId.has(activeId)) {
            openResource(activeId, activeMount?.line ?? null, { skipHistory: true });
          } else if (state.wsView !== "workbench" && state.activeMount) {
            resetResourceMount();
          }
        }
      })
      .catch((err) => notify(err.message, "danger"));
  }
}

async function loadStatus() {
  const s = await apiGet("/api/status");
  state.status = s;
  state.projectKey = JSON.stringify([s.studio_plugin?.game_id, s.project_dir]);
  const sp = s.studio_plugin || {};
  $("ide-brand-title").textContent = sp.studio_title || "Sozo Studio";
  $("ide-brand-sub").textContent = sp.subtitle || sp.game_id || "IDE";
  document.title = `${sp.studio_title || "Sozo Studio"} — IDE`;
  if (sp.brand_accent) {
    document.documentElement.style.setProperty("--accent", sp.brand_accent);
    $("ide-brand-dot").style.background = sp.brand_accent;
  }
  registerPluginWorkspaceViews(sp.workspace_views);
  const prevRegionKey = JSON.stringify(state.regions.map((r) => [r?.id, r?.sylph_configured, r?.sylph_mode, r?.sylph_region]));
  state.primaryRegion = typeof s.primary_region === "string" && s.primary_region ? s.primary_region : "main";
  state.regions = Array.isArray(s.regions) ? s.regions : [];
  const nextRegionKey = JSON.stringify(state.regions.map((r) => [r?.id, r?.sylph_configured, r?.sylph_mode, r?.sylph_region]));
  if (prevRegionKey !== nextRegionKey && state.wsView !== "compare") {
    state.cmpMounted = false;
  }
  if (
    !state.activeRegion ||
    (state.regions.length > 0 && !state.regions.some((r) => r && r.id === state.activeRegion))
  ) {
    state.activeRegion = state.primaryRegion;
  } else if (state.regions.length === 0) {
    state.activeRegion = state.primaryRegion;
  }
  renderRegionSelector();
  updateProjectStatusLabel();
}

async function loadResourceIndex(current = () => true) {
  const data = await apiGet(regionQuery("/api/ide/resources"));
  if (!current()) return;
  state.resources = Array.isArray(data.resources) ? data.resources : [];
  state.byId.clear();
  state.backlinks.clear();
  for (const r of state.resources) {
    state.byId.set(r.id, r);
  }
  for (const r of state.resources) {
    for (const ref of r.refs || []) {
      if (!ref || !ref.id) continue;
      if (!state.backlinks.has(ref.id)) state.backlinks.set(ref.id, []);
      state.backlinks.get(ref.id).push({
        fromId: r.id,
        fromLabel: r.label || r.id,
        fromKind: r.kind || "",
        line: ref.line ?? null,
      });
    }
  }
  $("explorer-count").textContent = String(state.resources.length);
  renderKindFilterBar();
  renderExplorerTree();
  renderInspector();
}

function renderKindFilterBar() {
  const kinds = new Set(["all"]);
  for (const r of state.resources) {
    if (r.kind) kinds.add(r.kind);
  }
  $("explorer-kind-bar").innerHTML = Array.from(kinds)
    .map((k) => {
      const cls = state.selectedKind === k ? " active" : "";
      return `<button class="ide-kind-chip${cls}" data-kind="${esc(k)}">${esc(k)}</button>`;
    })
    .join("");
}

function buildFolderTree(items) {
  const root = { name: "", path: "", children: new Map(), items: [] };
  for (const r of items) {
    const parts = (r.folder || "Root").split("/").filter(Boolean);
    let node = root;
    let curPath = "";
    for (const part of parts) {
      curPath = curPath ? `${curPath}/${part}` : part;
      if (!node.children.has(part)) {
        node.children.set(part, { name: part, path: curPath, children: new Map(), items: [] });
      }
      node = node.children.get(part);
    }
    node.items.push(r);
  }
  return root;
}

function renderExplorerTree() {
  const q = ($("explorer-search").value || "").trim().toLowerCase();
  const filtered = state.resources.filter((r) => {
    if (state.selectedKind !== "all" && r.kind !== state.selectedKind) return false;
    if (!q) return true;
    return (
      (r.label || "").toLowerCase().includes(q) ||
      (r.folder || "").toLowerCase().includes(q) ||
      (r.kind || "").toLowerCase().includes(q) ||
      (r.id || "").toLowerCase().includes(q)
    );
  });

  const tree = buildFolderTree(filtered);
  const rows = [];
  const forceExpand = q.length > 0;

  function walk(node, depth) {
    const folders = Array.from(node.children.values()).sort((a, b) => a.name.localeCompare(b.name));
    for (const f of folders) {
      const collapsed = !forceExpand && state.collapsedFolders.has(f.path);
      rows.push({ type: "folder", path: f.path, name: f.name, depth, collapsed });
      if (!collapsed) walk(f, depth + 1);
    }
    const items = node.items.slice().sort((a, b) => (a.label || "").localeCompare(b.label || ""));
    for (const r of items) {
      rows.push({ type: "item", resource: r, depth });
    }
  }
  walk(tree, 0);
  state.treeRows = rows;
  if (state.focusedTreeIdx >= rows.length) state.focusedTreeIdx = rows.length - 1;

  if (rows.length === 0) {
    $("explorer-tree").innerHTML = `<div class="ide-empty"><p>No matching resources.</p></div>`;
    return;
  }

  $("explorer-tree").innerHTML = rows
    .map((row, idx) => {
      const pad = 8 + row.depth * 14;
      const focusCls = idx === state.focusedTreeIdx ? " focused" : "";
      if (row.type === "folder") {
        return `<div class="ide-tree-row ide-tree-folder${focusCls}" role="treeitem" aria-expanded="${!row.collapsed}"
          id="tree-row-${idx}" data-tree-idx="${idx}" style="padding-left:${pad}px">
          <span class="ide-tree-caret">${row.collapsed ? "▸" : "▾"}</span>
          <span>${esc(row.name)}</span>
        </div>`;
      }
      const r = row.resource;
      const selCls = r.id === state.activeId ? " selected" : "";
      return `<div class="ide-tree-row${selCls}${focusCls}" role="treeitem"
        id="tree-row-${idx}" data-tree-idx="${idx}" data-res-id="${esc(r.id)}" style="padding-left:${pad + 14}px">
        <span>${esc(r.label || r.id)}</span>
        <span class="ide-tree-kind">${esc(r.kind || "")}</span>
      </div>`;
    })
    .join("");
  if (state.focusedTreeIdx >= 0) {
    const id = `tree-row-${state.focusedTreeIdx}`;
    $('explorer-tree').setAttribute('aria-activedescendant', id);
    if (document.activeElement === $('explorer-tree')) $(id)?.scrollIntoView({block: 'nearest'});
  }
}

// ==================== OPENING RESOURCES, TABS & HISTORY ====================

function resetResourceMount() {
  const previous = state.activeMount;
  state.activeMount = null;
  state.activeDetail = null;
  try { previous?.cleanup?.(); } catch {}
  // Each async component owns a separate DOM node, never the next editor's.
  const container = $("ide-mount");
  const mount = container.cloneNode(false);
  container.replaceWith(mount);
  return mount;
}

function isMap() {
  return ['map', 'room'].includes(state.byId.get(state.activeId)?.kind?.toLowerCase());
}

function makeComponentCtx(resource, detail, line, current, split = null) {
  return {
    resource, detail, line: line ?? null,
    projectKey: state.projectKey,
    get resources() { return state.resources; },
    isDirty: isTabDirty,
    open: (id, targetLine = null) => current() && openResource(id, targetLine),
    openSplit: (id, targetLine = null) => current() && openSplit(id, targetLine),
    research: (id = null) => current() && switchWorkspaceView('research', id),
    notify: (...args) => current() && notify(...args),
    registerJump: jump => { if (split && current()) split.jump = jump; },
    syncMap: targetLine => {
      if (!split || !current()) return;
      split.line = targetLine;
      $('ide-mount').dispatchEvent(new CustomEvent('map-select', { detail: { script: split.id, line: targetLine } }));
    },
    refresh: async () => {
      if (!current()) return;
      const epoch = state.workspaceEpoch;
      const valid = () => current() && epoch === state.workspaceEpoch;
      try {
        await loadResourceIndex(valid);
        if (!valid() || !resource) return;
        if (split) await openSplit(resource.id, split.line, true);
        else if (state.wsView === 'workbench') await openResource(resource.id, null, { skipHistory: true });
      } catch (err) {
        if (valid()) notify(err.message, 'danger');
      }
    },
    get: apiGet,
    post: apiPost,
    put: (url, body = {}) => apiRequest("PUT", url, body),
    del: (url) => apiRequest("DELETE", url),
    get activeRegion() { return state.activeRegion; },
    get primaryRegion() { return state.primaryRegion; },
    get regions() { return state.regions; },
    regionQuery: (url) => regionQuery(url),
    setRegion: (id) => current() && switchActiveRegion(id),
    refreshStatus: () => loadStatus(),
    markDirty: dirty => {
      if (!current()) return;
      if (split) {
        split.dirty = !!dirty;
        $('split-dirty').classList.toggle('hidden', !dirty);
      } else setActiveDirty(dirty);
    },
  };
}

function closeSplit() {
  const previous = state.split;
  if (!previous) return;
  state.split = null;
  try { previous.cleanup?.(); } catch {}
  const mount = $('split-mount');
  mount.replaceWith(mount.cloneNode(false));
  layoutPanel('split');
  persist();
}

async function openSplit(id, line = null, reload = false) {
  if (!id || !isMap() || id === state.activeId) return;
  const previous = state.split;
  if (!reload && previous?.id === id && previous.jump) {
    if (line != null) previous.jump(line);
    else $('split-mount').querySelector('textarea')?.focus();
    return;
  }
  if (previous && !confirmDiscardIfDirty(previous.id)) return;
  closeSplit();
  const split = { id, line, dirty: false };
  state.splitGeneration++;
  state.split = split;
  const current = () => state.split === split;
  const resource = state.byId.get(id) || { id, label: id };
  const mount = $('split-mount');
  $('split-title').textContent = resource.label || id;
  $('split-dirty').classList.add('hidden');
  mount.textContent = 'Loading script…';
  layoutPanel('split');
  persist();
  try {
    const detail = await apiGet(regionQuery(`/api/ide/resource?id=${encodeURIComponent(id)}`));
    if (!current()) return;
    if (typeof detail.text !== 'string') throw new Error('Resource does not contain a script.');
    const ctx = makeComponentCtx(resource, detail, line, current, split);
    const cleanup = await mountEditor(mount, ctx);
    if (!current()) cleanup?.();
    else {
      split.cleanup = cleanup;
      if (line != null) ctx.syncMap(line);
    }
  } catch (err) {
    if (current()) mount.textContent = err.message;
  }
}

function canLeaveEditors() {
  return (!state.activeId || confirmDiscardIfDirty(state.activeId)) &&
    (!state.split || confirmDiscardIfDirty(state.split.id)) && canLeaveResearch();
}

async function openResource(id, line = null, opts = {}) {
  if (!id || (!opts.skipDirtyCheck && !canLeaveEditors())) return;
  state.researchDirty = false;
  closeSplit();
  if (isTabDirty(state.activeId)) setActiveDirty(false);
  // Claim the workbench synchronously, including for reloads of the same id.
  const mount = resetResourceMount();
  const owner = { pending: true, cleanup: null, line };
  state.activeMount = owner;
  const current = () => state.activeMount === owner;
  switchWorkspaceView("workbench");

  if (!state.openTabs.some((t) => t.id === id)) {
    state.openTabs.push({ id, dirty: false });
  }
  if (!opts.skipHistory) {
    const cur = state.history[state.historyIdx];
    if (!cur || cur.id !== id || cur.line !== line) {
      state.history = state.history.slice(0, state.historyIdx + 1);
      state.history.push({ id, line });
      state.historyIdx = state.history.length - 1;
    }
  }
  updateHistoryButtons();

  state.activeId = id;
  $("btn-split").classList.add("hidden");
  renderTabs();
  $('ide-tabs').querySelector('.active')?.scrollIntoView?.({inline: 'nearest', block: 'nearest'});
  renderExplorerTree();

  const resource = state.byId.get(id) || { id, kind: "data", label: id, folder: "", refs: [] };
  $("ide-res-bar").classList.remove("hidden");
  $("res-folder").textContent = resource.folder || "Root";
  $("res-label").textContent = resource.label || resource.id;
  $("res-kind").textContent = resource.kind || "data";
  $("res-dirty").classList.toggle("hidden", !isTabDirty(id));
  $("btn-res-help").classList.toggle("hidden", !resource.help);
  $("sb-resource").textContent = line ? `${id}:${line}` : id;

  renderInspector();
  mount.innerHTML = `<div class="ide-empty"><p>Loading ${esc(resource.label || id)}…</p></div>`;

  let detail;
  try {
    detail = await apiGet(regionQuery(`/api/ide/resource?id=${encodeURIComponent(id)}`));
  } catch (err) {
    if (!current()) return;
    owner.pending = false;
    mount.innerHTML = `<div class="ide-empty"><h2>Unable to load resource</h2><p>${esc(err.message)}</p></div>`;
    notify(err.message, "danger");
    return;
  }
  if (!current()) return;
  state.activeDetail = detail;
  $("btn-split").classList.toggle("hidden", !isMap());
  renderInspector();

  const ctx = makeComponentCtx(resource, detail, line, current);
  mount.innerHTML = "";

  try {
    const kind = (resource.kind || "").toLowerCase();
    let cleanup = null;

    if (kind === "palette") {
      await mountGenericPaletteLab(mount, resource, current);
    } else if (kind === "save" || kind === "test") {
      cleanup = await mountPlay(mount, ctx);
    } else if (
      ((kind === "map" || kind === "room") && (detail.grid || detail.editable)) ||
      (kind === "sprite" && detail.grid)
    ) {
      cleanup = await mountAssist(mount, ctx);
    } else if (
      kind === "lua" ||
      kind === "string" ||
      kind === "cutscene" ||
      kind === "opening" ||
      kind === "ending" ||
      detail.language === "lua" ||
      (detail.editable && typeof detail.text === "string")
    ) {
      cleanup = await mountEditor(mount, ctx);
    } else {
      renderFallbackView(mount, resource, detail);
    }
    if (typeof cleanup === "function") {
      if (current()) owner.cleanup = cleanup;
      else cleanup();
    }
  } catch (err) {
    if (current()) renderFallbackView(mount, resource, detail, err.message);
  } finally {
    owner.pending = false;
  }
}

function normalizeTableColumn(col, idx) {
  if (typeof col === "string") {
    return { key: col, label: col, numeric: false, align: "left", idx };
  }
  const obj = col && typeof col === "object" ? col : {};
  const key = obj.key != null ? String(obj.key) : String(idx);
  const label = obj.label != null ? String(obj.label) : (obj.key != null ? String(obj.key) : "");
  const numeric = Boolean(obj.numeric);
  const rawAlign = typeof obj.align === "string" ? obj.align.trim().toLowerCase() : "";
  const align = rawAlign === "left" || rawAlign === "right" || rawAlign === "center"
    ? rawAlign
    : (numeric ? "right" : "left");
  return { key, label, numeric, align, idx };
}

function parseTableNumber(value) {
  const s = value.trim();
  if (!s) return null;
  if (/^[+-]?0[xX][0-9a-fA-F]+$/.test(s)) {
    const neg = s[0] === "-";
    const hex = s[0] === "+" || s[0] === "-" ? s.slice(3) : s.slice(2);
    const n = parseInt(hex, 16);
    return Number.isFinite(n) ? (neg ? -n : n) : null;
  }
  if (/^[+-]?(?:\d+\.?\d*|\.\d+)$/.test(s)) {
    const n = Number(s);
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

function compareTableEntries(a, b, col, dir) {
  const av = a.cells[col.idx];
  const bv = b.cells[col.idx];
  const an = parseTableNumber(av);
  const bn = parseTableNumber(bv);
  let cmp = 0;
  if (an !== null && bn !== null) {
    cmp = an - bn;
  } else if (col.numeric && (an !== null || bn !== null)) {
    return an !== null ? -1 : 1;
  } else {
    cmp = av.localeCompare(bv, undefined, { numeric: true, sensitivity: "base" });
  }
  return cmp !== 0 ? cmp * dir : a.index - b.index;
}

function prepareTableView(table, resource) {
  const columns = table.columns.map(normalizeTableColumn);
  const entries = table.rows.map((row, index) => {
    const isArr = Array.isArray(row);
    const isObj = !isArr && row !== null && typeof row === "object";
    const cells = columns.map((col) => {
      const raw = isArr
        ? row[col.idx]
        : (isObj && Object.prototype.hasOwnProperty.call(row, col.key) ? row[col.key] : undefined);
      return raw == null ? "" : String(raw);
    });
    return { index, cells, lowerCells: cells.map((c) => c.toLowerCase()) };
  });
  const caption = table.caption != null ? String(table.caption) : "";
  const ariaLabel = caption || (resource && (resource.label || resource.id)) || "Data table";
  const colSpan = Math.max(1, columns.length);
  const total = entries.length;
  const rowNoun = total === 1 ? "row" : "rows";
  const formatCount = (shown, filtered) => (filtered ? `${shown} / ${total} ${rowNoun}` : `${total} ${rowNoun}`);
  const renderBody = (visible, filtered) => {
    if (!visible.length) {
      const msg = filtered ? "No matching rows." : "No rows.";
      return `<tr class="ide-table-empty-row"><td class="ide-table-empty" colspan="${colSpan}">${msg}</td></tr>`;
    }
    return visible
      .map((entry) => {
        const tds = columns
          .map((col, i) => `<td class="align-${col.align}${col.numeric ? " is-num" : ""}">${esc(entry.cells[i])}</td>`)
          .join("");
        return `<tr>${tds}</tr>`;
      })
      .join("");
  };
  const headCells = columns
    .map((col, i) =>
      `<th scope="col" class="align-${col.align}" data-col-idx="${i}" aria-sort="none"><button type="button" class="ide-table-sort" data-sort-col="${i}">${esc(col.label)}<span class="ide-table-sort-ind" aria-hidden="true"></span></button></th>`
    )
    .join("");
  const html =
    `<section class="ide-table-view">` +
    `<div class="ide-table-toolbar">` +
    (caption ? `<span class="ide-table-caption">${esc(caption)}</span>` : "") +
    `<input type="search" class="ide-input ide-table-filter" placeholder="Filter rows…" aria-label="Filter rows" autocomplete="off" spellcheck="false">` +
    `<span class="ide-table-count" aria-live="polite">${esc(formatCount(total, false))}</span>` +
    `</div>` +
    `<div class="ide-table-scroll">` +
    `<table class="ide-table" aria-label="${esc(ariaLabel)}">` +
    `<thead class="ide-table-head"><tr>${headCells}</tr></thead>` +
    `<tbody class="ide-table-body">${renderBody(entries, false)}</tbody>` +
    `</table>` +
    `</div>` +
    `</section>`;
  const bind = (root) => {
    if (!root) return;
    const filterInput = root.querySelector(".ide-table-filter");
    const countEl = root.querySelector(".ide-table-count");
    const thead = root.querySelector(".ide-table-head");
    const tbody = root.querySelector(".ide-table-body");
    let query = "";
    let sortCol = -1;
    let sortDir = 1;
    const update = () => {
      const filtered = query.length > 0;
      let visible = filtered
        ? entries.filter((entry) => entry.lowerCells.some((c) => c.includes(query)))
        : entries;
      if (sortCol >= 0 && sortCol < columns.length) {
        const col = columns[sortCol];
        visible = visible.slice().sort((a, b) => compareTableEntries(a, b, col, sortDir));
      }
      tbody.innerHTML = renderBody(visible, filtered);
      countEl.textContent = formatCount(visible.length, filtered);
    };
    filterInput.addEventListener("input", () => {
      query = (filterInput.value || "").trim().toLowerCase();
      update();
    });
    thead.addEventListener("click", (ev) => {
      const btn = ev.target?.closest?.("[data-sort-col]");
      if (!btn) return;
      const idx = Number(btn.dataset.sortCol);
      if (!Number.isInteger(idx) || idx < 0 || idx >= columns.length) return;
      if (sortCol === idx) sortDir = -sortDir;
      else { sortCol = idx; sortDir = 1; }
      for (let i = 0; i < columns.length; i++) {
        const th = thead.querySelector(`th[data-col-idx="${i}"]`);
        if (th) th.setAttribute("aria-sort", i === sortCol ? (sortDir === 1 ? "ascending" : "descending") : "none");
      }
      update();
    });
  };
  return { html, bind };
}

function prepareAudioView(audio, resource) {
  if (!audio || typeof audio !== "object" || !isSafeRelativeUrl(audio.src)) return null;
  const title = audio.title != null && String(audio.title) !== ""
    ? String(audio.title)
    : ((resource && (resource.label || resource.id)) || "");
  const kind = typeof audio.kind === "string" ? audio.kind.trim() : "";
  const loop = Boolean(audio.loop);
  const rawMime = typeof audio.mime === "string" ? audio.mime.trim() : "";
  const mime = rawMime && /^[\w.!#$&^+-]+\/[\w.!#$&^+-]+(?:\s*;[^\u0000-\u001f\u007f-\u009f"<>]*)?$/.test(rawMime)
    ? rawMime
    : "";
  const downloadUrl = isSafeRelativeUrl(audio.downloadUrl) ? audio.downloadUrl : null;
  const rawDownloadName = typeof audio.downloadName === "string" ? audio.downloadName.trim() : "";
  const downloadName = rawDownloadName && !/[/\\\u0000-\u001f\u007f-\u009f]/.test(rawDownloadName)
    ? rawDownloadName
    : "";
  const ariaLabel = title ? `Audio player: ${title}` : "Audio player";
  const html =
    `<section class="ide-audio-view" aria-label="${esc(ariaLabel)}">` +
    `<div class="ide-audio-head">` +
    `<div class="ide-audio-meta">` +
    (title ? `<span class="ide-audio-title">${esc(title)}</span>` : "") +
    (kind ? `<span class="ide-badge ide-audio-kind">${esc(kind)}</span>` : "") +
    `</div>` +
    `<div class="ide-audio-actions">` +
    `<label class="ide-audio-loop-label"><input type="checkbox" class="ide-audio-loop"${loop ? " checked" : ""}> Loop</label>` +
    (downloadUrl
      ? `<a class="ide-btn ide-audio-download" href="${esc(downloadUrl)}"${downloadName ? ` download="${esc(downloadName)}"` : " download"}>Download</a>`
      : "") +
    `</div>` +
    `</div>` +
    `<audio class="ide-audio-el" controls preload="metadata"${loop ? " loop" : ""}>` +
    `<source src="${esc(audio.src)}"${mime ? ` type="${esc(mime)}"` : ""}>` +
    `</audio>` +
    `</section>`;
  const bind = (root) => {
    if (!root) return;
    const audioEl = root.querySelector(".ide-audio-el");
    const loopInput = root.querySelector(".ide-audio-loop");
    if (!audioEl || !loopInput) return;
    audioEl.loop = loop;
    loopInput.checked = loop;
    loopInput.addEventListener("change", () => {
      audioEl.loop = Boolean(loopInput.checked);
    });
  };
  return { html, bind };
}

function prepareGalleryView(gallery, resource) {
  if (!Array.isArray(gallery) || gallery.length === 0) return null;
  const items = [];
  for (const raw of gallery) {
    if (!raw || typeof raw !== "object" || !isSafeRelativeUrl(raw.src)) continue;
    const label = raw.label != null && String(raw.label) !== "" ? String(raw.label) : "";
    const caption = raw.caption != null && String(raw.caption) !== "" ? String(raw.caption) : "";
    const id = typeof raw.id === "string" && raw.id.length > 0 ? raw.id : "";
    items.push({ src: raw.src, label, caption, id });
  }
  if (items.length === 0) return null;
  const ariaLabel = (resource && (resource.label || resource.id)) || "Image gallery";
  const cards = items
    .map((item, idx) => {
      const alt = item.label || item.caption || `Image ${idx + 1}`;
      const img = `<img class="ide-gallery-img" src="${esc(item.src)}" alt="${esc(alt)}" loading="lazy">`;
      const media = item.id
        ? `<button type="button" class="ide-gallery-btn" data-gallery-open="${esc(item.id)}" aria-label="${esc(`Open ${item.label || item.id}`)}">${img}</button>`
        : `<div class="ide-gallery-media">${img}</div>`;
      const meta = item.label || item.caption
        ? `<figcaption class="ide-gallery-meta">` +
          (item.label ? `<span class="ide-gallery-label">${esc(item.label)}</span>` : "") +
          (item.caption ? `<span class="ide-gallery-caption">${esc(item.caption)}</span>` : "") +
          `</figcaption>`
        : "";
      return `<figure class="ide-gallery-card">${media}${meta}</figure>`;
    })
    .join("");
  const html = `<section class="ide-gallery-view" aria-label="${esc(ariaLabel)}">${cards}</section>`;
  const bind = (root) => {
    if (!root) return;
    root.addEventListener("click", (ev) => {
      const btn = ev.target?.closest?.("[data-gallery-open]");
      const targetId = btn?.dataset?.galleryOpen;
      if (typeof targetId === "string" && targetId.length > 0) {
        openResource(targetId);
      }
    });
  };
  return { html, bind };
}

function renderFallbackView(container, resource, detail, errorMsg = null) {
  const parts = [];
  if (errorMsg) {
    parts.push(`<div class="ide-ins-text" style="border-color:var(--warn)">Fallback viewer (${esc(errorMsg)})</div>`);
  }
  const hasImage = Boolean(detail && (detail.imageUrl || detail.originalImageUrl));
  if (hasImage) {
    parts.push(`<div class="ide-img-compare">`);
    if (detail.originalImageUrl) {
      parts.push(`<figure class="ide-img-card"><figcaption>Original</figcaption><img src="${esc(detail.originalImageUrl)}" alt="Original"></figure>`);
    }
    if (detail.imageUrl) {
      parts.push(`<figure class="ide-img-card"><figcaption>${detail.originalImageUrl ? "Edited" : "Preview"}</figcaption><img src="${esc(detail.imageUrl)}" alt="Preview"></figure>`);
    }
    parts.push(`</div>`);
  }
  const audioView = detail ? prepareAudioView(detail.audio, resource) : null;
  const galleryView = detail ? prepareGalleryView(detail.gallery, resource) : null;
  const tableView = detail && detail.table && Array.isArray(detail.table.columns) && Array.isArray(detail.table.rows)
    ? prepareTableView(detail.table, resource)
    : null;
  if (audioView || galleryView || tableView) {
    if (audioView) parts.push(audioView.html);
    if (detail.details) {
      parts.push(`<div class="ide-ins-text">${esc(detail.details)}</div>`);
    }
    if (galleryView) parts.push(galleryView.html);
    if (tableView) parts.push(tableView.html);
  } else if (detail && typeof detail.text === "string") {
    parts.push(`<pre class="ide-code-view">${esc(detail.text)}</pre>`);
  } else if (detail && detail.details) {
    parts.push(`<div class="ide-ins-text">${esc(detail.details)}</div>`);
  } else if (!hasImage) {
    parts.push(`<div class="ide-empty"><p>No previewable content for ${esc(resource.label || resource.id)}.</p></div>`);
  }
  container.innerHTML = `<div class="ide-fallback-wrap${tableView ? " has-table" : ""}">${parts.join("")}</div>`;
  if (audioView) audioView.bind(container.querySelector(".ide-audio-view"));
  if (galleryView) galleryView.bind(container.querySelector(".ide-gallery-view"));
  if (tableView) tableView.bind(container.querySelector(".ide-table-view"));
}

function closeTab(id) {
  if (id === state.activeId && !canLeaveEditors()) return;
  const idx = state.openTabs.findIndex((t) => t.id === id);
  if (idx < 0) return;
  state.openTabs.splice(idx, 1);
  if (state.activeId === id) {
    const next = state.openTabs[Math.min(idx, state.openTabs.length - 1)];
    if (next) {
      openResource(next.id, null, { skipDirtyCheck: true });
    } else {
      closeSplit();
      state.activeId = null;
      const mount = resetResourceMount();
      $("sb-resource").textContent = "";
      $("ide-res-bar").classList.add("hidden");
      mount.innerHTML = `<div class="ide-empty"><h2>No open resources</h2><p>Select an item from the Explorer or press <kbd>Ctrl+K</kbd>.</p></div>`;
      renderTabs();
      renderExplorerTree();
      renderInspector();
    }
  } else {
    renderTabs();
  }
}

function renderTabs() {
  persist();
  $("ide-tabs").innerHTML = state.openTabs
    .map((t) => {
      const r = state.byId.get(t.id);
      const label = r?.label || t.id;
      const active = t.id === state.activeId ? " active" : "";
      const dirtyDot = t.dirty ? `<span class="ide-tab-dirty" title="Unsaved changes"></span>` : "";
      return `<div class="ide-tab${active}" role="tab" tabindex="${t.id === state.activeId ? 0 : -1}" aria-selected="${t.id === state.activeId}" data-tab-id="${esc(t.id)}">
        ${dirtyDot}<span>${esc(label)}</span>
        <button class="ide-tab-close" data-close-tab="${esc(t.id)}" aria-label="Close ${esc(label)}">×</button>
      </div>`;
    })
    .join("");
}

function updateHistoryButtons() {
  $("btn-hist-back").disabled = state.historyIdx <= 0;
  $("btn-hist-fwd").disabled = state.historyIdx < 0 || state.historyIdx >= state.history.length - 1;
}

function navigateHistory(delta) {
  const nextIdx = state.historyIdx + delta;
  if (nextIdx < 0 || nextIdx >= state.history.length) return;
  const target = state.history[nextIdx];
  if (!canLeaveEditors()) return;
  state.historyIdx = nextIdx;
  updateHistoryButtons();
  openResource(target.id, target.line, { skipHistory: true, skipDirtyCheck: true });
}

// ==================== INSPECTOR: DETAILS, OUTBOUND & INBOUND REFS ====================

function renderInspector() {
  const res = state.activeId ? state.byId.get(state.activeId) : null;
  const det = state.activeDetail;

  $("ins-details").textContent = det && det.details ? det.details : res ? `${res.folder || "Root"} · ${res.kind}` : "No resource open.";

  // Merge outbound refs from resource index and detail
  const outMap = new Map();
  for (const ref of (res?.refs || []).concat(det?.refs || [])) {
    if (!ref || !ref.id) continue;
    const key = `${ref.id}:${ref.line ?? ""}`;
    if (!outMap.has(key)) outMap.set(key, ref);
  }
  const outbound = Array.from(outMap.values());
  $("ins-out-count").textContent = String(outbound.length);
  $("ins-outbound").innerHTML = outbound.length
    ? outbound
        .map((r) => `<button class="ide-ref-item" data-jump-id="${esc(r.id)}" data-jump-line="${esc(r.line)}">
          <span>${esc(r.label || r.id)}</span>
          <span class="ide-ref-meta">${r.line ? `:${esc(r.line)}` : ""}</span>
        </button>`)
        .join("")
    : `<div class="ide-muted">None</div>`;

  // Inbound backlinks
  const inbound = state.activeId ? state.backlinks.get(state.activeId) || [] : [];
  $("ins-in-count").textContent = String(inbound.length);
  $("ins-inbound").innerHTML = inbound.length
    ? inbound
        .map((r) => `<button class="ide-ref-item" data-jump-id="${esc(r.fromId)}" data-jump-line="${esc(r.line)}">
          <span>${esc(r.fromLabel)}</span>
          <span class="ide-ref-meta">${esc(r.fromKind)}${r.line ? `:${esc(r.line)}` : ""}</span>
        </button>`)
        .join("")
    : `<div class="ide-muted">None</div>`;

  // Recent history
  const recent = state.history.slice(-8).reverse();
  $("ins-history").innerHTML = recent.length
    ? recent
        .map((h) => {
          const item = state.byId.get(h.id);
          return `<button class="ide-ref-item" data-jump-id="${esc(h.id)}" data-jump-line="${esc(h.line)}">
            <span>${esc(item ? item.label : h.id)}</span>
            <span class="ide-ref-meta">${h.line ? `:${esc(h.line)}` : ""}</span>
          </button>`;
        })
        .join("")
    : `<div class="ide-muted">Empty</div>`;
}

// ==================== GENERIC PALETTE LAB & A/B COMPARE ====================

function bgr555ToHex(v) {
  const c = v & 0x7fff;
  const r = Math.round(((c & 31) * 255) / 31);
  const g = Math.round((((c >> 5) & 31) * 255) / 31);
  const b = Math.round((((c >> 10) & 31) * 255) / 31);
  return "#" + [r, g, b].map((x) => x.toString(16).padStart(2, "0")).join("");
}

function hexToBgr555(h) {
  const n = parseInt(String(h || "#000000").replace("#", ""), 16) || 0;
  const r5 = Math.round((((n >> 16) & 255) * 31) / 255);
  const g5 = Math.round((((n >> 8) & 255) * 31) / 255);
  const b5 = Math.round(((n & 255) * 31) / 255);
  return (b5 << 10) | (g5 << 5) | r5;
}

async function mountGenericPaletteLab(container, resource, current) {
  container.replaceChildren();
  const isSecondaryRegion = Boolean(state.activeRegion && state.activeRegion !== state.primaryRegion);
  let list = [];
  try {
    const res = await apiGet(regionQuery("/api/palettes"));
    list = res.palettes || [];
  } catch (err) {
    if (!current()) return;
    container.innerHTML = `<div class="ide-empty"><h2>Palette Lab</h2><p>${esc(err.message)}</p></div>`;
    return;
  }
  if (!current()) return;
  if (list.length === 0) {
    container.innerHTML = `<div class="ide-empty"><h2>No BGR555 Palettes Found</h2><p>No <code>ir/kintsugi/palettes/pal_*.json</code> files detected in this workspace.</p></div>`;
    return;
  }
  const explicitId = typeof resource?.paletteId === "string" ? resource.paletteId : null;
  const preferredId = explicitId ?? (resource?.label || resource?.id.split(":").pop());
  const match = list.find((p) => p.id === preferredId);
  if (!match && explicitId !== null) {
    container.innerHTML = `<div class="ide-empty"><h2>Palette not found</h2><p>${esc(explicitId)}</p></div>`;
    return;
  }
  const initialId = (match || list[0]).id;
  container.innerHTML = `
    <div class="ide-toolbar">
      <select id="ide-pal-sel" class="ide-select">${list.map((p) => `<option value="${esc(p.id)}"${p.id === initialId ? " selected" : ""}>${esc((p.featured ? "★ " : "") + p.label)} (${esc(p.id)})</option>`).join("")}</select>
      <input id="ide-pal-picker" type="color" value="#4c9be8" title="Edit selected swatch">
      <input id="ide-pal-cg" class="ide-input ide-mono" style="width:74px" type="number" min="0" max="255" value="16" title="CGRAM start index">
      <button id="ide-pal-poke" class="ide-btn">Live Poke CGRAM</button>
      <button id="ide-pal-save" class="ide-btn ide-btn-primary">Save IR</button>
      <button id="ide-pal-reload" class="ide-btn">Pack &amp; Hot-Reload</button>
    </div>
    <div id="ide-pal-grid" class="ide-pal-grid"></div>`;

  // The workspace and resource tab can both host a lab. Never share edit state.
  let curPal = null, palRows, palSelRow, palSelCol;
  let selection = 0;
  const grid = container.querySelector("#ide-pal-grid");
  const setEnabled = (enabled) => {
    for (const control of ["picker", "cg", "poke", "save", "reload"]) {
      container.querySelector(`#ide-pal-${control}`).disabled = !enabled;
    }
  };
  const loadPal = async (pid) => {
    const request = ++selection;
    curPal = null;
    setEnabled(false);
    grid.textContent = "Loading…";
    try {
      const d = await apiGet(regionQuery(`/api/palettes/${encodeURIComponent(pid)}`));
      if (!current() || request !== selection) return;
      if (d.id !== pid) throw new Error("Unexpected palette id");
      palRows = d.rows.map((r) => r.map((c) => parseInt(String(c).replace(/^0x/i, ""), 16) & 0x7fff));
      palSelRow = 0;
      palSelCol = palRows[0].length > 1 ? 1 : 0;
      container.querySelector("#ide-pal-cg").value = String(d.default_cgram_start ?? 16);
      drawPal();
      curPal = d;
      setEnabled(true);
      if (isSecondaryRegion) {
        container.querySelector("#ide-pal-save").disabled = true;
        container.querySelector("#ide-pal-reload").disabled = true;
      }
    } catch (err) {
      if (current() && request === selection) grid.textContent = err.message;
    }
  };

  const drawPal = () => {
    const cg = Number(container.querySelector("#ide-pal-cg").value) || 0;
    grid.innerHTML = palRows
      .map((row, ri) => `<div class="ide-pal-row">
        <span class="ide-mono ide-muted" style="min-width:92px">R${ri} CG ${cg + ri * 16}</span>
        <div class="ide-pal-swatches">${row.map((v, ci) => `<div class="ide-pal-swatch${ri === palSelRow && ci === palSelCol ? " active" : ""}" data-r="${ri}" data-c="${ci}" style="background:${bgr555ToHex(v)}" title="0x${v.toString(16).padStart(4, "0")}"></div>`).join("")}</div>
      </div>`)
      .join("");
    const curVal = palRows[palSelRow]?.[palSelCol] ?? 0;
    container.querySelector("#ide-pal-picker").value = bgr555ToHex(curVal);
  };

  container.querySelector("#ide-pal-sel").addEventListener("change", (e) => loadPal(e.target.value));
  container.querySelector("#ide-pal-grid").addEventListener("click", (e) => {
    const sw = e.target.closest(".ide-pal-swatch");
    if (!sw) return;
    palSelRow = Number(sw.dataset.r);
    palSelCol = Number(sw.dataset.c);
    drawPal();
  });
  container.querySelector("#ide-pal-picker").addEventListener("input", (e) => {
    palRows[palSelRow][palSelCol] = hexToBgr555(e.target.value);
    drawPal();
  });
  const onAction = (name, action) => {
    container.querySelector(`#ide-pal-${name}`).addEventListener("click", async () => {
      if (!curPal || !current()) return;
      const request = selection;
      try {
        const message = await action(curPal);
        if (current() && request === selection) notify(message, "ok");
      } catch (err) {
        if (current() && request === selection) notify(err.message, "danger");
      }
    });
  };
  const rows = () => palRows.map((r) => r.map((v) => "0x" + v.toString(16).padStart(4, "0")));
  onAction("poke", async (palette) => {
    const res = await apiPost(`/api/palettes/${encodeURIComponent(palette.id)}/poke`, {
      cgram_start: Number(container.querySelector("#ide-pal-cg").value) || 0,
      rows: rows(),
    });
    return `Poked ${res.color_count} colors into CGRAM ${res.cgram_start}`;
  });
  onAction("save", async (palette) => {
    await apiPost(`/api/palettes/${encodeURIComponent(palette.id)}`, {
      sync_extra: Boolean(palette.sync_extra),
      rows: rows(),
    });
    return `Saved ${palette.id}.json`;
  });
  onAction("reload", async () => {
    const r = await apiPost("/api/pack-and-reload", {});
    return `Packed ${r.size_bytes} B (${r.checksum_hex})`;
  });

  await loadPal(initialId);
}

function mountGenericAbCompare(container) {
  if (state.cmpMounted) return;
  const s = state.status || {};
  const cmpCfg = buildCompareSources(s);
  const useMultiRegion = cmpCfg.hasMultiRegion;
  if (!s.sylph_enabled && !s.sylph_compare_enabled && cmpCfg.sources.length === 0) {
    container.innerHTML = `<div class="ide-empty"><h2>Live A/B Comparator</h2><p>Start with <code>--sylph-url</code> and <code>--sylph-compare-url</code> (or <code>--region-rom</code> for multi-region lockstep) to compare two live Sylph streams.</p></div>`;
    return;
  }
  state.cmpMounted = true;
  state.cmpInputTarget = "both";
  const findSource = (key) => cmpCfg.sources.find((x) => x.key === key) || null;
  const initialSrcA = useMultiRegion && cmpCfg.defaultA ? findSource(cmpCfg.defaultA) : null;
  const initialSrcB = useMultiRegion && cmpCfg.defaultB ? findSource(cmpCfg.defaultB) : null;
  const initialUrlA = initialSrcA
    ? initialSrcA.embedUrl(false)
    : (s.sylph_enabled ? "/embed/sylph-a/?view=play&embed=1" : "about:blank");
  const initialUrlB = initialSrcB
    ? initialSrcB.embedUrl(true)
    : (s.sylph_compare_enabled ? "/embed/sylph-b/?view=play&embed=1&muted=1" : "about:blank");
  const defaultTarget = s.sylph_enabled ? "a" : "b";
  container.innerHTML = `
    <div class="ide-toolbar">
      <button type="button" class="ide-btn" data-ab-mode="wipe">Split-Wipe</button>
      <button type="button" class="ide-btn" data-ab-mode="side">Side-by-Side</button>
      <button type="button" class="ide-btn" data-ab-mode="flip">Flip (Tab)</button>
      <input id="ide-ab-slider" type="range" min="0" max="100" value="50" aria-label="Split wipe position">
      <div class="ide-ab-seg" role="group" aria-label="Input target">
        <span class="ide-muted ide-ab-seg-label">Input</span>
        <button type="button" class="ide-btn active" data-ab-input="both" aria-pressed="true">Both</button>
        <button type="button" class="ide-btn" data-ab-input="a" aria-pressed="false">A only</button>
        <button type="button" class="ide-btn" data-ab-input="b" aria-pressed="false">B only</button>
      </div>
      <button type="button" id="ide-ab-sync" class="ide-btn">Sync A → B</button>
      <button type="button" id="ide-ab-sync-ba" class="ide-btn">Sync B → A</button>
      <button type="button" id="ide-ab-reload" class="ide-btn ide-btn-primary">Pack &amp; Hot-Reload B</button>
    </div>
    <div id="ide-ab-region-bar" class="ide-toolbar ide-ab-region-bar${useMultiRegion ? "" : " hidden"}">
      <span class="ide-muted ide-ab-rom-label">Regions</span>
      <select id="ide-ab-region-a" class="ide-select" aria-label="Compare region A"></select>
      <select id="ide-ab-region-b" class="ide-select" aria-label="Compare region B"></select>
      <select id="ide-ab-audio" class="ide-select" aria-label="Audio source">
        <option value="a">Audio: A</option>
        <option value="b">Audio: B</option>
        <option value="mute">Audio: Mute</option>
      </select>
      <label class="ide-ab-check"><input id="ide-ab-lockstep" type="checkbox"> Lockstep</label>
      <span id="ide-ab-lockstep-badge" class="ide-badge"></span>
      <input id="ide-ab-pair-slot" class="ide-input ide-ab-pair-input" type="text" placeholder="pair_slot" aria-label="Paired checkpoint slot">
      <button type="button" id="ide-ab-pair-save" class="ide-btn">Save Pair</button>
      <button type="button" id="ide-ab-pair-load" class="ide-btn">Load Pair</button>
      <button type="button" id="ide-ab-diff-btn" class="ide-btn">Diff Screen</button>
    </div>
    <div class="ide-toolbar ide-ab-rom-bar">
      <span class="ide-muted ide-ab-rom-label">ROM</span>
      <select id="ide-ab-rom-target" class="ide-select" aria-label="ROM swap target">
        ${s.sylph_enabled ? '<option value="a">Target A</option>' : ""}
        ${s.sylph_compare_enabled ? '<option value="b">Target B</option>' : ""}
      </select>
      <select id="ide-ab-rom-mode" class="ide-select" aria-label="ROM reload mode">
        <option value="keep_state">Keep state</option>
        <option value="load_state">Load state</option>
        <option value="cold_boot">Cold boot</option>
      </select>
      <select id="ide-ab-rom-slot" class="ide-select hidden" aria-label="Checkpoint slot"></select>
      <button type="button" id="ide-ab-rom-slots-refresh" class="ide-btn hidden" title="Refresh checkpoints" aria-label="Refresh checkpoints">↻</button>
      <label class="ide-ab-check"><input id="ide-ab-rom-mismatch" type="checkbox" checked> Allow ROM mismatch</label>
      <button type="button" id="ide-ab-rom-reload" class="ide-btn">Reload ROM</button>
      <button type="button" id="ide-ab-rom-swap" class="ide-btn">Swap ROM/Patch…</button>
      <input id="ide-ab-rom-file" type="file" accept=".sfc,.smc,.bps,.ips" hidden tabindex="-1" aria-hidden="true">
      <output id="ide-ab-rom-status" class="ide-ab-rom-status" aria-live="polite"></output>
    </div>
    <div class="ide-ab-stage" tabindex="0">
      <div id="ide-ab-vp" class="ide-ab-viewport mode-wipe">
        <div id="ide-ab-a" class="ide-ab-pane"><iframe id="ide-ab-fa" class="ide-ab-iframe" src="${esc(initialUrlA)}" title="Sylph A"></iframe></div>
        <div id="ide-ab-b" class="ide-ab-pane"><iframe id="ide-ab-fb" class="ide-ab-iframe" src="${esc(initialUrlB)}" title="Sylph B"></iframe></div>
        <div id="ide-ab-handle" class="ide-ab-handle"></div>
      </div>
    </div>`;

  const applyAb = () => {
    const vp = container.querySelector("#ide-ab-vp");
    vp.className = `ide-ab-viewport mode-${state.cmpMode}`;
    const pa = container.querySelector("#ide-ab-a");
    const pb = container.querySelector("#ide-ab-b");
    if (state.cmpMode === "wipe") {
      pa.style.display = ""; pb.style.display = "";
      pb.style.clipPath = `inset(0 0 0 ${state.cmpWipePct}%)`;
      container.querySelector("#ide-ab-handle").style.left = `${state.cmpWipePct}%`;
    } else if (state.cmpMode === "side") {
      pa.style.display = ""; pb.style.display = ""; pb.style.clipPath = "none";
    } else {
      pb.style.clipPath = "none";
      pa.style.display = state.cmpFlipB ? "none" : "";
      pb.style.display = state.cmpFlipB ? "" : "none";
    }
  };
  container.querySelectorAll("[data-ab-mode]").forEach((b) =>
    b.addEventListener("click", () => { state.cmpMode = b.dataset.abMode; applyAb(); })
  );
  container.querySelector("#ide-ab-slider").addEventListener("input", (e) => {
    state.cmpWipePct = Number(e.target.value);
    applyAb();
  });

  const stage = container.querySelector(".ide-ab-stage");
  const hasFrameA = s.sylph_enabled || Boolean(initialSrcA);
  const hasFrameB = s.sylph_compare_enabled || Boolean(initialSrcB);
  const frameA = hasFrameA ? container.querySelector("#ide-ab-fa") : null;
  const frameB = hasFrameB ? container.querySelector("#ide-ab-fb") : null;
  let serverLockstepSupported = false;
  let serverLockstepActive = false;
  let selKeyA = cmpCfg.defaultA;
  let selKeyB = cmpCfg.defaultB;
  let audioMode = "a";
  const areBothSharedRegions = () => {
    const sa = findSource(selKeyA);
    const sb = findSource(selKeyB);
    return (
      sa?.kind === "region" &&
      sb?.kind === "region" &&
      sa.sylphMode === "shared" &&
      sb.sylphMode === "shared"
    );
  };
  const syncAbFrame = (target) => {
    const f = target === "b" ? frameB : frameA;
    try {
      if (f?.contentWindow && typeof f.contentWindow.syncPlayControlFromServer === "function") {
        f.contentWindow.syncPlayControlFromServer();
      }
    } catch {}
  };

  const heldAbCodes = new Set();
  const broadcastAb = (msg) => {
    if (serverLockstepActive && areBothSharedRegions() && state.cmpInputTarget === "both") {
      if (frameA) postSylphMessage(frameA, msg);
      return;
    }
    if (frameA && (state.cmpInputTarget === "both" || state.cmpInputTarget === "a")) {
      postSylphMessage(frameA, msg);
    }
    if (frameB && (state.cmpInputTarget === "both" || state.cmpInputTarget === "b")) {
      postSylphMessage(frameB, msg);
    }
  };
  const releaseAb = () => {
    heldAbCodes.clear();
    if (frameA) postSylphMessage(frameA, { type: "sylph:release" });
    if (frameB) postSylphMessage(frameB, { type: "sylph:release" });
  };
  state.cmpRelease = releaseAb;

  const inputBtns = container.querySelectorAll("[data-ab-input]");
  const applyInputTarget = (next) => {
    if (next !== "both" && next !== "a" && next !== "b") return;
    releaseAb();
    state.cmpInputTarget = next;
    inputBtns.forEach((btn) => {
      const active = btn.dataset.abInput === next;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-pressed", String(active));
    });
  };
  inputBtns.forEach((btn) =>
    btn.addEventListener("click", () => {
      applyInputTarget(btn.dataset.abInput);
      btn.blur?.();
    })
  );

  // ROM Reload / Swap controls
  const romTargetEl = container.querySelector("#ide-ab-rom-target");
  const romModeEl = container.querySelector("#ide-ab-rom-mode");
  const romSlotEl = container.querySelector("#ide-ab-rom-slot");
  const romSlotRefreshBtn = container.querySelector("#ide-ab-rom-slots-refresh");
  const romMismatchEl = container.querySelector("#ide-ab-rom-mismatch");
  const romReloadBtn = container.querySelector("#ide-ab-rom-reload");
  const romSwapBtn = container.querySelector("#ide-ab-rom-swap");
  const romFileEl = container.querySelector("#ide-ab-rom-file");
  const romStatusEl = container.querySelector("#ide-ab-rom-status");
  if (!romTargetEl.value) romTargetEl.value = defaultTarget;
  if (!romModeEl.value) romModeEl.value = "keep_state";
  if (romMismatchEl.checked === undefined) romMismatchEl.checked = true;

  const getAbRomTarget = () => romTargetEl.value || defaultTarget;
  const getAbRomMode = () => romModeEl.value || "keep_state";
  const getAbAllowMismatch = () => romMismatchEl.checked !== false;

  const loadAbSlots = async (target = getAbRomTarget()) => {
    const prev = romSlotEl.value;
    try {
      const r = await apiPost(sylphToolEndpoint(target), {
        tool: "sylph_state",
        args: { op: "list" },
      });
      const list = Array.isArray(r?.result?.slots) ? r.result.slots : [];
      romSlotEl.replaceChildren();
      for (const x of list) {
        const opt = document.createElement("option");
        opt.value = x.slot;
        opt.textContent = `${x.slot} · frame ${x.frame}`;
        romSlotEl.append(opt);
      }
      if (list.some((x) => x.slot === prev)) romSlotEl.value = prev;
      else romSlotEl.value = list[0]?.slot || "";
    } catch (e) {
      romStatusEl.textContent = e.message;
    }
  };

  if (useMultiRegion) {
    const regAEl = container.querySelector("#ide-ab-region-a");
    const regBEl = container.querySelector("#ide-ab-region-b");
    const audioEl = container.querySelector("#ide-ab-audio");
    const lockEl = container.querySelector("#ide-ab-lockstep");
    const badgeEl = container.querySelector("#ide-ab-lockstep-badge");
    const pairSlotEl = container.querySelector("#ide-ab-pair-slot");
    const pairSaveBtn = container.querySelector("#ide-ab-pair-save");
    const pairLoadBtn = container.querySelector("#ide-ab-pair-load");
    const diffBtn = container.querySelector("#ide-ab-diff-btn");
    const fillSelect = (sel, selected) => {
      if (typeof sel.replaceChildren === "function") sel.replaceChildren();
      for (const src of cmpCfg.sources) {
        const opt = document.createElement("option");
        opt.value = src.key;
        opt.textContent = src.label;
        sel.appendChild(opt);
      }
      sel.value = selected;
    };
    fillSelect(regAEl, selKeyA);
    fillSelect(regBEl, selKeyB);
    audioEl.value = audioMode;
    badgeEl.textContent = "Checking…";

    const applyRegionFrames = () => {
      const sa = findSource(selKeyA);
      const sb = findSource(selKeyB);
      const fa = container.querySelector("#ide-ab-fa");
      const fb = container.querySelector("#ide-ab-fb");
      const muteA = audioMode !== "a";
      const muteB = audioMode !== "b";
      if (fa) fa.src = sa ? sa.embedUrl(muteA) : "about:blank";
      if (fb) fb.src = sb ? sb.embedUrl(muteB) : "about:blank";
    };
    regAEl.addEventListener("change", () => {
      selKeyA = regAEl.value;
      applyRegionFrames();
    });
    regBEl.addEventListener("change", () => {
      selKeyB = regBEl.value;
      applyRegionFrames();
    });
    audioEl.addEventListener("change", () => {
      audioMode = audioEl.value || "a";
      applyRegionFrames();
    });
    lockEl.addEventListener("change", async () => {
      const enabled = Boolean(lockEl.checked);
      const sa = findSource(selKeyA);
      const sb = findSource(selKeyB);
      if (serverLockstepSupported && areBothSharedRegions()) {
        try {
          const r = await apiPost("/api/sylph/lockstep", {
            enabled,
            members: [sa.sylphRegion, sb.sylphRegion],
            broadcast_input: enabled,
          });
          if (r?.supported === false) {
            serverLockstepSupported = false;
            serverLockstepActive = false;
          } else {
            serverLockstepActive = enabled;
            if (enabled) applyInputTarget("both");
            badgeEl.textContent = enabled ? "Server Lockstep" : "Off";
            romStatusEl.textContent = enabled ? "Server lockstep enabled" : "Lockstep disabled";
            return;
          }
        } catch (e) {
          serverLockstepActive = false;
          notify(e.message, "warn");
        }
      }
      serverLockstepActive = false;
      if (enabled) applyInputTarget("both");
      badgeEl.textContent = enabled ? "Mirror" : "Off";
      romStatusEl.textContent = enabled ? "Mirroring input to both frames" : "Lockstep disabled";
    });
    const runPair = async (op) => {
      try {
        const res = await saveOrLoadPair({
          post: apiPost,
          op,
          slot: pairSlotEl.value,
          sourceA: findSource(selKeyA),
          sourceB: findSource(selKeyB),
          serverSupported:
            serverLockstepSupported && Boolean(s.safe_sylph_tools?.includes("sylph_lockstep")),
        });
        if (op === "load") {
          syncAbFrame("a");
          syncAbFrame("b");
        }
        const msg = `${op === "save" ? "Saved" : "Loaded"} pair "${res.slot}" (${res.mode})`;
        romStatusEl.textContent = msg;
        notify(msg, "ok");
      } catch (e) {
        romStatusEl.textContent = e.message;
        notify(e.message, "danger");
      }
    };
    pairSaveBtn.addEventListener("click", () => runPair("save"));
    pairLoadBtn.addEventListener("click", () => runPair("load"));
    diffBtn.addEventListener("click", async () => {
      try {
        if (!s.safe_sylph_tools?.includes("sylph_lockstep")) {
          throw new Error("sylph_lockstep tool is not enabled");
        }
        const r = await apiPost("/api/sylph/tool", {
          tool: "sylph_lockstep",
          args: { op: "diff", mode: "screen" },
        });
        const text = formatLockstepDiff(r);
        badgeEl.textContent = text;
        romStatusEl.textContent = text;
      } catch (e) {
        romStatusEl.textContent = e.message;
        notify(e.message, "danger");
      }
    });
    apiGet("/api/sylph/lockstep")
      .then((ls) => {
        serverLockstepSupported = Boolean(ls && ls.supported !== false && ls.ok !== false);
        if (serverLockstepSupported && ls.enabled) {
          serverLockstepActive = true;
          lockEl.checked = true;
          badgeEl.textContent = "Server Lockstep";
        } else {
          badgeEl.textContent = serverLockstepSupported ? "Ready" : "Mirror";
        }
      })
      .catch(() => {
        serverLockstepSupported = false;
        badgeEl.textContent = "Mirror";
      });
  }

  const syncAbSlotUi = () => {
    const needSlot = getAbRomMode() === "load_state";
    romSlotEl.classList.toggle("hidden", !needSlot);
    romSlotRefreshBtn.classList.toggle("hidden", !needSlot);
    if (needSlot) {
      loadAbSlots(getAbRomTarget());
    }
  };
  romModeEl.addEventListener("change", syncAbSlotUi);
  romTargetEl.addEventListener("change", () => {
    if (getAbRomMode() === "load_state") loadAbSlots(getAbRomTarget());
  });
  romSlotRefreshBtn.addEventListener("click", () => loadAbSlots(getAbRomTarget()));

  const resolveAbSlot = (mode) => {
    if (mode !== "load_state") return "";
    const slot = String(romSlotEl.value || "").trim();
    if (!slot) throw new Error("Select a checkpoint slot for Load state");
    return slot;
  };

  romReloadBtn.addEventListener("click", async () => {
    const target = getAbRomTarget();
    const mode = getAbRomMode();
    try {
      const slot = resolveAbSlot(mode);
      const payload = {
        source: "current",
        mode,
        allow_rom_mismatch: getAbAllowMismatch(),
      };
      if (mode === "load_state") payload.slot = slot;
      romStatusEl.textContent = `Reloading ${target.toUpperCase()}…`;
      const r = await apiPost(romSwapEndpoint(target), payload);
      if (r?.ok === false) throw new Error(r.error || "ROM reload failed");
      syncAbFrame(target);
      if (mode === "load_state") await loadAbSlots(target);
      const status = formatRomSwapStatus(r, mode);
      romStatusEl.textContent = status;
      notify(status, "ok");
    } catch (e) {
      romStatusEl.textContent = e.message;
      notify(e.message, "danger");
    }
  });

  romSwapBtn.addEventListener("click", () => {
    const mode = getAbRomMode();
    try {
      resolveAbSlot(mode);
    } catch (e) {
      romStatusEl.textContent = e.message;
      notify(e.message, "danger");
      return;
    }
    romFileEl.click?.();
  });

  romFileEl.addEventListener("change", async () => {
    const file = romFileEl.files?.[0];
    romFileEl.value = "";
    if (!file) return;
    const target = getAbRomTarget();
    const mode = getAbRomMode();
    try {
      const slot = resolveAbSlot(mode);
      romStatusEl.textContent = `Swapping ${target.toUpperCase()} (${file.name})…`;
      const r = await postRomBinarySwap(target, file, {
        mode,
        slot,
        allowRomMismatch: getAbAllowMismatch(),
      });
      syncAbFrame(target);
      if (mode === "load_state") await loadAbSlots(target);
      const status = formatRomSwapStatus(r, mode);
      romStatusEl.textContent = status;
      notify(status, "ok");
    } catch (e) {
      romStatusEl.textContent = e.message;
      notify(e.message, "danger");
    } finally {
      romFileEl.value = "";
    }
  });

  const runAbSync = (from, to) =>
    postSylphSyncState(apiPost, from, to, {
      allowRomMismatch: getAbAllowMismatch(),
      alignPause: true,
    })
      .then((r) => {
        syncAbFrame("a");
        syncAbFrame("b");
        const status = formatSyncStateStatus(r, from, to);
        romStatusEl.textContent = status;
        notify(status, "ok");
      })
      .catch((e) => notify(e.message, "danger"));
  container.querySelector("#ide-ab-sync").addEventListener("click", () => runAbSync("a", "b"));
  container.querySelector("#ide-ab-sync-ba").addEventListener("click", () => runAbSync("b", "a"));
  container.querySelector("#ide-ab-reload").addEventListener("click", async () => {
    const mode = getAbRomMode();
    try {
      const slot = resolveAbSlot(mode);
      const payload = {
        target: "b",
        mode,
        allow_rom_mismatch: getAbAllowMismatch(),
      };
      if (mode === "load_state") payload.slot = slot;
      const r = await apiPost("/api/pack-and-reload", payload);
      if (!r.reloaded || r.reload_error) throw new Error(r.reload_error || "Reload not confirmed");
      syncAbFrame("b");
      const status = r.rom_name || r.frame != null ? formatRomSwapStatus(r, mode) : "Packed & hot-reloaded B";
      romStatusEl.textContent = status;
      notify(status, "ok");
    } catch (e) {
      romStatusEl.textContent = e.message;
      notify(e.message, "danger");
    }
  });

  if (stage && typeof stage.addEventListener === "function") {
    stage.addEventListener("keydown", (ev) => {
      if (!ev || ev.defaultPrevented || ev.ctrlKey || ev.metaKey || ev.altKey) return;
      const code = ev.code;
      if (code === "Tab" && state.cmpMode === "flip") {
        ev.preventDefault?.();
        if (!ev.repeat) {
          state.cmpFlipB = !state.cmpFlipB;
          applyAb();
        }
        return;
      }
      if (!PLAY_FORWARDED_CODES.has(code)) return;
      ev.preventDefault?.();
      heldAbCodes.add(code);
      broadcastAb(buildSylphKeyMessage(code, true, ev.repeat));
    });
    stage.addEventListener("keyup", (ev) => {
      if (!ev) return;
      const code = ev.code;
      if (code === "Tab" && state.cmpMode === "flip") {
        ev.preventDefault?.();
        if (heldAbCodes.delete("Tab")) {
          broadcastAb(buildSylphKeyMessage("Tab", false));
        }
        return;
      }
      if (!PLAY_FORWARDED_CODES.has(code)) return;
      const wasHeld = heldAbCodes.delete(code);
      if (!wasHeld && (ev.defaultPrevented || ev.ctrlKey || ev.metaKey || ev.altKey)) return;
      ev.preventDefault?.();
      broadcastAb(buildSylphKeyMessage(code, false, ev.repeat));
    });
    stage.addEventListener("blur", () => {
      releaseAb();
    });
  }
  applyAb();
}

// ==================== QUICK OPEN & HELP POPOVER ====================

function commands() {
  const entries = [
    ['Quick open', () => openQuickOpen(), 'Ctrl+P'],
    ['Search and replace in project', () => switchWorkspaceView('search'), 'Ctrl+Shift+F'],
    ['Analysis', () => switchWorkspaceView('research')],
    ['Workbench', () => $('btn-ws-workbench').click()],
    ['Play & Tests', () => switchWorkspaceView('play')],
    ['Palette Lab', () => switchWorkspaceView('palettes')],
    ['A/B Compare', () => switchWorkspaceView('compare')],
    ['Toggle Explorer', () => togglePanel('explorer'), 'Ctrl+B'],
    ['Toggle Inspector', () => togglePanel('inspector')],
    ['Dock Explorer opposite', () => $('dock-explorer').click()],
    ['Dock Inspector opposite', () => $('dock-inspector').click()],
    ['Reset layout', () => {
      state.layout = defaultLayout();
      Object.keys(state.layout).forEach(layoutPanel);
      persist();
    }],
    ['Keyboard shortcuts', () => $('btn-help-popover').click()],
  ];
  if (state.wsView === 'workbench' && state.activeId) {
    entries.push(['Go to definition', () => navigateRef(false), 'F12'],
      ['Find references', () => navigateRef(true), 'Shift+F12']);
    if (isMap() && state.activeDetail) entries.push(['Split script beside map', chooseScript]);
    if (state.split) entries.push(['Close script split', () => $('close-split').click()]);
    for (const name of ['History', 'Undo', 'Redo']) {
      const button = $(`ed-${name.toLowerCase()}`);
      if (button) entries.push([`Editor: ${name}`, () => button.click()]);
    }
  }
  return entries.map(([label, run, kind]) => ({ label, run, kind: kind || 'Command' }));
}

function chooseScript() {
  const scripts = state.resources.filter(r => /^(lua|script|cutscene|opening|ending)$/i.test(r.kind));
  const linked = (state.activeDetail?.grid?.objects || []).filter(o => o.script);
  const items = linked.map(o => ({ id: o.script, label: o.label || o.id, folder: o.script,
    kind: o.line ? `Line ${o.line}` : 'Linked', run: () => openSplit(o.script, o.line) }));
  openQuickOpen('Split script', items.concat(scripts.map(r => ({ ...r, run: () => openSplit(r.id) }))));
}

function navigateRef(inbound, target) {
  const button = $(inbound ? 'ed-references' : 'ed-definition');
  if (button && !target) return button.click();
  const focused = target === $('explorer-tree') && state.treeRows[state.focusedTreeIdx]?.resource;
  const id = focused?.id || target?.closest?.('[data-res-id]')?.dataset.resId || state.activeId;
  const refs = inbound ? (state.backlinks.get(id) || []).map(r => ({ id: r.fromId, line: r.line }))
    : [...(state.byId.get(id)?.refs || []), ...(id === state.activeId ? state.activeDetail?.refs || [] : [])];
  const unique = new Map();
  for (const ref of refs) {
    if (!ref?.id) continue;
    const r = state.byId.get(ref.id);
    unique.set(JSON.stringify([ref.id, ref.line]), { id: ref.id, label: ref.label || r?.label || ref.id,
      folder: r?.folder, kind: ref.line ? `Line ${ref.line}` : r?.kind, run: () => openResource(ref.id, ref.line) });
  }
  if (unique.size === 1 && !inbound) return unique.values().next().value.run();
  openQuickOpen(inbound ? 'Find references' : 'Go to definition', [...unique.values()]);
}

function openQuickOpen(title = 'Quick open', items = state.resources) {
  state.qoItems = items;
  state.returnFocus = document.activeElement;
  $('quick-open-modal').setAttribute('aria-label', title);
  $('quick-open-modal').classList.remove('hidden');
  $('qo-input').setAttribute('aria-label', title);
  $('qo-input').placeholder = `${title}…`;
  $('qo-input').value = '';
  renderQuickOpenResults();
  $('qo-input').focus();
}

function closeQuickOpen() {
  $('quick-open-modal').classList.add('hidden');
  state.qoItems = null;
  state.returnFocus?.focus();
  state.returnFocus = null;
}

function selectQuickOpen(index) {
  const target = state.qoMatches[index];
  if (!target) return;
  closeQuickOpen();
  if (typeof target.run === 'function') target.run();
  else openResource(target.id);
}

function renderQuickOpenResults() {
  const q = $('qo-input').value.trim().toLowerCase();
  state.qoMatches = [];
  for (const item of state.qoItems) {
    if (!q || [item.label, item.id, item.folder, item.kind, ...(item.symbols || [])]
      .some(value => value?.toLowerCase().includes(q))) state.qoMatches.push(item);
    if (state.qoMatches.length === 50) break;
  }
  state.qoIdx = 0;
  $('qo-input').setAttribute('aria-activedescendant', state.qoMatches.length ? 'qo-0' : '');
  $('qo-results').innerHTML = state.qoMatches
    .map((r, i) => `<div class="ide-qo-item${i === 0 ? ' active' : ''}" role="option" aria-selected="${!i}" id="qo-${i}" data-qo-idx="${i}">
      <span>${esc(r.label || r.id)} <span class="ide-muted">${esc(r.folder || '')}</span></span>
      <span class="ide-badge">${esc(r.kind || '')}</span>
    </div>`).join('') || '<div class="ide-empty">No matches</div>';
}

function showHelpPopover(title, body) {
  $("help-popover-title").textContent = title;
  $("help-popover-body").textContent = body;
  $("help-popover").classList.remove("hidden");
}

// ==================== EVENTS & KEYBOARD NAVIGATION ====================

function bindEvents() {
  document.querySelectorAll(".ide-view-btn").forEach((b) =>
    b.addEventListener("click", () => {
      const view = b.dataset.wsView;
      if (view === "workbench" && state.activeId && !state.activeMount) {
        // A pending load was cancelled when leaving the workbench.
        openResource(state.activeId, state.history[state.historyIdx]?.line, { skipHistory: true });
      } else {
        switchWorkspaceView(view);
      }
    })
  );
  $("btn-hist-back").addEventListener("click", () => navigateHistory(-1));
  $("btn-hist-fwd").addEventListener("click", () => navigateHistory(1));
  $("ide-region-select")?.addEventListener("change", (ev) => {
    switchActiveRegion(ev.target.value);
  });
  $('btn-quick-open').addEventListener('click', () => openQuickOpen());
  $('btn-commands').addEventListener('click', () => openQuickOpen('Commands', commands()));
  $('btn-split').addEventListener('click', chooseScript);
  $('btn-research').addEventListener('click', () => {
    const first = state.byId.get(state.activeId)?.research?.[0];
    switchWorkspaceView('research', first?.id || state.activeId);
  });
  $('close-split').addEventListener('click', () => {
    if (state.split && confirmDiscardIfDirty(state.split.id)) {
      closeSplit();
      $('btn-split').focus();
    }
  });
  Object.keys(state.layout).forEach(bindPanel);
  window.addEventListener('resize', () => Object.keys(state.layout).forEach(layoutPanel));
  $("btn-refresh-index").addEventListener("click", () => loadResourceIndex().then(() => notify("Resource index refreshed", "ok")));
  $("btn-help-popover").addEventListener("click", () =>
    showHelpPopover(
      "Keyboard Shortcuts",
      "Ctrl+P / Ctrl+K : Quick open\nCtrl+Shift+P : Commands\nCtrl+Shift+F : Project search\nF12 / Shift+F12 : Definition / references\nResize panels: focus a divider and use arrows, Home, End or Enter to reset.\nAlt+Left / Alt+Right : History Back / Forward\nCtrl+B : Toggle Explorer\nExplorer Arrows + Enter : Navigate & open folders/items\nPlay Mode — Space : Play / Pause\nPlay Mode — Hold Tab : 2× Fast-Forward\nPlay Mode — Backspace : Rewind\nPlay Mode — ESDF / Arrows + IJKL / A / ; / V / N : SNES Pad\nTab (in A/B Compare) : Flip A / B (or Hold Tab 2× Fast-Forward in Split/Side)"
    )
  );
  $("btn-res-help").addEventListener("click", () => {
    const r = state.activeId ? state.byId.get(state.activeId) : null;
    if (r && r.help) showHelpPopover(`Help · ${r.label}`, r.help);
  });
  $("btn-close-popover").addEventListener("click", () => $("help-popover").classList.add("hidden"));
  $("btn-res-reload").addEventListener("click", () => {
    if (state.activeId && canLeaveEditors()) {
      openResource(state.activeId, null, { skipHistory: true, skipDirtyCheck: true });
    }
  });

  $("explorer-search").addEventListener("input", renderExplorerTree);
  $("explorer-kind-bar").addEventListener("click", (ev) => {
    const chip = ev.target.closest("[data-kind]");
    if (!chip) return;
    state.selectedKind = chip.dataset.kind;
    renderKindFilterBar();
    renderExplorerTree();
  });

  $("explorer-tree").addEventListener("click", (ev) => {
    const rowEl = ev.target.closest("[data-tree-idx]");
    if (!rowEl) return;
    const idx = Number(rowEl.dataset.treeIdx);
    state.focusedTreeIdx = idx;
    const row = state.treeRows[idx];
    if (!row) return;
    if (row.type === "folder") {
      if (state.collapsedFolders.has(row.path)) state.collapsedFolders.delete(row.path);
      else state.collapsedFolders.add(row.path);
      renderExplorerTree();
    } else {
      openResource(row.resource.id);
    }
  });

  $("explorer-tree").addEventListener("keydown", (ev) => {
    if (state.treeRows.length === 0) return;
    if (ev.key === "ArrowDown") {
      ev.preventDefault();
      state.focusedTreeIdx = Math.min(state.treeRows.length - 1, state.focusedTreeIdx + 1);
      renderExplorerTree();
    } else if (ev.key === "ArrowUp") {
      ev.preventDefault();
      state.focusedTreeIdx = Math.max(0, state.focusedTreeIdx - 1);
      renderExplorerTree();
    } else if (ev.key === "ArrowRight" || ev.key === "ArrowLeft") {
      const row = state.treeRows[state.focusedTreeIdx];
      if (row && row.type === "folder") {
        ev.preventDefault();
        if (ev.key === "ArrowRight") state.collapsedFolders.delete(row.path);
        else state.collapsedFolders.add(row.path);
        renderExplorerTree();
      }
    } else if (ev.key === "Enter") {
      const row = state.treeRows[state.focusedTreeIdx];
      if (!row) return;
      ev.preventDefault();
      if (row.type === "folder") {
        if (state.collapsedFolders.has(row.path)) state.collapsedFolders.delete(row.path);
        else state.collapsedFolders.add(row.path);
        renderExplorerTree();
      } else {
        openResource(row.resource.id);
      }
    }
  });

  $('ide-tabs').addEventListener('keydown', ev => {
    const tab = ev.target.closest('[data-tab-id]');
    if (!tab || ev.target !== tab) return;
    const index = state.openTabs.findIndex(t => t.id === tab.dataset.tabId);
    const end = state.openTabs.length - 1;
    const positions = { ArrowLeft: index ? index - 1 : end, ArrowRight: index === end ? 0 : index + 1,
      Home: 0, End: end, Enter: index, ' ': index };
    if (ev.key === 'Delete') closeTab(tab.dataset.tabId);
    else if (Number.isInteger(positions[ev.key])) openResource(state.openTabs[positions[ev.key]].id);
    else return;
    ev.preventDefault();
    $('ide-tabs').querySelector('.active')?.focus();
  });
  $("ide-tabs").addEventListener("click", (ev) => {
    const closeBtn = ev.target.closest("[data-close-tab]");
    if (closeBtn) {
      ev.stopPropagation();
      closeTab(closeBtn.dataset.closeTab);
      return;
    }
    const tab = ev.target.closest("[data-tab-id]");
    if (tab) openResource(tab.dataset.tabId);
  });

  $("inspector-body").addEventListener("click", (ev) => {
    const btn = ev.target.closest("[data-jump-id]");
    if (!btn) return;
    const line = btn.dataset.jumpLine ? Number(btn.dataset.jumpLine) : null;
    openResource(btn.dataset.jumpId, Number.isFinite(line) ? line : null);
  });

  // Quick Open events
  document.querySelectorAll("[data-close-qo]").forEach((el) => el.addEventListener("click", closeQuickOpen));
  $("qo-input").addEventListener("input", renderQuickOpenResults);
  $("qo-input").addEventListener("keydown", (ev) => {
    if (ev.key === "Escape") { closeQuickOpen(); return; }
    if (ev.key === "ArrowDown") {
      ev.preventDefault();
      state.qoIdx = Math.min(state.qoMatches.length - 1, state.qoIdx + 1);
    } else if (ev.key === "ArrowUp") {
      ev.preventDefault();
      state.qoIdx = Math.max(0, state.qoIdx - 1);
    } else if (ev.key === "Enter") {
      ev.preventDefault();
      selectQuickOpen(state.qoIdx);
      return;
    } else if (ev.key === 'Tab') ev.preventDefault();
    else return;
    $('qo-results').querySelectorAll('.ide-qo-item').forEach((el, i) => {
      const selected = i === state.qoIdx;
      el.classList.toggle('active', selected);
      el.setAttribute('aria-selected', selected);
      if (selected) {
        $('qo-input').setAttribute('aria-activedescendant', el.id);
        el.scrollIntoView({block: 'nearest'});
      }
    });
  });
  $('qo-results').addEventListener('click', ev => {
    const item = ev.target.closest('[data-qo-idx]');
    if (item) selectQuickOpen(Number(item.dataset.qoIdx));
  });

  window.addEventListener('keydown', ev => {
    if (ev.defaultPrevented) return;
    const ctrl = ev.ctrlKey || ev.metaKey;
    const key = ev.key.toLowerCase();
    if (ctrl && ['p', 'k'].includes(key)) {
      ev.preventDefault();
      if (state.qoItems) closeQuickOpen();
      if (ev.shiftKey) openQuickOpen('Commands', commands());
      else openQuickOpen();
    } else if (state.qoItems) return;
    else if (ctrl && ev.shiftKey && key === 'f') {
      ev.preventDefault();
      switchWorkspaceView('search');
    } else if (ev.key === 'F12' && state.wsView === 'workbench') {
      ev.preventDefault();
      navigateRef(ev.shiftKey, ev.target);
    } else if (ctrl && key === 'b') {
      ev.preventDefault();
      togglePanel('explorer');
    } else if (ev.altKey && ev.key === "ArrowLeft") {
      ev.preventDefault();
      navigateHistory(-1);
    } else if (ev.altKey && ev.key === "ArrowRight") {
      ev.preventDefault();
      navigateHistory(1);
    } else if (ev.key === "Escape") {
      $("help-popover").classList.add("hidden");
      closeQuickOpen();
    }
  });

  // Same-origin postMessage bridge for embedded plugin workspace views and /classic/
  window.addEventListener("message", handlePluginMessage);

  // Prevent accidental data loss on browser reload/close
  window.addEventListener("beforeunload", (ev) => {
    if (anyTabDirty()) {
      ev.preventDefault();
      ev.returnValue = "";
    }
  });
}

async function boot() {
  Object.keys(state.layout).forEach(layoutPanel);
  bindEvents();
  try {
    await loadStatus();
    await loadResourceIndex();
    const saved = restore();
    if (state.activeId || !state.resources.length || saved?.tabs?.length === 0) return;
    const id = state.openTabs.find(t => t.id === saved?.active)?.id || state.openTabs[0]?.id || state.resources[0].id;
    if (state.wsView !== 'workbench') {
      // A tool opened while the index was loading. Don't steal focus or start a hidden editor.
      state.activeId = id;
      return;
    }
    const opening = openResource(id);
    const { activeMount, workspaceEpoch, splitGeneration } = state;
    await opening;
    if (activeMount === state.activeMount && workspaceEpoch === state.workspaceEpoch &&
        splitGeneration === state.splitGeneration && state.activeDetail && state.activeId === saved?.active &&
        isMap() && state.byId.has(saved?.split?.id)) {
      await openSplit(saved.split.id, Number.isInteger(saved.split.line) ? saved.split.line : null);
    }
  } catch (err) {
    notify(`IDE init error: ${err.message}`, "danger");
  }
}

boot();
