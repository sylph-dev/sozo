package sozo.kintsugi.ir;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.CRC32;
import sozo.kintsugi.rom.RomImage;

/**
 * Deterministic local-only binary pack storing untouched raw ROM slices ({@code
 * .kintsugi/raw.pack}) for non-injective decoded atoms.
 *
 * <p>Wire format (all integers little-endian):
 *
 * <pre>
 * Header (20 B):
 *   0x00  magic[8]        "KRAWPCK\0"
 *   0x08  version         u32 (= 1)
 *   0x0C  entry_count     u32
 *   0x10  file_crc32      u32 (IEEE CRC-32 of entire file with 0x10..0x13 zeroed)
 * Index (entry_count entries, sorted by unsigned UTF-8 key order):
 *   u32 key_len | u32 data_off | u32 data_len | u32 data_crc32 | key_utf8[key_len]
 * Payload:
 *   contiguous raw blob bytes
 * </pre>
 */
public final class RawPackStore implements Closeable {
  private static final byte[] MAGIC = {'K', 'R', 'A', 'W', 'P', 'C', 'K', 0};
  private static final int VERSION = 1;
  private static final int HEADER_BYTES = 20;
  private static final int ENTRY_FIXED_BYTES = 16;

  private record Entry(String key, int dataOffset, int dataLength, int crc32) {}

  private final FileChannel channel;
  private final Map<String, Entry> entries;

  private RawPackStore(FileChannel channel, Map<String, Entry> entries) {
    this.channel = channel;
    this.entries = entries;
  }

  /** Writes {@code blobs} deterministically and atomically to {@code path}. */
  public static void write(Path path, Map<String, byte[]> blobs) throws IOException {
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(blobs, "blobs");

    List<Map.Entry<String, byte[]>> sorted = new ArrayList<>(blobs.entrySet());
    sorted.sort(
        new Comparator<Map.Entry<String, byte[]>>() {
          @Override
          public int compare(Map.Entry<String, byte[]> a, Map.Entry<String, byte[]> b) {
            return Hashes.compareUtf8Unsigned(a.getKey(), b.getKey());
          }
        });

    List<byte[]> keyBytesList = new ArrayList<>(sorted.size());
    long indexSize = 0;
    for (Map.Entry<String, byte[]> e : sorted) {
      String key = Objects.requireNonNull(e.getKey(), "key");
      Objects.requireNonNull(e.getValue(), "blob value for " + key);
      if (key.isEmpty()) {
        throw new IllegalArgumentException("Empty raw-pack key");
      }
      byte[] kb = key.getBytes(StandardCharsets.UTF_8);
      keyBytesList.add(kb);
      indexSize += ENTRY_FIXED_BYTES + (long) kb.length;
    }

    long payloadStart = HEADER_BYTES + indexSize;
    long cursor = payloadStart;
    for (Map.Entry<String, byte[]> e : sorted) {
      cursor += e.getValue().length;
    }
    if (cursor > Integer.MAX_VALUE) {
      throw new IOException("RawPackStore exceeds 2 GiB: " + cursor);
    }

    ByteArrayOutputStream headerAndIndex = new ByteArrayOutputStream((int) payloadStart);
    headerAndIndex.write(MAGIC);
    writeU32Le(headerAndIndex, VERSION);
    writeU32Le(headerAndIndex, sorted.size());
    writeU32Le(headerAndIndex, 0); // CRC placeholder

    int dataOffset = (int) payloadStart;
    for (int i = 0; i < sorted.size(); i++) {
      byte[] kb = keyBytesList.get(i);
      byte[] data = sorted.get(i).getValue();
      writeU32Le(headerAndIndex, kb.length);
      writeU32Le(headerAndIndex, dataOffset);
      writeU32Le(headerAndIndex, data.length);
      writeU32Le(headerAndIndex, Hashes.crc32(data));
      headerAndIndex.write(kb);
      dataOffset += data.length;
    }

    byte[] prefix = headerAndIndex.toByteArray();
    CRC32 fileCrc = new CRC32();
    fileCrc.update(prefix, 0, prefix.length);
    for (Map.Entry<String, byte[]> e : sorted) {
      fileCrc.update(e.getValue());
    }
    int crcVal = (int) fileCrc.getValue();
    putU32Le(prefix, 0x10, crcVal);

    Path parent = path.toAbsolutePath().normalize().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path tmp =
        (parent != null ? parent : Paths.get("."))
            .resolve(path.getFileName().toString() + ".tmp");
    try {
      try (FileChannel ch =
          FileChannel.open(
              tmp,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE)) {
        writeFully(ch, prefix);
        for (Map.Entry<String, byte[]> e : sorted) {
          writeFully(ch, e.getValue());
        }
        ch.force(true);
      }
      moveAtomic(tmp, path);
    } catch (IOException ex) {
      Files.deleteIfExists(tmp);
      throw ex;
    }
  }

