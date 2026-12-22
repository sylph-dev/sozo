package sozo.sozostudio;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * Pure-Java PNG chunk helper for serving indexed-color atlases and sprite frames with index-0
 * transparency ({@code tRNS} chunk) while preserving {@code IndexedPng.decode} compatibility.
 */
public final class PngUtil {
  private static final byte[] PNG_SIG = {
    (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A
  };
  private static final byte[] TRNS_ZERO_CHUNK = buildTrnsZeroChunk();

  private PngUtil() {}

  /**
   * Returns a copy of {@code png} with a 1-byte {@code tRNS=[0x00]} chunk inserted immediately
   * after {@code PLTE} when {@code png} is an indexed-color (color type 3) PNG that does not
   * already carry a {@code tRNS} chunk. Returns {@code png} unchanged otherwise.
   *
   * <p>When {@code requireMagentaKey} is true, the chunk is only added if palette entry 0 equals
   * {@code #ff00ff}.
   */
  public static byte[] withIndexZeroTransparency(byte[] png, boolean requireMagentaKey) {
    if (png == null || png.length < PNG_SIG.length + 12) {
      return png;
    }
    for (int i = 0; i < PNG_SIG.length; i++) {
      if (png[i] != PNG_SIG[i]) {
        return png;
      }
    }
    int pos = PNG_SIG.length;
    boolean indexed = false;
    int plteEnd = -1;
    while (pos <= png.length - 12) {
      long lenLong = readU32Be(png, pos);
      if (lenLong > png.length - pos - 12) {
        return png;
      }
      int len = (int) lenLong;
      int typeOff = pos + 4;
      int dataOff = pos + 8;
      int nextPos = dataOff + len + 4;
      if (matchesType(png, typeOff, 'I', 'H', 'D', 'R')) {
        if (len != 13 || (png[dataOff + 9] & 0xFF) != 3) {
          return png;
        }
        indexed = true;
      } else if (matchesType(png, typeOff, 'P', 'L', 'T', 'E')) {
        if (len < 3) {
          return png;
        }
        if (requireMagentaKey) {
          int r = png[dataOff] & 0xFF;
          int g = png[dataOff + 1] & 0xFF;
          int b = png[dataOff + 2] & 0xFF;
          if (r != 0xFF || g != 0x00 || b != 0xFF) {
            return png;
          }
        }
        plteEnd = nextPos;
      } else if (matchesType(png, typeOff, 't', 'R', 'N', 'S')) {
        return png;
      } else if (matchesType(png, typeOff, 'I', 'D', 'A', 'T')
          || matchesType(png, typeOff, 'I', 'E', 'N', 'D')) {
        break;
      }
      pos = nextPos;
    }
    if (!indexed || plteEnd < 0) {
      return png;
    }
    byte[] out = new byte[png.length + TRNS_ZERO_CHUNK.length];
    System.arraycopy(png, 0, out, 0, plteEnd);
    System.arraycopy(TRNS_ZERO_CHUNK, 0, out, plteEnd, TRNS_ZERO_CHUNK.length);
    System.arraycopy(png, plteEnd, out, plteEnd + TRNS_ZERO_CHUNK.length, png.length - plteEnd);
    return out;
  }

  private static byte[] buildTrnsZeroChunk() {
    byte[] type = "tRNS".getBytes(StandardCharsets.US_ASCII);
    byte[] chunk = new byte[13];
    chunk[0] = 0;
    chunk[1] = 0;
    chunk[2] = 0;
    chunk[3] = 1;
    System.arraycopy(type, 0, chunk, 4, 4);
    chunk[8] = 0;
    CRC32 crc = new CRC32();
    crc.update(chunk, 4, 5);
    int v = (int) crc.getValue();
    chunk[9] = (byte) ((v >>> 24) & 0xFF);
    chunk[10] = (byte) ((v >>> 16) & 0xFF);
    chunk[11] = (byte) ((v >>> 8) & 0xFF);
    chunk[12] = (byte) (v & 0xFF);
    return chunk;
  }

  private static boolean matchesType(byte[] buf, int off, char a, char b, char c, char d) {
    return buf[off] == (byte) a
        && buf[off + 1] == (byte) b
        && buf[off + 2] == (byte) c
        && buf[off + 3] == (byte) d;
  }

  private static long readU32Be(byte[] buf, int off) {
    return ((buf[off] & 0xFFL) << 24)
        | ((buf[off + 1] & 0xFFL) << 16)
        | ((buf[off + 2] & 0xFFL) << 8)
        | (buf[off + 3] & 0xFFL);
  }
}
