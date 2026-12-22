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

export async function mountEditor(container, ctx) {
  let detail = ctx.detail || {};
  let text = typeof detail.text === "string" ? detail.text : "";
  let savedText = text;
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
            <textarea id="ed-textarea" class="ed-textarea" spellcheck="false" autocomplete="off" ${editable ? "" : "readonly"}></textarea>
          </div>
        </div>
        <div id="ed-compare-pane" class="ed-compare-pane hidden"></div>
        <div id="ed-complete-menu" class="ed-complete-menu hidden" role="listbox"></div>
      </div>
      <aside class="ed-side" id="ed-side">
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
    ctx.markDirty(dirty);
    if (saveBtn) saveBtn.disabled = !dirty;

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
      .map((w, i) => `<button type="button" class="ed-comp-item${i === 0 ? " active" : ""}" data-word="${escHtml(w)}" data-prefix-len="${prefix.length}">${escHtml(w)}</button>`)
      .join("");
    compMenu.classList.remove("hidden");
  }

  async function saveResource() {
    if (!editable || !saveBtn || saveBtn.disabled) return;
    saveBtn.disabled = true;
    q("#ed-conflict").classList.add("hidden");
    try {
      const updated = await ctx.post("/api/ide/resource", {
        id: detail.id || ctx.resource.id,
        text: ta.value,
        revision,
      });
      if (dead) return;
      detail = updated || detail;
      revision = detail.revision ?? revision;
      savedText = typeof detail.text === "string" ? detail.text : ta.value;
      ctx.markDirty(false);
      if (ctx.notify) ctx.notify("Saved resource", "ok");
      updateView();
    } catch (err) {
      if (dead) return;
      if (err.status === 409) {
        q("#ed-conflict").classList.remove("hidden");
        if (ctx.notify) ctx.notify("Save conflict (409): resource changed on disk", "warn");
      } else if (ctx.notify) {
        ctx.notify(`Save failed: ${err.message}`, "danger");
      }
      saveBtn.disabled = false;
    }
  }

  ta.addEventListener("input", () => {
    compMenu.classList.add("hidden");
    updateView();
  });
  ta.addEventListener("scroll", () => {
    hi.scrollTop = ta.scrollTop;
    hi.scrollLeft = ta.scrollLeft;
    gutter.scrollTop = ta.scrollTop;
  });
  ta.addEventListener("keydown", (ev) => {
    if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "s") {
      ev.preventDefault();
      saveResource();
    } else if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === "f") {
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
    ta.value = ta.value.slice(0, pos - pLen) + word + ta.value.slice(pos);
    const nextPos = pos - pLen + word.length;
    ta.focus();
    ta.setSelectionRange(nextPos, nextPos);
    compMenu.classList.add("hidden");
    updateView();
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
  if (ctx.line != null) {
    jumpToLine(ctx.line);
  }

  return () => {
    dead = true;
    root.remove();
  };
}
