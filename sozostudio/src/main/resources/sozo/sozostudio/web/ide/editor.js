// Lua & String Authoring Editor — syntax highlighting, live diagnostics, completions,
// symbols outline, find, line jumps, source/translation & original/edited comparison, revision-safe save.

const LUA_KEYWORDS = new Set([
  "and", "break", "do", "else", "elseif", "end", "false", "for", "function",
  "goto", "if", "in", "local", "nil", "not", "or", "repeat", "return",
  "then", "true", "until", "while",
]);

const LUA_BUILTINS = new Set([
  "assert", "error", "ipairs", "next", "pairs", "pcall", "print", "select",
  "tonumber", "tostring", "type", "xpcall", "math", "string", "table", "utf8",
]);

function escHtml(s) {
  return String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}

/** Tokenizes and highlights Lua 5.3 source into safe HTML spans. */
export function highlightLua(src) {
  const s = String(src ?? "");
  let i = 0;
  const n = s.length;
  let out = "";

  while (i < n) {
    const ch = s[i];
    // Comments: --[[ ... ]] or -- ...
    if (ch === "-" && s[i + 1] === "-") {
      if (s[i + 2] === "[" && s[i + 3] === "[") {
        const end = s.indexOf("]]", i + 4);
        const stop = end < 0 ? n : end + 2;
        out += `<span class="ed-tok-com">${escHtml(s.slice(i, stop))}</span>`;
        i = stop;
      } else {
        const nl = s.indexOf("\n", i + 2);
        const stop = nl < 0 ? n : nl;
        out += `<span class="ed-tok-com">${escHtml(s.slice(i, stop))}</span>`;
        i = stop;
      }
      continue;
    }
    // Long string [[ ... ]]
    if (ch === "[" && s[i + 1] === "[") {
      const end = s.indexOf("]]", i + 2);
      const stop = end < 0 ? n : end + 2;
      out += `<span class="ed-tok-str">${escHtml(s.slice(i, stop))}</span>`;
      i = stop;
      continue;
    }
    // Quoted strings
    if (ch === '"' || ch === "'") {
      let j = i + 1;
      while (j < n && s[j] !== ch && s[j] !== "\n") {
        if (s[j] === "\\") j += 2;
        else j++;
      }
      if (j < n && s[j] === ch) j++;
      out += `<span class="ed-tok-str">${escHtml(s.slice(i, j))}</span>`;
      i = j;
      continue;
    }
    // Numbers (hex 0x... or decimal)
    if (/[0-9]/.test(ch)) {
      let j = i + 1;
      if (ch === "0" && (s[j] === "x" || s[j] === "X")) {
        j++;
        while (j < n && /[0-9a-fA-F]/.test(s[j])) j++;
      } else {
        while (j < n && /[0-9._]/.test(s[j])) j++;
      }
      out += `<span class="ed-tok-num">${escHtml(s.slice(i, j))}</span>`;
      i = j;
      continue;
    }
    // Identifiers / keywords
    if (/[A-Za-z_]/.test(ch)) {
      let j = i + 1;
      while (j < n && /[A-Za-z0-9_]/.test(s[j])) j++;
      const word = s.slice(i, j);
      if (LUA_KEYWORDS.has(word)) {
        out += `<span class="ed-tok-kw">${word}</span>`;
      } else if (LUA_BUILTINS.has(word)) {
        out += `<span class="ed-tok-bi">${word}</span>`;
      } else {
        out += word;
      }
      i = j;
      continue;
    }
    out += escHtml(ch);
    i++;
  }
  return out;
}

