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
  { id: "tbl_data", kind: "data", label: "Items" },
  { id: "tbl_stats", kind: "stats", label: "Metrics" },
  { id: "tbl_plain", kind: "data", label: "Plain" },
  { id: "bgm_01", kind: "audio", label: "Track 01" },
  { id: "gal_01", kind: "data", label: "Sprite Sheet Gallery" },
  { id: "spr_anim", kind: "sprite", label: "Animated Sprite" },
  { id: "spr_static", kind: "sprite", label: "Static Sprite" },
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

// Structured detail.table viewer on read-only data/stats resources (filtering, sorting, XSS, fallback).
jump('tbl_data');
await reply('/api/ide/resource?id=tbl_data', {
  editable: false,
  details: 'Summary <ok>',
  originalImageUrl: '/img/orig.png',
  imageUrl: '/img/cur.png',
  text: 'RAW_SEARCH_ONLY_TEXT',
  table: {
    caption: 'Records <b>&</b> "all"',
    columns: [
      { key: 'id', label: 'ID', numeric: true },
      'Name',
      { key: 'hex', label: 'Addr <0>', align: 'center' },
      { key: 'toString', label: 'Own', align: 'invalid' },
    ],
    rows: [
      { id: 10, Name: 'item10', hex: '0x0010' },
      { id: 2, Name: 'Item2', hex: '0x0002', toString: 'alpha' },
      { id: 0, Name: '<img src=x onerror=1>', hex: '0x000a', toString: false },
      { id: null, Name: 'beta', hex: '-0x10', toString: 0 },
      { id: -5.5, Name: 'gamma', hex: '0x00FF', toString: '' },
    ],
  },
});
const tblHtml = mount().innerHTML;
assert.match(tblHtml, /ide-fallback-wrap has-table/);
assert.match(tblHtml, /Summary &lt;ok&gt;/);
assert.match(tblHtml, /\/img\/orig\.png/);
assert.match(tblHtml, /\/img\/cur\.png/);
assert.doesNotMatch(tblHtml, /RAW_SEARCH_ONLY_TEXT/);
assert.doesNotMatch(tblHtml, /ide-code-view/);
assert.match(tblHtml, /Records &lt;b&gt;&amp;&lt;\/b&gt; &quot;all&quot;/);
assert.match(tblHtml, /Addr &lt;0&gt;/);
assert.match(tblHtml, /&lt;img src=x onerror=1&gt;/);
assert.doesNotMatch(tblHtml, /<img src=x/);
assert.doesNotMatch(tblHtml, /function toString/);
assert.match(tblHtml, /class="align-right" data-col-idx="0" aria-sort="none"/);
assert.match(tblHtml, /class="align-center" data-col-idx="2" aria-sort="none"/);
assert.match(tblHtml, /class="align-left" data-col-idx="3" aria-sort="none"/);
assert.match(tblHtml, /<td class="align-right is-num">0<\/td>/);
assert.match(tblHtml, /<td class="align-left">false<\/td>/);
assert.match(tblHtml, />5 rows<\/span>/);
assert.equal(mount().listeners.click, undefined);
assert.equal(mount().listeners.input, undefined);

const tblView = mount().querySelector('.ide-table-view');
const tblFilter = tblView.querySelector('.ide-table-filter');
const tblCount = tblView.querySelector('.ide-table-count');
const tblHead = tblView.querySelector('.ide-table-head');
const tblBody = tblView.querySelector('.ide-table-body');
const colCells = (idx) =>
  [...tblBody.innerHTML.matchAll(/<tr>(.*?)<\/tr>/g)].map((r) =>
    [...r[1].matchAll(/<td[^>]*>([^<]*)<\/td>/g)][idx]?.[1]
  );

// Numeric column sort: asc -> desc -> asc (null/empty stays last).
tblHead.click({ sortCol: '0' });
assert.equal(tblHead.querySelector('th[data-col-idx="0"]')['aria-sort'], 'ascending');
assert.deepEqual(colCells(0), ['-5.5', '0', '2', '10', '']);
tblHead.click({ sortCol: '0' });
assert.equal(tblHead.querySelector('th[data-col-idx="0"]')['aria-sort'], 'descending');
assert.deepEqual(colCells(0), ['10', '2', '0', '-5.5', '']);
tblHead.click({ sortCol: '0' });
assert.equal(tblHead.querySelector('th[data-col-idx="0"]')['aria-sort'], 'ascending');

// Auto-numeric hex column sort (without numeric: true).
tblHead.click({ sortCol: '2' });
assert.equal(tblHead.querySelector('th[data-col-idx="0"]')['aria-sort'], 'none');
assert.equal(tblHead.querySelector('th[data-col-idx="2"]')['aria-sort'], 'ascending');
assert.deepEqual(colCells(2), ['-0x10', '0x0002', '0x000a', '0x0010', '0x00FF']);

