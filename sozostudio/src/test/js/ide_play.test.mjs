import assert from "node:assert/strict";
import test from "node:test";
import {
  PLAY_FORWARDED_CODES,
  MAX_ROM_UPLOAD_BYTES,
  MAX_PATCH_UPLOAD_BYTES,
  buildSylphKeyMessage,
  isEditableOrProtectedTarget,
  safeTargetOrigin,
  formatRomSwapStatus,
  sanitizeRomHeaderName,
  postRomBinarySwap,
  mountPlay,
} from "../../main/resources/sozo/sozostudio/web/ide/play.js";

class MockClassList {
  constructor(initial = []) {
    this.set = new Set(initial);
  }
  add(...names) {
    for (const n of names) this.set.add(n);
  }
  remove(...names) {
    for (const n of names) this.set.delete(n);
  }
  contains(name) {
    return this.set.has(name);
  }
  toggle(name, force) {
    if (force === undefined) {
      if (this.set.has(name)) {
        this.set.delete(name);
        return false;
      }
      this.set.add(name);
      return true;
    }
    if (force) this.set.add(name);
    else this.set.delete(name);
    return Boolean(force);
  }
}

class MockElement {
  constructor(tagName = "DIV", opts = {}) {
    this.tagName = tagName.toUpperCase();
    this.id = opts.id || "";
    this.children = [];
    this.parentNode = null;
    this.attrs = new Map(Object.entries(opts.attrs || {}));
    this.classList = new MockClassList(opts.classes || []);
    this.isContentEditable = Boolean(opts.isContentEditable);
    this.textContent = "";
    this.disabled = false;
    this.focused = 0;
    this.blurred = 0;
    this.removed = false;
    this.isConnected = opts.isConnected ?? false;
    this.style = { setProperty(k, v) { this[k] = v; } };
    this.dataset = {};
    this.listeners = new Map();
    if (this.tagName === "IFRAME") {
      this.posted = [];
      this.contentWindow = {
        focused: 0,
        synced: 0,
        focus() {
          this.focused++;
        },
        syncPlayControlFromServer() {
          this.synced++;
        },
        postMessage: (msg, targetOrigin) => {
          this.posted.push({ msg, targetOrigin });
        },
      };
    }
  }
  set className(value) {
    this.classList = new MockClassList(String(value || "").split(/\s+/).filter(Boolean));
  }
  get className() {
    return [...this.classList.set].join(" ");
  }
  setConnectedRecursive(val) {
    this.isConnected = val;
    for (const c of this.children) c.setConnectedRecursive(val);
  }
  append(...nodes) {
    for (const n of nodes) {
      n.parentNode = this;
      this.children.push(n);
      n.setConnectedRecursive(this.isConnected);
    }
  }
  before(node) {
    if (!this.parentNode) return;
    if (node.parentNode) {
      const oldIdx = node.parentNode.children.indexOf(node);
      if (oldIdx >= 0) node.parentNode.children.splice(oldIdx, 1);
    }
    const idx = this.parentNode.children.indexOf(this);
    node.parentNode = this.parentNode;
    this.parentNode.children.splice(idx >= 0 ? idx : 0, 0, node);
    node.setConnectedRecursive(this.parentNode.isConnected);
  }
  replaceChildren(...nodes) {
    for (const c of this.children) {
      c.parentNode = null;
      c.setConnectedRecursive(false);
    }
    this.children = [];
    this.append(...nodes);
  }
  remove() {
    this.removed = true;
    if (this.parentNode) {
      const idx = this.parentNode.children.indexOf(this);
      if (idx >= 0) this.parentNode.children.splice(idx, 1);
      this.parentNode = null;
    }
    this.setConnectedRecursive(false);
  }
  setAttribute(k, v) {
    this.attrs.set(k, String(v));
  }
  getAttribute(k) {
    return this.attrs.has(k) ? this.attrs.get(k) : null;
  }
  focus() {
    this.focused++;
  }
  blur() {
    this.blurred++;
  }
  matches(selector) {
    const parts = selector.split(",").map((s) => s.trim());
    for (const part of parts) {
      if (part.startsWith(".")) {
        if (this.classList.contains(part.slice(1))) return true;
      } else if (part.startsWith("[")) {
        const m = /^\[([^=\]]+)(?:="([^"]*)")?\]$/.exec(part);
        if (m) {
          const [, attr, expected] = m;
          if (attr === "contenteditable") {
            const val = this.getAttribute("contenteditable");
            if (this.isContentEditable && (expected === "" || expected === "true")) return true;
            if (val !== null && (expected === undefined || val === expected)) return true;
          } else {
            const val = this.getAttribute(attr);
            if (val !== null && (expected === undefined || val === expected)) return true;
          }
        }
      } else if (this.tagName === part.toUpperCase()) {
        return true;
      }
    }
    return false;
  }
  closest(selector) {
    let cur = this;
    while (cur) {
      if (cur.matches(selector)) return cur;
      cur = cur.parentNode;
    }
    return null;
  }
  findAll(predicate, acc = []) {
    if (predicate(this)) acc.push(this);
    for (const c of this.children) c.findAll(predicate, acc);
    return acc;
  }
}

function makeEventTarget() {
  const entries = [];
  return {
    entries,
    addEventListener(type, fn, capture = false) {
      entries.push({ type, fn, capture: Boolean(capture) });
    },
    removeEventListener(type, fn, capture = false) {
      const cap = Boolean(capture);
      const idx = entries.findIndex((e) => e.type === type && e.fn === fn && e.capture === cap);
      if (idx >= 0) entries.splice(idx, 1);
    },
    dispatch(type, ev = {}) {
      for (const e of [...entries]) {
        if (e.type === type) e.fn(ev);
      }
    },
  };
}

function setupPlayEnv(t, opts = {}) {
  const origin = "origin" in opts ? opts.origin : "http://127.0.0.1:9998";
  const panelActive = "panelActive" in opts ? opts.panelActive : true;
  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const prevLoc = globalThis.location;
  const prevOption = globalThis.Option;

  const winTarget = makeEventTarget();
  const docTarget = makeEventTarget();
  const panel = new MockElement("section", {
    id: "ws-play",
    classes: panelActive ? ["ide-ws-panel", "active"] : ["ide-ws-panel"],
    isConnected: true,
  });
  const container = new MockElement("div", { id: "ws-play-mount", isConnected: true });
  panel.append(container);

  const mockWindow = {
    ...winTarget,
    location: origin === undefined ? undefined : { origin },
  };
  const mockDocument = {
    ...docTarget,
    hidden: false,
    visibilityState: "visible",
    createElement: (tag) => new MockElement(tag),
  };

  globalThis.window = mockWindow;
  globalThis.document = mockDocument;
  if (origin === undefined) {
    delete globalThis.location;
  } else {
    globalThis.location = { origin };
  }
  globalThis.Option = class Option {
    constructor(text, value) {
      this.text = text;
      this.value = value;
    }
  };

  t.after(() => {
    globalThis.document = prevDoc;
    globalThis.window = prevWin;
    globalThis.location = prevLoc;
    globalThis.Option = prevOption;
  });

  return { panel, container, mockWindow, mockDocument };
}

