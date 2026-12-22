package sozo.kintsugi.bundle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic {@code u64 sym_hash}-indexed binary pack codec for {@code .pack} chunks inside a
 * {@code .kgb} bundle (e.g. {@code gfx/tiles.pack}, {@code gfx/palettes.pack}, {@code
 * maps/layouts.pack}, {@code maps/metatiles.pack}, {@code audio/songs.pack}).
 *
 * <p>Uses the same 8 B header + {@code count * 16 B} unsigned-sorted {@code (sym_hash, off, len)}
 * table layout as {@link StringPoolCodec} for raw binary payloads, failing closed on any 64-bit
 * hash collision.
 */
public final class IndexedPackCodec {
  public static final int HEADER_BYTES = 8;
  public static final int ENTRY_BYTES = 16;

  private IndexedPackCodec() {}

  public static byte[] encode(Map<String, byte[]> blobsBySymId) {
    Objects.requireNonNull(blobsBySymId, "blobsBySymId");
    List<StringPoolCodec.HashedString> items = new ArrayList<>(blobsBySymId.size());
    for (Map.Entry<String, byte[]> e : blobsBySymId.entrySet()) {
      String symId = Objects.requireNonNull(e.getKey(), "symId");
      byte[] data = Objects.requireNonNull(e.getValue(), "blob for " + symId);
      items.add(new StringPoolCodec.HashedString(symId, KgbConstants.symHash(symId), data));
    }
    return encodeItems(items);
  }

  private static byte[] encodeItems(List<StringPoolCodec.HashedString> input) {
    List<StringPoolCodec.HashedString> items = new ArrayList<>(input);
    items.sort(
        (a, b) -> {
          int c = Long.compareUnsigned(a.hash(), b.hash());
          return c != 0 ? c : a.label().compareTo(b.label());
        });
    long poolBytesLong = 0;
    for (int i = 0; i < items.size(); i++) {
      StringPoolCodec.HashedString cur = items.get(i);
      if (i > 0 && cur.hash() == items.get(i - 1).hash()) {
        throw new IllegalArgumentException(
            String.format(
                Locale.ROOT,
                "Indexed pack u64 sym_hash collision (0x%016x) between \"%s\" and \"%s\"",
                cur.hash(),
                items.get(i - 1).label(),
                cur.label()));
      }
      poolBytesLong += cur.utf8().length;
    }
    long tableBytesLong = HEADER_BYTES + (long) items.size() * ENTRY_BYTES;
    long totalLong = tableBytesLong + poolBytesLong;
    if (totalLong > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Indexed pack exceeds 2 GiB - 1: " + totalLong);
    }
    int count = items.size();
    int poolBase = (int) tableBytesLong;
    byte[] out = new byte[(int) totalLong];
    KgbConstants.putU32Le(out, 0, count);
    KgbConstants.putU32Le(out, 4, 0);
    int cursor = 0;
    for (int i = 0; i < count; i++) {
      StringPoolCodec.HashedString item = items.get(i);
      byte[] data = item.utf8();
      int entryOff = HEADER_BYTES + i * ENTRY_BYTES;
      KgbConstants.putU64Le(out, entryOff, item.hash());
      KgbConstants.putU32Le(out, entryOff + 8, cursor);
      KgbConstants.putU32Le(out, entryOff + 12, data.length);
      if (data.length > 0) {
        System.arraycopy(data, 0, out, poolBase + cursor, data.length);
      }
      cursor += data.length;
    }
    return out;
  }

  public static Pack parse(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    return parse(ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN));
  }

  public static Pack parse(ByteBuffer buffer) {
    Objects.requireNonNull(buffer, "buffer");
    ByteBuffer le = KgbConstants.sliceReadOnlyLe(buffer, buffer.position(), buffer.remaining());
    int total = le.capacity();
    if (total < HEADER_BYTES) {
      throw new IllegalArgumentException("Truncated indexed pack header: " + total);
    }
    long countLong = le.getInt(0) & 0xFFFFFFFFL;
    int reserved = le.getInt(4);
    if (reserved != 0) {
      throw new IllegalArgumentException("Non-zero indexed pack reserved field: " + reserved);
    }
    if (countLong > (total - HEADER_BYTES) / ENTRY_BYTES) {
      throw new IllegalArgumentException("Indexed pack table overflows buffer: " + countLong);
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
            "Indexed pack hashes not strictly sorted ascending (unsigned) at index " + i);
      }
      prevHash = hash;
      long off = le.getInt(base + 8) & 0xFFFFFFFFL;
      long len = le.getInt(base + 12) & 0xFFFFFFFFL;
      if (off + len > poolLen) {
        throw new IllegalArgumentException("Indexed pack entry " + i + " out of bounds");
      }
    }
    return new Pack(le, count, poolBase);
  }

  /** Immutable read-only view supporting O(log N) lookup by {@code sym_hash}. */
  public static final class Pack {
    private final ByteBuffer buf;
    private final int count;
    private final int poolBase;

    private Pack(ByteBuffer buf, int count, int poolBase) {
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
      return indexOf(KgbConstants.symHash(symId)) >= 0;
    }

    public ByteBuffer slice(long symHash) {
      int idx = indexOf(symHash);
      if (idx < 0) {
        return null;
      }
      int base = HEADER_BYTES + idx * ENTRY_BYTES;
      return KgbConstants.sliceReadOnlyLe(buf, poolBase + buf.getInt(base + 8), buf.getInt(base + 12));
    }

    public ByteBuffer slice(String symId) {
      return slice(KgbConstants.symHash(symId));
    }

    public byte[] bytes(String symId) {
      ByteBuffer s = slice(symId);
      if (s == null) {
        return null;
      }
      byte[] out = new byte[s.remaining()];
      s.get(out);
      return out;
    }

    private void checkIndex(int index) {
      if (index < 0 || index >= count) {
        throw new IndexOutOfBoundsException("Indexed pack index " + index + " out of 0.." + count);
      }
    }
  }
}