// Case-insensitive natural string sort.
tblHead.click({ sortCol: '1' });
assert.deepEqual(colCells(1), ['&lt;img src=x onerror=1&gt;', 'beta', 'gamma', 'Item2', 'item10']);

// Live filter across all cells (no cross-cell false match) and count updates.
tblFilter.value = '  ITEM ';
tblFilter.listeners.input();
assert.equal(tblCount.textContent, '2 / 5 rows');
assert.deepEqual(colCells(1), ['Item2', 'item10']);
tblFilter.value = 'item2 0x0002';
tblFilter.listeners.input();
assert.equal(tblCount.textContent, '0 / 5 rows');
assert.match(tblBody.innerHTML, /No matching rows/);
tblFilter.value = '';
tblFilter.listeners.input();
assert.equal(tblCount.textContent, '5 rows');

// Stats kind with array rows and singular count.
jump('tbl_stats');
await reply('/api/ide/resource?id=tbl_stats', {
  table: { columns: ['Key', { key: 'val', label: 'Value', numeric: true }], rows: [['Only', 42]] },
});
assert.match(mount().innerHTML, />1 row<\/span>/);
assert.match(mount().innerHTML, /<td class="align-left">Only<\/td><td class="align-right is-num">42<\/td>/);

// Without detail.table (or malformed table), preserve the exact <pre> fallback.
jump('tbl_plain');
await reply('/api/ide/resource?id=tbl_plain', { text: 'plain line', table: { columns: [] } });
assert.match(mount().innerHTML, /<pre class="ide-code-view">plain line<\/pre>/);
assert.doesNotMatch(mount().innerHTML, /ide-table-view/);
console.log('PASS: detail.table viewer renders, filters, sorts, escapes and preserves <pre> fallback');

// Inline detail.audio player (safe relative URLs, loop toggle, download link, escaping, composition).
jump('bgm_01');
await reply('/api/ide/resource?id=bgm_01', {
  details: 'Looping <b>BGM</b>',
  imageUrl: '/img/cover.png',
  text: 'SEARCH_ONLY_AUDIO_TEXT',
  audio: {
    src: '/api/ide/audio?id=bgm_01&fmt=wav',
    title: 'Theme <1> & "Intro"',
    kind: 'bgm',
    loop: true,
    mime: 'audio/wav',
    downloadUrl: '/api/ide/audio?id=bgm_01&fmt=spc',
    downloadName: 'track_01 <demo>.spc',
  },
  gallery: [
    { src: '/img/frame0.png', label: 'Frame 0' },
  ],
  table: { columns: ['Key', 'Value'], rows: [['Offset', '0x10000']] },
});
const audioHtml = mount().innerHTML;
assert.match(audioHtml, /<section class="ide-audio-view"/);
assert.match(audioHtml, /Theme &lt;1&gt; &amp; &quot;Intro&quot;/);
assert.match(audioHtml, /class="ide-badge ide-audio-kind">bgm<\/span>/);
assert.match(audioHtml, /<audio class="ide-audio-el" controls preload="metadata" loop>/);
assert.match(audioHtml, /<source src="\/api\/ide\/audio\?id=bgm_01&amp;fmt=wav" type="audio\/wav">/);
assert.match(audioHtml, /<input type="checkbox" class="ide-audio-loop" checked>/);
assert.match(audioHtml, /<a class="ide-btn ide-audio-download" href="\/api\/ide\/audio\?id=bgm_01&amp;fmt=spc" download="track_01 &lt;demo&gt;\.spc">Download<\/a>/);
assert.match(audioHtml, /\/img\/cover\.png/);
assert.match(audioHtml, /Looping &lt;b&gt;BGM&lt;\/b&gt;/);
assert.match(audioHtml, /<section class="ide-gallery-view"/);
assert.match(audioHtml, /<section class="ide-table-view"/);
assert.doesNotMatch(audioHtml, /SEARCH_ONLY_AUDIO_TEXT/);
assert.doesNotMatch(audioHtml, /ide-code-view/);
assert.equal(mount().listeners.change, undefined);
assert.equal(mount().listeners.click, undefined);

const audioView = mount().querySelector('.ide-audio-view');
const audioEl = audioView.querySelector('.ide-audio-el');
const loopInput = audioView.querySelector('.ide-audio-loop');
assert.equal(audioEl.loop, true);
assert.equal(loopInput.checked, true);
loopInput.checked = false;
loopInput.listeners.change();
assert.equal(audioEl.loop, false);
loopInput.checked = true;
loopInput.listeners.change();
assert.equal(audioEl.loop, true);

// Reject unsafe audio.downloadUrl, path-traversal downloadName, and unsafe audio.src (preserving <pre>).
jump('bgm_01');
await reply('/api/ide/resource?id=bgm_01', {
  audio: {
    src: '/audio/ok.wav',
    downloadUrl: '//evil.invalid/track.spc',
    downloadName: '../bad.spc',
    mime: 'bad/mime"onclick=1',
  },
});
const safeAudioHtml = mount().innerHTML;
assert.match(safeAudioHtml, /<source src="\/audio\/ok\.wav">/);
assert.doesNotMatch(safeAudioHtml, /ide-audio-download/);
assert.doesNotMatch(safeAudioHtml, /evil\.invalid/);
assert.doesNotMatch(safeAudioHtml, /onclick=/);
assert.equal(mount().querySelector('.ide-audio-view').querySelector('.ide-audio-el').loop, false);

