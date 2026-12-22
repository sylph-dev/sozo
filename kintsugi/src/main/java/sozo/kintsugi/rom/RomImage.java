package sozo.kintsugi.rom;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable headerless SNES ROM image with parsed internal header and integrity metadata.
 *
 * <p>Accepts raw {@code .sfc}/{@code .smc} dumps and strips an optional 512-byte copier header
 * (detected when {@code (rawLength % 1024) == 512}) before parsing, checksumming, and hashing.
 */
public final class RomImage {
  public static final int COPIER_HEADER_BYTES = 512;
  public static final int MIN_ROM_BYTES = 0x8000;
  public static final int MAX_ROM_BYTES = 16 * 1024 * 1024;

  public static final int LOROM_HEADER_OFFSET = 0x007FC0;
  public static final int HIROM_HEADER_OFFSET = 0x00FFC0;
  public static final int EXHIROM_HEADER_OFFSET = 0x40FFC0;

  private static final int HEADER_SIZE_BYTES = 0x40;
  private static final int TITLE_LENGTH = 21;
  private static final int EXTENDED_LICENSEE_CODE = 0x33;
  private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

  private final byte[] bytes;
  private final boolean hadCopierHeader;
  private final RomHeader header;
  private final int computedChecksum;
  private final String sha256;

  private RomImage(
      byte[] headerlessBytes,
      boolean hadCopierHeader,
      RomHeader header,
      int computedChecksum,
      String sha256) {
    this.bytes = headerlessBytes;
    this.hadCopierHeader = hadCopierHeader;
    this.header = header;
    this.computedChecksum = computedChecksum;
    this.sha256 = sha256;
  }

  /** Loads a SNES ROM from {@code path}, enforcing {@link #MAX_ROM_BYTES} (+ copier header). */
  public static RomImage load(Path path) throws IOException {
    Objects.requireNonNull(path, "path");
    if (!Files.isRegularFile(path)) {
      throw new IOException("ROM file not found: " + path);
    }
    int maxRead = MAX_ROM_BYTES + COPIER_HEADER_BYTES;
    long fileSize = Files.size(path);
    if (fileSize > maxRead) {
      throw new IllegalArgumentException(
          "ROM file exceeds maximum supported size (" + maxRead + " bytes): " + fileSize);
    }
    int initialCap = (int) Math.max(MIN_ROM_BYTES, Math.min(fileSize, maxRead));
    ByteArrayOutputStream out = new ByteArrayOutputStream(initialCap);
    byte[] buf = new byte[16 * 1024];
    long total = 0;
    try (InputStream in = Files.newInputStream(path)) {
      int n;
      while ((n = in.read(buf)) != -1) {
        total += n;
        if (total > maxRead) {
          throw new IllegalArgumentException(
              "ROM stream exceeds maximum supported size (" + maxRead + " bytes)");
        }
        out.write(buf, 0, n);
      }
    }
    return fromBytesInternal(out.toByteArray(), false);
  }

  /** Wraps a defensive copy of {@code rawBytes}, stripping a 512-byte copier header if present. */
  public static RomImage fromBytes(byte[] rawBytes) {
    Objects.requireNonNull(rawBytes, "rawBytes");
    return fromBytesInternal(rawBytes, true);
  }

  private static RomImage fromBytesInternal(byte[] rawBytes, boolean copyIfUnstripped) {
    boolean hasCopierHeader =
        rawBytes.length >= MIN_ROM_BYTES + COPIER_HEADER_BYTES
            && (rawBytes.length % 1024) == COPIER_HEADER_BYTES;
    int strippedLength = hasCopierHeader ? rawBytes.length - COPIER_HEADER_BYTES : rawBytes.length;
    if (strippedLength < MIN_ROM_BYTES) {
      throw new IllegalArgumentException(
          "ROM image too small (" + strippedLength + " bytes; minimum " + MIN_ROM_BYTES + ")");
    }
    if (strippedLength > MAX_ROM_BYTES) {
      throw new IllegalArgumentException(
          "ROM image exceeds maximum supported size ("
              + MAX_ROM_BYTES
              + " bytes): "
              + strippedLength);
    }
    byte[] rom;
    if (hasCopierHeader) {
      rom = Arrays.copyOfRange(rawBytes, COPIER_HEADER_BYTES, rawBytes.length);
    } else if (copyIfUnstripped) {
      rom = rawBytes.clone();
    } else {
      rom = rawBytes;
    }

    int computedChecksum = computeChecksum(rom);
    int headerOffset = detectHeaderOffset(rom, computedChecksum);
    RomHeader header = parseHeader(rom, headerOffset);
    String sha256 = sha256Hex(rom);
    return new RomImage(rom, hasCopierHeader, header, computedChecksum, sha256);
  }

  /** Size in bytes after stripping any 512-byte copier header. */
  public int sizeBytes() {
    return bytes.length;
  }

  /** Returns {@code true} if a 512-byte copier header was stripped on load. */
  public boolean hadCopierHeader() {
    return hadCopierHeader;
  }

