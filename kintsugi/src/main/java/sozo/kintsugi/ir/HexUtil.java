package sozo.kintsugi.ir;

import java.util.Locale;
import java.util.Objects;

/** Formatting and parsing helpers for lowercase hex strings and SNES {@code $bb:aaaa} addresses. */
public final class HexUtil {
  private HexUtil() {}

  public static String formatOffset(int value) {
    if (value < 0) {
      throw new IllegalArgumentException("Negative offset: " + value);
    }
    return String.format(Locale.ROOT, "0x%06x", value);
  }

  public static String formatU16(int value) {
    if (value < 0 || value > 0xFFFF) {
      throw new IllegalArgumentException("u16 out of range: " + value);
    }
    return String.format(Locale.ROOT, "0x%04x", value);
  }

  public static String formatU8(int value) {
    if (value < 0 || value > 0xFF) {
      throw new IllegalArgumentException("u8 out of range: " + value);
    }
    return String.format(Locale.ROOT, "0x%02x", value);
  }

  public static String formatBusAddr(int snes24) {
    if ((snes24 & ~0xFFFFFF) != 0) {
      throw new IllegalArgumentException("SNES 24-bit address out of range: " + snes24);
    }
    return String.format(Locale.ROOT, "$%02x:%04x", (snes24 >>> 16) & 0xFF, snes24 & 0xFFFF);
  }

  /** Parses an unsigned hexadecimal string prefixed with {@code 0x} or {@code 0X}. */
  public static int parseHexInt(String s) {
    long v = parseHexLong(s);
    if (v > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Hex value exceeds int range: " + s);
    }
    return (int) v;
  }

  /** Parses an unsigned non-negative hexadecimal string prefixed with {@code 0x} or {@code 0X}. */
  public static long parseHexLong(String s) {
    Objects.requireNonNull(s, "s");
    if (s.length() < 3 || s.charAt(0) != '0' || (s.charAt(1) != 'x' && s.charAt(1) != 'X')) {
      throw new IllegalArgumentException("Expected 0x-prefixed hex string: " + s);
    }
    if (s.length() > 17) {
      throw new IllegalArgumentException("Hex string too long: " + s);
    }
    long acc = 0;
    for (int i = 2; i < s.length(); i++) {
      int digit = hexDigit(s.charAt(i));
      if (digit < 0) {
        throw new IllegalArgumentException("Invalid hex digit in: " + s);
      }
      acc = (acc << 4) | digit;
    }
    return acc;
  }

  /** Parses a 24-bit SNES address formatted as {@code $bb:aaaa}. */
  public static int parseBusAddr(String s) {
    Objects.requireNonNull(s, "s");
    if (s.length() != 8 || s.charAt(0) != '$' || s.charAt(3) != ':') {
      throw new IllegalArgumentException("Expected $bb:aaaa SNES address: " + s);
    }
    int bHi = hexDigit(s.charAt(1));
    int bLo = hexDigit(s.charAt(2));
    int a3 = hexDigit(s.charAt(4));
    int a2 = hexDigit(s.charAt(5));
    int a1 = hexDigit(s.charAt(6));
    int a0 = hexDigit(s.charAt(7));
    if ((bHi | bLo | a3 | a2 | a1 | a0) < 0) {
      throw new IllegalArgumentException("Invalid hex digit in SNES address: " + s);
    }
    return (bHi << 20) | (bLo << 16) | (a3 << 12) | (a2 << 8) | (a1 << 4) | a0;
  }

  private static int hexDigit(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
      return 10 + (c - 'a');
    }
    if (c >= 'A' && c <= 'F') {
      return 10 + (c - 'A');
    }
    return -1;
  }
}
