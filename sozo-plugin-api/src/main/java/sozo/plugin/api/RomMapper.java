package sozo.plugin.api;

/** Standard Super Famicom (SNES) cartridge memory mapping modes. */
public enum RomMapper {
  LOROM(0x20, 0x7FC0),
  HIROM(0x21, 0xFFC0),
  FAST_LOROM(0x30, 0x7FC0),
  FAST_HIROM(0x31, 0xFFC0),
  EXHIROM(0x35, 0x40FFC0),
  SA1(0x23, 0x7FC0),
  SDD1(0x32, 0x7FC0);

  private final int mapModeByte;
  private final int headerOffset;

  RomMapper(int mapModeByte, int headerOffset) {
    this.mapModeByte = mapModeByte;
    this.headerOffset = headerOffset;
  }

  public int mapModeByte() {
    return mapModeByte;
  }

  public int headerOffset() {
    return headerOffset;
  }
}
