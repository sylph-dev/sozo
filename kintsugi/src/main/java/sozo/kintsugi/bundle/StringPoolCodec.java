package sozo.kintsugi.bundle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Binary codec for {@code text/strings.bin} inside a {@code .kgb} runtime bundle ({@code
 * 00-format-recommendation.md} §3.6).
 *
 * <p>Wire format (all integers little-endian):
 *
 * <pre>
 * Header (8 B):
 *   0x00  count      u32
 *   0x04  reserved   u32 (= 0)
 * Entries (count * 16 B, sorted strictly ascending via Long.compareUnsigned):
 *   +0x00 sym_hash   u64 (SHA-256(UTF-8(sym_id))[0..7] LE)
 *   +0x08 utf8_off   u32 (relative to 8 + count * 16)
 *   +0x0C utf8_len   u32
 * Pool:
 *   concatenated UTF-8 string bytes
 * </pre>
 */
public final class StringPoolCodec {
  public static final int HEADER_BYTES = 8;
  public static final int ENTRY_BYTES = 16;

  private StringPoolCodec() {}

  /** Computes {@code SHA-256(UTF-8(symId))[0..7]} LE (matching {@link KgbConstants#symHash}). */
  public static long symHash(String symId) {
    return KgbConstants.symHash(symId);
  }

  /**
   * Encodes a symbolic-ID-to-text map into a deterministic {@code text/strings.bin} blob, failing
   * closed on any 64-bit {@code sym_hash} collision between distinct symbol IDs.
   */
  public static byte[] encode(Map<String, String> stringsBySymId) {
    Objects.requireNonNull(stringsBySymId, "stringsBySymId");
    List<HashedString> items = new ArrayList<>(stringsBySymId.size());
    for (Map.Entry<String, String> e : stringsBySymId.entrySet()) {
      String symId = Objects.requireNonNull(e.getKey(), "symId");
      String text = Objects.requireNonNull(e.getValue(), "text for " + symId);
      items.add(new HashedString(symId, symHash(symId), text.getBytes(StandardCharsets.UTF_8)));
    }
    return encodeItems(items);
  }

  /** Encodes pre-hashed entries (package-private helper for collision and unsigned-sort tests). */
  static byte[] encodeItems(List<HashedString> input) {
    List<HashedString> items = new ArrayList<>(input);
    items.sort(
        (a, b) -> {
          int c = Long.compareUnsigned(a.hash, b.hash);
          return c != 0 ? c : a.label.compareTo(b.label);
        });
    long poolBytesLong = 0;
    for (int i = 0; i < items.size(); i++) {
      HashedString cur = items.get(i);
      if (i > 0 && cur.hash == items.get(i - 1).hash) {
        throw new IllegalArgumentException(
            String.format(
                Locale.ROOT,
                "String pool u64 sym_hash collision (0x%016x) between \"%s\" and \"%s\"",
                cur.hash,
                items.get(i - 1).label,
                cur.label));
      }
      poolBytesLong += cur.utf8.length;
    }
    long tableBytesLong = HEADER_BYTES + (long) items.size() * ENTRY_BYTES;
    long totalLong = tableBytesLong + poolBytesLong;
    if (totalLong > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("String pool exceeds 2 GiB - 1: " + totalLong);
    }

    int count = items.size();
    int poolBase = (int) tableBytesLong;
    byte[] out = new byte[(int) totalLong];
    KgbConstants.putU32Le(out, 0, count);
    KgbConstants.putU32Le(out, 4, 0);
    int cursor = 0;
    for (int i = 0; i < count; i++) {
      HashedString item = items.get(i);
      int entryOff = HEADER_BYTES + i * ENTRY_BYTES;
      KgbConstants.putU64Le(out, entryOff, item.hash);
      KgbConstants.putU32Le(out, entryOff + 8, cursor);
      KgbConstants.putU32Le(out, entryOff + 12, item.utf8.length);
      if (item.utf8.length > 0) {
        System.arraycopy(item.utf8, 0, out, poolBase + cursor, item.utf8.length);
      }
      cursor += item.utf8.length;
    }
    return out;
  }

  record HashedString(String label, long hash, byte[] utf8) {}

