package sozo.kintsugi.bundle;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.codec.audio.BrrCodec;
import sozo.kintsugi.codec.audio.BrrCodec.BrrChain;
import sozo.kintsugi.codec.audio.BrrCodec.BrrSample;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.json.JsonObject;

/** Unit tests for the standalone M5 {@code .kgb} container and binary chunk codecs. */
public final class KgbBundleTest {
  private static final String SAMPLE_SHA_HEX =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void roundTripDeterminismAlignmentAndReaderModeParity() throws IOException {
    byte[] romSha = KgbConstants.decodeSha256Hex(SAMPLE_SHA_HEX);
    long profileHash =
        KgbConstants.computeProfileHash(
            "0.1.0", "example-us-1.0", "0.1.0", SAMPLE_SHA_HEX, Arrays.asList("mod_b", "mod_a"));
    long profileHashReordered =
        KgbConstants.computeProfileHash(
            "0.1.0", "example-us-1.0", "0.1.0", SAMPLE_SHA_HEX, Arrays.asList("mod_a", "mod_b"));
    assertEquals(profileHash, profileHashReordered);
    assertNotEquals(
        profileHash,
        KgbConstants.computeProfileHash(
            "0.1.0", "example-us-1.0", "0.1.0", SAMPLE_SHA_HEX, Collections.emptyList()));

    byte[] oddPayload = new byte[] {1, 2, 3};
    byte[] emptyPayload = new byte[0];
    byte[] extPayload = "custom-chunk-payload".getBytes(StandardCharsets.UTF_8);
    // Non-ASCII UTF-8 keys: U+00E9 (0xC3 0xA9) vs U+FF01 (0xEF 0xBC 0x81) vs U+1F600 (0xF0 0x9F 0x98 0x80)
    String keyEmoji = "ext/test/a_\uD83D\uDE00";
    String keyFullwidth = "ext/test/a_\uFF01";

    byte[] bytesA =
        KgbWriter.builder()
            .romSha256(romSha)
            .profileHash(profileHash)
            .formatMinor(2)
            .put(keyEmoji, new byte[] {9, 8, 7, 6, 5})
            .put(KgbConstants.CHUNK_AUDIO_DRIVER, oddPayload)
            .put("meta/empty.bin", emptyPayload)
            .putJson(
                KgbConstants.CHUNK_MANIFEST,
                JsonObject.builder().put("b", 2).put("a", 1).build())
            .putExt("example-us-1.0", "custom/table.bin", extPayload)
            .put(keyFullwidth, new byte[] {42})
            .toBytes();

    Map<String, byte[]> reversed = new LinkedHashMap<>();
    reversed.put(keyFullwidth, new byte[] {42});
    reversed.put(KgbConstants.extKey("example-us-1.0", "custom/table.bin"), extPayload);
    reversed.put(KgbConstants.CHUNK_MANIFEST, "{\"a\":1,\"b\":2}".getBytes(StandardCharsets.UTF_8));
    reversed.put("meta/empty.bin", emptyPayload);
    reversed.put(KgbConstants.CHUNK_AUDIO_DRIVER, oddPayload);
    reversed.put(keyEmoji, new byte[] {9, 8, 7, 6, 5});

    Path outPath = tmp.getRoot().toPath().resolve("bundle/test.kgb");
    KgbHeader writtenHdr = KgbWriter.write(outPath, romSha, profileHash, 2, reversed);
    byte[] bytesB = Files.readAllBytes(outPath);
    assertArrayEquals("KGB output must be independent of insertion order", bytesA, bytesB);

    // Also verify overwriting an existing file atomically leaves no .tmp files behind.
    KgbWriter.write(outPath, romSha, profileHash, 2, reversed);
    try (var stream = Files.list(outPath.getParent())) {
      assertEquals(1L, stream.count());
    }

    try (KgbReader fc = KgbReader.open(outPath);
        KgbReader mmap = KgbReader.openMapped(outPath);
        KgbReader mem = KgbReader.fromBytes(bytesA)) {
      for (KgbReader r : Arrays.asList(fc, mmap, mem)) {
        assertEquals(writtenHdr, r.header());
        assertEquals(0, r.header().formatMajor());
        assertEquals(2, r.header().formatMinor());
        assertEquals(0, r.header().flags());
        assertFalse(r.header().hasAnyCompressedChunk());
        assertEquals(SAMPLE_SHA_HEX, r.header().romSha256Hex());
        assertEquals(profileHash, r.header().profileHash());
        assertEquals(KgbConstants.DIR_OFFSET, r.header().dirOffset());
        assertEquals(bytesA.length, r.header().fileByteLen());
        assertEquals(6, r.entryCount());
        assertTrue(r.contains(KgbConstants.CHUNK_MANIFEST));
        assertFalse(r.contains("no/such/chunk"));
        assertNull(r.find("no/such/chunk"));

        // Verify unsigned UTF-8 ordering: U+FF01 (0xEF...) precedes U+1F600 (0xF0...), even though
        // in UTF-16 code units surrogate 0xD83D precedes 0xFF01.
        List<KgbEntry> entries = r.entries();
        int idxFw = -1;
        int idxEm = -1;
        for (int i = 0; i < entries.size(); i++) {
          KgbEntry e = entries.get(i);
          assertEquals("Entry must be 8-byte aligned: " + e.key(), 0, e.dataOffset() & 7);
          assertEquals(e.rawLength(), e.storedLength());
          assertFalse(e.isCompressed());
          if (keyFullwidth.equals(e.key())) {
            idxFw = i;
          } else if (keyEmoji.equals(e.key())) {
            idxEm = i;
          }
        }
        assertTrue("Expected U+FF01 before U+1F600 in unsigned UTF-8 order", idxFw < idxEm);
        assertTrue(r.find(KgbConstants.extKey("example-us-1.0", "custom/table.bin")).isExtension());
        assertFalse(r.find(KgbConstants.CHUNK_MANIFEST).isExtension());

        assertArrayEquals(oddPayload, r.readChunk(KgbConstants.CHUNK_AUDIO_DRIVER));
        assertArrayEquals(emptyPayload, r.readChunk("meta/empty.bin"));
        assertArrayEquals(extPayload, r.readChunk("ext/example-us-1.0/custom/table.bin"));
        assertArrayEquals(
            "chunk".getBytes(StandardCharsets.UTF_8),
            r.readChunkRange("ext/example-us-1.0/custom/table.bin", 7, 5));

        ByteBuffer bb = r.readChunkBuffer("ext/example-us-1.0/custom/table.bin");
        assertTrue(bb.isReadOnly());
        byte[] fromBb = new byte[bb.remaining()];
        bb.get(fromBb);
        assertArrayEquals(extPayload, fromBb);

        r.verifyChunk(KgbConstants.CHUNK_MANIFEST);
        r.verifyFullFileCrc32();
      }
    }
  }