  public RomHeader header() {
    return header;
  }

  /** Computed 16-bit SNES mirrored byte sum of the headerless ROM. */
  public int computedChecksum() {
    return computedChecksum;
  }

  /**
   * Returns {@code true} when {@code (complement ^ checksum) == 0xFFFF} and the stored checksum
   * matches {@link #computedChecksum()}.
   */
  public boolean isChecksumValid() {
    return ((header.checksumComplement() ^ header.checksum()) & 0xFFFF) == 0xFFFF
        && header.checksum() == computedChecksum;
  }

  /** Lowercase SHA-256 hex digest of the headerless ROM bytes. */
  public String sha256() {
    return sha256;
  }

  /** Unsigned byte at headerless ROM file {@code offset}. */
  public int byteAt(int offset) {
    return bytes[offset] & 0xFF;
  }

  /** Returns a defensive copy of the headerless ROM bytes. */
  public byte[] copyBytes() {
    return bytes.clone();
  }

  /** Returns a copy of {@code length} bytes starting at headerless ROM file {@code offset}. */
  public byte[] slice(int offset, int length) {
    if (offset < 0 || length < 0 || offset > bytes.length - length) {
      throw new IndexOutOfBoundsException(
          "Slice [" + offset + ", +" + length + ") out of bounds for " + bytes.length);
    }
    return Arrays.copyOfRange(bytes, offset, offset + length);
  }

  /**
   * Computes the standard 16-bit SNES ROM checksum over headerless bytes, mirroring trailing
   * non-power-of-two segments up to the next power of two.
   */
  public static int computeChecksum(byte[] headerlessRom) {
    Objects.requireNonNull(headerlessRom, "headerlessRom");
    return computeMirroredSum(headerlessRom, 0, headerlessRom.length) & 0xFFFF;
  }

  private static int computeMirroredSum(byte[] rom, int offset, int length) {
    if (length <= 0) {
      return 0;
    }
    int highBit = Integer.highestOneBit(length);
    int sum = 0;
    int end = offset + highBit;
    for (int i = offset; i < end; i++) {
      sum += rom[i] & 0xFF;
    }
    int rem = length - highBit;
    if (rem > 0) {
      int remSum = computeMirroredSum(rom, end, rem);
      int remExpanded = (rem & (rem - 1)) == 0 ? rem : Integer.highestOneBit(rem) << 1;
      sum += remSum * (highBit / remExpanded);
    }
    return sum;
  }

  private static int detectHeaderOffset(byte[] rom, int computedChecksum) {
    int bestOffset = LOROM_HEADER_OFFSET;
    int bestScore = scoreHeader(rom, LOROM_HEADER_OFFSET, computedChecksum);
    if (rom.length >= HIROM_HEADER_OFFSET + HEADER_SIZE_BYTES) {
      int hiScore = scoreHeader(rom, HIROM_HEADER_OFFSET, computedChecksum);
      if (hiScore > bestScore) {
        bestScore = hiScore;
        bestOffset = HIROM_HEADER_OFFSET;
      }
    }
    if (rom.length >= EXHIROM_HEADER_OFFSET + HEADER_SIZE_BYTES) {
      int exHiScore = scoreHeader(rom, EXHIROM_HEADER_OFFSET, computedChecksum);
      if (exHiScore >= bestScore) {
        bestOffset = EXHIROM_HEADER_OFFSET;
      }
    }
    return bestOffset;
  }

  private static int scoreHeader(byte[] rom, int base, int computedChecksum) {
    int score = 0;
    int mapModeByte = u8(rom, base + 0x15);
    int romSizeCode = u8(rom, base + 0x17);
    int sramSizeCode = u8(rom, base + 0x18);
    int countryCode = u8(rom, base + 0x19);
    int licenseeCode = u8(rom, base + 0x1A);
    int complement = u16le(rom, base + 0x1C);
    int checksum = u16le(rom, base + 0x1E);
    int resetVector = u16le(rom, base + 0x3C);

    if (resetVector < 0x8000) {
      score -= 8;
    } else {
      int resetOffset = mapResetVector(base, resetVector);
      if (resetOffset >= 0 && resetOffset < rom.length) {
        score += scoreResetOpcode(u8(rom, resetOffset));
      }
    }

    if ((complement ^ checksum) == 0xFFFF) {
      score += 4;
      if (checksum == computedChecksum) {
        score += 4;
      }
    } else {
      score -= 4;
    }

    int maskedMode = mapModeByte & 0xEF;
    if (base == LOROM_HEADER_OFFSET && (maskedMode == 0x20 || maskedMode == 0x22 || maskedMode == 0x23)) {
      score += 3;
    } else if (base == HIROM_HEADER_OFFSET && (maskedMode == 0x21 || maskedMode == 0x2A)) {
      score += 3;
    } else if (base == EXHIROM_HEADER_OFFSET && maskedMode == 0x25) {
      score += 4;
    } else if ((mapModeByte & 0xE0) != 0x20) {
      score -= 2;
    }

    if (romSizeCode >= 0x05 && romSizeCode <= 0x0E) {
      score += 1;
    }
    if (sramSizeCode <= 0x08) {
      score += 1;
    }
    if (countryCode <= 0x14) {
      score += 1;
    }
    if (licenseeCode == EXTENDED_LICENSEE_CODE) {
      score += 1;
    }

    boolean allPrintable = true;
    for (int i = 0; i < TITLE_LENGTH; i++) {
      int b = u8(rom, base + i);
      boolean ok = (b >= 0x20 && b <= 0x7E) || (b >= 0xA1 && b <= 0xDF);
      if (!ok) {
        allPrintable = false;
        break;
      }
    }
    if (allPrintable) {
      score += 2;
    }
    return score;
  }