/** Lightweight static Lua 5.3 diagnostics (block balance, bracket balance, unclosed strings). */
export function diagnoseLua(src) {
  const s = String(src ?? "");
  const diags = [];
  const blockStack = []; // { kw, line }
  const bracketStack = []; // { ch, line }
  const pairs = { ")": "(", "]": "[", "}": "{" };
  let line = 1;
  let i = 0;
  const n = s.length;

  while (i < n) {
    const ch = s[i];
    if (ch === "\n") {
      line++;
      i++;
      continue;
    }
    if (ch === "-" && s[i + 1] === "-") {
      if (s[i + 2] === "[" && s[i + 3] === "[") {
        const startLine = line;
        const end = s.indexOf("]]", i + 4);
        if (end < 0) {
          diags.push({ line: startLine, severity: "error", message: "Unclosed block comment --[[" });
          break;
        }
        line += (s.slice(i, end + 2).match(/\n/g) || []).length;
        i = end + 2;
      } else {
        const nl = s.indexOf("\n", i + 2);
        i = nl < 0 ? n : nl;
      }
      continue;
    }
    if (ch === "[" && s[i + 1] === "[") {
      const startLine = line;
      const end = s.indexOf("]]", i + 2);
      if (end < 0) {
        diags.push({ line: startLine, severity: "error", message: "Unclosed long string [[" });
        break;
      }
      line += (s.slice(i, end + 2).match(/\n/g) || []).length;
      i = end + 2;
      continue;
    }
    if (ch === '"' || ch === "'") {
      const startLine = line;
      let j = i + 1;
      let closed = false;
      while (j < n && s[j] !== "\n") {
        if (s[j] === "\\") { j += 2; continue; }
        if (s[j] === ch) { closed = true; j++; break; }
        j++;
      }
      if (!closed) {
        diags.push({ line: startLine, severity: "error", message: `Unclosed string literal (${ch})` });
      }
      i = j;
      continue;
    }
    if (ch === "(" || ch === "[" || ch === "{") {
      bracketStack.push({ ch, line });
      i++;
      continue;
    }
    if (ch === ")" || ch === "]" || ch === "}") {
      const top = bracketStack.pop();
      if (!top || top.ch !== pairs[ch]) {
        diags.push({ line, severity: "error", message: `Unexpected closing '${ch}'` });
      }
      i++;
      continue;
    }
    if (/[A-Za-z_]/.test(ch)) {
      let j = i + 1;
      while (j < n && /[A-Za-z0-9_]/.test(s[j])) j++;
      const word = s.slice(i, j);
      // Skip field access after '.' or ':'
      const prev = i > 0 ? s[i - 1] : "";
      if (prev !== "." && prev !== ":") {
        if (word === "function" || word === "if" || word === "for" || word === "while" || word === "repeat") {
          blockStack.push({ kw: word, line });
        } else if (word === "do") {
          const top = blockStack[blockStack.length - 1];
          if (!top || (top.kw !== "for" && top.kw !== "while")) {
            blockStack.push({ kw: "do", line });
          }
        } else if (word === "until") {
          const top = blockStack.pop();
          if (!top || top.kw !== "repeat") {
            diags.push({ line, severity: "error", message: "Unexpected 'until' without matching 'repeat'" });
          }
        } else if (word === "end") {
          const top = blockStack.pop();
          if (!top || top.kw === "repeat") {
            diags.push({ line, severity: "error", message: "Unexpected 'end' without matching block" });
          }
        }
      }
      i = j;
      continue;
    }
    i++;
  }

  for (const b of bracketStack) {
    diags.push({ line: b.line, severity: "error", message: `Unclosed '${b.ch}'` });
  }
  for (const bl of blockStack) {
    diags.push({
      line: bl.line,
      severity: "error",
      message: `Unclosed '${bl.kw}' block (missing ${bl.kw === "repeat" ? "'until'" : "'end'"})`,
    });
  }
  return diags;
}

/** Extracts functions and Lua label symbols with 1-based line numbers. */
export function extractLuaSymbols(src) {
  const lines = String(src ?? "").split("\n");
  const out = [];
  for (let i = 0; i < lines.length; i++) {
    const ln = lines[i];
    const fn = ln.match(/^\s*(?:local\s+)?function\s+([A-Za-z0-9_.:]+)/);
    if (fn) {
      out.push({ name: fn[1], kind: "fn", line: i + 1 });
      continue;
    }
    const lbl = ln.match(/^\s*::([A-Za-z0-9_]+)::/);
    if (lbl) {
      out.push({ name: lbl[1], kind: "label", line: i + 1 });
    }
  }
  return out;
}

/** Computes prefix-matched completion candidates from Lua keywords, buffer identifiers, and refs. */
export function computeCompletions(src, prefix, refs = []) {
  const p = String(prefix || "").toLowerCase();
  const bag = new Set([...LUA_KEYWORDS, ...LUA_BUILTINS]);
  const ids = String(src ?? "").match(/\b[A-Za-z_][A-Za-z0-9_]{2,}\b/g) || [];
  for (const id of ids) bag.add(id);
  for (const r of refs || []) {
    if (r && r.label) bag.add(r.label);
  }
  return Array.from(bag)
    .filter((w) => (!p || w.toLowerCase().startsWith(p)) && w.toLowerCase() !== p)
    .sort()
    .slice(0, 16);
}

