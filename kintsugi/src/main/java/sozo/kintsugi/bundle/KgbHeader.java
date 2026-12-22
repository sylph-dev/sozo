package sozo.kintsugi.bundle;

import java.util.Arrays;
import java.util.Objects;
import sozo.kintsugi.ir.Hashes;

/** Immutable parsed 80-byte {@code .kgb} container header ({@code 00-format-recommendation.md} §3.6). */
public final class KgbHeader {
  private final int formatMajor;
  private final int formatMinor;
  private final int flags;
  private final byte[] romSha256;
  private final long profileHash;
  private final int entryCount;
  private final int dirOffset;
  private final int dirByteLen;
  private final int fileByteLen;
  private final int dirCrc32;
  private final int fileCrc32;

  public KgbHeader(
      int formatMajor,
      int formatMinor,
      int flags,
      byte[] romSha256,
      long profileHash,
      int entryCount,
      int dirOffset,
      int dirByteLen,
      int fileByteLen,
      int dirCrc32,
      int fileCrc32) {
    this.formatMajor = formatMajor;
    this.formatMinor = formatMinor;
    this.flags = flags;
    Objects.requireNonNull(romSha256, "romSha256");
    if (romSha256.length != KgbConstants.SHA256_BYTES) {
      throw new IllegalArgumentException(
          "romSha256 must be 32 bytes, got " + romSha256.length);
    }
    this.romSha256 = romSha256.clone();
    this.profileHash = profileHash;
    this.entryCount = entryCount;
    this.dirOffset = dirOffset;
    this.dirByteLen = dirByteLen;
    this.fileByteLen = fileByteLen;
    this.dirCrc32 = dirCrc32;
    this.fileCrc32 = fileCrc32;
  }

  public int formatMajor() {
    return formatMajor;
  }

  public int formatMinor() {
    return formatMinor;
  }

  public int flags() {
    return flags;
  }

  public boolean hasAnyCompressedChunk() {
    return (flags & KgbConstants.FLAG_ANY_CHUNK_COMPRESSED) != 0;
  }

  /** Returns a defensive copy of the raw 32-byte headerless source ROM SHA-256. */
  public byte[] romSha256() {
    return romSha256.clone();
  }

  /** Returns the lowercase 64-character hex encoding of {@link #romSha256()}. */
  public String romSha256Hex() {
    return Hashes.toHexLower(romSha256);
  }

  public long profileHash() {
    return profileHash;
  }

  public int entryCount() {
    return entryCount;
  }

  public int dirOffset() {
    return dirOffset;
  }

  public int dirByteLen() {
    return dirByteLen;
  }

  public int fileByteLen() {
    return fileByteLen;
  }

  public int dirCrc32() {
    return dirCrc32;
  }

  public int fileCrc32() {
    return fileCrc32;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof KgbHeader other)) {
      return false;
    }
    return formatMajor == other.formatMajor
        && formatMinor == other.formatMinor
        && flags == other.flags
        && Arrays.equals(romSha256, other.romSha256)
        && profileHash == other.profileHash
        && entryCount == other.entryCount
        && dirOffset == other.dirOffset
        && dirByteLen == other.dirByteLen
        && fileByteLen == other.fileByteLen
        && dirCrc32 == other.dirCrc32
        && fileCrc32 == other.fileCrc32;
  }

  @Override
  public int hashCode() {
    int h = formatMajor;
    h = 31 * h + formatMinor;
    h = 31 * h + flags;
    h = 31 * h + Arrays.hashCode(romSha256);
    h = 31 * h + Long.hashCode(profileHash);
    h = 31 * h + entryCount;
    h = 31 * h + dirOffset;
    h = 31 * h + dirByteLen;
    h = 31 * h + fileByteLen;
    h = 31 * h + dirCrc32;
    return 31 * h + fileCrc32;
  }
}
