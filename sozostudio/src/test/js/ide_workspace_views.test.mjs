import assert from "node:assert/strict";
import test from "node:test";

class MockClassList {
  constructor(owner) {
    this.owner = owner;
    this.set = new Set();
  }
  syncFromString(str) {
    this.set = new Set(String(str || "").split(/\s+/).filter(Boolean));
  }
  add(...names) {
    for (const n of names) if (n) this.set.add(n);
    this.owner._className = [...this.set].join(" ");
  }
  remove(...names) {
    for (const n of names) this.set.delete(n);
    this.owner._className = [...this.set].join(" ");
  }
  toggle(name, force) {
    const on = force === undefined ? !this.set.has(name) : Boolean(force);
    if (on) this.set.add(name);
    else this.set.delete(name);
    this.owner._className = [...this.set].join(" ");
    return on;
  }
  contains(name) {
    return this.set.has(name);
  }
}

class DomEl {
  constructor(doc, tagName = "DIV", id = "") {
    this.doc = doc;
    this.tagName = tagName.toUpperCase();
    this._id = "";
    this._className = "";
    this.classList = new MockClassList(this);
    this.dataset = {};
    this.style = { setProperty: (k, v) => { this.style[k] = v; } };
    this.attributes = new Map();
    this.children = [];
    this.parentNode = null;
    this.innerHTML = "";
    this.textContent = "";
    this.title = "";
    this.value = "";
    this.listeners = new Map();
    this.fields = new Map();
    if (this.tagName === "IFRAME") {
      this.contentWindow = { kind: "iframe-window" };
      this._src = "";
      this.srcAssignments = 0;
    }
    if (id) this.id = id;
  }
  get id() {
    return this._id;
  }
  set id(val) {
    if (this._id && this.doc.byId.get(this._id) === this) this.doc.byId.delete(this._id);
    this._id = String(val || "");
    if (this._id) this.doc.byId.set(this._id, this);
  }
  get className() {
    return this._className;
  }
  set className(val) {
    this._className = String(val || "");
    this.classList.syncFromString(this._className);
  }
  get src() {
    return this._src ?? "";
  }
  set src(val) {
    this._src = String(val || "");
    this.srcAssignments = (this.srcAssignments || 0) + 1;
  }
  appendChild(child) {
    child.parentNode = this;
    this.children.push(child);
    return child;
  }
  insertBefore(node, ref) {
    if (!ref) return this.appendChild(node);
    const idx = this.children.indexOf(ref);
    assert.ok(idx >= 0, "insertBefore reference node must be a child");
    node.parentNode = this;
    this.children.splice(idx, 0, node);
    return node;
  }
  append(...items) {
    for (const item of items) this.appendChild(item);
  }
  replaceChildren(...items) {
    this.children = [];
    this.innerHTML = "";
    this.append(...items);
  }
  cloneNode() {
    return new DomEl(this.doc, this.tagName, "");
  }
  replaceWith(next) {
    const oldId = this._id;
    if (oldId && this.doc.byId.get(oldId) === this) this.doc.byId.delete(oldId);
    if (this.parentNode) {
      const idx = this.parentNode.children.indexOf(this);
      if (idx >= 0) this.parentNode.children[idx] = next;
      next.parentNode = this.parentNode;
    }
    next._id = oldId;
    if (oldId) this.doc.byId.set(oldId, next);
  }
  remove() {
    this.removed = true;
    if (this.parentNode) {
      const idx = this.parentNode.children.indexOf(this);
      if (idx >= 0) this.parentNode.children.splice(idx, 1);
    }
  }
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }
  dispatch(type, ev = {}) {
    for (const fn of [...(this.listeners.get(type) || [])]) fn(ev);
  }
  click(dataset = {}) {
    this.dispatch("click", { target: { closest: () => ({ dataset }) }, stopPropagation() {} });
  }
  setAttribute(k, v) {
    this.attributes.set(k, String(v));
  }
  getAttribute(k) {
    return this.attributes.get(k) ?? null;
  }
  querySelector(sel) {
    if (sel === ".active") return this.children.find((c) => c.classList.contains("active")) || null;
    if (!this.fields.has(sel)) this.fields.set(sel, new DomEl(this.doc, "DIV", ""));
    return this.fields.get(sel);
  }
  querySelectorAll() {
    return [];
  }
  focus() {}
  setSelectionRange() {}
  dispatchEvent() {}
}

