package sozo.kintsugi.codec.palette;

import java.util.Locale;
import sozo.kintsugi.codec.table.TableBinary;

/**
 * Exact SNES 15-bit {@code BGR555} ({@code xbbbbbgggggrrrrr}) helpers. Preserves bit 15 verbatim in
 * 16-bit hex ({@code "0x0000".."0xffff"}) for byte-exact round-tripping across ROMs (R3/R7).
 */
public final class Bgr555 {
  private Bgr555() {}

  public static int red5(int word) {
    return word & 0x1F;
  }

  public static int green5(int word) {
    return (word >>> 5) & 0x1F;
  }

  public static int blue5(int word) {
    return (word >>> 10) & 0x1F;
  }

  public static boolean bit15(int word) {
    return (word & 0x8000) != 0;
  }

  public static int pack(int r5, int g5, int b5) {
    return packWithBit15(r5, g5, b5, false);
  }

  public static int packWithBit15(int r5, int g5, int b5, boolean bit15) {
    if ((r5 & ~0x1F) != 0 || (g5 & ~0x1F) != 0 || (b5 & ~0x1F) != 0) {
      throw new IllegalArgumentException(
          "BGR555 channels must be 0..31: (" + r5 + ", " + g5 + ", " + b5 + ")");
    }
    return (bit15 ? 0x8000 : 0) | (b5 << 10) | (g5 << 5) | r5;
  }

  /** Expands one 5-bit channel (0..31) to 8 bits (0..255) via bit replication. */
  public static int channel5To8(int c5) {
    int c = c5 & 0x1F;
    return (c << 3) | (c >>> 2);
  }

  /** Canonical lowercase 16-bit hex literal ({@code "0x0000".."0xffff"}) preserving bit 15. */
  public static String toHex16(int word) {
    return TableBinary.hex16(word);
  }

  public static int parseHex16(String hex) {
    return TableBinary.parseHex(hex, 0xFFFF, "bgr555");
  }

  /** Read-only 24-bit sRGB preview string ({@code "#rrggbb"}) derived via bit replication. */
  public static String toPreviewRgb(int word) {
    return String.format(
        Locale.ROOT,
        "#%02x%02x%02x",
        channel5To8(red5(word)),
        channel5To8(green5(word)),
        channel5To8(blue5(word)));
  }
}
