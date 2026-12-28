package sozo.kintsugi.ips;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import sozo.kintsugi.pack.RomChecksumUtil;
import sozo.kintsugi.rom.RomImage;

/**
 * Clean-room, deterministic International Patching System (IPS) encoder, decoder, and inspector.
 *
 * <p>Implements the standard IPS format ({@code "PATCH"} header, 24-bit big-endian offsets, 16-bit
 * literal hunks, RLE hunks encoded with {@code size == 0}, {@code "EOF"} footer, and optional
 * 3-byte big-endian truncation suffix). Safely avoids emitting a record header starting at offset
 * {@code 0x454F46} ({@code "EOF"}) by stepping back one byte to {@code 0x454F45}.
 *
 * <p>Note that IPS does not carry embedded CRC-32 checksums; callers requiring cryptographic or
 * CRC-32 integrity verification should prefer {@link sozo.kintsugi.bps.BpsCodec}.
 */
public final class IpsCodec {
  private static final byte[] MAGIC = {'P', 'A', 'T', 'C', 'H'};
  private static final byte[] EOF_BYTES = {'E', 'O', 'F'};

  /** 24-bit offset whose ASCII encoding equals {@code "EOF"} and must never start a record. */
  public static final int EOF_OFFSET = 0x454F46;

  /** Maximum single hunk payload/RLE length representable in a 16-bit unsigned IPS field. */
  public static final int MAX_HUNK_SIZE = 0xFFFF;

  /** Maximum target size supported by {@link #encode} (24-bit addressable 16 MiB). */
  public static final int MAX_ENCODE_SIZE = 0x1000000;

  /** Maximum 24-bit truncation target size representable in the optional 3-byte IPS footer. */
  public static final int MAX_TRUNCATE_SIZE = 0xFFFFFF;

  /**
   * Default upper bound for reconstructed target size in {@link #apply(byte[], byte[])}: largest
   * valid 24-bit offset ({@code 0xFFFFFF}) plus {@link #MAX_HUNK_SIZE}, plus 1.
   */
  public static final int DEFAULT_MAX_TARGET_BYTES = 0x100FFFF;

  /** Maximum unchanged gap (bytes) merged into a single literal hunk (header overhead is 5 B). */
  private static final int MAX_MERGE_GAP = 5;

  /** Minimum standalone identical-byte run to emit as RLE (8 B record vs 5 + n literal). */
  private static final int MIN_STANDALONE_RLE = 6;

  /** Minimum identical-byte run when splitting a literal hunk (5 B next header + 8 B RLE). */
  private static final int MIN_SPLIT_RLE = 13;

  private IpsCodec() {}

  /** Encodes a deterministic IPS patch transforming {@code source} into {@code target}. */
  public static byte[] encode(byte[] source, byte[] target) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(target, "target");
    if (target.length > MAX_ENCODE_SIZE) {
      throw new IpsException(
          "IPS target exceeds 24-bit addressable limit (" + MAX_ENCODE_SIZE + " bytes): " + target.length);
    }
    if (source.length > target.length && target.length > MAX_TRUNCATE_SIZE) {
      throw new IpsException(
          "IPS truncation target exceeds 24-bit limit (" + MAX_TRUNCATE_SIZE + " bytes): " + target.length);
    }

    ByteArrayOutputStream out = new ByteArrayOutputStream(64);
    out.write(MAGIC, 0, MAGIC.length);

    int targetLen = target.length;
    int sourceLen = source.length;
    int maxWritten = 0;

    int pos = 0;
    while (pos < targetLen) {
      if (!differs(source, sourceLen, target, pos)) {
        pos++;
        continue;
      }
      int regionStart = pos;
      int regionEnd = pos + 1;
      while (regionEnd < targetLen) {
        if (differs(source, sourceLen, target, regionEnd)) {
          regionEnd++;
          continue;
        }
        int gap = 1;
        while (gap <= MAX_MERGE_GAP
            && regionEnd + gap < targetLen
            && !differs(source, sourceLen, target, regionEnd + gap)) {
          gap++;
        }
        if (gap <= MAX_MERGE_GAP && regionEnd + gap < targetLen) {
          regionEnd += gap + 1;
        } else {
          break;
        }
      }
      emitRegion(out, target, regionStart, regionEnd);
      if (regionEnd > maxWritten) {
        maxWritten = regionEnd;
      }
      pos = regionEnd;
    }

    // Extending with trailing zero bytes requires touching the final byte so apply() grows the buffer.
    if (targetLen > sourceLen && maxWritten < targetLen) {
      emitLiteral(out, target, targetLen - 1, 1);
    }

