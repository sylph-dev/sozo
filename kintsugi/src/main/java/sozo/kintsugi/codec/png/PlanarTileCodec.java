package sozo.kintsugi.codec.png;

import java.util.Objects;

/**
 * Lossless bidirectional codec between SNES planar/chunky 8x8 tile data ({@code .chr}/{@code
 * .chr8}) and 2D indexed-pixel sheets ({@link IndexedPng.Image}).
 *
 * <p>SNES bitplane ordering (matching {@code TileDecoder}):
 *
 * <ul>
 *   <li>2bpp (16 B/tile): 8 rows of interleaved {@code (bp0, bp1)} bytes; bit 7 is leftmost pixel.
 *   <li>4bpp (32 B/tile): {@code bp0/bp1} at offsets {@code 0..15}, {@code bp2/bp3} at {@code
 *       16..31}.
 *   <li>8bpp planar (64 B/tile): pairs at {@code +0, +16, +32, +48}.
 *   <li>8bpp chunky (64 B/tile): row-major {@code tile * 64 + y * 8 + x}.
 * </ul>
 */
public final class PlanarTileCodec {
  public static final int TILE_SIZE = 8;
  public static final int PIXELS_PER_TILE = TILE_SIZE * TILE_SIZE;
  public static final int DEFAULT_TILES_PER_ROW = 16;

  private PlanarTileCodec() {}

  /** Decodes raw tile bytes into linear tile-major pixel indices ({@code tile * 64 + y * 8 + x}). */
  public static byte[] decodeTiles(byte[] raw, TileFormat format) {
    Objects.requireNonNull(raw, "raw");
    Objects.requireNonNull(format, "format");
    int bpt = format.bytesPerTile();
    if ((raw.length % bpt) != 0) {
      throw new IllegalArgumentException(
          "Raw tile length " + raw.length + " is not a multiple of " + bpt + " (" + format + ")");
    }
    if (format.isChunky()) {
      return raw.clone();
    }
    int tileCount = raw.length / bpt;
    byte[] out = new byte[tileCount * PIXELS_PER_TILE];
    int planePairs = format.bpp() >>> 1;
    for (int t = 0; t < tileCount; t++) {
      int tileBase = t * bpt;
      int dst = t * PIXELS_PER_TILE;
      for (int y = 0; y < TILE_SIZE; y++) {
        for (int x = 0; x < TILE_SIZE; x++) {
          int bit = 7 - x;
          int idx = 0;
          for (int p = 0; p < planePairs; p++) {
            int pairOff = tileBase + (p << 4) + (y << 1);
            int bpLo = (raw[pairOff] >>> bit) & 1;
            int bpHi = (raw[pairOff + 1] >>> bit) & 1;
            idx |= (bpLo << (p << 1)) | (bpHi << ((p << 1) + 1));
          }
          out[dst++] = (byte) idx;
        }
      }
    }
    return out;
  }

  /** Encodes linear tile-major pixel indices ({@code tile * 64 + y * 8 + x}) into raw SNES tiles. */
  public static byte[] encodeTiles(byte[] tilePixels, TileFormat format) {
    Objects.requireNonNull(tilePixels, "tilePixels");
    Objects.requireNonNull(format, "format");
    if ((tilePixels.length % PIXELS_PER_TILE) != 0) {
      throw new IllegalArgumentException(
          "Pixel buffer length " + tilePixels.length + " is not a multiple of 64");
    }
    if (format.isChunky()) {
      return tilePixels.clone();
    }
    int tileCount = tilePixels.length / PIXELS_PER_TILE;
    int bpt = format.bytesPerTile();
    int maxIndex = format.maxIndex();
    int planePairs = format.bpp() >>> 1;
    byte[] out = new byte[tileCount * bpt];
    for (int t = 0; t < tileCount; t++) {
      int tileBase = t * bpt;
      int src = t * PIXELS_PER_TILE;
      for (int y = 0; y < TILE_SIZE; y++) {
        for (int x = 0; x < TILE_SIZE; x++) {
          int idx = tilePixels[src++] & 0xFF;
          if (idx > maxIndex) {
            throw new IllegalArgumentException(
                "Pixel index " + idx + " exceeds max " + maxIndex + " for " + format);
          }
          int bitMask = 1 << (7 - x);
          for (int p = 0; p < planePairs; p++) {
            int pairOff = tileBase + (p << 4) + (y << 1);
            if (((idx >>> (p << 1)) & 1) != 0) {
              out[pairOff] |= (byte) bitMask;
            }
            if (((idx >>> ((p << 1) + 1)) & 1) != 0) {
              out[pairOff + 1] |= (byte) bitMask;
            }
          }
        }
      }
    }
    return out;
  }

