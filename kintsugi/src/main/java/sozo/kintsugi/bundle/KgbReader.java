package sozo.kintsugi.bundle;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.CRC32;
import sozo.kintsugi.ir.Hashes;

/**
 * Fail-closed reader for Lifted Format v0 {@code .kgb} runtime bundles ({@code
 * 00-format-recommendation.md} §3.6).
 *
 * <p>Uses thread-safe {@link FileChannel#read(ByteBuffer, long)} positional reads by default ({@link
 * #open(Path)}), with optional {@link #openMapped(Path)} ({@code FileChannel.MapMode.READ_ONLY})
 * and {@link #fromBytes(byte[])} views. On open, verifies the 80-byte header, directory CRC-32,
 * directory {@code 0x00} alignment padding, strict UTF-8 sorted/unique keys, 8-byte payload
 * alignment, and non-overlapping payload bounds without reading chunk payloads. Individual chunk
 * CRC-32s are verified lazily on {@link #readChunk(String)}; call {@link #verifyFullFileCrc32()} to
 * validate the entire file and all inter-chunk padding bytes.
 */
public final class KgbReader implements Closeable {
  private final FileChannel channel;
  private final ByteBuffer backingBuffer;
  private final KgbHeader header;
  private final List<KgbEntry> entries;
  private final Map<String, Integer> keyToIndex;
  private final boolean[] verifiedChunks;

  private KgbReader(
      FileChannel channel,
      ByteBuffer backingBuffer,
      KgbHeader header,
      List<KgbEntry> entries,
      Map<String, Integer> keyToIndex) {
    this.channel = channel;
    this.backingBuffer = backingBuffer;
    this.header = header;
    this.entries = entries;
    this.keyToIndex = keyToIndex;
    this.verifiedChunks = new boolean[entries.size()];
  }

  /** Opens a {@code .kgb} file using {@link FileChannel} positional reads (default, no {@code mmap}). */
  public static KgbReader open(Path path) throws IOException {
    return openFile(path, false);
  }

  /**
   * Opens a {@code .kgb} file backed by a read-only {@code MappedByteBuffer}. Callers should prefer
   * {@link #open(Path)} on cold startup to avoid {@code mmap} setup cost and OS unmap/locking
   * caveats.
   */
  public static KgbReader openMapped(Path path) throws IOException {
    return openFile(path, true);
  }

  /** Opens a {@code .kgb} bundle directly from an in-memory byte array (defensively copied). */
  public static KgbReader fromBytes(byte[] bytes) throws IOException {
    Objects.requireNonNull(bytes, "bytes");
    ByteBuffer buf = ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
    return parse(null, buf, bytes.length, "<memory>");
  }

  private static KgbReader openFile(Path path, boolean mmap) throws IOException {
    Objects.requireNonNull(path, "path");
    if (!Files.isRegularFile(path)) {
      throw new IOException("KGB bundle not found: " + path);
    }
    long fileSize = Files.size(path);
    if (fileSize < KgbConstants.HEADER_BYTES || fileSize > KgbConstants.MAX_FILE_BYTES) {
      throw new IOException("Invalid KGB bundle size: " + fileSize);
    }
    FileChannel ch = FileChannel.open(path, StandardOpenOption.READ);
    try {
      ByteBuffer mapped = null;
      if (mmap) {
        mapped = ch.map(FileChannel.MapMode.READ_ONLY, 0, fileSize).order(ByteOrder.LITTLE_ENDIAN);
      }
      return parse(ch, mapped, (int) fileSize, path.toString());
    } catch (IOException | RuntimeException ex) {
      ch.close();
      throw ex;
    }
  }

