import assert from "node:assert/strict";

// Run the real shell bindings with a tiny DOM and explicitly ordered HTTP replies.
const nodes = new Map();
class Element {
  constructor(id) { this.id = id; }
  classList = { toggle() {}, add() {}, remove() {} };
  innerHTML = "";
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
  setAttribute() {}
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
await reply("/api/ide/resources", { resources: [
  { id: "a", label: "A", refs: [{ id: "b" }] },
  { id: "b", label: "B" },
  { id: "play", kind: "test" },
  { id: "friendly", kind: "palette", label: "Forest", paletteId: "pal_b" },
  { id: "legacy", kind: "palette", label: "pal_b" },
  { id: "missing", kind: "palette", paletteId: "pal_missing" },
] });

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