function createShellEnv({ includeClassic = true, origin = "http://127.0.0.1:9998" } = {}) {
  const doc = {
    byId: new Map(),
    documentElement: null,
    title: "",
    createElement(tag) {
      return new DomEl(doc, tag, "");
    },
    getElementById(id) {
      return doc.byId.get(id) ?? null;
    },
    querySelector(sel) {
      if (sel === ".ide-views") return nav;
      if (sel === "main.ide-main") return main;
      return null;
    },
    querySelectorAll(sel) {
      if (sel === ".ide-view-btn") return [...nav.children];
      if (sel === ".ide-ws-panel") return [...main.children];
      return [];
    },
  };
  doc.documentElement = new DomEl(doc, "HTML", "");

  const nav = new DomEl(doc, "NAV", "");
  nav.className = "ide-views";
  const main = new DomEl(doc, "MAIN", "");
  main.className = "ide-main";

  const addView = (id, label, active = false) => {
    const btn = new DomEl(doc, "BUTTON", `btn-ws-${id}`);
    btn.className = active ? "ide-view-btn active" : "ide-view-btn";
    btn.dataset.wsView = id;
    btn.textContent = label;
    nav.appendChild(btn);

    const panel = new DomEl(doc, "SECTION", `ws-${id}`);
    panel.className = active ? "ide-ws-panel active" : "ide-ws-panel";
    main.appendChild(panel);
    return { btn, panel };
  };

  const wb = addView("workbench", "Workbench", true);
  let classicIframe = null;
  if (includeClassic) {
    const cl = addView("classic", "Classic", false);
    classicIframe = new DomEl(doc, "IFRAME", "classic-iframe");
    classicIframe.className = "ide-full-iframe";
    cl.panel.appendChild(classicIframe);
  }

  for (const id of [
    "ide-brand-title", "ide-brand-sub", "ide-brand-dot", "sb-project", "sb-resource", "sb-message",
    "ide-toasts", "ide-explorer", "resize-explorer", "dock-explorer", "btn-toggle-explorer",
    "ide-inspector", "resize-inspector", "dock-inspector", "btn-toggle-inspector",
    "ide-split", "resize-split", "split-title", "split-dirty", "split-mount", "close-split",
    "ide-tabs", "ide-res-bar", "res-folder", "res-label", "res-kind", "res-dirty",
    "btn-res-help", "btn-split", "btn-research", "btn-res-reload", "ide-mount",
    "explorer-count", "explorer-kind-bar", "explorer-search", "explorer-tree",
    "btn-refresh-index", "btn-hist-back", "btn-hist-fwd", "btn-quick-open", "btn-commands",
    "btn-help-popover", "help-popover", "help-popover-title", "help-popover-body",
    "btn-close-popover", "quick-open-modal", "qo-input", "qo-results",
    "inspector-body", "ins-details", "ins-out-count", "ins-outbound", "ins-in-count",
    "ins-inbound", "ins-history",
  ]) {
    new DomEl(doc, "DIV", id);
  }
  wb.panel.appendChild(doc.getElementById("ide-mount"));

  const storage = new Map();
  const win = new DomEl(doc, "WINDOW", "");
  win.innerWidth = 1440;
  win.location = { origin };
  win.localStorage = { getItem: (k) => storage.get(k), setItem: (k, v) => storage.set(k, v) };
  win.confirm = () => true;

  const requests = [];
  const fetchMock = (url) =>
    new Promise((resolve, reject) => {
      requests.push({ url, reject, send: (body) => resolve(Response.json(body)) });
    });

  const flush = () => new Promise((resolve) => setImmediate(resolve));
  const reply = async (url, body) => {
    await flush();
    const req = requests.shift();
    assert.equal(req?.url, url);
    req.send(body);
    await flush();
  };

  return { doc, win, nav, main, classicIframe, requests, fetchMock, flush, reply };
}

