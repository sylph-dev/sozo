package sozo.kintsugi.pack;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.cli.KintsugiCli;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.RawPackStore;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.lift.LiftOptions;
import sozo.kintsugi.lift.LiftResult;
import sozo.kintsugi.lift.ProjectLifter;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.LiftContext;
import sozo.kintsugi.profile.LiftContributor;
import sozo.kintsugi.profile.MemoryPool;
import sozo.kintsugi.profile.PackContext;
import sozo.kintsugi.profile.RegionCodec;
import sozo.kintsugi.profile.RegionDef;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;

/** Unit tests and ROM-gated M0 identity round-trip gate tests. */
public final class M0RoundTripTest {

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void syntheticSharedByteAndNonInjectiveRawCacheLifecycle() throws IOException {
    byte[] raw = buildSyntheticHiRom(0x10000, "SYNTH M0");
    // Shared byte at 0x001000 between region A (0x000000..0x001000) and B (0x001000..0x002000).
    raw[0x000500] = 0x42;
    raw[0x001000] = 0x7A;
    raw[0x001500] = (byte) 0x99;
    raw[0x003000] = 0x33;
    RomChecksumUtil.updateChecksum(raw, RomImage.HIROM_HEADER_OFFSET);

    Path romPath = tmp.newFile("synth.sfc").toPath();
    Files.write(romPath, raw);
    String expectedSha = Hashes.sha256Hex(raw);

    GameProfile profile =
        new GameProfile(
            GameProfile.FORMAT_V0,
            0,
            "synth-m0-1.0",
            "0.1.0",
            0x10000,
            expectedSha,
            MapMode.HIROM,
            true,
            RomImage.HIROM_HEADER_OFFSET,
            0xFF,
            Arrays.asList(
                new MemoryPool(
                    "lo",
                    0x0000,
                    0x8000,
                    Collections.singletonList(BusView.HIROM_FULL),
                    false,
                    0xFF,
                    "fast",
                    "base"),
                new MemoryPool(
                    "hi",
                    0x8000,
                    0x10000,
                    Arrays.asList(BusView.FAST_HI, BusView.HIROM_FULL),
                    false,
                    0xFF,
                    "fast",
                    "base")),
            Collections.emptyList(),
            Arrays.asList(
                new RegionDef(
                    "data.000000",
                    0x0000,
                    0x1001,
                    "CPU_DATA",
                    false,
                    BusView.HIROM_FULL,
                    "opaque",
                    Collections.singletonList("lo"),
                    true,
                    false),
                new RegionDef(
                    "gfx.001000",
                    0x1000,
                    0x1000,
                    "GFX_TILES",
                    false,
                    BusView.HIROM_FULL,
                    "opaque",
                    Collections.singletonList("lo"),
                    true,
                    false),
                new RegionDef(
                    "comp.002000",
                    0x2000,
                    0x6000,
                    "COMPRESSED_GFX",
                    false,
                    BusView.HIROM_FULL,
                    "mock_non_injective",
                    Collections.singletonList("lo"),
                    true,
                    false),
                new RegionDef(
                    "code.008000",
                    0x8000,
                    0x8000,
                    "CODE",
                    false,
                    BusView.FAST_HI,
                    "opaque",
                    Collections.singletonList("hi"),
                    true,
                    false)),
            Collections.singletonList(
                new SharedBytes(
                    0x1000,
                    1,
                    Arrays.asList(
                        new SharedBytes.Owner("data.000000", 0x1000),
                        new SharedBytes.Owner("gfx.001000", 0)),
                    true)),
            Collections.emptyList());

    CodecRegistry codecs =
        CodecRegistry.builder().register(new MockNonInjectiveCodec()).build();

    // 1. Default lift with raw.pack -> packs without --base-rom via passthrough.
    Path projWithCache = tmp.getRoot().toPath().resolve("proj_cache");
    LiftResult lift1 =
        ProjectLifter.lift(
            romPath,
            projWithCache,
            LiftOptions.builder().explicitProfile(profile).codecs(codecs).build());
    assertTrue(lift1.wroteRawCache());
    assertEquals(ProjectPaths.RAW_PACK, lift1.manifest().rawCache());
    try (RawPackStore store = RawPackStore.open(projWithCache.resolve(ProjectPaths.RAW_PACK))) {
      // Only non-injective atom is cached; opaque atoms are NOT duplicated in raw.pack.
      assertEquals(1, store.size());
      assertTrue(store.contains("comp.002000"));
    }

    Path out1 = tmp.getRoot().toPath().resolve("out1.sfc");
    PackResult pack1 =
        ProjectPacker.pack(
            projWithCache,
            out1,
            PackOptions.builder().explicitProfile(profile).codecs(codecs).verify(true).build());
    assertTrue(pack1.identityMatch());
    assertTrue(pack1.allClean());
    assertTrue(pack1.checksumValid());
    assertArrayEquals(raw, Files.readAllBytes(out1));

    // Refuses overwriting non-empty directory without --force; succeeds with --force.
    assertThrows(
        IOException.class,
        () ->
            ProjectLifter.lift(
                romPath,
                projWithCache,
                LiftOptions.builder().explicitProfile(profile).codecs(codecs).build()));
    LiftResult liftForced =
        ProjectLifter.lift(
            romPath,
            projWithCache,
            LiftOptions.builder().explicitProfile(profile).codecs(codecs).force(true).build());
    assertEquals(lift1.manifest().fileInventorySha256(), liftForced.manifest().fileInventorySha256());

    // 2. Lift with --no-raw-cache -> identical file_inventory_sha256, no .kintsugi dir.
    Path projNoCache = tmp.getRoot().toPath().resolve("proj_nocache");
    LiftResult lift2 =
        ProjectLifter.lift(
            romPath,
            projNoCache,
            LiftOptions.builder().explicitProfile(profile).codecs(codecs).rawCache(false).build());
    assertFalse(lift2.wroteRawCache());
    assertNull(lift2.manifest().rawCache());
    assertFalse(Files.exists(projNoCache.resolve(ProjectPaths.RAW_PACK_DIR)));
    assertEquals(lift1.manifest().fileInventorySha256(), lift2.manifest().fileInventorySha256());

    // Fails closed without --base-rom when raw.pack is absent.
    Path outFail = tmp.getRoot().toPath().resolve("out_fail.sfc");
    assertThrows(
        IllegalStateException.class,
        () ->
            ProjectPacker.pack(
                projNoCache,
                outFail,
                PackOptions.builder().explicitProfile(profile).codecs(codecs).build()));

    // Fails closed when --base-rom SHA-256 mismatches.
    byte[] wrongRom = raw.clone();
    wrongRom[0x10] ^= 0x55;
    Path wrongRomPath = tmp.newFile("wrong.sfc").toPath();
    Files.write(wrongRomPath, wrongRom);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ProjectPacker.pack(
                projNoCache,
                outFail,
                PackOptions.builder()
                    .explicitProfile(profile)
                    .codecs(codecs)
                    .baseRom(wrongRomPath)
                    .build()));

