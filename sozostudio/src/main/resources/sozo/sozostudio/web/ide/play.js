// Play & Replay Tests component — embedded Sylph A/B viewers, named save/list/load checkpoints,
// explicit Resume control (since state load pauses play), hot-reload, and isolated non-committing replay tests.

const suites = new Map();

export const MAX_ROM_UPLOAD_BYTES = 16 * 1024 * 1024;
export const MAX_PATCH_UPLOAD_BYTES = 4 * 1024 * 1024;
export const ROM_RELOAD_MODES = new Set(["keep_state", "load_state", "cold_boot"]);
export const REGION_SLUG_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/;
export const PAIR_SLOT_RE = /^[A-Za-z0-9._-]{1,64}$/;

export function isValidRegionSlug(id) {
  return typeof id === "string" && REGION_SLUG_RE.test(id);
}

export function isValidPairSlot(slot) {
  return typeof slot === "string" && slot !== "." && slot !== ".." && PAIR_SLOT_RE.test(slot);
}

export function regionEmbedUrl(region, { muted = false } = {}) {
  const id = typeof region === "string" ? region : region?.id;
  if (!isValidRegionSlug(id)) return "about:blank";
  const sylphRegion =
    typeof region === "object" && isValidRegionSlug(region?.sylph_region)
      ? region.sylph_region
      : id;
  return (
    `/embed/sylph-region/${encodeURIComponent(id)}/?view=play&embed=1` +
    `&region=${encodeURIComponent(sylphRegion)}` +
    (muted ? "&muted=1" : "")
  );
}

export function regionToolEndpoint(regionId) {
  return `/api/sylph-region/${encodeURIComponent(regionId)}/tool`;
}

export function regionRomSwapEndpoint(regionId) {
  return `/api/sylph-region/${encodeURIComponent(regionId)}/rom/swap`;
}

export function buildCompareSources(status) {
  const regions = Array.isArray(status?.regions) ? status.regions : [];
  const configured = regions.filter((r) => r && isValidRegionSlug(r.id) && r.sylph_configured);
  const sources = [];
  for (const r of configured) {
    sources.push({
      key: `region:${r.id}`,
      kind: "region",
      id: r.id,
      label: r.label && r.label !== r.id ? `${r.label} (${r.id})` : r.id,
      sylphMode: r.sylph_mode || "shared",
      sylphRegion: isValidRegionSlug(r.sylph_region) ? r.sylph_region : r.id,
      embedUrl: (muted) => regionEmbedUrl(r, { muted }),
      toolEndpoint: regionToolEndpoint(r.id),
      swapEndpoint: regionRomSwapEndpoint(r.id),
    });
  }
  if (status?.sylph_enabled) {
    sources.push({
      key: "a",
      kind: "legacy",
      id: "a",
      label: "A · Primary",
      sylphMode: "legacy",
      sylphRegion: null,
      embedUrl: (muted) => `/embed/sylph-a/?view=play&embed=1${muted ? "&muted=1" : ""}`,
      toolEndpoint: "/api/sylph/tool",
      swapEndpoint: "/api/sylph/rom/swap",
    });
  }
  if (status?.sylph_compare_enabled) {
    sources.push({
      key: "b",
      kind: "legacy",
      id: "b",
      label: "B · Compare",
      sylphMode: "legacy",
      sylphRegion: null,
      embedUrl: (muted) => `/embed/sylph-b/?view=play&embed=1${muted ? "&muted=1" : ""}`,
      toolEndpoint: "/api/sylph-b/tool",
      swapEndpoint: "/api/sylph-b/rom/swap",
    });
  }
  const hasMultiRegion = regions.length > 1 || configured.length > 1;
  let defaultA = "";
  let defaultB = "";
  if (configured.length >= 2) {
    defaultA = `region:${configured[0].id}`;
    defaultB = `region:${configured[1].id}`;
  } else {
    if (status?.sylph_enabled) defaultA = "a";
    else if (sources.length > 0) defaultA = sources[0].key;
    if (status?.sylph_compare_enabled) defaultB = "b";
  }
  return { sources, configured, defaultA, defaultB, hasMultiRegion };
}

export function formatLockstepDiff(res) {
  const payload = res && typeof res === "object" && res.result && typeof res.result === "object" ? res.result : res;
  if (!payload || typeof payload !== "object") return "Diff: unavailable";
  if (res?.ok === false && res?.error) return `Diff: ${res.error}`;
  if (
    payload.identical === true ||
    payload.diff_count === 0 ||
    payload.changed_pixels === 0 ||
    payload.changed_bytes === 0
  ) {
    return "Diff: identical";
  }
  if (Number.isFinite(payload.changed_pixels)) return `Diff: ${payload.changed_pixels} px differ`;
  if (Number.isFinite(payload.diff_count)) return `Diff: ${payload.diff_count} differ`;
  if (Number.isFinite(payload.changed_bytes)) return `Diff: ${payload.changed_bytes} B differ`;
  if (typeof payload.summary === "string" && payload.summary.trim()) return `Diff: ${payload.summary.trim()}`;
  return "Diff: completed";
}

export async function saveOrLoadPair({
  post,
  op,
  slot,
  sourceA,
  sourceB,
  serverSupported = false,
}) {
  if (op !== "save" && op !== "load") {
    throw new Error("Invalid pair operation: " + op);
  }
  const cleanSlot = String(slot || "").trim();
  if (!isValidPairSlot(cleanSlot)) {
    throw new Error("Use 1–64 letters, digits, '.', '_' or '-' for pair slot");
  }
  const bothShared =
    sourceA?.kind === "region" &&
    sourceB?.kind === "region" &&
    sourceA.sylphMode === "shared" &&
    sourceB.sylphMode === "shared";
  if (serverSupported && bothShared) {
    const r = await post("/api/sylph/tool", {
      tool: "sylph_lockstep",
      args: {
        op: op === "save" ? "save_pair" : "load_pair",
        slot: cleanSlot,
        members: [sourceA.sylphRegion, sourceB.sylphRegion],
      },
    });
    if (r?.ok !== false) {
      return { mode: "lockstep", slot: cleanSlot, result: r };
    }
    throw new Error(r?.error || `Lockstep ${op} pair failed`);
  }
  const targets = [sourceA, sourceB].filter((x) => x && x.toolEndpoint);
  if (targets.length === 0) {
    throw new Error("No Sylph targets selected");
  }
  const seen = new Set();
  const calls = [];
  for (const t of targets) {
    if (seen.has(t.toolEndpoint)) continue;
    seen.add(t.toolEndpoint);
    calls.push(
      post(t.toolEndpoint, {
        tool: "sylph_state",
        args: op === "load" ? { op: "load", slot: cleanSlot, allow_rom_mismatch: true } : { op: "save", slot: cleanSlot },
      })
    );
  }
  const results = await Promise.all(calls);
  const failed = results.find((r) => r?.ok === false);
  if (failed) {
    throw new Error(failed.error || `State ${op} failed on one region`);
  }
  return { mode: "fanout", slot: cleanSlot, count: results.length, results };
}