  /** Opens an existing raw pack and validates its header, whole-file CRC-32, and index bounds. */
  public static RawPackStore open(Path path) throws IOException {
    Objects.requireNonNull(path, "path");
    if (!Files.isRegularFile(path)) {
      throw new IOException("Raw pack not found: " + path);
    }
    long fileSize = Files.size(path);
    if (fileSize < HEADER_BYTES || fileSize > Integer.MAX_VALUE) {
      throw new IOException("Invalid raw pack size: " + fileSize);
    }

    FileChannel ch = FileChannel.open(path, StandardOpenOption.READ);
    try {
      byte[] header = new byte[HEADER_BYTES];
      readFully(ch, 0, header);
      for (int i = 0; i < MAGIC.length; i++) {
        if (header[i] != MAGIC[i]) {
          throw new IOException("Invalid raw pack magic in " + path);
        }
      }
      int version = readU32Le(header, 0x08);
      if (version != VERSION) {
        throw new IOException("Unsupported raw pack version: " + version);
      }
      int entryCount = readU32Le(header, 0x0C);
      if (entryCount < 0) {
        throw new IOException("Invalid raw pack entry count: " + entryCount);
      }
      int storedFileCrc = readU32Le(header, 0x10);

      // Verify whole-file CRC-32 with bytes 0x10..0x13 zeroed.
      CRC32 crc = new CRC32();
      byte[] headerZeroed = header.clone();
      putU32Le(headerZeroed, 0x10, 0);
      crc.update(headerZeroed);
      byte[] buf = new byte[16 * 1024];
      long pos = HEADER_BYTES;
      while (pos < fileSize) {
        int toRead = (int) Math.min(buf.length, fileSize - pos);
        readFully(ch, pos, buf, 0, toRead);
        crc.update(buf, 0, toRead);
        pos += toRead;
      }
      if ((int) crc.getValue() != storedFileCrc) {
        throw new IOException("Corrupt raw pack (CRC-32 mismatch): " + path);
      }

      // Parse index entries.
      Map<String, Entry> entries = new LinkedHashMap<>();
      byte[] fixed = new byte[ENTRY_FIXED_BYTES];
      long idxPos = HEADER_BYTES;
      byte[] prevKey = null;
      for (int i = 0; i < entryCount; i++) {
        if (idxPos + ENTRY_FIXED_BYTES > fileSize) {
          throw new IOException("Truncated raw pack index at entry " + i);
        }
        readFully(ch, idxPos, fixed);
        idxPos += ENTRY_FIXED_BYTES;
        int keyLen = readU32Le(fixed, 0);
        int dataOff = readU32Le(fixed, 4);
        int dataLen = readU32Le(fixed, 8);
        int dataCrc = readU32Le(fixed, 12);
        if (keyLen <= 0 || idxPos + keyLen > fileSize) {
          throw new IOException("Invalid raw pack key length at entry " + i + ": " + keyLen);
        }
        byte[] keyBytes = new byte[keyLen];
        readFully(ch, idxPos, keyBytes);
        idxPos += keyLen;
        if (prevKey != null && Hashes.compareUnsignedBytes(prevKey, keyBytes) >= 0) {
          throw new IOException("Raw pack index keys not strictly sorted at entry " + i);
        }
        prevKey = keyBytes;
        if (dataOff < 0 || dataLen < 0 || (long) dataOff + dataLen > fileSize) {
          throw new IOException("Raw pack entry out of bounds at index " + i);
        }
        String key = new String(keyBytes, StandardCharsets.UTF_8);
        entries.put(key, new Entry(key, dataOff, dataLen, dataCrc));
      }
      for (Entry e : entries.values()) {
        if (e.dataOffset() < idxPos) {
          throw new IOException("Raw pack payload overlaps index for key: " + e.key());
        }
      }
      return new RawPackStore(ch, Collections.unmodifiableMap(entries));
    } catch (IOException | RuntimeException ex) {
      ch.close();
      throw ex;
    }
  }

