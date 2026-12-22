package sozo.kintsugi.pack.link;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.junit.Test;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.GroupLayout;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.profile.ExpansionTier;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.MemoryPool;
import sozo.kintsugi.profile.RegionDef;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;

/** Unit and ROM-gated tests for {@link RomLinker}, {@link RelocationPatcher}, and {@link BranchRelaxer}. */
public final class RomLinkerTest {

  @Test
  public void identityPreservesVerbatimNonFfPaddingAndChecksum() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] rom = new byte[0x20000];
    // Non-0xFF non-0x00 garbage inside reclaimable padding (like reclaimable pad regions)
    for (int i = 0; i < rom.length; i++) {
      rom[i] = (byte) ((i * 37 + 13) & 0xFF);
    }
    // Deliberately bogus checksum: identity link must NOT mutate it!
    rom[0x00FFDC] = 0x12;
    rom[0x00FFDD] = 0x34;
    rom[0x00FFDE] = 0x56;
    rom[0x00FFDF] = 0x78;
    String baseSha = Hashes.sha256Hex(rom);

    LinkAtom a0 = pinnedAtom("code.0", rom, 0x000000, 0x010000);
    LinkAtom pad = padAtom("pad.1", rom, 0x010000, 0x008000);
    LinkAtom a2 = pinnedAtom("data.2", rom, 0x018000, 0x008000);

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                Arrays.asList(a0, pad, a2),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.singletonList(new Symbol("sym.entry", "code.0", 0x8000, true)),
                LinkOptions.defaults()));
    assertTrue(res.allClean());
    assertTrue(res.identityMatch());
    assertFalse(res.expanded());
    assertFalse(res.checksumValid());
    assertArrayEquals(rom, res.romBytes());
    assertEquals(3, res.placedAtoms().size());
    assertTrue(res.symText().contains("80:8000 sym.entry\n"));

    // Repeat call produces identical .sym and .map
    LinkResult res2 =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                Arrays.asList(a2, a0, pad),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.singletonList(new Symbol("sym.entry", "code.0", 0x8000, true)),
                LinkOptions.defaults()));
    assertEquals(res.symText(), res2.symText());
    assertEquals(res.mapText(), res2.mapText());
  }

  @Test
  public void allTwelveRelocKindsIncludingVptrUpgradeOn4M() {
    GameProfile profile = syntheticHiRomProfile(0x200000);
    byte[] base = new byte[0x200000];
    // Site atom at 0x008000 ($80:8000) holding 64 bytes of relocation slots.
    List<Relocation> rels = new ArrayList<>();
    // 0: ABS16 -> sym_hi ($80:9000)
    rels.add(new Relocation("site", 0, RelocKind.ABS16, "sym_hi", 0, BusView.FAST_HI, 0x80, null, null));
    // 2: ABS16_OFFSET (PEA L-1) -> sym_hi - 1 ($8FFF)
    rels.add(new Relocation("site", 2, RelocKind.ABS16_OFFSET, "sym_hi", -1, BusView.FAST_HI, 0x80, null, null));
    // 4: LONG24 -> sym_lo ($C1:1234)
    rels.add(new Relocation("site", 4, RelocKind.LONG24, "sym_lo", 0, BusView.HIROM_FULL, 0xC1, null, null));
    // 7: LONG24_OFFSET (base - 3 at $81:8000 -> $81:7FFD)
    rels.add(new Relocation("site", 7, RelocKind.LONG24_OFFSET, "sym_song", -3, BusView.FAST_HI, 0x81, null, null));
    // 10: REL8 forward to sym_rel8 (+0x20 from site+10 -> delta = 0x20 - 11 = 0x15)
    rels.add(new Relocation("site", 10, RelocKind.REL8, "sym_rel8", 0, BusView.FAST_HI, null, null, null));
    // 11: REL16 forward to sym_hi ($9000 - ($800B + 2) = $0FF3)
    rels.add(new Relocation("site", 11, RelocKind.REL16, "sym_hi", 0, BusView.FAST_HI, null, null, null));
    // 13..15: split BYTE_LO / BYTE_HI / BANK8 for sym_lo ($C1:1234)
    rels.add(new Relocation("site", 13, RelocKind.BYTE_LO, "sym_lo", 0, BusView.HIROM_FULL, null, null, null));
    rels.add(new Relocation("site", 14, RelocKind.BYTE_HI, "sym_lo", 0, BusView.HIROM_FULL, null, null, null));
    rels.add(new Relocation("site", 15, RelocKind.BANK8, "sym_lo", 0, BusView.HIROM_FULL, null, null, null));
    // 16: BANK16_ZEXT -> 0x00C1
    rels.add(new Relocation("site", 16, RelocKind.BANK16_ZEXT, "sym_lo", 0, BusView.HIROM_FULL, null, null, null));
    // 18: VIRTUAL_PTR24 direct -> sym_lo ($C1:1234)
    rels.add(new Relocation("site", 18, RelocKind.VIRTUAL_PTR24, "sym_lo", 0, BusView.HIROM_FULL, null, null, Relocation.VARIANT_VPTR_DIRECT));
    // 21: VIRTUAL_PTR24 virtual in <2M -> sym_lo (bank 0x01 :LO -> vbank 0x21, addr 0x1234)
    rels.add(new Relocation("site", 21, RelocKind.VIRTUAL_PTR24, "sym_lo", 0, BusView.HIROM_FULL, null, null, Relocation.VARIANT_VPTR_VIRTUAL));
    // 24: VIRTUAL_PTR24 virtual upgraded to direct for >=2M -> sym_exp (0x200000 -> $E0:0000)
    rels.add(new Relocation("site", 24, RelocKind.VIRTUAL_PTR24, "sym_exp", 0, BusView.HIROM_FULL, null, null, Relocation.VARIANT_VPTR_VIRTUAL));
    // 27: PTR16_SENTINEL null -> 0xFFFF
    rels.add(new Relocation("site", 27, RelocKind.PTR16_SENTINEL, null, 0, BusView.FAST_HI, null, 0xFFFF, null));
    // 29: PTR16_SENTINEL present -> sym_hi ($9000)
    rels.add(new Relocation("site", 29, RelocKind.PTR16_SENTINEL, "sym_hi", 0, BusView.FAST_HI, 0x80, 0xFFFF, null));

    LinkAtom site = pinnedAtom("site", base, 0x008000, 0x001000, rels);
    LinkAtom rest0 = pinnedAtom("rest0", base, 0x000000, 0x008000);
    LinkAtom rest1 = pinnedAtom("rest1", base, 0x009000, 0x200000 - 0x009000);
    // New atom forced into bank_e0_lo (0x200000)
    LinkAtom expAtom =
        newAtom("exp", new byte[] {0x77, (byte) 0x88}, Collections.singletonList("bank_e0_lo"));

    List<Symbol> syms =
        Arrays.asList(
            new Symbol("sym_hi", "rest1", 0x0000, true), // 0x009000 -> $80:9000
            new Symbol("sym_lo", "rest1", 0x011234 - 0x009000, true), // 0x011234 -> $C1:1234
            new Symbol("sym_song", "rest1", 0x018000 - 0x009000, true), // 0x018000 -> $81:8000
            new Symbol("sym_rel8", "site", 0x20, true), // 0x008020
            Symbol.ofAtom("sym_exp", "exp"));

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                Hashes.sha256Hex(base),
                Arrays.asList(rest0, site, rest1, expAtom),
                Collections.emptyList(),
                Collections.emptyList(),
                syms,
                LinkOptions.builder().expandTierId("4M").build()));
    byte[] out = res.romBytes();
    assertTrue(res.expanded());
    assertEquals(0x400000, out.length);
    assertEquals(0x31, out[0x00FFD5] & 0xFF);
    assertEquals(0x0C, out[0x00FFD7] & 0xFF);
    assertTrue(res.checksumValid());
    assertEquals(0x200000, res.findPlaced("exp").firstOffset());

    assertEquals(0x9000, u16(out, 0x008000));
    assertEquals(0x8FFF, u16(out, 0x008002));
    assertEquals(0xC11234, u24(out, 0x008004));
    assertEquals(0x817FFD, u24(out, 0x008007));
    assertEquals(0x15, out[0x00800A] & 0xFF);
    assertEquals(0x0FF3, u16(out, 0x00800B));
    assertEquals(0x34, out[0x00800D] & 0xFF);
    assertEquals(0x12, out[0x00800E] & 0xFF);
    assertEquals(0xC1, out[0x00800F] & 0xFF);
    assertEquals(0x00C1, u16(out, 0x008010));
    assertEquals(0xC11234, u24(out, 0x008012));
    assertEquals(0x211234, u24(out, 0x008015));
    assertEquals(0xE00000, u24(out, 0x008018)); // auto-upgraded from vptr_virtual
    assertEquals(0xFFFF, u16(out, 0x00801B));
    assertEquals(0x9000, u16(out, 0x00801D));
    assertTrue(res.warnings().stream().anyMatch(w -> w.contains("Auto-upgraded VIRTUAL_PTR24")));
  }

  @Test
  public void expectedBankMismatchAndExHiRomDeferredAndOverflowDiagnostic() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] base = new byte[0x20000];

    // ExHiROM 6M deferred
    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    Collections.singletonList(pinnedAtom("all", base, 0, 0x20000)),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    LinkOptions.builder().expandTierId("6M").build())),
        "deferred");

    // Expected bank mismatch
    Relocation badBank =
        new Relocation("all", 0, RelocKind.ABS16, "s", 0, BusView.HIROM_FULL, 0xC9, null, null);
    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    Collections.singletonList(
                        pinnedAtom("all", base, 0, 0x20000, Collections.singletonList(badBank))),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.singletonList(new Symbol("s", "all", 0x100, true)),
                    LinkOptions.defaults())),
        "expected bank");

    // Overflow never silently expands and reports largest_free
    LinkAtom bigNew =
        newAtom("big", new byte[0x9000], Collections.singletonList("ANY_HIROM_LO"));
    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    Arrays.asList(
                        pinnedAtom("used", base, 0, 0x1E000),
                        padAtom("pad", base, 0x1E000, 0x2000),
                        bigNew),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    LinkOptions.defaults())),
        "never expands silently");
  }

  @Test
  public void shrunkTailReuseAdjacentInPlaceGrowthBestFitFfdAndRatsTags() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] base = new byte[0x20000];
    // Layout:
    // 0x0000..0x0100: shrinker (relocatable, shrinks from 0x100 -> 0x40, freeing 0x0040..0x0100 = 0xC0)
    // 0x0100..0x0180: grower_inplace (relocatable, grows 0x80 -> 0xA0 into adjacent pad 0x0180..0x0200)
    // 0x0180..0x0200: pad_small (0x80 B)
    // 0x0200..0x0400: pinned_wall
    // 0x0400..0x0800: pad_big (0x400 B)
    // 0x0800..0x20000: rest
    LinkAtom shrinker =
        relocAtom("shrinker", 0x0000, 0x0100, new byte[0x40], false, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    LinkAtom grower =
        relocAtom("grower", 0x0100, 0x0080, new byte[0xA0], false, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    LinkAtom padSmall = padAtom("pad_small", base, 0x0180, 0x0080);
    LinkAtom wall = pinnedAtom("wall", base, 0x0200, 0x0200);
    LinkAtom padBig = padAtom("pad_big", base, 0x0400, 0x0400);
    LinkAtom rest = pinnedAtom("rest", base, 0x0800, 0x20000 - 0x0800);
    // New atom of 0x80 B should pick shrunk tail (0xC0 B) via best-fit rather than pad_big (0x400 B)!
    LinkAtom newcomer =
        newAtom("newcomer", filled(0x80, 0x5A), Collections.singletonList("ANY_HIROM_LO"));

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                null,
                Arrays.asList(shrinker, grower, padSmall, wall, padBig, rest, newcomer),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.builder().emitRatsTags(true).build()));
    assertEquals(0x0000, res.findPlaced("shrinker").firstOffset());
    assertEquals(0x0100, res.findPlaced("grower").firstOffset());
    assertEquals(0x00A0, res.findPlaced("grower").length());
    assertFalse(res.findPlaced("grower").moved());
    assertFalse(res.findPlaced("grower").hasRatsTag());

    PlacedAtom pn = res.findPlaced("newcomer");
    // Placed in shrunk tail 0x0040..0x0100 with 8-byte RATS tag at 0x0040, payload at 0x0048
    assertEquals(0x0048, pn.firstOffset());
    assertTrue(pn.hasRatsTag());
    byte[] out = res.romBytes();
    assertEquals('S', out[0x0040]);
    assertEquals('T', out[0x0041]);
    assertEquals('A', out[0x0042]);
    assertEquals('R', out[0x0043]);
    assertEquals(0x007F, u16(out, 0x0044));
    assertEquals(0x007F ^ 0xFFFF, u16(out, 0x0046));
    assertEquals(0x5A, out[0x0048] & 0xFF);
  }

  @Test
  public void sharedBytesCleanDetachAndNoDetachError() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] base = new byte[0x20000];
    base[0x000F] = 0x00; // shared byte (mirrors a shared byte across two atoms)
    SharedBytes sbDetach =
        new SharedBytes(
            0x000F,
            1,
            Arrays.asList(new SharedBytes.Owner("a", 0x0F), new SharedBytes.Owner("b", 0)),
            true);
    LinkAtom rest = pinnedAtom("rest", base, 0x0020, 0x1FE0);
    LinkAtom pad = padAtom("pad", base, 0x2000, 0x1000);
    LinkAtom tail = pinnedAtom("tail", base, 0x3000, 0x20000 - 0x3000);

    // 1. Clean: stays shared at 0x000F
    LinkAtom aClean = pinnedAtom("a", base, 0x0000, 0x0010);
    LinkAtom bClean =
        relocAtom("b", 0x000F, 0x0011, new byte[0x0011], true, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    LinkResult cleanRes =
        RomLinker.link(
            new LinkInput(
                profile,
                Hashes.sha256Hex(base),
                Arrays.asList(aClean, bClean, rest, pad, tail),
                Collections.emptyList(),
                Collections.singletonList(sbDetach),
                Collections.emptyList(),
                LinkOptions.defaults()));
    assertTrue(cleanRes.allClean());
    assertTrue(cleanRes.identityMatch());
    assertEquals(0x000F, cleanRes.findPlaced("b").firstOffset());

    // 2. Dirty b changes shared byte 0 -> 0x42: a keeps 0x00 at 0x000F, b detaches into pad
    byte[] bDirtyBytes = new byte[0x0011];
    bDirtyBytes[0] = 0x42;
    LinkAtom bDirty =
        relocAtom("b", 0x000F, 0x0011, bDirtyBytes, false, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    LinkResult detachRes =
        RomLinker.link(
            new LinkInput(
                profile,
                null,
                Arrays.asList(aClean, bDirty, rest, pad, tail),
                Collections.emptyList(),
                Collections.singletonList(sbDetach),
                Collections.emptyList(),
                LinkOptions.defaults()));
    assertEquals(0x00, detachRes.romBytes()[0x000F] & 0xFF);
    assertEquals(0x2000, detachRes.findPlaced("b").firstOffset());
    assertTrue(detachRes.findPlaced("b").moved());
    assertEquals(0x42, detachRes.romBytes()[0x2000] & 0xFF);

    // 3. detachOnEdit = false and bytes diverge -> LinkException
    SharedBytes sbStrict =
        new SharedBytes(
            0x000F,
            1,
            Arrays.asList(new SharedBytes.Owner("a", 0x0F), new SharedBytes.Owner("b", 0)),
            false);
    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    Arrays.asList(aClean, bDirty, rest, pad, tail),
                    Collections.emptyList(),
                    Collections.singletonList(sbStrict),
                    Collections.emptyList(),
                    LinkOptions.defaults())),
        "detach_on_edit=false");
  }

  @Test
  public void contiguousLoChainViaGroupAlignmentAndExcludedHalfbankOffsets() {
    GameProfile profile = syntheticHiRomProfile(0x30000);
    byte[] base = new byte[0x30000];
    // Original chain at bank 0 :LO (0x000000..0x000100), blocked at 0x000100 by pinned atom.
    // Banks 1 and 2 :LO are free (0x010000..0x018000, 0x020000..0x028000).
    Atom m0Atom =
        Atom.builder("brr.0", "AUDIO_SPC")
            .singleSpan(Span.of(0x000000, 0x0080, BusView.HIROM_FULL))
            .origRawSha256(Hashes.sha256Hex(new byte[0x80]))
            .origDecodedSha256(Hashes.sha256Hex(new byte[0x80]))
            .pinned(false)
            .relocatable(Relocatability.VIA_GROUP)
            .crossing(CrossingPolicy.WRAP_LO_HALF)
            .excludeHalfbankOffsets(Arrays.asList(0x7FFE, 0x7FFF))
            .build();
    Atom m1Atom =
        Atom.builder("brr.1", "AUDIO_SPC")
            .singleSpan(Span.of(0x000080, 0x0080, BusView.HIROM_FULL))
            .origRawSha256(Hashes.sha256Hex(new byte[0x80]))
            .origDecodedSha256(Hashes.sha256Hex(new byte[0x80]))
            .pinned(false)
            .relocatable(Relocatability.VIA_GROUP)
            .crossing(CrossingPolicy.WRAP_LO_HALF)
            .excludeHalfbankOffsets(Arrays.asList(0x7FFE, 0x7FFF))
            .build();

    Group chain =
        new Group(
            "grp.brr",
            GroupLayout.CONTIGUOUS_LO_CHAIN,
            Arrays.asList("brr.0", "brr.1"),
            true,
            Collections.singletonList("CONTIG_LO_CHAIN"),
            65536);

    // 1. Standalone VIA_GROUP atom cannot relocate if grown without a group
    LinkAtom soloGrow = new LinkAtom(m0Atom, new byte[0x100], false, false, Collections.emptyList());
    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    Arrays.asList(soloGrow, pinnedAtom("blk", base, 0x0080, 0x30000 - 0x0080)),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    LinkOptions.defaults())),
        "via_group");

    // 2. Grow m0 to 0x7FFE so m1 would land on excluded half-bank offset 0x7FFE -> fails!
    LinkAtom m0Bad = new LinkAtom(m0Atom, new byte[0x7FFE], false, false, Collections.emptyList());
    LinkAtom m1Ok = new LinkAtom(m1Atom, new byte[0x0020], false, false, Collections.emptyList());
    List<LinkAtom> bg =
        Arrays.asList(
            pinnedAtom("b0_wall", base, 0x000100, 0x010000 - 0x000100),
            padAtom("b1_lo", base, 0x010000, 0x008000),
            pinnedAtom("b1_hi", base, 0x018000, 0x008000),
            padAtom("b2_lo", base, 0x020000, 0x008000),
            pinnedAtom("b2_hi", base, 0x028000, 0x008000));
    List<LinkAtom> badInput = new ArrayList<>(bg);
    badInput.add(m0Bad);
    badInput.add(m1Ok);
    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    badInput,
                    Collections.singletonList(chain),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    LinkOptions.defaults())),
        "excluded half-bank offset");

    // 3. Grow m0 to 0x7FFD (m1 starts at 0x7FFD and splits across bank 1 :LO -> bank 2 :LO!)
    LinkAtom m0Good = new LinkAtom(m0Atom, filled(0x7FFD, 0x11), false, false, Collections.emptyList());
    LinkAtom m1Split = new LinkAtom(m1Atom, filled(0x0020, 0x22), false, false, Collections.emptyList());
    List<LinkAtom> goodInput = new ArrayList<>(bg);
    goodInput.add(m0Good);
    goodInput.add(m1Split);
    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                null,
                goodInput,
                Collections.singletonList(chain),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.defaults()));
    PlacedAtom p0 = res.findPlaced("brr.0");
    PlacedAtom p1 = res.findPlaced("brr.1");
    assertEquals(0x010000, p0.firstOffset());
    assertEquals(2, p1.spans().size());
    assertEquals(0x017FFD, p1.spans().get(0).offset());
    assertEquals(3, p1.spans().get(0).length());
    assertEquals(0x020000, p1.spans().get(1).offset());
    assertEquals(0x001D, p1.spans().get(1).length());
    assertEquals(0x22, res.romBytes()[0x017FFF] & 0xFF);
    assertEquals(0x22, res.romBytes()[0x020000] & 0xFF);
  }

  @Test
  public void adjacentAndSameBankGroups() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] base = new byte[0x20000];

    // Adjacent pair at 0x0000..0x0020 blocked by wall; moves together to 0x010000
    LinkAtom a0 = relocAtom("adj0", 0x0000, 0x10, filled(0x18, 0xAA), false, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    LinkAtom a1 = relocAtom("adj1", 0x0010, 0x10, filled(0x10, 0xBB), false, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    Group adj =
        new Group("g.adj", GroupLayout.ADJACENT, Arrays.asList("adj0", "adj1"), true, Collections.singletonList("ANY_HIROM_LO"), 1);

    // Same-bank pair: sb0 clean at 0x000100, sb1 grows to 0x400 (doesn't fit in bank 0) -> both move to bank 1!
    LinkAtom sb0 = relocAtom("sb0", 0x0100, 0x20, filled(0x20, 0xCC), true, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    LinkAtom sb1 = relocAtom("sb1", 0x0120, 0x20, filled(0x400, 0xDD), false, Collections.singletonList("ANY_HIROM_LO"), 1, CrossingPolicy.NO_HALF_BANK, false);
    Group sb =
        new Group("g.sb", GroupLayout.SAME_BANK, Arrays.asList("sb0", "sb1"), true, Collections.singletonList("ANY_HIROM_LO"), 1);

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                null,
                Arrays.asList(
                    a0,
                    a1,
                    pinnedAtom("w0", base, 0x0020, 0x00E0),
                    sb0,
                    sb1,
                    pinnedAtom("w1", base, 0x0140, 0x010000 - 0x0140),
                    padAtom("b1_lo", base, 0x010000, 0x008000),
                    pinnedAtom("b1_hi", base, 0x018000, 0x008000)),
                Arrays.asList(adj, sb),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.defaults()));
    assertEquals(
        res.findPlaced("adj0").firstOffset() + 0x18, res.findPlaced("adj1").firstOffset());
    assertEquals(1, res.findPlaced("adj0").firstOffset() >>> 16);
    assertEquals(1, res.findPlaced("sb0").firstOffset() >>> 16);
    assertEquals(1, res.findPlaced("sb1").firstOffset() >>> 16);
  }

  @Test
  public void sramReferencedGuardAndOverride() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] base = new byte[0x20000];
    LinkAtom sramAtom =
        relocAtom(
            "ckpt",
            0x0000,
            0x10,
            new byte[0x40],
            false,
            Collections.singletonList("ANY_HIROM_LO"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            true);
    List<LinkAtom> atoms =
        Arrays.asList(
            sramAtom,
            pinnedAtom("wall", base, 0x0010, 0x0FF0),
            padAtom("pad", base, 0x1000, 0x1000),
            pinnedAtom("rest", base, 0x2000, 0x20000 - 0x2000));

    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    atoms,
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    LinkOptions.defaults())),
        "sram_referenced");

    LinkResult allowed =
        RomLinker.link(
            new LinkInput(
                profile,
                null,
                atoms,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.builder().allowBreakSrmCompat(true).build()));
    assertEquals(0x1000, allowed.findPlaced("ckpt").firstOffset());
    assertTrue(allowed.warnings().stream().anyMatch(w -> w.contains(".srm")));
  }

  @Test
  public void branchRelaxationConvertsBneAndBraToBrl() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] base = new byte[0x20000];
    // Code at 0x008000 ($80:8000):
    //   0: D0 00  (BNE far_target) -> becomes F0 03 82 lo hi (+3 B)
    //   2: 80 00  (BRA far_target) -> becomes 82 lo hi (+1 B)
    //   4..203: NOPs (200 B)
    //   204: 60   (RTS) <- far_target (shifted by +4 -> 208)
    byte[] code = new byte[205];
    Arrays.fill(code, (byte) 0xEA);
    code[0] = (byte) 0xD0; // BNE
    code[1] = 0x00;
    code[2] = (byte) 0x80; // BRA
    code[3] = 0x00;
    code[204] = 0x60; // RTS

    List<Relocation> rels =
        Arrays.asList(
            new Relocation("code", 1, RelocKind.REL8, "far_target", 0, BusView.FAST_HI, null, null, null),
            new Relocation("code", 3, RelocKind.REL8, "far_target", 0, BusView.FAST_HI, null, null, null));
    Atom codeAtom =
        Atom.builder("code", "CODE")
            .singleSpan(Span.of(0x008000, 205, BusView.FAST_HI))
            .origRawSha256(Hashes.sha256Hex(code))
            .origDecodedSha256(Hashes.sha256Hex(code))
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .build();
    List<LinkAtom> atoms =
        Arrays.asList(
            pinnedAtom("lo", base, 0x000000, 0x008000),
            new LinkAtom(codeAtom, code, true, false, rels),
            padAtom("slack", base, 0x008000 + 205, 0x0100),
            pinnedAtom("rest", base, 0x008000 + 205 + 0x0100, 0x20000 - (0x008000 + 205 + 0x0100)));
    List<Symbol> syms = Collections.singletonList(new Symbol("far_target", "code", 204, true));

    // Fails without relaxBranches
    expectLinkFailure(
        () ->
            RomLinker.link(
                new LinkInput(
                    profile,
                    null,
                    atoms,
                    Collections.emptyList(),
                    Collections.emptyList(),
                    syms,
                    LinkOptions.defaults())),
        "REL8 overflow");

    // Succeeds with relaxBranches = true
    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                null,
                atoms,
                Collections.emptyList(),
                Collections.emptyList(),
                syms,
                LinkOptions.builder().relaxBranches(true).build()));
    assertEquals(209, res.findPlaced("code").length());
    assertEquals(0x008000 + 208, res.symbols().get("far_target").fileOffset());
    byte[] out = res.romBytes();
    // 0: BEQ +3; BRL (+203 -> from 5+0 to 208: 208 - 5 = 203)
    assertEquals(0xF0, out[0x008000] & 0xFF);
    assertEquals(0x03, out[0x008001] & 0xFF);
    assertEquals(0x82, out[0x008002] & 0xFF);
    assertEquals(203, u16(out, 0x008003));
    // 5: BRL (+200 -> from 5+3=8 to 208: 208 - 8 = 200)
    assertEquals(0x82, out[0x008005] & 0xFF);
    assertEquals(200, u16(out, 0x008006));
    assertEquals(0x60, out[0x008000 + 208] & 0xFF);
  }


  @Test
  public void compactPacksAnchoredSameBankGroupsFirstCoalescesHolesAndPrefersRoomierBank() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] rom = filled(0x20000, 0xFF);
    List<LinkAtom> atoms = new ArrayList<>();
    // Bank 0 lo + header fixed so whole ROM is covered cleanly.
    atoms.add(padAtom("b0_lo", rom, 0x000000, 0x8000));
    atoms.add(padAtom("b1_lo", rom, 0x010000, 0x8000));

    // Bank 0 hi: anchored fixed 1K, reloc A 512B, 512B padding hole, anchored partner 2K,
    // multi-bank SAME_BANK members (4K each), trailing padding, and header at 00FFC0..010000.
    atoms.add(pinnedAtom("g_anc_fixed", rom, 0x008000, 0x400));
    atoms.add(
        relocAtom(
            "s_small",
            0x008400,
            0x200,
            filled(0x200, 0x22),
            true,
            List.of("bank_c0_hi"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            false));
    atoms.add(padAtom("hole_1", rom, 0x008600, 0x200));
    atoms.add(
        relocAtom(
            "g_anc_reloc",
            0x008800,
            0x400,
            filled(0x900, 0x33),
            false,
            List.of("bank_c0_hi"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            false));
    atoms.add(
        relocAtom(
            "g_multi_a",
            0x008C00,
            0x1000,
            filled(0x1000, 0x44),
            true,
            List.of("bank_c0_hi", "bank_c1_hi"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            false));
    atoms.add(
        relocAtom(
            "g_multi_b",
            0x009C00,
            0x1000,
            filled(0x1000, 0x55),
            true,
            List.of("bank_c0_hi", "bank_c1_hi"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            false));
    atoms.add(pinnedAtom("b0_fixed2", rom, 0x00AC00, 0x53C0));
    atoms.add(pinnedAtom("hdr", rom, 0x00FFC0, 0x40));

    // Bank 1 hi: mostly empty (2K fixed + 30K free -> much roomier than Bank 0 hi!).
    atoms.add(pinnedAtom("b1_fixed", rom, 0x018000, 0x800));
    atoms.add(padAtom("b1_tail", rom, 0x018800, 0x7800));

    List<Group> groups =
        Arrays.asList(
            new Group(
                "grp_anchored",
                GroupLayout.SAME_BANK,
                Arrays.asList("g_anc_fixed", "g_anc_reloc"),
                true,
                List.of("bank_c0_hi"),
                1),
            new Group(
                "grp_multi",
                GroupLayout.SAME_BANK,
                Arrays.asList("g_multi_a", "g_multi_b"),
                true,
                List.of("bank_c0_hi", "bank_c1_hi"),
                1));

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                Hashes.sha256Hex(rom),
                atoms,
                groups,
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.builder().compact(true).build()));
    assertTrue(res.checksumValid());
    java.util.Map<String, PlacedAtom> placed = new java.util.HashMap<>();
    for (PlacedAtom pa : res.placedAtoms()) {
      placed.put(pa.atomId(), pa);
    }
    // Anchored partner stayed in bank 0 and coalesced adjacent to 0x008400 (closing hole_1!).
    assertEquals(0, placed.get("g_anc_reloc").spans().get(0).offset() >>> 16);
    assertEquals(0x008400, placed.get("g_anc_reloc").spans().get(0).offset());
    assertEquals(0x008D00, placed.get("s_small").spans().get(0).offset());
    // Multi-bank SAME_BANK group overflowed cleanly to roomier bank 1.
    assertEquals(1, placed.get("g_multi_a").spans().get(0).offset() >>> 16);
    assertEquals(1, placed.get("g_multi_b").spans().get(0).offset() >>> 16);
  }

  @Test
  public void spilloverPriorityProtectsReservedTableBanksWithFallback() {
    int size = 0x20000;
    // Bank 0 hi: priority 2 (table-reserved, tight 0x600 free pocket that would normally win pure best-fit)
    // Bank 1 lo: priority 0 (general pool, larger 0x2000 free pocket)
    List<MemoryPool> pools =
        Arrays.asList(
            new MemoryPool("bank_c0_lo", 0x00000, 0x08000, Collections.singletonList(BusView.HIROM_FULL), false, 0xFF, "fast", "base", 0),
            new MemoryPool("bank_c0_hi", 0x08000, 0x10000, Arrays.asList(BusView.FAST_HI, BusView.HIROM_FULL), false, 0xFF, "fast", "base", 2),
            new MemoryPool("bank_c1_lo", 0x10000, 0x18000, Collections.singletonList(BusView.HIROM_FULL), false, 0xFF, "fast", "base", 0),
            new MemoryPool("bank_c1_hi", 0x18000, 0x20000, Arrays.asList(BusView.FAST_HI, BusView.HIROM_FULL), false, 0xFF, "fast", "base", 1));
    GameProfile profile =
        new GameProfile(
            GameProfile.FORMAT_V0,
            GameProfile.SCHEMA_VERSION_V0,
            "synth-priority",
            "1.0",
            size,
            null,
            MapMode.HIROM,
            true,
            0x00FFC0,
            0xFF,
            pools,
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList());

    byte[] rom = filled(size, 0xFF);
    List<LinkAtom> atoms = new ArrayList<>();
    atoms.add(pinnedAtom("pin_c0_lo", rom, 0x00000, 0x08000));
    // bank_c0_hi (priority 2): 0x600 free at 0x08000..0x08600
    atoms.add(padAtom("pad_c0_hi", rom, 0x08000, 0x0600));
    atoms.add(pinnedAtom("pin_c0_hi", rom, 0x08600, 0x7A00));
    // bank_c1_lo (priority 0): 0x2000 free at 0x10000..0x12000
    atoms.add(padAtom("pad_c1_lo", rom, 0x10000, 0x2000));
    atoms.add(pinnedAtom("pin_c1_lo", rom, 0x12000, 0x6000));
    // bank_c1_hi (priority 1): 0x1000 free at 0x18000..0x19000
    atoms.add(padAtom("pad_c1_hi", rom, 0x18000, 0x1000));
    atoms.add(pinnedAtom("pin_c1_hi", rom, 0x19000, 0x7000));

    // Case 1: general 0x500 layout prefers priority-0 bank_c1_lo over tighter priority-2 bank_c0_hi.
    atoms.add(newAtom("map_layout", filled(0x500, 0x42), Collections.singletonList("ANY_HIROM_HALF")));
    // Case 2: FAST_HI SAME_BANK script group prefers priority-1 bank_c1_hi over priority-2 bank_c0_hi.
    List<String> hiPools = Arrays.asList("bank_c0_hi", "bank_c1_hi");
    atoms.add(newAtom("scr_a", filled(0x200, 0x11), hiPools));
    atoms.add(newAtom("scr_b", filled(0x200, 0x22), hiPools));
    Group sbGroup =
        new Group(
            "grp_scr",
            GroupLayout.SAME_BANK,
            Arrays.asList("scr_a", "scr_b"),
            true,
            hiPools,
            1);

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                Hashes.sha256Hex(rom),
                atoms,
                Collections.singletonList(sbGroup),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.defaults()));
    java.util.Map<String, PlacedAtom> placed = new java.util.HashMap<>();
    for (PlacedAtom pa : res.placedAtoms()) {
      placed.put(pa.atomId(), pa);
    }
    assertEquals(0x10000, placed.get("map_layout").spans().get(0).offset());
    assertEquals(1, placed.get("scr_a").spans().get(0).offset() >>> 16);
    assertEquals(1, placed.get("scr_b").spans().get(0).offset() >>> 16);

    // Case 3: When priority-0 and priority-1 pools are full, fallback into priority-2 still succeeds.
    atoms.add(newAtom("fill_c1_lo", filled(0x1B00, 0x33), Collections.singletonList("bank_c1_lo")));
    atoms.add(newAtom("fill_c1_hi", filled(0x0C00, 0x44), Collections.singletonList("bank_c1_hi")));
    atoms.add(newAtom("spillover_atom", filled(0x400, 0x55), Collections.singletonList("ANY_HIROM_HALF")));
    LinkResult res2 =
        RomLinker.link(
            new LinkInput(
                profile,
                Hashes.sha256Hex(rom),
                atoms,
                Collections.singletonList(sbGroup),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.defaults()));
    java.util.Map<String, PlacedAtom> placed2 = new java.util.HashMap<>();
    for (PlacedAtom pa : res2.placedAtoms()) {
      placed2.put(pa.atomId(), pa);
    }
    assertEquals(0x08000, placed2.get("spillover_atom").spans().get(0).offset());
  }

  @Test
  public void autoInferredPoolScarcityProtectsFastHiAndTableBanksWithoutSpilloverPriority() {
    int size = 0x20000;
    // ALL pools have spilloverPriority = 0 (no hand-coded priority in profile!).
    List<MemoryPool> pools =
        Arrays.asList(
            new MemoryPool("bank_c0_lo", 0x00000, 0x08000, Collections.singletonList(BusView.HIROM_FULL), false, 0xFF, "fast", "base", 0),
            new MemoryPool("bank_c0_hi", 0x08000, 0x10000, Arrays.asList(BusView.FAST_HI, BusView.HIROM_FULL), false, 0xFF, "fast", "base", 0),
            new MemoryPool("bank_c1_lo", 0x10000, 0x18000, Collections.singletonList(BusView.HIROM_FULL), false, 0xFF, "fast", "base", 0),
            new MemoryPool("bank_c1_hi", 0x18000, 0x20000, Arrays.asList(BusView.FAST_HI, BusView.HIROM_FULL), false, 0xFF, "fast", "base", 0));
    GameProfile profile =
        new GameProfile(
            GameProfile.FORMAT_V0,
            GameProfile.SCHEMA_VERSION_V0,
            "synth-auto-scarcity",
            "1.0",
            size,
            null,
            MapMode.HIROM,
            true,
            0x00FFC0,
            0xFF,
            pools,
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList());

    byte[] rom = filled(size, 0xFF);
    List<LinkAtom> atoms = new ArrayList<>();
    atoms.add(pinnedAtom("pin_c0_lo", rom, 0x00000, 0x08000));
    // bank_c0_hi: holds pinned POINTER_TABLE + LEVEL_DATA (like $8C:HI / $81:HI) -> auto-inferred Tier 2!
    atoms.add(padAtom("pad_c0_hi", rom, 0x08000, 0x0600));
    byte[] tblBytes = filled(0x7A00, 0x11);
    Atom tableAtom =
        Atom.builder("table.entity_spawns.data", "LEVEL_DATA")
            .singleSpan(Span.of(0x08600, 0x7A00, BusView.FAST_HI))
            .origRawSha256(Hashes.sha256Hex(tblBytes))
            .origDecodedSha256(Hashes.sha256Hex(tblBytes))
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .allowedPools(Collections.singletonList("bank_c0_hi"))
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .build();
    atoms.add(new LinkAtom(tableAtom, tblBytes, true, false, Collections.emptyList()));
    // bank_c1_lo: HIROM_FULL-only (:LO) general pool -> auto-inferred Tier 0!
    atoms.add(padAtom("pad_c1_lo", rom, 0x10000, 0x2000));
    atoms.add(pinnedAtom("pin_c1_lo", rom, 0x12000, 0x6000));
    // bank_c1_hi: regular FAST_HI script pool -> auto-inferred Tier 1!
    atoms.add(padAtom("pad_c1_hi", rom, 0x18000, 0x1000));
    byte[] scriptBytes = filled(0x7000, 0x22);
    Atom scriptAtom =
        Atom.builder("sc.bank81.p9000", "SCRIPT_CODE")
            .singleSpan(Span.of(0x19000, 0x7000, BusView.FAST_HI))
            .origRawSha256(Hashes.sha256Hex(scriptBytes))
            .origDecodedSha256(Hashes.sha256Hex(scriptBytes))
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .allowedPools(Collections.singletonList("bank_c1_hi"))
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .build();
    atoms.add(new LinkAtom(scriptAtom, scriptBytes, true, false, Collections.emptyList()));

    // General map layout (ANY_HIROM_HALF) must choose Tier-0 bank_c1_lo over tighter FAST_HI pools.
    atoms.add(newAtom("map_layout", filled(0x500, 0x42), Collections.singletonList("ANY_HIROM_HALF")));
    // FAST_HI script group must choose Tier-1 bank_c1_hi over Tier-2 table bank_c0_hi.
    List<String> hiPools = Arrays.asList("bank_c0_hi", "bank_c1_hi");
    atoms.add(newAtom("scr_a", filled(0x200, 0x11), hiPools));
    atoms.add(newAtom("scr_b", filled(0x200, 0x22), hiPools));
    Group sbGroup =
        new Group(
            "grp_scr",
            GroupLayout.SAME_BANK,
            Arrays.asList("scr_a", "scr_b"),
            true,
            hiPools,
            1);

    java.util.Map<String, Integer> inferred =
        PoolScarcity.inferEffectivePrioritiesFromLinkAtoms(pools, atoms);
    assertEquals(Integer.valueOf(PoolScarcity.TIER_GENERAL), inferred.get("bank_c1_lo"));
    assertEquals(Integer.valueOf(PoolScarcity.TIER_FAST_HI), inferred.get("bank_c1_hi"));
    assertEquals(Integer.valueOf(PoolScarcity.TIER_RESERVED_TABLE), inferred.get("bank_c0_hi"));

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                Hashes.sha256Hex(rom),
                atoms,
                Collections.singletonList(sbGroup),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.defaults()));
    java.util.Map<String, PlacedAtom> placed = new java.util.HashMap<>();
    for (PlacedAtom pa : res.placedAtoms()) {
      placed.put(pa.atomId(), pa);
    }
    assertEquals(0x10000, placed.get("map_layout").spans().get(0).offset());
    assertEquals(1, placed.get("scr_a").spans().get(0).offset() >>> 16);
    assertEquals(1, placed.get("scr_b").spans().get(0).offset() >>> 16);
  }


  private static GameProfile syntheticHiRomProfile(int sizeBytes) {
    int banks = sizeBytes / 0x10000;
    List<MemoryPool> pools = new ArrayList<>();
    for (int b = 0; b < banks; b++) {
      String hex = String.format(Locale.ROOT, "%02x", 0xC0 + b);
      pools.add(
          new MemoryPool(
              "bank_" + hex + "_lo",
              b << 16,
              (b << 16) + 0x8000,
              Collections.singletonList(BusView.HIROM_FULL),
              false,
              0xFF,
              "fast",
              "base"));
      pools.add(
          new MemoryPool(
              "bank_" + hex + "_hi",
              (b << 16) + 0x8000,
              (b + 1) << 16,
              Arrays.asList(BusView.FAST_HI, BusView.HIROM_FULL),
              false,
              0xFF,
              "fast",
              "base"));
    }
    List<ExpansionTier> tiers = new ArrayList<>();
    if (sizeBytes == 0x200000) {
      List<MemoryPool> extra = new ArrayList<>();
      for (int b = 0x20; b < 0x40; b++) {
        String hex = String.format(Locale.ROOT, "%02x", 0xC0 + b);
        extra.add(
            new MemoryPool(
                "bank_" + hex + "_lo",
                b << 16,
                (b << 16) + 0x8000,
                Collections.singletonList(BusView.HIROM_FULL),
                true,
                0xFF,
                "fast",
                "expand_4m"));
        extra.add(
            new MemoryPool(
                "bank_" + hex + "_hi",
                (b << 16) + 0x8000,
                (b + 1) << 16,
                Arrays.asList(BusView.FAST_HI, BusView.HIROM_FULL),
                true,
                0xFF,
                "fast",
                "expand_4m"));
      }
      tiers.add(new ExpansionTier("4M", 0x400000, MapMode.HIROM, 0x31, 0x0C, extra));
    }
    return new GameProfile(
        GameProfile.FORMAT_V0,
        GameProfile.SCHEMA_VERSION_V0,
        "synth-hirom",
        "1.0",
        sizeBytes,
        null,
        MapMode.HIROM,
        true,
        0x00FFC0,
        0xFF,
        pools,
        tiers,
        Collections.emptyList(),
        Collections.emptyList(),
        Collections.emptyList());
  }

  private static LinkAtom pinnedAtom(String id, byte[] rom, int off, int len) {
    return pinnedAtom(id, rom, off, len, Collections.emptyList());
  }

  private static LinkAtom pinnedAtom(
      String id, byte[] rom, int off, int len, List<Relocation> rels) {
    byte[] slice = Arrays.copyOfRange(rom, off, off + len);
    String sha = Hashes.sha256Hex(slice);
    Atom atom =
        Atom.builder(id, "CODE")
            .singleSpan(Span.of(off, len, BusView.defaultForFastHiRom(off)))
            .origRawSha256(sha)
            .origDecodedSha256(sha)
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .crossing(CrossingPolicy.ANY)
            .build();
    return new LinkAtom(atom, slice, true, false, rels);
  }

  private static LinkAtom padAtom(String id, byte[] rom, int off, int len) {
    byte[] slice = Arrays.copyOfRange(rom, off, off + len);
    String sha = Hashes.sha256Hex(slice);
    Atom atom =
        Atom.builder(id, "PADDING")
            .singleSpan(Span.of(off, len, BusView.defaultForFastHiRom(off)))
            .origRawSha256(sha)
            .origDecodedSha256(sha)
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .crossing(CrossingPolicy.ANY)
            .build();
    return new LinkAtom(atom, slice, true, true, Collections.emptyList());
  }

  private static LinkAtom relocAtom(
      String id,
      int origOff,
      int origLen,
      byte[] encoded,
      boolean clean,
      List<String> pools,
      int align,
      CrossingPolicy crossing,
      boolean sramRef) {
    String sha = Hashes.sha256Hex(new byte[origLen]);
    Atom atom =
        Atom.builder(id, "CPU_DATA")
            .singleSpan(Span.of(origOff, origLen, BusView.defaultForFastHiRom(origOff)))
            .origRawSha256(sha)
            .origDecodedSha256(sha)
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .allowedPools(pools)
            .alignment(align)
            .crossing(crossing)
            .sramReferenced(sramRef)
            .build();
    return new LinkAtom(atom, encoded, clean, false, Collections.emptyList());
  }

  private static LinkAtom newAtom(String id, byte[] encoded, List<String> pools) {
    String emptySha = Hashes.sha256Hex(new byte[0]);
    Atom atom =
        Atom.builder(id, "CPU_DATA")
            .singleSpan(Span.of(0, 0, BusView.HIROM_FULL))
            .origRawSha256(emptySha)
            .origDecodedSha256(emptySha)
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .allowedPools(pools)
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .build();
    return new LinkAtom(atom, encoded, false, false, Collections.emptyList());
  }

  private static byte[] filled(int len, int val) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) val);
    return b;
  }

  private static int u16(byte[] b, int off) {
    return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
  }

  private static int u24(byte[] b, int off) {
    return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16);
  }

  private static void expectLinkFailure(Runnable r, String expectedSubstring) {
    try {
      r.run();
      fail("Expected LinkException containing '" + expectedSubstring + "'");
    } catch (LinkException ex) {
      assertTrue(
          "Expected message containing '" + expectedSubstring + "' but got: " + ex.getMessage(),
          ex.getMessage().toLowerCase(Locale.ROOT).contains(expectedSubstring.toLowerCase(Locale.ROOT)));
    }
  }
}