export function romSwapEndpoint(target = "a") {
  return target === "b" ? "/api/sylph-b/rom/swap" : "/api/sylph/rom/swap";
}

export function sylphToolEndpoint(target = "a") {
  return target === "b" ? "/api/sylph-b/tool" : "/api/sylph/tool";
}

export async function postSylphSyncState(
  post,
  from,
  to,
  { allowRomMismatch = true, alignPause = true } = {}
) {
  const r = await post("/api/sylph/sync-state", {
    from,
    to,
    allow_rom_mismatch: Boolean(allowRomMismatch),
    align_pause: Boolean(alignPause),
  });
  if (r?.ok === false) {
    throw new Error(r.error || "State sync failed");
  }
  return r;
}

export function formatSyncStateStatus(res, from, to) {
  const f = String(res?.from || from).toUpperCase();
  const t = String(res?.to || to).toUpperCase();
  let text = `Synced state ${f} → ${t}`;
  if (res?.frame != null) text += ` · frame ${res.frame}`;
  if (res?.pause_aligned) text += " (paused)";
  return text;
}

export function formatRomSwapStatus(res, fallbackMode = "keep_state") {
  const name = res?.rom_name || "ROM";
  const mode = res?.mode || fallbackMode || "keep_state";
  const frame = res?.frame ?? "—";
  let text = `Reloaded ${name} · ${mode} · frame ${frame}`;
  if (mode === "load_state") {
    if (res?.loaded_slot) text += ` · slot ${res.loaded_slot}`;
    text += " (paused)";
  }
  return text;
}

export function sanitizeRomHeaderName(rawName) {
  const trimmed = String(rawName || "").trim();
  const match = /^(.*?)(\.(?:sfc|smc|bps|ips))$/i.exec(trimmed);
  if (!match || !match[1]) return null;
  const ext = match[2].toLowerCase();
  let stem = match[1].replace(/[^A-Za-z0-9._-]/g, "_").replace(/\.{2,}/g, "_");
  if (!stem || /^[._]+$/.test(stem)) {
    return "swapped" + ext;
  }
  if (stem.length > 124) {
    stem = stem.slice(0, 124);
  }
  return stem + ext;
}

export async function postRomBinarySwap(
  target,
  file,
  { mode = "keep_state", slot = "", allowRomMismatch = true } = {},
  fetchImpl = globalThis.fetch
) {
  if (!ROM_RELOAD_MODES.has(mode)) {
    throw new Error("Invalid reload mode: " + mode);
  }
  if (mode === "load_state" && !String(slot || "").trim()) {
    throw new Error("Select a checkpoint slot for Load state");
  }
  const safeName = sanitizeRomHeaderName(file?.name);
  if (!safeName) {
    throw new Error("Choose a .sfc, .smc, .bps, or .ips file");
  }
  const isPatch = /\.(?:bps|ips)$/i.test(safeName);
  const maxBytes = isPatch ? MAX_PATCH_UPLOAD_BYTES : MAX_ROM_UPLOAD_BYTES;
  const limitLabel = isPatch ? "4 MiB" : "16 MiB";
  const kindLabel = isPatch ? "Patch" : "ROM";
  if (typeof file?.size === "number") {
    if (file.size <= 0) throw new Error(`${kindLabel} file is empty`);
    if (file.size > maxBytes) throw new Error(`${kindLabel} file exceeds ${limitLabel} limit`);
  }
  const bytes = await file.arrayBuffer();
  if (!bytes || bytes.byteLength === 0) throw new Error(`${kindLabel} file is empty`);
  if (bytes.byteLength > maxBytes) throw new Error(`${kindLabel} file exceeds ${limitLabel} limit`);
  const headers = {
    "Content-Type": "application/octet-stream",
    "X-Sylph-Rom-Name": safeName,
    "X-Sylph-Reload-Mode": mode,
    "X-Sylph-Allow-Rom-Mismatch": allowRomMismatch ? "true" : "false",
  };
  if (mode === "load_state") {
    headers["X-Sylph-Slot"] = String(slot).trim();
  }
  const res = await fetchImpl(romSwapEndpoint(target), {
    method: "POST",
    cache: "no-store",
    headers,
    body: bytes,
  });
  const text = await res.text();
  let data;
  try {
    data = JSON.parse(text);
  } catch {
    data = { error: text };
  }
  if (!res.ok || data?.ok === false) {
    throw new Error(data?.error || `HTTP ${res.status}`);
  }
  return data;
}

export const PLAY_FORWARDED_CODES = new Set([
  "Space",
  "Tab",
  "Backspace",
  "KeyE",
  "KeyS",
  "KeyD",
  "KeyF",
  "KeyI",
  "KeyJ",
  "KeyK",
  "KeyL",
  "KeyA",
  "Semicolon",
  "KeyV",
  "KeyN",
  "ArrowUp",
  "ArrowDown",
  "ArrowLeft",
  "ArrowRight",
]);

const PROTECTED_TARGET_SELECTOR =
  'input, textarea, select, [contenteditable="true"], [contenteditable=""], [role="tree"], [role="tablist"], [role="dialog"], [role="listbox"]';
