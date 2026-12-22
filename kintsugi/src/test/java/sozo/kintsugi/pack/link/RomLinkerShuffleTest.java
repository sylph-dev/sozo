package sozo.kintsugi.pack.link;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.cli.KintsugiCli;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.GroupLayout;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.Provenance;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.lift.LiftOptions;
import sozo.kintsugi.lift.ProjectLifter;
import sozo.kintsugi.pack.PackOptions;
import sozo.kintsugi.pack.PackResult;
import sozo.kintsugi.pack.ProjectPacker;
import sozo.kintsugi.pack.link.LinkCoverage.SpanMapping;
import sozo.kintsugi.profile.ExpansionTier;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.MemoryPool;
import sozo.kintsugi.rom.MapMode;

/** Unit and ROM-gated tests for deterministic {@code --shuffle-seed} / {@code --pad} linking. */
public final class RomLinkerShuffleTest {

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void seedAndPadSpecParsingAndValidation() {
    assertEquals(0L, LinkOptions.parseSeed("0"));
    assertEquals(42L, LinkOptions.parseSeed(" 42 "));
    assertEquals(-7L, LinkOptions.parseSeed("-7"));
    assertEquals(0L, LinkOptions.parseSeed("0x0"));
    assertEquals(0x2AL, LinkOptions.parseSeed("0x2a"));
    assertEquals(0xDEADBEEFCAFEBABEL, LinkOptions.parseSeed("0XDEADBEEFCAFEBABE"));

    for (String bad :
        new String[] {
          "", "   ", "abc", "0x", "0x+1", "0x-1", "0x12345678901234567", "999999999999999999999"
        }) {
      try {
        LinkOptions.parseSeed(bad);
        fail("Expected parseSeed failure for: " + bad);
      } catch (IllegalArgumentException expected) {
        // ok
      }
    }

    assertArrayEquals(new int[] {0, 0}, LinkOptions.parsePadSpec("random:0-0"));
    assertArrayEquals(new int[] {16, 128}, LinkOptions.parsePadSpec("random:16-128"));
    assertArrayEquals(new int[] {5, 5}, LinkOptions.parsePadSpec(" random:5-5 "));

    for (String bad :
        new String[] {
          "",
          "fixed:8",
          "RANDOM:1-2",
          "random:",
          "random:1-",
          "random:-5",
          "random:10-5",
          "random:-1-5",
          "random:1-2-3",
          "random:a-b"
        }) {
      try {
        LinkOptions.parsePadSpec(bad);
        fail("Expected parsePadSpec failure for: " + bad);
      } catch (IllegalArgumentException expected) {
        // ok
      }
    }

    try {
      LinkOptions.builder().randomPad(4, 8).build();
      fail("Expected LinkOptions to reject randomPad without shuffleSeed");
    } catch (IllegalArgumentException expected) {
      // ok
    }
  }

  @Test
  public void determinismInputOrderInvarianceAndDistinctSeeds() {
    GameProfile profile = syntheticHiRomProfile(0x40000); // 4 banks (8 half-banks)
    byte[] base = new byte[0x40000];
    Arrays.fill(base, (byte) 0xFF);
    String baseSha = Hashes.sha256Hex(base);

    List<LinkAtom> atoms = new ArrayList<>();
    List<Symbol> syms = new ArrayList<>();
    atoms.add(pinnedAtom("hdr", patterned(0x8000, 1), 0x008000));
    atoms.add(padAtom("pad.c0_lo", 0x000000, 0x8000));
    int cursor = 0x010000;
    for (int i = 0; i < 12; i++) {
      int len = 256 + i * 73;
      String id = "blob." + i;
      atoms.add(
          relocAtom(
              id,
              cursor,
              patterned(len, 10 + i),
              Collections.singletonList("ANY_HIROM_HALF"),
              1,
              CrossingPolicy.NO_HALF_BANK,
              Collections.emptyList(),
              false));
      syms.add(Symbol.ofAtom(id, id));
      cursor += len;
    }
    atoms.add(padAtom("pad.tail", cursor, 0x40000 - cursor));

    LinkOptions opts1 = LinkOptions.builder().shuffleSeed(12345L).randomPad(16, 64).build();
    LinkResult r1a =
        RomLinker.link(
            new LinkInput(
                profile, baseSha, atoms, Collections.emptyList(), Collections.emptyList(), syms, opts1));
    List<LinkAtom> reversed = new ArrayList<>(atoms);
    Collections.reverse(reversed);
    LinkResult r1b =
        RomLinker.link(
            new LinkInput(
                profile, baseSha, reversed, Collections.emptyList(), Collections.emptyList(), syms, opts1));

    assertArrayEquals(r1a.romBytes(), r1b.romBytes());
    assertEquals(r1a.symText(), r1b.symText());
    assertEquals(r1a.mapText(), r1b.mapText());
    assertTrue(r1a.checksumValid());
    assertFalse(r1a.allClean());
    assertFalse(r1a.identityMatch());
    assertTrue(r1a.mapText().contains("; shuffle_seed=12345 pad=16-64\n"));

    LinkOptions opts2 = LinkOptions.builder().shuffleSeed(12346L).randomPad(16, 64).build();
    LinkResult r2 =
        RomLinker.link(
            new LinkInput(
                profile, baseSha, atoms, Collections.emptyList(), Collections.emptyList(), syms, opts2));
    assertNotEquals(r1a.sha256(), r2.sha256());

    int diffOffsets = 0;
    for (int i = 0; i < 12; i++) {
      if (r1a.findPlaced("blob." + i).firstOffset() != r2.findPlaced("blob." + i).firstOffset()) {
        diffOffsets++;
      }
    }
    assertTrue("Expected distinct seeds to move blobs differently", diffOffsets >= 8);
  }