jump('bgm_01');
await reply('/api/ide/resource?id=bgm_01', {
  audio: { src: '/audio/ok.wav', downloadUrl: '/audio/ok.spc', downloadName: '../bad.spc' },
});
assert.match(mount().innerHTML, /href="\/audio\/ok\.spc" download>Download<\/a>/);

for (const badSrc of [
  'https://evil.invalid/a.wav',
  '//evil.invalid/a.wav',
  '/\\evil.invalid/a.wav',
  'javascript:alert(1)',
  'data:audio/wav;base64,AA==',
  '/audio/has space.wav',
  '/audio/ctrl\n.wav',
  '/audio/nul\x00.wav',
  '',
]) {
  jump('bgm_01');
  await reply('/api/ide/resource?id=bgm_01', { text: 'FALLBACK_TEXT', audio: { src: badSrc } });
  assert.doesNotMatch(mount().innerHTML, /ide-audio-view/, `rejected ${JSON.stringify(badSrc)}`);
  assert.match(mount().innerHTML, /<pre class="ide-code-view">FALLBACK_TEXT<\/pre>/);
}
console.log('PASS: detail.audio player validates URLs, toggles loop, escapes, and composes cleanly');

// Responsive detail.gallery grid (filtering unsafe URLs, escaping, click-to-open, fallback).
jump('gal_01');
await reply('/api/ide/resource?id=gal_01', {
  details: 'Gallery summary',
  text: 'SEARCH_ONLY_GALLERY_TEXT',
  gallery: [
    { src: '/img/a.png', label: 'Hero <1>', caption: '16x16 "idle"', id: 'spr_static' },
    { src: '/img/b.png', caption: 'Static card' },
    { src: '/img/c.png', label: 'Empty id', id: '' },
    { src: '//evil.invalid/x.png', label: 'Blocked' },
    { src: 'https://evil.invalid/y.png', label: 'Blocked2' },
    { src: '/img/bad space.png', label: 'Blocked3' },
  ],
});
const galHtml = mount().innerHTML;
assert.match(galHtml, /<section class="ide-gallery-view"/);
assert.equal((galHtml.match(/<figure class="ide-gallery-card">/g) || []).length, 3);
assert.match(galHtml, /data-gallery-open="spr_static"/);
assert.match(galHtml, /Hero &lt;1&gt;/);
assert.match(galHtml, /16x16 &quot;idle&quot;/);
assert.match(galHtml, /Static card/);
assert.doesNotMatch(galHtml, /Blocked/);
assert.doesNotMatch(galHtml, /evil\.invalid/);
assert.doesNotMatch(galHtml, /SEARCH_ONLY_GALLERY_TEXT/);
assert.doesNotMatch(galHtml, /ide-code-view/);
assert.equal(mount().listeners.click, undefined);

const galView = mount().querySelector('.ide-gallery-view');
galView.click({});
assert.equal(requests.length, 0);
galView.click({ galleryOpen: 'spr_static' });
await reply('/api/ide/resource?id=spr_static', { imageUrl: '/img/static.png' });
assert.equal(el('sb-resource').textContent, 'spr_static');
assert.match(mount().innerHTML, /\/img\/static\.png/);
assert.doesNotMatch(mount().innerHTML, /No previewable content/);

// All-unsafe or empty gallery does not suppress detail.text fallback.
jump('gal_01');
await reply('/api/ide/resource?id=gal_01', {
  text: 'GALLERY_FALLBACK_TEXT',
  gallery: [{ src: 'https://evil.invalid/only.png' }, { src: '/a\tb.png' }],
});
assert.doesNotMatch(mount().innerHTML, /ide-gallery-view/);
assert.match(mount().innerHTML, /<pre class="ide-code-view">GALLERY_FALLBACK_TEXT<\/pre>/);
console.log('PASS: detail.gallery renders safe items, escapes text, opens target id, and preserves fallback');

// Sprite grid routing: kind === "sprite" with detail.grid mounts assist.js; without grid stays in fallback.
jump('spr_anim');
await reply('/api/ide/resource?id=spr_anim', {
  id: 'spr_anim',
  editable: false,
  grid: { layer: 'frames', width: 1, height: 1, cells: [0], animations: [] },
});
assert.match(mount().textContent, /editable grid and revision are required/i);
assert.doesNotMatch(mount().innerHTML, /ide-fallback-wrap/);
assert.equal(requests.length, 0);
console.log('PASS: kind === "sprite" with detail.grid routes to mountAssist while static sprites use fallback');
