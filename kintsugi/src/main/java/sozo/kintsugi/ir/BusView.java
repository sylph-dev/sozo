package sozo.kintsugi.ir;

import java.util.Objects;

/** SNES CPU bus mirror window used when converting between physical file offsets and 24-bit addresses. */
public enum BusView {
  FAST_HI("FAST_HI"),
  HIROM_FULL("HIROM_FULL"),
  EX_SLOW("EX_SLOW"),
  LOROM_FAST("LOROM_FAST"),
  LOROM_SLOW("LOROM_SLOW");

  private final String wireName;

  BusView(String wireName) {
    this.wireName = wireName;
  }

  public String wireName() {
    return wireName;
  }

  /** Converts a headerless physical ROM file offset to a 24-bit SNES address in this view. */
  public int toSnes24(int fileOffset) {
    if (fileOffset < 0) {
      throw new IllegalArgumentException("Negative file offset: " + fileOffset);
    }
    return switch (this) {
      case FAST_HI -> {
        int addr = fileOffset & 0xFFFF;
        if (fileOffset >= 0x400000 || addr < 0x8000) {
          throw new IllegalArgumentException(
              "Offset " + HexUtil.formatOffset(fileOffset) + " not addressable via FAST_HI");
        }
        yield ((0x80 + (fileOffset >>> 16)) << 16) | addr;
      }
      case HIROM_FULL -> {
        if (fileOffset >= 0x400000) {
          throw new IllegalArgumentException(
              "Offset " + HexUtil.formatOffset(fileOffset) + " not addressable via HIROM_FULL");
        }
        yield ((0xC0 + (fileOffset >>> 16)) << 16) | (fileOffset & 0xFFFF);
      }
      case EX_SLOW -> {
        if (fileOffset < 0x400000 || fileOffset >= 0x7E0000) {
          throw new IllegalArgumentException(
              "Offset " + HexUtil.formatOffset(fileOffset) + " not addressable via EX_SLOW");
        }
        yield ((0x40 + ((fileOffset - 0x400000) >>> 16)) << 16) | (fileOffset & 0xFFFF);
      }
      case LOROM_FAST -> {
        if (fileOffset >= 0x400000) {
          throw new IllegalArgumentException(
              "Offset " + HexUtil.formatOffset(fileOffset) + " not addressable via LOROM_FAST");
        }
        yield ((0x80 + (fileOffset >>> 15)) << 16) | (0x8000 | (fileOffset & 0x7FFF));
      }
      case LOROM_SLOW -> {
        if (fileOffset >= 0x3F0000) {
          throw new IllegalArgumentException(
              "Offset " + HexUtil.formatOffset(fileOffset) + " not addressable via LOROM_SLOW");
        }
        yield ((fileOffset >>> 15) << 16) | (0x8000 | (fileOffset & 0x7FFF));
      }
    };
  }

  /** Converts a 24-bit SNES address in this view back to a headerless physical ROM file offset. */
  public int toFileOffset(int snes24) {
    int bank = (snes24 >>> 16) & 0xFF;
    int addr = snes24 & 0xFFFF;
    return switch (this) {
      case FAST_HI -> {
        if (bank < 0x80 || bank > 0xBF || addr < 0x8000) {
          throw new IllegalArgumentException(
              "Address " + HexUtil.formatBusAddr(snes24) + " outside FAST_HI");
        }
        yield ((bank - 0x80) << 16) | addr;
      }
      case HIROM_FULL -> {
        if (bank < 0xC0 || bank > 0xFF) {
          throw new IllegalArgumentException(
              "Address " + HexUtil.formatBusAddr(snes24) + " outside HIROM_FULL");
        }
        yield ((bank - 0xC0) << 16) | addr;
      }
      case EX_SLOW -> {
        if (bank < 0x40 || bank > 0x7D) {
          throw new IllegalArgumentException(
              "Address " + HexUtil.formatBusAddr(snes24) + " outside EX_SLOW");
        }
        yield 0x400000 | ((bank - 0x40) << 16) | addr;
      }
      case LOROM_FAST -> {
        if (bank < 0x80 || bank > 0xFF || addr < 0x8000) {
          throw new IllegalArgumentException(
              "Address " + HexUtil.formatBusAddr(snes24) + " outside LOROM_FAST");
        }
        yield ((bank - 0x80) << 15) | (addr & 0x7FFF);
      }
      case LOROM_SLOW -> {
        if (bank > 0x7D || addr < 0x8000) {
          throw new IllegalArgumentException(
              "Address " + HexUtil.formatBusAddr(snes24) + " outside LOROM_SLOW");
        }
        yield (bank << 15) | (addr & 0x7FFF);
      }
    };
  }

  /** Formats {@code fileOffset} as lowercase {@code $bb:aaaa} in this bus view. */
  public String formatBusAddr(int fileOffset) {
    return HexUtil.formatBusAddr(toSnes24(fileOffset));
  }

  /** Returns the canonical HiROM bus view for a 2–4 MiB Fast HiROM file offset. */
  public static BusView defaultForFastHiRom(int fileOffset) {
    return (fileOffset & 0xFFFF) >= 0x8000 ? FAST_HI : HIROM_FULL;
  }

  public static BusView fromWireName(String name) {
    Objects.requireNonNull(name, "name");
    return switch (name) {
      case "FAST_HI" -> FAST_HI;
      case "HIROM_FULL" -> HIROM_FULL;
      case "EX_SLOW" -> EX_SLOW;
      case "LOROM_FAST" -> LOROM_FAST;
      case "LOROM_SLOW" -> LOROM_SLOW;
      default -> throw new IllegalArgumentException("Unknown BusView: " + name);
    };
  }
}