    // Succeeds byte-exact with matching --base-rom.
    Path out2 = tmp.getRoot().toPath().resolve("out2.sfc");
    PackResult pack2 =
        ProjectPacker.pack(
            projNoCache,
            out2,
            PackOptions.builder()
                .explicitProfile(profile)
                .codecs(codecs)
                .baseRom(romPath)
                .verify(true)
                .build());
    assertTrue(pack2.identityMatch());
    assertArrayEquals(raw, Files.readAllBytes(out2));

    // Strict verify requires --rom when raw.pack is absent; passes with --rom.
    VerifyResult vFail =
        ProjectVerifier.verify(
            projNoCache,
            VerifyOptions.builder().explicitProfile(profile).codecs(codecs).strict(true).build());
    assertFalse(vFail.ok());
    VerifyResult vOk =
        ProjectVerifier.verify(
            projNoCache,
            VerifyOptions.builder()
                .explicitProfile(profile)
                .codecs(codecs)
                .romPath(romPath)
                .strict(true)
                .build());
    assertTrue(vOk.ok());
    assertEquals(expectedSha, vOk.packedRomSha256());

    // 3. Edit an opaque byte (non-shared) -> dirty pack updates checksum; strict verify fails.
    Path opaqueA = projWithCache.resolve("opaque/data.000000.bin");
    byte[] aBytes = Files.readAllBytes(opaqueA);
    aBytes[0x0500] = 0x77;
    Files.write(opaqueA, aBytes);