const EDITABLE_TAGS = new Set(["INPUT", "TEXTAREA", "SELECT"]);
const PROTECTED_ROLES = new Set(["tree", "tablist", "dialog", "listbox"]);

export function safeTargetOrigin(loc = globalThis.location) {
  const origin = loc?.origin;
  return typeof origin === "string" && origin.length > 0 && origin !== "null" ? origin : "*";
}

export function postSylphMessage(frame, message, targetOrigin = safeTargetOrigin()) {
  try {
    const win = frame?.contentWindow;
    if (win && typeof win.postMessage === "function") {
      win.postMessage(message, targetOrigin);
      return true;
    }
  } catch {}
  return false;
}

export function buildSylphKeyMessage(code, down, repeat = false) {
  if (code === "Tab") {
    return { type: "sylph:key", code: "Tab", down: Boolean(down) };
  }
  return { type: "sylph:key", code, down: Boolean(down), repeat: Boolean(repeat) };
}

export function isEditableOrProtectedTarget(target) {
  if (!target || typeof target !== "object") return false;
  const tag = typeof target.tagName === "string" ? target.tagName.toUpperCase() : "";
  if (EDITABLE_TAGS.has(tag)) return true;
  if (target.isContentEditable) return true;
  const role =
    typeof target.getAttribute === "function"
      ? target.getAttribute("role")
      : typeof target.role === "string"
        ? target.role
        : null;
  if (role && PROTECTED_ROLES.has(role)) return true;
  if (typeof target.closest === "function") {
    try {
      if (target.closest(PROTECTED_TARGET_SELECTOR)) return true;
    } catch {}
  }
  return false;
}

export function attachPlayKeyForwarding({
  root,
  getFrame,
  getExtraFrames = () => [],
  isClosed = () => false,
  win = globalThis.window,
  doc = globalThis.document,
}) {
  const heldCodes = new Set();
  let detached = false;

  const targetFrames = () => {
    const out = [];
    const primary = getFrame?.();
    if (primary) out.push(primary);
    for (const extra of getExtraFrames?.() || []) {
      if (extra && !out.includes(extra)) out.push(extra);
    }
    return out;
  };

  const isActive = () => {
    if (detached || isClosed() || !root?.isConnected || !getFrame?.()) return false;
    const panel = typeof root.closest === "function" ? root.closest(".ide-ws-panel") : null;
    if (panel && typeof panel.classList?.contains === "function" && !panel.classList.contains("active")) {
      return false;
    }
    return true;
  };

  const release = () => {
    heldCodes.clear();
    for (const frame of targetFrames()) postSylphMessage(frame, { type: "sylph:release" });
  };

  const onKeyDown = (ev) => {
    if (!ev || !isActive()) return;
    if (ev.defaultPrevented || ev.ctrlKey || ev.metaKey || ev.altKey) return;
    const code = ev.code;
    if (!PLAY_FORWARDED_CODES.has(code)) return;
    if (isEditableOrProtectedTarget(ev.target)) return;
    ev.preventDefault?.();
    heldCodes.add(code);
    const msg = buildSylphKeyMessage(code, true, ev.repeat);
    for (const frame of targetFrames()) postSylphMessage(frame, msg);
  };

  const onKeyUp = (ev) => {
    if (!ev || detached || isClosed()) return;
    const code = ev.code;
    if (!PLAY_FORWARDED_CODES.has(code)) return;
    const wasHeld = heldCodes.delete(code);
    if (wasHeld) {
      const frames = targetFrames();
      if (frames.length > 0) {
        ev.preventDefault?.();
        const msg = buildSylphKeyMessage(code, false, ev.repeat);
        for (const frame of frames) postSylphMessage(frame, msg);
      }
      return;
    }
    if (!isActive()) return;
    if (ev.defaultPrevented || ev.ctrlKey || ev.metaKey || ev.altKey) return;
    if (isEditableOrProtectedTarget(ev.target)) return;
    ev.preventDefault?.();
    const msg = buildSylphKeyMessage(code, false, ev.repeat);
    for (const frame of targetFrames()) postSylphMessage(frame, msg);
  };

  const onBlur = () => {
    if (detached || isClosed()) return;
    release();
  };

  const onVisibilityChange = () => {
    if (detached || isClosed()) return;
    if (doc?.hidden || doc?.visibilityState === "hidden") {
      release();
    }
  };

  if (win && typeof win.addEventListener === "function") {
    win.addEventListener("keydown", onKeyDown, true);
    win.addEventListener("keyup", onKeyUp, true);
    win.addEventListener("blur", onBlur);
  }
  if (doc && typeof doc.addEventListener === "function") {
    doc.addEventListener("visibilitychange", onVisibilityChange);
  }

  return () => {
    if (detached) return;
    detached = true;
    release();
    if (win && typeof win.removeEventListener === "function") {
      win.removeEventListener("keydown", onKeyDown, true);
      win.removeEventListener("keyup", onKeyUp, true);
      win.removeEventListener("blur", onBlur);
    }
    if (doc && typeof doc.removeEventListener === "function") {
      doc.removeEventListener("visibilitychange", onVisibilityChange);
    }
  };
}

export async function runIsolatedReplay(post, slot, timeline, allowRomMismatch = false) {
  const args = {
    from_slot: slot,
    candidates: [timeline],
    commit: "none",
    workers: 1,
    lean: true,
  };
  if (allowRomMismatch) args.allow_rom_mismatch = true;
  const { ok, result: r, error } = await post("/api/sylph/tool", {
    tool: "sylph_sim",
    args,
  });
  const b = r?.candidates?.[0];
  if (
    !ok ||
    r?.engine !== "v2" ||
    r.base !== "slot:" + slot ||
    r.committed_index != null ||
    !r.base_hash ||
    r.candidates?.length !== 1 ||
    !b?.accepted ||
    b.cancelled ||
    !Number.isInteger(b.frames_run) ||
    b.frames_run < 1 ||
    !b.state_hash
  ) {
    throw new Error(error || "No complete isolated replay");
  }
  return [r.base_hash, b.frames_run, b.state_hash].join(" → ");
}

