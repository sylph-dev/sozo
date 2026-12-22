package sozo.kintsugi.bps;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.pack.RomChecksumUtil;
import sozo.kintsugi.rom.RomImage;

/**
 * Clean-room, deterministic Beat Patch System (BPS v1) encoder, decoder, and verifier.
 *
 * <p>Implements the standard BPS format ({@code "BPS1"} magic, biased 7-bit variable-length
 * integers, {@code SourceRead}/{@code TargetRead}/{@code SourceCopy}/{@code TargetCopy}, optional
 * UTF-8 metadata, and trailing {@code sourceCrc32}/{@code targetCrc32}/{@code patchCrc32}).
 * Android API 28+ safe with zero third-party dependencies.
 */
public final class BpsCodec {
  private static final byte[] MAGIC = {'B', 'P', 'S', '1'};
  private static final int FOOTER_BYTES = 12;
  private static final int CMD_SOURCE_READ = 0;
  private static final int CMD_TARGET_READ = 1;
  private static final int CMD_SOURCE_COPY = 2;
  private static final int CMD_TARGET_COPY = 3;
  private static final int MIN_COPY_MATCH = 8;
  private static final int MIN_RLE_MATCH = 5;
  private static final int MAX_CHAIN = 16;
  private static final int MAX_SUPPORTED_TARGET = 128 * 1024 * 1024;

  private BpsCodec() {}

  /** Encodes a deterministic BPS v1 patch transforming {@code source} into {@code target}. */
  public static byte[] encode(byte[] source, byte[] target) {
    return encode(source, target, "");
  }

