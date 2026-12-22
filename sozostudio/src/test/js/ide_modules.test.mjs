import assert from "node:assert/strict";
import {
  highlightLua,
  diagnoseLua,
  extractLuaSymbols,
  computeCompletions,
  computeLineDiff,
} from "../../main/resources/sozo/sozostudio/web/ide/editor.js";
import { runIsolatedReplay } from "../../main/resources/sozo/sozostudio/web/ide/play.js";
import { mountAssist } from "../../main/resources/sozo/sozostudio/web/ide/assist.js";

let passed = 0;
async function test(name, fn) {
  await fn();
  console.log("PASS:", name);
  passed++;
}

await test("editor.highlightLua highlights keywords, strings, numbers, comments and escapes HTML", () => {
  const html = highlightLua('local x = 0x1A -- <script>\nreturn "hi"\n');
  assert.match(html, /ed-tok-kw">local<\/span>/);
  assert.match(html, /ed-tok-num">0x1A<\/span>/);
  assert.match(html, /ed-tok-com">-- &lt;script&gt;<\/span>/);
  assert.match(html, /ed-tok-str">"hi"<\/span>/);
});

await test("editor.diagnoseLua reports 0 issues on valid Lua 5.3", () => {
  const src = `
local function greet(name)
  if name ~= nil then
    repeat
      print("hello " .. name)
    until true
  end
end
`;
  assert.deepEqual(diagnoseLua(src), []);
});

await test("editor.diagnoseLua catches unclosed string, bracket, and missing end", () => {
  const d1 = diagnoseLua('local s = "oops\n');
  assert.equal(d1.length, 1);
  assert.equal(d1[0].line, 1);

  const d2 = diagnoseLua("function foo(\n  return 1\n");
  assert.ok(d2.some((x) => x.message.includes("Unclosed '('")));
  assert.ok(d2.some((x) => x.message.includes("Unclosed 'function'")));

  const d3 = diagnoseLua("until true\n");
  assert.ok(d3.some((x) => x.message.includes("Unexpected 'until'")));
});

await test("editor.extractLuaSymbols extracts functions and labels with 1-based lines", () => {
  const syms = extractLuaSymbols("function init()\n::loop::\nlocal function helper()\nend\nend\n");
  assert.deepEqual(syms, [
    { name: "init", kind: "fn", line: 1 },
    { name: "loop", kind: "label", line: 2 },
    { name: "helper", kind: "fn", line: 3 },
  ]);
});

await test("editor.computeCompletions combines keywords, buffer identifiers, and refs", () => {
  const list = computeCompletions("local my_custom_var = 1", "my_", [{ label: "my_ref_target" }]);
  assert.ok(list.includes("my_custom_var"));
  assert.ok(list.includes("my_ref_target"));
});

await test("editor.computeLineDiff detects changed lines accurately", () => {
  const rows = computeLineDiff("line1\norig2\nline3", "line1\nedit2\nline3");
  assert.equal(rows.length, 3);
  assert.equal(rows[0].changed, false);
  assert.equal(rows[1].changed, true);
  assert.equal(rows[1].left, "orig2");
  assert.equal(rows[1].right, "edit2");
});

await test("play.runIsolatedReplay enforces commit=none and optional allow_rom_mismatch", async () => {
  const calls = [];
  const mockPost = async (url, body) => {
    calls.push({ url, body });
    return {
      ok: true,
      result: {
        engine: "v2",
        base: "slot:start",
        base_hash: "aaaa",
        committed_index: null,
        candidates: [{ accepted: true, cancelled: false, frames_run: 30, state_hash: "bbbb" }],
      },
    };
  };
  const out1 = await runIsolatedReplay(mockPost, "start", "A*4, -*26", false);
  assert.equal(out1, "aaaa → 30 → bbbb");
  assert.equal(calls[0].body.args.commit, "none");
  assert.equal("allow_rom_mismatch" in calls[0].body.args, false);

  const out2 = await runIsolatedReplay(mockPost, "start", "A*4", true);
  assert.equal(out2, "aaaa → 30 → bbbb");
  assert.equal(calls[1].body.args.allow_rom_mismatch, true);
});

await test("play.runIsolatedReplay rejects committed or cancelled runs", async () => {
  const badCommit = async () => ({
    ok: true,
    result: {
      engine: "v2",
      base: "slot:s1",
      base_hash: "aaaa",
      committed_index: 0,
      candidates: [{ accepted: true, cancelled: false, frames_run: 5, state_hash: "bbbb" }],
    },
  });
  await assert.rejects(() => runIsolatedReplay(badCommit, "s1", "A*5"));

  const cancelled = async () => ({
    ok: true,
    result: {
      engine: "v2",
      base: "slot:s1",
      base_hash: "aaaa",
      committed_index: null,
      candidates: [{ accepted: true, cancelled: true, frames_run: 5, state_hash: "bbbb" }],
    },
  });
  await assert.rejects(() => runIsolatedReplay(cancelled, "s1", "A*5"));
});

await test("assist.mountAssist rejects invalid/non-editable grids cleanly", () => {
  const fakeContainer = { textContent: "" };
  mountAssist(fakeContainer, { resource: { id: "m1" }, detail: { id: "m1", editable: false } });
  assert.match(fakeContainer.textContent, /editable grid and revision are required/i);
});

console.log(`\nALL ${passed} IDE JS MODULE TESTS PASSED!`);
