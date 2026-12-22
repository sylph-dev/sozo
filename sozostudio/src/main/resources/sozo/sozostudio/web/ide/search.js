// Project search works on saved text only. Never write a resource from index data.
import { rememberRevision } from './editor.js';

const RESOURCE = '/api/ide/resource';
const MAX_RESULTS = 500;
const MAX_SCAN = 200;
const MAX_PREVIEW = 100;
const MAX_CHARS = 2_000_000;
const load = (ctx, id) => ctx.get(`${RESOURCE}?id=${encodeURIComponent(id)}`);

function literal(query, flags = 'iu') {
  if (!query || /[\r\n]/.test(query)) throw new Error('Enter a single line of text.');
  return new RegExp(query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), flags);
}

async function parallel(items, work) {
  let cursor = 0;
  await Promise.all(Array.from({ length: Math.min(4, items.length) }, async () => {
    while (cursor < items.length) await work(items[cursor++]);
  }));
}

export async function searchProject(ctx, query) {
  const pattern = literal(query);
  const notes = [];
  let response;
  try {
    response = await ctx.get(`/api/ide/search?q=${encodeURIComponent(query)}`);
  } catch (error) {
    if (![404, 405, 501].includes(error.status)) throw error;
  }
  if (Array.isArray(response?.results)) {
    const hits = response.results.slice(0, MAX_RESULTS);
    if (response.truncated || response.results.length > hits.length) {
      notes.push('Partial results. Refine the search to see more.');
    }
    return { hits, notes };
  }
  if (response?.error) throw new Error(response.error);

  const resources = ctx.resources.slice(0, MAX_SCAN);
  notes.push(`Local scan: first ${resources.length} of ${ctx.resources.length} resources.`);
  const hits = [];
  let truncated = false;
  await parallel(resources, async ({ id }) => {
    if (hits.length >= MAX_RESULTS) { truncated = true; return; }
    try {
      const { text } = await load(ctx, id);
      if (typeof text !== 'string') return;
      if (text.length > MAX_CHARS) throw new Error('Too large for local search');
      let line = 0;
      for (const value of text.split(/\r\n?|\n/)) {
        line++;
        if (!pattern.test(value)) continue;
        if (hits.length >= MAX_RESULTS) { truncated = true; break; }
        hits.push({ id, line, text: value });
      }
    } catch (error) {
      notes.push(`${id}: ${error.message}`);
    }
  });
  if (truncated) notes.push('Result limit reached. Refine the search.');
  hits.sort((a, b) => a.id.localeCompare(b.id) || a.line - b.line);
  return { hits, notes };
}

function checkEditable(ctx, id, detail) {
  if (ctx.isDirty(id)) throw new Error('Unsaved changes — save or discard in the editor first');
  if (detail.id !== undefined && detail.id !== id) throw new Error('Unexpected resource');
  if (detail.editable !== true || typeof detail.text !== 'string') throw new Error('Read-only');
  if (detail.revision == null || detail.revision === '') throw new Error('No revision available');
}

