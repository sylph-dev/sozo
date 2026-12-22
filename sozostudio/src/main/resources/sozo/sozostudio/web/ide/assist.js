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
  root.innerHTML = `<div>
      <canvas tabindex="0" aria-label="Select cells with arrows; Shift extends"></canvas>
      <p>Drag or use arrows · Shift extends · amber = proposed</p>
      <output></output>
    </div>
    <fieldset>
      <legend>Map assistant</legend>
      <label>Tile to widen<select></select></label>
      <button type="button">Preview widen</button>
      <span class="mapAssist-hint">One step in four directions within selection, offline.</span>
      <details>
        <summary>Manual AI handoff</summary>
        <label>Describe the edit<textarea maxlength="2000"></textarea></label>
        <button type="button">Prepare request</button>
        <label>Copy to your agent manually. Nothing is sent.<textarea readonly></textarea></label>
        <label>Paste JSON response<textarea maxlength="65536"></textarea></label>
        <button type="button">Preview response</button>
      </details>
      <p role="status"></p>
      <pre></pre>
      <div class="mapAssist-actions">
        <button type="button">Approve</button>
        <button type="button">Discard</button>
        <button type="button">Undo last save</button>
      </div>
    </fieldset>`;

  const q = (s) => root.querySelector(s);
  const c = q("canvas");
  const p = c.getContext("2d");
  const tile = q("select");
  const [wide, prepare, preview, approve, discard, undo] = root.querySelectorAll("button");
  const [prompt, request, response] = root.querySelectorAll("textarea");
  const { width: w, height: h, layer } = g;
  const scale = Math.max(1, Math.min(24, Math.floor(4096 / Math.max(w, h))));
  c.width = w * scale;
  c.height = h * scale;

  let a = [0, 0];
  let b = a;
  let drag = null;
  let image = null;
  let changes = [];
  let inverse = [];
  let busy = false;
  let dead = false;
  let token = null;

  const at = (x, y) => g.cells[y * w + x];
  const say = (t) => { q("[role=status]").textContent = t; };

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

  function draw() {
    if (!p) return;
    if (image) {
      p.drawImage(image, 0, 0, c.width, c.height);
    } else {
      g.cells.forEach((v, i) => {
        p.fillStyle = `hsl(${(v * 137.5) % 360} 45% 36%)`;
        p.fillRect((i % w) * scale, Math.floor(i / w) * scale, scale, scale);
      });
    }
    p.fillStyle = "#ffb300bb";
    for (const { x, y } of changes) {
      p.fillRect(x * scale, y * scale, scale, scale);
    }
    p.strokeStyle = "#ffffff";
    p.lineWidth = 2;
    p.strokeRect(
      Math.min(a[0], b[0]) * scale,
      Math.min(a[1], b[1]) * scale,
      (1 + Math.abs(a[0] - b[0])) * scale,
      (1 + Math.abs(a[1] - b[1])) * scale
    );
  }

  function reload() {
    image = null;
    draw();
    if (!d.imageUrl || typeof location === "undefined") return;
    const url = new URL(d.imageUrl, location.href);
    if (url.origin !== location.origin || !/^https?:$/.test(url.protocol)) return;
    const img = new Image();
    const snapshot = d;
    img.onload = () => {
      if (!dead && snapshot === d) {
        image = img;
        draw();
      }
    };
    img.src = url.href;
  }

  function stage(list = []) {
    changes = list;
    ctx.markDirty(Boolean(list.length));
    approve.disabled = discard.disabled = !list.length;
    undo.disabled = !inverse.length || Boolean(list.length);
    q("pre").textContent = list.map((t) => `(${t.x},${t.y})  ${t.before} → ${t.after}`).join("\n");
    draw();
    say(list.length ? `${list.length} proposed changes` : "");
  }

  function reset() {
    token = null;
    request.value = response.value = "";
    preview.disabled = true;
    const cells = region();
    tile.replaceChildren(...Array.from(new Set(cells.map((t) => t.before)), (v) => new Option(String(v), String(v))));
    wide.disabled = prepare.disabled = !cells.length;
    q("output").textContent = `${layer} · ${a} to ${b} · ${cells.length || "Over 256"} cells · anchor tile ${at(...a)}`;
    stage();
  }

  const clamp = (v, n) => Math.min(n - 1, Math.max(0, v));
  function point(e) {
    const r = c.getBoundingClientRect();
    return [
      clamp(Math.floor(((e.clientX - r.left) * w) / r.width), w),
      clamp(Math.floor(((e.clientY - r.top) * h) / r.height), h),
    ];
  }

  c.onpointerdown = (e) => {
    if (!busy && !changes.length && e.button === 0) {
      drag = e.pointerId;
      if (c.setPointerCapture) c.setPointerCapture(drag);
      a = b = point(e);
      reset();
    }
  };
  c.onpointermove = (e) => {
    if (e.pointerId === drag) {
      b = point(e);
      reset();
    }
  };
  c.onlostpointercapture = () => { drag = null; };
  c.onkeydown = (e) => {
    const i = ["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].indexOf(e.key);
    if (i < 0 || busy || changes.length) return;
    e.preventDefault();
    b = b.slice();
    const k = i >> 1;
    b[k] = clamp(b[k] + (i % 2 ? 1 : -1), k ? h : w);
    if (!e.shiftKey) a = b;
    reset();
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

  async function save(list, revert) {
    if (busy || !list.length) return;
    busy = q("fieldset").disabled = true;
    ctx.markDirty(true);
    say("Saving…");
    try {
      const next = await ctx.post("/api/ide/map", { id: d.id, revision: d.revision, layer, changes: list });
      if (dead) return;
      const grid = next?.grid;
      if (
        next?.id !== d.id ||
        next.revision == null ||
        !next.editable ||
        grid?.layer !== layer ||
        grid.width !== w ||
        grid.height !== h ||
        !Array.isArray(grid.cells) ||
        grid.cells.length !== w * h ||
        !grid.cells.every(isInt) ||
        !list.every((t) => grid.cells[t.y * w + t.x] === t.after)
      ) {
        throw new Error("Unconfirmed map save");
      }
      d = next;
      g = grid;
      inverse = revert ? [] : list.map((t) => ({ ...t, before: t.after, after: t.before }));
      reset();
      reload();
      say(revert ? "Undone." : "Saved.");
      if (ctx.notify) ctx.notify(revert ? "Map edit undone" : "Map edit saved", "ok");
    } catch {
      if (!dead) say("Save not confirmed. Reopen the map to check its revision.");
    } finally {
      if (!dead) {
        busy = q("fieldset").disabled = false;
        ctx.markDirty(Boolean(changes.length));
      }
    }
  }

  approve.onclick = () => save(changes, false);
  undo.onclick = () => save(inverse, true);
  discard.onclick = reset;

  reset();
  reload();
  return () => {
    dead = true;
    root.remove();
  };
}