function keyEvent(code, extra = {}) {
  const ev = {
    code,
    repeat: false,
    ctrlKey: false,
    metaKey: false,
    altKey: false,
    defaultPrevented: false,
    target: new MockElement("div"),
    ...extra,
  };
  ev.preventDefault = () => {
    ev.defaultPrevented = true;
  };
  return ev;
}

test("safeTargetOrigin returns valid location.origin and falls back to *", () => {
  assert.equal(safeTargetOrigin({ origin: "http://127.0.0.1:9998" }), "http://127.0.0.1:9998");
  assert.equal(safeTargetOrigin({ origin: "https://studio.example.org" }), "https://studio.example.org");
  assert.equal(safeTargetOrigin({ origin: "null" }), "*");
  assert.equal(safeTargetOrigin({ origin: "" }), "*");
  assert.equal(safeTargetOrigin(undefined), "*");
});

test("buildSylphKeyMessage formats Space/Backspace/SNES with repeat and Tab without repeat", () => {
  assert.deepEqual(buildSylphKeyMessage("Space", true, false), {
    type: "sylph:key",
    code: "Space",
    down: true,
    repeat: false,
  });
  assert.deepEqual(buildSylphKeyMessage("Space", true, true), {
    type: "sylph:key",
    code: "Space",
    down: true,
    repeat: true,
  });
  assert.deepEqual(buildSylphKeyMessage("Tab", true, true), {
    type: "sylph:key",
    code: "Tab",
    down: true,
  });
  assert.equal("repeat" in buildSylphKeyMessage("Tab", false, true), false);
  assert.deepEqual(buildSylphKeyMessage("Backspace", true, true), {
    type: "sylph:key",
    code: "Backspace",
    down: true,
    repeat: true,
  });
});

test("mountPlay forwards Space, Tab, Backspace, and all SNES keys in capture phase with preventDefault", async (t) => {
  const { container, mockWindow } = setupPlayEnv(t, { origin: "http://127.0.0.1:9998" });
  const ctx = {
    get: async () => ({ sylph_enabled: true, sylph_compare_enabled: false, safe_sylph_tools: [] }),
    post: async () => ({ ok: true }),
  };

  const cleanup = await mountPlay(container, ctx);
  const frames = container.findAll((el) => el.tagName === "IFRAME");
  assert.equal(frames.length, 1);
  const frameA = frames[0];

  // Verify capture-phase registration for keydown and keyup
  const kdEntry = mockWindow.entries.find((e) => e.type === "keydown");
  const kuEntry = mockWindow.entries.find((e) => e.type === "keyup");
  assert.equal(kdEntry?.capture, true);
  assert.equal(kuEntry?.capture, true);

  // Verify shortcut hint is documented in Play bar
  const hint = container.findAll((el) => el.classList.contains("ide-play-shortcuts"))[0];
  assert.ok(hint);
  assert.match(hint.textContent, /Space: Play\/Pause/);
  assert.match(hint.textContent, /Hold Tab: 2× Fast-Forward/);
  assert.match(hint.textContent, /Backspace: Rewind/);

  const expectedCodes = [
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
  ];
  assert.equal(PLAY_FORWARDED_CODES.size, expectedCodes.length);

  for (const code of expectedCodes) {
    frameA.posted.length = 0;
    const downEv = keyEvent(code, { repeat: code === "Space" || code === "Backspace" || code === "KeyE" });
    mockWindow.dispatch("keydown", downEv);
    assert.equal(downEv.defaultPrevented, true, `keydown ${code} should preventDefault`);
    assert.equal(frameA.posted.length, 1);
    assert.equal(frameA.posted[0].targetOrigin, "http://127.0.0.1:9998");
    if (code === "Tab") {
      assert.deepEqual(frameA.posted[0].msg, { type: "sylph:key", code: "Tab", down: true });
    } else {
      assert.deepEqual(frameA.posted[0].msg, {
        type: "sylph:key",
        code,
        down: true,
        repeat: Boolean(downEv.repeat),
      });
    }

    const upEv = keyEvent(code);
    mockWindow.dispatch("keyup", upEv);
    assert.equal(upEv.defaultPrevented, true, `keyup ${code} should preventDefault`);
    assert.equal(frameA.posted.length, 2);
    if (code === "Tab") {
      assert.deepEqual(frameA.posted[1].msg, { type: "sylph:key", code: "Tab", down: false });
    } else {
      assert.deepEqual(frameA.posted[1].msg, {
        type: "sylph:key",
        code,
        down: false,
        repeat: false,
      });
    }
  }

  // Track held key so keyup still releases even after focus shifts into an <input>
  frameA.posted.length = 0;
  const tabDown = keyEvent("Tab");
  mockWindow.dispatch("keydown", tabDown);
  assert.equal(tabDown.defaultPrevented, true);
  const inputEl = new MockElement("input");
  const tabUpInInput = keyEvent("Tab", { target: inputEl });
  mockWindow.dispatch("keyup", tabUpInInput);
  assert.equal(tabUpInInput.defaultPrevented, true);
  assert.deepEqual(
    frameA.posted.map((p) => p.msg),
    [
      { type: "sylph:key", code: "Tab", down: true },
      { type: "sylph:key", code: "Tab", down: false },
    ]
  );

  cleanup();
});