  private static KgbReader parse(FileChannel ch, ByteBuffer buf, int fileSize, String label)
      throws IOException {
    if (fileSize < KgbConstants.HEADER_BYTES) {
      throw new IOException("Truncated KGB header (" + fileSize + " B) in " + label);
    }
    byte[] hdr = new byte[KgbConstants.HEADER_BYTES];
    readRaw(ch, buf, 0, hdr, 0, hdr.length);
    for (int i = 0; i < KgbConstants.MAGIC.length; i++) {
      if (hdr[i] != KgbConstants.MAGIC[i]) {
        throw new IOException("Invalid KGB magic in " + label);
      }
    }
    int formatMajor = KgbConstants.readU16Le(hdr, KgbConstants.OFF_FORMAT_MAJOR);
    int formatMinor = KgbConstants.readU16Le(hdr, KgbConstants.OFF_FORMAT_MINOR);
    if (formatMajor != KgbConstants.FORMAT_MAJOR_V0) {
      throw new IOException(
          "Unsupported KGB format_major " + formatMajor + " (expected 0) in " + label);
    }
    int flags = KgbConstants.readU32Le(hdr, KgbConstants.OFF_FLAGS);
    if ((flags & ~KgbConstants.FLAG_ANY_CHUNK_COMPRESSED) != 0) {
      throw new IOException(
          String.format(Locale.ROOT, "Unsupported KGB header flags 0x%08X in %s", flags, label));
    }
    byte[] romSha256 =
        Arrays.copyOfRange(
            hdr, KgbConstants.OFF_ROM_SHA256, KgbConstants.OFF_ROM_SHA256 + KgbConstants.SHA256_BYTES);
    long profileHash = KgbConstants.readU64Le(hdr, KgbConstants.OFF_PROFILE_HASH);
    long entryCountLong = KgbConstants.readU32Le(hdr, KgbConstants.OFF_ENTRY_COUNT) & 0xFFFFFFFFL;
    long dirOffsetLong = KgbConstants.readU32Le(hdr, KgbConstants.OFF_DIR_OFFSET) & 0xFFFFFFFFL;
    long dirByteLenLong = KgbConstants.readU32Le(hdr, KgbConstants.OFF_DIR_BYTE_LEN) & 0xFFFFFFFFL;
    long fileByteLenLong = KgbConstants.readU32Le(hdr, KgbConstants.OFF_FILE_BYTE_LEN) & 0xFFFFFFFFL;
    int dirCrc32 = KgbConstants.readU32Le(hdr, KgbConstants.OFF_DIR_CRC32);
    int fileCrc32 = KgbConstants.readU32Le(hdr, KgbConstants.OFF_FILE_CRC32);

    if (fileByteLenLong != fileSize) {
      throw new IOException(
          "KGB file_byte_len mismatch: header=" + fileByteLenLong + ", actual=" + fileSize);
    }
    if (dirOffsetLong != KgbConstants.DIR_OFFSET) {
      throw new IOException("Invalid KGB dir_offset: " + dirOffsetLong + " (expected 80)");
    }
    long tableBytesLong = entryCountLong * KgbConstants.DIR_ENTRY_BYTES;
    if (entryCountLong > Integer.MAX_VALUE / KgbConstants.DIR_ENTRY_BYTES
        || tableBytesLong > dirByteLenLong
        || dirOffsetLong + dirByteLenLong > fileSize) {
      throw new IOException("KGB directory bounds exceed file size in " + label);
    }
    long dirPadEndLong = KgbConstants.align8(dirOffsetLong + dirByteLenLong);
    if (dirPadEndLong > fileSize) {
      throw new IOException("KGB directory alignment padding exceeds file size in " + label);
    }

    int entryCount = (int) entryCountLong;
    int dirByteLen = (int) dirByteLenLong;
    int dirPadBytes = (int) (dirPadEndLong - (dirOffsetLong + dirByteLenLong));
    byte[] dirAndPad = new byte[dirByteLen + dirPadBytes];
    if (dirAndPad.length > 0) {
      readRaw(ch, buf, KgbConstants.DIR_OFFSET, dirAndPad, 0, dirAndPad.length);
    }
    int actualDirCrc = Hashes.crc32(dirAndPad, 0, dirByteLen);
    if (actualDirCrc != dirCrc32) {
      throw new IOException("KGB directory CRC-32 mismatch in " + label);
    }
    for (int i = 0; i < dirPadBytes; i++) {
      if (dirAndPad[dirByteLen + i] != 0) {
        throw new IOException("Non-zero KGB directory padding byte at offset " + (KgbConstants.DIR_OFFSET + dirByteLen + i));
      }
    }

    int keyPoolStart = entryCount * KgbConstants.DIR_ENTRY_BYTES;
    int keyPoolLen = dirByteLen - keyPoolStart;
    int payloadMinOff = (int) dirPadEndLong;
    CharsetDecoder utf8 =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);

    List<KgbEntry> entries = new ArrayList<>(entryCount);
    Map<String, Integer> keyToIndex = new LinkedHashMap<>(entryCount * 2);
    byte[] prevKeyBytes = null;
    boolean anyCompressed = false;

