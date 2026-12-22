package sozo.sozomap.ir;

import java.util.Locale;

/**
 * Clean-room symbolic names and RGBA preview colors for canonical 4-bit metatile collision codes
 * ({@code 0..15}, stored in bit 9 of each metatile's {@code tl/tr/bl/br} 8x8 tile words).
 */
public enum CollisionType {
  OPEN(0, "open", 0x00, 0x00, 0x00, 0x00),
  CODE_01(1, "code_01", 0x40, 0x90, 0xFF, 0x88),
  CODE_02(2, "code_02", 0x40, 0xD0, 0xA0, 0x88),
  CODE_03(3, "code_03", 0x70, 0xC0, 0x40, 0x88),
  CODE_04(4, "code_04", 0xC0, 0xC0, 0x40, 0x88),
  CODE_05(5, "code_05", 0xFF, 0xA0, 0x30, 0x88),
  SLOPE_NE(6, "slope_ne", 0xFF, 0xC8, 0x20, 0xA0),
  CODE_07(7, "code_07", 0xE0, 0x70, 0xA0, 0x90),
  CODE_08(8, "code_08", 0xB0, 0x60, 0xE0, 0x90),
  SLOPE_NW(9, "slope_nw", 0xFF, 0x90, 0x20, 0xA0),
  CODE_0A(10, "code_0a", 0x40, 0xB0, 0xE0, 0x90),
  CODE_0B(11, "code_0b", 0x80, 0x80, 0xFF, 0x90),
  CODE_0C(12, "code_0c", 0xFF, 0x60, 0x60, 0x98),
  CODE_0D(13, "code_0d", 0xE0, 0x40, 0x80, 0x98),
  CODE_0E(14, "code_0e", 0xC0, 0x30, 0x30, 0xA8),
  SOLID(15, "solid", 0xFF, 0x28, 0x28, 0xB0);

  private static final CollisionType[] BY_CODE = values();

  private final int code;
  private final String id;
  private final int r;
  private final int g;
  private final int b;
  private final int a;

  CollisionType(int code, String id, int r, int g, int b, int a) {
    this.code = code;
    this.id = id;
    this.r = r;
    this.g = g;
    this.b = b;
    this.a = a;
  }

  public int code() {
    return code;
  }

  public String id() {
    return id;
  }

  public int red() {
    return r;
  }

  public int green() {
    return g;
  }

  public int blue() {
    return b;
  }

  public int alpha() {
    return a;
  }

  public static CollisionType fromCode(int code) {
    if (code < 0 || code > 15) {
      throw new IllegalArgumentException("Collision code out of range [0..15]: " + code);
    }
    return BY_CODE[code];
  }

  public static int parseCodeOrName(String token) {
    if (token == null || token.trim().isEmpty()) {
      throw new IllegalArgumentException("Empty collision token");
    }
    String s = token.trim().toLowerCase(Locale.ROOT);
    for (CollisionType t : BY_CODE) {
      if (t.id.equals(s) || t.name().toLowerCase(Locale.ROOT).equals(s)) {
        return t.code;
      }
    }
    int v = s.startsWith("0x") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
    return fromCode(v).code();
  }
}