    Path outEdited = tmp.getRoot().toPath().resolve("out_edited.sfc");
    PackResult packEdited =
        ProjectPacker.pack(
            projWithCache,
            outEdited,
            PackOptions.builder().explicitProfile(profile).codecs(codecs).verify(true).build());
    assertFalse(packEdited.allClean());
    assertFalse(packEdited.identityMatch());
    assertTrue(packEdited.checksumValid());
    assertNotEquals(expectedSha, packEdited.sha256());
    assertEquals(0x77, Files.readAllBytes(outEdited)[0x0500] & 0xFF);

    assertFalse(
        ProjectVerifier.verify(
                projWithCache,
                VerifyOptions.builder()
                    .explicitProfile(profile)
                    .codecs(codecs)
                    .strict(true)
                    .build())
            .ok());
    assertTrue(
        ProjectVerifier.verify(
                projWithCache,
                VerifyOptions.builder().explicitProfile(profile).codecs(codecs).build())
            .ok());

    // 4. Dirty non-injective edit + --recompress-all exercise encode() and update checksum.
    Path decFile = projNoCache.resolve("decoded/comp.002000.dat");
    byte[] decBytes = Files.readAllBytes(decFile);
    decBytes[0] ^= 0x01;
    Files.write(decFile, decBytes);
    Path outDirtyComp = tmp.getRoot().toPath().resolve("out_dirty_comp.sfc");
    PackResult packDirtyComp =
        ProjectPacker.pack(
            projNoCache,
            outDirtyComp,
            PackOptions.builder().explicitProfile(profile).codecs(codecs).verify(true).build());
    assertFalse(packDirtyComp.allClean());
    assertTrue(packDirtyComp.checksumValid());
    assertEquals((decBytes[0] ^ 0xA5) & 0xFF, Files.readAllBytes(outDirtyComp)[0x2000] & 0xFF);

    // 5. Corrupt raw.pack fails closed.
    Path rawPackFile = projWithCache.resolve(ProjectPaths.RAW_PACK);
    byte[] rpBytes = Files.readAllBytes(rawPackFile);
    rpBytes[rpBytes.length - 1] ^= 0x01;
    Files.write(rawPackFile, rpBytes);
    assertThrows(
        IOException.class,
        () ->
            ProjectPacker.packToBytes(
                projWithCache,
                PackOptions.builder().explicitProfile(profile).codecs(codecs).build()));

    // 6. Corrupt shared byte in one owner only -> fails closed (use clean copy via --force lift).
    Path projShared = tmp.getRoot().toPath().resolve("proj_shared");
    ProjectLifter.lift(
        romPath, projShared, LiftOptions.builder().explicitProfile(profile).codecs(codecs).build());
    Path sharedA = projShared.resolve("opaque/data.000000.bin");
    byte[] saBytes = Files.readAllBytes(sharedA);
    saBytes[0x1000] ^= 0x01;
    Files.write(sharedA, saBytes);
    assertThrows(
        IllegalStateException.class,
        () ->
            ProjectPacker.packToBytes(
                projShared,
                PackOptions.builder().explicitProfile(profile).codecs(codecs).build()));

    // 7. Copier-headered ROM lifts cleanly with copier_header_stripped=true and packs headerless.
    byte[] headered = new byte[RomImage.COPIER_HEADER_BYTES + raw.length];
    Arrays.fill(headered, 0, RomImage.COPIER_HEADER_BYTES, (byte) 0xCC);
    System.arraycopy(raw, 0, headered, RomImage.COPIER_HEADER_BYTES, raw.length);
    Path headeredPath = tmp.newFile("headered.smc").toPath();
    Files.write(headeredPath, headered);
    Path projHdr = tmp.getRoot().toPath().resolve("proj_hdr");
    LiftResult hdrLift =
        ProjectLifter.lift(
            headeredPath,
            projHdr,
            LiftOptions.builder().explicitProfile(profile).codecs(codecs).build());
    assertTrue(hdrLift.manifest().copierHeaderStripped());
    assertEquals(expectedSha, hdrLift.manifest().baseRomSha256());
    assertEquals(lift1.manifest().fileInventorySha256(), hdrLift.manifest().fileInventorySha256());
    assertArrayEquals(
        raw,
        ProjectPacker.packToBytes(
                projHdr, PackOptions.builder().explicitProfile(profile).codecs(codecs).build())
            .bytes());

