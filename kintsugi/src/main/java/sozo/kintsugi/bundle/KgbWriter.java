package sozo.kintsugi.bundle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.CRC32;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonValue;

/**
 * Deterministic, atomic writer for Lifted Format v0 {@code .kgb} runtime bundles ({@code
 * 00-format-recommendation.md} §3.6).
 *
 * <p>Directory entries are sorted by unsigned UTF-8 byte order; the directory and every chunk
 * payload start on an 8-byte boundary padded strictly with {@code 0x00}; no timestamps are written;
 * total size is capped at {@link KgbConstants#MAX_FILE_BYTES}.
 */
public final class KgbWriter {
  private static final byte[] ZERO_PAD = new byte[KgbConstants.ALIGNMENT];

  private KgbWriter() {}

  public static Builder builder() {
    return new Builder();
  }

  /** Writes {@code chunks} deterministically and atomically ({@code fsync} + atomic move). */
  public static KgbHeader write(
      Path target, byte[] romSha256, long profileHash, int formatMinor, Map<String, byte[]> chunks)
      throws IOException {
    Objects.requireNonNull(target, "target");
    Layout layout = prepareLayout(romSha256, profileHash, formatMinor, chunks);

    Path abs = target.toAbsolutePath().normalize();
    Path parent = abs.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path tmp =
        (parent != null ? parent : Paths.get("."))
            .resolve(abs.getFileName().toString() + ".tmp-" + UUID.randomUUID());
    boolean committed = false;
    try {
      try (FileChannel ch =
          FileChannel.open(
              tmp,
              StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE)) {
        writeFully(ch, layout.headerAndDir);
        if (layout.dirPadBytes > 0) {
          writeFully(ch, ZERO_PAD, 0, layout.dirPadBytes);
        }
        for (int i = 0; i < layout.items.size(); i++) {
          PreparedItem item = layout.items.get(i);
          if (item.payload.length > 0) {
            writeFully(ch, item.payload);
          }
          if (item.trailingPadBytes > 0) {
            writeFully(ch, ZERO_PAD, 0, item.trailingPadBytes);
          }
        }
        ch.force(true);
      }
      moveAtomic(tmp, abs);
      committed = true;
      return layout.header;
    } finally {
      if (!committed) {
        Files.deleteIfExists(tmp);
      }
    }
  }

  /** Serializes {@code chunks} into a deterministic in-memory {@code .kgb} byte array. */
  public static byte[] toBytes(
      byte[] romSha256, long profileHash, int formatMinor, Map<String, byte[]> chunks) {
    Layout layout = prepareLayout(romSha256, profileHash, formatMinor, chunks);
    byte[] out = new byte[layout.header.fileByteLen()];
    int pos = 0;
    System.arraycopy(layout.headerAndDir, 0, out, pos, layout.headerAndDir.length);
    pos += layout.headerAndDir.length + layout.dirPadBytes;
    for (int i = 0; i < layout.items.size(); i++) {
      PreparedItem item = layout.items.get(i);
      if (item.payload.length > 0) {
        System.arraycopy(item.payload, 0, out, pos, item.payload.length);
      }
      pos += item.payload.length + item.trailingPadBytes;
    }
    return out;
  }

  public static final class Builder {
    private byte[] romSha256;
    private long profileHash;
    private int formatMinor = KgbConstants.FORMAT_MINOR_V0;
    private final Map<String, byte[]> chunks = new LinkedHashMap<>();

    private Builder() {}

    public Builder romSha256(byte[] sha256) {
      Objects.requireNonNull(sha256, "sha256");
      if (sha256.length != KgbConstants.SHA256_BYTES) {
        throw new IllegalArgumentException("romSha256 must be 32 bytes, got " + sha256.length);
      }
      this.romSha256 = sha256.clone();
      return this;
    }

    public Builder romSha256Hex(String sha256Hex) {
      this.romSha256 = KgbConstants.decodeSha256Hex(sha256Hex);
      return this;
    }

    public Builder profileHash(long profileHash) {
      this.profileHash = profileHash;
      return this;
    }

    public Builder formatMinor(int formatMinor) {
      if (formatMinor < 0 || formatMinor > 0xFFFF) {
        throw new IllegalArgumentException("formatMinor out of u16 range: " + formatMinor);
      }
      this.formatMinor = formatMinor;
      return this;
    }

    /** Adds a chunk at {@code key}, rejecting duplicate or invalid keys. */
    public Builder put(String key, byte[] payload) {
      KgbConstants.validateKey(key);
      Objects.requireNonNull(payload, "payload for " + key);
      if (chunks.putIfAbsent(key, payload.clone()) != null) {
        throw new IllegalArgumentException("Duplicate .kgb chunk key: " + key);
      }
      return this;
    }

