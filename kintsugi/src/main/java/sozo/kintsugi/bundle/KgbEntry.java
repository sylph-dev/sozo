package sozo.kintsugi.bundle;

import java.util.Objects;

/** One 28-byte parsed directory record inside a {@code .kgb} runtime bundle. */
public record KgbEntry(
    String key,
    int nameOffset,
    int nameLength,
    int dataOffset,
    int storedLength,
    int rawLength,
    int flags,
    int rawCrc32) {
  public KgbEntry {
    KgbConstants.validateKey(key);
    Objects.requireNonNull(key, "key");
    if (nameOffset < 0 || nameLength <= 0) {
      throw new IllegalArgumentException(
          "Invalid directory name slice: off=" + nameOffset + " len=" + nameLength);
    }
    if (dataOffset < KgbConstants.HEADER_BYTES || (dataOffset & (KgbConstants.ALIGNMENT - 1)) != 0) {
      throw new IllegalArgumentException("Unaligned or invalid dataOffset: " + dataOffset);
    }
    if (storedLength < 0 || rawLength < 0) {
      throw new IllegalArgumentException(
          "Negative chunk length: stored=" + storedLength + " raw=" + rawLength);
    }
  }

  /** Returns {@code true} if entry flag bit 0 ({@code compressed}) is set. */
  public boolean isCompressed() {
    return (flags & KgbConstants.ENTRY_FLAG_COMPRESSED) != 0;
  }

  /** Returns {@code true} if this chunk belongs to the {@code ext/<namespace>/...} extension space. */
  public boolean isExtension() {
    return key.startsWith(KgbConstants.EXT_PREFIX);
  }
}