    for (int i = 0; i < entryCount; i++) {
      int base = i * KgbConstants.DIR_ENTRY_BYTES;
      long nameOffL = KgbConstants.readU32Le(dirAndPad, base) & 0xFFFFFFFFL;
      long nameLenL = KgbConstants.readU32Le(dirAndPad, base + 0x04) & 0xFFFFFFFFL;
      long dataOffL = KgbConstants.readU32Le(dirAndPad, base + 0x08) & 0xFFFFFFFFL;
      long storedLenL = KgbConstants.readU32Le(dirAndPad, base + 0x0C) & 0xFFFFFFFFL;
      long rawLenL = KgbConstants.readU32Le(dirAndPad, base + 0x10) & 0xFFFFFFFFL;
      int entryFlags = KgbConstants.readU32Le(dirAndPad, base + 0x14);
      int rawCrc = KgbConstants.readU32Le(dirAndPad, base + 0x18);

      if (nameLenL == 0 || nameOffL + nameLenL > keyPoolLen) {
        throw new IOException("KGB entry " + i + " key slice out of bounds");
      }
      int nameOff = (int) nameOffL;
      int nameLen = (int) nameLenL;
      byte[] keyBytes =
          Arrays.copyOfRange(dirAndPad, keyPoolStart + nameOff, keyPoolStart + nameOff + nameLen);
      if (prevKeyBytes != null && Hashes.compareUnsignedBytes(prevKeyBytes, keyBytes) >= 0) {
        throw new IOException("KGB directory keys not strictly sorted/unique at entry " + i);
      }
      prevKeyBytes = keyBytes;

      String key;
      try {
        CharBuffer cb = utf8.reset().decode(ByteBuffer.wrap(keyBytes));
        key = cb.toString();
      } catch (CharacterCodingException e) {
        throw new IOException("Invalid UTF-8 in KGB key at entry " + i, e);
      }
      try {
        KgbConstants.validateKey(key);
      } catch (IllegalArgumentException e) {
        throw new IOException(e.getMessage(), e);
      }

      if ((entryFlags & ~KgbConstants.ENTRY_FLAG_COMPRESSED) != 0) {
        throw new IOException(
            String.format(
                Locale.ROOT, "Unsupported KGB entry_flags 0x%08X for %s", entryFlags, key));
      }
      boolean compressed = (entryFlags & KgbConstants.ENTRY_FLAG_COMPRESSED) != 0;
      if (compressed) {
        anyCompressed = true;
      } else if (storedLenL != rawLenL) {
        throw new IOException(
            "Uncompressed KGB entry "
                + key
                + " has stored_len "
                + storedLenL
                + " != raw_len "
                + rawLenL);
      }
      if (dataOffL < payloadMinOff || (dataOffL & (KgbConstants.ALIGNMENT - 1L)) != 0) {
        throw new IOException("Invalid or unaligned KGB data_off for " + key + ": " + dataOffL);
      }
      if (storedLenL > fileSize || rawLenL > KgbConstants.MAX_FILE_BYTES || dataOffL + storedLenL > fileSize) {
        throw new IOException("KGB payload out of bounds for " + key);
      }
      KgbEntry entry =
          new KgbEntry(
              key,
              nameOff,
              nameLen,
              (int) dataOffL,
              (int) storedLenL,
              (int) rawLenL,
              entryFlags,
              rawCrc);
      entries.add(entry);
      keyToIndex.put(key, i);
    }

    boolean headerCompressed = (flags & KgbConstants.FLAG_ANY_CHUNK_COMPRESSED) != 0;
    if (headerCompressed != anyCompressed) {
      throw new IOException(
          "KGB header ANY_CHUNK_COMPRESSED flag ("
              + headerCompressed
              + ") mismatches entries ("
              + anyCompressed
              + ")");
    }

    verifyNoPayloadOverlap(entries);