test("registers valid plugin workspace views before classic, loads lazily, and enforces postMessage bridge", async (t) => {
  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const prevFetch = globalThis.fetch;
  const prevSetTimeout = globalThis.setTimeout;
  const env = createShellEnv({ includeClassic: true });
  globalThis.document = env.doc;
  globalThis.window = env.win;
  globalThis.fetch = env.fetchMock;
  globalThis.setTimeout = () => 0;
  t.after(() => {
    globalThis.document = prevDoc;
    globalThis.window = prevWin;
    globalThis.fetch = prevFetch;
    globalThis.setTimeout = prevSetTimeout;
  });

  await import("../../main/resources/sozo/sozostudio/web/ide/shell.js?ws-views-primary");
  await env.reply("/api/status", {
    project_dir: "/path/to/project",
    studio_plugin: {
      game_id: "fixture",
      studio_title: "Fixture Studio",
      workspace_views: [
        { id: "overview", label: "Overview <b>1</b>", url: "/plugin/overview.html", title: "Project Overview" },
        { id: "metrics", label: "Metrics", url: "/plugin/metrics.html?mode=full", title: "" },
        { id: "overview", label: "Duplicate", url: "/plugin/dup.html", title: "Dup" },
        { id: "classic", label: "Classic", url: "/plugin/x.html", title: "Classic" },
        { id: "workbench", label: "WB", url: "/plugin/x.html", title: "WB" },
        { id: "BadCase", label: "Bad", url: "/plugin/x.html", title: "Bad" },
        { id: "ext", label: "Ext", url: "https://evil.test/x.html", title: "Ext" },
        { id: "js", label: "Js", url: "javascript:alert(1)", title: "Js" },
        { id: "proto", label: "Proto", url: "//evil.test/x.html", title: "Proto" },
        { id: "trav", label: "Trav", url: "/plugin/../x.html", title: "Trav" },
        { id: "dbl", label: "Dbl", url: "/plugin//x.html", title: "Dbl" },
        { id: "space", label: "Space", url: "/plugin/a b.html", title: "Space" },
        { id: "bs", label: "BS", url: "/plugin/a\\b.html", title: "BS" },
        { id: "bare", label: "Bare", url: "/plugin/", title: "Bare" },
        { id: "blank-lbl", label: "   ", url: "/plugin/x.html", title: "Blank" },
      ],
    },
  });

  // Buttons and sections inserted before classic in declared order; invalid/duplicate entries skipped.
  assert.deepEqual(
    env.nav.children.map((c) => c.id),
    ["btn-ws-workbench", "btn-ws-overview", "btn-ws-metrics", "btn-ws-classic"]
  );
  assert.deepEqual(
    env.main.children.map((c) => c.id),
    ["ws-workbench", "ws-overview", "ws-metrics", "ws-classic"]
  );

  const overviewBtn = env.doc.getElementById("btn-ws-overview");
  assert.equal(overviewBtn.className, "ide-view-btn");
  assert.equal(overviewBtn.dataset.wsView, "overview");
  assert.equal(overviewBtn.title, "Project Overview");
  assert.equal(overviewBtn.textContent, "Overview <b>1</b>");

  const metricsBtn = env.doc.getElementById("btn-ws-metrics");
  assert.equal(metricsBtn.title, "Metrics");

  const overviewIframe = env.doc.getElementById("ws-overview-iframe");
  assert.equal(overviewIframe.className, "ide-full-iframe");
  assert.equal(overviewIframe.title, "Project Overview");
  assert.equal(overviewIframe.src, "");
  assert.equal(overviewIframe.srcAssignments, 0);

  await env.reply("/api/ide/resources", {
    resources: [
      { id: "res_a", kind: "lua", label: "Alpha" },
      { id: "res_b", kind: "lua", label: "Beta" },
    ],
  });
  await env.reply("/api/ide/resource?id=res_a", { editable: true, text: "local a = 1" });

  // Lazy load on first switch; switching away and back does not reload src.
  overviewBtn.click();
  assert.equal(overviewIframe.src, "/plugin/overview.html");
  assert.equal(overviewIframe.srcAssignments, 1);
  assert.equal(overviewBtn.classList.contains("active"), true);
  assert.equal(env.doc.getElementById("ws-overview").classList.contains("active"), true);

  env.doc.getElementById("btn-ws-workbench").click();
  overviewBtn.click();
  assert.equal(overviewIframe.srcAssignments, 1);

  // Message bridge registered once.
  assert.equal(env.win.listeners.get("message").length, 1);
  const post = (origin, source, data) => env.win.dispatch("message", { origin, source, data });

  // Untrusted origins, unknown/null sources, opaque "null" origin, and unknown resource IDs are rejected.
  post("https://evil.test", overviewIframe.contentWindow, { type: "sozo:notify", message: "bad origin" });
  post("http://127.0.0.1:9998", { kind: "stranger" }, { type: "sozo:notify", message: "bad source" });
  post("http://127.0.0.1:9998", null, { type: "sozo:notify", message: "null source" });
  post("http://127.0.0.1:9998", overviewIframe.contentWindow, { type: "sozo:open", id: "missing" });
  assert.equal(env.doc.getElementById("ide-toasts").children.length, 0);
  assert.equal(env.requests.length, 0);

  env.win.location.origin = "null";
  post("null", overviewIframe.contentWindow, { type: "sozo:notify", message: "opaque origin" });
  assert.equal(env.doc.getElementById("ide-toasts").children.length, 0);
  env.win.location.origin = "http://127.0.0.1:9998";

  // sozo:notify maps error -> danger, warn -> warn, info -> ok, and truncates to 200 chars.
  const longMsg = "x".repeat(250);
  post("http://127.0.0.1:9998", overviewIframe.contentWindow, {
    type: "sozo:notify",
    message: longMsg,
    kind: "error",
  });
  post("http://127.0.0.1:9998", env.classicIframe.contentWindow, {
    type: "sozo:notify",
    message: "all good",
    kind: "info",
  });
  post("http://127.0.0.1:9998", overviewIframe.contentWindow, {
    type: "sozo:notify",
    message: "heads up",
    kind: "warn",
  });
  const toasts = env.doc.getElementById("ide-toasts").children;
  assert.equal(toasts.length, 3);
  assert.equal(toasts[0].className, "ide-toast danger");
  assert.equal(toasts[0].textContent.length, 200);
  assert.equal(toasts[1].className, "ide-toast ok");
  assert.equal(toasts[1].textContent, "all good");
  assert.equal(toasts[2].className, "ide-toast warn");
  assert.equal(toasts[2].textContent, "heads up");

  // sozo:refresh reloads the resource index and resets clean hidden mount without stealing view focus.
  const mountBeforeRefresh = env.doc.getElementById("ide-mount");
  post("http://127.0.0.1:9998", overviewIframe.contentWindow, { type: "sozo:refresh" });
  await env.reply("/api/ide/resources", {
    resources: [
      { id: "res_a", kind: "lua", label: "Alpha" },
      { id: "res_b", kind: "lua", label: "Beta" },
    ],
  });
  assert.equal(env.doc.getElementById("ws-overview").classList.contains("active"), true);
  assert.notEqual(env.doc.getElementById("ide-mount"), mountBeforeRefresh);

  // sozo:open switches to workbench and opens the requested resource at a valid positive integer line.
  post("http://127.0.0.1:9998", overviewIframe.contentWindow, {
    type: "sozo:open",
    id: "res_b",
    line: 12,
  });
  assert.equal(env.doc.getElementById("ws-workbench").classList.contains("active"), true);
  assert.equal(env.doc.getElementById("sb-resource").textContent, "res_b:12");
  await env.reply("/api/ide/resource?id=res_b", { editable: true, text: "local b = 2" });

  // Non-positive or non-integer line opens without a line suffix; classic-iframe is also trusted.
  overviewBtn.click();
  post("http://127.0.0.1:9998", env.classicIframe.contentWindow, {
    type: "sozo:open",
    id: "res_a",
    line: 0,
  });
  assert.equal(env.doc.getElementById("sb-resource").textContent, "res_a");
  await env.reply("/api/ide/resource?id=res_a", { editable: true, text: "local a = 1" });

  // Dirty editor tab is preserved on sozo:refresh (neither reset nor reloaded).
  const editorMount = env.doc.getElementById("ide-mount");
  const editorRoot = editorMount.children[0];
  const textarea = editorRoot.querySelector("#ed-textarea");
  textarea.value = "local a = 99";
  textarea.dispatch("input");
  overviewBtn.click();
  post("http://127.0.0.1:9998", overviewIframe.contentWindow, { type: "sozo:refresh" });
  await env.reply("/api/ide/resources", {
    resources: [
      { id: "res_a", kind: "lua", label: "Alpha" },
      { id: "res_b", kind: "lua", label: "Beta" },
    ],
  });
  assert.equal(env.doc.getElementById("ide-mount"), editorMount);
  assert.equal(env.requests.length, 0);
});

