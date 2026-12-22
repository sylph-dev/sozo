import assert from 'node:assert/strict';
import test from 'node:test';
import {
  bufferReferences, describeSymbol, editStack, indexSymbols, localHistory,
  rememberRevision, symbolAt, mountEditor,
} from '../../main/resources/sozo/sozostudio/web/ide/editor.js';

const index = indexSymbols([
  {id: 'actor:guide', symbols: ['guide'], kind: 'actor', help: 'Starts the quest.'},
  {id: 'init', refs: [{id: 'actor:guide', line: 8}],
    research: [{type: 'flag', symbol: 'FLAG_A', notes: 'First encounter'}]},
]);

test('Lua context, actor aliases, flag research and backlink source lines', () => {
  const text = 'print("actor:guide")\nif FLAG_A then guide() end';
  assert.match(describeSymbol(symbolAt(text, 1, index), index), /print\(/);
  assert.equal(symbolAt(text, 12, index), 'actor:guide');
  assert.match(describeSymbol(symbolAt(text, text.indexOf('FLAG'), index), index), /First encounter/);
  const name = symbolAt(text, text.lastIndexOf('guide') + 2, index);
  assert.match(describeSymbol(name, index), /Starts the quest/);
  assert.deepEqual(index.incoming.get(index.names.get(name)[0].id), [{id:'init', label:'init', line:8}]);
  assert.match(describeSymbol(name, index, [{name,kind:'local',line:3}]), /line 3/);
  assert.equal(describeSymbol('constructor', index), '');
});

test('references use literal member names, whole tokens and one-based source lines', () => {
  assert.deepEqual(bufferReferences('a.b()\naxB()\na.b_1()\n a.b()', 'a.b'), [
    {line:1, label:'a.b()'}, {line:4, label:'a.b()'},
  ]);
});

test('undo and redo preserve caret, ignore no-ops, invalidate abandoned branches', () => {
  const edits = editStack('a');
  edits.push('abc', 2);
  edits.push('abc', 1);
  edits.push('abcd', 3);
  assert.deepEqual(edits.step(-1), {text:'abc', caret:2});
  assert.equal(edits.step(-1).text, 'a');
  assert.equal(edits.step(-1), null);
  assert.equal(edits.step(1).text, 'abc');
  edits.push('xyz', 0);
  assert.equal(edits.canRedo, false);
  assert.equal(edits.step(1), null);
  assert.equal(edits.canUndo, true);
});

test('local snapshots are bounded, revision tagged, project/resource scoped and tolerate denied storage', () => {
  const store = new Map();
  globalThis.localStorage = {getItem:key=>store.get(key),setItem:(k,v)=>store.set(k,v)};
  try {
    for (let i=0; i<25; ++i) rememberRevision('a', 'b', String(i), 'rev1');
    rememberRevision('a', 'b', 'draft', 'rev2', true);
    const entries = localHistory('a','b');
    assert.equal(entries.length,20);
    assert.equal(entries[0].revision,'rev2');
    assert.equal(entries[0].draft,true);
    assert.equal(entries[1].text,'24');
    assert.equal(entries[1].revision,'rev1');
    assert.deepEqual(localHistory('other','b'), []);
    assert.deepEqual(localHistory('a','other'), []);
    localStorage.setItem = () => { throw new Error('quota'); };
    assert.equal(rememberRevision('a','b','loss','rev3'),false);
    assert.deepEqual(localHistory('a','b'), entries);
  } finally {
    delete globalThis.localStorage;
  }
});

test('pending saves preserve newer edits; restore keeps live revision and 409 keeps the dirty buffer', async () => {
  const nodes = new Map();
  class Element extends EventTarget {
    classes = new Set(['hidden']);
    classList = {add: c => this.classes.add(c), remove: c => this.classes.delete(c)};
    children = [];
    querySelector(key) {
      if (!nodes.has(key)) nodes.set(key, new Element());
      return nodes.get(key);
    }
    append(node) { this.children.push(node); }
    replaceChildren(...nodes) { this.children = nodes; }
    setSelectionRange(a,b) { this.selectionStart = a; this.selectionEnd = b; }
    focus() {}
    remove() {}
    click() { this.dispatchEvent(new Event('click')); }
  }
  const store = new Map();
  globalThis.document = {createElement: () => new Element()};
  globalThis.window = new EventTarget();
  window.confirm = () => true;
  globalThis.localStorage = {getItem: key => store.get(key), setItem: (k,v) => store.set(k,v), removeItem: key => store.delete(key)};
  const posts = [];
  let resolveSave, rejectSave, dirty, cleanup;
  const tick = () => new Promise(resolve => setImmediate(resolve));
  try {
    cleanup = await mountEditor(new Element(), {
      projectKey: 'project', resource: {id:'a'},
      detail: {editable:true, text:'first', revision:'1'},
      markDirty: state => { dirty = state; },
      post: (_, body) => new Promise((resolve, reject) => {
        posts.push(body);
        resolveSave = resolve;
        rejectSave = reject;
      }),
    });
    const ta = nodes.get('#ed-textarea');
    const save = nodes.get('#ed-save');
    ta.value = 'second';
    ta.dispatchEvent(new Event('input'));
    save.click();
    ta.value = 'third';
    ta.dispatchEvent(new Event('input'));
    assert.equal(save.disabled, true);
    resolveSave({revision:'2'});
    await tick();
    assert.equal(dirty,true);
    assert.equal(ta.value,'third');
    nodes.get('#ed-history').onclick();
    nodes.get('#ed-results').children[0].click();
    assert.equal(ta.value,'first');
    assert.equal(posts.length,1);
    save.click();
    assert.deepEqual(posts[1], {id:'a', text:'first', revision:'2'});
    rejectSave({status:409});
    await tick();
    assert.equal(dirty,true);
    assert.equal(ta.value,'first');
    assert.equal(nodes.get('#ed-conflict').classes.has('hidden'),false);
    nodes.get('#ed-undo').onclick();
    assert.equal(ta.value,'third');
    nodes.get('#ed-undo').onclick();
    assert.equal(ta.value,'second');
    assert.equal(dirty,false);
    nodes.get('#ed-history').onclick();
    nodes.get('#ed-results').children.at(-1).click();
    assert.deepEqual(localHistory('project','a'), []);
  } finally {
    cleanup?.();
    delete globalThis.document;
    delete globalThis.window;
    delete globalThis.localStorage;
  }
});
