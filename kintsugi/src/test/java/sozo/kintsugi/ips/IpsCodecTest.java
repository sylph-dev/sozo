package sozo.kintsugi.ips;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class IpsCodecTest {
  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void emptyAndIdenticalRoundTrip() {
    byte[] emptyPatch = IpsCodec.encode(new byte[0], new byte[0]);
    assertArrayEquals("PATCHEOF".getBytes(StandardCharsets.US_ASCII), emptyPatch);
    assertArrayEquals(new byte[0], IpsCodec.apply(new byte[0], emptyPatch));
    IpsHeader h = IpsCodec.inspect(emptyPatch);
    assertEquals(0, h.totalHunks());
    assertEquals(0, h.minTargetSize());
    assertFalse(h.hasTruncation());

    byte[] src = {1, 2, 3, 4, 5, 6, 7, 8};
    byte[] idPatch = IpsCodec.encode(src, src.clone());
    assertArrayEquals("PATCHEOF".getBytes(StandardCharsets.US_ASCII), idPatch);
    assertArrayEquals(src, IpsCodec.apply(src, idPatch));
  }

  @Test
  public void literalRleGrowAndTruncate() {
    byte[] src = new byte[128];
    byte[] dst = src.clone();
    dst[3] = 0x11;
    dst[4] = 0x22;
    Arrays.fill(dst, 20, 60, (byte) 0x7A); // RLE run of 40 bytes

    byte[] patch = IpsCodec.encode(src, dst);
    IpsHeader h = IpsCodec.inspect(patch);
    assertTrue("Expected at least one RLE hunk", h.rleHunks() >= 1);
    assertTrue("Expected compact patch with RLE", patch.length < 30);
    assertFalse(h.hasTruncation());
    assertArrayEquals(dst, IpsCodec.apply(src, patch));
    // Determinism
    assertArrayEquals(patch, IpsCodec.encode(src, dst));

    // Grow with trailing zeros
    byte[] grown = new byte[256];
    Arrays.fill(grown, 128, 132, (byte) 0x55);
    byte[] growPatch = IpsCodec.encode(src, grown);
    assertArrayEquals(grown, IpsCodec.apply(src, growPatch));

    // Shrink with 3-byte truncation suffix
    byte[] shrunk = Arrays.copyOf(dst, 40);
    byte[] shrinkPatch = IpsCodec.encode(src, shrunk);
    IpsHeader sh = IpsCodec.inspect(shrinkPatch);
    assertTrue(sh.hasTruncation());
    assertEquals(40, sh.truncateSize());
    assertArrayEquals(shrunk, IpsCodec.apply(src, shrinkPatch));

    // Truncate to zero
    byte[] zeroPatch = IpsCodec.encode(src, new byte[0]);
    assertArrayEquals(new byte[0], IpsCodec.apply(src, zeroPatch));
  }

  @Test
  public void handlesEofOffsetCollision0x454F46() {
    int eof = IpsCodec.EOF_OFFSET;
    byte[] src = new byte[eof + 70_000];
    src[eof - 1] = 0x33;

    // 1. Single-byte literal starting exactly at 0x454F46
    byte[] dst1 = src.clone();
    dst1[eof] = (byte) 0x99;
    byte[] p1 = IpsCodec.encode(src, dst1);
    assertArrayEquals(dst1, IpsCodec.apply(src, p1));

    // 2. Literal of length 65535 starting exactly at 0x454F46 (forces split after backing up 1 byte)
    byte[] dst2 = src.clone();
    for (int i = 0; i < 65_535; i++) {
      dst2[eof + i] = (byte) ((i * 7 + 1) & 0xFF);
    }
    byte[] p2 = IpsCodec.encode(src, dst2);
    assertArrayEquals(dst2, IpsCodec.apply(src, p2));

    // 3. RLE starting at 0x454F46 whose fill byte differs from byte at 0x454F45
    byte[] dst3 = src.clone();
    Arrays.fill(dst3, eof, eof + 32, (byte) 0x44);
    byte[] p3 = IpsCodec.encode(src, dst3);
    assertArrayEquals(dst3, IpsCodec.apply(src, p3));

    // 4. RLE starting at 0x454F46 whose fill byte matches byte at 0x454F45
    byte[] dst4 = src.clone();
    Arrays.fill(dst4, eof, eof + 32, (byte) 0x33);
    byte[] p4 = IpsCodec.encode(src, dst4);
    assertArrayEquals(dst4, IpsCodec.apply(src, p4));

    // 5. Trailing-zero growth ending exactly at 0x454F46 (target length 0x454F47)
    byte[] shortSrc = new byte[eof];
    shortSrc[eof - 1] = 0x2A;
    byte[] grown = new byte[eof + 1];
    grown[eof - 1] = 0x2A;
    byte[] p5 = IpsCodec.encode(shortSrc, grown);
    assertArrayEquals(grown, IpsCodec.apply(shortSrc, p5));
  }

  @Test
  public void handlesHunksLargerThan65535() {
    byte[] src = new byte[140_000];
    byte[] dst = new byte[140_000];
    Random rng = new Random(1337L);
    rng.nextBytes(dst);
    // Insert a > 65535 RLE run
    Arrays.fill(dst, 100, 75_000, (byte) 0xEE);
    byte[] patch = IpsCodec.encode(src, dst);
    IpsHeader h = IpsCodec.inspect(patch);
    assertTrue(h.rleHunks() >= 2);
    assertArrayEquals(dst, IpsCodec.apply(src, patch));
  }

  @Test
  public void rejectsMalformedAndOversizedPatches() {
    assertThrows(IpsException.class, () -> IpsCodec.inspect(new byte[4]));
    assertThrows(IpsException.class, () -> IpsCodec.inspect("NOPE!EOF".getBytes(StandardCharsets.US_ASCII)));
    assertThrows(IpsException.class, () -> IpsCodec.inspect("PATCH\0\0".getBytes(StandardCharsets.US_ASCII)));
    assertThrows(IpsException.class, () -> IpsCodec.inspect("PATCH\0\0\0".getBytes(StandardCharsets.US_ASCII)));
    // Truncated literal payload
    assertThrows(
        IpsException.class,
        () -> IpsCodec.inspect(new byte[] {'P', 'A', 'T', 'C', 'H', 0, 0, 0, 0, 4, 1, 2, 'E', 'O', 'F'}));
    // Zero RLE count
    assertThrows(
        IpsException.class,
        () -> IpsCodec.inspect(new byte[] {'P', 'A', 'T', 'C', 'H', 0, 0, 0, 0, 0, 0, 0, 0x7F, 'E', 'O', 'F'}));
    // Truncated RLE record
    assertThrows(
        IpsException.class,
        () -> IpsCodec.inspect(new byte[] {'P', 'A', 'T', 'C', 'H', 0, 0, 0, 0, 0, 0}));
    // Invalid trailing byte counts (1, 2, 4)
    assertThrows(IpsException.class, () -> IpsCodec.inspect("PATCHEOFx".getBytes(StandardCharsets.US_ASCII)));
    assertThrows(IpsException.class, () -> IpsCodec.inspect("PATCHEOFxy".getBytes(StandardCharsets.US_ASCII)));
    assertThrows(IpsException.class, () -> IpsCodec.inspect("PATCHEOFwxyz".getBytes(StandardCharsets.US_ASCII)));
    // Target size cap enforced without OOM
    byte[] hugeOffset = new byte[] {'P', 'A', 'T', 'C', 'H', (byte) 0xFF, 0, 0, 0, 0, 0, 10, 0x11, 'E', 'O', 'F'};
    assertThrows(IpsException.class, () -> IpsCodec.apply(new byte[16], hugeOffset, 1024));
    // Source larger than maxTargetBytes
    assertThrows(
        IpsException.class,
        () -> IpsCodec.apply(new byte[2048], "PATCHEOF".getBytes(StandardCharsets.US_ASCII), 1024));
    // Encode rejects > 16 MiB
    assertThrows(
        IpsException.class,
        () -> IpsCodec.encode(new byte[0], new byte[IpsCodec.MAX_ENCODE_SIZE + 1]));
  }

  @Test
  public void exportRomPatchStripsSmcHeader() throws Exception {
    byte[] baseBody = new byte[0x8000];
    baseBody[0x7FC0] = 'T';
    byte[] moddedBody = baseBody.clone();
    moddedBody[0x10] = 0x42;

    byte[] withHeader = new byte[512 + baseBody.length];
    System.arraycopy(baseBody, 0, withHeader, 512, baseBody.length);

    Path baseFile = temp.newFile("base.smc").toPath();
    Path modFile = temp.newFile("mod.sfc").toPath();
    Path ipsFile = temp.getRoot().toPath().resolve("out.ips");
    Files.write(baseFile, withHeader);
    Files.write(modFile, moddedBody);

    IpsHeader h = IpsCodec.exportRomPatch(baseFile, modFile, ipsFile);
    assertEquals(1, h.literalHunks());
    assertArrayEquals(moddedBody, IpsCodec.apply(baseBody, Files.readAllBytes(ipsFile)));
  }

  @Test
  public void seededFuzzRoundTrip() {
    Random rng = new Random(0x5020_1994L);
    for (int trial = 0; trial < 250; trial++) {
      int srcLen = rng.nextInt(4096);
      int dstLen = rng.nextInt(4096);
      byte[] src = new byte[srcLen];
      rng.nextBytes(src);
      byte[] dst = Arrays.copyOf(src, dstLen);

      int edits = rng.nextInt(25);
      for (int e = 0; e < edits && dstLen > 0; e++) {
        int pos = rng.nextInt(dstLen);
        int len = Math.min(dstLen - pos, 1 + rng.nextInt(80));
        if (rng.nextBoolean()) {
          Arrays.fill(dst, pos, pos + len, (byte) rng.nextInt(256));
        } else {
          for (int k = 0; k < len; k++) {
            dst[pos + k] = (byte) rng.nextInt(256);
          }
        }
      }
      if (dstLen > srcLen && rng.nextInt(4) == 0) {
        int tail = Math.min(dstLen, 1 + rng.nextInt(64));
        Arrays.fill(dst, dstLen - tail, dstLen, (byte) 0);
      }

      byte[] patch1 = IpsCodec.encode(src, dst);
      byte[] patch2 = IpsCodec.encode(src, dst);
      assertArrayEquals("Determinism failed on trial " + trial, patch1, patch2);
      IpsCodec.inspect(patch1);
      byte[] rebuilt = IpsCodec.apply(src, patch1, 4096);
      assertArrayEquals("Round-trip failed on trial " + trial, dst, rebuilt);
    }
  }
}