test("mountPlay skips editable inputs, modifiers, defaultPrevented, protected roles, and hidden panels", async (t) => {
  const { panel, container, mockWindow } = setupPlayEnv(t);
  const ctx = {
    get: async () => ({ sylph_enabled: true, safe_sylph_tools: [] }),
    post: async () => ({ ok: true }),
  };

  const cleanup = await mountPlay(container, ctx);
  const frameA = container.findAll((el) => el.tagName === "IFRAME")[0];

  const makeNestedInRole = (role) => {
    const ancestor = new MockElement("div", { attrs: { role } });
    const child = new MockElement("div");
    ancestor.append(child);
    return child;
  };

  const ignoredTargets = [
    new MockElement("input"),
    new MockElement("textarea"),
    new MockElement("select"),
    new MockElement("div", { isContentEditable: true }),
    makeNestedInRole("tree"),
    makeNestedInRole("tablist"),
    makeNestedInRole("dialog"),
    makeNestedInRole("listbox"),
  ];

  for (const target of ignoredTargets) {
    const ev = keyEvent("Space", { target });
    mockWindow.dispatch("keydown", ev);
    assert.equal(ev.defaultPrevented, false);
    assert.equal(frameA.posted.length, 0);
  }

  // Modifiers & defaultPrevented & non-game keys
  for (const extra of [
    { ctrlKey: true },
    { metaKey: true },
    { altKey: true },
    { defaultPrevented: true },
  ]) {
    const ev = keyEvent("Space", extra);
    mockWindow.dispatch("keydown", ev);
    assert.equal(frameA.posted.length, 0);
  }
  const unmapped = keyEvent("KeyQ");
  mockWindow.dispatch("keydown", unmapped);
  assert.equal(unmapped.defaultPrevented, false);
  assert.equal(frameA.posted.length, 0);

  // Hidden .ide-ws-panel skips forwarding
  panel.classList.remove("active");
  const hiddenEv = keyEvent("Space");
  mockWindow.dispatch("keydown", hiddenEv);
  assert.equal(hiddenEv.defaultPrevented, false);
  assert.equal(frameA.posted.length, 0);

  // Re-activating panel restores forwarding
  panel.classList.add("active");
  const activeEv = keyEvent("Space");
  mockWindow.dispatch("keydown", activeEv);
  assert.equal(activeEv.defaultPrevented, true);
  assert.equal(frameA.posted.length, 1);

  // Guard tiny mock objects without closest/getAttribute
  assert.equal(isEditableOrProtectedTarget({ tagName: "INPUT" }), true);
  assert.equal(isEditableOrProtectedTarget({ tagName: "DIV", role: "dialog" }), true);
  assert.equal(isEditableOrProtectedTarget({ tagName: "BUTTON" }), false);

  cleanup();
});

test("blur, visibilitychange(hidden), and cleanup send sylph:release and unregister all listeners", async (t) => {
  const { container, mockWindow, mockDocument } = setupPlayEnv(t, { origin: undefined });
  const ctx = {
    get: async () => ({ sylph_enabled: true, safe_sylph_tools: [] }),
    post: async () => ({ ok: true }),
  };

  const cleanup = await mountPlay(container, ctx);
  const frameA = container.findAll((el) => el.tagName === "IFRAME")[0];

  assert.equal(mockWindow.entries.length, 3); // keydown, keyup, blur
  assert.equal(mockDocument.entries.length, 1); // visibilitychange

  // Window blur sends sylph:release (with fallback targetOrigin '*')
  mockWindow.dispatch("blur", {});
  assert.deepEqual(frameA.posted, [{ msg: { type: "sylph:release" }, targetOrigin: "*" }]);

  // visibilitychange while visible does not release
  frameA.posted.length = 0;
  mockDocument.hidden = false;
  mockDocument.visibilityState = "visible";
  mockDocument.dispatch("visibilitychange", {});
  assert.equal(frameA.posted.length, 0);

  // visibilitychange when hidden sends sylph:release
  mockDocument.hidden = true;
  mockDocument.visibilityState = "hidden";
  mockDocument.dispatch("visibilitychange", {});
  assert.deepEqual(frameA.posted, [{ msg: { type: "sylph:release" }, targetOrigin: "*" }]);

  // cleanup sends sylph:release and removes all listeners
  frameA.posted.length = 0;
  cleanup();
  assert.deepEqual(frameA.posted, [{ msg: { type: "sylph:release" }, targetOrigin: "*" }]);
  assert.equal(mockWindow.entries.length, 0);
  assert.equal(mockDocument.entries.length, 0);

  // Second cleanup is a no-op
  frameA.posted.length = 0;
  cleanup();
  assert.equal(frameA.posted.length, 0);
});

test("Resume A blurs button and focuses frameA + frameA.contentWindow; Pause A and Step 1f blur buttons", async (t) => {
  const { container } = setupPlayEnv(t);
  let resumeOk = true;
  const ctx = {
    get: async () => ({ sylph_enabled: true, safe_sylph_tools: [] }),
    post: async (url) => {
      if (url === "/embed/sylph-a/api/play/control") {
        return resumeOk ? { ok: true, running: true, frame: 42 } : { ok: false, error: "busy" };
      }
      return { ok: true, result: { frame: 43 } };
    },
  };

  const cleanup = await mountPlay(container, ctx);
  const frameA = container.findAll((el) => el.tagName === "IFRAME")[0];
  const buttons = container.findAll((el) => el.tagName === "BUTTON");
  const resumeBtn = buttons.find((b) => b.textContent === "Resume A");
  const pauseBtn = buttons.find((b) => b.textContent === "Pause A");
  const stepBtn = buttons.find((b) => b.textContent === "Step 1f");
  assert.ok(resumeBtn && pauseBtn && stepBtn);

  // Confirmed Resume A blurs button and focuses frameA + contentWindow
  await resumeBtn.onclick();
  assert.equal(resumeBtn.blurred, 1);
  assert.equal(frameA.focused, 1);
  assert.equal(frameA.contentWindow.focused, 1);
  assert.equal(frameA.contentWindow.synced, 1);

  // Failed Resume A blurs button but does not focus frameA
  resumeOk = false;
  await resumeBtn.onclick();
  assert.equal(resumeBtn.blurred, 2);
  assert.equal(frameA.focused, 1);
  assert.equal(frameA.contentWindow.focused, 1);

  // Pause A blurs button
  ctx.post = async () => ({ ok: true, running: false, frame: 42 });
  await pauseBtn.onclick();
  assert.equal(pauseBtn.blurred, 1);

  // Step 1f blurs button
  ctx.post = async () => ({ ok: true, result: { frame: 43 } });
  await stepBtn.onclick();
  assert.equal(stepBtn.blurred, 1);

  cleanup();
});

