package sozo.kintsugi.bundle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.codec.audio.BrrCodec;
import sozo.kintsugi.codec.audio.BrrCodec.BrrChain;

/**
 * Runtime reader and encoder for {@code audio/brr.bin}, matching {@link
 * BrrCodec#encodeRuntimeBlob(BrrChain)}.
 *
 * <p>Wire format (all integers little-endian):
 *
 * <pre>
 * Header (8 B):
 *   0x00  count     u32
 *   0x04  reserved  u32 (= 0)
 * Entries (count * 12 B):
 *   +0x00 off       u32 (relative to 8 + count * 12)
 *   +0x04 len       u32 (multiple of 9)
 *   +0x08 flags     u32 (bit 0 = BrrCodec.RUNTIME_FLAG_LOOPED)
 * Pool:
 *   concatenated raw 9-byte S-DSP BRR blocks
 * </pre>
 */
public final class BrrRuntimeCodec {
  public static final int HEADER_BYTES = 8;
  public static final int ENTRY_BYTES = 12;

  private BrrRuntimeCodec() {}

  public record Entry(int index, int offset, int length, int flags) {
    public boolean isLooped() {
      return (flags & BrrCodec.RUNTIME_FLAG_LOOPED) != 0;
    }
  }

  /** Encodes a decoded {@link BrrChain} using {@link BrrCodec#encodeRuntimeBlob(BrrChain)}. */
  public static byte[] encode(BrrChain chain) {
    return BrrCodec.encodeRuntimeBlob(Objects.requireNonNull(chain, "chain"));
  }

  /**
   * Encodes raw stitched BRR payloads (e.g. read from {@code audio/brr/sample_NN.brr}), matching
   * {@link #encode(BrrChain)} byte-for-byte.
   */
  public static byte[] encode(List<byte[]> payloads) {
    Objects.requireNonNull(payloads, "payloads");
    int count = payloads.size();
    long payloadBytesLong = 0;
    for (int i = 0; i < count; i++) {
      byte[] d = Objects.requireNonNull(payloads.get(i), "payload[" + i + "]");
      if ((d.length % BrrCodec.BRR_BLOCK_BYTES) != 0) {
        throw new IllegalArgumentException(
            "BRR sample " + i + " length " + d.length + " is not a multiple of 9");
      }
      payloadBytesLong += d.length;
    }
    long tableBytesLong = HEADER_BYTES + (long) count * ENTRY_BYTES;
    long totalLong = tableBytesLong + payloadBytesLong;
    if (totalLong > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("BRR runtime blob exceeds 2 GiB - 1: " + totalLong);
    }
    int poolBase = (int) tableBytesLong;
    byte[] out = new byte[(int) totalLong];
    KgbConstants.putU32Le(out, 0, count);
    KgbConstants.putU32Le(out, 4, 0);
    int cursor = 0;
    for (int i = 0; i < count; i++) {
      byte[] d = payloads.get(i);
      int base = HEADER_BYTES + i * ENTRY_BYTES;
      KgbConstants.putU32Le(out, base, cursor);
      KgbConstants.putU32Le(out, base + 4, d.length);
      KgbConstants.putU32Le(out, base + 8, BrrCodec.isLooped(d) ? BrrCodec.RUNTIME_FLAG_LOOPED : 0);
      if (d.length > 0) {
        System.arraycopy(d, 0, out, poolBase + cursor, d.length);
      }
      cursor += d.length;
    }
    return out;
  }

  public static Bank parse(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    return parse(ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN));
  }

  public static Bank parse(ByteBuffer buffer) {
    Objects.requireNonNull(buffer, "buffer");
    ByteBuffer le = KgbConstants.sliceReadOnlyLe(buffer, buffer.position(), buffer.remaining());
    int total = le.capacity();
    if (total < HEADER_BYTES) {
      throw new IllegalArgumentException("Truncated BRR runtime header: " + total);
    }
    long countLong = le.getInt(0) & 0xFFFFFFFFL;
    int reserved = le.getInt(4);
    if (reserved != 0) {
      throw new IllegalArgumentException("Non-zero BRR runtime reserved field: " + reserved);
    }
    if (countLong > (total - HEADER_BYTES) / ENTRY_BYTES) {
      throw new IllegalArgumentException("BRR runtime table overflows buffer: " + countLong);
    }
    int count = (int) countLong;
    int poolBase = HEADER_BYTES + count * ENTRY_BYTES;
    int poolLen = total - poolBase;
    for (int i = 0; i < count; i++) {
      int base = HEADER_BYTES + i * ENTRY_BYTES;
      long off = le.getInt(base) & 0xFFFFFFFFL;
      long len = le.getInt(base + 4) & 0xFFFFFFFFL;
      int flags = le.getInt(base + 8);
      if ((flags & ~BrrCodec.RUNTIME_FLAG_LOOPED) != 0) {
        throw new IllegalArgumentException("Unknown BRR runtime entry flags at " + i + ": " + flags);
      }
      if ((len % BrrCodec.BRR_BLOCK_BYTES) != 0) {
        throw new IllegalArgumentException("BRR runtime entry " + i + " length not multiple of 9: " + len);
      }
      if (off + len > poolLen) {
        throw new IllegalArgumentException("BRR runtime entry " + i + " out of bounds");
      }
    }
    return new Bank(le, count, poolBase);
  }

  /** Immutable lazy view over an {@code audio/brr.bin} blob. */
  public static final class Bank {
    private final ByteBuffer buf;
    private final int count;
    private final int poolBase;

    private Bank(ByteBuffer buf, int count, int poolBase) {
      this.buf = buf;
      this.count = count;
      this.poolBase = poolBase;
    }

    public int count() {
      return count;
    }

    public Entry entry(int index) {
      checkIndex(index);
      int base = HEADER_BYTES + index * ENTRY_BYTES;
      return new Entry(index, buf.getInt(base), buf.getInt(base + 4), buf.getInt(base + 8));
    }

    public ByteBuffer sampleSlice(int index) {
      Entry e = entry(index);
      return KgbConstants.sliceReadOnlyLe(buf, poolBase + e.offset(), e.length());
    }

    public byte[] sampleBytes(int index) {
      Entry e = entry(index);
      byte[] out = new byte[e.length()];
      if (out.length > 0) {
        KgbConstants.sliceReadOnlyLe(buf, poolBase + e.offset(), e.length()).get(out);
      }
      return out;
    }

    private void checkIndex(int index) {
      if (index < 0 || index >= count) {
        throw new IndexOutOfBoundsException("BRR index " + index + " out of 0.." + count);
      }
    }
  }
}