  @Test
  public void preservesAllPlacementConstraintsAndSeededRandomFill() {
    GameProfile profile = syntheticHiRomProfile(0x40000);
    byte[] base = new byte[0x40000];
    Arrays.fill(base, (byte) 0xFF);
    String baseSha = Hashes.sha256Hex(base);

    // Pinned code at 0x008000 with BANK8 reloc targeting chain.0 at +0x10 and LONG24 FAST_HI at +0x20.
    byte[] codeBytes = patterned(0x8000, 99);
    List<Relocation> codeRels =
        Arrays.asList(
            new Relocation("code", 0x10, RelocKind.BANK8, "chain.0", 0, BusView.HIROM_FULL, null, null, null),
            new Relocation("code", 0x20, RelocKind.LONG24, "fast_hi", 0, BusView.FAST_HI, null, null, null));
    LinkAtom code = pinnedAtom("code", codeBytes, 0x008000, codeRels);

    // Non-reclaimable padding must remain verbatim (0xAA).
    byte[] fixedPadBytes = new byte[0x100];
    Arrays.fill(fixedPadBytes, (byte) 0xAA);
    Atom fixedPadAtom =
        Atom.builder("pad.fixed", "PADDING")
            .singleSpan(Span.of(0x000000, 0x100, BusView.HIROM_FULL))
            .origRawSha256(Hashes.sha256Hex(fixedPadBytes))
            .origDecodedSha256(Hashes.sha256Hex(fixedPadBytes))
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .build();
    LinkAtom fixedPad = new LinkAtom(fixedPadAtom, fixedPadBytes, true, false, Collections.emptyList());

    // shared_bytes detach_on_edit=true between pinned share_keep and movable share_move at 0x0001FF.
    byte[] keepBytes = patterned(0x100, 7);
    keepBytes[0xFF] = 0x5A;
    LinkAtom shareKeep = pinnedAtom("share_keep", keepBytes, 0x000100);
    byte[] moveBytes = patterned(0x101, 8);
    moveBytes[0] = 0x5A;
    LinkAtom shareMove =
        relocAtom(
            "share_move",
            0x0001FF,
            moveBytes,
            Collections.singletonList("ANY_HIROM_HALF"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);

    // shared_bytes detach_on_edit=false at 0x0003FF: both stay locked in place.
    byte[] ndA = patterned(0x100, 11);
    ndA[0xFF] = 0x33;
    byte[] ndB = patterned(0x100, 12);
    ndB[0] = 0x33;
    LinkAtom noDetachA =
        relocAtom(
            "nd_a",
            0x000300,
            ndA,
            Collections.singletonList("ANY_HIROM_HALF"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);
    LinkAtom noDetachB =
        relocAtom(
            "nd_b",
            0x0003FF,
            ndB,
            Collections.singletonList("ANY_HIROM_HALF"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);

    LinkAtom padC0Rest = padAtom("pad.c0_rest", 0x0004FF, 0x7B01);

    // CONTIGUOUS_LO_CHAIN starting at 0x010000 spanning 0x010000..0x017FFF + 0x020000..0x020FFF.
    byte[] c0Bytes = patterned(0x6000, 21);
    byte[] c1Bytes = patterned(0x3000, 22); // splits 0x2000 in bank 1 + 0x1000 in bank 2
    Atom c0Atom =
        Atom.builder("chain.0", "AUDIO_BRR")
            .singleSpan(Span.of(0x010000, 0x6000, BusView.HIROM_FULL))
            .origRawSha256(Hashes.sha256Hex(c0Bytes))
            .origDecodedSha256(Hashes.sha256Hex(c0Bytes))
            .pinned(false)
            .relocatable(Relocatability.VIA_GROUP)
            .crossing(CrossingPolicy.WRAP_LO_HALF)
            .excludeHalfbankOffsets(Arrays.asList(0x7FFE, 0x7FFF))
            .build();
    Atom c1Atom =
        Atom.builder("chain.1", "AUDIO_BRR")
            .spans(
                Arrays.asList(
                    Span.of(0x016000, 0x2000, BusView.HIROM_FULL),
                    Span.of(0x020000, 0x1000, BusView.HIROM_FULL)))
            .origRawSha256(Hashes.sha256Hex(c1Bytes))
            .origDecodedSha256(Hashes.sha256Hex(c1Bytes))
            .pinned(false)
            .relocatable(Relocatability.VIA_GROUP)
            .crossing(CrossingPolicy.WRAP_LO_HALF)
            .excludeHalfbankOffsets(Arrays.asList(0x7FFE, 0x7FFF))
            .build();
    LinkAtom chain0 = new LinkAtom(c0Atom, c0Bytes, true, false, Collections.emptyList());
    LinkAtom chain1 = new LinkAtom(c1Atom, c1Bytes, true, false, Collections.emptyList());
    LinkAtom padC2Lo = padAtom("pad.c2_lo", 0x021000, 0x7000);
    LinkAtom padC3Lo = padAtom("pad.c3_lo", 0x030000, 0x8000);

    // sram_referenced at 0x018000 (stays put without --break-srm-compat).
    LinkAtom sram =
        relocAtom(
            "sram_atom",
            0x018000,
            patterned(0x200, 30),
            Collections.singletonList("ANY_HIROM_HALF"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            true);

    // Aligned + excluded half-bank offsets.
    List<Integer> excl = Arrays.asList(0x0000, 0x0100, 0x0200);
    LinkAtom aligned =
        relocAtom(
            "aligned",
            0x018200,
            patterned(0x180, 31),
            Collections.singletonList("ANY_HIROM_HALF"),
            0x100,
            CrossingPolicy.NO_HALF_BANK,
            excl,
            false);

    // FAST_HI only atom.
    LinkAtom fastHi =
        relocAtom(
            "fast_hi",
            0x018380,
            patterned(0x200, 32),
            Collections.singletonList("ANY_FAST_HI"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);

    // ADJACENT relocatable group.
    LinkAtom adj0 =
        relocAtom(
            "adj.0",
            0x018580,
            patterned(0x80, 40),
            Collections.emptyList(),
            16,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);
    LinkAtom adj1 =
        relocAtom(
            "adj.1",
            0x018600,
            patterned(0x90, 41),
            Collections.emptyList(),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);

    // SAME_BANK relocatable group.
    LinkAtom sb0 =
        relocAtom(
            "sb.0",
            0x018690,
            patterned(0x70, 50),
            Collections.singletonList("ANY_HIROM_HALF"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);
    LinkAtom sb1 =
        relocAtom(
            "sb.1",
            0x018700,
            patterned(0x70, 51),
            Collections.singletonList("ANY_HIROM_HALF"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);

    // SAME_BANK anchored group in bank 2 (0x028000 pinned + 0x028100 movable).
    LinkAtom sbaPin = pinnedAtom("sba.pin", patterned(0x100, 60), 0x028000);
    LinkAtom sbaMov =
        relocAtom(
            "sba.mov",
            0x028100,
            patterned(0x100, 61),
            Collections.singletonList("ANY_HIROM_HALF"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false);

    LinkAtom padC1Hi = padAtom("pad.c1_hi", 0x018770, 0x7890);
    LinkAtom padC2Hi = padAtom("pad.c2_hi", 0x028200, 0x7E00);
    LinkAtom padC3Hi = padAtom("pad.c3_hi", 0x038000, 0x8000);

    List<LinkAtom> atoms =
        Arrays.asList(
            fixedPad,
            shareKeep,
            shareMove,
            noDetachA,
            noDetachB,
            padC0Rest,
            code,
            chain0,
            chain1,
            sram,
            aligned,
            fastHi,
            adj0,
            adj1,
            sb0,
            sb1,
            padC1Hi,
            padC2Lo,
            sbaPin,
            sbaMov,
            padC2Hi,
            padC3Lo,
            padC3Hi);

    List<Group> groups =
        Arrays.asList(
            new Group(
                "grp.chain",
                GroupLayout.CONTIGUOUS_LO_CHAIN,
                Arrays.asList("chain.0", "chain.1"),
                true,
                Collections.singletonList("CONTIG_LO_CHAIN"),
                0x10000),
            new Group(
                "grp.adj",
                GroupLayout.ADJACENT,
                Arrays.asList("adj.0", "adj.1"),
                true,
                Collections.singletonList("ANY_HIROM_HALF"),
                16),
            new Group(
                "grp.sb",
                GroupLayout.SAME_BANK,
                Arrays.asList("sb.0", "sb.1"),
                true,
                Collections.singletonList("ANY_HIROM_HALF"),
                1),
            new Group(
                "grp.sba",
                GroupLayout.SAME_BANK,
                Arrays.asList("sba.pin", "sba.mov"),
                false,
                Collections.singletonList("ANY_HIROM_HALF"),
                1));

    List<SharedBytes> shared =
        Arrays.asList(
            new SharedBytes(
                0x0001FF,
                1,
                Arrays.asList(
                    new SharedBytes.Owner("share_keep", 0xFF),
                    new SharedBytes.Owner("share_move", 0)),
                true),
            new SharedBytes(
                0x0003FF,
                1,
                Arrays.asList(
                    new SharedBytes.Owner("nd_a", 0xFF), new SharedBytes.Owner("nd_b", 0)),
                false));

    List<Symbol> syms =
        Arrays.asList(Symbol.ofAtom("chain.0", "chain.0"), Symbol.ofAtom("fast_hi", "fast_hi"));

    boolean sbMovedBank = false;
    boolean chainMovedBank = false;
    for (long seed = 1; seed <= 8; seed++) {
      LinkOptions opts = LinkOptions.builder().shuffleSeed(seed).randomPad(8, 32).build();
      LinkResult res =
          RomLinker.link(new LinkInput(profile, baseSha, atoms, groups, shared, syms, opts));
      byte[] rom = res.romBytes();
      assertTrue(res.checksumValid());
      assertFalse(res.allClean());

      // Non-reclaimable padding verbatim.
      for (int i = 0; i < 0x100; i++) {
        assertEquals((byte) 0xAA, rom[i]);
      }
      // Pinned / SRAM / no-detach stay put.
      assertEquals(0x000100, res.findPlaced("share_keep").firstOffset());
      assertEquals(0x5A, rom[0x0001FF] & 0xFF);
      PlacedAtom pShareMove = res.findPlaced("share_move");
      assertEquals(0x5A, rom[pShareMove.firstOffset()] & 0xFF);
      assertEquals(0x000300, res.findPlaced("nd_a").firstOffset());
      assertEquals(0x0003FF, res.findPlaced("nd_b").firstOffset());
      assertEquals(0x018000, res.findPlaced("sram_atom").firstOffset());

      // Alignment + excluded half-bank offsets + NO_HALF_BANK.
      PlacedAtom pAligned = res.findPlaced("aligned");
      assertEquals(0, pAligned.firstOffset() % 0x100);
      assertFalse(excl.contains(pAligned.firstOffset() & 0x7FFF));
      assertEquals(
          pAligned.firstOffset() >>> 15, (pAligned.firstOffset() + pAligned.length() - 1) >>> 15);

      // FAST_HI stays in :HI half-bank and LONG24 patched to $80..$BF.
      PlacedAtom pFast = res.findPlaced("fast_hi");
      assertTrue((pFast.firstOffset() & 0xFFFF) >= 0x8000);
      int patched24 =
          (rom[0x008020] & 0xFF) | ((rom[0x008021] & 0xFF) << 8) | ((rom[0x008022] & 0xFF) << 16);
      assertEquals(BusView.FAST_HI.toSnes24(pFast.firstOffset()), patched24);

      // ADJACENT contiguous and aligned.
      PlacedAtom pAdj0 = res.findPlaced("adj.0");
      PlacedAtom pAdj1 = res.findPlaced("adj.1");
      assertEquals(0, pAdj0.firstOffset() % 16);
      assertEquals(pAdj0.firstOffset() + pAdj0.length(), pAdj1.firstOffset());

      // SAME_BANK relocatable stays in one bank.
      int b0 = res.findPlaced("sb.0").firstOffset() >>> 16;
      int b1 = res.findPlaced("sb.1").firstOffset() >>> 16;
      assertEquals(b0, b1);
      if (b0 != 1) {
        sbMovedBank = true;
      }

      // SAME_BANK anchored stays in bank 2.
      assertEquals(2, res.findPlaced("sba.mov").firstOffset() >>> 16);

      // CONTIGUOUS_LO_CHAIN moves to bank 2:LO (only other 2-bank consecutive :LO run) & patches BANK8.
      PlacedAtom pC0 = res.findPlaced("chain.0");
      PlacedAtom pC1 = res.findPlaced("chain.1");
      assertEquals(0, pC0.firstOffset() % 0x10000);
      assertEquals(2, pC1.spans().size());
      assertEquals(pC0.firstOffset() + 0x6000, pC1.spans().get(0).offset());
      assertEquals(((pC0.firstOffset() >>> 16) + 1) << 16, pC1.spans().get(1).offset());
      assertEquals(0xC0 + (pC0.firstOffset() >>> 16), rom[0x008010] & 0xFF);
      if (pC0.firstOffset() != 0x010000) {
        chainMovedBank = true;
      }

      // Coverage breakdown & totals invariant.
      LinkCoverage cov = res.coverage();
      assertNotNull(cov);
      assertTrue(cov.gapBytesInserted() > 0);
      assertEquals(2L, cov.sharedOverlapBytes());
      assertEquals(0x40000L, cov.total().bytes() - cov.sharedOverlapBytes());
      assertTrue(cov.byPinReason().containsKey("sram_referenced"));
      assertTrue(cov.byPinReason().containsKey("shared_bytes_no_detach"));
      assertTrue(cov.byPinReason().containsKey("padding_fixed"));
      assertTrue(cov.byPinReason().containsKey("padding_reclaimable"));
    }
    assertTrue("Expected relocatable SAME_BANK group to leave bank 1", sbMovedBank);
    assertTrue("Expected CONTIGUOUS_LO_CHAIN to move off 0x010000", chainMovedBank);

    // Unused reclaimable padding must be seeded random, not 0xFF, and differ across seeds.
    LinkResult rs1 =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                atoms,
                groups,
                shared,
                syms,
                LinkOptions.builder().shuffleSeed(101L).randomPad(16, 32).build()));
    LinkResult rs2 =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                atoms,
                groups,
                shared,
                syms,
                LinkOptions.builder().shuffleSeed(102L).randomPad(16, 32).build()));
    byte[] b1 = rs1.romBytes();
    byte[] b2 = rs2.romBytes();
    boolean[] live1 = new boolean[b1.length];
    for (SpanMapping sm : rs1.coverage().spans()) {
      Arrays.fill(live1, sm.newOff(), sm.newEndExclusive(), true);
    }
    int nonFf = 0;
    int diffFill = 0;
    for (int off = 0x100; off < b1.length; off++) {
      if (!live1[off]) {
        if ((b1[off] & 0xFF) != 0xFF) {
          nonFf++;
        }
        if (b1[off] != b2[off]) {
          diffFill++;
        }
      }
    }
    assertTrue("Expected seeded random fill in free/gap/vacated slots", nonFf > 1000);
    assertTrue("Expected distinct random fill bytes across seeds", diffFill > 1000);
  }

  @Test
  public void fallbackSucceedsDeterministicallyOnTightRomWithLargePad() {
    GameProfile profile = syntheticHiRomProfile(0x20000);
    byte[] base = new byte[0x20000];
    String baseSha = Hashes.sha256Hex(base);
    List<LinkAtom> atoms = new ArrayList<>();
    atoms.add(pinnedAtom("hdr", patterned(0x8000, 1), 0x008000));
    // Pack 3 remaining 32 KiB half-banks with 12 x 8 KiB blobs (exact 96 KiB, zero slack!).
    int[] offs = {
      0x000000, 0x002000, 0x004000, 0x006000,
      0x010000, 0x012000, 0x014000, 0x016000,
      0x018000, 0x01A000, 0x01C000, 0x01E000
    };
    for (int i = 0; i < offs.length; i++) {
      atoms.add(
          relocAtom(
              "blk." + i,
              offs[i],
              patterned(0x2000, 5 + i),
              Collections.singletonList("ANY_HIROM_HALF"),
              1,
              CrossingPolicy.NO_HALF_BANK,
              Collections.emptyList(),
              false));
    }
    LinkOptions opts = LinkOptions.builder().shuffleSeed(7L).randomPad(512, 1024).build();
    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                atoms,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                opts));
    assertTrue(res.checksumValid());
    assertNotEquals("FULL_SHUFFLE_STRICT_PAD", res.coverage().shuffleStrategy());
    assertTrue(res.coverage().atomsWithReducedGap() > 0);
    assertFalse(res.warnings().isEmpty());
    // Deterministic repeat.
    LinkResult res2 =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                atoms,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                opts));
    assertArrayEquals(res.romBytes(), res2.romBytes());
  }