test("shell.js cleans up Play on view switch, updates Help popover, and forwards A/B Compare stage keys", async (t) => {
  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const prevLoc = globalThis.location;
  const prevFetch = globalThis.fetch;

  const nodes = new Map();
  class ShellEl {
    constructor(id = "", tagName = "DIV") {
      this.id = id;
      this.tagName = tagName;
      this.classList = new MockClassList();
      this.innerHTML = "";
      this.textContent = "";
      this.style = { setProperty(k, v) { this[k] = v; } };
      this.dataset = {};
      this.children = [];
      this.parentNode = null;
      this.isConnected = true;
      this.listeners = new Map();
      this.fields = new Map();
      this.posted = [];
      if (tagName === "IFRAME") {
        this.contentWindow = {
          focus() {},
          postMessage: (msg, origin) => this.posted.push({ msg, origin }),
        };
      }
    }
    addEventListener(type, fn, capture = false) {
      if (!this.listeners.has(type)) this.listeners.set(type, []);
      this.listeners.get(type).push({ fn, capture: Boolean(capture) });
    }
    removeEventListener(type, fn, capture = false) {
      const list = this.listeners.get(type);
      if (!list) return;
      const idx = list.findIndex((e) => e.fn === fn && e.capture === Boolean(capture));
      if (idx >= 0) list.splice(idx, 1);
    }
    dispatch(type, ev = {}) {
      for (const e of [...(this.listeners.get(type) || [])]) e.fn(ev);
    }
    click() {
      this.dispatch("click", { target: this, stopPropagation() {} });
    }
    focus() {}
    blur() {}
    cloneNode() { return new ShellEl(this.id, this.tagName); }
    replaceWith(next) { nodes.set(this.id, next); }
    replaceChildren(...children) {
      this.children = [];
      this.innerHTML = "";
      this.append(...children);
    }
    append(...children) {
      for (const c of children) {
        c.parentNode = this;
        c.isConnected = this.isConnected;
        this.children.push(c);
      }
    }
    before(node) {
      if (!this.parentNode) return;
      node.parentNode = this.parentNode;
      node.isConnected = this.parentNode.isConnected;
      this.parentNode.children.unshift(node);
    }
    appendChild(c) { this.append(c); }
    setAttribute(k, v) { this[k] = String(v); }
    getAttribute(k) { return this[k] ?? null; }
    remove() { this.removed = true; this.isConnected = false; }
    closest() { return null; }
    querySelector(sel) {
      if (!this.fields.has(sel)) {
        const tag = sel === "#ide-ab-fa" || sel === "#ide-ab-fb" ? "IFRAME" : "DIV";
        this.fields.set(sel, new ShellEl(sel, tag));
      }
      return this.fields.get(sel);
    }
    querySelectorAll(sel) {
      if (sel === "[data-ab-mode]") {
        if (!this.abModeButtons) {
          this.abModeButtons = ["wipe", "side", "flip"].map((m) => {
            const b = new ShellEl(`ab-${m}`, "BUTTON");
            b.dataset.abMode = m;
            return b;
          });
        }
        return this.abModeButtons;
      }
      if (sel === "[data-ab-input]") {
        if (!this.abInputButtons) {
          this.abInputButtons = ["both", "a", "b"].map((t) => {
            const b = new ShellEl(`ab-in-${t}`, "BUTTON");
            b.dataset.abInput = t;
            if (t === "both") b.classList.add("active");
            return b;
          });
        }
        return this.abInputButtons;
      }
      return [];
    }
    findAll(pred, acc = []) {
      if (pred(this)) acc.push(this);
      for (const c of this.children) c.findAll(pred, acc);
      return acc;
    }
  }

  const el = (id) => {
    if (!nodes.has(id)) nodes.set(id, new ShellEl(id));
    return nodes.get(id);
  };
  const viewNames = ["workbench", "play", "compare", "classic"];
  const viewBtns = viewNames.map((wsView) => {
    const b = el(`btn-ws-${wsView}`);
    b.dataset = { wsView };
    return b;
  });
  const wsPanels = viewNames.map((wsView) => el(`ws-${wsView}`));
  wsPanels[0].classList.add("active");

  const docTarget = makeEventTarget();
  const winEl = new ShellEl("window");
  winEl.innerWidth = 1440;
  const storage = new Map();
  winEl.localStorage = { setItem: (k, v) => storage.set(k, v), getItem: (k) => storage.get(k) };

  globalThis.window = winEl;
  globalThis.location = { origin: "http://127.0.0.1:9998" };
  globalThis.document = {
    ...docTarget,
    hidden: false,
    visibilityState: "visible",
    documentElement: new ShellEl("html"),
    getElementById: el,
    createElement: (tag) => new ShellEl("", tag.toUpperCase()),
    querySelectorAll: (sel) => {
      if (sel === ".ide-view-btn") return viewBtns;
      if (sel === ".ide-ws-panel") return wsPanels;
      return [];
    },
  };

  const requests = [];
  globalThis.fetch = (url) =>
    new Promise((resolve) => {
      requests.push({ url, send: (body) => resolve(Response.json(body)) });
    });

  t.after(() => {
    globalThis.document = prevDoc;
    globalThis.window = prevWin;
    globalThis.location = prevLoc;
    globalThis.fetch = prevFetch;
  });

  const flush = () => new Promise((r) => setImmediate(r));
  const reply = async (url, body) => {
    await flush();
    const req = requests.shift();
    assert.equal(req?.url, url);
    req.send(body);
    await flush();
  };

  await import("../../main/resources/sozo/sozostudio/web/ide/shell.js?play-and-ab");
  await reply("/api/status", { sylph_enabled: true, sylph_compare_enabled: true, safe_sylph_tools: [] });
  await reply("/api/ide/resources", { resources: [] });

  // 1) Help popover documents Play Mode shortcuts
  el("btn-help-popover").click();
  const helpText = el("help-popover-body").textContent;
  assert.match(helpText, /Space/);
  assert.match(helpText, /Hold Tab/);
  assert.match(helpText, /Backspace/);

  // 2) Entering Play mounts and binds listeners; leaving Play immediately invokes playCleanup
  el("btn-ws-play").click();
  await reply("/api/status", { sylph_enabled: true, sylph_compare_enabled: false, safe_sylph_tools: [] });
  const playFrame = el("ws-play-mount").findAll((n) => n.tagName === "IFRAME")[0];
  assert.ok(playFrame);
  assert.equal(docTarget.entries.length, 1);

  el("btn-ws-workbench").click();
  assert.deepEqual(playFrame.posted, [{ msg: { type: "sylph:release" }, origin: "http://127.0.0.1:9998" }]);
  assert.equal(docTarget.entries.length, 0);

  // 3) A/B Compare stage keyboard forwarding
  el("btn-ws-compare").click();
  const cmp = el("ws-compare-mount");
  const stage = cmp.querySelector(".ide-ab-stage");
  const frameA = cmp.querySelector("#ide-ab-fa");
  const frameB = cmp.querySelector("#ide-ab-fb");
  const paneA = cmp.querySelector("#ide-ab-a");
  const paneB = cmp.querySelector("#ide-ab-b");

  // Default wipe mode: Tab forwards turbo to both A and B
  const tabWipe = keyEvent("Tab");
  stage.dispatch("keydown", tabWipe);
  assert.equal(tabWipe.defaultPrevented, true);
  assert.deepEqual(frameA.posted.at(-1), {
    msg: { type: "sylph:key", code: "Tab", down: true },
    origin: "http://127.0.0.1:9998",
  });
  assert.deepEqual(frameB.posted.at(-1), {
    msg: { type: "sylph:key", code: "Tab", down: true },
    origin: "http://127.0.0.1:9998",
  });

  // Space, Backspace, and SNES keys forward to both A and B
  const spaceDown = keyEvent("Space");
  stage.dispatch("keydown", spaceDown);
  assert.equal(spaceDown.defaultPrevented, true);
  assert.deepEqual(frameA.posted.at(-1).msg, { type: "sylph:key", code: "Space", down: true, repeat: false });
  assert.deepEqual(frameB.posted.at(-1).msg, { type: "sylph:key", code: "Space", down: true, repeat: false });

  const bsDown = keyEvent("Backspace", { repeat: true });
  stage.dispatch("keydown", bsDown);
  assert.deepEqual(frameA.posted.at(-1).msg, { type: "sylph:key", code: "Backspace", down: true, repeat: true });
  assert.deepEqual(frameB.posted.at(-1).msg, { type: "sylph:key", code: "Backspace", down: true, repeat: true });

  const padDown = keyEvent("KeyE");
  stage.dispatch("keydown", padDown);
  assert.deepEqual(frameA.posted.at(-1).msg, { type: "sylph:key", code: "KeyE", down: true, repeat: false });
  assert.deepEqual(frameB.posted.at(-1).msg, { type: "sylph:key", code: "KeyE", down: true, repeat: false });

  // Switch to flip mode: Tab flips A/B instead of forwarding Tab turbo
  const flipBtn = cmp.abModeButtons.find((b) => b.dataset.abMode === "flip");
  flipBtn.click();
  frameA.posted.length = 0;
  frameB.posted.length = 0;
  assert.equal(paneA.style.display, "");
  assert.equal(paneB.style.display, "none");
  const tabFlip = keyEvent("Tab");
  stage.dispatch("keydown", tabFlip);
  assert.equal(tabFlip.defaultPrevented, true);
  assert.equal(paneA.style.display, "none");
  assert.equal(paneB.style.display, "");
  assert.equal(frameA.posted.length, 0);
  assert.equal(frameB.posted.length, 0);

  // Blur on stage sends sylph:release to both A and B
  stage.dispatch("blur", {});
  assert.deepEqual(frameA.posted.at(-1).msg, { type: "sylph:release" });
  assert.deepEqual(frameB.posted.at(-1).msg, { type: "sylph:release" });
});

