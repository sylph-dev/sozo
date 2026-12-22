package sozo.kintsugi.ir;

import java.util.Objects;

/** The 12 typed symbolic relocation kinds defined by Lifted Format v0. */
public enum RelocKind {
  ABS16("ABS16", 2),
  ABS16_OFFSET("ABS16_OFFSET", 2),
  LONG24("LONG24", 3),
  LONG24_OFFSET("LONG24_OFFSET", 3),
  REL8("REL8", 1),
  REL16("REL16", 2),
  BYTE_LO("BYTE_LO", 1),
  BYTE_HI("BYTE_HI", 1),
  BANK8("BANK8", 1),
  BANK16_ZEXT("BANK16_ZEXT", 2),
  VIRTUAL_PTR24("VIRTUAL_PTR24", 3),
  PTR16_SENTINEL("PTR16_SENTINEL", 2);

  private final String wireName;
  private final int widthBytes;

  RelocKind(String wireName, int widthBytes) {
    this.wireName = wireName;
    this.widthBytes = widthBytes;
  }

  public String wireName() {
    return wireName;
  }

  /** Number of ROM bytes patched by this relocation. */
  public int widthBytes() {
    return widthBytes;
  }

  public static RelocKind fromWireName(String name) {
    Objects.requireNonNull(name, "name");
    return switch (name) {
      case "ABS16" -> ABS16;
      case "ABS16_OFFSET" -> ABS16_OFFSET;
      case "LONG24" -> LONG24;
      case "LONG24_OFFSET" -> LONG24_OFFSET;
      case "REL8" -> REL8;
      case "REL16" -> REL16;
      case "BYTE_LO" -> BYTE_LO;
      case "BYTE_HI" -> BYTE_HI;
      case "BANK8" -> BANK8;
      case "BANK16_ZEXT" -> BANK16_ZEXT;
      case "VIRTUAL_PTR24" -> VIRTUAL_PTR24;
      case "PTR16_SENTINEL" -> PTR16_SENTINEL;
      default -> throw new IllegalArgumentException("Unknown RelocKind: " + name);
    };
  }
}
