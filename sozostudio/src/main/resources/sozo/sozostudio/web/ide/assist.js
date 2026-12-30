// Assisted Map Editor component — keyboard/drag selection, offline deterministic 4-neighbor widen,
// explicit manual structured AI request/response handoff (zero silent uploads), diff, approve & undo.

export function mountAssist(container, ctx) {
  let d = ctx.detail;
  let g = d?.grid;
  const isInt = Number.isSafeInteger;
  if (
    !d?.editable ||
    d.revision == null ||
    d.id !== ctx.resource.id ||
    !g ||
    typeof g.layer !== "string" ||
    ![g.width, g.height].every((n) => isInt(n) && n > 0 && n <= 4096) ||
    !Array.isArray(g.cells) ||
    g.cells.length !== g.width * g.height ||
    !g.cells.every(isInt)
  ) {
    container.textContent = "An editable grid and revision are required (maximum 4096 per axis).";
    return;
  }

  const root = document.createElement("section");
  root.className = "mapAssist";
  container.replaceChildren(root);
  root.innerHTML = `<fieldset aria-label="Map editor">
    <div class="mapAssist-row mapAssist-bar">
      <label>Tool<select data-map="tool"></select></label>
      <label>Terrain<select data-map="brush"></select></label>
      <label>Frame<select data-map="frame">
        <option value="none">Off</option><option value="snes">SNES · 256 × 224</option>
        <option value="wide">Wide · 16:9</option></select></label>
      <label>Zoom<select data-map="zoom"><option value="1">Fit width</option>
        <option value="2">2×</option><option value="4">4×</option><option value="8">8×</option></select></label>
      <label><input type="checkbox" data-map="animate">Animate</label>
      <button data-map="undo">Undo</button><button data-map="redo">Redo</button>
    </div>
    <div class="mapAssist-body">
      <div class="mapAssist-view">
        <div class="mapAssist-scroll"><canvas tabindex="0" aria-label="Select cells with arrows; Shift extends"></canvas></div>
        <output></output><p data-map="hint"></p>
      </div>
      <div class="mapAssist-inspector">
        <h3>Inspector</h3>
        <label>Object<select data-map="object"></select></label>
        <p data-map="info"></p>
        <div class="mapAssist-row">
          <button data-map="script">Open script</button><button data-map="research" title="Open ROM analysis for this object">Analysis</button>
          <button data-map="play">Play from here</button><button data-map="capture">Bind current state</button>
        </div>
        <p role="status"></p><pre></pre>
        <div class="mapAssist-row">
          <button data-map="approve">Approve</button><button data-map="discard">Discard</button>
        </div>
        <fieldset data-map="assistant">
          <h3>Map assistant</h3>
          <label>Tile to widen<select data-map="tile"></select></label>
          <button data-map="wide">Preview widen</button>
          <span class="mapAssist-hint">One step in four directions within selection, offline.</span>
          <details>
            <summary>Manual AI handoff</summary>
            <label>Describe the edit<textarea maxlength="2000"></textarea></label>
            <button data-map="prepare">Prepare request</button>
            <label>Copy to your agent manually. Nothing is sent.<textarea readonly></textarea></label>
            <label>Paste JSON response<textarea maxlength="65536"></textarea></label>
            <button data-map="preview">Preview response</button>
          </details>
        </fieldset>
      </div>
    </div>
  </fieldset>`;

  const q = (s) => root.querySelector(s);
  const ui = Object.fromEntries([...root.querySelectorAll("[data-map]")].map(el => [el.dataset.map, el]));
  const { tool, brush, frame, animate, tile, wide, prepare, preview, approve, discard, undo, redo } = ui;
  const [prompt, request, response] = root.querySelectorAll("textarea");
  const c = q("canvas");
  const p = c.getContext("2d");
  const { width: w, height: h, layer } = g;
  const scale = Math.max(1, Math.min(24, Math.floor(4096 / Math.max(w, h))));
  c.width = w * scale;
  c.height = h * scale;
  const base = document.createElement("canvas");
  base.width = c.width;
  base.height = c.height;
  const background = base.getContext("2d");
  const past = [], future = [];
  let a = [0, 0];
  let b = a;
  let drag = null;
  let changes = [], move = null;
  let busy = false;
  let dead = false;
  let token = null;
  let animations = [], timer;
  let objects = [], brushes = [];
  let tileset = null;
  const selected = () => objects.find(o => o.id === ui.object.value);
  const at = (x, y) => g.cells[y * w + x];
  const say = (t) => { q("[role=status]").textContent = t; };
  const dirty = () => !!(changes.length || move);
  const blocked = () => busy || dead || dirty();
  const clamp = (v, n) => Math.min(n - 1, Math.max(0, v));
  const rect = o => [o.x * scale, o.y * scale, (o.width ?? 1) * scale, (o.height ?? 1) * scale];
  const colors = { actor: "#5ceac9", trigger: "#ffae5d", door: "#fff288", camera: "#8cbaff", zone: "#accfff", collision: "#ff8383" };
  const modes = { select: "Inspect / move", cells: "Select cells", brush: "Paint terrain", collision: "Collision swap" };

  function region() {
    const cells = [];
    for (let y = Math.min(a[1], b[1]); y <= Math.max(a[1], b[1]); y++) {
      for (let x = Math.min(a[0], b[0]); x <= Math.max(a[0], b[0]); x++) {
        if (cells.length === 256) return [];
        cells.push({ x, y, before: at(x, y) });
      }
    }
    return cells;
  }

  function drawTile(ctx2d, tileId, gx, gy) {
    if (!tileset?.img?.naturalWidth) return false;
    const localId = tileId - tileset.firstId;
    if (localId < 0) return false;
    const ts = tileset.tileSize;
    const cols = tileset.columns || Math.floor(tileset.img.naturalWidth / ts);
    if (cols <= 0) return false;
    const rows = tileset.img.naturalHeight ? Math.floor(tileset.img.naturalHeight / ts) : 0;
    if (rows > 0 && localId >= cols * rows) return false;
    const sx = (localId % cols) * ts;
    const sy = Math.floor(localId / cols) * ts;
    ctx2d.drawImage(tileset.img, sx, sy, ts, ts, gx * scale, gy * scale, scale, scale);
    return true;
  }

  function draw() {
    if (!p) return;
    p.imageSmoothingEnabled = false;
    p.drawImage(base, 0, 0);
    if (animate.checked) {
      for (const sprite of animations) {
        const index = Math.floor(performance.now() / sprite.ms) % sprite.frames.length;
        const img = sprite.frames[index];
        if (!img?.naturalWidth) continue;
        const box = rect(sprite);
        if (move && sprite.object === move.id) {
          box[0] += (move.x - move.beforeX) * scale;
          box[1] += (move.y - move.beforeY) * scale;
        }
        p.drawImage(img, ...box);
      }
    }
    if (tool.value === "collision") {
      p.fillStyle = "#ff786988";
      g.collision.forEach((code, i) => {
        if (code) p.fillRect((i % w) * scale, Math.floor(i / w) * scale, scale, scale);
      });
    }
    const active = selected();
    if (tool.value === "select") {
      for (const o of objects) {
        const color = colors[o.kind] || "#ddd";
        p.strokeStyle = color;
        p.lineWidth = 2;
        p.fillStyle = color + "33";
        p.fillRect(...rect(o));
        p.strokeRect(...rect(o));
      }
      if (active) {
        p.strokeStyle = move ? "#ffb300" : "white";
        p.lineWidth = 3;
        p.strokeRect(...rect({ ...active, ...move }));
      }
    }
    for (const { x, y, after } of changes) {
      if (drawTile(p, after, x, y)) {
        p.fillStyle = "#ffb30055";
        p.fillRect(x * scale, y * scale, scale, scale);
        p.strokeStyle = "#ffb300";
        p.lineWidth = 1;
        p.strokeRect(x * scale, y * scale, scale, scale);
      } else {
        p.fillStyle = "#ffb300bb";
        p.fillRect(x * scale, y * scale, scale, scale);
      }
    }
    if (!active || tool.value !== "select") {
      p.strokeStyle = "#ffffff";
      p.lineWidth = 2;
      p.strokeRect(Math.min(a[0], b[0]) * scale, Math.min(a[1], b[1]) * scale,
        (1 + Math.abs(a[0] - b[0])) * scale, (1 + Math.abs(a[1] - b[1])) * scale);
    }
    if (frame.value !== "none") {
      const height = 224 * scale / (g.tileSize || 16);
      const width = height * (frame.value === "wide" ? 16 / 9 : 256 / 224);
      const left = Math.max(0, Math.min(c.width - width, (b[0] + .5) * scale - width / 2));
      const top = Math.max(0, Math.min(c.height - height, (b[1] + .5) * scale - height / 2));
      p.beginPath();
      p.rect(0, 0, c.width, c.height);
      p.rect(left, top, Math.min(width, c.width), Math.min(height, c.height));
      p.fillStyle = "#03071299";
      p.fill("evenodd");
      p.strokeStyle = "#fff";
      p.lineWidth = 2;
      p.strokeRect(left, top, width, height);
    }
  }

  function loadImage(src, loaded) {
    if (!src || typeof location === "undefined") return null;
    let url;
    try { url = new URL(src, location.href); } catch { return null; }
    if (!/^data:image\/png;base64,/i.test(url.href) &&
        (url.origin !== location.origin || !/^https?:$/.test(url.protocol))) return null;
    const img = new Image();
    const snapshot = d;
    img.onload = () => {
      if (!dead && snapshot === d) {
        loaded?.(img);
        draw();
      }
    };
    img.src = url.href;
    return img;
  }

  function playback() {
    clearInterval(timer);
    if (animate.checked && animations.length) timer = setInterval(draw, Math.min(...animations.map(a => a.ms), 100));
    draw();
  }
  animate.onchange = playback;
  frame.onchange = draw;
  function reveal() {
    const view = q(".mapAssist-scroll");
    const x = (b[0] + .5) * c.clientWidth / w;
    const y = (b[1] + .5) * c.clientHeight / h;
    // Scroll the map only, never the parent inspector or script editor.
    if (x < view.scrollLeft || x >= view.scrollLeft + view.clientWidth) view.scrollLeft = x - view.clientWidth / 2;
    if (y < view.scrollTop || y >= view.scrollTop + view.clientHeight) view.scrollTop = y - view.clientHeight / 2;
  }
  ui.zoom.onchange = () => {
    c.style.width = `${100 * Number(ui.zoom.value)}%`;
    reveal();
  };

  function reload() {
    objects = g.objects ?? [];
    brushes = g.brushes ?? [];
    const available = ["select", "cells"];
    if (brushes.length) available.push("brush");
    if (g.collision?.length === w * h) available.push("collision");
    function options(select, entries) {
      const previous = select.value;
      select.replaceChildren(...entries.map(([value, label]) => new Option(label, value)));
      if (entries.some(([value]) => String(value) === previous)) select.value = previous;
    }
    options(tool, available.map(mode => [mode, modes[mode]]));
    options(brush, brushes.map(t => [t.tile, t.label]));
    options(ui.object, [["", "No object"], ...objects.map(o => [o.id, `${o.kind} · ${o.label || o.id}`])]);
    ui.object.parentElement.hidden = !objects.length;
    ui.play.hidden = !g.play?.warning;
    ui.capture.hidden = !g.play?.captureWarning;
    animations = (g.animations || []).filter(s => s.frames?.length).map(s => ({
      ...s, ms: Math.max(50, Number(s.ms) || 200), frames: s.frames.map(src => loadImage(src)),
    }));
    animate.parentElement.hidden = !animations.length;
    animate.parentElement.title = animations.map(a => a.label).join(", ");
    tileset = null;
    if (background) {
      background.imageSmoothingEnabled = false;
      g.cells.forEach((v, i) => {
        background.fillStyle = `hsl(${(v * 137.5) % 360} 45% 36%)`;
        background.fillRect((i % w) * scale, Math.floor(i / w) * scale, scale, scale);
      });
      const tsObj = g.tileset && typeof g.tileset === "object" ? g.tileset : null;
      const tsUrl = tsObj?.url || g.tilesetUrl || d.tilesetUrl || null;
      const tsTileSize = Math.max(1, Number(tsObj?.tileSize ?? g.tileSize) || 16);
      const tsCols = Math.max(0, Number(tsObj?.columns ?? g.tilesetColumns) || 0);
      const tsFirstId = Number(tsObj?.firstId ?? g.tileFirstId) || 0;
      if (tsUrl) {
        loadImage(tsUrl, (img) => {
          tileset = { img, tileSize: tsTileSize, columns: tsCols, firstId: tsFirstId };
          background.imageSmoothingEnabled = false;
          g.cells.forEach((v, i) => {
            drawTile(background, v, i % w, Math.floor(i / w));
          });
        });
      }
      const previewUrl = d.imageUrl || g.imageUrl || g.previewUrl || null;
      if (previewUrl) {
        loadImage(previewUrl, (img) => {
          background.imageSmoothingEnabled = false;
          background.drawImage(img, 0, 0, c.width, c.height);
        });
      }
    }
    reset();
    playback();
  }

  function stage(list = [], proposed = null) {
    changes = list;
    move = proposed;
    ctx.markDirty(dirty());
    approve.disabled = discard.disabled = !dirty();
    undo.disabled = !past.length || dirty();
    redo.disabled = !future.length || dirty();
    for (const el of [tool, brush, ui.object, ui.assistant, ui.play, ui.capture, ui.research]) el.disabled = dirty();
    q("pre").textContent = move ? `(${move.beforeX},${move.beforeY}) → (${move.x},${move.y})` :
      list.map((t) => `(${t.x},${t.y})  ${t.before} → ${t.after}`).join("\n");
    draw();
    say(move ? `Move ${selected().label || move.id}?` : list.length ? `${list.length} proposed changes` : "");
  }

  function reset() {
    token = null;
    request.value = response.value = "";
    preview.disabled = true;
    const cells = region();
    tile.replaceChildren(...Array.from(new Set(cells.map((t) => t.before)), (v) => new Option(String(v), String(v))));
    wide.disabled = prepare.disabled = !cells.length;
    const code = g.collision?.[b[1] * w + b[0]];
    q("output").textContent = `${layer} · ${a} to ${b} · ${cells.length || "Over 256"} cells · tile ${at(...b)}` +
      (code == null ? "" : ` · collision ${code}`);
    const o = selected();
    ui.info.textContent = o ? [o.label || o.id, `${o.x},${o.y} · ${o.width ?? 1} × ${o.height ?? 1}`,
      o.editable ? "Drag to move" : "Read-only", o.status, o.help].filter(Boolean).join(" · ") : "";
    ui.script.hidden = !(o?.script && ctx.openSplit);
    ui.research.hidden = !(o?.research && ctx.research);
    brush.parentElement.hidden = tool.value !== "brush";
    ui.hint.textContent = ({
      select: "Click an object to inspect · Drag to move or select cells · Shift + arrows extends",
      cells: "Drag or use arrows · Shift extends · Amber marks proposed changes",
      brush: `Drag a rectangle or press Enter to paint · ${brushes.find(t => t.tile === Number(brush.value))?.help || "Up to 256 cells"}`,
      collision: "Red marks collision · Drag between cells to swap tiles, or Shift + arrows then Enter",
    })[tool.value];
    stage();
  }

  function pick(o, split = false) {
    ui.object.value = o?.id || "";
    if (o) {
      tool.value = "select";
      a = b = [clamp(Math.floor(o.x), w), clamp(Math.floor(o.y), h)];
    }
    reset();
    if (o) reveal();
    if (split && o?.script) ctx.openSplit?.(o.script, o.line ?? null);
  }
  function sync({ detail: { script, line } }) {
    if (blocked() || drag) return;
    const matches = objects.filter(o => o.script === script);
    const match = matches.find(o => o.line === line) || matches.find(o => o.line == null);
    if (match) pick(match);
  }
  container.addEventListener("map-select", sync);
  ui.object.onchange = () => pick(selected(), true);
  ui.script.onclick = () => ctx.openSplit(selected().script, selected().line ?? null);
  ui.research.onclick = () => ctx.research(selected().research);
  tool.onchange = brush.onchange = () => pick(null);

  function point(e) {
    const r = c.getBoundingClientRect();
    return [((e.clientX - r.left) * w) / r.width, ((e.clientY - r.top) * h) / r.height];
  }
  const cell = ([x, y]) => [clamp(Math.floor(x), w), clamp(Math.floor(y), h)];
  function propose(o = null) {
    if (tool.value === "brush") {
      const after = Number(brush.value);
      const cells = region();
      stage(cells.filter(t => t.before !== after).map(t => ({ ...t, after })));
      if (!changes.length) say(cells.length ? "No tiles would change." : "Select up to 256 cells.");
    } else if (tool.value === "collision" || (o?.editable && o.swap)) {
      if (at(...a) === at(...b)) return say("Choose two different tiles.");
      stage([a, b].map(([x, y], i) => ({ x, y, before: at(x, y), after: at(...(i ? a : b)) })));
    } else if (o?.editable) {
      const x = o.x + b[0] - a[0], y = o.y + b[1] - a[1];
      if (x < 0 || y < 0 || x + (o.width ?? 1) > w || y + (o.height ?? 1) > h) {
        return say("Keep the entire object inside the map.");
      }
      if (x !== o.x || y !== o.y) stage([], { id: o.id, beforeX: o.x, beforeY: o.y, x, y });
    }
  }

  c.onpointerdown = e => {
    if (blocked() || drag || e.button !== 0) return;
    const [x, y] = point(e);
    const hits = tool.value === "select" ? objects.filter(o => x >= o.x && y >= o.y &&
      x < o.x + (o.width ?? 1) && y < o.y + (o.height ?? 1)) : [];
    const target = hits.sort((l, r) =>
      (l.width ?? 1) * (l.height ?? 1) - (r.width ?? 1) * (r.height ?? 1))[0];
    // Click the smallest target, but drag the selected region even over nested objects.
    const o = hits.includes(selected()) ? selected() : target;
    drag = { id: e.pointerId, o, target };
    c.setPointerCapture(e.pointerId);
    ui.object.value = o?.id || "";
    a = b = cell([x, y]);
    reset();
  };
  c.onpointermove = e => {
    if (e.pointerId !== drag?.id) return;
    const next = cell(point(e));
    if (next[0] === b[0] && next[1] === b[1]) return;
    b = next;
    reset();
    propose(drag.o);
  };
  c.onpointerup = e => {
    if (e.pointerId !== drag?.id) return;
    const { o, target } = drag;
    drag = null;
    b = cell(point(e));
    reset();
    if (target && a[0] === b[0] && a[1] === b[1]) pick(target, true);
    else propose(o);
  };
  c.onlostpointercapture = c.onpointercancel = () => {
    if (!drag) return;
    drag = null;
    b = a;
    reset();
  };
  c.onkeydown = e => {
    if (blocked() || drag) return;
    if (e.key === "Enter") {
      e.preventDefault();
      return propose(selected());
    }
    const i = ["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].indexOf(e.key);
    if (i < 0) return;
    e.preventDefault();
    b = b.slice();
    const k = i >> 1;
    b[k] = clamp(b[k] + (i % 2 ? 1 : -1), k ? h : w);
    if (!e.shiftKey) {
      a = b;
      ui.object.value = "";
    }
    reset();
    reveal();
  };

  wide.onclick = () => {
    const after = Number(tile.value);
    const cells = region();
    stage(
      cells
        .filter(
          (t) =>
            t.before !== after &&
            cells.some((s) => s.before === after && Math.abs(t.x - s.x) + Math.abs(t.y - s.y) === 1)
        )
        .map((t) => ({ ...t, after }))
    );
    if (!changes.length) say("Select both the target and adjacent tiles.");
  };

  prompt.oninput = reset;
  response.oninput = tile.onchange = () => stage();

  prepare.onclick = () => {
    reset();
    if (!prompt.value.trim()) return say("Describe the edit first.");
    const rand = new Uint32Array(4);
    crypto.getRandomValues(rand);
    token = Array.from(rand).join("-");
    request.value = JSON.stringify({
      prompt: prompt.value,
      layer,
      cells: region(),
      instructions:
        "Return only JSON matching reply. Use unique listed coordinates and existing selected tile values only. Replace placeholders with integers.",
      reply: { token, changes: [{ x: "integer", y: "integer", before: "integer", after: "integer" }] },
    });
    preview.disabled = false;
  };

  preview.onclick = () => {
    stage();
    try {
      const r = JSON.parse(response.value);
      const cells = region();
      const used = new Set();
      if (!token || r.token !== token || !Array.isArray(r.changes) || !r.changes.length || r.changes.length > cells.length) {
        throw new Error("Invalid response envelope");
      }
      stage(
        r.changes.map(({ x, y, before, after }) => {
          const t = cells.find((s) => s.x === x && s.y === y && s.before === before);
          if (!t || used.has(t) || before === after || !cells.some((s) => s.before === after)) {
            throw new Error("Invalid change entry");
          }
          used.add(t);
          return { ...t, after };
        })
      );
    } catch {
      say("Invalid or stale response. Check token, positions and tile values.");
    }
  };

  function reverse({ changes, move }) {
    return {
      changes: changes.map(t => ({ ...t, before: t.after, after: t.before })),
      move: move && { id: move.id, x: move.beforeX, y: move.beforeY, beforeX: move.x, beforeY: move.y },
    };
  }

  function lock(value) {
    busy = q("fieldset").disabled = value;
    ctx.markDirty(value || dirty());
  }

  async function save(direction) {
    if (busy || dead || drag) return;
    const history = direction === "undo" ? past : direction === "redo" ? future : null;
    if (history ? dirty() || !history.length : !dirty()) return;
    const entry = history ? history.at(-1) : { changes, move };
    const edit = direction === "undo" ? reverse(entry) : entry;
    lock(true);
    say("Saving…");
    try {
      const body = { id: d.id, revision: d.revision, layer, changes: edit.changes };
      if (edit.move) body.moves = [edit.move];
      const next = await ctx.post("/api/ide/map", body);
      if (dead) return;
      const grid = next?.grid;
      if (
        next?.id !== d.id || next.revision == null || next.revision === d.revision || !next.editable ||
        grid?.layer !== layer || grid.width !== w || grid.height !== h ||
        !Array.isArray(grid.cells) || grid.cells.length !== w * h || !grid.cells.every(isInt) ||
        !edit.changes.every(t => grid.cells[t.y * w + t.x] === t.after) ||
        (edit.move && !grid.objects?.some(o => o.id === edit.move.id && o.x === edit.move.x && o.y === edit.move.y))
      ) throw new Error("Unconfirmed map save");
      d = next;
      g = grid;
      if (history) history.pop();
      else future.length = 0;
      (direction === "undo" ? future : past).push(entry);
      if (past.length > 100) past.shift();
      if (edit.move) a = b = cell([edit.move.x, edit.move.y]);
      reload();
      reveal();
      const message = direction === "undo" ? "Undone." : direction === "redo" ? "Redone." : "Saved.";
      say(message);
      ctx.notify?.(message, "ok");
    } catch (error) {
      if (!dead) say(`Save not confirmed. Reopen the map to check its revision. ${error.message}`);
    } finally {
      if (!dead) lock(false);
    }
  }

  async function play(capture) {
    const warning = capture ? g.play?.captureWarning : g.play?.warning;
    if (blocked() || drag || !warning || !confirm(`${warning}\n\n${layer} · ${b}`)) return;
    lock(true);
    say(capture ? "Binding checkpoint…" : "Starting play…");
    try {
      const body = { id: d.id, revision: d.revision, layer, x: b[0], y: b[1], consent: true };
      if (capture) body.capture = true;
      const result = await ctx.post("/api/ide/play", body);
      if (!dead) say(result.message || "No confirmation returned.");
    } catch (error) {
      if (!dead) say(error.message);
    } finally {
      if (!dead) lock(false);
    }
  }

  ui.play.onclick = () => play(false);
  ui.capture.onclick = () => play(true);
  approve.onclick = () => save("apply");
  undo.onclick = () => save("undo");
  redo.onclick = () => save("redo");
  discard.onclick = reset;
  root.onkeydown = e => {
    if (!(e.ctrlKey || e.metaKey) || e.target.tagName === "TEXTAREA") return;
    const key = e.key.toLowerCase();
    if (key !== "z" && key !== "y") return;
    e.preventDefault();
    save(key === "y" || e.shiftKey ? "redo" : "undo");
  };

  reload();
  return () => {
    dead = true;
    clearInterval(timer);
    container.removeEventListener("map-select", sync);
    root.remove();
  };
}