test("mountPlay ROM reload/swap modes, load_state validation, pack-and-reload, and binary upload", async (t) => {
  const { container } = setupPlayEnv(t);
  const prevFetch = globalThis.fetch;
  const fetchCalls = [];
  globalThis.fetch = async (url, opts) => {
    fetchCalls.push({ url, opts });
    return Response.json({
      ok: true,
      rom_name: opts.headers["X-Sylph-Rom-Name"],
      mode: opts.headers["X-Sylph-Reload-Mode"],
      loaded_slot: opts.headers["X-Sylph-Slot"],
      frame: 99,
    });
  };
  t.after(() => {
    globalThis.fetch = prevFetch;
  });

  let slotsList = [
    { slot: "cp_1", frame: 10 },
    { slot: "cp_2", frame: 50 },
  ];
  let listCount = 0;
  const postCalls = [];
  const ctx = {
    get: async () => ({
      sylph_enabled: true,
      sylph_compare_enabled: true,
      pack_reload_enabled: true,
      safe_sylph_tools: ["sylph_state", "sylph_reload_rom"],
    }),
    post: async (url, body) => {
      postCalls.push({ url, body });
      if (body?.tool === "sylph_state" && body?.args?.op === "list") {
        listCount++;
        return { ok: true, result: { slots: slotsList } };
      }
      if (url === "/api/sylph/rom/swap" || url === "/api/sylph-b/rom/swap") {
        return {
          ok: true,
          rom_name: url.includes("sylph-b") ? "rom_b.sfc" : "rom_a.sfc",
          mode: body.mode,
          loaded_slot: body.slot,
          frame: body.mode === "cold_boot" ? 0 : 120,
        };
      }
      if (url === "/api/pack-and-reload") {
        return {
          ok: true,
          reloaded: true,
          rom_name: "packed.sfc",
          mode: body.mode,
          loaded_slot: body.slot,
          frame: 321,
        };
      }
      return { ok: true };
    },
  };

  const cleanup = await mountPlay(container, ctx);
  const frames = container.findAll((el) => el.tagName === "IFRAME");
  assert.equal(frames.length, 2);
  const [frameA, frameB] = frames;
  const output = container.findAll((el) => el.tagName === "OUTPUT")[0];
  const byRole = (role) => container.findAll((el) => el.getAttribute("data-role") === role)[0];

  const targetSel = byRole("rom-target");
  const modeSel = byRole("rom-mode");
  const romMismatch = byRole("rom-allow-mismatch");
  const replayMismatch = byRole("replay-allow-mismatch");
  const slotSel = byRole("checkpoint-slot-select");
  const reloadBtn = byRole("rom-reload-btn");
  const packBtn = byRole("rom-pack-reload-btn");
  const swapBtn = byRole("rom-swap-btn");
  const fileInput = byRole("rom-file-input");

  // Independent checkboxes: ROM mismatch defaults true, replay mismatch defaults false
  assert.equal(romMismatch.checked, true);
  assert.equal(replayMismatch.checked, false);
  romMismatch.checked = false;
  assert.equal(replayMismatch.checked, false);
  romMismatch.checked = true;

  // 1) Reload ROM on A in keep_state
  const initialListCount = listCount;
  await reloadBtn.onclick();
  assert.deepEqual(postCalls.at(-2), {
    url: "/api/sylph/rom/swap",
    body: { source: "current", mode: "keep_state", allow_rom_mismatch: true },
  });
  assert.equal(frameA.contentWindow.synced, 1);
  assert.equal(listCount, initialListCount + 1);
  assert.equal(output.textContent, "Reloaded rom_a.sfc · keep_state · frame 120");

  // 2) Reload ROM on B in cold_boot
  targetSel.value = "b";
  modeSel.value = "cold_boot";
  romMismatch.checked = false;
  await reloadBtn.onclick();
  assert.deepEqual(postCalls.at(-1), {
    url: "/api/sylph-b/rom/swap",
    body: { source: "current", mode: "cold_boot", allow_rom_mismatch: false },
  });
  assert.equal(frameB.contentWindow.synced, 1);
  assert.equal(output.textContent, "Reloaded rom_b.sfc · cold_boot · frame 0");

  // 3) load_state validation when no slot selected
  targetSel.value = "a";
  modeSel.value = "load_state";
  slotSel.value = "";
  const callsBeforeInvalid = postCalls.length;
  await reloadBtn.onclick();
  assert.equal(postCalls.length, callsBeforeInvalid);
  assert.match(output.textContent, /Select a checkpoint slot/);

  // Also Pack & Reload refuses load_state without slot
  await packBtn.onclick();
  assert.equal(postCalls.length, callsBeforeInvalid);
  assert.match(output.textContent, /Select a checkpoint slot/);

  // 4) Pack & Reload in load_state with selected slot
  slotSel.value = "cp_2";
  romMismatch.checked = true;
  await packBtn.onclick();
  const packCall = postCalls.find((c) => c.url === "/api/pack-and-reload");
  assert.deepEqual(packCall.body, {
    target: "a",
    expand_4m: false,
    mode: "load_state",
    slot: "cp_2",
    allow_rom_mismatch: true,
  });
  assert.equal(frameA.contentWindow.synced, 2);
  assert.equal(output.textContent, "Reloaded packed.sfc · load_state · frame 321 · slot cp_2 (paused)");

  // 5) Binary upload swap via file input sends headers, resets input.value, syncs iframe, refreshes checkpoints
  let clicked = 0;
  fileInput.click = () => clicked++;
  swapBtn.onclick();
  assert.equal(clicked, 1);
  fileInput.value = "C:\\fake\\swap_b.sfc";
  fileInput.files = [
    {
      name: "swap_b.sfc",
      size: 4,
      arrayBuffer: async () => new Uint8Array([1, 2, 3, 4]).buffer,
    },
  ];
  await fileInput.onchange();
  assert.equal(fileInput.value, "");
  assert.equal(fetchCalls.length, 1);
  assert.equal(fetchCalls[0].url, "/api/sylph/rom/swap");
  assert.equal(fetchCalls[0].opts.cache, "no-store");
  assert.deepEqual(fetchCalls[0].opts.headers, {
    "Content-Type": "application/octet-stream",
    "X-Sylph-Rom-Name": "swap_b.sfc",
    "X-Sylph-Reload-Mode": "load_state",
    "X-Sylph-Allow-Rom-Mismatch": "true",
    "X-Sylph-Slot": "cp_2",
  });
  assert.equal(frameA.contentWindow.synced, 3);
  assert.equal(output.textContent, "Reloaded swap_b.sfc · load_state · frame 99 · slot cp_2 (paused)");

  // 6) Client-side guards & ASCII header sanitization on postRomBinarySwap
  assert.equal(sanitizeRomHeaderName("テストROM.sfc"), "___ROM.sfc");
  assert.equal(sanitizeRomHeaderName("テスト.smc"), "swapped.smc");
  assert.equal(sanitizeRomHeaderName("...sfc"), "swapped.sfc");
  assert.equal(sanitizeRomHeaderName("bad.txt"), null);
  await postRomBinarySwap(
    "a",
    { name: "テスト.sfc", size: 4, arrayBuffer: async () => new Uint8Array([1, 2, 3, 4]).buffer },
    { mode: "keep_state" }
  );
  assert.equal(fetchCalls.at(-1).opts.cache, "no-store");
  assert.equal(fetchCalls.at(-1).opts.headers["X-Sylph-Rom-Name"], "swapped.sfc");

  await assert.rejects(
    postRomBinarySwap("a", { name: "notes.txt", size: 4, arrayBuffer: async () => new Uint8Array([1]).buffer }),
    /\.sfc, \.smc, \.bps, or \.ips/
  );
  assert.equal(sanitizeRomHeaderName("mod_v1.bps"), "mod_v1.bps");
  assert.equal(sanitizeRomHeaderName("fix.IPS"), "fix.ips");
  await postRomBinarySwap(
    "b",
    { name: "mod.bps", size: 4, arrayBuffer: async () => new Uint8Array([0x42, 0x50, 0x53, 0x31]).buffer },
    { mode: "cold_boot" }
  );
  assert.equal(fetchCalls.at(-1).url, "/api/sylph-b/rom/swap");
  assert.equal(fetchCalls.at(-1).opts.headers["X-Sylph-Rom-Name"], "mod.bps");
  await assert.rejects(
    postRomBinarySwap("a", {
      name: "huge.bps",
      size: MAX_PATCH_UPLOAD_BYTES + 1,
      arrayBuffer: async () => new ArrayBuffer(0),
    }),
    /4 MiB/
  );
  await assert.rejects(
    postRomBinarySwap("a", {
      name: "huge.sfc",
      size: MAX_ROM_UPLOAD_BYTES + 1,
      arrayBuffer: async () => new ArrayBuffer(0),
    }),
    /16 MiB/
  );
  assert.equal(
    formatRomSwapStatus({ rom_name: "demo.sfc", mode: "keep_state", frame: 12 }),
    "Reloaded demo.sfc · keep_state · frame 12"
  );

  cleanup();
});