export async function previewReplace(ctx, hits, query, replacement) {
  const pattern = literal(query, 'giu');
  const groups = new Map();
  for (const { id, line, text } of hits) {
    if (!groups.has(id)) groups.set(id, new Map());
    groups.get(id).set(line, text);
  }
  if (groups.size > MAX_PREVIEW) throw new Error(`Narrow results to ${MAX_PREVIEW} resources or fewer.`);

  const changes = [], rows = [], notes = [];
  let budget = MAX_CHARS;
  await parallel([...groups], async ([id, lines]) => {
    try {
      const detail = await load(ctx, id);
      checkEditable(ctx, id, detail);
      const { text, revision } = detail;
      if (text.length > budget) throw new Error('Preview size limit reached');
      // Keep delimiters verbatim, including mixed CRLF/LF and a trailing newline.
      const parts = text.split(/(\r\n?|\n)/);
      const diff = [];
      let cost = text.length * 2;
      for (const [line, expected] of lines) {
        const index = 2 * (line - 1);
        const before = parts[index];
        if (!Number.isSafeInteger(line) || before == null || before !== expected) {
          throw new Error('Search result changed — search again');
        }
        const after = before.replace(pattern, match => {
          cost += replacement.length - match.length;
          if (cost > budget) throw new Error('Preview size limit reached');
          return replacement; // Never interpret $&, $1, etc. as replacement syntax.
        });
        if (before === after) continue;
        parts[index] = after;
        diff.push({ id, line, before, after });
      }
      if (!diff.length) return;
      if (cost > budget) throw new Error('Preview size limit reached');
      budget -= cost;
      changes.push({ id, revision, before: text, after: parts.join('') });
      rows.push(...diff);
    } catch (error) {
      notes.push(`${id}: ${error.message}`);
    }
  });
  return { changes, rows, notes };
}

// Every history entry is a batch of conditional writes. Only confirmed saves
// produce inverse operations; failed undo/redo entries remain retryable.
export class SearchHistory {
  undo = [];
  redo = [];

  async write(ctx, action, preview) {
    const source = this[action];
    const batch = action === 'apply' ? preview : source.at(-1);
    const target = action === 'undo' ? this.redo : this.undo;
    const inverse = [], failed = [], notes = [];
    for (const edit of batch) {
      const { id, before, after, revision } = edit;
      try {
        const latest = await load(ctx, id);
        checkEditable(ctx, id, latest);
        if (latest.revision !== revision || latest.text !== before) throw new Error('Stale revision — not saved');
        const saved = await ctx.post(RESOURCE, { id, revision, text: after });
        if (ctx.projectKey && !rememberRevision(ctx.projectKey, id, before, revision)) {
          notes.push(`${id}: Local history unavailable — keep this session open for undo`);
        }
        if (!saved || (saved.id != null && saved.id !== id) || saved.text !== after ||
            saved.revision == null || saved.revision === '') {
          throw new Error('Save could not be verified — check the resource before continuing');
        }
        inverse.push({ id, revision: saved.revision, restoreRevision: revision, before: after, after: before });
        // A provider may allocate a fresh revision even when undo restores
        // identical bytes. Rebind only the nearest preceding edit for this id.
        if (source) {
          for (let i = source.length - 2; i >= 0; i--) {
            const prior = source[i].find(e => e.id === id);
            if (!prior) continue;
            if (prior.before === after && prior.revision === edit.restoreRevision) {
              prior.revision = saved.revision;
            }
            break;
          }
        }
      } catch (error) {
        failed.push(edit);
        notes.push(`${id}: ${error.status === 409 ? 'Stale revision' : error.message}`);
      }
    }
    if (inverse.length) {
      if (source) {
        source.pop();
        if (failed.length) source.push(failed);
      } else this.redo.length = 0;
      target.push(inverse);
      if (target.length > 20) target.shift();
      try {
        await ctx.afterSearchEdit(inverse.map(e => e.id));
      } catch (error) {
        notes.push(`Saved, but editor refresh failed: ${error.message}`);
      }
    }
    return { saved: inverse.map(e => e.id), notes };
  }
}

