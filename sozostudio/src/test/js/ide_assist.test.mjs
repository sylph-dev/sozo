import test from 'node:test';
import assert from 'node:assert/strict';
import { mountAssist } from '../../main/resources/sozo/sozostudio/web/ide/assist.js';

function fixture(t, kind = 'actor') {
  const requests = [], splits = [], sources = [], frames = [], links = [];
  const control = () => ({
    value: '', style: {}, parentElement: {},
    replaceChildren(...options) { this.value = options[0]?.value ?? ''; },
  });
  const context = {
    drawImage(img) { if (img.src) frames.push(img.src); },
    fillRect() {}, strokeRect() {}, beginPath() {}, rect() {}, fill() {},
  };
  const canvas = {
    ...control(), getContext: () => context, setPointerCapture() {},
    getBoundingClientRect: () => ({ left: 0, top: 0, width: 40, height: 20 }),
  };
  const areas = [control(), control(), control()];
  const view = { scrollLeft: 0, scrollTop: 0, clientWidth: 10, clientHeight: 10 };
  canvas.clientWidth = 40; canvas.clientHeight = 20;
  const els = { canvas, ".mapAssist-scroll": view, '[role=status]': control(), fieldset: control(), output: control(), pre: control() };
  const ui = {};
  const root = {
    querySelector: s => els[s], remove() {},
    querySelectorAll(s) {
      if (s === 'textarea') return areas;
      assert.equal(s, '[data-map]');
      for (const [, map] of this.innerHTML.matchAll(/data-map="(\w+)"/g)) ui[map] = { ...control(), dataset: { map } };
      ui.frame.value = 'none';
      return Object.values(ui);
    },
  };
  globalThis.document = { createElement: name => name === 'section' ? root : { getContext: () => context } };
  globalThis.Option = class { constructor(_, value) { this.value = String(value); } };
  globalThis.location = new URL('https://local.invalid/');
  globalThis.Image = class { set src(value) { sources.push(value); this.url = value; this.naturalWidth = 16; } get src() { return this.url; } };
  globalThis.confirm = () => false;
  const obj = { kind, id: 'one', label: 'A', x: 0, y: 0, width: 1, height: 1, editable: true, script: 'script', line: 4, research: 'entry' };
  const grid = {
    layer: 'main', width: 4, height: 2, cells: [1, 2, 3, 4, 1, 2, 3, 4], tileSize: 16,
    objects: [obj, { ...obj, id: 'two', line: 8, x: 3, editable: false }],
    brushes: [{ tile: 5, label: 'Water' }], collision: [0, 1, 1, 0, 1, 0, 0, 1],
    play: { warning: 'Restore?', captureWarning: 'Bind?' },
    animations: [{ x: 0, y: 0, ms: 100, frames: ['/sprite.png'] },
      { frames: ['https://unrelated.invalid/image', 'data:text/plain,example'] }],
  };
  let detail = { id: 'map', revision: 1, editable: true, grid };
  const container = new EventTarget();
  container.replaceChildren = () => {};
  const ctx = {
    resource: { id: 'map' }, detail, markDirty: dirty => { ctx.dirty = dirty; },
    openSplit: (...args) => splits.push(args), research: id => links.push(id),
    async post(url, body) {
      requests.push({ url, body });
      if (ctx.fail) throw new Error('Stale: checkpoint kept');
      if (url === '/api/ide/play') return { message: 'Ready' };
      assert.equal(url, '/api/ide/map');
      assert.equal(body.revision, detail.revision);
      const next = structuredClone(detail);
      for (const change of body.changes) {
        const i = 4 * change.y + change.x;
        assert.equal(next.grid.cells[i], change.before);
        next.grid.cells[i] = change.after;
      }
      for (const { id, x, y, beforeX, beforeY } of body.moves ?? []) {
        const o = next.grid.objects.find(o => o.id === id);
        assert.deepEqual([o.x, o.y], [beforeX, beforeY]);
        if (!ctx.unconfirmed) Object.assign(o, { x, y });
      }
      next.revision++;
      return detail = next;
    },
  };
  const cleanup = mountAssist(container, ctx);
  t.after(() => {
    cleanup();
    for (const key of ['document', 'location', 'Option', 'Image', 'confirm']) delete globalThis[key];
  });
  const drag = (from, to = from) => {
    const e = pos => ({ button: 0, pointerId: 1, clientX: 5 + pos % 4 * 10, clientY: pos < 4 ? 5 : 15 });
    canvas.onpointerdown(e(from)); canvas.onpointermove(e(to)); canvas.onpointerup(e(to));
  };
  const tool = value => { ui.tool.value = value; ui.tool.onchange(); };
  return { ui, ctx, view, canvas, container, splits, requests, drag, tool, links, areas, frames, sources,
    status: () => els['[role=status]'].textContent, current: () => detail.grid };
}

