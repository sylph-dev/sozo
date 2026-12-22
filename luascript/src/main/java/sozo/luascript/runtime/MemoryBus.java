package sozo.luascript.runtime;

/** Minimal 24-bit byte-addressable SNES memory bus for {@link MiniCpu65816}. */
public interface MemoryBus {
  int read8(int addr24);

  void write8(int addr24, int value);
}