    out.write(EOF_BYTES, 0, EOF_BYTES.length);
    if (sourceLen > targetLen) {
      writeU24Be(out, targetLen);
    }
    return out.toByteArray();
  }

  /**
   * Validates and applies an IPS {@code patch} to {@code source}, returning the reconstructed
   * target bytes (capped at {@link #DEFAULT_MAX_TARGET_BYTES}).
   */
  public static byte[] apply(byte[] source, byte[] patch) {
    return apply(source, patch, DEFAULT_MAX_TARGET_BYTES);
  }

  /**
   * Validates and applies an IPS {@code patch} to {@code source}, rejecting reconstructed buffers
   * larger than {@code maxTargetBytes}.
   */
  public static byte[] apply(byte[] source, byte[] patch, int maxTargetBytes) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(patch, "patch");
    if (maxTargetBytes < 0 || maxTargetBytes > DEFAULT_MAX_TARGET_BYTES) {
      throw new IllegalArgumentException("Invalid maxTargetBytes: " + maxTargetBytes);
    }
    if (source.length > maxTargetBytes) {
      throw new IpsException(
          "IPS source size (" + source.length + ") exceeds maxTargetBytes (" + maxTargetBytes + ")");
    }
    IpsHeader header = scan(patch, maxTargetBytes, null);
    int workingSize = Math.max(source.length, header.minTargetSize());
    if (workingSize > maxTargetBytes) {
      throw new IpsException(
          "IPS target size (" + workingSize + ") exceeds maxTargetBytes (" + maxTargetBytes + ")");
    }
    byte[] result = Arrays.copyOf(source, workingSize);
    scan(patch, maxTargetBytes, result);
    if (header.hasTruncation() && header.truncateSize() != result.length) {
      result = Arrays.copyOf(result, header.truncateSize());
    }
    return result;
  }

  /** Strictly validates an IPS patch's structure without needing the source bytes. */
  public static IpsHeader inspect(byte[] patch) {
    Objects.requireNonNull(patch, "patch");
    return scan(patch, DEFAULT_MAX_TARGET_BYTES, null);
  }

  /** Exports a headerless-ROM IPS patch atomically (strips 512 B copier headers if present). */
  public static IpsHeader exportRomPatch(Path baseRomPath, Path moddedRomPath, Path outIpsPath)
      throws IOException {
    RomImage base = RomImage.load(baseRomPath);
    RomImage modded = RomImage.load(moddedRomPath);
    byte[] patch = encode(base.copyBytes(), modded.copyBytes());
    IpsHeader header = inspect(patch);
    RomChecksumUtil.writeAtomically(outIpsPath, patch);
    return header;
  }

  private static boolean differs(byte[] source, int sourceLen, byte[] target, int index) {
    byte srcByte = index < sourceLen ? source[index] : 0;
    return srcByte != target[index];
  }

  private static void emitRegion(ByteArrayOutputStream out, byte[] target, int start, int end) {
    int litStart = -1;
    int pos = start;
    while (pos < end) {
      byte val = target[pos];
      int run = 1;
      while (pos + run < end && target[pos + run] == val) {
        run++;
      }
      int rleThreshold = (litStart < 0) ? MIN_STANDALONE_RLE : MIN_SPLIT_RLE;
      if (run >= rleThreshold) {
        if (litStart >= 0) {
          emitLiteral(out, target, litStart, pos - litStart);
          litStart = -1;
        }
        emitRle(out, target, pos, run, val);
        pos += run;
      } else {
        if (litStart < 0) {
          litStart = pos;
        }
        pos++;
      }
    }
    if (litStart >= 0) {
      emitLiteral(out, target, litStart, end - litStart);
    }
  }

  private static void emitLiteral(ByteArrayOutputStream out, byte[] target, int offset, int length) {
    int off = offset;
    int rem = length;
    while (rem > 0) {
      if (off == EOF_OFFSET) {
        // Step back one byte so the record offset is 0x454F45 instead of "EOF".
        int chunk = Math.min(rem + 1, MAX_HUNK_SIZE);
        writeLiteralRecord(out, target, off - 1, chunk);
        int consumed = chunk - 1;
        off += consumed;
        rem -= consumed;
      } else {
        int chunk = Math.min(rem, MAX_HUNK_SIZE);
        writeLiteralRecord(out, target, off, chunk);
        off += chunk;
        rem -= chunk;
      }
    }
  }

  private static void emitRle(
      ByteArrayOutputStream out, byte[] target, int offset, int length, byte value) {
    int off = offset;
    int rem = length;
    while (rem > 0) {
      if (off == EOF_OFFSET) {
        if (target[off - 1] == value) {
          int chunk = Math.min(rem + 1, MAX_HUNK_SIZE);
          writeRleRecord(out, off - 1, chunk, value);
          int consumed = chunk - 1;
          off += consumed;
          rem -= consumed;
        } else {
          // Emit 2-byte literal covering 0x454F45..0x454F46, then resume RLE at 0x454F47.
          int litLen = Math.min(rem + 1, 2);
          writeLiteralRecord(out, target, off - 1, litLen);
          int consumed = litLen - 1;
          off += consumed;
          rem -= consumed;
          if (rem > 0 && rem < MIN_STANDALONE_RLE) {
            emitLiteral(out, target, off, rem);
            return;
          }
        }
      } else {
        int chunk = Math.min(rem, MAX_HUNK_SIZE);
        writeRleRecord(out, off, chunk, value);
        off += chunk;
        rem -= chunk;
      }
    }
  }

  private static void writeLiteralRecord(
      ByteArrayOutputStream out, byte[] target, int offset, int length) {
    writeU24Be(out, offset);
    writeU16Be(out, length);
    out.write(target, offset, length);
  }

  private static void writeRleRecord(ByteArrayOutputStream out, int offset, int count, byte value) {
    writeU24Be(out, offset);
    writeU16Be(out, 0);
    writeU16Be(out, count);
    out.write(value & 0xFF);
  }

  private static IpsHeader scan(byte[] patch, int maxTargetBytes, byte[] targetOut) {
    if (patch.length < MAGIC.length + EOF_BYTES.length) {
      throw new IpsException("IPS patch too short: " + patch.length + " bytes");
    }
    for (int i = 0; i < MAGIC.length; i++) {
      if (patch[i] != MAGIC[i]) {
        throw new IpsException("Invalid IPS magic (expected PATCH)");
      }
    }

    int pos = MAGIC.length;
    int literalHunks = 0;
    int rleHunks = 0;
    long totalWritten = 0;
    int maxEnd = 0;

    while (true) {
      if (pos + 3 > patch.length) {
        throw new IpsException("Truncated IPS patch: missing EOF marker");
      }
      int offset = readU24Be(patch, pos);
      pos += 3;
      if (offset == EOF_OFFSET) {
        break;
      }
      if (pos + 2 > patch.length) {
        throw new IpsException("Truncated IPS record size at byte " + pos);
      }
      int size = readU16Be(patch, pos);
      pos += 2;

      if (size == 0) {
        if (pos + 3 > patch.length) {
          throw new IpsException("Truncated IPS RLE record at byte " + pos);
        }
        int count = readU16Be(patch, pos);
        byte fill = patch[pos + 2];
        pos += 3;
        if (count == 0) {
          throw new IpsException("Malformed IPS RLE record with zero repeat count");
        }
        long end = (long) offset + count;
        if (end > maxTargetBytes) {
          throw new IpsException(
              "IPS RLE record end (" + end + ") exceeds maxTargetBytes (" + maxTargetBytes + ")");
        }
        if (targetOut != null) {
          Arrays.fill(targetOut, offset, (int) end, fill);
        }
        rleHunks++;
        totalWritten += count;
        if (end > maxEnd) {
          maxEnd = (int) end;
        }
      } else {
        if (pos + size > patch.length) {
          throw new IpsException("Truncated IPS literal record at byte " + pos);
        }
        long end = (long) offset + size;
        if (end > maxTargetBytes) {
          throw new IpsException(
              "IPS literal record end (" + end + ") exceeds maxTargetBytes (" + maxTargetBytes + ")");
        }
        if (targetOut != null) {
          System.arraycopy(patch, pos, targetOut, offset, size);
        }
        pos += size;
        literalHunks++;
        totalWritten += size;
        if (end > maxEnd) {
          maxEnd = (int) end;
        }
      }
    }

    int trailing = patch.length - pos;
    int truncateSize = -1;
    if (trailing == 3) {
      truncateSize = readU24Be(patch, pos);
      if (truncateSize > maxTargetBytes) {
        throw new IpsException(
            "IPS truncate size (" + truncateSize + ") exceeds maxTargetBytes (" + maxTargetBytes + ")");
      }
    } else if (trailing != 0) {
      throw new IpsException(
          "Unexpected trailing bytes after IPS EOF marker: " + trailing);
    }

    return new IpsHeader(literalHunks, rleHunks, totalWritten, maxEnd, truncateSize);
  }

  private static void writeU16Be(ByteArrayOutputStream out, int v) {
    out.write((v >>> 8) & 0xFF);
    out.write(v & 0xFF);
  }

  private static void writeU24Be(ByteArrayOutputStream out, int v) {
    out.write((v >>> 16) & 0xFF);
    out.write((v >>> 8) & 0xFF);
    out.write(v & 0xFF);
  }

  private static int readU16Be(byte[] data, int off) {
    return ((data[off] & 0xFF) << 8) | (data[off + 1] & 0xFF);
  }

  private static int readU24Be(byte[] data, int off) {
    return ((data[off] & 0xFF) << 16)
        | ((data[off + 1] & 0xFF) << 8)
        | (data[off + 2] & 0xFF);
  }
}
