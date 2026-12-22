package sozo.kintsugi.rom;

/** SNES cartridge ROM mapping mode decoded from the internal header byte at {@code $FFD5}. */
public enum MapMode {
  LOROM("LoROM"),
  HIROM("HiROM"),
  EXLOROM("ExLoROM"),
  EXHIROM("ExHiROM"),
  SA1("SA-1"),
  SPC7110("SPC7110"),
  UNKNOWN("Unknown");

  private final String displayName;

  MapMode(String displayName) {
    this.displayName = displayName;
  }

  public String displayName() {
    return displayName;
  }

  /** Decodes the mapping mode, ignoring the FastROM speed bit ({@code 0x10}). */
  public static MapMode fromByte(int mapModeByte) {
    return switch (mapModeByte & 0xEF) {
      case 0x20 -> LOROM;
      case 0x21 -> HIROM;
      case 0x22 -> EXLOROM;
      case 0x23 -> SA1;
      case 0x25 -> EXHIROM;
      case 0x2A -> SPC7110;
      default -> UNKNOWN;
    };
  }

  /** Returns {@code true} if the FastROM bit ({@code 0x10}) is set in {@code $FFD5}. */
  public static boolean isFastRom(int mapModeByte) {
    return (mapModeByte & 0x10) != 0;
  }
}