    KgbHeader header =
        new KgbHeader(
            formatMajor,
            formatMinor,
            flags,
            romSha256,
            profileHash,
            entryCount,
            KgbConstants.DIR_OFFSET,
            dirByteLen,
            fileSize,
            dirCrc32,
            fileCrc32);
    return new KgbReader(
        ch, buf, header, Collections.unmodifiableList(entries), Collections.unmodifiableMap(keyToIndex));
  }

  private static void verifyNoPayloadOverlap(List<KgbEntry> entries) throws IOException {
    if (entries.size() < 2) {
      return;
    }
    List<KgbEntry> byOffset = new ArrayList<>(entries);
    byOffset.sort(Comparator.comparingInt(KgbEntry::dataOffset));
    for (int i = 1; i < byOffset.size(); i++) {
      KgbEntry prev = byOffset.get(i - 1);
      KgbEntry cur = byOffset.get(i);
      long prevEnd = (long) prev.dataOffset() + prev.storedLength();
      if (cur.dataOffset() < prevEnd) {
        throw new IOException(
            "Overlapping KGB payloads between " + prev.key() + " and " + cur.key());
      }
    }
  }

  public KgbHeader header() {
    return header;
  }

  public int entryCount() {
    return entries.size();
  }

  /** Returns all directory entries in strictly sorted unsigned UTF-8 key order. */
  public List<KgbEntry> entries() {
    return entries;
  }

  public Set<String> keys() {
    return keyToIndex.keySet();
  }

  public boolean contains(String key) {
    return keyToIndex.containsKey(key);
  }

  /** Returns the directory entry for {@code key}, or {@code null} if absent. */
  public KgbEntry find(String key) {
    Integer idx = keyToIndex.get(key);
    return idx != null ? entries.get(idx) : null;
  }

  /** Reads the full chunk for {@code key} as a byte array and verifies its {@code raw_crc32}. */
  public byte[] readChunk(String key) throws IOException {
    int idx = requireIndex(key);
    return readChunkByIndex(idx);
  }

  /** Reads the full chunk described by {@code entry} and verifies its {@code raw_crc32}. */
  public byte[] readChunk(KgbEntry entry) throws IOException {
    Objects.requireNonNull(entry, "entry");
    return readChunk(entry.key());
  }

  /**
   * Returns a read-only little-endian {@link ByteBuffer} view over the chunk for {@code key},
   * verifying {@code raw_crc32} on first read. In {@code mmap} and {@code fromBytes} modes this
   * returns a zero-copy slice; in {@code FileChannel} mode it wraps {@link #readChunk(String)}.
   */
  public ByteBuffer readChunkBuffer(String key) throws IOException {
    int idx = requireIndex(key);
    KgbEntry entry = entries.get(idx);
    requireUncompressed(entry);
    if (backingBuffer == null) {
      return ByteBuffer.wrap(readChunkByIndex(idx))
          .asReadOnlyBuffer()
          .order(ByteOrder.LITTLE_ENDIAN);
    }
    ByteBuffer slice =
        KgbConstants.sliceReadOnlyLe(backingBuffer, entry.dataOffset(), entry.storedLength());
    if (!verifiedChunks[idx]) {
      CRC32 crc = new CRC32();
      crc.update(slice.duplicate());
      if ((int) crc.getValue() != entry.rawCrc32()) {
        throw new IOException("KGB chunk CRC-32 mismatch for " + entry.key());
      }
      verifiedChunks[idx] = true;
    }
    return slice;
  }

  /**
   * Reads a sub-range {@code [offset, offset + length)} from an uncompressed chunk without reading
   * or CRC-checking bytes outside the requested slice. Call {@link #verifyChunk(String)} or {@link
   * #verifyFullFileCrc32()} when full integrity verification is needed.
   */
  public byte[] readChunkRange(String key, int offset, int length) throws IOException {
    KgbEntry entry = entries.get(requireIndex(key));
    requireUncompressed(entry);
    if (offset < 0 || length < 0 || offset > entry.rawLength() - length) {
      throw new IndexOutOfBoundsException(
          "Range [" + offset + ", +" + length + ") out of bounds for " + key + " (" + entry.rawLength() + ")");
    }
    byte[] out = new byte[length];
    if (length > 0) {
      readRaw(channel, backingBuffer, entry.dataOffset() + offset, out, 0, length);
    }
    return out;
  }

  /** Verifies the {@code raw_crc32} of {@code key} (streaming in 16 KiB blocks). */
  public void verifyChunk(String key) throws IOException {
    int idx = requireIndex(key);
    KgbEntry entry = entries.get(idx);
    requireUncompressed(entry);
    CRC32 crc = new CRC32();
    updateCrcRange(crc, entry.dataOffset(), entry.storedLength());
    if ((int) crc.getValue() != entry.rawCrc32()) {
      throw new IOException("KGB chunk CRC-32 mismatch for " + entry.key());
    }
    verifiedChunks[idx] = true;
  }

  /**
   * Verifies the whole-file {@code file_crc32} (with header bytes {@code 0x4C..0x4F} zeroed) and
   * asserts that every inter-chunk / trailing gap byte after the directory is {@code 0x00}.
   */
  public void verifyFullFileCrc32() throws IOException {
    CRC32 crc = new CRC32();
    byte[] hdr = new byte[KgbConstants.HEADER_BYTES];
    readRaw(channel, backingBuffer, 0, hdr, 0, hdr.length);
    KgbConstants.putU32Le(hdr, KgbConstants.OFF_FILE_CRC32, 0);
    crc.update(hdr, 0, hdr.length);
    int total = header.fileByteLen();
    updateCrcRange(crc, KgbConstants.HEADER_BYTES, total - KgbConstants.HEADER_BYTES);
    if ((int) crc.getValue() != header.fileCrc32()) {
      throw new IOException("KGB whole-file CRC-32 mismatch");
    }

    // Verify every byte outside entry payloads (from directory end through EOF) is strictly 0x00.
    List<KgbEntry> byOffset = new ArrayList<>(entries);
    byOffset.sort(Comparator.comparingInt(KgbEntry::dataOffset));
    int cursor = KgbConstants.DIR_OFFSET + header.dirByteLen();
    for (int i = 0; i < byOffset.size(); i++) {
      KgbEntry e = byOffset.get(i);
      if (e.dataOffset() > cursor) {
        verifyZeroRange(cursor, e.dataOffset() - cursor);
      }
      cursor = e.dataOffset() + e.storedLength();
    }
    if (cursor < total) {
      verifyZeroRange(cursor, total - cursor);
    }
  }

  private byte[] readChunkByIndex(int idx) throws IOException {
    KgbEntry entry = entries.get(idx);
    requireUncompressed(entry);
    byte[] out = new byte[entry.rawLength()];
    if (out.length > 0) {
      readRaw(channel, backingBuffer, entry.dataOffset(), out, 0, out.length);
    }
    if (Hashes.crc32(out) != entry.rawCrc32()) {
      throw new IOException("KGB chunk CRC-32 mismatch for " + entry.key());
    }
    verifiedChunks[idx] = true;
    return out;
  }

  private void updateCrcRange(CRC32 crc, int start, int length) throws IOException {
    if (length == 0) {
      return;
    }
    if (backingBuffer != null) {
      crc.update(KgbConstants.sliceReadOnlyLe(backingBuffer, start, length));
      return;
    }
    byte[] buf = new byte[Math.min(16 * 1024, length)];
    int pos = start;
    int end = start + length;
    while (pos < end) {
      int n = Math.min(buf.length, end - pos);
      readRaw(channel, null, pos, buf, 0, n);
      crc.update(buf, 0, n);
      pos += n;
    }
  }

  private void verifyZeroRange(int start, int length) throws IOException {
    byte[] buf = new byte[Math.min(4096, length)];
    int pos = start;
    int end = start + length;
    while (pos < end) {
      int n = Math.min(buf.length, end - pos);
      readRaw(channel, backingBuffer, pos, buf, 0, n);
      for (int i = 0; i < n; i++) {
        if (buf[i] != 0) {
          throw new IOException("Non-zero KGB padding byte at offset " + (pos + i));
        }
      }
      pos += n;
    }
  }

  private int requireIndex(String key) throws IOException {
    Objects.requireNonNull(key, "key");
    Integer idx = keyToIndex.get(key);
    if (idx == null) {
      throw new IOException("Missing KGB chunk: " + key);
    }
    return idx;
  }

  private static void requireUncompressed(KgbEntry entry) throws IOException {
    if (entry.isCompressed()) {
      throw new IOException(
          "Compressed KGB chunks are not supported in format v0: " + entry.key());
    }
  }

  private static void readRaw(FileChannel ch, ByteBuffer buf, int pos, byte[] dst, int off, int len)
      throws IOException {
    if (buf != null) {
      ByteBuffer slice = KgbConstants.sliceReadOnlyLe(buf, pos, len);
      slice.get(dst, off, len);
      return;
    }
    ByteBuffer bb = ByteBuffer.wrap(dst, off, len);
    long cursor = pos;
    while (bb.hasRemaining()) {
      int n = ch.read(bb, cursor);
      if (n < 0) {
        throw new IOException("Unexpected EOF in KGB bundle at offset " + cursor);
      }
      cursor += n;
    }
  }

  @Override
  public void close() throws IOException {
    if (channel != null) {
      channel.close();
    }
  }
}