for (const kind of ['actor', 'trigger', 'door', 'camera', 'collision', 'zone']) {
  test(`${kind}: drag, approve, undo, redo and protect read-only objects`, async t => {
    const { ui, ctx, drag, requests, current } = fixture(t, kind);
    drag(3, 7);
    assert.equal(ctx.dirty, false);
    drag(0, 5);
    assert.equal(requests.length, 0);
    assert.equal(ctx.dirty, true);
    assert.equal(ui.play.disabled, true);
    await ui.approve.onclick();
    assert.deepEqual(requests[0].body.moves, [{ id: 'one', x: 1, y: 1, beforeX: 0, beforeY: 0 }]);
    assert.equal(current().objects[0].x, 1);
    await ui.undo.onclick();
    assert.equal(current().objects[0].x, 0);
    await ui.redo.onclick();
    assert.equal(current().objects[0].y, 1);
    assert.equal(ctx.dirty, false);
  });
}

test('inspector syncs to split and research without feedback', t => {
  const { ui, drag, splits, links, container } = fixture(t);
  drag(0);
  assert.deepEqual(splits, [['script', 4]]);
  ui.research.onclick();
  assert.deepEqual(links, ['entry']);
  container.dispatchEvent(new CustomEvent('map-select', { detail: { script: 'script', line: 8 } }));
  assert.equal(ui.object.value, 'two');
  assert.equal(splits.length, 1);
  assert.match(ui.info.textContent, /Read-only/);
});

test('semantic paint and collision swap: two levels of history and branch invalidation', async t => {
  const { ui, drag, tool, current } = fixture(t);
  tool('brush'); drag(4, 6); await ui.approve.onclick();
  assert.deepEqual(current().cells.slice(4), [5, 5, 5, 4]);
  tool('collision'); drag(4, 7); await ui.approve.onclick();
  assert.deepEqual(current().cells.slice(4), [4, 5, 5, 5]);
  await ui.undo.onclick(); await ui.undo.onclick();
  assert.deepEqual(current().cells.slice(4), [1, 2, 3, 4]);
  await ui.redo.onclick();
  assert.deepEqual(current().cells.slice(4), [5, 5, 5, 4]);
  drag(1, 2); await ui.approve.onclick();
  assert.equal(ui.redo.disabled, true);
});

test('reject stale or unconfirmed saves and preserve the staged move', async t => {
  const { ctx, drag, ui, status } = fixture(t);
  drag(0, 1); ctx.fail = true;
  await ui.approve.onclick();
  assert.match(status(), /Stale/);
  ctx.fail = false; ctx.unconfirmed = true;
  await ui.approve.onclick();
  assert.match(status(), /not confirmed/);
  assert.equal(ctx.dirty, true);
  assert.equal(ui.undo.disabled, true);
  ui.discard.onclick();
  assert.equal(ctx.dirty, false);
});

test('play and bind require consent, include revision and preserve checkpoint messages', async t => {
  const { ui, drag, ctx, requests, status } = fixture(t);
  drag(6); await ui.play.onclick(); await ui.capture.onclick();
  assert.equal(requests.length, 0);
  globalThis.confirm = () => true;
  await ui.capture.onclick();
  assert.equal(requests[0].body.capture, true);
  ctx.fail = true;
  await ui.play.onclick();
  assert.deepEqual(requests[1], { url: '/api/ide/play', body: { id: 'map', revision: 1, layer: 'main', x: 2, y: 1, consent: true } });
  assert.match(status(), /checkpoint kept/);
});

test('manual handoff rejects stale tokens and widen remains local until approved', async t => {
  const { ui, tool, drag, requests, areas, status, current } = fixture(t);
  tool('cells'); drag(0, 2);
  areas[0].value = 'widen'; ui.prepare.onclick();
  assert.equal(JSON.parse(areas[1].value).cells.length, 3);
  areas[2].value = '{"token":"stale"}'; ui.preview.onclick();
  assert.match(status(), /Invalid/);
  ui.wide.onclick();
  assert.equal(requests.length, 0);
  await ui.approve.onclick();
  assert.deepEqual(current().cells.slice(0, 3), [1, 1, 3]);
});

test('animation playback rejects unrelated origins and stops on toggle', t => {
  const { ui, frames, sources } = fixture(t);
  assert.deepEqual(sources, ['https://local.invalid/sprite.png']);
  ui.animate.checked = true; ui.animate.onchange();
  assert.deepEqual(frames, sources);
  ui.animate.checked = false; ui.animate.onchange();
  assert.deepEqual(frames, sources);
});

