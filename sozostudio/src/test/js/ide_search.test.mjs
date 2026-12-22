import assert from 'node:assert/strict';
import test from 'node:test';
import {
  searchProject, previewReplace, SearchHistory, mountSearch,
} from '../../main/resources/sozo/sozostudio/web/ide/search.js';

function fixture(texts) {
  const resources = Object.keys(texts).map(id => ({ id }));
  const db = Object.fromEntries(resources.map(({ id }) =>
    [id, { id, text: texts[id], revision: 1, editable: true }]));
  const dirty = new Set(), conflicts = new Set(), posts = [], refreshed = [];
  const ctx = {
    resources, db, dirty, conflicts, posts, refreshed,
    isDirty: id => dirty.has(id),
    async get(url) {
      const { pathname, searchParams } = new URL(url, 'https://example.invalid');
      if (pathname === '/api/ide/search') {
        if (ctx.results) return ctx.results;
        throw Object.assign(new Error('Unavailable'), { status: 404 });
      }
      assert.equal(pathname, '/api/ide/resource');
      return { ...db[searchParams.get('id')] };
    },
    async post(url, { id, text, revision }) {
      assert.equal(url, '/api/ide/resource');
      posts.push(id);
      if (conflicts.has(id) || revision !== db[id].revision) {
        throw Object.assign(new Error('Conflict'), { status: 409 });
      }
      return db[id] = { ...db[id], text, revision: revision + 1 };
    },
    afterSearchEdit: ids => refreshed.push(ids),
  };
  return ctx;
}

async function plan(ctx, from, to) {
  const { hits } = await searchProject(ctx, from);
  return previewReplace(ctx, hits, from, to);
}

test('server index receives encoded literal without loading any resources', async () => {
  const ctx = { get: async url => {
    assert.equal(url, '/api/ide/search?q=%26%2B%23');
    return { results: [{ id: 'script', line: 1, text: '&+#' }], truncated: true };
  } };
  const { hits, notes } = await searchProject(ctx, '&+#');
  assert.equal(hits.length, 1);
  assert.match(notes[0], /Partial/);
  await assert.rejects(searchProject(ctx, ''), /single line/);
  await assert.rejects(searchProject({ get: async () => { throw new Error('Offline'); } }, 'x'), /Offline/);
});

test('fallback bounds concurrency, resources and results', async () => {
  let reads = 0, inflight = 0, peak = 0;
  const ctx = fixture(Object.fromEntries(Array.from({ length: 500 }, (_, i) => [i, 'x'])));
  const get = ctx.get;
  ctx.get = async url => {
    if (url.startsWith('/api/ide/search')) return get(url);
    reads++;
    peak = Math.max(++inflight, peak);
    const detail = await get(url);
    inflight--;
    return detail;
  };
  assert.equal((await searchProject(ctx, 'x')).hits.length, 200);
  assert.equal(reads, 200);
  assert.equal(peak, 4);
  const many = await searchProject(fixture({ a: 'x\n'.repeat(600) }), 'x');
  assert.equal(many.hits.length, 500);
  assert.match(many.notes.join(' '), /limit/);
});

test('preview preserves mixed line endings and treats both strings literally', async () => {
  const ctx = fixture({ 'a & #': 'a.*\r\nA.*a.*\naaa\r' });
  const { changes, rows } = await plan(ctx, 'A.*', '$&$1');
  assert.equal(changes[0].after, '$&$1\r\n$&$1$&$1\naaa\r');
  assert.deepEqual(rows.map(r => r.line), [1, 2]);
  assert.deepEqual(ctx.posts, []);
});

test('only returned lines are changed; mismatches and unsupported resources are skipped', async () => {
  const ctx = fixture({ a: 'x\nx', b: 'x', c: 'x', d: 'x', e: 'x' });
  ctx.results = { results: ctx.resources.map(({ id }) => ({ id, line: 1, text: 'x' })) };
  ctx.db.b.editable = false;
  ctx.db.c.text = 'xx';
  delete ctx.db.d.revision;
  ctx.dirty.add('e');
  const { changes, notes } = await plan(ctx, 'x', '');
  assert.deepEqual(changes.map(e => e.after), ['\nx']);
  assert.equal(notes.length, 4);
});

test('re-checks text, revision and dirty status at save and reports a racing conflict', async () => {
  const ctx = fixture({ a: 'x', b: 'x', c: 'x', d: 'x', e: 'x' });
  const { changes } = await plan(ctx, 'x', 'y');
  ctx.db.a.revision++;
  ctx.db.b.text = 'other';
  ctx.dirty.add('c');
  ctx.conflicts.add('d');
  const history = new SearchHistory();
  const { saved, notes } = await history.write(ctx, 'apply', changes);
  assert.deepEqual(saved, ['e']);
  assert.equal(notes.length, 4);
  assert.deepEqual(ctx.posts, ['d', 'e']);
  assert.deepEqual(ctx.refreshed, [['e']]);
  await history.write(ctx, 'undo');
  assert.equal(ctx.db.e.text, 'x');
  assert.equal(ctx.db.b.text, 'other');
  assert.deepEqual(ctx.posts, ['d', 'e', 'e']);
});

