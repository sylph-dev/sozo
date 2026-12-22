package sozo.kintsugi.codec.png;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.Adler32;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Pure-Java, Android API 28+ safe indexed-color PNG (color type 3) codec.
 *
 * <p>To guarantee cross-JDK/zlib determinism (R5), {@link #encode} emits RFC 1951 uncompressed
 * stored blocks wrapped in a standard RFC 1950 zlib stream ({@code CMF=0x78, FLG=0x01}) with filter
 * type {@code 0}. {@link #decode} accepts any valid non-interlaced indexed PNG (including
 * externally deflated files from editors such as Aseprite/GIMP) supporting bit depths {@code
 * 1/2/4/8} and all five PNG scanline filters ({@code 0..4}), verifying chunk CRC-32 values.
 *
 * <p>Callers packing graphics back to SNES tiles MUST consume {@link Image#indices()} only and
 * ignore {@link Image#paletteRgb()}, which is solely a preview palette.
 */
public final class IndexedPng {
  private static final byte[] SIGNATURE = {
    (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A
  };
  private static final int COLOR_TYPE_INDEXED = 3;
  private static final int MAX_STORED_BLOCK = 65_535;
  private static final int MAX_DIMENSION = 16_384;
  private static final long MAX_PIXELS = 16L * 1024L * 1024L;

  private IndexedPng() {}

  /**
   * Decoded indexed PNG image.
   *
   * @param width image width in pixels ({@code >= 1})
   * @param height image height in pixels ({@code >= 1})
   * @param bitDepth PNG sample bit depth ({@code 1, 2, 4, or 8})
   * @param indices row-major pixel palette indices ({@code width * height} bytes)
   * @param paletteRgb raw {@code PLTE} RGB triples (preview only; length divisible by 3)
   */
  public record Image(int width, int height, int bitDepth, byte[] indices, byte[] paletteRgb) {
    public Image {
      if (width <= 0 || height <= 0) {
        throw new IllegalArgumentException("Invalid image dimensions: " + width + "x" + height);
      }
      if (bitDepth != 1 && bitDepth != 2 && bitDepth != 4 && bitDepth != 8) {
        throw new IllegalArgumentException("Unsupported indexed PNG bit depth: " + bitDepth);
      }
      long expected = (long) width * height;
      if (indices == null || indices.length != expected) {
        throw new IllegalArgumentException(
            "Expected " + expected + " index bytes, got " + (indices == null ? -1 : indices.length));
      }
      if (paletteRgb == null || paletteRgb.length == 0 || (paletteRgb.length % 3) != 0) {
        throw new IllegalArgumentException("paletteRgb must contain 1..256 RGB triples");
      }
    }

    public int colorCount() {
      return paletteRgb.length / 3;
    }
  }

  /** Encodes an indexed PNG (bit depth {@code 2, 4, or 8}) using deterministic stored-block IDAT. */
  public static byte[] encode(
      int width, int height, int bitDepth, byte[] indices, byte[] previewPaletteRgb) {
    if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
      throw new IllegalArgumentException("Invalid PNG dimensions: " + width + "x" + height);
    }
    if ((long) width * height > MAX_PIXELS) {
      throw new IllegalArgumentException("PNG exceeds max pixel limit: " + width + "x" + height);
    }
    if (bitDepth != 2 && bitDepth != 4 && bitDepth != 8) {
      throw new IllegalArgumentException("encode supports bitDepth 2, 4, or 8; got " + bitDepth);
    }
    int pixelCount = width * height;
    if (indices == null || indices.length != pixelCount) {
      throw new IllegalArgumentException("indices length must equal width * height");
    }

    int maxColors = 1 << bitDepth;
    byte[] plte =
        previewPaletteRgb != null ? previewPaletteRgb : canonicalGrayscalePalette(maxColors);
    if (plte.length == 0 || (plte.length % 3) != 0 || plte.length > maxColors * 3) {
      throw new IllegalArgumentException(
          "Invalid previewPaletteRgb byte length " + plte.length + " for " + bitDepth + "bpp");
    }
    int plteColors = plte.length / 3;

    int rowBytes = (width * bitDepth + 7) >>> 3;
    byte[] rawScanlines = new byte[height * (1 + rowBytes)];
    int dst = 0;
    int srcRow = 0;
    for (int y = 0; y < height; y++) {
      rawScanlines[dst++] = 0; // filter: None
      if (bitDepth == 8) {
        for (int x = 0; x < width; x++) {
          int v = indices[srcRow + x] & 0xFF;
          if (v >= plteColors) {
            throw new IllegalArgumentException("Pixel index " + v + " exceeds palette size " + plteColors);
          }
          rawScanlines[dst++] = (byte) v;
        }
      } else if (bitDepth == 4) {
        for (int x = 0; x < width; x += 2) {
          int p0 = checkedIndex(indices[srcRow + x], plteColors);
          int p1 = (x + 1 < width) ? checkedIndex(indices[srcRow + x + 1], plteColors) : 0;
          rawScanlines[dst++] = (byte) ((p0 << 4) | p1);
        }
      } else { // 2bpp
        for (int x = 0; x < width; x += 4) {
          int p0 = checkedIndex(indices[srcRow + x], plteColors);
          int p1 = (x + 1 < width) ? checkedIndex(indices[srcRow + x + 1], plteColors) : 0;
          int p2 = (x + 2 < width) ? checkedIndex(indices[srcRow + x + 2], plteColors) : 0;
          int p3 = (x + 3 < width) ? checkedIndex(indices[srcRow + x + 3], plteColors) : 0;
          rawScanlines[dst++] = (byte) ((p0 << 6) | (p1 << 4) | (p2 << 2) | p3);
        }
      }
      srcRow += width;
    }

    byte[] ihdr = new byte[13];
    putU32Be(ihdr, 0, width);
    putU32Be(ihdr, 4, height);
    ihdr[8] = (byte) bitDepth;
    ihdr[9] = COLOR_TYPE_INDEXED;
    ihdr[10] = 0; // zlib/deflate
    ihdr[11] = 0; // adaptive filtering
    ihdr[12] = 0; // no interlace

    byte[] zlib = wrapZlibStored(rawScanlines);

    ByteArrayOutputStream out = new ByteArrayOutputStream(64 + plte.length + zlib.length);
    out.write(SIGNATURE, 0, SIGNATURE.length);
    writeChunk(out, "IHDR", ihdr);
    writeChunk(out, "PLTE", plte);
    writeChunk(out, "IDAT", zlib);
    writeChunk(out, "IEND", new byte[0]);
    return out.toByteArray();
  }

  /** Convenience overload encoding an {@link Image}. */
  public static byte[] encode(Image image) {
    return encode(
        image.width(), image.height(), image.bitDepth(), image.indices(), image.paletteRgb());
  }

  /** Decodes a non-interlaced indexed-color PNG (bit depth {@code 1/2/4/8}), verifying CRCs. */
  public static Image decode(byte[] pngBytes) {
    if (pngBytes == null || pngBytes.length < SIGNATURE.length + 12) {
      throw new IllegalArgumentException("PNG input too short");
    }
    for (int i = 0; i < SIGNATURE.length; i++) {
      if (pngBytes[i] != SIGNATURE[i]) {
        throw new IllegalArgumentException("Invalid PNG signature");
      }
    }

    int pos = SIGNATURE.length;
    boolean seenIhdr = false;
    boolean seenIend = false;
    int width = 0;
    int height = 0;
    int bitDepth = 0;
    byte[] plte = null;
    ByteArrayOutputStream idat = new ByteArrayOutputStream();
    CRC32 crc = new CRC32();

    while (pos < pngBytes.length) {
      if (pos > pngBytes.length - 12) {
        throw new IllegalArgumentException("Truncated PNG chunk header at offset " + pos);
      }
      long lenLong = getU32Be(pngBytes, pos);
      if (lenLong > pngBytes.length - pos - 12) {
        throw new IllegalArgumentException("Truncated PNG chunk body at offset " + pos);
      }
      int len = (int) lenLong;
      int typeOff = pos + 4;
      int dataOff = pos + 8;
      int crcOff = dataOff + len;
      String type = new String(pngBytes, typeOff, 4, StandardCharsets.US_ASCII);

      crc.reset();
      crc.update(pngBytes, typeOff, 4 + len);
      long expectedCrc = getU32Be(pngBytes, crcOff);
      if (crc.getValue() != expectedCrc) {
        throw new IllegalArgumentException("CRC mismatch in PNG chunk " + type);
      }
      pos = crcOff + 4;

      if (!seenIhdr) {
        if (!"IHDR".equals(type) || len != 13) {
          throw new IllegalArgumentException("First PNG chunk must be 13-byte IHDR");
        }
        long wLong = getU32Be(pngBytes, dataOff);
        long hLong = getU32Be(pngBytes, dataOff + 4);
        if (wLong <= 0 || hLong <= 0 || wLong > MAX_DIMENSION || hLong > MAX_DIMENSION) {
          throw new IllegalArgumentException("Invalid PNG dimensions: " + wLong + "x" + hLong);
        }
        if (wLong * hLong > MAX_PIXELS) {
          throw new IllegalArgumentException("PNG exceeds max pixel limit: " + wLong + "x" + hLong);
        }
        width = (int) wLong;
        height = (int) hLong;
        bitDepth = pngBytes[dataOff + 8] & 0xFF;
        int colorType = pngBytes[dataOff + 9] & 0xFF;
        int compression = pngBytes[dataOff + 10] & 0xFF;
        int filter = pngBytes[dataOff + 11] & 0xFF;
        int interlace = pngBytes[dataOff + 12] & 0xFF;
        if (colorType != COLOR_TYPE_INDEXED) {
          throw new IllegalArgumentException(
              "Expected indexed PNG (colorType=3), got " + colorType);
        }
        if (bitDepth != 1 && bitDepth != 2 && bitDepth != 4 && bitDepth != 8) {
          throw new IllegalArgumentException("Unsupported indexed PNG bitDepth: " + bitDepth);
        }
        if (compression != 0 || filter != 0) {
          throw new IllegalArgumentException("Unsupported PNG compression/filter method");
        }
        if (interlace != 0) {
          throw new IllegalArgumentException("Interlaced PNG is not supported");
        }
        seenIhdr = true;
      } else if ("PLTE".equals(type)) {
        if (plte != null) {
          throw new IllegalArgumentException("Duplicate PLTE chunk");
        }
        if (idat.size() > 0) {
          throw new IllegalArgumentException("PLTE chunk after IDAT");
        }
        if (len == 0 || (len % 3) != 0 || len > 256 * 3) {
          throw new IllegalArgumentException("Invalid PLTE length: " + len);
        }
        plte = Arrays.copyOfRange(pngBytes, dataOff, dataOff + len);
      } else if ("IDAT".equals(type)) {
        idat.write(pngBytes, dataOff, len);
      } else if ("IEND".equals(type)) {
        if (len != 0) {
          throw new IllegalArgumentException("Non-empty IEND chunk");
        }
        seenIend = true;
        break;
      }
      // Ancillary/other chunks are intentionally ignored.
    }

    if (!seenIhdr || !seenIend || plte == null || idat.size() == 0) {
      throw new IllegalArgumentException("Incomplete indexed PNG (missing IHDR/PLTE/IDAT/IEND)");
    }

    int rowBytes = (width * bitDepth + 7) >>> 3;
    int stride = 1 + rowBytes;
    int expectedRaw = height * stride;
    byte[] raw = inflateExact(idat.toByteArray(), expectedRaw);

    byte[] prev = new byte[rowBytes];
    byte[] curr = new byte[rowBytes];
    byte[] indices = new byte[width * height];
    int plteColors = plte.length / 3;
    int src = 0;
    int dstRow = 0;
    for (int y = 0; y < height; y++) {
      int filterType = raw[src++] & 0xFF;
      unfilterRow(filterType, raw, src, prev, curr, rowBytes);
      src += rowBytes;
      unpackRow(curr, width, bitDepth, indices, dstRow, plteColors);
      dstRow += width;
      byte[] tmp = prev;
      prev = curr;
      curr = tmp;
    }
    return new Image(width, height, bitDepth, indices, plte);
  }

  /** Builds a deterministic grayscale RGB palette of {@code count} entries ({@code 2..256}). */
  public static byte[] canonicalGrayscalePalette(int count) {
    if (count < 2 || count > 256) {
      throw new IllegalArgumentException("count must be in 2..256");
    }
    byte[] rgb = new byte[count * 3];
    int denom = count - 1;
    for (int i = 0; i < count; i++) {
      byte g = (byte) ((i * 255 + (denom >>> 1)) / denom);
      int off = i * 3;
      rgb[off] = g;
      rgb[off + 1] = g;
      rgb[off + 2] = g;
    }
    return rgb;
  }

  /** Converts SNES little-endian BGR555 words into RGB preview triples using 5-to-8 bit replication. */
  public static byte[] bgr555ToPreviewPalette(byte[] bgr555Le, int offset, int colorCount) {
    if (bgr555Le == null || colorCount <= 0 || colorCount > 256) {
      throw new IllegalArgumentException("Invalid colorCount: " + colorCount);
    }
    if (offset < 0 || offset > bgr555Le.length - colorCount * 2) {
      throw new IllegalArgumentException("BGR555 slice out of bounds");
    }
    byte[] rgb = new byte[colorCount * 3];
    for (int i = 0; i < colorCount; i++) {
      int w = (bgr555Le[offset + i * 2] & 0xFF) | ((bgr555Le[offset + i * 2 + 1] & 0xFF) << 8);
      int r5 = w & 0x1F;
      int g5 = (w >>> 5) & 0x1F;
      int b5 = (w >>> 10) & 0x1F;
      int dst = i * 3;
      rgb[dst] = (byte) ((r5 << 3) | (r5 >>> 2));
      rgb[dst + 1] = (byte) ((g5 << 3) | (g5 >>> 2));
      rgb[dst + 2] = (byte) ((b5 << 3) | (b5 >>> 2));
    }
    return rgb;
  }

  private static byte[] wrapZlibStored(byte[] raw) {
    int blockCount = Math.max(1, (raw.length + MAX_STORED_BLOCK - 1) / MAX_STORED_BLOCK);
    byte[] out = new byte[2 + raw.length + blockCount * 5 + 4];
    out[0] = 0x78; // deflate, 32 KiB window
    out[1] = 0x01; // FCHECK so (0x7801 % 31) == 0, FDICT=0, FLEVEL=0
    int pos = 2;
    int src = 0;
    for (int b = 0; b < blockCount; b++) {
      int chunk = Math.min(MAX_STORED_BLOCK, raw.length - src);
      boolean isFinal = (b == blockCount - 1);
      out[pos++] = (byte) (isFinal ? 0x01 : 0x00);
      out[pos++] = (byte) (chunk & 0xFF);
      out[pos++] = (byte) ((chunk >>> 8) & 0xFF);
      int nlen = (~chunk) & 0xFFFF;
      out[pos++] = (byte) (nlen & 0xFF);
      out[pos++] = (byte) ((nlen >>> 8) & 0xFF);
      if (chunk > 0) {
        System.arraycopy(raw, src, out, pos, chunk);
        src += chunk;
        pos += chunk;
      }
    }
    Adler32 adler = new Adler32();
    adler.update(raw, 0, raw.length);
    putU32Be(out, pos, (int) adler.getValue());
    return out;
  }

  private static byte[] inflateExact(byte[] zlibBytes, int expectedLen) {
    Inflater inflater = new Inflater();
    try {
      inflater.setInput(zlibBytes);
      byte[] out = new byte[expectedLen];
      int total = 0;
      while (!inflater.finished()) {
        if (total == expectedLen) {
          byte[] probe = new byte[1];
          int extra = inflater.inflate(probe);
          if (extra > 0) {
            throw new IllegalArgumentException("PNG IDAT exceeds expected decompressed length");
          }
          if (!inflater.finished()) {
            throw new IllegalArgumentException(
                inflater.needsDictionary()
                    ? "Unexpected zlib preset dictionary in PNG IDAT"
                    : "Truncated or malformed PNG IDAT zlib stream");
          }
        } else {
          int n = inflater.inflate(out, total, expectedLen - total);
          if (n == 0 && !inflater.finished()) {
            throw new IllegalArgumentException(
                inflater.needsDictionary()
                    ? "Unexpected zlib preset dictionary in PNG IDAT"
                    : "Truncated or malformed PNG IDAT zlib stream");
          }
          total += n;
        }
      }
      if (total != expectedLen) {
        throw new IllegalArgumentException(
            "PNG IDAT length mismatch: expected " + expectedLen + ", got " + total);
      }
      return out;
    } catch (DataFormatException e) {
      throw new IllegalArgumentException("Corrupt PNG IDAT stream: " + e.getMessage(), e);
    } finally {
      inflater.end();
    }
  }

  private static void unfilterRow(
      int filterType, byte[] raw, int srcOff, byte[] prev, byte[] curr, int rowBytes) {
    switch (filterType) {
      case 0 -> System.arraycopy(raw, srcOff, curr, 0, rowBytes);
      case 1 -> { // Sub (bpp = 1 for indexed color type 3, bit depth <= 8)
        for (int i = 0; i < rowBytes; i++) {
          int a = i > 0 ? (curr[i - 1] & 0xFF) : 0;
          curr[i] = (byte) ((raw[srcOff + i] + a) & 0xFF);
        }
      }
      case 2 -> { // Up
        for (int i = 0; i < rowBytes; i++) {
          curr[i] = (byte) ((raw[srcOff + i] + (prev[i] & 0xFF)) & 0xFF);
        }
      }
      case 3 -> { // Average
        for (int i = 0; i < rowBytes; i++) {
          int a = i > 0 ? (curr[i - 1] & 0xFF) : 0;
          int b = prev[i] & 0xFF;
          curr[i] = (byte) ((raw[srcOff + i] + ((a + b) >>> 1)) & 0xFF);
        }
      }
      case 4 -> { // Paeth
        for (int i = 0; i < rowBytes; i++) {
          int a = i > 0 ? (curr[i - 1] & 0xFF) : 0;
          int b = prev[i] & 0xFF;
          int c = i > 0 ? (prev[i - 1] & 0xFF) : 0;
          curr[i] = (byte) ((raw[srcOff + i] + paeth(a, b, c)) & 0xFF);
        }
      }
      default -> throw new IllegalArgumentException("Unsupported PNG filter type: " + filterType);
    }
  }

  private static int paeth(int a, int b, int c) {
    int p = a + b - c;
    int pa = Math.abs(p - a);
    int pb = Math.abs(p - b);
    int pc = Math.abs(p - c);
    if (pa <= pb && pa <= pc) {
      return a;
    }
    return pb <= pc ? b : c;
  }

  private static void unpackRow(
      byte[] row, int width, int bitDepth, byte[] indices, int dstOff, int plteColors) {
    int mask = (1 << bitDepth) - 1;
    int pixelsPerByte = 8 / bitDepth;
    int shiftStep = bitDepth;
    for (int x = 0; x < width; x++) {
      int b = row[x / pixelsPerByte] & 0xFF;
      int shift = 8 - shiftStep - (x % pixelsPerByte) * shiftStep;
      int idx = (b >>> shift) & mask;
      if (idx >= plteColors) {
        throw new IllegalArgumentException(
            "Decoded pixel index " + idx + " exceeds PLTE size " + plteColors);
      }
      indices[dstOff + x] = (byte) idx;
    }
  }

  private static int checkedIndex(byte b, int limit) {
    int v = b & 0xFF;
    if (v >= limit) {
      throw new IllegalArgumentException("Pixel index " + v + " exceeds palette size " + limit);
    }
    return v;
  }

  private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) {
    byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
    writeU32Be(out, data.length);
    out.write(typeBytes, 0, 4);
    if (data.length > 0) {
      out.write(data, 0, data.length);
    }
    CRC32 crc = new CRC32();
    crc.update(typeBytes, 0, 4);
    if (data.length > 0) {
      crc.update(data, 0, data.length);
    }
    writeU32Be(out, (int) crc.getValue());
  }

  private static void writeU32Be(ByteArrayOutputStream out, int v) {
    out.write((v >>> 24) & 0xFF);
    out.write((v >>> 16) & 0xFF);
    out.write((v >>> 8) & 0xFF);
    out.write(v & 0xFF);
  }

  private static void putU32Be(byte[] dst, int off, int v) {
    dst[off] = (byte) ((v >>> 24) & 0xFF);
    dst[off + 1] = (byte) ((v >>> 16) & 0xFF);
    dst[off + 2] = (byte) ((v >>> 8) & 0xFF);
    dst[off + 3] = (byte) (v & 0xFF);
  }

  private static long getU32Be(byte[] src, int off) {
    return ((src[off] & 0xFFL) << 24)
        | ((src[off + 1] & 0xFFL) << 16)
        | ((src[off + 2] & 0xFFL) << 8)
        | (src[off + 3] & 0xFFL);
  }
}