    /** Adds a compact canonical JSON chunk at {@code key}. */
    public Builder putJson(String key, JsonValue value) {
      Objects.requireNonNull(value, "value");
      return put(key, JsonCanonical.formatCompactBytes(value));
    }

    /** Adds a game-specific extension chunk at {@code ext/<namespace>/<subPath>}. */
    public Builder putExt(String namespace, String subPath, byte[] payload) {
      return put(KgbConstants.extKey(namespace, subPath), payload);
    }

    public KgbHeader write(Path target) throws IOException {
      requireRomSha256();
      return KgbWriter.write(target, romSha256, profileHash, formatMinor, chunks);
    }

    public byte[] toBytes() {
      requireRomSha256();
      return KgbWriter.toBytes(romSha256, profileHash, formatMinor, chunks);
    }

    private void requireRomSha256() {
      if (romSha256 == null) {
        throw new IllegalStateException("romSha256 must be set before writing .kgb");
      }
    }
  }

  private record PreparedItem(
      byte[] keyBytes, int nameOff, int dataOff, byte[] payload, int rawCrc32, int trailingPadBytes) {}

  private record Layout(KgbHeader header, byte[] headerAndDir, int dirPadBytes, List<PreparedItem> items) {}

  private static Layout prepareLayout(
      byte[] romSha256, long profileHash, int formatMinor, Map<String, byte[]> chunks) {
    Objects.requireNonNull(romSha256, "romSha256");
    if (romSha256.length != KgbConstants.SHA256_BYTES) {
      throw new IllegalArgumentException("romSha256 must be 32 bytes, got " + romSha256.length);
    }
    if (formatMinor < 0 || formatMinor > 0xFFFF) {
      throw new IllegalArgumentException("formatMinor out of u16 range: " + formatMinor);
    }
    Objects.requireNonNull(chunks, "chunks");

    List<Map.Entry<String, byte[]>> sorted = new ArrayList<>(chunks.entrySet());
    for (int i = 0; i < sorted.size(); i++) {
      Map.Entry<String, byte[]> e = sorted.get(i);
      KgbConstants.validateKey(e.getKey());
      Objects.requireNonNull(e.getValue(), "payload for " + e.getKey());
    }
    sorted.sort((a, b) -> Hashes.compareUtf8Unsigned(a.getKey(), b.getKey()));

    int entryCount = sorted.size();
    List<byte[]> keyBytesList = new ArrayList<>(entryCount);
    long keyPoolLen = 0;
    for (int i = 0; i < entryCount; i++) {
      byte[] kb = sorted.get(i).getKey().getBytes(StandardCharsets.UTF_8);
      if (i > 0 && Hashes.compareUnsignedBytes(keyBytesList.get(i - 1), kb) >= 0) {
        throw new IllegalArgumentException("Duplicate .kgb chunk key: " + sorted.get(i).getKey());
      }
      keyBytesList.add(kb);
      keyPoolLen += kb.length;
    }

    long tableLen = (long) entryCount * KgbConstants.DIR_ENTRY_BYTES;
    long dirByteLenLong = tableLen + keyPoolLen;
    long dirEndLong = KgbConstants.DIR_OFFSET + dirByteLenLong;
    long payloadStartLong = KgbConstants.align8(dirEndLong);
    if (payloadStartLong > KgbConstants.MAX_FILE_BYTES) {
      throw new IllegalArgumentException(".kgb directory exceeds 2 GiB - 1: " + payloadStartLong);
    }
    int dirPadBytes = (int) (payloadStartLong - dirEndLong);

    List<PreparedItem> items = new ArrayList<>(entryCount);
    long cursor = payloadStartLong;
    int nameOff = 0;
    for (int i = 0; i < entryCount; i++) {
      byte[] kb = keyBytesList.get(i);
      byte[] payload = sorted.get(i).getValue();
      if (cursor > KgbConstants.MAX_FILE_BYTES - payload.length) {
        throw new IllegalArgumentException(".kgb bundle exceeds 2 GiB - 1 byte limit");
      }
      int dataOff = (int) cursor;
      cursor += payload.length;
      int trailingPad = 0;
      if (i + 1 < entryCount) {
        long nextAligned = KgbConstants.align8(cursor);
        if (nextAligned > KgbConstants.MAX_FILE_BYTES) {
          throw new IllegalArgumentException(".kgb bundle exceeds 2 GiB - 1 byte limit");
        }
        trailingPad = (int) (nextAligned - cursor);
        cursor = nextAligned;
      }
      items.add(new PreparedItem(kb, nameOff, dataOff, payload, Hashes.crc32(payload), trailingPad));
      nameOff += kb.length;
    }

    int dirByteLen = (int) dirByteLenLong;
    int fileByteLen = (int) cursor;

    ByteArrayOutputStream dirBuf = new ByteArrayOutputStream(dirByteLen);
    byte[] rec = new byte[KgbConstants.DIR_ENTRY_BYTES];
    for (int i = 0; i < entryCount; i++) {
      PreparedItem item = items.get(i);
      KgbConstants.putU32Le(rec, 0x00, item.nameOff);
      KgbConstants.putU32Le(rec, 0x04, item.keyBytes.length);
      KgbConstants.putU32Le(rec, 0x08, item.dataOff);
      KgbConstants.putU32Le(rec, 0x0C, item.payload.length);
      KgbConstants.putU32Le(rec, 0x10, item.payload.length);
      KgbConstants.putU32Le(rec, 0x14, 0); // uncompressed in v0
      KgbConstants.putU32Le(rec, 0x18, item.rawCrc32);
      dirBuf.write(rec, 0, rec.length);
    }
    for (int i = 0; i < entryCount; i++) {
      byte[] kb = items.get(i).keyBytes;
      dirBuf.write(kb, 0, kb.length);
    }
    byte[] dirBytes = dirBuf.toByteArray();
    int dirCrc32 = Hashes.crc32(dirBytes);

    byte[] headerAndDir = new byte[KgbConstants.HEADER_BYTES + dirByteLen];
    System.arraycopy(KgbConstants.MAGIC, 0, headerAndDir, KgbConstants.OFF_MAGIC, 8);
    KgbConstants.putU16Le(headerAndDir, KgbConstants.OFF_FORMAT_MAJOR, KgbConstants.FORMAT_MAJOR_V0);
    KgbConstants.putU16Le(headerAndDir, KgbConstants.OFF_FORMAT_MINOR, formatMinor);
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_FLAGS, 0);
    System.arraycopy(romSha256, 0, headerAndDir, KgbConstants.OFF_ROM_SHA256, KgbConstants.SHA256_BYTES);
    KgbConstants.putU64Le(headerAndDir, KgbConstants.OFF_PROFILE_HASH, profileHash);
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_ENTRY_COUNT, entryCount);
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_DIR_OFFSET, KgbConstants.DIR_OFFSET);
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_DIR_BYTE_LEN, dirByteLen);
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_FILE_BYTE_LEN, fileByteLen);
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_DIR_CRC32, dirCrc32);
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_FILE_CRC32, 0);
    System.arraycopy(dirBytes, 0, headerAndDir, KgbConstants.HEADER_BYTES, dirByteLen);

    CRC32 fileCrc = new CRC32();
    fileCrc.update(headerAndDir, 0, headerAndDir.length);
    if (dirPadBytes > 0) {
      fileCrc.update(ZERO_PAD, 0, dirPadBytes);
    }
    for (int i = 0; i < items.size(); i++) {
      PreparedItem item = items.get(i);
      if (item.payload.length > 0) {
        fileCrc.update(item.payload, 0, item.payload.length);
      }
      if (item.trailingPadBytes > 0) {
        fileCrc.update(ZERO_PAD, 0, item.trailingPadBytes);
      }
    }
    int fileCrc32 = (int) fileCrc.getValue();
    KgbConstants.putU32Le(headerAndDir, KgbConstants.OFF_FILE_CRC32, fileCrc32);

    KgbHeader header =
        new KgbHeader(
            KgbConstants.FORMAT_MAJOR_V0,
            formatMinor,
            0,
            romSha256,
            profileHash,
            entryCount,
            KgbConstants.DIR_OFFSET,
            dirByteLen,
            fileByteLen,
            dirCrc32,
            fileCrc32);
    return new Layout(header, headerAndDir, dirPadBytes, items);
  }

  private static void writeFully(FileChannel ch, byte[] data) throws IOException {
    writeFully(ch, data, 0, data.length);
  }

  private static void writeFully(FileChannel ch, byte[] data, int off, int len) throws IOException {
    ByteBuffer bb = ByteBuffer.wrap(data, off, len);
    while (bb.hasRemaining()) {
      ch.write(bb);
    }
  }

  private static void moveAtomic(Path src, Path dst) throws IOException {
    try {
      Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }
  }
}