  /**
   * Decodes raw SNES tile bytes into a 2D {@link IndexedPng.Image} grid of {@code tilesPerRow}
   * tiles across (trailing partial-row cells are padded with index {@code 0}).
   */
  public static IndexedPng.Image decodeSheet(
      byte[] raw, TileFormat format, int tilesPerRow, byte[] previewPaletteRgb) {
    Objects.requireNonNull(raw, "raw");
    Objects.requireNonNull(format, "format");
    if (tilesPerRow <= 0) {
      throw new IllegalArgumentException("tilesPerRow must be >= 1");
    }
    int bpt = format.bytesPerTile();
    if (raw.length == 0 || (raw.length % bpt) != 0) {
      throw new IllegalArgumentException(
          "Raw tile sheet length must be a positive multiple of " + bpt + ", got " + raw.length);
    }
    int tileCount = raw.length / bpt;
    byte[] linear = decodeTiles(raw, format);
    int cols = Math.min(tilesPerRow, tileCount);
    int rows = (tileCount + cols - 1) / cols;
    int width = cols * TILE_SIZE;
    int height = rows * TILE_SIZE;
    byte[] pixels = new byte[width * height];

    for (int t = 0; t < tileCount; t++) {
      int tx = (t % cols) * TILE_SIZE;
      int ty = (t / cols) * TILE_SIZE;
      int src = t * PIXELS_PER_TILE;
      for (int y = 0; y < TILE_SIZE; y++) {
        System.arraycopy(linear, src + y * TILE_SIZE, pixels, (ty + y) * width + tx, TILE_SIZE);
      }
    }
    byte[] plte =
        previewPaletteRgb != null
            ? previewPaletteRgb.clone()
            : IndexedPng.canonicalGrayscalePalette(format.paletteSize());
    return new IndexedPng.Image(width, height, format.bpp(), pixels, plte);
  }

  /** Convenience overload using {@link #DEFAULT_TILES_PER_ROW} and canonical grayscale preview. */
  public static IndexedPng.Image decodeSheet(byte[] raw, TileFormat format) {
    return decodeSheet(raw, format, DEFAULT_TILES_PER_ROW, null);
  }

  /**
   * Encodes the first {@code tileCount} 8x8 tiles of {@code image} back into raw SNES tiles,
   * reading {@link IndexedPng.Image#indices()} only and ignoring {@link
   * IndexedPng.Image#paletteRgb()}.
   */
  public static byte[] encodeSheet(IndexedPng.Image image, TileFormat format, int tileCount) {
    Objects.requireNonNull(image, "image");
    Objects.requireNonNull(format, "format");
    if ((image.width() % TILE_SIZE) != 0 || (image.height() % TILE_SIZE) != 0) {
      throw new IllegalArgumentException(
          "Tile sheet dimensions must be multiples of 8, got "
              + image.width()
              + "x"
              + image.height());
    }
    int cols = image.width() / TILE_SIZE;
    int rows = image.height() / TILE_SIZE;
    int capacity = cols * rows;
    if (tileCount <= 0 || tileCount > capacity) {
      throw new IllegalArgumentException(
          "tileCount " + tileCount + " out of range 1.." + capacity);
    }
    byte[] pixels = image.indices();
    int width = image.width();
    byte[] linear = new byte[tileCount * PIXELS_PER_TILE];
    for (int t = 0; t < tileCount; t++) {
      int tx = (t % cols) * TILE_SIZE;
      int ty = (t / cols) * TILE_SIZE;
      int dst = t * PIXELS_PER_TILE;
      for (int y = 0; y < TILE_SIZE; y++) {
        System.arraycopy(pixels, (ty + y) * width + tx, linear, dst + y * TILE_SIZE, TILE_SIZE);
      }
    }
    return encodeTiles(linear, format);
  }

  /** Encodes raw SNES tile bytes directly into deterministic stored-block indexed PNG bytes. */
  public static byte[] toPngBytes(
      byte[] raw, TileFormat format, int tilesPerRow, byte[] previewPaletteRgb) {
    return IndexedPng.encode(decodeSheet(raw, format, tilesPerRow, previewPaletteRgb));
  }

  /** Decodes indexed PNG bytes back into raw SNES tile bytes (ignoring {@code PLTE} RGB). */
  public static byte[] fromPngBytes(byte[] pngBytes, TileFormat format, int tileCount) {
    return encodeSheet(IndexedPng.decode(pngBytes), format, tileCount);
  }
}
