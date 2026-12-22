package sozo.luascript.runtime;

import java.util.Arrays;

/** Simple deterministic 65C816 flat WRAM + ROM {@link MemoryBus} for testing and sandboxing. */
public final class FlatMemoryBus implements MemoryBus {
  private final byte[] wram = new byte[0x20000]; // $7E:$0000..$7F:$FFFF (128 KiB)
  private final byte[] rom;

  public FlatMemoryBus(byte[] rom) {
    this.rom = rom == null ? new byte[0x80000] : rom.clone();
  }

  public FlatMemoryBus() {
    this(new byte[0x80000]);
  }

  public void loadCode(int bank, int addr16, byte[] code) {
    for (int i = 0; i < code.length; i++) {
      int a24 = ((bank & 0xFF) << 16) | ((addr16 + i) & 0xFFFF);
      if ((bank & 0xFE) == 0x7E) {
        wram[((bank & 1) << 16) | ((addr16 + i) & 0xFFFF)] = code[i];
      } else {
        int off = mapRomOffset(a24);
        if (off >= 0 && off < rom.length) {
          rom[off] = code[i];
        }
      }
    }
  }

  public void clearWram() {
    Arrays.fill(wram, (byte) 0);
  }

  @Override
  public int read8(int addr24) {
    int bank = (addr24 >>> 16) & 0xFF;
    int addr = addr24 & 0xFFFF;
    if (bank == 0x7E || bank == 0x7F) {
      return wram[((bank - 0x7E) << 16) | addr] & 0xFF;
    }
    if ((bank <= 0x3F || (bank >= 0x80 && bank <= 0xBF)) && addr < 0x2000) {
      return wram[addr] & 0xFF;
    }
    int off = mapRomOffset(addr24);
    if (off >= 0 && off < rom.length) {
      return rom[off] & 0xFF;
    }
    return 0;
  }

  @Override
  public void write8(int addr24, int value) {
    int bank = (addr24 >>> 16) & 0xFF;
    int addr = addr24 & 0xFFFF;
    if (bank == 0x7E || bank == 0x7F) {
      wram[((bank - 0x7E) << 16) | addr] = (byte) value;
    } else if ((bank <= 0x3F || (bank >= 0x80 && bank <= 0xBF)) && addr < 0x2000) {
      wram[addr] = (byte) value;
    }
  }

  private static int mapRomOffset(int addr24) {
    int bank = (addr24 >>> 16) & 0xFF;
    int addr = addr24 & 0xFFFF;
    if (bank >= 0xC0) {
      return ((bank - 0xC0) << 16) | addr;
    }
    if (bank >= 0x80 && bank <= 0xBF && addr >= 0x8000) {
      return ((bank - 0x80) << 16) | addr;
    }
    if (bank <= 0x3F && addr >= 0x8000) {
      return (bank << 16) | addr;
    }
    return -1;
  }
}