    // 8. CLI usage/error codes & invalid/missing M4 flag targets fail cleanly.
    assertEquals(2, runCli("lift", romPath.toString()));
    assertEquals(2, runCli("pack", projWithCache.toString()));
    assertEquals(2, runCli("verify"));
    assertEquals(1, runCli("verify", tmp.getRoot().toPath().resolve("nope").toString()));
    assertThrows(
        IllegalStateException.class,
        () ->
            ProjectPacker.packToBytes(
                projHdr,
                PackOptions.builder()
                    .explicitProfile(profile)
                    .codecs(codecs)
                    .expand("4M")
                    .build()));
    assertThrows(
        IOException.class,
        () ->
            ProjectPacker.packToBytes(
                projHdr,
                PackOptions.builder()
                    .explicitProfile(profile)
                    .codecs(codecs)
                    .addMod(tmp.getRoot().toPath().resolve("m.zip"))
                    .build()));
  }

  @Test
  public void cleanInjectiveRegressionFailsAndContributorClaimsMultiSpan() throws IOException {
    byte[] raw = buildSyntheticHiRom(0x10000, "SYNTH SPI");
    raw[0x0000] = 0x11;
    raw[0x8001] = 0x22;
    RomChecksumUtil.updateChecksum(raw, RomImage.HIROM_HEADER_OFFSET);
    Path romPath = tmp.newFile("spi.sfc").toPath();
    Files.write(romPath, raw);

    GameProfile profile =
        new GameProfile(
            GameProfile.FORMAT_V0,
            0,
            "synth-spi-1.0",
            "0.1.0",
            0x10000,
            Hashes.sha256Hex(raw),
            MapMode.HIROM,
            true,
            RomImage.HIROM_HEADER_OFFSET,
            0xFF,
            Collections.emptyList(),
            Collections.emptyList(),
            Arrays.asList(
                new RegionDef(
                    "a.000000", 0x0000, 0x8000, "CPU_DATA", false, BusView.HIROM_FULL, "opaque",
                    Collections.emptyList(), true, false),
                new RegionDef(
                    "b.008000", 0x8000, 0x8000, "CODE", false, BusView.FAST_HI, "opaque",
                    Collections.emptyList(), true, false)),
            Collections.emptyList(),
            Collections.emptyList());

    boolean[] breakEncode = new boolean[] {false};
    RegionCodec injective =
        new RegionCodec() {
          @Override
          public String id() {
            return "mock_inj";
          }

          @Override
          public boolean isInjective() {
            return true;
          }

          @Override
          public void lift(RegionDef region, LiftContext ctx) {}

          @Override
          public String canonicalDecodedSha256(Atom atom, PackContext ctx) throws IOException {
            return Hashes.sha256Hex(ctx.readFile(atom.contentRef()));
          }

          @Override
          public byte[] encode(Atom atom, PackContext ctx) throws IOException {
            byte[] b = ctx.readFile(atom.contentRef());
            if (breakEncode[0]) {
              b = b.clone();
              b[0] ^= 0xFF;
            }
            ctx.scratch().putIfAbsent("calls", 0);
            ctx.scratch().put("calls", ((Integer) ctx.scratch().get("calls")) + 1);
            return b;
          }
        };
    LiftContributor contributor =
        new LiftContributor() {
          @Override
          public String id() {
            return "join_both";
          }

          @Override
          public boolean claims(RegionDef region, GameProfile p) {
            return true;
          }

          @Override
          public void liftClaimed(List<RegionDef> claimed, LiftContext ctx) throws IOException {
            assertEquals(2, claimed.size());
            List<Span> spans =
                Arrays.asList(
                    new Span(0x0000, 0x8000, "$c0:0000"), new Span(0x8000, 0x8000, "$80:8000"));
            byte[] joined = RawPackStore.sliceFromRom(ctx.rom(), spans);
            ctx.writeFile("joined.dat", joined);
            String sha = Hashes.sha256Hex(joined);
            ctx.addAtom(
                Atom.builder("joined.all", "CPU_DATA")
                    .contentRef("joined.dat")
                    .codec("mock_inj")
                    .spans(spans)
                    .origRawSha256(sha)
                    .origDecodedSha256(sha)
                    .build());
          }
        };

    CodecRegistry codecs =
        CodecRegistry.builder().register(injective).addContributor(contributor).build();
    Path proj = tmp.getRoot().toPath().resolve("proj_spi");
    LiftResult lr =
        ProjectLifter.lift(
            romPath, proj, LiftOptions.builder().explicitProfile(profile).codecs(codecs).build());
    assertEquals(1, lr.atomCount());
    assertArrayEquals(
        raw,
        ProjectPacker.packToBytes(
                proj, PackOptions.builder().explicitProfile(profile).codecs(codecs).build())
            .bytes());

    breakEncode[0] = true;
    assertThrows(
        IllegalStateException.class,
        () ->
            ProjectPacker.packToBytes(
                proj, PackOptions.builder().explicitProfile(profile).codecs(codecs).build()));
  }


  private static int runCli(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    return KintsugiCli.run(
        args,
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  private static byte[] buildSyntheticHiRom(int size, String title) {
    byte[] rom = new byte[size];
    int base = RomImage.HIROM_HEADER_OFFSET;
    rom[0x8000] = 0x78; // SEI
    byte[] t = title.getBytes(StandardCharsets.US_ASCII);
    Arrays.fill(rom, base, base + 21, (byte) ' ');
    System.arraycopy(t, 0, rom, base, t.length);
    rom[base + 0x15] = 0x31;
    rom[base + 0x16] = 0x02;
    rom[base + 0x17] = (byte) Integer.numberOfTrailingZeros(size / 1024);
    rom[base + 0x18] = 0x03;
    rom[base + 0x19] = 0x01;
    rom[base + 0x1A] = 0x33;
    rom[base + 0x3D] = (byte) 0x80; // reset = $8000
    RomChecksumUtil.updateChecksum(rom, base);
    return rom;
  }

  /**
   * Synthetic non-injective codec whose {@code encode} XORs bytes (intentionally different from
   * raw) so tests prove clean atoms bypass {@code encode} via raw passthrough.
   */
  private static final class MockNonInjectiveCodec implements RegionCodec {
    @Override
    public String id() {
      return "mock_non_injective";
    }

    @Override
    public boolean isInjective() {
      return false;
    }

    @Override
    public void lift(RegionDef region, LiftContext ctx) throws IOException {
      byte[] raw = ctx.sliceRom(region.offset(), region.length());
      byte[] decoded = new byte[raw.length];
      for (int i = 0; i < raw.length; i++) {
        decoded[i] = (byte) (raw[i] ^ 0x5A);
      }
      String rel = "decoded/" + region.id() + ".dat";
      ctx.writeFile(rel, decoded);
      ctx.putRawBlob(region.id(), raw);
      ctx.addAtom(
          Atom.builder(region.id(), region.kind())
              .contentRef(rel)
              .codec(id())
              .singleSpan(Span.of(region.offset(), region.length(), region.busView()))
              .origRawSha256(Hashes.sha256Hex(raw))
              .origDecodedSha256(Hashes.sha256Hex(decoded))
              .rawBlobRef(region.id())
              .pinned(true)
              .relocatable(Relocatability.FALSE)
              .allowedPools(region.pools())
              .crossing(CrossingPolicy.NO_HALF_BANK)
              .build());
    }

    @Override
    public String canonicalDecodedSha256(Atom atom, PackContext ctx) throws IOException {
      return Hashes.sha256Hex(ctx.readFile(atom.contentRef()));
    }

    @Override
    public byte[] encode(Atom atom, PackContext ctx) throws IOException {
      // Deliberately differs from original raw bytes by XORing with 0xA5 instead of 0x5A.
      byte[] decoded = ctx.readFile(atom.contentRef());
      byte[] out = new byte[decoded.length];
      for (int i = 0; i < decoded.length; i++) {
        out[i] = (byte) (decoded[i] ^ 0xA5);
      }
      return out;
    }
  }
}