test("A/B Compare routes keys per Input Target (Both/A/B), releases on switch, and swaps ROMs", async (t) => {
  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const prevLoc = globalThis.location;
  const prevFetch = globalThis.fetch;

  const nodes = new Map();
  class AbEl {
    constructor(id = "", tagName = "DIV") {
      this.id = id;
      this.tagName = tagName;
      this.classList = new MockClassList();
      this.innerHTML = "";
      this.textContent = "";
      this.style = { setProperty(k, v) { this[k] = v; } };
      this.dataset = {};
      this.children = [];
      this.listeners = new Map();
      this.fields = new Map();
      this.posted = [];
      if (tagName === "IFRAME") {
        this.contentWindow = {
          synced: 0,
          syncPlayControlFromServer() { this.synced++; },
          focus() {},
          postMessage: (msg, origin) => this.posted.push({ msg, origin }),
        };
      }
    }
    addEventListener(type, fn) {
      if (!this.listeners.has(type)) this.listeners.set(type, []);
      this.listeners.get(type).push(fn);
    }
    dispatch(type, ev = {}) {
      for (const fn of [...(this.listeners.get(type) || [])]) fn(ev);
    }
    click() {
      this.dispatch("click", { target: this, stopPropagation() {} });
    }
    focus() {}
    blur() {}
    cloneNode() { return new AbEl(this.id, this.tagName); }
    replaceWith(next) { nodes.set(this.id, next); }
    replaceChildren(...c) { this.children = []; this.append(...c); }
    append(...c) { this.children.push(...c); }
    appendChild(c) { this.children.push(c); }
    setAttribute(k, v) { this[k] = String(v); }
    getAttribute(k) { return this[k] ?? null; }
    remove() {}
    closest() { return null; }
    querySelector(sel) {
      if (!this.fields.has(sel)) {
        const tag = sel === "#ide-ab-fa" || sel === "#ide-ab-fb" ? "IFRAME" : "DIV";
        this.fields.set(sel, new AbEl(sel, tag));
      }
      return this.fields.get(sel);
    }
    querySelectorAll(sel) {
      if (sel === "[data-ab-mode]") {
        this.abModeButtons ||= ["wipe", "side", "flip"].map((m) => {
          const b = new AbEl(`ab-${m}`, "BUTTON");
          b.dataset.abMode = m;
          return b;
        });
        return this.abModeButtons;
      }
      if (sel === "[data-ab-input]") {
        this.abInputButtons ||= ["both", "a", "b"].map((tgt) => {
          const b = new AbEl(`ab-in-${tgt}`, "BUTTON");
          b.dataset.abInput = tgt;
          if (tgt === "both") b.classList.add("active");
          return b;
        });
        return this.abInputButtons;
      }
      return [];
    }
  }

  const el = (id) => {
    if (!nodes.has(id)) nodes.set(id, new AbEl(id));
    return nodes.get(id);
  };
  const viewBtns = ["workbench", "compare"].map((wsView) => {
    const b = el(`btn-ws-${wsView}`);
    b.dataset = { wsView };
    return b;
  });
  const wsPanels = ["workbench", "compare"].map((wsView) => el(`ws-${wsView}`));
  wsPanels[0].classList.add("active");

  const winEl = new AbEl("window");
  winEl.innerWidth = 1440;
  winEl.localStorage = { setItem() {}, getItem: () => null };
  globalThis.window = winEl;
  globalThis.location = { origin: "http://127.0.0.1:9998" };
  globalThis.document = {
    documentElement: new AbEl("html"),
    getElementById: el,
    createElement: (tag) => new AbEl("", tag.toUpperCase()),
    querySelectorAll: (sel) => (sel === ".ide-view-btn" ? viewBtns : sel === ".ide-ws-panel" ? wsPanels : []),
  };

  const fetchLog = [];
  globalThis.fetch = async (url, opts = {}) => {
    fetchLog.push({ url, opts });
    if (url === "/api/status") {
      return Response.json({ sylph_enabled: true, sylph_compare_enabled: true, safe_sylph_tools: ["sylph_state"] });
    }
    if (url === "/api/ide/resources") return Response.json({ resources: [] });
    if (url === "/api/sylph-b/tool") {
      return Response.json({ ok: true, result: { slots: [{ slot: "b_cp", frame: 25 }] } });
    }
    if (url === "/api/sylph/rom/swap" || url === "/api/sylph-b/rom/swap") {
      const isBin = opts.headers?.["Content-Type"] === "application/octet-stream";
      if (isBin) {
        return Response.json({
          ok: true,
          rom_name: opts.headers["X-Sylph-Rom-Name"],
          mode: opts.headers["X-Sylph-Reload-Mode"],
          loaded_slot: opts.headers["X-Sylph-Slot"],
          frame: 88,
        });
      }
      const body = JSON.parse(opts.body || "{}");
      return Response.json({
        ok: true,
        rom_name: url.includes("sylph-b") ? "target_b.sfc" : "target_a.sfc",
        mode: body.mode,
        loaded_slot: body.slot,
        frame: 25,
      });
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
  await import("../../main/resources/sozo/sozostudio/web/ide/shell.js?ab-input-and-swap");
  await flush();
  await flush();

  el("btn-ws-compare").click();
  const cmp = el("ws-compare-mount");
  const stage = cmp.querySelector(".ide-ab-stage");
  const frameA = cmp.querySelector("#ide-ab-fa");
  const frameB = cmp.querySelector("#ide-ab-fb");
  const btnBoth = cmp.abInputButtons.find((b) => b.dataset.abInput === "both");
  const btnA = cmp.abInputButtons.find((b) => b.dataset.abInput === "a");
  const btnB = cmp.abInputButtons.find((b) => b.dataset.abInput === "b");

  // 1) Switch to A only -> releases both A and B first, then routes keys only to A
  stage.dispatch("keydown", keyEvent("KeyE"));
  assert.equal(frameA.posted.length, 1);
  assert.equal(frameB.posted.length, 1);

  frameA.posted.length = 0;
  frameB.posted.length = 0;
  btnA.click();
  assert.deepEqual(frameA.posted.map((p) => p.msg), [{ type: "sylph:release" }]);
  assert.deepEqual(frameB.posted.map((p) => p.msg), [{ type: "sylph:release" }]);
  assert.equal(btnA.getAttribute("aria-pressed"), "true");
  assert.equal(btnBoth.getAttribute("aria-pressed"), "false");

  frameA.posted.length = 0;
  frameB.posted.length = 0;
  stage.dispatch("keydown", keyEvent("KeyF"));
  assert.equal(frameA.posted.length, 1);
  assert.equal(frameA.posted[0].msg.code, "KeyF");
  assert.equal(frameB.posted.length, 0);

  // 2) Switch to B only -> releases both A and B, then routes keys only to B
  frameA.posted.length = 0;
  frameB.posted.length = 0;
  btnB.click();
  assert.deepEqual(frameA.posted.map((p) => p.msg), [{ type: "sylph:release" }]);
  assert.deepEqual(frameB.posted.map((p) => p.msg), [{ type: "sylph:release" }]);

  frameA.posted.length = 0;
  frameB.posted.length = 0;
  stage.dispatch("keydown", keyEvent("KeyS"));
  assert.equal(frameA.posted.length, 0);
  assert.equal(frameB.posted.length, 1);
  assert.equal(frameB.posted[0].msg.code, "KeyS");

  // 3) A/B Compare ROM reload in load_state on Target B fetches slots, posts swap, syncs frameB
  const romTarget = cmp.querySelector("#ide-ab-rom-target");
  const romMode = cmp.querySelector("#ide-ab-rom-mode");
  const romSlot = cmp.querySelector("#ide-ab-rom-slot");
  const romReload = cmp.querySelector("#ide-ab-rom-reload");
  const romFile = cmp.querySelector("#ide-ab-rom-file");
  const romStatus = cmp.querySelector("#ide-ab-rom-status");

  romTarget.value = "b";
  romMode.value = "load_state";
  romMode.dispatch("change");
  await flush();
  await flush();
  assert.equal(romSlot.value, "b_cp");

  romReload.click();
  await flush();
  await flush();
  const jsonSwap = fetchLog.find((f) => f.url === "/api/sylph-b/rom/swap");
  assert.ok(jsonSwap);
  assert.deepEqual(JSON.parse(jsonSwap.opts.body), {
    source: "current",
    mode: "load_state",
    slot: "b_cp",
    allow_rom_mismatch: true,
  });
  assert.equal(frameB.contentWindow.synced, 1);
  assert.equal(romStatus.textContent, "Reloaded target_b.sfc · load_state · frame 25 · slot b_cp (paused)");

  // 4) A/B Compare binary ROM swap on Target A
  romTarget.value = "a";
  romMode.value = "cold_boot";
  romMode.dispatch("change");
  romFile.value = "custom_a.sfc";
  romFile.files = [
    {
      name: "custom_a.sfc",
      size: 4,
      arrayBuffer: async () => new Uint8Array([9, 8, 7, 6]).buffer,
    },
  ];
  romFile.dispatch("change");
  await flush();
  await flush();
  assert.equal(romFile.value, "");
  const binSwap = fetchLog.find((f) => f.url === "/api/sylph/rom/swap");
  assert.ok(binSwap);
  assert.equal(binSwap.opts.headers["X-Sylph-Rom-Name"], "custom_a.sfc");
  assert.equal(binSwap.opts.headers["X-Sylph-Reload-Mode"], "cold_boot");
  assert.equal(frameA.contentWindow.synced, 1);
  assert.equal(romStatus.textContent, "Reloaded custom_a.sfc · cold_boot · frame 88");

  // 5) A/B Compare 1-click Sync A -> B and Sync B -> A
  cmp.querySelector("#ide-ab-sync").click();
  await flush();
  await flush();
  const syncAb = fetchLog.filter((f) => f.url === "/api/sylph/sync-state").at(-1);
  assert.ok(syncAb);
  assert.deepEqual(JSON.parse(syncAb.opts.body), {
    from: "a",
    to: "b",
    allow_rom_mismatch: true,
    align_pause: true,
  });

  cmp.querySelector("#ide-ab-sync-ba").click();
  await flush();
  await flush();
  const syncBa = fetchLog.filter((f) => f.url === "/api/sylph/sync-state").at(-1);
  assert.deepEqual(JSON.parse(syncBa.opts.body), {
    from: "b",
    to: "a",
    allow_rom_mismatch: true,
    align_pause: true,
  });
});

test("mountPlay persists replay cases/history, handles 409 conflict reload, and exposes Sync A/B buttons", async (t) => {
  const { container } = setupPlayEnv(t);
  let revCounter = 1;
  let store = {
    version: 1,
    rom: "test-rom",
    revision: "rev-1",
    cases: [],
    history: [],
  };
  let forceConflictOnce = false;
  const syncCalls = [];
  const makeCtx = () => ({
    get: async (url) => {
      if (url === "/api/status") {
        return {
          plugin_id: "generic",
          project_dir: "/tmp/proj",
          sylph_url: "http://127.0.0.1:9999",
          sylph_enabled: true,
          sylph_compare_enabled: true,
          safe_sylph_tools: ["sylph_state", "sylph_sim"],
        };
      }
      if (url === "/api/replays") {
        return structuredClone(store);
      }
      throw new Error("Unexpected GET " + url);
    },
    post: async (url, body) => {
      if (url === "/api/sylph/sync-state") {
        syncCalls.push(body);
        return { ok: true, from: body.from, to: body.to, frame: 55, pause_aligned: true };
      }
      if (url === "/api/sylph/tool" && body.tool === "sylph_state") {
        return { ok: true, result: { slots: [{ slot: "s1", frame: 10 }] } };
      }
      if (url === "/api/sylph/tool" && body.tool === "sylph_sim") {
        return {
          ok: true,
          result: {
            engine: "v2",
            base: "slot:" + body.args.from_slot,
            base_hash: "aaa",
            candidates: [{ accepted: true, frames_run: 4, state_hash: "bbb" }],
          },
        };
      }
      if (url === "/api/replays") {
        if (forceConflictOnce || body.revision !== store.revision) {
          forceConflictOnce = false;
          store = { ...store, revision: "rev-external" };
          const err = new Error("Replay suite changed");
          err.status = 409;
          err.payload = { current: structuredClone(store) };
          throw err;
        }
        const next = structuredClone(store);
        if (body.case) next.cases.push(body.case);
        if (body.deleteCase) next.cases = next.cases.filter((c) => c.id !== body.deleteCase);
        if (body.appendHistory) next.history = [...body.appendHistory, ...next.history];
        if (body.clearHistory) next.history = [];
        next.revision = "rev-" + (++revCounter);
        store = next;
        return structuredClone(store);
      }
      return { ok: true };
    },
  });

  const cleanup1 = await mountPlay(container, makeCtx());
  const byRole = (role) => container.findAll((el) => el.getAttribute("data-role") === role)[0];
  const byText = (tag, text) => container.findAll((el) => el.tagName === tag && el.textContent === text)[0];
  const output = container.findAll((el) => el.tagName === "OUTPUT")[0];

  // Sync buttons in play bar
  await byRole("sync-ab-btn").onclick();
  await byRole("sync-ba-btn").onclick();
  assert.equal(syncCalls.length, 2);
  assert.equal(syncCalls[0].from, "a");
  assert.equal(syncCalls[1].from, "b");
  assert.match(output.textContent, /Synced state B → A · frame 55 \(paused\)/);

  // Capture baseline & run -> persisted to server store
  const textInputs = container.findAll((el) => el.tagName === "INPUT" && !el.type && el.parentNode?.tagName === "LABEL");
  const titleInput = textInputs.find((i) => i.parentNode.textContent === "Test name");
  const timelineInput = textInputs.find((i) => i.parentNode.textContent === "Timeline");
  titleInput.value = "Jump test";
  timelineInput.value = "A*4";
  byRole("checkpoint-slot-select").value = "s1";
  await byText("BUTTON", "Capture baseline").onclick();
  assert.equal(store.cases.length, 1);
  assert.equal(store.cases[0].title, "Jump test");

  await byText("BUTTON", "Run all").onclick();
  assert.equal(store.history.length, 1);
  assert.equal(store.history[0].status, "PASS");

  // 409 conflict reloads latest revision cleanly
  forceConflictOnce = true;
  await byRole("replay-clear-history").onclick();
  assert.match(output.textContent, /reloaded latest snapshot/i);
  assert.equal(store.history.length, 1);

  // Retry succeeds with reloaded revision
  await byRole("replay-clear-history").onclick();
  assert.equal(store.history.length, 0);

  cleanup1();

  // Remount loads persisted case from /api/replays (even with fresh project key via remount)
  const cleanup2 = await mountPlay(container, makeCtx());
  const articles = container.findAll((el) => el.tagName === "ARTICLE");
  assert.equal(articles.length, 1);
  await container.findAll((el) => el.tagName === "BUTTON" && el.textContent === "Remove")[0].onclick();
  assert.equal(store.cases.length, 0);
  cleanup2();
});

