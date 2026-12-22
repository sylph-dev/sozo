package sozo.kintsugi.ir;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.zip.CRC32;

/** Deterministic digest and byte-ordering helpers (Android API 28+ safe, zero external deps). */
public final class Hashes {
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private Hashes() {}

  /** Returns the raw 32-byte SHA-256 digest of {@code data}. */
  public static byte[] sha256Bytes(byte[] data) {
    Objects.requireNonNull(data, "data");
    return sha256Bytes(data, 0, data.length);
  }

  /** Returns the raw 32-byte SHA-256 digest of {@code data[offset .. offset + length)}. */
  public static byte[] sha256Bytes(byte[] data, int offset, int length) {
    Objects.requireNonNull(data, "data");
    MessageDigest md = newSha256();
    md.update(data, offset, length);
    return md.digest();
  }

  /** Creates a fresh SHA-256 {@link MessageDigest}. */
  public static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /** Returns the lowercase 64-character SHA-256 hex digest of {@code data}. */
  public static String sha256Hex(byte[] data) {
    return toHexLower(sha256Bytes(data));
  }

  /** Returns the lowercase 64-character SHA-256 hex digest of {@code data[offset..+length)}. */
  public static String sha256Hex(byte[] data, int offset, int length) {
    return toHexLower(sha256Bytes(data, offset, length));
  }

  /** Returns the lowercase 64-character SHA-256 hex digest of UTF-8 encoded {@code text}. */
  public static String sha256Hex(String text) {
    Objects.requireNonNull(text, "text");
    return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
  }

  /** Encodes {@code bytes} as lowercase hexadecimal. */
  public static String toHexLower(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    char[] out = new char[bytes.length * 2];
    for (int i = 0; i < bytes.length; i++) {
      int v = bytes[i] & 0xFF;
      out[i * 2] = HEX[v >>> 4];
      out[i * 2 + 1] = HEX[v & 0x0F];
    }
    return new String(out);
  }

  /** Returns {@code true} if {@code s} is a 64-character lowercase hexadecimal SHA-256 string. */
  public static boolean isSha256Hex(String s) {
    if (s == null || s.length() != 64) {
      return false;
    }
    for (int i = 0; i < 64; i++) {
      char c = s.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return false;
      }
    }
    return true;
  }

  /** Computes IEEE CRC-32 of {@code data} using {@link CRC32} (Android API 1+). */
  public static int crc32(byte[] data) {
    Objects.requireNonNull(data, "data");
    return crc32(data, 0, data.length);
  }

  /** Computes IEEE CRC-32 of {@code data[offset .. offset + length)}. */
  public static int crc32(byte[] data, int offset, int length) {
    Objects.requireNonNull(data, "data");
    CRC32 crc = new CRC32();
    crc.update(data, offset, length);
    return (int) crc.getValue();
  }

  /** Unsigned lexicographic byte-array comparison (avoids API 33+ {@code Arrays.compareUnsigned}). */
  public static int compareUnsignedBytes(byte[] a, byte[] b) {
    int limit = Math.min(a.length, b.length);
    for (int i = 0; i < limit; i++) {
      int diff = (a[i] & 0xFF) - (b[i] & 0xFF);
      if (diff != 0) {
        return diff;
      }
    }
    return Integer.compare(a.length, b.length);
  }

  /** Compares two strings by unsigned UTF-8 byte order. */
  public static int compareUtf8Unsigned(String a, String b) {
    if (a.equals(b)) {
      return 0;
    }
    return compareUnsignedBytes(
        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }
}
