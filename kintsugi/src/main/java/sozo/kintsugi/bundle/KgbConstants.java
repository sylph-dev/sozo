package sozo.kintsugi.bundle;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.ir.Hashes;

/**
 * Wire-format constants, key-validation rules, hashing helpers, and Android API 28+ safe buffer
 * utilities for {@code .kgb} runtime bundles ({@code 00-format-recommendation.md} §3.6).
 */
public final class KgbConstants {
  public static final byte[] MAGIC = {'K', 'G', 'B', 'U', 'N', 'D', 'L', 0};
  public static final int HEADER_BYTES = 80;
  public static final int DIR_OFFSET = HEADER_BYTES;
  public static final int DIR_ENTRY_BYTES = 28;
  public static final int ALIGNMENT = 8;
  public static final int FORMAT_MAJOR_V0 = 0;
  public static final int FORMAT_MINOR_V0 = 0;
  public static final int MAX_FILE_BYTES = Integer.MAX_VALUE;
  public static final int SHA256_BYTES = 32;

  public static final int FLAG_ANY_CHUNK_COMPRESSED = 0x01;
  public static final int ENTRY_FLAG_COMPRESSED = 0x01;

  public static final int OFF_MAGIC = 0x00;
  public static final int OFF_FORMAT_MAJOR = 0x08;
  public static final int OFF_FORMAT_MINOR = 0x0A;
  public static final int OFF_FLAGS = 0x0C;
  public static final int OFF_ROM_SHA256 = 0x10;
  public static final int OFF_PROFILE_HASH = 0x30;
  public static final int OFF_ENTRY_COUNT = 0x38;
  public static final int OFF_DIR_OFFSET = 0x3C;
  public static final int OFF_DIR_BYTE_LEN = 0x40;
  public static final int OFF_FILE_BYTE_LEN = 0x44;
  public static final int OFF_DIR_CRC32 = 0x48;
  public static final int OFF_FILE_CRC32 = 0x4C;

  public static final String EXT_PREFIX = "ext/";

  // Standard core chunk keys (00-format-recommendation.md §3.6).
  public static final String CHUNK_MANIFEST = "meta/manifest.json";
  public static final String CHUNK_SCRIPTS = "scripts/scripts.kbc";
  public static final String CHUNK_STRINGS = "text/strings.bin";
  public static final String CHUNK_MAP_BUNDLES = "maps/bundles.bin";
  public static final String CHUNK_MAP_LAYOUTS = "maps/layouts.pack";
  public static final String CHUNK_MAP_METATILES = "maps/metatiles.pack";
  public static final String CHUNK_GFX_TILES = "gfx/tiles.pack";
  public static final String CHUNK_GFX_PALETTES = "gfx/palettes.pack";
  public static final String CHUNK_AUDIO_BRR = "audio/brr.bin";
  public static final String CHUNK_AUDIO_DRIVER = "audio/driver.ipl";
  public static final String CHUNK_AUDIO_SONGS = "audio/songs.pack";
  public static final String CHUNK_AUDIO_CATALOG = "audio/catalog.json";
  public static final String CHUNK_COLD_TABLES = "tables/cold.json";
  public static final String CHUNK_TILE_HASHES = "index/tile_hashes.bin";

  private KgbConstants() {}

  /** Rounds {@code value} up to the next multiple of {@value #ALIGNMENT}. */
  public static long align8(long value) {
    return (value + (ALIGNMENT - 1L)) & ~(ALIGNMENT - 1L);
  }

  /** Builds and validates a namespaced game-specific chunk key {@code ext/<namespace>/<subPath>}. */
  public static String extKey(String namespace, String subPath) {
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(subPath, "subPath");
    if (namespace.isEmpty() || namespace.indexOf('/') >= 0 || namespace.indexOf('\\') >= 0) {
      throw new IllegalArgumentException("Invalid extension namespace: " + namespace);
    }
    String key = EXT_PREFIX + namespace + "/" + subPath;
    validateKey(key);
    return key;
  }