export async function mountPlay(container, ctx) {
  const root = document.createElement("section");
  root.className = "ide-play";
  container.replaceChildren(root);

  const add = (parent, tag, text = "") => {
    const el = document.createElement(tag);
    el.textContent = text;
    parent.append(el);
    return el;
  };

  const message = add(root, "output", "Checking Sylph…");
  message.setAttribute("aria-live", "polite");
  const controls = add(root, "fieldset");

  let closed = false;
  let frameA = null;
  let frameB = null;
  let detachKeyboard = null;
  const cleanup = () => {
    if (closed) return;
    closed = true;
    if (detachKeyboard) {
      detachKeyboard();
      detachKeyboard = null;
    }
    root.remove();
  };

  const focusFrameA = () => {
    try {
      if (frameA && typeof frameA.focus === "function") frameA.focus();
    } catch {}
    try {
      if (frameA?.contentWindow && typeof frameA.contentWindow.focus === "function") {
        frameA.contentWindow.focus();
      }
    } catch {}
  };

  const button = (parent, label, action, opts = {}) => {
    const b = add(parent, "button", label);
    b.type = "button";
    b.onclick = async () => {
      if (closed || controls.disabled) return;
      controls.disabled = true;
      message.textContent = label + "…";
      let ok = false;
      try {
        message.textContent = (await action(b)) || "Ready";
        ok = true;
      } catch (e) {
        message.textContent = e.message;
      } finally {
        controls.disabled = false;
        if (opts.blurAfter) {
          try {
            b.blur?.();
          } catch {}
        }
        if (ok && opts.focusFrameAfter && !closed) {
          focusFrameA();
        }
      }
    };
    return b;
  };

  let s;
  try {
    s = await ctx.get("/api/status");
  } catch (e) {
    message.textContent = e.message;
    return cleanup;
  }
  if (closed || !root.isConnected) return cleanup;

  const a = Boolean(s.sylph_enabled);
  const b = Boolean(s.sylph_compare_enabled);
  const cmpCfg = buildCompareSources(s);
  const multiRegion = cmpCfg.configured.length >= 2;
  if (!a && !b && !multiRegion) {
    message.textContent = "No Sylph targets configured. Start Studio with --sylph-url.";
    return cleanup;
  }

  const viewers = add(root, "div");
  viewers.className = "ide-play-views";
  controls.before(viewers);

  function addView(id, title, customSrc = null) {
    const pane = add(viewers, "section");
    const heading = add(pane, "h3", title);
    const frame = add(pane, "iframe");
    frame.title = title;
    frame.src =
      customSrc || "/embed/sylph-" + id + "/?view=play&embed=1" + (id === "b" ? "&muted=1" : "");
    if (id === "a") frameA = frame;
    if (id === "b") frameB = frame;
    return { pane, heading, frame };
  }
  let headingA = null;
  let headingB = null;
  let sourceKeyA = cmpCfg.defaultA;
  let sourceKeyB = cmpCfg.defaultB;
  let audioMode = "a";
  let lockstepEnabled = false;
  let serverLockstepSupported = false;
  const findSource = (key) => cmpCfg.sources.find((x) => x.key === key) || null;
  if (multiRegion) {
    const sa = findSource(sourceKeyA);
    const sb = findSource(sourceKeyB);
    headingA = addView("a", sa ? sa.label : "Region A", sa ? sa.embedUrl(false) : "about:blank").heading;
    headingB = addView("b", sb ? sb.label : "Region B", sb ? sb.embedUrl(true) : "about:blank").heading;
  } else {
    if (a) addView("a", "A · Primary");
    if (b) addView("b", "B · Compare (muted)");
  }
  if (frameA) {
    detachKeyboard = attachPlayKeyForwarding({
      root,
      getFrame: () => frameA,
      getExtraFrames: () =>
        multiRegion && lockstepEnabled && !serverLockstepSupported && frameB ? [frameB] : [],
      isClosed: () => closed,
    });
  }
  message.textContent = "Focus a player for live input. Targets run independently.";

  const syncFrame = (target = "a") => {
    const f = target === "b" ? frameB : frameA;
    try {
      if (f && f.contentWindow && typeof f.contentWindow.syncPlayControlFromServer === "function") {
        f.contentWindow.syncPlayControlFromServer();
      }
    } catch {}
  };
  const syncFrameA = () => syncFrame("a");

  let romAllowMismatch = null;
  const playBar = add(controls, "div");
  if (a) {
    button(
      playBar,
      "Resume A",
      async () => {
        const r = await ctx.post("/embed/sylph-a/api/play/control", { running: true });
        if (!r?.ok || !r.running) throw new Error(r?.error || "Resume not confirmed by Sylph");
        syncFrameA();
        return "Running A (frame " + (r.frame ?? "—") + ")";
      },
      { blurAfter: true, focusFrameAfter: true }
    );
    button(
      playBar,
      "Pause A",
      async () => {
        const r = await ctx.post("/embed/sylph-a/api/play/control", { running: false, p1_mask: 0 });
        if (!r?.ok || r.running) throw new Error(r?.error || "Pause not confirmed by Sylph");
        syncFrameA();
        return "Paused A (frame " + (r.frame ?? "—") + ")";
      },
      { blurAfter: true }
    );
    button(
      playBar,
      "Step 1f",
      async () => {
        const r = await ctx.post("/api/sylph/tool", { tool: "sylph_step", args: { frames: 1 } });
        syncFrameA();
        return "Stepped 1 frame on A (frame " + (r?.result?.frame ?? "—") + ")";
      },
      { blurAfter: true }
    );
  }
  if (a && b) {
    const syncAbBtn = button(
      playBar,
      "Sync A → B",
      async () => {
        const r = await postSylphSyncState((u, p) => ctx.post(u, p), "a", "b", {
          allowRomMismatch: romAllowMismatch ? Boolean(romAllowMismatch.checked) : true,
          alignPause: true,
        });
        syncFrame("a");
        syncFrame("b");
        return formatSyncStateStatus(r, "a", "b");
      },
      { blurAfter: true }
    );
    syncAbBtn.setAttribute("data-role", "sync-ab-btn");
    const syncBaBtn = button(
      playBar,
      "Sync B → A",
      async () => {
        const r = await postSylphSyncState((u, p) => ctx.post(u, p), "b", "a", {
          allowRomMismatch: romAllowMismatch ? Boolean(romAllowMismatch.checked) : true,
          alignPause: true,
        });
        syncFrame("a");
        syncFrame("b");
        return formatSyncStateStatus(r, "b", "a");
      },
      { blurAfter: true }
    );
    syncBaBtn.setAttribute("data-role", "sync-ba-btn");
  }

  if (a) {
    const hints = add(
      playBar,
      "span",
      "Space: Play/Pause · Hold Tab: 2× Fast-Forward · Backspace: Rewind · ESDF/Arrows + IJKL/A/;/V/N: Pad"
    );
    hints.className = "ide-play-shortcuts";
  }

  // Compact ROM Reload / Swap control strip
  const addOption = (sel, text, value) => {
    const opt = add(sel, "option", text);
    opt.value = value;
    return opt;
  };
  if (multiRegion) {
    const regStrip = add(controls, "div");
    regStrip.className = "ide-play-region-strip";
    const regTitle = add(regStrip, "span", "Regions");
    regTitle.className = "ide-play-strip-label";

    const selA = add(add(regStrip, "label", "Region A"), "select");
    selA.parentNode.className = "ide-play-inline-field";
    selA.setAttribute("data-role", "play-region-a");
    selA.setAttribute("aria-label", "Region A");
    const selB = add(add(regStrip, "label", "Region B"), "select");
    selB.parentNode.className = "ide-play-inline-field";
    selB.setAttribute("data-role", "play-region-b");
    selB.setAttribute("aria-label", "Region B");
    for (const src of cmpCfg.sources) {
      addOption(selA, src.label, src.key);
      addOption(selB, src.label, src.key);
    }
    selA.value = sourceKeyA;
    selB.value = sourceKeyB;

    const audioSel = add(add(regStrip, "label", "Audio"), "select");
    audioSel.parentNode.className = "ide-play-inline-field";
    audioSel.setAttribute("data-role", "play-region-audio");
    audioSel.setAttribute("aria-label", "Audio source");
    addOption(audioSel, "A", "a");
    addOption(audioSel, "B", "b");
    addOption(audioSel, "Mute", "mute");
    audioSel.value = audioMode;

    const lockWrap = add(regStrip, "label");
    lockWrap.className = "ide-play-check";
    const lockCb = add(lockWrap, "input");
    lockCb.type = "checkbox";
    lockCb.setAttribute("data-role", "play-lockstep-toggle");
    add(lockWrap, "span", "Lockstep");
    const lockBadge = add(regStrip, "span", "Checking…");
    lockBadge.className = "ide-play-badge";
    lockBadge.setAttribute("data-role", "play-lockstep-badge");

    const pairInput = add(regStrip, "input");
    pairInput.type = "text";
    pairInput.placeholder = "pair_slot";
    pairInput.setAttribute("aria-label", "Paired checkpoint slot");
    pairInput.setAttribute("data-role", "play-pair-slot");

    const applyRegions = () => {
      const sa = findSource(sourceKeyA);
      const sb = findSource(sourceKeyB);
      const muteA = audioMode !== "a";
      const muteB = audioMode !== "b";
      if (frameA) frameA.src = sa ? sa.embedUrl(muteA) : "about:blank";
      if (frameB) frameB.src = sb ? sb.embedUrl(muteB) : "about:blank";
      if (headingA) headingA.textContent = sa ? sa.label + (muteA ? " (muted)" : "") : "Region A";
      if (headingB) headingB.textContent = sb ? sb.label + (muteB ? " (muted)" : "") : "Region B";
    };
    selA.onchange = () => {
      sourceKeyA = selA.value;
      applyRegions();
    };
    selB.onchange = () => {
      sourceKeyB = selB.value;
      applyRegions();
    };
    audioSel.onchange = () => {
      audioMode = audioSel.value;
      applyRegions();
    };
    lockCb.onchange = async () => {
      const next = Boolean(lockCb.checked);
      lockstepEnabled = next;
      const sa = findSource(sourceKeyA);
      const sb = findSource(sourceKeyB);
      if (
        serverLockstepSupported &&
        sa?.kind === "region" &&
        sb?.kind === "region" &&
        sa.sylphMode === "shared" &&
        sb.sylphMode === "shared"
      ) {
        try {
          const r = await ctx.post("/api/sylph/lockstep", {
            enabled: next,
            members: [sa.sylphRegion, sb.sylphRegion],
            broadcast_input: next,
          });
          if (r?.supported === false) {
            serverLockstepSupported = false;
            lockBadge.textContent = next ? "Mirror" : "Off";
          } else {
            lockBadge.textContent = next ? "Server Lockstep" : "Off";
          }
          message.textContent = next ? "Lockstep enabled" : "Lockstep disabled";
          return;
        } catch (e) {
          message.textContent = e.message;
        }
      }
      lockBadge.textContent = next ? "Mirror" : "Off";
      message.textContent = next
        ? "Client-side lockstep mirroring enabled (use A/B Compare for mirrored input)"
        : "Lockstep disabled";
    };

    button(regStrip, "Save Pair", async () => {
      const r = await saveOrLoadPair({
        post: (u, p) => ctx.post(u, p),
        op: "save",
        slot: pairInput.value,
        sourceA: findSource(sourceKeyA),
        sourceB: findSource(sourceKeyB),
        serverSupported: serverLockstepSupported && Boolean(s.safe_sylph_tools?.includes("sylph_lockstep")),
      });
      return `Saved pair "${r.slot}" (${r.mode})`;
    });
    button(regStrip, "Load Pair", async () => {
      const r = await saveOrLoadPair({
        post: (u, p) => ctx.post(u, p),
        op: "load",
        slot: pairInput.value,
        sourceA: findSource(sourceKeyA),
        sourceB: findSource(sourceKeyB),
        serverSupported: serverLockstepSupported && Boolean(s.safe_sylph_tools?.includes("sylph_lockstep")),
      });
      syncFrame("a");
      syncFrame("b");
      return `Loaded pair "${r.slot}" (${r.mode})`;
    });
    button(regStrip, "Diff Screen", async () => {
      if (!s.safe_sylph_tools?.includes("sylph_lockstep")) {
        throw new Error("sylph_lockstep tool is not enabled");
      }
      const r = await ctx.post("/api/sylph/tool", {
        tool: "sylph_lockstep",
        args: { op: "diff", mode: "screen" },
      });
      const text = formatLockstepDiff(r);
      lockBadge.textContent = text;
      return text;
    });

    ctx
      .get("/api/sylph/lockstep")
      .then((ls) => {
        if (closed) return;
        serverLockstepSupported = Boolean(ls && ls.supported !== false && ls.ok !== false);
        if (serverLockstepSupported && ls.enabled) {
          lockstepEnabled = true;
          lockCb.checked = true;
          lockBadge.textContent = "Server Lockstep";
        } else {
          lockBadge.textContent = serverLockstepSupported ? "Ready" : "Mirror";
        }
      })
      .catch(() => {
        if (!closed) {
          serverLockstepSupported = false;
          lockBadge.textContent = "Mirror";
        }
      });
  }
  const romStrip = add(controls, "div");
  romStrip.className = "ide-play-rom-strip";
  const romTitle = add(romStrip, "span", "ROM");
  romTitle.className = "ide-play-strip-label";

  let romTargetSelect = null;
  if (a && b) {
    const targetWrap = add(romStrip, "label", "Target");
    targetWrap.className = "ide-play-inline-field";
    romTargetSelect = add(targetWrap, "select");
    romTargetSelect.setAttribute("data-role", "rom-target");
    romTargetSelect.setAttribute("aria-label", "ROM target");
    addOption(romTargetSelect, "A · Primary", "a");
    addOption(romTargetSelect, "B · Compare", "b");
    romTargetSelect.value = "a";
  }
  const selectedRomTarget = () => {
    if (romTargetSelect) return romTargetSelect.value || "a";
    return a ? "a" : "b";
  };

  const modeWrap = add(romStrip, "label", "Mode");
  modeWrap.className = "ide-play-inline-field";
  const romMode = add(modeWrap, "select");
  romMode.setAttribute("data-role", "rom-mode");
  romMode.setAttribute("aria-label", "Reload mode");
  addOption(romMode, "Keep state", "keep_state");
  addOption(romMode, "Load state", "load_state");
  addOption(romMode, "Cold boot", "cold_boot");
  romMode.value = "keep_state";

  let slotBWrap = null;
  let slotBSelect = null;
  let refreshSlotsA = null;
  let slotsA = null;
  const canState = Boolean(s.safe_sylph_tools?.includes("sylph_state"));
  const listSlotsFor = async (target) => {
    const r = await ctx.post(sylphToolEndpoint(target), {
      tool: "sylph_state",
      args: { op: "list" },
    });
    if (!r.ok || !r.result || !Array.isArray(r.result.slots)) {
      throw new Error(r.error || "Slot listing unavailable");
    }
    return r.result.slots;
  };
  let refreshSlotsB = null;
  if (b && canState) {
    slotBWrap = add(romStrip, "label", "Slot B");
    slotBWrap.className = "ide-play-inline-field ide-play-slot-b hidden";
    slotBSelect = add(slotBWrap, "select");
    slotBSelect.setAttribute("data-role", "rom-slot-b");
    slotBSelect.setAttribute("aria-label", "Target B checkpoint slot");
    refreshSlotsB = async (selected = slotBSelect.value) => {
      const list = await listSlotsFor("b");
      slotBSelect.replaceChildren();
      for (const x of list) {
        addOption(slotBSelect, x.slot + " · frame " + x.frame, x.slot);
      }
      if (list.some((x) => x.slot === selected)) slotBSelect.value = selected;
      else slotBSelect.value = list[0]?.slot || "";
      return list.length + " checkpoints";
    };
  }

  const updateSlotBVisibility = () => {
    if (!slotBWrap) return;
    const show = selectedRomTarget() === "b" && romMode.value === "load_state";
    slotBWrap.classList.toggle("hidden", !show);
    if (show && refreshSlotsB) {
      refreshSlotsB().catch(() => {});
    }
  };
  romMode.onchange = updateSlotBVisibility;
  if (romTargetSelect) romTargetSelect.onchange = updateSlotBVisibility;

  const romMismatchWrap = add(romStrip, "label");
  romMismatchWrap.className = "ide-play-check";
  romAllowMismatch = add(romMismatchWrap, "input");
  romAllowMismatch.type = "checkbox";
  romAllowMismatch.checked = true;
  romAllowMismatch.setAttribute("data-role", "rom-allow-mismatch");
  add(romMismatchWrap, "span", "Allow ROM mismatch (size/mapper)");

  const resolveRomSlot = (target, mode) => {
    if (mode !== "load_state") return "";
    const slot = target === "b" ? slotBSelect?.value || "" : slotsA?.value || "";
    if (!String(slot).trim()) {
      throw new Error("Select a checkpoint slot for Load state");
    }
    return String(slot).trim();
  };

  const refreshAfterSwap = async (target) => {
    syncFrame(target);
    if (target === "a" && refreshSlotsA) {
      await refreshSlotsA().catch(() => {});
    } else if (target === "b" && refreshSlotsB && romMode.value === "load_state") {
      await refreshSlotsB().catch(() => {});
    }
  };

  const reloadBtn = button(
    romStrip,
    "Reload ROM",
    async () => {
      const target = selectedRomTarget();
      const mode = romMode.value || "keep_state";
      const slot = resolveRomSlot(target, mode);
      const payload = {
        source: "current",
        mode,
        allow_rom_mismatch: Boolean(romAllowMismatch.checked),
      };
      if (mode === "load_state") payload.slot = slot;
      const r = await ctx.post(romSwapEndpoint(target), payload);
      if (r?.ok === false) throw new Error(r.error || "ROM reload failed");
      await refreshAfterSwap(target);
      return formatRomSwapStatus(r, mode);
    },
    { blurAfter: true }
  );
  reloadBtn.setAttribute("data-role", "rom-reload-btn");

  if (s.pack_reload_enabled) {
    const packBtn = button(
      romStrip,
      "Pack & Reload",
      async () => {
        const target = selectedRomTarget();
        const mode = romMode.value || "keep_state";
        const slot = resolveRomSlot(target, mode);
        const payload = {
          target,
          expand_4m: false,
          mode,
          allow_rom_mismatch: Boolean(romAllowMismatch.checked),
        };
        if (mode === "load_state") payload.slot = slot;
        const r = await ctx.post("/api/pack-and-reload", payload);
        if (!r.reloaded || r.reload_error) {
          throw new Error(r.reload_error || "Reload not confirmed");
        }
        await refreshAfterSwap(target);
        if (r.rom_name || r.frame != null) {
          return formatRomSwapStatus(r, mode);
        }
        return "Reload acknowledged by " + target.toUpperCase();
      },
      { blurAfter: true }
    );
    packBtn.setAttribute("data-role", "rom-pack-reload-btn");
  }

  const romFileInput = add(romStrip, "input");
  romFileInput.type = "file";
  romFileInput.accept = ".sfc,.smc,.bps,.ips";
  romFileInput.className = "ide-play-file-input";
  romFileInput.setAttribute("data-role", "rom-file-input");
  romFileInput.setAttribute("aria-label", "Choose .sfc, .smc, .bps, or .ips file");
  romFileInput.hidden = true;
  romFileInput.tabIndex = -1;

  const swapBtn = add(romStrip, "button", "Swap ROM/Patch…");
  swapBtn.type = "button";
  swapBtn.setAttribute("data-role", "rom-swap-btn");
  swapBtn.onclick = () => {
    if (closed || controls.disabled) return;
    const target = selectedRomTarget();
    const mode = romMode.value || "keep_state";
    try {
      resolveRomSlot(target, mode);
    } catch (e) {
      message.textContent = e.message;
      swapBtn.blur?.();
      return;
    }
    romFileInput.click?.();
    swapBtn.blur?.();
  };

  romFileInput.onchange = async () => {
    const file = romFileInput.files?.[0];
    romFileInput.value = "";
    if (!file || closed || controls.disabled) return;
    const target = selectedRomTarget();
    const mode = romMode.value || "keep_state";
    controls.disabled = true;
    message.textContent = "Swapping " + (file.name || "ROM") + "…";
    try {
      const slot = resolveRomSlot(target, mode);
      const r = await postRomBinarySwap(target, file, {
        mode,
        slot,
        allowRomMismatch: Boolean(romAllowMismatch.checked),
      });
      await refreshAfterSwap(target);
      message.textContent = formatRomSwapStatus(r, mode);
    } catch (e) {
      message.textContent = e.message;
    } finally {
      controls.disabled = false;
      romFileInput.value = "";
    }
  };

  if (!s.pack_reload_enabled) {
    add(controls, "p", "Workspace hot reload is not advertised by this provider.");
  }

  if (!a || !canState) {
    add(controls, "p", "Checkpoints and replay tests require primary Sylph state access.");
    return cleanup;
  }

  const stateOp = async (op, slot, extra = {}) => {
    const args = slot != null ? { op, slot, ...extra } : { op, ...extra };
    const r = await ctx.post("/api/sylph/tool", { tool: "sylph_state", args });
    if (!r.ok || !r.result) throw new Error(r.error || "State operation failed");
    return r.result;
  };

  const field = (parent, label, tag = "input") => add(add(parent, "label", label), tag);

  add(controls, "h3", "A · Named Checkpoints");
  const bar = add(controls, "div");
  const name = field(bar, "New slot");
  const slots = field(bar, "Saved slot", "select");
  slots.setAttribute("data-role", "checkpoint-slot-select");
  slotsA = slots;
  const mismatchLabel = add(bar, "label", "Allow ROM mismatch (expanded ROM, SRAM-compatible)");
  const allowMismatch = add(mismatchLabel, "input");
  allowMismatch.type = "checkbox";
  allowMismatch.checked = false;
  allowMismatch.setAttribute("data-role", "replay-allow-mismatch");

  async function refresh(selected = slots.value) {
    const r = await stateOp("list");
    if (!Array.isArray(r.slots)) throw new Error("Slot listing unavailable");
    slots.replaceChildren();
    for (const x of r.slots) {
      addOption(slots, x.slot + " · frame " + x.frame, x.slot);
    }
    if (r.slots.some((x) => x.slot === selected)) slots.value = selected;
    else slots.value = r.slots[0]?.slot || "";
    return r.slots.length + " checkpoints";
  }
  refreshSlotsA = refresh;

  button(bar, "Refresh", () => refresh());
  button(bar, "Save", async () => {
    const slot = name.value.trim();
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(slot)) {
      throw new Error("Use 1–64 letters, digits, _ or -");
    }
    await refresh();
    if ([...slots.options].some((o) => o.value === slot)) {
      throw new Error("Choose a new slot name");
    }
    if (closed) return;
    if ((await stateOp("save", slot)).saved_slot !== slot) {
      throw new Error("Save not confirmed");
    }
    await refresh(slot);
    name.value = "";
    return "Saved " + slot;
  });
  button(bar, "Restore", async () => {
    const slot = slots.value;
    if (!slot) throw new Error("Select a checkpoint");
    if (!confirm("Replace current A state with " + slot + "?")) return "Cancelled";
    const extra = allowMismatch.checked ? { allow_rom_mismatch: true } : {};
    if ((await stateOp("load", slot, extra)).loaded_slot !== slot) {
      throw new Error("Restore not confirmed");
    }
    syncFrameA();
    return "Restored " + slot + " (paused — click Resume A to continue playing)";
  });

  let loadReplays = null;
  if (s.safe_sylph_tools.includes("sylph_sim")) {
    const key = JSON.stringify([s.plugin_id, s.project_dir, s.sylph_url]);
    if (!suites.has(key)) suites.set(key, { cases: [], history: [] });
    const { cases, history } = suites.get(key);
    let replayPersisted = false;
    let replayRevision = "";

    const makeCaseId = (rawTitle) => {
      const cleaned = String(rawTitle || "")
        .trim()
        .replace(/[/\\\x00-\x1F\x7F]+/g, "_");
      return cleaned && cleaned !== "." && cleaned !== ".." ? cleaned : "case_" + Date.now();
    };
    const normalizeCase = (c) => ({
      id: c.id || makeCaseId(c.title),
      title: c.title,
      slot: c.slot,
      timeline: c.timeline,
      expected: c.expected,
      allowRomMismatch: Boolean(c.allowRomMismatch),
    });

    add(controls, "h3", "Isolated Replay Tests · A (never commits)");
    const replayNote = add(
      controls,
      "p",
      "Capture from a named checkpoint before editing. Runs compare start hash → frames → end hash on isolated branches (commit=none)."
    );
    const row = add(controls, "div");
    const title = field(row, "Test name");
    const input = field(row, "Timeline");
    input.placeholder = "A*4, -*30";
    const list = add(controls, "section");
    const histHeader = add(controls, "div");
    add(histHeader, "h3", "Recent results");
    const log = add(controls, "ol");
    let clearHistoryBtn = null;

    const simulate = (t) =>
      runIsolatedReplay((url, body) => ctx.post(url, body), t.slot, t.timeline, allowMismatch.checked);

    function draw() {
      list.replaceChildren();
      log.replaceChildren();
      for (const t of cases) {
        const item = add(list, "article");
        add(item, "strong", t.title + " · " + t.slot + " · " + t.timeline);
        add(item, "code", t.expected);
        button(item, "Run", () => run([t]));
        button(item, "Remove", async () => {
          if (replayPersisted) {
            await persistReplay({ deleteCase: t.id });
            return "Removed " + t.title;
          }
          const idx = cases.indexOf(t);
          if (idx >= 0) cases.splice(idx, 1);
          draw();
          return "Removed " + t.title;
        });
      }
      for (const h of history) {
        const li = add(log, "li", h.status + " · " + (h.text || h.actual || ""));
        li.dataset.status = h.status;
      }
      if (clearHistoryBtn) {
        clearHistoryBtn.disabled = history.length === 0;
      }
    }

    const applySnapshot = (snap) => {
      if (closed) return;
      replayPersisted = true;
      replayRevision = snap.revision;
      cases.splice(0, cases.length, ...snap.cases.map(normalizeCase));
      history.splice(0, history.length, ...snap.history.slice(0, 200));
      replayNote.textContent =
        "Capture from a named checkpoint before editing. Saved under .sozo/replays/ (isolated branches, commit=none).";
      draw();
    };

    loadReplays = async () => {
      try {
        const snap = await ctx.get("/api/replays");
        if (
          snap &&
          typeof snap.revision === "string" &&
          Array.isArray(snap.cases) &&
          Array.isArray(snap.history)
        ) {
          applySnapshot(snap);
        }
      } catch {
        // Offline or server without /api/replays: retain in-memory fallback.
        replayPersisted = false;
      }
    };

    const persistReplay = async (mutation) => {
      try {
        const snap = await ctx.post("/api/replays", { revision: replayRevision, ...mutation });
        applySnapshot(snap);
      } catch (e) {
        if (e?.status === 409) {
          const cur = e.payload?.current;
          if (cur && typeof cur.revision === "string" && Array.isArray(cur.cases) && Array.isArray(cur.history)) {
            applySnapshot(cur);
          } else {
            await loadReplays();
          }
          throw new Error("Replay suite changed elsewhere; reloaded latest snapshot — please retry.");
        }
        throw e;
      }
    };

    async function run(group) {
      let passed = 0;
      const newEntries = [];
      for (const t of group) {
        if (closed) break;
        let actual;
        let status;
        try {
          actual = await simulate(t);
          status = actual === t.expected ? "PASS" : "FAIL";
        } catch (e) {
          actual = e.message;
          status = "ERROR";
        }
        if (status === "PASS") passed++;
        const entry = {
          caseId: t.id,
          title: t.title,
          slot: t.slot,
          timeline: t.timeline,
          expected: t.expected,
          actual,
          status,
          timestamp: new Date().toISOString(),
          text:
            new Date().toLocaleTimeString() +
            " · " +
            t.title +
            " · " +
            t.slot +
            " · " +
            t.timeline +
            "\nExpected: " +
            t.expected +
            "\nActual: " +
            actual,
        };
        newEntries.unshift(entry);
        history.unshift(entry);
        history.splice(200);
        draw();
      }
      if (replayPersisted && newEntries.length && !closed) {
        try {
          await persistReplay({ appendHistory: newEntries.slice(0, 50) });
        } catch (e) {
          return passed + " / " + group.length + " passed (" + e.message + ")";
        }
      }
      return passed + " / " + group.length + " passed";
    }

    button(row, "Capture baseline", async () => {
      const cleanTitle = title.value.trim();
      const t = {
        id: makeCaseId(cleanTitle),
        title: cleanTitle,
        timeline: input.value.trim(),
        slot: slots.value,
        allowRomMismatch: Boolean(allowMismatch.checked),
      };
      if (!t.slot || !t.title || !t.timeline) {
        throw new Error("Choose a slot and enter a test name and timeline");
      }
      if (cases.some((x) => x.title === t.title || x.id === t.id)) {
        throw new Error("Choose a unique test name");
      }
      t.expected = await simulate(t);
      if (!closed) {
        if (replayPersisted) {
          await persistReplay({ case: t });
        } else {
          cases.push(t);
          draw();
        }
      }
      return "Baseline captured; run to verify";
    });
    button(row, "Run all", () => (cases.length ? run([...cases]) : "Capture a baseline first"));
    clearHistoryBtn = button(histHeader, "Clear history", async () => {
      if (!history.length) return "History already empty";
      if (replayPersisted) {
        await persistReplay({ clearHistory: true });
      } else {
        history.length = 0;
        draw();
      }
      return "Cleared run history";
    });
    clearHistoryBtn.setAttribute("data-role", "replay-clear-history");
    draw();
  } else {
    add(controls, "p", "Replay simulation is unavailable.");
  }

  controls.disabled = true;
  try {
    await refresh();
    if (loadReplays) {
      await loadReplays();
    }
  } catch (e) {
    message.textContent = e.message;
  } finally {
    controls.disabled = false;
  }
  return cleanup;
}
