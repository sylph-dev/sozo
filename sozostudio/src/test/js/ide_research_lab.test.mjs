import assert from 'node:assert/strict';
import test from 'node:test';
import { mountLab, trialRequest, comparison, makeRegression, loadRegression, reviewResponse } from '../../main/resources/sozo/sozostudio/web/ide/research-lab.js';

const request = { space: 'wram', address: 16, length: 2, frames: 1, mutation: 'AA00' };
const result = {
  before: '00 00', control: '0000', after: 'aaaa', passed: true,
  ioReads: [{ frame: 2, pc: '$00:8010', value: 255, address: '$00:4210' }],
  trace: [{ frame: 2, kind: 'write', address: 17, value: 170, pc: '$00:8009' }],
  delta: { wram_changed: 2, cpu: { A: [0, 170] }, wram: [{ index: 17, before: 0, after: 170 }] },
};

test('bounded fork request, no forwarded extra operations', () => {
  assert.deepEqual(trialRequest({ ...request, mutation: 'aa 00', commit: true }), request);
  for (const bad of [{ frames: 0 }, { frames: 121 }, { address: -1 }, { address: 131071 }, { length: 0 },
    { mutation: 'AA' }, { mutation: 'G000' }, { length: 65 }, { expected: '11' }, { frames: 2.5 }]) {
    assert.throws(() => trialRequest({ ...request, ...bad }));
  }
});

test('ROM-bound replay checks preconditions and explicit expectations', () => {
  const line = makeRegression('abc', request, result);
  assert.throws(() => loadRegression('xyz', line));
  const baseline = loadRegression('abc', line);
  assert.deepEqual(baseline.trial, { ...request, expected: 'AAAA' });
  const check = patch => comparison(baseline.trial, { ...result, ...patch }, baseline);
  assert.equal(check({}).verdict, 'PASS');
  assert.equal(check({ after: 'aabb' }).verdict, 'FAIL');
  assert.equal(check({ passed: false }).verdict, 'FAIL');
  assert.match(check({ before: '0011' }).verdict, /INCONCLUSIVE/);
  assert.match(check({ control: '00aa' }).verdict, /INCONCLUSIVE/);
  assert.deepEqual(check({}).offsets, ['$00010 00 → AA', '$00011 00 → AA']);
  assert.throws(() => check({ after: '' }));
});

test('manual handoff is nonce-bound and limits proposals to unverified notes and steps', () => {
  const reply = { token: 'new', hypothesis: 'counter', rationale: 'increases', steps: ['wait'] };
  const read = patch => reviewResponse(JSON.stringify({ ...reply, ...patch }), 'new');
  assert.match(read({}).evidence[0], /unverified/);
  assert.match(read({}).steps[0], /untested/);
  for (const bad of [{ token: 'old' }, { steps: [] }, { steps: ['a\nb'] }, { commit: true }, { rationale: 'a'.repeat(2001) }]) {
    assert.throws(() => read(bad));
  }
});

class Element {
  constructor(tag) { this.tag = tag; }
  children = [];
  append(child) { this.children.push(child); }
  replaceChildren(...children) { this.children = children; }
  setAttribute() {}
  remove() { this.removed = true; }
  select() {}
  all() { return [this, ...this.children.flatMap(c => c.all())]; }
}

test('mounted lab watches, traces, compares, drafts and reruns via safe routes only', async t => {
  globalThis.document = { createElement: name => new Element(name) };
  t.after(() => { delete globalThis.document; });
  const container = new Element('div');
  const calls = [], drafts = [];
  let resolve;
  const cleanup = mountLab(container, {
    rom: 'rom', entry: { space: 'wram', address: 16, length: 2 }, append: draft => drafts.push(draft),
    ctx: { post: async (url, body) => {
      calls.push({ url, body });
      if (url === '/api/research/watch') return new Promise(r => { resolve = r; });
      if (url === '/api/research/inspect') return { xrefs: { read_count: 2, readers: [{ pc: '00:8005' }], write_count: 1, writers: [{ pc: '00:8009' }] } };
      assert.equal(url, '/api/research/experiment');
      return result;
    } },
  });
  const field = text => container.all().find(e => e.tag === 'label' && e.textContent === text).children[0];
  const click = text => {
    const el = container.all().find(e => e.tag === 'button' && e.textContent === text);
    assert.ok(el && !el.disabled, text);
    return el.onclick();
  };
  const output = () => container.all().map(e => e.textContent).join('\n');
  const stale = click('Read once');
  field('WRAM offset · hex').oninput();
  resolve({ hex: 'FFFF' });
  await stale;
  assert.doesNotMatch(output(), /FF FF/);
  const fresh = click('Read once');
  resolve({ hex: '0000' });
  await fresh;
  assert.match(output(), /00 00/);
  await click('Trace reads / writes');
  assert.match(output(), /reads: 2 · 00:8005\nwrites: 1 · 00:8009/);
  field('Fork write · hex').value = 'aa00';
  await click('Run experiment');
  assert.deepEqual(calls.at(-1).body, request);
  assert.match(output(), /A 0 → 170/);
  assert.match(output(), /write  \$00011/);
  assert.match(output(), /f2 I\/O read  \$00:4210  FF/);
  click('Generate regression');
  assert.equal(drafts[0].regressions.length, 1);
  click('Rerun');
  await new Promise(setImmediate);
  assert.deepEqual(calls.at(-1).body, { ...request, expected: 'AAAA' });
  assert.match(output(), /PASS/);
  click('Add observations to evidence');
  assert.equal(drafts[1].evidence.length, 3);
  click('Prepare request');
  const req = JSON.parse(field('Request JSON').value);
  assert.equal(req.observations.experiment.result.verdict, 'PASS');
  field('Paste response JSON').value = JSON.stringify(req.response);
  click('Preview response');
  assert.equal(drafts.length, 2);
  click('Approve additions');
  assert.equal(drafts.length, 3);
  assert.equal(calls.length, 5);
  cleanup();
  assert.ok(container.children[0].removed);
});