  /**
   * Encodes a deterministic BPS v1 patch transforming {@code source} into {@code target} with
   * optional UTF-8 {@code metadata}.
   */
  public static byte[] encode(byte[] source, byte[] target, String metadata) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(target, "target");
    byte[] metaBytes =
        (metadata == null || metadata.isEmpty())
            ? new byte[0]
            : metadata.getBytes(StandardCharsets.UTF_8);

    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, metaBytes.length + 256));
    out.write(MAGIC, 0, MAGIC.length);
    writeNumber(out, source.length);
    writeNumber(out, target.length);
    writeNumber(out, metaBytes.length);
    if (metaBytes.length > 0) {
      out.write(metaBytes, 0, metaBytes.length);
    }

    int targetLen = target.length;
    int sourceLen = source.length;
    int minLen = Math.min(sourceLen, targetLen);

    // Build source 8-byte hash index lazily only when at least one mismatch occurs.
    HashIndex sourceIndex = null;
    HashIndex targetIndex = null;
    int targetIndexedUpTo = 0;

    int outPos = 0;
    int litStart = -1;
    long srcRel = 0;
    long tgtRel = 0;

    while (outPos < targetLen) {
      // 1. Maximal SourceRead run at matching position.
      int srcReadLen = 0;
      if (outPos < minLen && source[outPos] == target[outPos]) {
        int limit = minLen - outPos;
        while (srcReadLen < limit && source[outPos + srcReadLen] == target[outPos + srcReadLen]) {
          srcReadLen++;
        }
        // Only emit short SourceRead if we are not mid-literal run (avoid thrashing on 1-2 byte coincidences).
        if (litStart < 0 || srcReadLen >= 4 || outPos + srcReadLen == targetLen) {
          if (litStart >= 0) {
            emitTargetRead(out, target, litStart, outPos - litStart);
            litStart = -1;
          }
          writeAction(out, CMD_SOURCE_READ, srcReadLen);
          outPos += srcReadLen;
          continue;
        }
      }

      // 2. Check single-byte RLE via TargetCopy (overlap copy from outPos - 1).
      int bestCmd = -1;
      int bestOff = 0;
      int bestLen = 0;
      if (outPos > 0 && target[outPos] == target[outPos - 1]) {
        byte b = target[outPos];
        int run = 1;
        while (outPos + run < targetLen && target[outPos + run] == b) {
          run++;
        }
        if (run >= MIN_RLE_MATCH) {
          bestCmd = CMD_TARGET_COPY;
          bestOff = outPos - 1;
          bestLen = run;
        }
      }

      // 3. Check 8-byte hash matches against source (relocations / SourceCopy).
      int remaining = targetLen - outPos;
      if (remaining >= MIN_COPY_MATCH && bestLen < remaining) {
        if (sourceLen >= MIN_COPY_MATCH) {
          if (sourceIndex == null) {
            sourceIndex = HashIndex.build(source);
          }
          long h = hash8(target, outPos);
          int cand = sourceIndex.head(h);
          int steps = 0;
          while (cand >= 0 && steps < MAX_CHAIN) {
            int max = Math.min(remaining, sourceLen - cand);
            if (max > bestLen && match8(source, cand, target, outPos)) {
              int len = MIN_COPY_MATCH;
              while (len < max && source[cand + len] == target[outPos + len]) {
                len++;
              }
              if (len > bestLen) {
                bestCmd = CMD_SOURCE_COPY;
                bestOff = cand;
                bestLen = len;
                if (len == remaining) {
                  break;
                }
              }
            }
            cand = sourceIndex.prev(cand);
            steps++;
          }
        }

        // 4. Check recent target blocks (TargetCopy, e.g., repeated expansion chunks).
        if (bestLen < remaining && outPos >= MIN_COPY_MATCH) {
          if (targetIndex == null) {
            targetIndex = HashIndex.empty(targetLen);
          }
          int indexLimit = outPos;
          while (targetIndexedUpTo + MIN_COPY_MATCH <= indexLimit) {
            targetIndex.insert(target, targetIndexedUpTo);
            targetIndexedUpTo++;
          }
          long h = hash8(target, outPos);
          int cand = targetIndex.head(h);
          int steps = 0;
          while (cand >= 0 && steps < MAX_CHAIN) {
            if (cand < outPos && match8(target, cand, target, outPos)) {
              int len = MIN_COPY_MATCH;
              while (len < remaining && target[cand + len] == target[outPos + len]) {
                len++;
              }
              if (len > bestLen) {
                bestCmd = CMD_TARGET_COPY;
                bestOff = cand;
                bestLen = len;
                if (len == remaining) {
                  break;
                }
              }
            }
            cand = targetIndex.prev(cand);
            steps++;
          }
        }
      }

      // Prefer SourceRead if it ties or beats copy.
      if (srcReadLen >= MIN_COPY_MATCH && srcReadLen >= bestLen) {
        if (litStart >= 0) {
          emitTargetRead(out, target, litStart, outPos - litStart);
          litStart = -1;
        }
        writeAction(out, CMD_SOURCE_READ, srcReadLen);
        outPos += srcReadLen;
      } else if (bestCmd == CMD_SOURCE_COPY) {
        if (litStart >= 0) {
          emitTargetRead(out, target, litStart, outPos - litStart);
          litStart = -1;
        }
        writeAction(out, CMD_SOURCE_COPY, bestLen);
        writeSigned(out, bestOff - srcRel);
        srcRel = (long) bestOff + bestLen;
        outPos += bestLen;
      } else if (bestCmd == CMD_TARGET_COPY) {
        if (litStart >= 0) {
          emitTargetRead(out, target, litStart, outPos - litStart);
          litStart = -1;
        }
        writeAction(out, CMD_TARGET_COPY, bestLen);
        writeSigned(out, bestOff - tgtRel);
        tgtRel = (long) bestOff + bestLen;
        outPos += bestLen;
      } else {
        if (litStart < 0) {
          litStart = outPos;
        }
        outPos++;
      }
    }

    if (litStart >= 0) {
      emitTargetRead(out, target, litStart, outPos - litStart);
    }

    writeU32Le(out, Hashes.crc32(source));
    writeU32Le(out, Hashes.crc32(target));
    byte[] partial = out.toByteArray();
    int patchCrc = Hashes.crc32(partial);
    byte[] result = Arrays.copyOf(partial, partial.length + 4);
    putU32Le(result, partial.length, patchCrc);
    return result;
  }

  /**
   * Strictly validates and applies a BPS v1 {@code patch} to {@code source}, returning the
   * reconstructed target bytes.
   */
  public static byte[] apply(byte[] source, byte[] patch) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(patch, "patch");
    byte[][] holder = new byte[1][];
    decodeInternal(patch, source, holder);
    return holder[0];
  }

  /** Validates a BPS v1 patch's CRC-32 and action structure without needing the source bytes. */
  public static BpsHeader inspect(byte[] patch) {
    Objects.requireNonNull(patch, "patch");
    return decodeInternal(patch, null, null);
  }

  /** Exports a headerless-ROM BPS v1 patch atomically (strips 512 B copier headers if present). */
  public static BpsHeader exportRomPatch(
      Path baseRomPath, Path moddedRomPath, Path outBpsPath, String metadata) throws IOException {
    RomImage base = RomImage.load(baseRomPath);
    RomImage modded = RomImage.load(moddedRomPath);
    byte[] patch = encode(base.copyBytes(), modded.copyBytes(), metadata);
    BpsHeader header = inspect(patch);
    RomChecksumUtil.writeAtomically(outBpsPath, patch);
    return header;
  }

  private static BpsHeader decodeInternal(byte[] patch, byte[] source, byte[][] targetOut) {
    if (patch.length < MAGIC.length + 3 + FOOTER_BYTES) {
      throw new BpsException("BPS patch too short: " + patch.length + " bytes");
    }
    for (int i = 0; i < MAGIC.length; i++) {
      if (patch[i] != MAGIC[i]) {
        throw new BpsException("Invalid BPS magic (expected BPS1)");
      }
    }
    int actionEnd = patch.length - FOOTER_BYTES;
    int storedSourceCrc = readU32Le(patch, actionEnd);
    int storedTargetCrc = readU32Le(patch, actionEnd + 4);
    int storedPatchCrc = readU32Le(patch, actionEnd + 8);
    int actualPatchCrc = Hashes.crc32(patch, 0, actionEnd + 8);
    if (actualPatchCrc != storedPatchCrc) {
      throw new BpsException(
          String.format(
              Locale.ROOT,
              "BPS patch CRC-32 mismatch: expected 0x%08x, got 0x%08x",
              storedPatchCrc,
              actualPatchCrc));
    }

    Cursor cur = new Cursor(patch, MAGIC.length, actionEnd);
    long sourceSize = cur.readNumber();
    long targetSize = cur.readNumber();
    long metaSize = cur.readNumber();
    if (metaSize > cur.remaining()) {
      throw new BpsException("BPS metadata extends past end of patch");
    }
    String metadata = new String(patch, cur.pos, (int) metaSize, StandardCharsets.UTF_8);
    cur.pos += (int) metaSize;

    byte[] target = null;
    if (source != null) {
      if (source.length != sourceSize) {
        throw new BpsException(
            "BPS source size mismatch: expected " + sourceSize + ", got " + source.length);
      }
      int actualSourceCrc = Hashes.crc32(source);
      if (actualSourceCrc != storedSourceCrc) {
        throw new BpsException(
            String.format(
                Locale.ROOT,
                "BPS source CRC-32 mismatch: expected 0x%08x, got 0x%08x",
                storedSourceCrc,
                actualSourceCrc));
      }
      if (targetSize > MAX_SUPPORTED_TARGET) {
        throw new BpsException("BPS target size exceeds limit: " + targetSize);
      }
      target = new byte[(int) targetSize];
    }

    long outPos = 0;
    long srcRel = 0;
    long tgtRel = 0;
    int srcReadOps = 0;
    int tgtReadOps = 0;
    int srcCopyOps = 0;
    int tgtCopyOps = 0;
    long tgtReadBytes = 0;

    while (cur.pos < actionEnd) {
      long data = cur.readNumber();
      int cmd = (int) (data & 3L);
      long length = (data >>> 2) + 1L;
      if (length <= 0 || outPos + length > targetSize) {
        throw new BpsException("BPS action writes past target size at outPos=" + outPos);
      }
      switch (cmd) {
        case CMD_SOURCE_READ -> {
          srcReadOps++;
          if (outPos + length > sourceSize) {
            throw new BpsException("BPS SourceRead extends past source size");
          }
          if (target != null) {
            System.arraycopy(source, (int) outPos, target, (int) outPos, (int) length);
          }
          outPos += length;
        }
        case CMD_TARGET_READ -> {
          tgtReadOps++;
          tgtReadBytes += length;
          if (length > cur.remaining()) {
            throw new BpsException("BPS TargetRead extends past action stream");
          }
          if (target != null) {
            System.arraycopy(patch, cur.pos, target, (int) outPos, (int) length);
          }
          cur.pos += (int) length;
          outPos += length;
        }
        case CMD_SOURCE_COPY -> {
          srcCopyOps++;
          srcRel += cur.readSigned();
          if (srcRel < 0 || srcRel + length > sourceSize) {
            throw new BpsException("BPS SourceCopy out of bounds: offset=" + srcRel);
          }
          if (target != null) {
            System.arraycopy(source, (int) srcRel, target, (int) outPos, (int) length);
          }
          srcRel += length;
          outPos += length;
        }
        case CMD_TARGET_COPY -> {
          tgtCopyOps++;
          tgtRel += cur.readSigned();
          if (tgtRel < 0 || tgtRel >= outPos) {
            throw new BpsException("BPS TargetCopy out of bounds: offset=" + tgtRel);
          }
          if (target != null) {
            int r = (int) tgtRel;
            int w = (int) outPos;
            int len = (int) length;
            for (int i = 0; i < len; i++) {
              target[w++] = target[r++];
            }
          }
          tgtRel += length;
          outPos += length;
        }
        default -> throw new IllegalStateException("Unexpected BPS command: " + cmd);
      }
    }

    if (outPos != targetSize) {
      throw new BpsException(
          "BPS patch terminated early: wrote " + outPos + " of " + targetSize + " bytes");
    }

    if (target != null) {
      int actualTargetCrc = Hashes.crc32(target);
      if (actualTargetCrc != storedTargetCrc) {
        throw new BpsException(
            String.format(
                Locale.ROOT,
                "BPS target CRC-32 mismatch: expected 0x%08x, got 0x%08x",
                storedTargetCrc,
                actualTargetCrc));
      }
      targetOut[0] = target;
    }

    return new BpsHeader(
        sourceSize,
        targetSize,
        metadata,
        storedSourceCrc,
        storedTargetCrc,
        storedPatchCrc,
        srcReadOps,
        tgtReadOps,
        srcCopyOps,
        tgtCopyOps,
        tgtReadBytes);
  }

  private static void emitTargetRead(ByteArrayOutputStream out, byte[] target, int off, int len) {
    writeAction(out, CMD_TARGET_READ, len);
    out.write(target, off, len);
  }

  private static void writeAction(ByteArrayOutputStream out, int cmd, long length) {
    writeNumber(out, ((length - 1L) << 2) | (cmd & 3L));
  }

  private static void writeSigned(ByteArrayOutputStream out, long delta) {
    if (delta < 0) {
      writeNumber(out, ((-delta) << 1) | 1L);
    } else {
      writeNumber(out, delta << 1);
    }
  }

  private static void writeNumber(ByteArrayOutputStream out, long data) {
    long v = data;
    while (true) {
      long x = v & 0x7FL;
      v >>>= 7;
      if (v == 0) {
        out.write((int) (0x80L | x));
        return;
      }
      out.write((int) x);
      v--;
    }
  }

  private static void writeU32Le(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
    out.write((v >>> 16) & 0xFF);
    out.write((v >>> 24) & 0xFF);
  }

  private static void putU32Le(byte[] dst, int off, int v) {
    dst[off] = (byte) (v & 0xFF);
    dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
    dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
  }

  private static int readU32Le(byte[] src, int off) {
    return (src[off] & 0xFF)
        | ((src[off + 1] & 0xFF) << 8)
        | ((src[off + 2] & 0xFF) << 16)
        | ((src[off + 3] & 0xFF) << 24);
  }

  private static long hash8(byte[] a, int off) {
    long v =
        (a[off] & 0xFFL)
            | ((a[off + 1] & 0xFFL) << 8)
            | ((a[off + 2] & 0xFFL) << 16)
            | ((a[off + 3] & 0xFFL) << 24)
            | ((a[off + 4] & 0xFFL) << 32)
            | ((a[off + 5] & 0xFFL) << 40)
            | ((a[off + 6] & 0xFFL) << 48)
            | ((a[off + 7] & 0xFFL) << 56);
    v ^= (v >>> 33);
    v *= 0xFF51AFD7ED558CCDL;
    v ^= (v >>> 33);
    return v;
  }

  private static boolean match8(byte[] a, int ao, byte[] b, int bo) {
    return a[ao] == b[bo]
        && a[ao + 1] == b[bo + 1]
        && a[ao + 2] == b[bo + 2]
        && a[ao + 3] == b[bo + 3]
        && a[ao + 4] == b[bo + 4]
        && a[ao + 5] == b[bo + 5]
        && a[ao + 6] == b[bo + 6]
        && a[ao + 7] == b[bo + 7];
  }

  private static final class Cursor {
    private final byte[] data;
    private final int limit;
    int pos;

    Cursor(byte[] data, int start, int limit) {
      this.data = data;
      this.pos = start;
      this.limit = limit;
    }

    int remaining() {
      return limit - pos;
    }

    long readNumber() {
      long result = 0;
      long shift = 1;
      for (int i = 0; i < 9; i++) {
        if (pos >= limit) {
          throw new BpsException("Truncated BPS variable-length integer");
        }
        int x = data[pos++] & 0xFF;
        result += (x & 0x7FL) * shift;
        if ((x & 0x80) != 0) {
          return result;
        }
        shift <<= 7;
        result += shift;
      }
      throw new BpsException("BPS variable-length integer overflow");
    }

    long readSigned() {
      long v = readNumber();
      long mag = v >>> 1;
      return (v & 1L) != 0 ? -mag : mag;
    }
  }

  private static final class HashIndex {
    private final int[] head;
    private final int[] prev;
    private final int mask;

    private HashIndex(int tableSize, int capacity) {
      this.head = new int[tableSize];
      Arrays.fill(this.head, -1);
      this.prev = new int[capacity];
      this.mask = tableSize - 1;
    }

    static HashIndex empty(int capacity) {
      int bits = 10;
      while ((1 << bits) < capacity && bits < 20) {
        bits++;
      }
      return new HashIndex(1 << bits, capacity);
    }

    static HashIndex build(byte[] data) {
      HashIndex idx = empty(data.length);
      int limit = data.length - MIN_COPY_MATCH;
      for (int i = 0; i <= limit; i++) {
        idx.insert(data, i);
      }
      return idx;
    }

    void insert(byte[] data, int pos) {
      int slot = (int) (hash8(data, pos) & mask);
      prev[pos] = head[slot];
      head[slot] = pos;
    }

    int head(long hash) {
      return head[(int) (hash & mask)];
    }

    int prev(int pos) {
      return prev[pos];
    }
  }
}