  /** Parses and validates a {@code text/strings.bin} blob from a byte array. */
  public static Pool parse(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    return parse(ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN));
  }

  /** Parses and validates a {@code text/strings.bin} blob backed by {@code buffer} (lazy UTF-8 decode). */
  public static Pool parse(ByteBuffer buffer) {
    Objects.requireNonNull(buffer, "buffer");
    ByteBuffer le = KgbConstants.sliceReadOnlyLe(buffer, buffer.position(), buffer.remaining());
    int total = le.capacity();
    if (total < HEADER_BYTES) {
      throw new IllegalArgumentException("Truncated string pool header: " + total);
    }
    long countLong = le.getInt(0) & 0xFFFFFFFFL;
    int reserved = le.getInt(4);
    if (reserved != 0) {
      throw new IllegalArgumentException("Non-zero string pool reserved field: " + reserved);
    }
    if (countLong > (total - HEADER_BYTES) / ENTRY_BYTES) {
      throw new IllegalArgumentException("String pool entry table overflows buffer: " + countLong);
    }
    int count = (int) countLong;
    int poolBase = HEADER_BYTES + count * ENTRY_BYTES;
    int poolLen = total - poolBase;
    long prevHash = 0;
    for (int i = 0; i < count; i++) {
      int base = HEADER_BYTES + i * ENTRY_BYTES;
      long hash = le.getLong(base);
      if (i > 0 && Long.compareUnsigned(prevHash, hash) >= 0) {
        throw new IllegalArgumentException(
            "String pool hashes not strictly sorted ascending (unsigned) at index " + i);
      }
      prevHash = hash;
      long off = le.getInt(base + 8) & 0xFFFFFFFFL;
      long len = le.getInt(base + 12) & 0xFFFFFFFFL;
      if (off + len > poolLen) {
        throw new IllegalArgumentException("String pool entry " + i + " out of bounds");
      }
    }
    return new Pool(le, count, poolBase);
  }

  /** Immutable read-only view supporting O(log N) unsigned-hash lookup and lazy UTF-8 decoding. */
  public static final class Pool {
    private final ByteBuffer buf;
    private final int count;
    private final int poolBase;

    private Pool(ByteBuffer buf, int count, int poolBase) {
      this.buf = buf;
      this.count = count;
      this.poolBase = poolBase;
    }

    public int size() {
      return count;
    }

    public long symHashAt(int index) {
      checkIndex(index);
      return buf.getLong(HEADER_BYTES + index * ENTRY_BYTES);
    }

    public int utf8LengthAt(int index) {
      checkIndex(index);
      return buf.getInt(HEADER_BYTES + index * ENTRY_BYTES + 12);
    }

    /** Lazily decodes the UTF-8 string at sorted slot {@code index}. */
    public String stringAt(int index) {
      checkIndex(index);
      int base = HEADER_BYTES + index * ENTRY_BYTES;
      int off = buf.getInt(base + 8);
      int len = buf.getInt(base + 12);
      if (len == 0) {
        return "";
      }
      byte[] raw = new byte[len];
      KgbConstants.sliceReadOnlyLe(buf, poolBase + off, len).get(raw);
      return new String(raw, StandardCharsets.UTF_8);
    }

    /** Returns the sorted slot index of {@code symHash} using unsigned comparison, or {@code -1}. */
    public int indexOf(long symHash) {
      int lo = 0;
      int hi = count - 1;
      while (lo <= hi) {
        int mid = (lo + hi) >>> 1;
        long midHash = buf.getLong(HEADER_BYTES + mid * ENTRY_BYTES);
        int cmp = Long.compareUnsigned(midHash, symHash);
        if (cmp < 0) {
          lo = mid + 1;
        } else if (cmp > 0) {
          hi = mid - 1;
        } else {
          return mid;
        }
      }
      return -1;
    }

    public boolean contains(String symId) {
      return indexOf(symHash(symId)) >= 0;
    }

    /** Returns the decoded string for {@code symHash}, or {@code null} if absent. */
    public String lookup(long symHash) {
      int idx = indexOf(symHash);
      return idx >= 0 ? stringAt(idx) : null;
    }

    /** Returns the decoded string for {@code symId}, or {@code null} if absent. */
    public String lookup(String symId) {
      return lookup(symHash(symId));
    }

    private void checkIndex(int index) {
      if (index < 0 || index >= count) {
        throw new IndexOutOfBoundsException("String pool index " + index + " out of 0.." + count);
      }
    }
  }
}