/** Computes line-by-line original vs working diff entries. */
export function computeLineDiff(originalText, workingText) {
  const a = String(originalText ?? "").split("\n");
  const b = String(workingText ?? "").split("\n");
  const len = Math.max(a.length, b.length);
  const rows = [];
  for (let i = 0; i < len; i++) {
    const left = i < a.length ? a[i] : "";
    const right = i < b.length ? b[i] : "";
    rows.push({ line: i + 1, left, right, changed: left !== right });
  }
  return rows;
}

const LUA_HELP = new Map(Object.entries({
  assert: "assert(value [, message]) · Raise an error for nil or false.",
  error: "error(message [, level]) · Stop execution with an error.",
  ipairs: "ipairs(t) · Iterate integer keys starting at 1 up to the first nil.",
  pairs: "pairs(t) · Iterate key/value pairs; order is unspecified by default.",
  next: "next(t [, key]) · Return the next key and value, or nil at the end.",
  print: "print(...) · Output the arguments as text.",
  pcall: "pcall(fn, ...) · Return success and results, or false and an error.",
  xpcall: "xpcall(fn, handler, ...) · Protected call with an error handler.",
  select: "select(index, ...) · Return arguments from index, or count with '#'.",
  type: "type(value) · Return the Lua type name.",
  tostring: "tostring(value) · Convert a value to text.",
  tonumber: "tonumber(value [, base]) · Convert to a number or return nil.",
  local: "Declare a variable or function scoped to the enclosing block.",
  function: "Define a function. Close its body with end.",
  nil: "Absence of a value. Assigning nil removes a table key.",
  return: "Exit the current function with zero or more results.",
}));

// Catalog references point from a source resource and line to a target id.
export function indexSymbols(resources = []) {
  const names = new Map();
  const incoming = new Map();
  function add(map, key, value) {
    if (!key) return;
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(value);
  }
  for (const r of resources) {
    const aliases = new Set([r.id, r.label, ...(r.symbols || []), ...(r.aliases || [])]);
    for (const name of aliases) add(names, name, r);
    for (const entry of r.research || []) {
      if (!aliases.has(entry.symbol)) add(names, entry.symbol, {
        ...r, kind: entry.type, help: entry.notes || r.help, label: entry.symbol,
      });
    }
    for (const ref of r.refs || []) {
      add(incoming, ref.id, { id: r.id, label: r.label || r.id, line: ref.line });
    }
  }
  return { names, incoming };
}

export function symbolAt(text, offset, index) {
  const left = text.lastIndexOf("\n", offset - 1) + 1;
  const line = text.slice(left).split("\n", 1)[0];
  const pos = offset - left;
  // Prefer a full catalog identifier, falling back to a member in a Lua expression.
  for (const m of line.matchAll(/[\p{L}\p{N}_$]+(?:[.:-][\p{L}\p{N}_$]+)*/gu)) {
    if (pos < m.index || pos > m.index + m[0].length) continue;
    if (index.names.has(m[0])) return m[0];
    const part = m[0].split(/[.:-]/).at(-1);
    if (index.names.has(part) || LUA_BUILTINS.has(part)) return part;
    return m[0];
  }
  return "";
}

export function describeSymbol(name, index, locals = []) {
  const local = locals.find(s => s.name === name);
  if (local) return `Lua ${local.kind} · ${name} · line ${local.line}`;
  const resource = index.names.get(name)?.[0];
  if (resource) return [resource.kind, resource.label || resource.id, resource.help].filter(Boolean).join(" · ");
  if (LUA_HELP.has(name)) return LUA_HELP.get(name);
  if (LUA_KEYWORDS.has(name)) return `${name} · Lua 5.3 keyword`;
  if (LUA_BUILTINS.has(name.split(".")[0])) return `${name} · Lua 5.3 standard library`;
  if (/^flag(?:s|_|\d|\.|:|$)/i.test(name)) return `${name} · State flag (not indexed)`;
  if (/^actor(?:s|_|\d|\.|:|$)/i.test(name)) return `${name} · Actor (not indexed)`;
  return "";
}

export function bufferReferences(text, name) {
  if (!name) return [];
  const literal = name.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const pattern = new RegExp(`(?<![\\p{L}\\p{N}_])${literal}(?![\\p{L}\\p{N}_])`, "u");
  const hits = [];
  text.split("\n").forEach((line, i) => {
    if (pattern.test(line)) hits.push({ line: i + 1, label: line.trim() });
  });
  return hits;
}

