package sozo.kintsugi.bps;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.pack.RomChecksumUtil;

/** Unit and optional ROM-backed tests for {@link BpsCodec}. */
public final class BpsCodecTest {

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void emptyAndTinyRoundTrips() {
    byte[] empty = new byte[0];
    byte[] pEmpty = BpsCodec.encode(empty, empty);
    assertArrayEquals(empty, BpsCodec.apply(empty, pEmpty));
    BpsHeader hEmpty = BpsCodec.inspect(pEmpty);
    assertEquals(0L, hEmpty.sourceSize());
    assertEquals(0L, hEmpty.targetSize());
    assertEquals("", hEmpty.metadata());

    byte[] oneA = new byte[] {0x42};
    byte[] oneB = new byte[] {(byte) 0x99};
    assertArrayEquals(oneB, BpsCodec.apply(oneA, BpsCodec.encode(oneA, oneB)));
    assertArrayEquals(oneA, BpsCodec.apply(empty, BpsCodec.encode(empty, oneA)));
    assertArrayEquals(empty, BpsCodec.apply(oneA, BpsCodec.encode(oneA, empty)));

    byte[] smallA = new byte[] {1, 2, 3, 4, 5, 6, 7};
    byte[] smallB = new byte[] {1, 2, 9, 4, 5, 6, 7};
    assertArrayEquals(smallB, BpsCodec.apply(smallA, BpsCodec.encode(smallA, smallB)));
  }

  @Test
  public void identicalDataProducesTinySourceReadPatch() {
    byte[] data = randomBytes(16_384, 101L);
    byte[] patch = BpsCodec.encode(data, data);
    assertTrue("Expected compact patch for identical buffers, got " + patch.length, patch.length < 32);
    BpsHeader h = BpsCodec.inspect(patch);
    assertEquals(1, h.sourceReadOps());
    assertEquals(0, h.targetReadOps());
    assertEquals(0, h.sourceCopyOps());
    assertEquals(0, h.targetCopyOps());
    assertArrayEquals(data, BpsCodec.apply(data, patch));
    // Determinism
    assertArrayEquals(patch, BpsCodec.encode(data, data));
  }

  @Test
  public void varintBoundarySizes() {
    int[] sizes = new int[] {0, 1, 127, 128, 129, 16_383, 16_384, 16_512};
    for (int sz : sizes) {
      byte[] src = randomBytes(sz, 1000L + sz);
      byte[] dst = src.clone();
      if (sz > 0) {
        dst[0] ^= 0x55;
        dst[sz - 1] ^= 0x33;
      }
      byte[] patch = BpsCodec.encode(src, dst);
      assertArrayEquals("Failed at size " + sz, dst, BpsCodec.apply(src, patch));
      BpsHeader h = BpsCodec.inspect(patch);
      assertEquals(sz, h.sourceSize());
      assertEquals(sz, h.targetSize());
    }
  }

  @Test
  public void fourMiBVarintBoundary() {
    int size = 0x400000;
    byte[] src = new byte[size];
    Arrays.fill(src, (byte) 0x11);
    byte[] dst = src.clone();
    dst[0x3FFFFF] = 0x22;
    byte[] patch = BpsCodec.encode(src, dst);
    assertTrue("Expected tiny 4 MiB patch, got " + patch.length, patch.length < 64);
    assertArrayEquals(dst, BpsCodec.apply(src, patch));
    BpsHeader h = BpsCodec.inspect(patch);
    assertEquals(size, h.sourceSize());
    assertEquals(size, h.targetSize());
  }

  @Test
  public void shifted256KiBUsesSourceCopyAndStaysTiny() {
    int len = 256 * 1024;
    byte[] src = randomBytes(len, 2026L);
    byte[] dst = new byte[len + 137];
    // Insert 137 fresh bytes at the start, then shift the entire source forward.
    byte[] prefix = randomBytes(137, 999L);
    System.arraycopy(prefix, 0, dst, 0, prefix.length);
    System.arraycopy(src, 0, dst, prefix.length, src.length);

    byte[] patch = BpsCodec.encode(src, dst);
    BpsHeader h = BpsCodec.inspect(patch);
    assertTrue("Expected SourceCopy op for shifted data", h.sourceCopyOps() >= 1);
    assertTrue("Expected tiny patch (< 2 KiB), got " + patch.length, patch.length < 2048);
    assertArrayEquals(dst, BpsCodec.apply(src, patch));
  }