test('reveal script jumps, keyboard and inspector selection inside the map viewport', t => {
  const { ui, canvas, container, view } = fixture(t);
  container.dispatchEvent(new CustomEvent('map-select', { detail: { script: 'script', line: 8 } }));
  assert.equal(view.scrollLeft, 30);
  canvas.onkeydown({ key: 'ArrowDown', preventDefault() {} });
  assert.equal(view.scrollTop, 10);
  ui.object.value = 'one'; ui.object.onchange();
  assert.equal(view.scrollLeft, 0);
  assert.equal(view.scrollTop, 0);
});

test('clicking through a selected camera inspects the smaller actor', t => {
  const { ui, ctx, drag } = fixture(t, 'camera');
  ctx.detail.grid.objects[0].width = 4;
  ui.object.value = 'one'; ui.object.onchange();
  drag(3);
  assert.equal(ui.object.value, 'two');
  ui.object.value = 'one'; ui.object.onchange();
  drag(3, 7);
  assert.equal(ui.object.value, 'one');
  assert.equal(ctx.dirty, true);
});

test('history retains at most 100 approved steps', async t => {
  const { ui, tool, drag } = fixture(t);
  tool('collision');
  for (let i = 0; i < 101; i++) { drag(0, 1); await ui.approve.onclick(); }
  for (let i = 0; i < 100; i++) await ui.undo.onclick();
  assert.equal(ui.undo.disabled, true);
  assert.equal(ui.redo.disabled, false);
});

test('renders tileset atlas artwork underneath overlays and previews proposed target tiles', t => {
  const draws = [];
  const fills = [];
  const images = [];
  const control = () => ({
    value: '', style: {}, parentElement: {},
    replaceChildren(...options) { this.value = options[0]?.value ?? ''; },
  });
  const context = {
    drawImage(...args) { draws.push(args); },
    fillRect(...args) { fills.push({ style: this.fillStyle, args }); },
    strokeRect() {}, beginPath() {}, rect() {}, fill() {},
  };
  const canvas = {
    ...control(), getContext: () => context, setPointerCapture() {},
    getBoundingClientRect: () => ({ left: 0, top: 0, width: 32, height: 16 }),
    clientWidth: 32, clientHeight: 16,
  };
  const view = { scrollLeft: 0, scrollTop: 0, clientWidth: 32, clientHeight: 16 };
  const els = { canvas, '.mapAssist-scroll': view, '[role=status]': control(), fieldset: control(), output: control(), pre: control() };
  const ui = {};
  const root = {
    querySelector: s => els[s], remove() {},
    querySelectorAll(s) {
      if (s === 'textarea') return [control(), control(), control()];
      for (const [, map] of this.innerHTML.matchAll(/data-map="(\w+)"/g)) ui[map] = { ...control(), dataset: { map } };
      ui.frame.value = 'none';
      return Object.values(ui);
    },
  };
  globalThis.document = { createElement: name => name === 'section' ? root : { getContext: () => context } };
  globalThis.Option = class { constructor(_, value) { this.value = String(value); } };
  globalThis.location = new URL('https://local.invalid/');
  globalThis.Image = class {
    constructor() { images.push(this); }
    set src(value) { this._src = value; }
    get src() { return this._src; }
  };
  t.after(() => {
    for (const k of ['document', 'Option', 'location', 'Image']) delete globalThis[k];
  });

  const detail = {
    id: 'm1', revision: 1, editable: true,
    grid: {
      layer: 'bg1', width: 2, height: 1, cells: [0, 1], tileSize: 16,
      tilesetUrl: '/tiles/atlas.png',
      previewUrl: 'https://evil.invalid/blocked.png',
      brushes: [{ tile: 1, label: 'Floor' }],
    },
  };
  const container = new EventTarget();
  container.replaceChildren = () => {};
  const cleanup = mountAssist(container, { resource: { id: 'm1' }, detail, markDirty() {} });

  // Cross-origin previewUrl is rejected; same-origin tilesetUrl is requested
  assert.equal(images.length, 1);
  assert.equal(images[0].src, 'https://local.invalid/tiles/atlas.png');

  // Before atlas finishes loading, staged diff falls back to solid amber fill
  ui.tool.value = 'brush'; ui.tool.onchange();
  ui.brush.value = '1';
  canvas.onkeydown({ key: 'Enter', preventDefault() {} });
  assert.ok(fills.some(f => f.style === '#ffb300bb'));

  // Once atlas loads, 9-arg cropped tile draws populate base and proposed tile preview (sx=16 for tile 1)
  draws.length = 0;
  fills.length = 0;
  images[0].naturalWidth = 32;
  images[0].naturalHeight = 16;
  images[0].onload();
  assert.ok(draws.some(a => a.length === 9 && a[0] === images[0] && a[1] === 16 && a[5] === 0));
  assert.ok(fills.some(f => f.style === '#ffb30055'));

  cleanup();
});