// Keep the undo cursor independent from the saved baseline, even across saves.
export function editStack(initial) {
  const states = [{ text: initial, caret: 0 }];
  let size = initial.length;
  let cursor = 0;
  return {
    get canUndo() { return cursor > 0; },
    get canRedo() { return cursor < states.length - 1; },
    push(text, caret) {
      if (states[cursor].text === text) return;
      const removed = states.splice(cursor + 1, Infinity, { text, caret });
      size += text.length - removed.reduce((sum, state) => sum + state.text.length, 0);
      while (states.length > 2 && (size > 4000000 || states.length > 101)) {
        size -= states.shift().text.length;
      }
      cursor = states.length - 1;
    },
    step(delta) {
      if (!states[cursor + delta]) return null;
      cursor += delta;
      return states[cursor];
    },
  };
}

const historyKey = (project, id) => `sozo.history.1:${JSON.stringify([project, id])}`;

export function localHistory(project, id) {
  try {
    const entries = JSON.parse(localStorage.getItem(historyKey(project, id)) || "[]");
    return entries.filter(e => typeof e?.text === "string" && Number.isFinite(e.time));
  } catch {
    return [];
  }
}

export function rememberRevision(project, id, text, revision, draft = false) {
  if (!project || !id || typeof text !== "string" || text.length > 500000) return false;
  try {
    const entries = localHistory(project, id).filter(e => e.text !== text);
    entries.unshift({ text, revision, draft, time: Date.now() });
    let remaining = 500000;
    const recent = entries.slice(0, 20).filter(e => (remaining -= e.text.length) >= 0);
    localStorage.setItem(historyKey(project, id), JSON.stringify(recent));
    return true;
  } catch {
    return false;
  }
}

