import assert from "node:assert/strict";

// Run the real shell bindings with a tiny DOM and explicitly ordered HTTP replies.
const nodes = new Map();
class Element {
  constructor(id) { this.id = id; }
  classList = { toggle() {}, add() {}, remove() {} };
  innerHTML = "";
  style = { setProperty(key, value) { this[key] = value; } };
  focus() { document.activeElement = this; }
  setSelectionRange(start, end) { this.selectionStart = start; this.selectionEnd = end; }
  dispatchEvent(event) { this.event = event; }
  listeners = {};
  fields = {};
  addEventListener(name, fn) { this.listeners[name] = fn; }
  click(dataset = {}) {
    this.listeners.click({ target: { closest: () => ({ dataset }) }, stopPropagation() {} });
  }
  cloneNode() { return new Element(this.id); }
  replaceWith(next) { nodes.set(this.id, next); }
  replaceChildren(child) { this.child = child; this.innerHTML = ""; }
  querySelector(selector) { return this.fields[selector] ??= new Element(selector); }
  append() {}
  appendChild() {}
  setAttribute(key, value) { this[key] = String(value); }
  remove() { this.removed = true; }
}
function el(id) {
  if (!nodes.has(id)) nodes.set(id, new Element(id));
  return nodes.get(id);
}
const views = ["workbench", "classic", "palettes"].map((wsView) => {
  const button = el(wsView);
  button.dataset = { wsView };
  return button;
});
globalThis.document = {
  getElementById: el,
  createElement: () => new Element(),
  querySelectorAll: (selector) => selector === ".ide-view-btn" ? views : [],
};
globalThis.window = new Element();
window.innerWidth = 1440;
const storage = new Map();
window.localStorage = { setItem: (k, v) => storage.set(k, v), getItem: k => storage.get(k) };
const requests = [];
globalThis.fetch = (url) => new Promise((resolve, reject) => {
  requests.push({ url, reject, send: (body) => resolve(Response.json(body)) });
});
const flush = () => new Promise((resolve) => setImmediate(resolve));
async function reply(url, body) {
  await flush();
  const request = requests.shift();
  assert.equal(request?.url, url);
  request.send(body);
  await flush();
}
const jump = (jumpId) => el("inspector-body").click({ jumpId });
const close = (closeTab) => el("ide-tabs").click({ closeTab });
const detail = (id, details) => reply(`/api/ide/resource?id=${id}`, { details });
const mount = () => el("ide-mount");
await import("../../main/resources/sozo/sozostudio/web/ide/shell.js");
await reply("/api/status", {});
const resources = [
  { id: "a", label: "A", refs: [{ id: "b" }] },
  { id: "b", label: "B" },
  { id: "play", kind: "test" },
  { id: "friendly", kind: "palette", label: "Forest", paletteId: "pal_b" },
  { id: "legacy", kind: "palette", label: "pal_b" },
  { id: "missing", kind: "palette", paletteId: "pal_missing" },
  { id: "map", kind: "map" },
  { id: "script", kind: "lua", symbols: ["start"] },
];
await reply("/api/ide/resources", { resources });

// Closing the sole tab must also invalidate a pending boot load.
const bootMount = mount();
close("a");
assert.notEqual(bootMount, mount());
await detail("a", "closed");
assert.match(mount().innerHTML, /No open resources/);
assert.equal(el("ins-details").textContent, "No resource open.");

jump("a");
assert.match(el("ins-outbound").innerHTML, /data-jump-id="b"/);
const late = requests.shift();
jump("b");
await detail("b", "newest");
late.send({ details: "older" });
await flush();
assert.match(mount().innerHTML, /newest/);
assert.equal(el("ins-details").textContent, "newest");
assert.equal(el("sb-resource").textContent, "b");

jump("b");
const failed = requests.shift();
jump("b");
await detail("b", "reloaded");
failed.reject(new Error("obsolete"));
await flush();
assert.match(mount().innerHTML, /reloaded/);
assert.notEqual(el("sb-message").textContent, "obsolete");
console.log("PASS: close, reference jumps and same-id reloads ignore late replies and errors");

jump("play");
await detail("play", "async");
const pendingRoot = mount().child;
const status = requests.shift();
jump("a");
await detail("a", "current");
status.send({});
await flush();
assert.equal(pendingRoot.removed, true);
assert.match(mount().innerHTML, /current/);
const completed = mount();
el("classic").click();
el("workbench").click();
assert.equal(mount(), completed);
jump("b");
el("classic").click();
await detail("b", "cancelled");
assert.doesNotMatch(mount().innerHTML, /cancelled/);
el("workbench").click();
await detail("b", "resumed");
assert.match(mount().innerHTML, /resumed/);
console.log("PASS: dispose late mounts and resume only unfinished workbench loads");

jump("a");
await reply("/api/ide/resource?id=a", { editable: true, text: "draft" });
const editor = mount().child;
const input = editor.querySelector("#ed-textarea");
input.value = "edited";
input.listeners.input();
el("classic").click();
el("workbench").click();
assert.equal(mount().child, editor);
let prompts = 0;
window.confirm = () => ++prompts > 1;
jump("a");
assert.equal(prompts, 1);
assert.equal(requests.length, 0);
editor.querySelector("#ed-reload-latest").click();
const refresh = requests.shift();
el("btn-hist-back").click();
assert.equal(prompts, 2);
await detail("b", "previous");
refresh.send({ resources: [] });
await flush();
input.listeners.input();
assert.doesNotMatch(el("ide-tabs").innerHTML, /ide-tab-dirty/);
assert.match(mount().innerHTML, /previous/);
assert.equal(requests.length, 0);
console.log("PASS: guard dirty same-id reloads, history and stale editor callbacks");