  @Test
  public void singlePoolAtomsNotStarvedByMultiBankSameBankOrMultiPoolAtoms() {
    // 4 banks (8 half-banks). Bank 1 :HI has 28 KiB pinned + 4 KiB tight space for single-pool
    // bank_c1_hi atoms and a bank-locked SAME_BANK group. Banks 2..3 have ample free space for
    // multi-bank SAME_BANK groups and multi-pool ANY_HIROM_HALF singletons.
    GameProfile profile = syntheticHiRomProfile(0x40000);
    byte[] base = new byte[0x40000];
    Arrays.fill(base, (byte) 0xFF);
    String baseSha = Hashes.sha256Hex(base);

    List<LinkAtom> atoms = new ArrayList<>();
    atoms.add(padAtom("pad.c0_lo", 0x000000, 0x8000));
    atoms.add(pinnedAtom("hdr", patterned(0x8000, 1), 0x008000));

    // Bank 1 :LO holds 6 KiB of multi-bank SAME_BANK groups + 12 KiB of ANY_HIROM_HALF blobs.
    int cur = 0x010000;
    List<Group> groups = new ArrayList<>();
    for (int g = 0; g < 3; g++) {
      List<String> members = new ArrayList<>();
      for (int m = 0; m < 4; m++) {
        String id = "mb." + g + "." + m;
        int len = 512;
        atoms.add(
            relocAtom(
                id,
                cur,
                patterned(len, 20 + g * 10 + m),
                Collections.singletonList("ANY_HIROM_HALF"),
                1,
                CrossingPolicy.NO_HALF_BANK,
                Collections.emptyList(),
                false));
        members.add(id);
        cur += len;
      }
      groups.add(
          new Group(
              "grp.mb." + g,
              GroupLayout.SAME_BANK,
              members,
              true,
              Collections.singletonList("ANY_HIROM_HALF"),
              1));
    }
    for (int i = 0; i < 12; i++) {
      int len = 1024;
      atoms.add(
          relocAtom(
              "flex." + i,
              cur,
              patterned(len, 60 + i),
              Collections.singletonList("ANY_HIROM_HALF"),
              1,
              CrossingPolicy.NO_HALF_BANK,
              Collections.emptyList(),
              false));
      cur += len;
    }
    atoms.add(padAtom("pad.c1_lo", cur, 0x018000 - cur));

    // Bank 1 :HI: 28 KiB pinned + 2.5 KiB of bank_c1_hi-only atoms (singletons + locked SAME_BANK).
    atoms.add(pinnedAtom("b1.pin", patterned(0x7000, 2), 0x018000));
    int b1Cur = 0x01F000;
    for (int i = 0; i < 5; i++) {
      int len = 256;
      atoms.add(
          relocAtom(
              "strict." + i,
              b1Cur,
              patterned(len, 100 + i),
              Collections.singletonList("bank_c1_hi"),
              1,
              CrossingPolicy.NO_HALF_BANK,
              Collections.emptyList(),
              false));
      b1Cur += len;
    }
    atoms.add(
        relocAtom(
            "sb1.a",
            b1Cur,
            patterned(512, 110),
            Collections.singletonList("bank_c1_hi"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false));
    b1Cur += 512;
    atoms.add(
        relocAtom(
            "sb1.b",
            b1Cur,
            patterned(512, 111),
            Collections.singletonList("bank_c1_hi"),
            1,
            CrossingPolicy.NO_HALF_BANK,
            Collections.emptyList(),
            false));
    b1Cur += 512;
    atoms.add(padAtom("pad.c1_hi", b1Cur, 0x020000 - b1Cur));
    groups.add(
        new Group(
            "grp.sb1",
            GroupLayout.SAME_BANK,
            Arrays.asList("sb1.a", "sb1.b"),
            true,
            Collections.singletonList("bank_c1_hi"),
            1));

    // Banks 2 and 3 are completely free.
    atoms.add(padAtom("pad.c2_lo", 0x020000, 0x8000));
    atoms.add(padAtom("pad.c2_hi", 0x028000, 0x8000));
    atoms.add(padAtom("pad.c3_lo", 0x030000, 0x8000));
    atoms.add(padAtom("pad.c3_hi", 0x038000, 0x8000));

    // Verify across 10 seeds with randomPad(0, 64) AND non-shuffle compact mode.
    for (long seed = 1; seed <= 10; seed++) {
      LinkResult res =
          RomLinker.link(
              new LinkInput(
                  profile,
                  baseSha,
                  atoms,
                  groups,
                  Collections.emptyList(),
                  Collections.emptyList(),
                  LinkOptions.builder().shuffleSeed(seed).randomPad(0, 64).build()));
      assertTrue("seed " + seed + " checksum", res.checksumValid());
      for (int i = 0; i < 5; i++) {
        int off = res.findPlaced("strict." + i).firstOffset();
        assertTrue("strict." + i + " must stay in bank_c1_hi", off >= 0x018000 && off < 0x020000);
      }
      assertEquals(1, res.findPlaced("sb1.a").firstOffset() >>> 16);
      assertEquals(1, res.findPlaced("sb1.b").firstOffset() >>> 16);
      for (int g = 0; g < 3; g++) {
        int bk = res.findPlaced("mb." + g + ".0").firstOffset() >>> 16;
        for (int m = 1; m < 4; m++) {
          assertEquals(bk, res.findPlaced("mb." + g + "." + m).firstOffset() >>> 16);
        }
      }
    }

    LinkResult compactRes =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                atoms,
                groups,
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.builder().compact(true).build()));
    assertTrue(compactRes.checksumValid());
    for (int i = 0; i < 5; i++) {
      int off = compactRes.findPlaced("strict." + i).firstOffset();
      assertTrue("compact strict." + i + " must stay in bank_c1_hi", off >= 0x018000 && off < 0x020000);
    }
  }

  @Test
  public void spansRoundTripIncludesMultiSpanAndNewAtomAndLegacySentinel() {
    GameProfile profile = syntheticHiRomProfile(0x30000);
    byte[] base = new byte[0x30000];
    String baseSha = Hashes.sha256Hex(base);

    byte[] hdrBytes = patterned(0x8000, 2);
    byte[] splitBytes = patterned(0x200, 3); // 0x100 at 0x007F00 + 0x100 at 0x010000
    byte[] modBytes = patterned(0x50, 4);

    Atom splitAtom =
        Atom.builder("split.0", "AUDIO_BRR")
            .spans(
                Arrays.asList(
                    Span.of(0x007F00, 0x100, BusView.HIROM_FULL),
                    Span.of(0x010000, 0x100, BusView.HIROM_FULL)))
            .origRawSha256(Hashes.sha256Hex(splitBytes))
            .origDecodedSha256(Hashes.sha256Hex(splitBytes))
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .allowedPools(Collections.singletonList("CONTIG_LO_CHAIN"))
            .alignment(1)
            .crossing(CrossingPolicy.WRAP_LO_HALF)
            .build();
    Atom modAtom =
        Atom.builder("mod.new", "CPU_DATA")
            .singleSpan(Span.of(0, 0, BusView.HIROM_FULL))
            .origRawSha256(Hashes.sha256Hex(new byte[0]))
            .origDecodedSha256(Hashes.sha256Hex(new byte[0]))
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .allowedPools(Collections.singletonList("ANY_HIROM_HALF"))
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .build();

    List<LinkAtom> atoms =
        Arrays.asList(
            padAtom("p0", 0x000000, 0x7F00),
            new LinkAtom(splitAtom, splitBytes, true, false, Collections.emptyList()),
            pinnedAtom("hdr", hdrBytes, 0x008000),
            padAtom("p1", 0x010100, 0x1FF00),
            new LinkAtom(modAtom, modBytes, false, false, Collections.emptyList()));
    System.arraycopy(splitBytes, 0, base, 0x007F00, 0x100);
    System.arraycopy(splitBytes, 0x100, base, 0x010000, 0x100);
    System.arraycopy(hdrBytes, 0, base, 0x008000, 0x8000);

    LinkResult res =
        RomLinker.link(
            new LinkInput(
                profile,
                baseSha,
                atoms,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                LinkOptions.builder().shuffleSeed(99L).randomPad(4, 16).build()));

    String map = res.mapText();
    assertTrue(map.contains("[pools]\n"));
    assertTrue(map.contains("[atoms]\n"));
    assertTrue(map.contains("[spans]\n"));
    assertTrue(map.contains("[coverage]\n"));
    assertTrue(map.contains(" none 80 "));

    List<SpanMapping> parsed = LinkCoverage.parseSpans(map);
    assertEquals(res.coverage().spans(), parsed);
    byte[] out = res.romBytes();
    int prevNew = -1;
    for (SpanMapping sm : parsed) {
      assertTrue(sm.newOff() >= prevNew);
      prevNew = sm.newOff();
      if ("split.0".equals(sm.atomId())) {
        assertTrue(sm.hasOldOffset());
        for (int i = 0; i < sm.length(); i++) {
          assertEquals(base[sm.oldOff() + i], out[sm.newOff() + i]);
        }
      }
    }
    assertEquals(0x30000L + 0x50L, res.coverage().total().bytes());

    // Legacy 0x-1 sentinel accepted.
    List<SpanMapping> legacy =
        LinkCoverage.parseSpans("[spans]\n; comment\n0x200000 0x-1 16 HIROM_FULL CPU_DATA mod.x\n");
    assertEquals(1, legacy.size());
    assertFalse(legacy.get(0).hasOldOffset());
    assertEquals(0x200000, legacy.get(0).newOff());
  }

  @Test
  public void cliValidatesShuffleFlagsAndPrintsCoverage() throws Exception {
    Path proj = createTinyProject(tmp.newFolder("tiny-proj").toPath());
    Path outRom = tmp.getRoot().toPath().resolve("out.sfc");

    // --pad without --shuffle-seed -> exit 2 (even random:0-0).
    assertEquals(2, runCli("pack", proj.toString(), "-o", outRom.toString(), "--pad", "random:1-4").rc);
    assertEquals(2, runCli("pack", proj.toString(), "-o", outRom.toString(), "--pad", "random:0-0").rc);
    // Bad --pad syntax -> exit 2.
    assertEquals(
        2,
        runCli(
                "pack",
                proj.toString(),
                "-o",
                outRom.toString(),
                "--shuffle-seed",
                "1",
                "--pad",
                "bad")
            .rc);
    assertEquals(
        2,
        runCli(
                "pack",
                proj.toString(),
                "-o",
                outRom.toString(),
                "--shuffle-seed",
                "1",
                "--pad",
                "random:10-5")
            .rc);
    // Bad --shuffle-seed -> exit 2.
    assertEquals(
        2,
        runCli("pack", proj.toString(), "-o", outRom.toString(), "--shuffle-seed", "nope").rc);

    // Valid 64-bit unsigned hex seed + pad -> exit 0, coverage on stdout, [spans] in .map.
    CliOut ok =
        runCli(
            "pack",
            proj.toString(),
            "-o",
            outRom.toString(),
            "--shuffle-seed",
            "0xDEADBEEFCAFEBABE",
            "--pad",
            "random:4-16");
    assertEquals(ok.err, 0, ok.rc);
    assertTrue(ok.stdout.contains("[coverage]\n"));
    assertTrue(ok.stdout.contains("moved atoms="));
    String map =
        new String(
            Files.readAllBytes(tmp.getRoot().toPath().resolve("out.map")), StandardCharsets.UTF_8);
    assertTrue(map.contains("; shuffle_seed=" + 0xDEADBEEFCAFEBABEL + " pad=4-16\n"));
    assertTrue(map.contains("[spans]\n"));
    assertTrue(map.contains("[coverage]\n"));
  }


  private static PlacedAtom findPlaced(List<PlacedAtom> list, String id) {
    for (PlacedAtom pa : list) {
      if (id.equals(pa.atomId())) {
        return pa;
      }
    }
    throw new AssertionError("Missing PlacedAtom: " + id);
  }

  private record CliOut(int rc, String stdout, String err) {}

  private static CliOut runCli(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int rc =
        KintsugiCli.run(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    return new CliOut(
        rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private static Path createTinyProject(Path dir) throws Exception {
    Files.createDirectories(dir.resolve("raw"));
    int romSize = 0x10000;
    byte[] rom = new byte[romSize];
    byte[] lo = patterned(0x200, 1);
    byte[] hi = patterned(0x8000, 2);
    byte[] pad = new byte[0x7E00];
    Arrays.fill(pad, (byte) 0xFF);
    System.arraycopy(lo, 0, rom, 0, lo.length);
    System.arraycopy(pad, 0, rom, 0x200, pad.length);
    System.arraycopy(hi, 0, rom, 0x8000, hi.length);

    Files.write(dir.resolve("raw/lo.bin"), lo);
    Files.write(dir.resolve("raw/pad.bin"), pad);
    Files.write(dir.resolve("raw/hi.bin"), hi);

    Manifest manifest =
        new Manifest(
            Manifest.FORMAT_V0,
            Manifest.SCHEMA_VERSION_V0,
            "0.1.0",
            "tiny-test",
            "1.0",
            Hashes.sha256Hex(rom),
            romSize,
            MapMode.HIROM,
            true,
            false,
            false,
            Collections.emptyList(),
            Collections.emptyList(),
            JsonObject.empty(),
            null,
            Hashes.sha256Hex(new byte[0]),
            Hashes.sha256Hex(new byte[1]),
            JsonObject.empty());
    Atom aLo =
        Atom.builder("data.lo", "CPU_DATA")
            .contentRef("raw/lo.bin")
            .codec("opaque")
            .singleSpan(Span.of(0, lo.length, BusView.HIROM_FULL))
            .origRawSha256(Hashes.sha256Hex(lo))
            .origDecodedSha256(Hashes.sha256Hex(lo))
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .allowedPools(Collections.singletonList("base"))
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .build();
    Atom aPad =
        Atom.builder("pad.0", "PADDING")
            .contentRef("raw/pad.bin")
            .codec("opaque")
            .singleSpan(Span.of(0x200, pad.length, BusView.HIROM_FULL))
            .origRawSha256(Hashes.sha256Hex(pad))
            .origDecodedSha256(Hashes.sha256Hex(pad))
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .crossing(CrossingPolicy.ANY)
            .build();
    Atom aHi =
        Atom.builder("code.hi", "CODE")
            .contentRef("raw/hi.bin")
            .codec("opaque")
            .singleSpan(Span.of(0x8000, hi.length, BusView.FAST_HI))
            .origRawSha256(Hashes.sha256Hex(hi))
            .origDecodedSha256(Hashes.sha256Hex(hi))
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .crossing(CrossingPolicy.ANY)
            .build();
    Provenance prov =
        new Provenance(
            Arrays.asList(aLo, aPad, aHi), Collections.emptyList(), Collections.emptyList());
    Files.write(dir.resolve(ProjectPaths.MANIFEST), JsonCanonical.formatBytes(IrJson.toJson(manifest)));
    Files.write(dir.resolve(ProjectPaths.PROVENANCE), JsonCanonical.formatBytes(IrJson.toJson(prov)));
    Files.write(
        dir.resolve(ProjectPaths.SYMBOLS),
        JsonCanonical.formatBytes(IrJson.symbolsToJson(Collections.singletonList(Symbol.ofAtom("data.lo", "data.lo")))));
    Files.write(
        dir.resolve(ProjectPaths.RELOCATIONS),
        JsonCanonical.formatBytes(IrJson.relocationsToJson(Collections.emptyList())));
    return dir;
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
    return new GameProfile(
        GameProfile.FORMAT_V0,
        GameProfile.SCHEMA_VERSION_V0,
        "synth-shuffle",
        "1.0",
        sizeBytes,
        null,
        MapMode.HIROM,
        true,
        0x00FFC0,
        0xFF,
        pools,
        Collections.<ExpansionTier>emptyList(),
        Collections.emptyList(),
        Collections.emptyList(),
        Collections.emptyList());
  }

  private static LinkAtom pinnedAtom(String id, byte[] bytes, int off) {
    return pinnedAtom(id, bytes, off, Collections.emptyList());
  }

  private static LinkAtom pinnedAtom(String id, byte[] bytes, int off, List<Relocation> rels) {
    String sha = Hashes.sha256Hex(bytes);
    Atom atom =
        Atom.builder(id, "CODE")
            .singleSpan(Span.of(off, bytes.length, BusView.defaultForFastHiRom(off)))
            .origRawSha256(sha)
            .origDecodedSha256(sha)
            .pinned(true)
            .relocatable(Relocatability.FALSE)
            .crossing(CrossingPolicy.ANY)
            .build();
    return new LinkAtom(atom, bytes, true, false, rels);
  }

  private static LinkAtom padAtom(String id, int off, int len) {
    byte[] bytes = new byte[len];
    Arrays.fill(bytes, (byte) 0xFF);
    String sha = Hashes.sha256Hex(bytes);
    Atom atom =
        Atom.builder(id, "PADDING")
            .singleSpan(Span.of(off, len, BusView.defaultForFastHiRom(off)))
            .origRawSha256(sha)
            .origDecodedSha256(sha)
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .crossing(CrossingPolicy.ANY)
            .build();
    return new LinkAtom(atom, bytes, true, true, Collections.emptyList());
  }

  private static LinkAtom relocAtom(
      String id,
      int origOff,
      byte[] bytes,
      List<String> pools,
      int align,
      CrossingPolicy crossing,
      List<Integer> excluded,
      boolean sramRef) {
    String sha = Hashes.sha256Hex(bytes);
    Atom atom =
        Atom.builder(id, "CPU_DATA")
            .singleSpan(Span.of(origOff, bytes.length, BusView.defaultForFastHiRom(origOff)))
            .origRawSha256(sha)
            .origDecodedSha256(sha)
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .allowedPools(pools)
            .alignment(align)
            .crossing(crossing)
            .excludeHalfbankOffsets(excluded)
            .sramReferenced(sramRef)
            .build();
    return new LinkAtom(atom, bytes, true, false, Collections.emptyList());
  }

  private static byte[] patterned(int len, int seed) {
    byte[] out = new byte[len];
    for (int i = 0; i < len; i++) {
      out[i] = (byte) ((i * 31 + seed * 17 + 5) & 0xFF);
    }
    return out;
  }
}