export async function mountEditor(container, ctx) {
  let detail = ctx.detail || {};
  let text = typeof detail.text === "string" ? detail.text : "";
  text = text.replace(/\r\n?/g, "\n");
  let savedText = text;
  const id = detail.id || ctx.resource.id;
  const project = ctx.projectKey;
  const stack = editStack(text);
  const index = indexSymbols(ctx.resources);
  for (const ref of [...(ctx.resource.refs || []), ...(detail.refs || [])]) {
    if (ref.label && ref.id && !index.names.has(ref.label)) {
      index.names.set(ref.label, index.names.get(ref.id) || [ref]);
    }
  }
  let locals = [];
  let saving = false;
  let historyUnavailable = false;
  let clearedText = null;
  let revision = detail.revision ?? null;
  const isLua = detail.language === "lua" || ctx.resource?.kind === "lua";
  const editable = Boolean(detail.editable);
  const hasOriginal = typeof detail.original === "string";

  const root = document.createElement("section");
  root.className = "ide-editor";
  container.replaceChildren(root);

  root.innerHTML = `
    <div class="ed-toolbar">
      <div class="ed-tool-group">
        <span class="ed-lang-badge">${isLua ? "Lua 5.3" : escHtml(detail.language || ctx.resource?.kind || "Text")}</span>
        <span class="ed-mode-badge">${editable ? "Editable" : "Read-only"}</span>
        <span id="ed-diag-summary" class="ed-diag-pill ok">0 issues</span>
      </div>
      <div class="ed-tool-group ed-find-bar">
        <input id="ed-find-input" class="ed-input" type="search" placeholder="Find (Ctrl+F)…">
        <span id="ed-find-count" class="ed-muted ed-mono"></span>
        <button type="button" id="ed-find-prev" class="ed-btn" title="Previous match">↑</button>
        <button type="button" id="ed-find-next" class="ed-btn" title="Next match">↓</button>
      </div>
      <div class="ed-tool-group ed-right">
        ${editable ? `
          <button id="ed-undo" class="ed-btn" title="Undo (Ctrl+Z)">Undo</button>
          <button id="ed-redo" class="ed-btn" title="Redo (Ctrl+Y)">Redo</button>
          <button id="ed-history" class="ed-btn" title="Local edit history on this browser">History</button>` : ""}
        ${hasOriginal ? `<button type="button" id="ed-toggle-compare" class="ed-btn">Compare Original</button>` : ""}
        <button type="button" id="ed-goto-line" class="ed-btn" title="Go to line (Ctrl+G)">Line…</button>
        ${editable ? `<button type="button" id="ed-save" class="ed-btn ed-btn-primary" disabled title="Save (Ctrl+S)">Save</button>` : ""}
      </div>
    </div>
    <div id="ed-conflict" class="ed-conflict hidden" role="alert">
      <span>Stale revision (409): this resource changed on disk.</span>
      <button type="button" id="ed-reload-latest" class="ed-btn">Reload Latest</button>
    </div>
    <div class="ed-body">
      <div class="ed-main-pane">
        <div class="ed-code-stage" id="ed-code-stage">
          <div class="ed-gutter" id="ed-gutter" aria-hidden="true"></div>
          <div class="ed-surface">
            <pre class="ed-highlight" id="ed-highlight" aria-hidden="true"></pre>
            <textarea aria-label="Source text" aria-keyshortcuts="F12 Shift+F12" id="ed-textarea" class="ed-textarea" spellcheck="false" autocomplete="off" ${editable ? "" : "readonly"}></textarea>
          </div>
        </div>
        <div id="ed-hover" class="hidden" role="tooltip"></div>
        <div id="ed-compare-pane" class="ed-compare-pane hidden"></div>
        <div id="ed-complete-menu" class="ed-complete-menu hidden" role="listbox"></div>
      </div>
      <aside class="ed-side" id="ed-side">
        <div class="ed-side-section">
          <div class="ed-tool-group">
            <button id="ed-definition" class="ed-btn" title="Go to definition (F12)">Definition</button>
            <button id="ed-references" class="ed-btn" title="Find references (Shift+F12)">References</button>
          </div>
          <div id="ed-help" class="ed-muted" role="status"></div>
          <div id="ed-results" class="ed-side-list"></div>
        </div>
        <div class="ed-side-section">
          <div class="ed-side-title">Symbols</div>
          <div id="ed-symbols" class="ed-side-list"></div>
        </div>
        <div class="ed-side-section">
          <div class="ed-side-title">Diagnostics</div>
          <div id="ed-diags" class="ed-side-list"></div>
        </div>
      </aside>
    </div>`;

  const q = (s) => root.querySelector(s);
  const ta = q("#ed-textarea");
  const hi = q("#ed-highlight");
  const gutter = q("#ed-gutter");
  const saveBtn = q("#ed-save");
  const findInput = q("#ed-find-input");
  const compMenu = q("#ed-complete-menu");
  const comparePane = q("#ed-compare-pane");
  let compareMode = false;
  let findMatches = [];
  let findIdx = -1;
  let dead = false;

  ta.value = text;

  function updateView() {
    text = ta.value;
    const dirty = editable && text !== savedText;
    ctx.markDirty(dirty || saving);
    if (saveBtn) {
      saveBtn.disabled = saving || !dirty;
      q("#ed-undo").disabled = !stack.canUndo;
      q("#ed-redo").disabled = !stack.canRedo;
    }

    const lines = text.split("\n");
    gutter.textContent = lines.map((_, i) => String(i + 1)).join("\n");
    hi.innerHTML = (isLua ? highlightLua(text) : escHtml(text)) + "\n";

    // Diagnostics & symbols
    const diags = isLua ? diagnoseLua(text) : [];
    const diagPill = q("#ed-diag-summary");
    diagPill.textContent = diags.length === 1 ? "1 issue" : `${diags.length} issues`;
    diagPill.className = `ed-diag-pill ${diags.length ? "err" : "ok"}`;
    q("#ed-diags").innerHTML = diags.length
      ? diags
          .map(
            (d) => `<button type="button" class="ed-side-item err" data-line="${d.line}">
              <span>L${d.line}</span><span>${escHtml(d.message)}</span>
            </button>`
          )
          .join("")
      : `<div class="ed-muted">No syntax issues</div>`;

    const syms = isLua ? extractLuaSymbols(text) : [];
    locals = syms.slice();
    if (isLua) lines.forEach((line, i) => {
      const match = line.match(/^\s*local\s+(?!function\b)([\w_]+)/);
      if (match) locals.push({ name: match[1], kind: "local", line: i + 1 });
    });
    q("#ed-symbols").innerHTML = syms.length
      ? syms
          .map(
            (s) => `<button type="button" class="ed-side-item" data-line="${s.line}">
              <span>${escHtml(s.name)}</span><span class="ed-muted">:${s.line}</span>
            </button>`
          )
          .join("")
      : `<div class="ed-muted">No symbols</div>`;

    if (compareMode && hasOriginal) {
      renderCompare();
    }
  }

  function renderCompare() {
    const rows = computeLineDiff(detail.original, ta.value);
    const changedCount = rows.filter((r) => r.changed).length;
    comparePane.innerHTML = `
      <div class="ed-compare-head">
        <span>Original / Source</span>
        <span>Working / Translation (${changedCount} changed lines)</span>
      </div>
      <div class="ed-compare-rows">${rows
        .map(
          (r) => `<div class="ed-cmp-row${r.changed ? " changed" : ""}">
            <span class="ed-cmp-ln">${r.line}</span>
            <pre class="ed-cmp-cell">${escHtml(r.left)}</pre>
            <pre class="ed-cmp-cell">${escHtml(r.right)}</pre>
          </div>`
        )
        .join("")}</div>`;
  }

  function jumpToLine(targetLine) {
    if (compareMode) cmpBtn.click();
    const ln = Math.max(1, Number(targetLine) || 1);
    const lines = ta.value.split("\n");
    let offset = 0;
    for (let i = 0; i < Math.min(ln - 1, lines.length); i++) {
      offset += lines[i].length + 1;
    }
    ta.focus();
    ta.setSelectionRange(offset, offset + (lines[ln - 1]?.length || 0));
    const lineHeight = 19;
    ta.scrollTop = Math.max(0, (ln - 4) * lineHeight);
    hi.scrollTop = ta.scrollTop;
    gutter.scrollTop = ta.scrollTop;
  }

  function updateFind() {
    const term = findInput.value;
    findMatches = [];
    findIdx = -1;
    if (!term) {
      q("#ed-find-count").textContent = "";
      return;
    }
    const hay = ta.value.toLowerCase();
    const needle = term.toLowerCase();
    let pos = 0;
    while ((pos = hay.indexOf(needle, pos)) >= 0) {
      findMatches.push(pos);
      pos += Math.max(1, needle.length);
    }
    q("#ed-find-count").textContent = findMatches.length ? `0/${findMatches.length}` : "0";
    if (findMatches.length) stepFind(1);
  }

  function stepFind(delta) {
    if (!findMatches.length) return;
    findIdx = (findIdx + delta + findMatches.length) % findMatches.length;
    const start = findMatches[findIdx];
    const len = findInput.value.length;
    q("#ed-find-count").textContent = `${findIdx + 1}/${findMatches.length}`;
    ta.focus();
    ta.setSelectionRange(start, start + len);
  }

  function openCompletions() {
    if (!editable) return;
    const pos = ta.selectionStart;
    const before = ta.value.slice(0, pos);
    const m = before.match(/[A-Za-z_][A-Za-z0-9_]*$/);
    const prefix = m ? m[0] : "";
    const list = computeCompletions(ta.value, prefix, detail.refs);
    if (!list.length) {
      compMenu.classList.add("hidden");
      return;
    }
    compMenu.innerHTML = list
      .map((w, i) => `<button type="button" class="ed-comp-item${i === 0 ? " active" : ""}" data-word="${escHtml(w).replace(/"/g, "&quot;")}" data-prefix-len="${prefix.length}">${escHtml(w)}</button>`)
      .join("");
    compMenu.classList.remove("hidden");
  }

  const results = q("#ed-results");
  const hover = q("#ed-hover");
  let hoverTimer;
  function hideHover() {
    clearTimeout(hoverTimer);
    hover.classList.add("hidden");
  }

  // Use the rendered highlight layer for hit testing, including tabs and wide glyphs.
  function hoverAt(x, y) {
    const doc = root.ownerDocument;
    let node, offset;
    ta.style.pointerEvents = "none";
    hi.style.pointerEvents = "auto";
    try {
      const caret = doc.caretPositionFromPoint?.(x, y);
      const range = caret ? null : doc.caretRangeFromPoint?.(x, y);
      node = caret?.offsetNode || range?.startContainer;
      offset = caret?.offset ?? range?.startOffset;
    } finally {
      ta.style.pointerEvents = hi.style.pointerEvents = "";
    }
    if (!node || !hi.contains(node)) return;
    const prefix = doc.createRange();
    prefix.selectNodeContents(hi);
    prefix.setEnd(node, offset);
    const rect = prefix.getClientRects();
    if (rect.length && x > rect[rect.length - 1].right + 12) return;
    const help = describeSymbol(symbolAt(text, prefix.toString().length, index), index, locals);
    if (!help) return;
    hover.textContent = help;
    hover.classList.remove("hidden");
    const box = hover.offsetParent.getBoundingClientRect();
    hover.style.left = `${Math.max(0, Math.min(x - box.left, box.width - hover.offsetWidth))}px`;
    hover.style.top = `${Math.max(0, Math.min(y - box.top + 17, box.height - hover.offsetHeight))}px`;
  }
  ta.addEventListener("mousemove", e => {
    hideHover();
    if (!e.buttons) hoverTimer = setTimeout(() => hoverAt(e.clientX, e.clientY), 220);
  });
  ta.addEventListener("mouseleave", hideHover);
  ta.addEventListener("scroll", hideHover);
  ta.addEventListener("selectionchange", () => {
    const name = symbolAt(text, ta.selectionStart, index);
    q("#ed-help").textContent = describeSymbol(name, index, locals);
    const line = text.slice(0, ta.selectionStart).split("\n").length;
    ctx.syncMap?.(line);
  });

  function row(label, action) {
    const button = document.createElement("button");
    button.className = "ed-side-item";
    button.textContent = label;
    button.addEventListener("click", action);
    results.append(button);
  }

  function navigate(references) {
    const selection = text.slice(ta.selectionStart, ta.selectionEnd).trim();
    const name = selection && !/\s/.test(selection) ? selection : symbolAt(text, ta.selectionStart, index);
    results.replaceChildren();
    if (!name) {
      results.textContent = "Place the caret on a symbol.";
      return;
    }
    const targets = index.names.get(name) || [];
    const visit = target => target.id && target.id !== id
      ? ctx.open(target.id, target.line ?? null) : jumpToLine(target.line);
    if (!references) {
      const local = locals.find(s => s.name === name);
      if (local) return jumpToLine(local.line);
      if (targets.length === 1) return visit(targets[0]);
      results.textContent = targets.length ? `Definitions · ${name}` : `No definition for ${name}`;
      for (const target of targets) row(target.label || target.id, () => visit(target));
    } else {
      const hits = bufferReferences(text, name);
      for (const target of targets) {
        for (const ref of index.incoming.get(target.id) || []) {
          if (ref.id !== id || !hits.some(hit => hit.line === ref.line)) hits.push(ref);
        }
      }
      results.textContent = `References · ${name} (${hits.length})`;
      for (const hit of hits) row(`${hit.line ? `L${hit.line} · ` : ""}${hit.label}`, () => visit(hit));
    }
    q("#ed-side").scrollTop = 0;
  }
  q("#ed-definition").onclick = () => navigate(false);
  q("#ed-references").onclick = () => navigate(true);

  function checkpoint() {
    if (editable && text !== savedText && text !== clearedText && !rememberRevision(project, id, text, revision, true)) {
      historyUnavailable = true;
    }
  }
  function change(value, caret, record = true) {
    if (!editable) return;
    if (compareMode) cmpBtn.click();
    if (record) stack.push(value, caret);
    ta.value = value;
    ta.focus();
    ta.setSelectionRange(caret, caret);
    compMenu.classList.add("hidden");
    results.replaceChildren();
    updateView();
  }
  function undo(delta) {
    const next = stack.step(delta);
    if (next) change(next.text, next.caret, false);
  }
  if (editable) {
    q("#ed-undo").onclick = () => undo(-1);
    q("#ed-redo").onclick = () => undo(1);
    q("#ed-history").onclick = () => {
      checkpoint();
      const history = localHistory(project, id).filter(e => e.text !== text);
      results.textContent = historyUnavailable ? "Local history unavailable or full."
        : history.length ? "Restore to buffer · Save to apply" : "No previous local edits";
      for (const entry of history) {
        const date = new Date(entry.time).toLocaleString();
        const label = `${entry.draft ? "Draft" : "Saved"} · ${date} · ${entry.text.slice(0, 55)}`;
        row(`Restore ${label}`, () => {
          if (entry.revision !== revision && !window.confirm("Different revision. Load into the editor for review? This does not save to disk.")) return;
          checkpoint();
          change(entry.text, 0);
        });
      }
      row("Clear local history for this file…", () => {
        if (!window.confirm("Delete all saved snapshots and drafts of this file from this browser?")) return;
        try {
          localStorage.removeItem(historyKey(project, id));
          historyUnavailable = false;
          clearedText = text;
          results.textContent = "Local history cleared. Future edits will create new snapshots.";
        } catch {
          results.textContent = "Cannot clear local history. Check browser storage permissions.";
        }
      });
      q("#ed-side").scrollTop = 0;
    };
    ta.addEventListener("beforeinput", ev => {
      if (ev.inputType === "historyUndo" || ev.inputType === "historyRedo") {
        ev.preventDefault();
        undo(ev.inputType === "historyUndo" ? -1 : 1);
      }
    });
    window.addEventListener("pagehide", checkpoint);
  }

  async function saveResource() {
    if (!editable || !saveBtn || saveBtn.disabled) return;
    const submitted = ta.value;
    saving = true;
    saveBtn.disabled = true;
    q("#ed-conflict").classList.add("hidden");
    try {
      const updated = await ctx.post("/api/ide/resource", {
        id,
        text: submitted,
        revision,
      });
      if (dead) return;
      historyUnavailable = !rememberRevision(project, id, savedText, revision);
      detail = updated || detail;
      revision = detail.revision ?? revision;
      savedText = (typeof updated?.text === "string" ? updated.text : submitted).replace(/\r\n?/g, "\n");
      if (ctx.notify) ctx.notify("Saved resource", "ok");
    } catch (err) {
      if (dead) return;
      if (err.status === 409) {
        q("#ed-conflict").classList.remove("hidden");
        if (ctx.notify) ctx.notify("Save conflict (409): resource changed on disk", "warn");
      } else if (ctx.notify) {
        ctx.notify(`Save failed: ${err.message}`, "danger");
      }
    } finally {
      saving = false;
      if (!dead) updateView();
    }
  }

  ta.addEventListener("input", () => {
    stack.push(ta.value, ta.selectionStart);
    results.replaceChildren();
    compMenu.classList.add("hidden");
    updateView();
  });
  ta.addEventListener("scroll", () => {
    hi.scrollTop = ta.scrollTop;
    hi.scrollLeft = ta.scrollLeft;
    gutter.scrollTop = ta.scrollTop;
  });
  ta.addEventListener("keydown", (ev) => {
    hideHover();
    if (ev.key === "F12") {
      ev.preventDefault();
      ev.stopPropagation();
      navigate(ev.shiftKey);
    } else if (editable && (ev.ctrlKey || ev.metaKey) && /^[zy]$/i.test(ev.key)) {
      ev.preventDefault();
      ev.stopPropagation();
      undo(ev.shiftKey || ev.key.toLowerCase() === "y" ? 1 : -1);
    } else if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "s") {
      ev.preventDefault();
      saveResource();
    } else if (!ev.shiftKey && (ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "f") {
      ev.preventDefault();
      findInput.focus();
      findInput.select();
    } else if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "g") {
      ev.preventDefault();
      const raw = window.prompt("Go to line:");
      if (raw) jumpToLine(Number(raw));
    } else if (ev.ctrlKey && ev.code === "Space") {
      ev.preventDefault();
      openCompletions();
    } else if (ev.key === "Escape") {
      compMenu.classList.add("hidden");
    }
  });

  compMenu.addEventListener("click", (ev) => {
    const btn = ev.target.closest("[data-word]");
    if (!btn) return;
    const word = btn.dataset.word;
    const pLen = Number(btn.dataset.prefixLen) || 0;
    const pos = ta.selectionStart;
    change(ta.value.slice(0, pos - pLen) + word + ta.value.slice(pos), pos - pLen + word.length);
  });

  findInput.addEventListener("input", updateFind);
  findInput.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") {
      ev.preventDefault();
      stepFind(ev.shiftKey ? -1 : 1);
    }
  });
  q("#ed-find-prev").addEventListener("click", () => stepFind(-1));
  q("#ed-find-next").addEventListener("click", () => stepFind(1));
  q("#ed-goto-line").addEventListener("click", () => {
    const raw = window.prompt("Go to line:");
    if (raw) jumpToLine(Number(raw));
  });
  if (saveBtn) saveBtn.addEventListener("click", saveResource);
  q("#ed-reload-latest").addEventListener("click", () => ctx.refresh && ctx.refresh());

  const cmpBtn = q("#ed-toggle-compare");
  if (cmpBtn) {
    cmpBtn.addEventListener("click", () => {
      compareMode = !compareMode;
      cmpBtn.classList.toggle("active", compareMode);
      q("#ed-code-stage").classList.toggle("hidden", compareMode);
      comparePane.classList.toggle("hidden", !compareMode);
      if (compareMode) renderCompare();
    });
  }

  q("#ed-side").addEventListener("click", (ev) => {
    const btn = ev.target.closest("[data-line]");
    if (btn) jumpToLine(Number(btn.dataset.line));
  });

  updateView();
  ctx.registerJump?.(jumpToLine);
  if (ctx.line != null) {
    jumpToLine(ctx.line);
  }

  return () => {
    checkpoint();
    window.removeEventListener("pagehide", checkpoint);
    hideHover();
    dead = true;
    root.remove();
  };
}