export function mountSearch(container, ctx) {
  const root = document.createElement('section');
  root.className = 'ide-search';
  root.innerHTML = `
    <form role="search" aria-label="Project search">
      <input type="search" aria-label="Find in project" placeholder="Find in project" required maxlength="512">
      <button type="submit">Search</button>
      <input type="text" aria-label="Replace with" placeholder="Replace with" maxlength="4096">
      <button type="button" class="ps-preview">Preview</button>
    </form>
    <output aria-live="polite">Search saved text · Literal, case-insensitive</output>
    <div class="ps-list"></div>
    <footer>
      <button class="ps-apply">Apply</button>
      <button class="ps-undo" title="Undo last project replacement">Undo</button>
      <button class="ps-redo" title="Redo project replacement">Redo</button>
    </footer>`;
  container.replaceChildren(root);
  const $ = selector => root.querySelector(selector);
  const query = $('input[type=search]'), replacement = $('input[type=text]');
  const list = $('.ps-list'), status = $('output');
  const history = new SearchHistory();
  let results, plan, busy = false;

  function controls() {
    query.disabled = replacement.disabled = $('button[type=submit]').disabled = busy;
    $('.ps-preview').disabled = busy || !results?.hits.length;
    $('.ps-apply').disabled = busy || !plan?.changes.length;
    $('.ps-undo').disabled = busy || !history.undo.length;
    $('.ps-redo').disabled = busy || !history.redo.length;
  }

  function append(parent, tag, value, style) {
    const el = document.createElement(tag);
    el.textContent = value;
    if (style) el.className = style;
    parent.append(el);
    return el;
  }

  function render(message, notes = [], rows = []) {
    status.textContent = message;
    list.replaceChildren();
    list.scrollTop = 0;
    for (const note of notes) append(list, 'div', note, 'ps-note');
    const pattern = rows.length && literal(query.value);
    for (const { id, line, before, after, text } of rows) {
      const button = append(list, 'button', '', 'ps-row');
      button.onclick = () => ctx.open(id, line);
      append(button, 'span', `${id}:${line}`);
      if (before !== undefined) {
        append(button, 'code', `− ${before}`, 'ps-before');
        append(button, 'code', `+ ${after}`, 'ps-after');
      } else {
        const match = pattern.exec(text);
        const code = append(button, 'code', '');
        if (!match) code.textContent = text;
        else {
          code.append(text.slice(0, match.index));
          append(code, 'mark', match[0]);
          code.append(text.slice(match.index + match[0].length));
        }
      }
    }
    controls();
  }

  async function run(message, task) {
    if (busy) return;
    busy = true;
    render(message);
    try { await task(); }
    catch (error) { render('Operation failed', [error.message]); }
    finally { busy = false; controls(); }
  }

  function showResults() {
    plan = null;
    if (results) render(`${results.hits.length} matching lines · Saved text`, results.notes, results.hits);
    else render('Search saved text · Literal, case-insensitive');
  }
  query.oninput = () => { results = null; showResults(); };
  replacement.oninput = () => { if (plan) showResults(); };
  $('form').onsubmit = event => {
    event.preventDefault();
    run('Searching…', async () => {
      plan = results = null;
      results = await searchProject(ctx, query.value);
      showResults();
    });
  };
  $('.ps-preview').onclick = () => run('Checking editable resources…', async () => {
    plan = null;
    plan = await previewReplace(ctx, results.hits, query.value, replacement.value);
    render(`Preview · ${plan.rows.length} changed lines in ${plan.changes.length} resources`,
      [...results.notes, ...plan.notes], plan.rows);
  });
  for (const action of ['apply', 'undo', 'redo']) {
    const button = $(`.ps-${action}`);
    button.onclick = () => {
      const batch = action === 'apply' ? plan.changes : history[action].at(-1);
      const label = button.textContent;
      if (!window.confirm(`${label} replacements in ${batch.length} resources now?\n` +
        (action === 'apply' ? `Only the ${plan.rows.length} previewed lines will change.\n` : '') +
        'Saves are independent. Only successful changes enter session history.\n\n' +
        batch.map(edit => edit.id).join('\n'))) return;
      run('Saving changes…', async () => {
        results = plan = null;
        const { saved, notes } = await history.write(ctx, action, batch);
        render(`${label} · Saved ${saved.length} of ${batch.length} resources`, notes);
        for (const id of saved) append(list, 'div', `Saved · ${id}`, 'ps-row');
      });
    };
  }
  controls();
  query.focus();
  return () => root.remove();
}