  public boolean contains(String key) {
    return entries.containsKey(key);
  }

  public int size() {
    return entries.size();
  }

  public Set<String> keys() {
    return entries.keySet();
  }

  /** Reads the raw bytes for {@code key} and verifies its per-entry CRC-32. */
  public byte[] read(String key) throws IOException {
    Entry entry = entries.get(key);
    if (entry == null) {
      throw new IOException("Missing raw pack entry: " + key);
    }
    byte[] out = new byte[entry.dataLength()];
    if (out.length > 0) {
      readFully(channel, entry.dataOffset(), out);
    }
    if (Hashes.crc32(out) != entry.crc32()) {
      throw new IOException("Raw pack entry CRC-32 mismatch for key: " + key);
    }
    return out;
  }

  /** Concatenates slices described by {@code spans} from {@code rom}. */
  public static byte[] sliceFromRom(RomImage rom, List<Span> spans) {
    Objects.requireNonNull(rom, "rom");
    Objects.requireNonNull(spans, "spans");
    int total = 0;
    for (Span s : spans) {
      total += s.length();
    }
    byte[] out = new byte[total];
    int pos = 0;
    for (Span s : spans) {
      byte[] chunk = rom.slice(s.offset(), s.length());
      System.arraycopy(chunk, 0, out, pos, chunk.length);
      pos += chunk.length;
    }
    return out;
  }

  /** Concatenates slices described by {@code spans} from a raw {@code byte[]} ROM image. */
  public static byte[] sliceFromBytes(byte[] romBytes, List<Span> spans) {
    Objects.requireNonNull(romBytes, "romBytes");
    Objects.requireNonNull(spans, "spans");
    int total = 0;
    for (Span s : spans) {
      total += s.length();
    }
    byte[] out = new byte[total];
    int pos = 0;
    for (Span s : spans) {
      if (s.offset() < 0 || s.length() < 0 || s.offset() > romBytes.length - s.length()) {
        throw new IndexOutOfBoundsException("Span out of bounds: " + s);
      }
      System.arraycopy(romBytes, s.offset(), out, pos, s.length());
      pos += s.length();
    }
    return out;
  }

  @Override
  public void close() throws IOException {
    channel.close();
  }

  private static void writeFully(FileChannel ch, byte[] data) throws IOException {
    ByteBuffer bb = ByteBuffer.wrap(data);
    while (bb.hasRemaining()) {
      ch.write(bb);
    }
  }

  private static void readFully(FileChannel ch, long pos, byte[] dst) throws IOException {
    readFully(ch, pos, dst, 0, dst.length);
  }

  private static void readFully(FileChannel ch, long pos, byte[] dst, int off, int len)
      throws IOException {
    ByteBuffer bb = ByteBuffer.wrap(dst, off, len);
    long cursor = pos;
    while (bb.hasRemaining()) {
      int n = ch.read(bb, cursor);
      if (n < 0) {
        throw new IOException("Unexpected EOF in raw pack at offset " + cursor);
      }
      cursor += n;
    }
  }

  private static void moveAtomic(Path src, Path dst) throws IOException {
    try {
      Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void writeU32Le(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
    out.write((v >>> 16) & 0xFF);
    out.write((v >>> 24) & 0xFF);
  }

  private static void putU32Le(byte[] dst, int off, int v) {
    dst[off] = (byte) (v & 0xFF);
    dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
    dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
  }

  private static int readU32Le(byte[] src, int off) {
    return (src[off] & 0xFF)
        | ((src[off + 1] & 0xFF) << 8)
        | ((src[off + 2] & 0xFF) << 16)
        | ((src[off + 3] & 0xFF) << 24);
  }

  /** Helper returning {@code true} if two byte arrays differ. */
  public static boolean bytesEqual(byte[] a, byte[] b) {
    return Arrays.equals(a, b);
  }
}