  private static int mapResetVector(int headerBase, int resetVector) {
    if (headerBase == LOROM_HEADER_OFFSET) {
      return resetVector & 0x7FFF;
    }
    if (headerBase == HIROM_HEADER_OFFSET) {
      return resetVector;
    }
    if (headerBase == EXHIROM_HEADER_OFFSET) {
      return 0x400000 | resetVector;
    }
    return -1;
  }

  private static int scoreResetOpcode(int opcode) {
    return switch (opcode) {
      case 0x78, 0x18, 0x38, 0x9C, 0x4C, 0x5C, 0xC2, 0xE2 -> 4;
      case 0xA9, 0xAD, 0x20, 0x22, 0xA2, 0xA0 -> 2;
      case 0x00, 0x02, 0x42, 0xDB, 0xFF -> -4;
      default -> 0;
    };
  }

  private static RomHeader parseHeader(byte[] rom, int base) {
    String rawTitle = decodeAscii(rom, base, TITLE_LENGTH);
    String title = trimRightSpacesAndNuls(rawTitle);
    int mapModeByte = u8(rom, base + 0x15);
    MapMode mapMode = MapMode.fromByte(mapModeByte);
    boolean fastRom = MapMode.isFastRom(mapModeByte);
    int cartridgeType = u8(rom, base + 0x16);
    int romSizeCode = u8(rom, base + 0x17);
    int declaredRomSize = romSizeCode <= 20 ? (1024 << romSizeCode) : 0;
    int sramSizeCode = u8(rom, base + 0x18);
    int declaredSramSize = (sramSizeCode > 0 && sramSizeCode <= 20) ? (1024 << sramSizeCode) : 0;
    int countryCode = u8(rom, base + 0x19);
    int licenseeCode = u8(rom, base + 0x1A);
    int version = u8(rom, base + 0x1B);
    int complement = u16le(rom, base + 0x1C);
    int checksum = u16le(rom, base + 0x1E);
    int nativeCop = u16le(rom, base + 0x24);
    int nativeNmi = u16le(rom, base + 0x2A);
    int nativeIrq = u16le(rom, base + 0x2E);
    int reset = u16le(rom, base + 0x3C);

    String makerCode = "";
    String gameCode = "";
    if (licenseeCode == EXTENDED_LICENSEE_CODE && base >= 0x10) {
      makerCode = trimRightSpacesAndNuls(decodeAscii(rom, base - 0x10, 2));
      gameCode = trimRightSpacesAndNuls(decodeAscii(rom, base - 0x0E, 4));
    }

    return new RomHeader(
        base,
        rawTitle,
        title,
        mapModeByte,
        mapMode,
        fastRom,
        cartridgeType,
        romSizeCode,
        declaredRomSize,
        sramSizeCode,
        declaredSramSize,
        countryCode,
        licenseeCode,
        makerCode,
        gameCode,
        version,
        complement,
        checksum,
        nativeCop,
        nativeNmi,
        nativeIrq,
        reset);
  }

  private static String decodeAscii(byte[] rom, int offset, int length) {
    char[] chars = new char[length];
    for (int i = 0; i < length; i++) {
      int b = u8(rom, offset + i);
      chars[i] = (b >= 0x20 && b <= 0x7E) ? (char) b : (b == 0 ? '\0' : '?');
    }
    return new String(chars);
  }

  private static String trimRightSpacesAndNuls(String s) {
    int end = s.length();
    while (end > 0) {
      char c = s.charAt(end - 1);
      if (c == ' ' || c == '\0') {
        end--;
      } else {
        break;
      }
    }
    return s.substring(0, end);
  }

  private static int u8(byte[] rom, int offset) {
    return rom[offset] & 0xFF;
  }

  private static int u16le(byte[] rom, int offset) {
    return (rom[offset] & 0xFF) | ((rom[offset + 1] & 0xFF) << 8);
  }

  private static String sha256Hex(byte[] data) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
      char[] out = new char[digest.length * 2];
      for (int i = 0; i < digest.length; i++) {
        int v = digest[i] & 0xFF;
        out[i * 2] = HEX_DIGITS[v >>> 4];
        out[i * 2 + 1] = HEX_DIGITS[v & 0x0F];
      }
      return new String(out);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