const list = { palettes: [{ id: "pal_a" }, { id: "pal_b" }] };
const palette = (id) => ({ id, rows: [["0x0000", "0x001f"]] });
for (const id of ["missing", "legacy", "friendly"]) {
  jump(id);
  await detail(id, id);
  await reply("/api/palettes", list);
  if (id === "missing") assert.match(mount().innerHTML, /Palette not found/);
  else await reply("/api/palettes/pal_b", palette("pal_b"));
}
const field = (name) => mount().querySelector(`#ide-pal-${name}`);
const select = (value) => field("sel").listeners.change({ target: { value } });
select("pal_a");
const slow = requests.shift();
assert.equal(field("save").disabled, true);
field("save").click();
select("pal_b");
await reply("/api/palettes/pal_b", palette("pal_b"));
slow.send(palette("pal_a"));
await flush();
assert.equal(field("save").disabled, false);
el("palettes").click();
await reply("/api/palettes", list);
await reply("/api/palettes/pal_a", palette("pal_a"));
el("workbench").click();
field("save").click();
assert.equal(requests.shift().url, "/api/palettes/pal_b");
assert.equal(requests.length, 0);
console.log("PASS: explicit and legacy palette selection, late loads and independent lab targets");

const key = (target, key, modifiers = {}) => {
  let handled = false;
  target.listeners.keydown({ key, ...modifiers, target, preventDefault: () => { handled = true; } });
  assert.ok(handled, key);
};
const choose = text => {
  const input = el('qo-input');
  input.value = text;
  input.listeners.input();
  key(input, 'Enter');
};
key(window, 'p', { ctrlKey: true });
choose('start');
await detail('script', 'opened by alias');
assert.equal(el('sb-resource').textContent, 'script');
jump('a');
await detail('a', 'A');
key(window, 'F12');
await detail('b', 'B');
key(window, 'F12', { shiftKey: true });
choose('');
await detail('a', 'A');
key(window, 'p', { ctrlKey: true, shiftKey: true });
choose('Dock Explorer');
assert.equal(el('ide-explorer').style.order, 4);
key(el('resize-explorer'), 'ArrowLeft');
assert.equal(el('resize-explorer')['aria-valuenow'], '264');
console.log('PASS: shortcuts, aliases, definitions, references and keyboard docking');

jump('map');
await reply('/api/ide/resource?id=map', { grid: { objects: [
  { label: 'Linked', script: 'script', line: 2 },
] } });
const map = mount();
el('btn-split').click();
choose('script');
const obsolete = requests.shift();
el('close-split').click();
el('btn-split').click();
choose('script');
await reply('/api/ide/resource?id=script', { editable: true, text: 'before' });
const split = el('split-mount').child;
obsolete.send({ editable: true, text: 'obsolete' });
await flush();
assert.equal(el('split-mount').child, split);
const script = split.querySelector('#ed-textarea');
script.value = 'after\nsecond';
script.listeners.input();
window.confirm = () => false;
el('close-split').click();
jump('a');
close('map');
el('btn-hist-back').click();
assert.equal(requests.length, 0);
assert.equal(mount(), map);
assert.equal(el('split-mount').child, split);
assert.equal(script.value, 'after\nsecond');
// A second object in the same script jumps without dropping or reloading dirty edits.
el('btn-split').click();
choose('Linked');
assert.equal(script.selectionStart, 6);
script.listeners.selectionchange();
assert.equal(map.event.type, 'map-select');
assert.deepEqual(map.event.detail, { script: 'script', line: 2 });
assert.equal(requests.length, 0);
console.log('PASS: script split ignores late loads; cancel protects both mounted panes');

const reload = async project_dir => {
  await import(`../../main/resources/sozo/sozostudio/web/ide/shell.js?project=${project_dir}`);
  await reply('/api/status', { project_dir });
  await reply('/api/ide/resources', { resources });
};
await reload(null);
await detail('map', 'restored');
await reply('/api/ide/resource?id=script', { editable: true, text: 'before' });
assert.equal(el('resize-explorer')['aria-valuenow'], '264');
assert.equal(el('ide-explorer').style.order, 4);
assert.equal(el('split-mount').child.querySelector('#ed-textarea').value, 'before');
assert.match(el('ide-tabs').innerHTML, /data-tab-id="friendly"/);
await reload('other');
await detail('a', 'different project');
assert.doesNotMatch(el('ide-tabs').innerHTML, /data-tab-id="friendly"/);
assert.equal(el('resize-explorer')['aria-valuenow'], '248');
assert.equal(el('ide-explorer').style.order, -4);
console.log('PASS: per-project docking, tab and split persistence without drafts');

const savedLayout = new Map(storage);
await import('../../main/resources/sozo/sozostudio/web/ide/shell.js?second-map');
await reply('/api/status', {});
await reply('/api/ide/resources', { resources });
const bootDetail = requests.shift();
assert.equal(bootDetail.url, '/api/ide/resource?id=map');
jump('map');
await detail('map', 'reopened');
bootDetail.send({ details: 'old' });
await flush();
assert.match(mount().innerHTML, /reopened/);
assert.equal(requests.length, 0); // obsolete boot cannot reopen the saved split
for (const [k, v] of savedLayout) storage.set(k, v);
await import('../../main/resources/sozo/sozostudio/web/ide/shell.js?early-tool');
el('classic').click();
await reply('/api/status', {});
await reply('/api/ide/resources', { resources });
assert.equal(requests.length, 0);
assert.equal(el('ide-explorer').style.order, 4);
el('workbench').click();
await detail('map', 'deferred');
assert.match(mount().innerHTML, /deferred/);
console.log('PASS: early workspace selection restores project layout without stealing focus');
