// Play & Replay Tests component — embedded Sylph A/B viewers, named save/list/load checkpoints,
// explicit Resume control (since state load pauses play), hot-reload, and isolated non-committing replay tests.

const suites = new Map();

export async function runIsolatedReplay(post, slot, timeline, allowRomMismatch = false) {
  const args = {
    from_slot: slot,
    candidates: [timeline],
    commit: "none",
    workers: 1,
    lean: true,
  };
  if (allowRomMismatch) args.allow_rom_mismatch = true;
  const { ok, result: r, error } = await post("/api/sylph/tool", {
    tool: "sylph_sim",
    args,
  });
  const b = r?.candidates?.[0];
  if (
    !ok ||
    r?.engine !== "v2" ||
    r.base !== "slot:" + slot ||
    r.committed_index != null ||
    !r.base_hash ||
    r.candidates?.length !== 1 ||
    !b?.accepted ||
    b.cancelled ||
    !Number.isInteger(b.frames_run) ||
    b.frames_run < 1 ||
    !b.state_hash
  ) {
    throw new Error(error || "No complete isolated replay");
  }
  return [r.base_hash, b.frames_run, b.state_hash].join(" → ");
}

export async function mountPlay(container, ctx) {
  const root = document.createElement("section");
  root.className = "ide-play";
  container.replaceChildren(root);

  const add = (parent, tag, text = "") => {
    const el = document.createElement(tag);
    el.textContent = text;
    parent.append(el);
    return el;
  };

  const message = add(root, "output", "Checking Sylph…");
  message.setAttribute("aria-live", "polite");
  const controls = add(root, "fieldset");

  let closed = false;
  const cleanup = () => {
    closed = true;
    root.remove();
  };

  const button = (parent, label, action) => {
    const b = add(parent, "button", label);
    b.type = "button";
    b.onclick = async () => {
      if (closed || controls.disabled) return;
      controls.disabled = true;
      message.textContent = label + "…";
      try {
        message.textContent = (await action()) || "Ready";
      } catch (e) {
        message.textContent = e.message;
      } finally {
        controls.disabled = false;
      }
    };
    return b;
  };

  let s;
  try {
    s = await ctx.get("/api/status");
  } catch (e) {
    message.textContent = e.message;
    return cleanup;
  }
  if (!root.isConnected) return cleanup;

  const a = Boolean(s.sylph_enabled);
  const b = Boolean(s.sylph_compare_enabled);
  if (!a && !b) {
    message.textContent = "No Sylph targets configured. Start Studio with --sylph-url.";
    return cleanup;
  }

  const viewers = add(root, "div");
  viewers.className = "ide-play-views";
  controls.before(viewers);

  let frameA = null;
  function addView(id, title) {
    const pane = add(viewers, "section");
    add(pane, "h3", title);
    const frame = add(pane, "iframe");
    frame.title = title;
    frame.src = "/embed/sylph-" + id + "/?view=play&embed=1" + (id === "b" ? "&muted=1" : "");
    if (id === "a") frameA = frame;
  }
  if (a) addView("a", "A · Primary");
  if (b) addView("b", "B · Compare (muted)");
  message.textContent = "Focus a player for live input. Targets run independently.";

  const syncFrameA = () => {
    try {
      if (frameA && frameA.contentWindow && typeof frameA.contentWindow.syncPlayControlFromServer === "function") {
        frameA.contentWindow.syncPlayControlFromServer();
      }
    } catch {}
  };

  const playBar = add(controls, "div");
  if (a) {
    button(playBar, "Resume A", async () => {
      const r = await ctx.post("/embed/sylph-a/api/play/control", { running: true });
      if (!r?.ok || !r.running) throw new Error(r?.error || "Resume not confirmed by Sylph");
      syncFrameA();
      return "Running A (frame " + (r.frame ?? "—") + ")";
    });
    button(playBar, "Pause A", async () => {
      const r = await ctx.post("/embed/sylph-a/api/play/control", { running: false, p1_mask: 0 });
      if (!r?.ok || r.running) throw new Error(r?.error || "Pause not confirmed by Sylph");
      syncFrameA();
      return "Paused A (frame " + (r.frame ?? "—") + ")";
    });
    button(playBar, "Step 1f", async () => {
      const r = await ctx.post("/api/sylph/tool", { tool: "sylph_step", args: { frames: 1 } });
      syncFrameA();
      return "Stepped 1 frame on A (frame " + (r?.result?.frame ?? "—") + ")";
    });
  }

  if (s.pack_reload_enabled) {
    const target = b ? "b" : "a";
    button(playBar, "Pack & reload " + target.toUpperCase(), async () => {
      if (!confirm("Replace the running ROM on " + target.toUpperCase() + " with the workspace build?")) {
        return "Cancelled";
      }
      const r = await ctx.post("/api/pack-and-reload", { target, expand_4m: false });
      if (!r.reloaded || r.reload_error) {
        throw new Error(r.reload_error || "Reload not confirmed");
      }
      return "Reload acknowledged by " + target.toUpperCase();
    });
  } else {
    add(controls, "p", "Workspace hot reload is not advertised by this provider.");
  }

  if (!a || !s.safe_sylph_tools?.includes("sylph_state")) {
    add(controls, "p", "Checkpoints and replay tests require primary Sylph state access.");
    return cleanup;
  }

  const stateOp = async (op, slot, extra = {}) => {
    const args = slot != null ? { op, slot, ...extra } : { op, ...extra };
    const r = await ctx.post("/api/sylph/tool", { tool: "sylph_state", args });
    if (!r.ok || !r.result) throw new Error(r.error || "State operation failed");
    return r.result;
  };

  const field = (parent, label, tag = "input") => add(add(parent, "label", label), tag);

  add(controls, "h3", "A · Named Checkpoints");
  const bar = add(controls, "div");
  const name = field(bar, "New slot");
  const slots = field(bar, "Saved slot", "select");
  const mismatchLabel = add(bar, "label", "Allow ROM mismatch (expanded ROM, SRAM-compatible)");
  const allowMismatch = add(mismatchLabel, "input");
  allowMismatch.type = "checkbox";
  allowMismatch.checked = false;

  async function refresh(selected = slots.value) {
    const r = await stateOp("list");
    if (!Array.isArray(r.slots)) throw new Error("Slot listing unavailable");
    slots.replaceChildren();
    for (const x of r.slots) {
      slots.add(new Option(x.slot + " · frame " + x.frame, x.slot));
    }
    if (r.slots.some((x) => x.slot === selected)) slots.value = selected;
    return r.slots.length + " checkpoints";
  }

  button(bar, "Refresh", () => refresh());
  button(bar, "Save", async () => {
    const slot = name.value.trim();
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(slot)) {
      throw new Error("Use 1–64 letters, digits, _ or -");
    }
    await refresh();
    if ([...slots.options].some((o) => o.value === slot)) {
      throw new Error("Choose a new slot name");
    }
    if (closed) return;
    if ((await stateOp("save", slot)).saved_slot !== slot) {
      throw new Error("Save not confirmed");
    }
    await refresh(slot);
    name.value = "";
    return "Saved " + slot;
  });
  button(bar, "Restore", async () => {
    const slot = slots.value;
    if (!slot) throw new Error("Select a checkpoint");
    if (!confirm("Replace current A state with " + slot + "?")) return "Cancelled";
    const extra = allowMismatch.checked ? { allow_rom_mismatch: true } : {};
    if ((await stateOp("load", slot, extra)).loaded_slot !== slot) {
      throw new Error("Restore not confirmed");
    }
    syncFrameA();
    return "Restored " + slot + " (paused — click Resume A to continue playing)";
  });

  if (s.safe_sylph_tools.includes("sylph_sim")) {
    const key = JSON.stringify([s.plugin_id, s.project_dir, s.sylph_url]);
    if (!suites.has(key)) suites.set(key, { cases: [], history: [] });
    const { cases, history } = suites.get(key);

    add(controls, "h3", "Isolated Replay Tests · A (never commits)");
    add(
      controls,
      "p",
      "Capture from a named checkpoint before editing. Runs compare start hash → frames → end hash on isolated branches (commit=none)."
    );
    const row = add(controls, "div");
    const title = field(row, "Test name");
    const input = field(row, "Timeline");
    input.placeholder = "A*4, -*30";
    const list = add(controls, "section");
    add(controls, "h3", "Recent results");
    const log = add(controls, "ol");

    const simulate = (t) =>
      runIsolatedReplay((url, body) => ctx.post(url, body), t.slot, t.timeline, allowMismatch.checked);

    async function run(group) {
      let passed = 0;
      for (const t of group) {
        if (closed) break;
        let actual;
        let status;
        try {
          actual = await simulate(t);
          status = actual === t.expected ? "PASS" : "FAIL";
        } catch (e) {
          actual = e.message;
          status = "ERROR";
        }
        if (status === "PASS") passed++;
        history.unshift({
          status,
          text:
            new Date().toLocaleTimeString() +
            " · " +
            t.title +
            " · " +
            t.slot +
            " · " +
            t.timeline +
            "\nExpected: " +
            t.expected +
            "\nActual: " +
            actual,
        });
        history.splice(50);
        draw();
      }
      return passed + " / " + group.length + " passed";
    }

    function draw() {
      list.replaceChildren();
      log.replaceChildren();
      for (const t of cases) {
        const item = add(list, "article");
        add(item, "strong", t.title + " · " + t.slot + " · " + t.timeline);
        add(item, "code", t.expected);
        button(item, "Run", () => run([t]));
        button(item, "Remove", () => {
          cases.splice(cases.indexOf(t), 1);
          draw();
        });
      }
      for (const h of history) {
        const li = add(log, "li", h.status + " · " + h.text);
        li.dataset.status = h.status;
      }
    }

    button(row, "Capture baseline", async () => {
      const t = { title: title.value.trim(), timeline: input.value.trim(), slot: slots.value };
      if (!t.slot || !t.title || !t.timeline) {
        throw new Error("Choose a slot and enter a test name and timeline");
      }
      if (cases.some((x) => x.title === t.title)) throw new Error("Choose a unique test name");
      t.expected = await simulate(t);
      if (!closed) {
        cases.push(t);
        draw();
      }
      return "Baseline captured; run to verify";
    });
    button(row, "Run all", () => (cases.length ? run([...cases]) : "Capture a baseline first"));
    draw();
  } else {
    add(controls, "p", "Replay simulation is unavailable.");
  }

  controls.disabled = true;
  try {
    await refresh();
  } catch (e) {
    message.textContent = e.message;
  } finally {
    controls.disabled = false;
  }
  return cleanup;
}