  @Test
  public void emptyBundleIsExact80Bytes() throws IOException {
    byte[] raw =
        KgbWriter.builder().romSha256Hex(SAMPLE_SHA_HEX).profileHash(123L).toBytes();
    assertEquals(KgbConstants.HEADER_BYTES, raw.length);
    try (KgbReader r = KgbReader.fromBytes(raw)) {
      assertEquals(0, r.entryCount());
      assertEquals(0, r.header().dirByteLen());
      assertEquals(80, r.header().fileByteLen());
      r.verifyFullFileCrc32();
    }
  }

  @Test
  public void writerRejectsInvalidKeysDuplicatesAndBadMetadata() {
    assertThrows(
        IllegalArgumentException.class,
        () -> KgbWriter.builder().romSha256Hex(SAMPLE_SHA_HEX).put("", new byte[1]));
    assertThrows(
        IllegalArgumentException.class,
        () -> KgbWriter.builder().romSha256Hex(SAMPLE_SHA_HEX).put("/abs", new byte[1]));
    assertThrows(
        IllegalArgumentException.class,
        () -> KgbWriter.builder().romSha256Hex(SAMPLE_SHA_HEX).put("a/../b", new byte[1]));
    assertThrows(
        IllegalArgumentException.class,
        () -> KgbWriter.builder().romSha256Hex(SAMPLE_SHA_HEX).put("a\\b", new byte[1]));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            KgbWriter.builder()
                .romSha256Hex(SAMPLE_SHA_HEX)
                .put("a/b", new byte[1])
                .put("a/b", new byte[2]));
    assertThrows(
        IllegalArgumentException.class,
        () -> KgbConstants.extKey("bad/ns", "x"));
    assertThrows(
        IllegalArgumentException.class,
        () -> KgbWriter.builder().romSha256(new byte[31]));
    assertThrows(
        IllegalStateException.class,
        () -> KgbWriter.builder().toBytes());
  }

  @Test
  public void readerFailsClosedOnCorruptionAndMalformedContainers() throws IOException {
    byte[] valid =
        KgbWriter.builder()
            .romSha256Hex(SAMPLE_SHA_HEX)
            .put("a", new byte[] {1, 2, 3}) // 1-byte key + 3-byte payload -> leaves both dir & chunk pad!
            .put("b", new byte[] {4, 5, 6, 7})
            .toBytes();

    // Bad magic.
    byte[] badMagic = valid.clone();
    badMagic[0] = 'X';
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badMagic));

    // Unsupported format_major.
    byte[] badMajor = valid.clone();
    KgbConstants.putU16Le(badMajor, KgbConstants.OFF_FORMAT_MAJOR, 1);
    recomputeCrcs(badMajor);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badMajor));

    // Unknown header flag bit.
    byte[] badFlags = valid.clone();
    KgbConstants.putU32Le(badFlags, KgbConstants.OFF_FLAGS, 0x02);
    recomputeCrcs(badFlags);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badFlags));

    // Corrupt directory CRC-32.
    byte[] badDirCrc = valid.clone();
    badDirCrc[KgbConstants.DIR_OFFSET] ^= 0x01;
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badDirCrc));

    // Non-zero directory padding byte (even with valid CRCs).
    int dirByteLen = KgbConstants.readU32Le(valid, KgbConstants.OFF_DIR_BYTE_LEN);
    int dirPadPos = KgbConstants.DIR_OFFSET + dirByteLen;
    assertTrue("Expected non-zero dir padding", (dirPadPos & 7) != 0);
    byte[] badDirPad = valid.clone();
    badDirPad[dirPadPos] = 0x55;
    recomputeCrcs(badDirPad);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badDirPad));

    // Non-zero inter-chunk padding byte caught by verifyFullFileCrc32 (even with valid file_crc32).
    int chunkAOff = KgbConstants.readU32Le(valid, KgbConstants.DIR_OFFSET + 0x08);
    byte[] badChunkPad = valid.clone();
    badChunkPad[chunkAOff + 3] = 0x77;
    recomputeCrcs(badChunkPad);
    try (KgbReader r = KgbReader.fromBytes(badChunkPad)) {
      assertThrows(IOException.class, r::verifyFullFileCrc32);
    }

    // Corrupt chunk payload: open succeeds lazily, readChunk and verifyFullFileCrc32 fail.
    byte[] badPayload = valid.clone();
    badPayload[chunkAOff] ^= 0xFF;
    try (KgbReader r = KgbReader.fromBytes(badPayload)) {
      assertThrows(IOException.class, () -> r.readChunk("a"));
      assertThrows(IOException.class, () -> r.readChunkBuffer("a"));
      assertThrows(IOException.class, r::verifyFullFileCrc32);
      // Untouched sibling chunk still reads cleanly.
      assertArrayEquals(new byte[] {4, 5, 6, 7}, r.readChunk("b"));
    }

    // Unsorted directory keys ("b" before "a", with valid CRCs).
    byte[] unsorted = valid.clone();
    byte[] rec0 = Arrays.copyOfRange(unsorted, 80, 108);
    byte[] rec1 = Arrays.copyOfRange(unsorted, 108, 136);
    System.arraycopy(rec1, 0, unsorted, 80, 28);
    System.arraycopy(rec0, 0, unsorted, 108, 28);
    recomputeCrcs(unsorted);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(unsorted));

    // Duplicate directory keys ("a" twice, with valid CRCs).
    byte[] dup = valid.clone();
    System.arraycopy(rec0, 0, dup, 108, 28);
    recomputeCrcs(dup);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(dup));

    // Uncompressed entry with stored_len != raw_len.
    byte[] badLen = valid.clone();
    KgbConstants.putU32Le(badLen, 80 + 0x10, 99);
    recomputeCrcs(badLen);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badLen));

    // Compressed entry: opens when header bit matches, readChunk fails closed in v0.
    byte[] compressed = valid.clone();
    KgbConstants.putU32Le(compressed, KgbConstants.OFF_FLAGS, KgbConstants.FLAG_ANY_CHUNK_COMPRESSED);
    KgbConstants.putU32Le(compressed, 80 + 0x14, KgbConstants.ENTRY_FLAG_COMPRESSED);
    KgbConstants.putU32Le(compressed, 80 + 0x10, 99);
    recomputeCrcs(compressed);
    try (KgbReader r = KgbReader.fromBytes(compressed)) {
      assertTrue(r.header().hasAnyCompressedChunk());
      assertTrue(r.find("a").isCompressed());
      assertThrows(IOException.class, () -> r.readChunk("a"));
    }

    // Compressed entry without matching header flag fails open.
    byte[] mismatchFlag = compressed.clone();
    KgbConstants.putU32Le(mismatchFlag, KgbConstants.OFF_FLAGS, 0);
    recomputeCrcs(mismatchFlag);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(mismatchFlag));

    // Unaligned data_off, overlapping payloads, dir_offset != 80, invalid UTF-8 key, file_byte_len mismatch.
    byte[] unaligned = valid.clone();
    KgbConstants.putU32Le(unaligned, 80 + 0x08, chunkAOff + 1);
    recomputeCrcs(unaligned);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(unaligned));

    byte[] overlap = valid.clone();
    KgbConstants.putU32Le(overlap, 108 + 0x08, chunkAOff);
    recomputeCrcs(overlap);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(overlap));

    byte[] badDirOff = valid.clone();
    KgbConstants.putU32Le(badDirOff, KgbConstants.OFF_DIR_OFFSET, 88);
    recomputeCrcs(badDirOff);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badDirOff));

    byte[] badUtf8 = valid.clone();
    badUtf8[80 + 56] = (byte) 0xFF; // first key byte in key pool
    recomputeCrcs(badUtf8);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badUtf8));

    byte[] badFileLen = valid.clone();
    KgbConstants.putU32Le(badFileLen, KgbConstants.OFF_FILE_BYTE_LEN, valid.length - 1);
    recomputeCrcs(badFileLen);
    assertThrows(IOException.class, () -> KgbReader.fromBytes(badFileLen));

    assertThrows(IOException.class, () -> KgbReader.fromBytes(new byte[79]));
    try (KgbReader r = KgbReader.fromBytes(valid)) {
      assertThrows(IndexOutOfBoundsException.class, () -> r.readChunkRange("a", 0, Integer.MAX_VALUE));
    }
  }

  @Test
  public void stringPoolRoundTripUnsignedSortAndCollisionCheck() {
    // Empty pool.
    byte[] empty = StringPoolCodec.encode(Collections.emptyMap());
    assertEquals(8, empty.length);
    StringPoolCodec.Pool emptyPool = StringPoolCodec.parse(empty);
    assertEquals(0, emptyPool.size());
    assertNull(emptyPool.lookup("str.missing"));

    Map<String, String> map = new LinkedHashMap<>();
    map.put("str.greeting", "Hello, world!");
    map.put("str.empty", "");
    map.put("str.unicode", "Caf\u00e9 \u2605 \uD83D\uDE80");
    byte[] encoded = StringPoolCodec.encode(map);
    StringPoolCodec.Pool pool = StringPoolCodec.parse(encoded);
    assertEquals(3, pool.size());
    assertEquals("Hello, world!", pool.lookup("str.greeting"));
    assertEquals("", pool.lookup("str.empty"));
    assertEquals("Caf\u00e9 \u2605 \uD83D\uDE80", pool.lookup("str.unicode"));
    assertEquals("Hello, world!", pool.lookup(StringPoolCodec.symHash("str.greeting")));
    assertTrue(pool.contains("str.empty"));
    assertFalse(pool.contains("str.nope"));

    // Unsigned sort check across signed long sign boundary (0x7FFF... < 0x8000... < 0xFFFF...).
    List<StringPoolCodec.HashedString> boundary =
        Arrays.asList(
            new StringPoolCodec.HashedString("max", -1L, "max".getBytes(StandardCharsets.UTF_8)),
            new StringPoolCodec.HashedString("zero", 0L, "zero".getBytes(StandardCharsets.UTF_8)),
            new StringPoolCodec.HashedString(
                "hi", 0x8000000000000000L, "hi".getBytes(StandardCharsets.UTF_8)),
            new StringPoolCodec.HashedString(
                "lo", 0x7FFFFFFFFFFFFFFFL, "lo".getBytes(StandardCharsets.UTF_8)));
    StringPoolCodec.Pool bp = StringPoolCodec.parse(StringPoolCodec.encodeItems(boundary));
    assertEquals(0L, bp.symHashAt(0));
    assertEquals(0x7FFFFFFFFFFFFFFFL, bp.symHashAt(1));
    assertEquals(0x8000000000000000L, bp.symHashAt(2));
    assertEquals(-1L, bp.symHashAt(3));
    assertEquals("hi", bp.lookup(0x8000000000000000L));
    assertEquals("max", bp.lookup(-1L));

    // Collision fails closed.
    List<StringPoolCodec.HashedString> colliding =
        Arrays.asList(
            new StringPoolCodec.HashedString("a", 0x1234L, new byte[] {'x'}),
            new StringPoolCodec.HashedString("b", 0x1234L, new byte[] {'y'}));
    assertThrows(IllegalArgumentException.class, () -> StringPoolCodec.encodeItems(colliding));

    // Unsorted / nonzero reserved rejected on parse.
    byte[] badRes = encoded.clone();
    badRes[4] = 1;
    assertThrows(IllegalArgumentException.class, () -> StringPoolCodec.parse(badRes));
  }

  @Test
  public void brrRuntimeCodecMatchesBrrCodecAndValidates() {
    byte[] s0 = new byte[18];
    s0[9] = 0x03; // end + loop
    byte[] s1 = new byte[9];
    s1[0] = 0x01; // end only
    BrrChain chain =
        new BrrChain(
            0xC5,
            0x0000,
            Arrays.asList(
                new BrrSample(0, "brr.sample_00", s0, true, true, Collections.emptyList()),
                new BrrSample(1, "brr.sample_01", s1, false, true, Collections.emptyList())));
    byte[] fromChain = BrrRuntimeCodec.encode(chain);
    byte[] fromList = BrrRuntimeCodec.encode(Arrays.asList(s0, s1));
    assertArrayEquals(fromChain, fromList);

    BrrRuntimeCodec.Bank bank = BrrRuntimeCodec.parse(fromChain);
    assertEquals(2, bank.count());
    assertTrue(bank.entry(0).isLooped());
    assertFalse(bank.entry(1).isLooped());
    assertArrayEquals(s0, bank.sampleBytes(0));
    assertArrayEquals(s1, bank.sampleBytes(1));

    // Rejects non-multiple-of-9 payload and corrupt length.
    assertThrows(
        IllegalArgumentException.class,
        () -> BrrRuntimeCodec.encode(Collections.singletonList(new byte[10])));
    byte[] bad = fromChain.clone();
    KgbConstants.putU32Le(bad, 8 + 4, 10);
    assertThrows(IllegalArgumentException.class, () -> BrrRuntimeCodec.parse(bad));
  }



  private static ByteBuffer wrapWithGuard(byte[] payload) {
    byte[] padded = new byte[payload.length + 10];
    Arrays.fill(padded, (byte) 0xAA);
    System.arraycopy(payload, 0, padded, 4, payload.length);
    return ByteBuffer.wrap(padded, 4, payload.length);
  }

  private static void recomputeCrcs(byte[] kgb) {
    int dirLen = KgbConstants.readU32Le(kgb, KgbConstants.OFF_DIR_BYTE_LEN);
    int dirCrc = Hashes.crc32(kgb, KgbConstants.DIR_OFFSET, dirLen);
    KgbConstants.putU32Le(kgb, KgbConstants.OFF_DIR_CRC32, dirCrc);
    KgbConstants.putU32Le(kgb, KgbConstants.OFF_FILE_CRC32, 0);
    CRC32 crc = new CRC32();
    crc.update(kgb, 0, kgb.length);
    KgbConstants.putU32Le(kgb, KgbConstants.OFF_FILE_CRC32, (int) crc.getValue());
  }
}