  @Test
  public void expandedTwoToFourMiBAndShrunkRoundTrips() {
    byte[] twoM = randomBytes(2 * 1024 * 1024, 77L);
    byte[] fourM = new byte[4 * 1024 * 1024];
    System.arraycopy(twoM, 0, fourM, 0, twoM.length);
    Arrays.fill(fourM, twoM.length, fourM.length, (byte) 0xFF);
    fourM[0x200000] = 0x12;
    fourM[0x200001] = 0x34;

    byte[] patch = BpsCodec.encode(twoM, fourM);
    BpsHeader h = BpsCodec.inspect(patch);
    assertTrue("Expected RLE TargetCopy for 2 MiB 0xFF tail", h.targetCopyOps() >= 1);
    assertTrue("Expected tiny 2->4 MiB patch (< 256 B), got " + patch.length, patch.length < 256);
    assertArrayEquals(fourM, BpsCodec.apply(twoM, patch));

    // Shrink 4 MiB -> 2 MiB
    byte[] shrinkPatch = BpsCodec.encode(fourM, twoM);
    assertTrue("Expected tiny shrink patch, got " + shrinkPatch.length, shrinkPatch.length < 64);
    assertArrayEquals(twoM, BpsCodec.apply(fourM, shrinkPatch));
  }

  @Test
  public void rleTargetCopyRoundTrip() {
    byte[] src = new byte[64];
    byte[] dst = new byte[8192];
    for (int i = 0; i < dst.length; i++) {
      dst[i] = (byte) (i < 4096 ? 0xAA : 0x55);
    }
    byte[] patch = BpsCodec.encode(src, dst);
    BpsHeader h = BpsCodec.inspect(patch);
    assertTrue("Expected TargetCopy ops for constant runs", h.targetCopyOps() >= 2);
    assertTrue("Expected compact RLE patch, got " + patch.length, patch.length < 128);
    assertArrayEquals(dst, BpsCodec.apply(src, patch));
  }

  @Test
  public void utf8MetadataRoundTrip() {
    byte[] src = "hello world".getBytes(StandardCharsets.UTF_8);
    byte[] dst = "hello kintsugi!".getBytes(StandardCharsets.UTF_8);
    String meta = "{\"title\":\"Kintsugi \u00e9dition \u2014 v1\",\"version\":\"1.0\"}";
    byte[] patch = BpsCodec.encode(src, dst, meta);
    BpsHeader h = BpsCodec.inspect(patch);
    assertEquals(meta, h.metadata());
    assertArrayEquals(dst, BpsCodec.apply(src, patch));
  }

  @Test
  public void rejectsCorruptPatchWrongSourceAndTruncation() {
    byte[] src = randomBytes(1024, 5L);
    byte[] dst = src.clone();
    dst[100] ^= 0x7F;
    byte[] patch = BpsCodec.encode(src, dst);

    // Corrupted patch byte (fails patch CRC)
    byte[] badPatch = patch.clone();
    badPatch[5] ^= 0x01;
    expectBpsFailure(() -> BpsCodec.inspect(badPatch), "corrupted patch");
    expectBpsFailure(() -> BpsCodec.apply(src, badPatch), "corrupted patch apply");

    // Corrupted magic
    byte[] badMagic = patch.clone();
    badMagic[0] = 'X';
    expectBpsFailure(() -> BpsCodec.inspect(badMagic), "bad magic");

    // Wrong source CRC (same length)
    byte[] wrongSrc = src.clone();
    wrongSrc[500] ^= 0x01;
    expectBpsFailure(() -> BpsCodec.apply(wrongSrc, patch), "wrong source CRC");

    // Wrong source size
    byte[] shortSrc = Arrays.copyOf(src, src.length - 1);
    expectBpsFailure(() -> BpsCodec.apply(shortSrc, patch), "wrong source size");

    // Truncated patch
    byte[] trunc = Arrays.copyOf(patch, patch.length - 4);
    expectBpsFailure(() -> BpsCodec.inspect(trunc), "truncated patch");
    expectBpsFailure(() -> BpsCodec.inspect(new byte[] {'B', 'P', 'S', '1'}), "tiny truncated");
  }

  @Test
  public void exportRomPatchStripsCopierHeader() throws Exception {
    byte[] base = randomBytes(0x10000, 33L);
    RomChecksumUtil.updateChecksum(base, 0x007FC0);
    byte[] mod = base.clone();
    mod[0x1234] ^= (byte) 0xFF;
    RomChecksumUtil.updateChecksum(mod, 0x007FC0);

    byte[] baseWithSmc = new byte[512 + base.length];
    System.arraycopy(base, 0, baseWithSmc, 512, base.length);
    Path basePath = tmp.newFile("base.smc").toPath();
    Path modPath = tmp.newFile("mod.sfc").toPath();
    Path bpsPath = tmp.getRoot().toPath().resolve("out.bps");
    Files.write(basePath, baseWithSmc);
    Files.write(modPath, mod);

    BpsHeader h = BpsCodec.exportRomPatch(basePath, modPath, bpsPath, "meta");
    assertEquals(base.length, h.sourceSize());
    assertEquals(mod.length, h.targetSize());
    byte[] patch = Files.readAllBytes(bpsPath);
    assertArrayEquals(mod, BpsCodec.apply(base, patch));
  }


  private static void expectBpsFailure(Runnable r, String label) {
    try {
      r.run();
      fail("Expected BpsException for " + label);
    } catch (BpsException expected) {
      // expected
    }
  }

  private static byte[] randomBytes(int len, long seed) {
    byte[] out = new byte[len];
    new Random(seed).nextBytes(out);
    return out;
  }
}
