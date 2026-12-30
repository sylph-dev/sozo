// Sozo Studio Core — game-agnostic Palette Lab + Embedded Sylph A/B Art-Style Comparator

const $ = (id) => document.getElementById(id);

const state = {
  status: null,
  activeTab: "palettes",
  palettes: [],
  currentPalette: null,
  palBaseRows: null,
  palEditRows: null,
  palSelRow: 0,
  palSelCol: 1,
  palGradeScope: "row",
  palPokeTimer: null,
  cmpMode: "wipe",
  cmpWipePct: 50,
  cmpFlipShowingB: false,
  cmpConnected: false,
};

function esc(s) {
  return String(s ?? "").replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
}

function toast(msg, kind = "ok") {
  const el = document.createElement("div");
  el.className = `toast toast-${kind}`;
  el.textContent = msg;
  $("toast-container").appendChild(el);
  setTimeout(() => el.remove(), 3500);
}

async function apiGet(url) {
  const res = await fetch(url, { cache: "no-store" });
  const data = await res.json().catch(() => ({ error: `HTTP ${res.status}` }));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

async function apiPost(url, body = {}) {
  const res = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  const data = await res.json().catch(() => ({ error: `HTTP ${res.status}` }));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

function loadImage(url) {
  return new Promise((resolve, reject) => {
    const img = new Image();
    img.onload = () => resolve(img);
    img.onerror = () => reject(new Error(`Failed to load ${url}`));
    img.src = url;
  });
}

function bgr555ToRgb(v) {
  const c = v & 0x7fff;
  return [
    Math.round(((c & 31) * 255) / 31),
    Math.round((((c >> 5) & 31) * 255) / 31),
    Math.round((((c >> 10) & 31) * 255) / 31),
  ];
}

function rgbToBgr555(r, g, b) {
  const r5 = Math.max(0, Math.min(31, Math.round((r * 31) / 255)));
  const g5 = Math.max(0, Math.min(31, Math.round((g * 31) / 255)));
  const b5 = Math.max(0, Math.min(31, Math.round((b * 31) / 255)));
  return (b5 << 10) | (g5 << 5) | r5;
}

function rgbToHex(r, g, b) {
  return "#" + [r, g, b].map((x) => Math.max(0, Math.min(255, x)).toString(16).padStart(2, "0")).join("");
}

function hexToRgb(h) {
  const n = parseInt(String(h || "#000000").replace("#", ""), 16) || 0;
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

function parseBgrHex(s) {
  const t = String(s || "0").trim();
  return parseInt(t.startsWith("0x") || t.startsWith("0X") ? t.slice(2) : t, 16) & 0x7fff;
}

function gradeBgr555(v, satPct, briPct, warm) {
  let [r, g, b] = bgr555ToRgb(v);
  const luma = 0.299 * r + 0.587 * g + 0.114 * b;
  const satMult = 1 + satPct / 100;
  r = luma + (r - luma) * satMult;
  g = luma + (g - luma) * satMult;
  b = luma + (b - luma) * satMult;
  const briMult = 1 + briPct / 100;
  r = r * briMult + warm * 1.4;
  g = g * briMult + warm * 0.4;
  b = b * briMult - warm * 1.2;
  return rgbToBgr555(r, g, b);
}

function switchTab(tab) {
  state.activeTab = tab;
  document.querySelectorAll(".tab-btn").forEach((b) => {
    const active = b.dataset.tab === tab;
    b.classList.toggle("active", active);
    b.setAttribute("aria-selected", String(active));
  });
  document.querySelectorAll(".tab-panel").forEach((p) => {
    p.classList.toggle("active", p.id === `tab-${tab}`);
  });
  if (tab === "compare") ensureCompareConnected();
}

async function loadStatus() {
  const s = await apiGet("/api/status");
  state.status = s;
  $("app-version").textContent = s.version || "0.2.0";
  const sp = s.studio_plugin || {};
  $("brand-name").textContent = (sp.studio_title || "SOZO STUDIO").toUpperCase();
  $("brand-subtitle").textContent = sp.subtitle || sp.game_id || "SNES Core";
  if (sp.brand_accent) {
    document.documentElement.style.setProperty("--brand-accent", sp.brand_accent);
    $("brand-mark").style.background = sp.brand_accent;
  }
  const projName = (s.project_dir || "").split(/[\\/]/).filter(Boolean).pop() || s.project_dir;
  $("status-project").textContent = projName;
  const configuredRegions = Array.isArray(s.regions)
    ? s.regions.filter((r) => r && r.sylph_configured)
    : [];
  if (configuredRegions.length >= 2 && !s.sylph_compare_enabled) {
    $("cmp-status-a").textContent = `Region A: ${configuredRegions[0].label || configuredRegions[0].id} (${configuredRegions[0].id})`;
    $("cmp-status-b").textContent = `Region B: ${configuredRegions[1].label || configuredRegions[1].id} (${configuredRegions[1].id})`;
  } else {
    $("cmp-status-a").textContent = s.sylph_enabled ? `Sylph A: ${s.sylph_url}` : "Sylph A: disabled";
    $("cmp-status-b").textContent = s.sylph_compare_enabled ? `Sylph B: ${s.sylph_compare_url}` : "Sylph B: disabled";
  }
}

async function loadPalettesList() {
  const res = await apiGet("/api/palettes");
  state.palettes = res.palettes || [];
  $("pal-count-badge").textContent = String(state.palettes.length);
  renderPalettesList();
  if (!state.currentPalette && state.palettes.length > 0) {
    await selectPalette(state.palettes[0].id);
  }
}

function renderPalettesList() {
  const q = ($("pal-search").value || "").trim().toLowerCase();
  const list = state.palettes.filter(
    (p) => !q || p.id.toLowerCase().includes(q) || (p.label || "").toLowerCase().includes(q)
  );
  $("pal-list").innerHTML = list
    .map((p) => {
      const active = state.currentPalette && state.currentPalette.id === p.id ? " active" : "";
      return `<button class="list-item${active}" data-pal-id="${esc(p.id)}">
        <div class="list-item-title">${esc((p.featured ? "★ " : "") + p.label)}</div>
        <div class="list-item-sub mono">${esc(p.id)} · ${p.row_count}×16 · CG ${p.default_cgram_start}</div>
      </button>`;
    })
    .join("");
}

async function selectPalette(palId) {
  const data = await apiGet(`/api/palettes/${encodeURIComponent(palId)}`);
  state.currentPalette = data;
  state.palBaseRows = (data.rows || []).map((row) => row.map(parseBgrHex));
  state.palEditRows = state.palBaseRows.map((row) => row.slice());
  state.palSelRow = 0;
  state.palSelCol = 1;
  $("pal-empty").classList.add("hidden");
  $("pal-editor-wrap").classList.remove("hidden");
  $("pal-title").textContent = `${data.label} (${data.id})`;
  $("pal-notes").textContent = data.notes || "";
  $("pal-cgram-start").value = String(data.default_cgram_start ?? 16);
  ["pal-btn-reset", "pal-btn-poke", "pal-btn-save", "pal-btn-pack-reload"].forEach((id) => ($(id).disabled = false));
  renderPalettesList();
  renderPaletteGrid();
  syncSwatchControls();
}

function renderPaletteGrid() {
  if (!state.palEditRows) return;
  const cg = Number($("pal-cgram-start").value) || 0;
  $("pal-rows-grid").innerHTML = state.palEditRows
    .map((row, ri) => {
      const swatches = row
        .map((bgr, ci) => {
          const [r, g, b] = bgr555ToRgb(bgr);
          const hexCol = rgbToHex(r, g, b);
          const cls = ri === state.palSelRow && ci === state.palSelCol ? " active-swatch" : "";
          return `<div class="pal-swatch${cls}" data-row="${ri}" data-col="${ci}" style="background:${hexCol}"></div>`;
        })
        .join("");
      return `<div class="pal-row-card${ri === state.palSelRow ? " selected-row" : ""}">
        <div class="pal-row-label mono">Row ${ri}<br><span class="muted">CG ${cg + ri * 16}..${cg + ri * 16 + row.length - 1}</span></div>
        <div class="pal-swatches">${swatches}</div>
      </div>`;
    })
    .join("");
}

function syncSwatchControls() {
  if (!state.palEditRows || !state.palEditRows[state.palSelRow]) return;
  const bgr = state.palEditRows[state.palSelRow][state.palSelCol] ?? 0;
  const [r, g, b] = bgr555ToRgb(bgr);
  $("pal-color-picker").value = rgbToHex(r, g, b);
  $("pal-bgr-input").value = "0x" + bgr.toString(16).padStart(4, "0");
  $("pal-sel-badge").textContent = `R${state.palSelRow}:C${state.palSelCol}`;
  $("pal-status-sel").textContent = `R${state.palSelRow}:C${state.palSelCol} = 0x${bgr.toString(16).padStart(4, "0")}`;
}

function applySliders() {
  if (!state.palBaseRows) return;
  const sat = Number($("pal-sat-slider").value) || 0;
  const bri = Number($("pal-bri-slider").value) || 0;
  const warm = Number($("pal-warm-slider").value) || 0;
  $("pal-sat-val").textContent = `${sat >= 0 ? "+" : ""}${sat}%`;
  $("pal-bri-val").textContent = `${bri >= 0 ? "+" : ""}${bri}%`;
  $("pal-warm-val").textContent = `${warm >= 0 ? "+" : ""}${warm}`;
  state.palEditRows = state.palBaseRows.map((row, ri) =>
    row.map((bgr, ci) => ((state.palGradeScope === "all" || ri === state.palSelRow) && ci > 0 ? gradeBgr555(bgr, sat, bri, warm) : bgr))
  );
  renderPaletteGrid();
  syncSwatchControls();
  if ($("pal-auto-poke").checked) {
    clearTimeout(state.palPokeTimer);
    state.palPokeTimer = setTimeout(() => pokePalette(true), 60);
  }
}

async function pokePalette(silent = false) {
  if (!state.currentPalette || !state.palEditRows) return;
  try {
    const res = await apiPost(`/api/palettes/${encodeURIComponent(state.currentPalette.id)}/poke`, {
      cgram_start: Number($("pal-cgram-start").value) || 0,
      target: $("pal-sylph-target").value || "auto",
      rows: state.palEditRows.map((row) => row.map((c) => "0x" + (c & 0x7fff).toString(16).padStart(4, "0"))),
    });
    $("pal-status-poke").textContent = `Poked ${res.color_count} colors -> CG ${res.cgram_start}`;
    if (!silent) toast(`Poked ${res.color_count} colors live!`, "ok");
  } catch (err) {
    if (!silent) toast(err.message, "danger");
  }
}

function ensureCompareConnected(force = false) {
  const s = state.status;
  if (!s) return;
  const configuredRegions = Array.isArray(s.regions)
    ? s.regions.filter((r) => r && r.sylph_configured)
    : [];
  const useRegions = configuredRegions.length >= 2 && !s.sylph_compare_enabled;
  const hasA = Boolean(s.sylph_enabled) || useRegions;
  const hasB = Boolean(s.sylph_compare_enabled) || useRegions;
  $("cmp-unconfigured").classList.toggle("hidden", hasA || hasB);
  $("cmp-viewport").classList.toggle("hidden", !hasA && !hasB);
  if (!hasA && !hasB) return;
  if (!state.cmpConnected || force) {
    state.cmpConnected = true;
    if (useRegions) {
      const ra = configuredRegions[0];
      const rb = configuredRegions[1];
      $("cmp-iframe-a").src = `/embed/sylph-region/${encodeURIComponent(ra.id)}/?view=play&embed=1&region=${encodeURIComponent(ra.sylph_region || ra.id)}`;
      $("cmp-iframe-b").src = `/embed/sylph-region/${encodeURIComponent(rb.id)}/?view=play&embed=1&region=${encodeURIComponent(rb.sylph_region || rb.id)}&muted=1`;
    } else {
      if (hasA) $("cmp-iframe-a").src = "/embed/sylph-a/?view=play&embed=1";
      if (hasB) $("cmp-iframe-b").src = "/embed/sylph-b/?view=play&embed=1&muted=1";
    }
  }
  applyCompareLayout();
}

function applyCompareLayout() {
  const vp = $("cmp-viewport");
  vp.classList.remove("mode-wipe", "mode-side", "mode-flip");
  vp.classList.add(`mode-${state.cmpMode}`);
  const paneA = $("cmp-pane-a");
  const paneB = $("cmp-pane-b");
  $("cmp-wipe-group").classList.toggle("hidden", state.cmpMode !== "wipe");
  $("cmp-btn-flip-now").classList.toggle("hidden", state.cmpMode !== "flip");
  if (state.cmpMode === "wipe") {
    const pct = Math.max(0, Math.min(100, state.cmpWipePct));
    paneA.style.display = "";
    paneB.style.display = "";
    paneB.style.clipPath = `inset(0 0 0 ${pct}%)`;
    $("cmp-wipe-handle").style.left = `${pct}%`;
    $("cmp-wipe-slider").value = String(Math.round(pct));
    $("cmp-wipe-pct").textContent = `${Math.round(pct)}%`;
  } else if (state.cmpMode === "side") {
    paneA.style.display = "";
    paneB.style.display = "";
    paneB.style.clipPath = "none";
  } else {
    paneB.style.clipPath = "none";
    paneA.style.display = state.cmpFlipShowingB ? "none" : "";
    paneB.style.display = state.cmpFlipShowingB ? "" : "none";
    $("cmp-btn-flip-now").textContent = state.cmpFlipShowingB ? "Showing: B" : "Showing: A";
  }
}

function broadcastKey(code, down) {
  if (!$("cmp-lockstep-toggle").checked) return;
  const msg = { type: "sylph:key", code, down };
  const origin = window.location?.origin && window.location.origin !== "null" ? window.location.origin : "*";
  try { $("cmp-iframe-a").contentWindow?.postMessage(msg, origin); } catch {}
  try { $("cmp-iframe-b").contentWindow?.postMessage(msg, origin); } catch {}
}

document.querySelectorAll(".tab-btn").forEach((b) => b.addEventListener("click", () => switchTab(b.dataset.tab)));
$("btn-refresh-all").addEventListener("click", () => Promise.all([loadStatus(), loadPalettesList()]));
$("pal-search").addEventListener("input", renderPalettesList);
$("pal-list").addEventListener("click", (ev) => { const b = ev.target.closest("[data-pal-id]"); if (b) selectPalette(b.dataset.palId); });
$("pal-rows-grid").addEventListener("click", (ev) => {
  const sw = ev.target.closest(".pal-swatch");
  if (!sw) return;
  state.palSelRow = Number(sw.dataset.row);
  state.palSelCol = Number(sw.dataset.col);
  renderPaletteGrid();
  syncSwatchControls();
});
$("pal-color-picker").addEventListener("input", (ev) => {
  if (!state.palEditRows) return;
  const [r, g, b] = hexToRgb(ev.target.value);
  const bgr = rgbToBgr555(r, g, b);
  state.palEditRows[state.palSelRow][state.palSelCol] = bgr;
  state.palBaseRows[state.palSelRow][state.palSelCol] = bgr;
  renderPaletteGrid();
  syncSwatchControls();
  if ($("pal-auto-poke").checked) pokePalette(true);
});
["pal-sat-slider", "pal-bri-slider", "pal-warm-slider"].forEach((id) => $(id).addEventListener("input", applySliders));
$("pal-btn-poke").addEventListener("click", () => pokePalette(false));
$("pal-btn-save").addEventListener("click", async () => {
  if (!state.currentPalette || !state.palEditRows) return;
  await apiPost(`/api/palettes/${encodeURIComponent(state.currentPalette.id)}`, {
    rows: state.palEditRows.map((row) => row.map((c) => "0x" + (c & 0x7fff).toString(16).padStart(4, "0"))),
  });
  toast("Saved palette JSON", "ok");
});
$("pal-btn-pack-reload").addEventListener("click", async () => {
  try { await apiPost("/api/pack-and-reload", { target: $("pal-sylph-target").value || "auto" }); toast("Packed & hot-reloaded!", "ok"); }
  catch (err) { toast(err.message, "danger"); }
});
document.querySelectorAll("[data-cmp-mode]").forEach((btn) =>
  btn.addEventListener("click", () => {
    state.cmpMode = btn.dataset.cmpMode;
    document.querySelectorAll("[data-cmp-mode]").forEach((b) => b.classList.toggle("active", b === btn));
    applyCompareLayout();
  })
);
$("cmp-wipe-slider").addEventListener("input", (ev) => { state.cmpWipePct = Number(ev.target.value); applyCompareLayout(); });
$("cmp-btn-flip-now").addEventListener("click", () => { state.cmpFlipShowingB = !state.cmpFlipShowingB; applyCompareLayout(); });
$("cmp-btn-load-iframes").addEventListener("click", () => ensureCompareConnected(true));
$("cmp-btn-sync-ab").addEventListener("click", () => apiPost("/api/sylph/sync-ab", {}).then(() => toast("Synced A → B!", "ok")).catch((e) => toast(e.message, "danger")));
$("cmp-btn-pack-reload-b").addEventListener("click", () => apiPost("/api/pack-and-reload", { target: "b" }).then(() => toast("Packed & hot-reloaded B!", "ok")).catch((e) => toast(e.message, "danger")));
$("cmp-btn-snapshot").addEventListener("click", async () => {
  try {
    const [a, b] = await Promise.all([loadImage(`/api/sylph/frame.png?t=${Date.now()}`), loadImage(`/api/sylph-b/frame.png?t=${Date.now()}`)]);
    const c = document.createElement("canvas");
    c.width = (a.naturalWidth || 256) * 2 + 4;
    c.height = a.naturalHeight || 224;
    const ctx = c.getContext("2d");
    ctx.drawImage(a, 0, 0);
    ctx.drawImage(b, (a.naturalWidth || 256) + 4, 0);
    const link = document.createElement("a");
    link.href = c.toDataURL("image/png");
    link.download = `sozo_ab_${Date.now()}.png`;
    link.click();
  } catch (err) { toast(err.message, "danger"); }
});
window.addEventListener("keydown", (ev) => {
  if (state.activeTab !== "compare" || ["INPUT", "TEXTAREA", "SELECT"].includes(ev.target?.tagName)) return;
  if (ev.code === "Tab") { ev.preventDefault(); state.cmpMode = "flip"; state.cmpFlipShowingB = !state.cmpFlipShowingB; applyCompareLayout(); return; }
  if (["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "KeyZ", "KeyX", "KeyA", "KeyS", "Enter", "ShiftRight", "Space"].includes(ev.code)) {
    ev.preventDefault();
    broadcastKey(ev.code, true);
  }
});
window.addEventListener("keyup", (ev) => {
  if (state.activeTab !== "compare" || ["INPUT", "TEXTAREA", "SELECT"].includes(ev.target?.tagName)) return;
  if (["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "KeyZ", "KeyX", "KeyA", "KeyS", "Enter", "ShiftRight", "Space"].includes(ev.code)) {
    ev.preventDefault();
    broadcastKey(ev.code, false);
  }
});

loadStatus().then(loadPalettesList);