test("appends plugin workspace views when classic is absent and avoids duplicate DOM elements", async (t) => {
  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const prevFetch = globalThis.fetch;
  const prevSetTimeout = globalThis.setTimeout;
  const env = createShellEnv({ includeClassic: false });
  globalThis.document = env.doc;
  globalThis.window = env.win;
  globalThis.fetch = env.fetchMock;
  globalThis.setTimeout = () => 0;
  t.after(() => {
    globalThis.document = prevDoc;
    globalThis.window = prevWin;
    globalThis.fetch = prevFetch;
    globalThis.setTimeout = prevSetTimeout;
  });

  await import("../../main/resources/sozo/sozostudio/web/ide/shell.js?ws-views-no-classic");
  await env.reply("/api/status", {
    studio_plugin: {
      game_id: "fixture",
      workspace_views: [
        { id: "overview", label: "Overview", url: "/plugin/overview.html", title: "Overview" },
      ],
    },
  });
  await env.reply("/api/ide/resources", { resources: [] });

  assert.deepEqual(env.nav.children.map((c) => c.id), ["btn-ws-workbench", "btn-ws-overview"]);
  assert.deepEqual(env.main.children.map((c) => c.id), ["ws-workbench", "ws-overview"]);
  const btn = env.doc.getElementById("btn-ws-overview");
  assert.equal(btn.listeners.get("click").length, 1);

  // Re-running shell boot against the same DOM keeps a single button, section, and click listener.
  await import("../../main/resources/sozo/sozostudio/web/ide/shell.js?ws-views-no-classic-reinit");
  await env.reply("/api/status", {
    studio_plugin: {
      game_id: "fixture",
      workspace_views: [
        { id: "overview", label: "Overview Updated", url: "/plugin/overview.html", title: "Updated" },
      ],
    },
  });
  await env.reply("/api/ide/resources", { resources: [] });

  assert.deepEqual(env.nav.children.map((c) => c.id), ["btn-ws-workbench", "btn-ws-overview"]);
  assert.deepEqual(env.main.children.map((c) => c.id), ["ws-workbench", "ws-overview"]);
  assert.equal(btn.textContent, "Overview Updated");
  assert.equal(btn.title, "Updated");
  assert.equal(
    btn.listeners.get("click").length,
    env.doc.getElementById("btn-ws-workbench").listeners.get("click").length
  );
});