test('multi-step history tracks increasing revisions and drops redo after a new edit', async () => {
  const ctx = fixture({ script: 'one' });
  const history = new SearchHistory();
  for (const [from, to] of [['one', 'two'], ['two', 'three']]) {
    await history.write(ctx, 'apply', (await plan(ctx, from, to)).changes);
  }
  for (const [action, expected] of [['undo', 'two'], ['undo', 'one'], ['redo', 'two'], ['redo', 'three'], ['undo', 'two']]) {
    assert.deepEqual((await history.write(ctx, action)).notes, []);
    assert.equal(ctx.db.script.text, expected);
  }
  await history.write(ctx, 'apply', (await plan(ctx, 'two', 'new')).changes);
  assert.equal(history.redo.length, 0);
});

test('partial undo remains retryable and cannot overwrite an external change', async () => {
  const ctx = fixture({ a: 'x', b: 'x' });
  const history = new SearchHistory();
  await history.write(ctx, 'apply', (await plan(ctx, 'x', 'y')).changes);
  ctx.dirty.add('a');
  assert.deepEqual((await history.write(ctx, 'undo')).saved, ['b']);
  ctx.dirty.clear();
  assert.deepEqual((await history.write(ctx, 'undo')).saved, ['a']);
  ctx.db.a.revision++;
  assert.deepEqual((await history.write(ctx, 'redo')).saved, []);
  assert.equal(ctx.db.a.text, 'x');
});

test('mount requires explicit confirmation, invalidates edited previews and opens line links', async t => {
  const controls = new Map();
  function element() {
    return {
      value: '', children: [],
      focus() {},
      append(child) { this.children.push(child); },
      replaceChildren(...children) { this.children = children; },
      querySelector(selector) {
        if (!controls.has(selector)) controls.set(selector, element());
        return controls.get(selector);
      },
    };
  }
  globalThis.document = { createElement: element };
  globalThis.window = { confirm: () => false };
  t.after(() => { delete globalThis.document; delete globalThis.window; });
  const ctx = fixture({ script: 'one\ntwo' });
  const opened = [];
  ctx.open = (...args) => opened.push(args);
  mountSearch(element(), ctx);
  const $ = selector => controls.get(selector);
  const settle = () => new Promise(resolve => setImmediate(resolve));
  $('input[type=search]').value = 'two';
  $('input[type=text]').value = 'three';
  $('form').onsubmit({ preventDefault() {} });
  await settle();
  $('.ps-list').children.at(-1).onclick();
  assert.deepEqual(opened, [['script', 2]]);
  $('.ps-preview').onclick();
  await settle();
  assert.equal($('.ps-apply').disabled, false);
  $('.ps-apply').onclick();
  assert.deepEqual(ctx.posts, []);
  $('input[type=text]').value = 'four';
  $('input[type=text]').oninput();
  assert.equal($('.ps-apply').disabled, true);
  $('.ps-preview').onclick();
  await settle();
  window.confirm = () => true;
  $('.ps-apply').onclick();
  await settle();
  assert.equal(ctx.db.script.text, 'one\nfour');
  assert.equal($('.ps-apply').disabled, true);
  assert.equal($('.ps-undo').disabled, false);
});

test('undo never bridges an unobserved revision even when external bytes are identical', async () => {
  const ctx = fixture({ a: 'x' });
  const history = new SearchHistory();
  await history.write(ctx, 'apply', (await plan(ctx, 'x', 'y')).changes);
  ctx.db.a.revision++;
  await history.write(ctx, 'apply', (await plan(ctx, 'y', 'z')).changes);
  assert.deepEqual((await history.write(ctx, 'undo')).saved, ['a']);
  assert.deepEqual((await history.write(ctx, 'undo')).saved, []);
  assert.equal(ctx.db.a.text, 'y');
});

test('successful replacements also capture prior text in editor history', async t => {
  const storage = new Map();
  globalThis.localStorage = {
    getItem: key => storage.get(key),
    setItem: (key, value) => storage.set(key, value),
  };
  t.after(() => { delete globalThis.localStorage; });
  const ctx = fixture({ script: 'before' });
  ctx.projectKey = 'project';
  const history = new SearchHistory();
  await history.write(ctx, 'apply', (await plan(ctx, 'before', 'after')).changes);
  const [entry] = JSON.parse([...storage.values()][0]);
  assert.equal(entry.text, 'before');
  assert.equal(entry.revision, 1);
});
