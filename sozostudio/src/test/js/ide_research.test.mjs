import assert from "node:assert/strict";
import test from "node:test";
import {
  coverageItem, inspectField, parseAddress, researchEntry, researchIndex,
} from "../../main/resources/sozo/sozostudio/web/ide/research.js";

const draft = {
  id: "symbol:1", symbol: "Counter", type: "u8", space: "wram", address: "1f",
  length: "1", confidence: "0", notes: "", nativeStatus: "candidate",
  evidence: ["", "first line\nsecond line"], steps: ["reset", "step"],
  regressions: ['{"input":"00"}'], relationships: [{ kind: "reads", target: "other" }],
};

test("address navigation uses hex in all spaces, including banked PCs and WRAM offsets", () => {
  assert.equal(parseAddress("$7E:0010", "cpu"), 0x7e0010);
  assert.equal(parseAddress("0x10", "wram"), 16);
  assert.equal(parseAddress(" 10 ", "rom"), 16);
  assert.equal(parseAddress("00:0000", "cpu"), 0);
  for (const text of ["", "-1", "0x", "FF:0", "ab cd", "7e:0000", "20000", "1g"]) {
    assert.throws(() => parseAddress(text, "wram"), /hex address/);
  }
  assert.throws(() => parseAddress("1000000", "cpu"));
});

test("coverage jumps use file offsets instead of interpreting the bank as a CPU address", () => {
  const bank = coverageItem({ bank: 1, start_offset: "0x008000", active_bytes: 17, mapped_active_bytes: 13 });
  assert.equal(bank.address, 0x8000);
  assert.match(bank.label, /Bank \$01 · 13\/17/);
  const region = coverageItem({ start_offset: "0x00001A", kind: "CODE", name: "entry", status: "known" });
  assert.equal(region.address, 26);
  assert.match(region.label, /CODE · entry · known/);
});

test("saved records supersede immutable seeds; deleting restores defaults; opaque IDs survive", () => {
  const seed = Object.freeze({ id: "a", symbol: "A" });
  const resources = [{ id: "asset", research: [seed] }, { id: "other" }];
  const saved = { ...seed, symbol: "Edited" };
  const index = researchIndex(resources, [saved, { id: "__proto__", symbol: "B" }]);
  assert.equal(index.size, 2);
  assert.equal(index.get("a"), saved);
  assert.equal(index.get("__proto__").symbol, "B");
  assert.deepEqual(researchIndex(resources, []).get("a"), { ...seed, resource: "asset" });
});

test("preserves evidence boundaries, regression syntax, zero confidence and unknown locations", () => {
  const result = researchEntry(draft);
  assert.equal(result.address, 31);
  assert.equal(result.confidence, 0);
  assert.equal(result.length, 1);
  assert.deepEqual(result.evidence, [draft.evidence[1]]);
  assert.deepEqual(result.steps, draft.steps);
  assert.deepEqual(result.regressions, draft.regressions);
  assert.equal(draft.address, "1f");
  const unknown = researchEntry({ ...draft, address: "", confidence: "", length: "32" });
  assert.equal(unknown.length, 32);
  for (const key of ["address", "confidence", "notes"]) assert.ok(!(key in unknown));
});

test("rejects incomplete references, overflows, non-integer confidence and duplicate path syntax", () => {
  for (const change of [
    { relationships: [{ kind: "field", target: " " }] }, { length: "0" }, { length: "1.25" },
    { address: "1ffff", length: "2" }, { confidence: "101" }, { confidence: "1.5" },
    { symbol: "" }, { type: " " }, { id: "a/b" }, { id: "a b" },
  ]) assert.throws(() => researchEntry({ ...draft, ...change }));
});

test("structure inspection uses little-endian offsets and never borrows unavailable bytes", () => {
  const entry = { space: "rom", address: 12, length: 6 };
  const bytes = ["AA", "BB", "01", "80", "FF", "FF"];
  const field = (kind, cursor = entry) => inspectField(entry, kind, cursor, bytes);
  assert.equal(field("field +$02 u16").value, 32769);
  assert.equal(field("field +$02 i16").value, -32767);
  assert.equal(field("field +$02 u32").value, 0xffff8001);
  assert.deepEqual(field("field +$02 i32", { space: "wram", address: 12 }), { space: "rom", address: 14 });
  assert.equal(field("field +$02 i32", { space: "rom", address: 15 }).value, undefined);
  assert.equal(field("reads"), null);
  assert.throws(() => field("field +$04 u24"), /length/);
});