  /**
   * Validates that {@code key} is a non-empty normalized POSIX-style chunk key without leading or
   * trailing slashes, empty segments, {@code .}, {@code ..}, backslashes, or NUL bytes.
   */
  public static void validateKey(String key) {
    Objects.requireNonNull(key, "key");
    if (key.isEmpty()
        || key.startsWith("/")
        || key.endsWith("/")
        || key.indexOf('\\') >= 0
        || key.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid .kgb chunk key: " + key);
    }
    String[] parts = key.split("/", -1);
    for (int i = 0; i < parts.length; i++) {
      String seg = parts[i];
      if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
        throw new IllegalArgumentException("Invalid segment in .kgb chunk key: " + key);
      }
    }
  }

  /**
   * Computes the 64-bit {@code profile_hash}: first 8 bytes (little-endian) of SHA-256 over {@code
   * u32}-LE-length-prefixed UTF-8 strings {@code (kintsugiVersion, namespace, profileVersion,
   * schemaSig, ...sortedModHashes)} where {@code sortedModHashes} is sorted by unsigned UTF-8 byte
   * order.
   */
  public static long computeProfileHash(
      String kintsugiVersion,
      String namespace,
      String profileVersion,
      String schemaSig,
      List<String> modHashes) {
    Objects.requireNonNull(kintsugiVersion, "kintsugiVersion");
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(profileVersion, "profileVersion");
    Objects.requireNonNull(schemaSig, "schemaSig");
    List<String> sortedMods = new ArrayList<>();
    if (modHashes != null) {
      for (int i = 0; i < modHashes.size(); i++) {
        sortedMods.add(Objects.requireNonNull(modHashes.get(i), "modHash"));
      }
      sortedMods.sort(Hashes::compareUtf8Unsigned);
    }
    MessageDigest md = Hashes.newSha256();
    updateLenPrefixedUtf8(md, kintsugiVersion);
    updateLenPrefixedUtf8(md, namespace);
    updateLenPrefixedUtf8(md, profileVersion);
    updateLenPrefixedUtf8(md, schemaSig);
    for (int i = 0; i < sortedMods.size(); i++) {
      updateLenPrefixedUtf8(md, sortedMods.get(i));
    }
    return readU64Le(md.digest(), 0);
  }

  /** Computes {@code SHA-256(UTF-8(symId))[0..7]} interpreted as an unsigned little-endian {@code u64}. */
  public static long symHash(String symId) {
    Objects.requireNonNull(symId, "symId");
    if (symId.isEmpty()) {
      throw new IllegalArgumentException("Empty symbol id");
    }
    byte[] digest = Hashes.sha256Bytes(symId.getBytes(StandardCharsets.UTF_8));
    return readU64Le(digest, 0);
  }

  /** Decodes a 64-character lowercase/uppercase SHA-256 hex string into 32 raw bytes. */
  public static byte[] decodeSha256Hex(String hex) {
    Objects.requireNonNull(hex, "hex");
    if (hex.length() != 64) {
      throw new IllegalArgumentException("Expected 64-char SHA-256 hex, got len " + hex.length());
    }
    byte[] out = new byte[SHA256_BYTES];
    for (int i = 0; i < SHA256_BYTES; i++) {
      int hi = Character.digit(hex.charAt(i * 2), 16);
      int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
      if (hi < 0 || lo < 0) {
        throw new IllegalArgumentException("Invalid hex digit in SHA-256 at " + (i * 2));
      }
      out[i] = (byte) ((hi << 4) | lo);
    }
    return out;
  }

  /**
   * Returns a read-only little-endian slice {@code [offset, offset + length)} of {@code buf}
   * without calling Android API 34+ {@code ByteBuffer.slice(int, int)} or Java 9+ covariant {@code
   * ByteBuffer.position/limit} return descriptors.
   */
  public static ByteBuffer sliceReadOnlyLe(ByteBuffer buf, int offset, int length) {
    if (offset < 0 || length < 0 || offset > buf.capacity() - length) {
      throw new IndexOutOfBoundsException(
          "Slice [" + offset + ", +" + length + ") out of bounds for capacity " + buf.capacity());
    }
    ByteBuffer dup = buf.duplicate();
    ((Buffer) dup).position(offset).limit(offset + length);
    return dup.slice().asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
  }

  private static void updateLenPrefixedUtf8(MessageDigest md, String s) {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    md.update((byte) (b.length & 0xFF));
    md.update((byte) ((b.length >>> 8) & 0xFF));
    md.update((byte) ((b.length >>> 16) & 0xFF));
    md.update((byte) ((b.length >>> 24) & 0xFF));
    md.update(b);
  }

  public static int readU16Le(byte[] src, int off) {
    return (src[off] & 0xFF) | ((src[off + 1] & 0xFF) << 8);
  }

  public static int readU32Le(byte[] src, int off) {
    return (src[off] & 0xFF)
        | ((src[off + 1] & 0xFF) << 8)
        | ((src[off + 2] & 0xFF) << 16)
        | ((src[off + 3] & 0xFF) << 24);
  }

  public static long readU64Le(byte[] src, int off) {
    return (readU32Le(src, off) & 0xFFFFFFFFL) | ((readU32Le(src, off + 4) & 0xFFFFFFFFL) << 32);
  }

  public static void putU16Le(byte[] dst, int off, int value) {
    dst[off] = (byte) (value & 0xFF);
    dst[off + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  public static void putU32Le(byte[] dst, int off, int value) {
    dst[off] = (byte) (value & 0xFF);
    dst[off + 1] = (byte) ((value >>> 8) & 0xFF);
    dst[off + 2] = (byte) ((value >>> 16) & 0xFF);
    dst[off + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  public static void putU64Le(byte[] dst, int off, long value) {
    putU32Le(dst, off, (int) value);
    putU32Le(dst, off + 4, (int) (value >>> 32));
  }
}
