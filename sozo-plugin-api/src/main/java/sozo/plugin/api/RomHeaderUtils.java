package sozo.plugin.api;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/** Utilities for reading SNES internal ROM headers and stripping optional 512-byte SMC headers. */
public final class RomHeaderUtils {

  public static final int SMC_HEADER_BYTES = 512;
  public static final int LOROM_HEADER_OFFSET = 0x7FC0;
  public static final int HIROM_HEADER_OFFSET = 0xFFC0;
  public static final int TITLE_LENGTH = 21;

  private RomHeaderUtils() {}

  /** Returns {@code true} if {@code romBytes} carries a 512-byte SMC copier header. */
  public static boolean hasSmcHeader(byte[] romBytes) {
    Objects.requireNonNull(romBytes, "romBytes");
    return romBytes.length >= SMC_HEADER_BYTES && (romBytes.length % 1024) == SMC_HEADER_BYTES;
  }

  /**
   * Returns headerless ROM bytes, stripping a leading 512-byte SMC copier header when present.
   */
  public static byte[] stripSmcHeader(byte[] romBytes) {
    Objects.requireNonNull(romBytes, "romBytes");
    if (hasSmcHeader(romBytes)) {
      return Arrays.copyOfRange(romBytes, SMC_HEADER_BYTES, romBytes.length);
    }
    return romBytes;
  }

  /** Reads the 21-byte SNES internal title as ISO-8859-1, or {@code ""} if out of bounds. */
  public static String readInternalTitle(byte[] headerlessRom, int headerOffset) {
    Objects.requireNonNull(headerlessRom, "headerlessRom");
    if (headerOffset < 0 || headerOffset + TITLE_LENGTH > headerlessRom.length) {
      return "";
    }
    return new String(headerlessRom, headerOffset, TITLE_LENGTH, StandardCharsets.ISO_8859_1);
  }

  /** Reads the SNES map-mode byte ({@code headerOffset + 0x15}), or {@code -1} if out of bounds. */
  public static int readMapMode(byte[] headerlessRom, int headerOffset) {
    Objects.requireNonNull(headerlessRom, "headerlessRom");
    int idx = headerOffset + 0x15;
    if (headerOffset < 0 || idx >= headerlessRom.length) {
      return -1;
    }
    return headerlessRom[idx] & 0xFF;
  }

  /** Reads the 16-bit little-endian checksum complement ({@code headerOffset + 0x1C}). */
  public static int readChecksumComplement(byte[] headerlessRom, int headerOffset) {
    return readU16Le(headerlessRom, headerOffset + 0x1C);
  }

  /** Reads the 16-bit little-endian checksum ({@code headerOffset + 0x1E}). */
  public static int readChecksum(byte[] headerlessRom, int headerOffset) {
    return readU16Le(headerlessRom, headerOffset + 0x1E);
  }

  /** Returns {@code true} if {@code (complement ^ checksum) == 0xFFFF} at {@code headerOffset}. */
  public static boolean hasValidChecksumComplement(byte[] headerlessRom, int headerOffset) {
    if (headerOffset < 0 || headerOffset + 0x20 > headerlessRom.length) {
      return false;
    }
    int comp = readChecksumComplement(headerlessRom, headerOffset);
    int chk = readChecksum(headerlessRom, headerOffset);
    return (comp ^ chk) == 0xFFFF;
  }

  public static int readU16Le(byte[] data, int offset) {
    if (offset < 0 || offset + 2 > data.length) {
      throw new IndexOutOfBoundsException("Cannot read u16le at offset " + offset);
    }
    return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
  }

  public static int readU24Le(byte[] data, int offset) {
    if (offset < 0 || offset + 3 > data.length) {
      throw new IndexOutOfBoundsException("Cannot read u24le at offset " + offset);
    }
    return (data[offset] & 0xFF)
        | ((data[offset + 1] & 0xFF) << 8)
        | ((data[offset + 2] & 0xFF) << 16);
  }
}
