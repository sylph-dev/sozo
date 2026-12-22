package sozo.sozomap.lift;

import java.util.List;
import java.util.Objects;
import sozo.sozomap.ir.Metatile;
import sozo.kintsugi.codec.palette.Bgr555;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.sozomap.ir.CollisionType;

/**
 * Deterministic metatile atlas renderer: 256 metatiles (16x16 px, four 8x8 SNES BG tile words
 * each, honoring tile number, palette row {@code 0..7}, H/V flip) laid out 16 per row into a
 * 256x256 8-bit indexed PNG whose palette is the BG CGRAM (index {@code row*16+pixel}).
 *
 * <p>Pixel value 0 of every tile maps to palette index 0, which is painted with the {@link
 * #TRANSPARENT_RGB} key color so Tiled ({@code transparentcolor}) can overlay BG2/BG1. Unloaded
 * CGRAM entries fall back to a deterministic grayscale ramp. Pure Java; no AWT/ImageIO.
 */
public final class MetatileAtlasRenderer {
  public static final int ATLAS_PX = 256;
  public static final int VRAM_TILES = 1024;
  public static final int TILES_PER_PAGE_UNIT = 16;
  /** Tiled transparent key color ({@code #ff00ff}). */
  public static final int TRANSPARENT_RGB = 0xFF00FF;

  private MetatileAtlasRenderer() {}

  /** Mutable model of BG character VRAM (1024 tiles x 64 palette-index pixels). */
  public static final class Vram {
    private final byte[][] tiles = new byte[VRAM_TILES][];

    /**
     * Copies tiles {@code [srcStart512*16, srcEnd512*16)} from a 16-tile-wide indexed tileset image
     * into VRAM starting at tile {@code vramPage*16} (one page unit = 512 B = 16 4bpp tiles).
     */
    public void load(IndexedPng.Image img, int vramPage, int srcStart512, int srcEnd512) {
      if (img == null) {
        return;
      }
      int widthTiles = img.width() / 8;
      int heightTiles = img.height() / 8;
      int available = widthTiles * heightTiles;
      int first = srcStart512 * TILES_PER_PAGE_UNIT;
      int count = Math.max(0, srcEnd512 - srcStart512) * TILES_PER_PAGE_UNIT;
      int dst = vramPage * TILES_PER_PAGE_UNIT;
      byte[] idx = img.indices();
      for (int k = 0; k < count; k++) {
        int s = first + k;
        int d = dst + k;
        if (s >= available || d >= VRAM_TILES || d < 0) {
          break;
        }
        int tx = (s % widthTiles) * 8;
        int ty = (s / widthTiles) * 8;
        byte[] px = new byte[64];
        for (int y = 0; y < 8; y++) {
          System.arraycopy(idx, (ty + y) * img.width() + tx, px, y * 8, 8);
        }
        tiles[d] = px;
      }
    }

    public void setTile(int tile, byte[] px64) {
      if (px64.length != 64) {
        throw new IllegalArgumentException("tile pixels must be 64 bytes");
      }
      tiles[tile] = px64.clone();
    }

    byte[] tile(int t) {
      return t >= 0 && t < VRAM_TILES ? tiles[t] : null;
    }
  }

  /** CGRAM model: 256 BGR555 words; {@code -1} marks unloaded entries. */
  public static int[] emptyCgram() {
    int[] c = new int[256];
    java.util.Arrays.fill(c, -1);
    return c;
  }

  /** Applies a {@code load_palette} ({@code cgram[dst+i] = src[start+i]}, {@code i < end-start}). */
  public static void loadPalette(int[] cgram, int[] words, int dst, int srcStart, int srcEnd) {
    if (words == null) {
      return;
    }
    for (int i = 0; i < srcEnd - srcStart; i++) {
      int s = srcStart + i;
      int d = dst + i;
      if (s < 0 || s >= words.length || d < 0 || d >= cgram.length) {
        continue;
      }
      cgram[d] = words[s] & 0x7FFF;
    }
  }


  /** Renders the 256x256 atlas palette indices (row-major). */
  public static byte[] renderIndices(List<Metatile> metatiles, Vram vram) {
    Objects.requireNonNull(metatiles, "metatiles");
    byte[] out = new byte[ATLAS_PX * ATLAS_PX];
    int n = Math.min(256, metatiles.size());
    for (int m = 0; m < n; m++) {
      Metatile mt = metatiles.get(m);
      int ox = (m % 16) * 16;
      int oy = (m / 16) * 16;
      drawTile(out, vram, mt.tl(), ox, oy);
      drawTile(out, vram, mt.tr(), ox + 8, oy);
      drawTile(out, vram, mt.bl(), ox, oy + 8);
      drawTile(out, vram, mt.br(), ox + 8, oy + 8);
    }
    return out;
  }

  /**
   * Builds the 256-entry RGB PLTE from CGRAM (grayscale fallback for unloaded entries) with index 0
   * forced to the transparent key and any accidental key collisions nudged to {@code #fe00fe}.
   */
  public static byte[] paletteRgb(int[] cgramOrNull) {
    byte[] rgb = new byte[256 * 3];
    for (int i = 0; i < 256; i++) {
      int c;
      int w = cgramOrNull == null || i >= cgramOrNull.length ? -1 : cgramOrNull[i];
      if (i == 0) {
        c = TRANSPARENT_RGB;
      } else if (w >= 0) {
        c =
            (Bgr555.channel5To8(Bgr555.red5(w)) << 16)
                | (Bgr555.channel5To8(Bgr555.green5(w)) << 8)
                | Bgr555.channel5To8(Bgr555.blue5(w));
        if (c == TRANSPARENT_RGB) {
          c = 0xFE00FE;
        }
      } else {
        int g = (i & 15) * 17;
        c = (g << 16) | (g << 8) | g;
      }
      rgb[i * 3] = (byte) (c >>> 16);
      rgb[i * 3 + 1] = (byte) (c >>> 8);
      rgb[i * 3 + 2] = (byte) c;
    }
    return rgb;
  }

  /** Full render to deterministic PNG bytes via {@link IndexedPng#encode}. */
  public static byte[] renderPng(List<Metatile> metatiles, Vram vram, int[] cgramOrNull) {
    return IndexedPng.encode(
        ATLAS_PX, ATLAS_PX, 8, renderIndices(metatiles, vram), paletteRgb(cgramOrNull));
  }

  /**
   * Renders the shared 16-tile collision legend tileset (256x16, one 16x16 swatch per code; code 0
   * is transparent) with a 1px darker border on solid codes for readability.
   */
  public static byte[] renderCollisionPng() {
    int w = 256;
    int h = 16;
    byte[] idx = new byte[w * h];
    byte[] rgb = new byte[256 * 3];
    // index 0: transparent key; 1..15: fill colors; 17..31: border colors.
    rgb[0] = (byte) 0xFF;
    rgb[1] = 0;
    rgb[2] = (byte) 0xFF;
    for (int code = 1; code < 16; code++) {
      CollisionType t = CollisionType.fromCode(code);
      rgb[code * 3] = (byte) t.red();
      rgb[code * 3 + 1] = (byte) t.green();
      rgb[code * 3 + 2] = (byte) t.blue();
      int b = 16 + code;
      rgb[b * 3] = (byte) (t.red() / 2);
      rgb[b * 3 + 1] = (byte) (t.green() / 2);
      rgb[b * 3 + 2] = (byte) (t.blue() / 2);
    }
    for (int code = 1; code < 16; code++) {
      for (int y = 0; y < 16; y++) {
        for (int x = 0; x < 16; x++) {
          boolean border = x == 0 || y == 0 || x == 15 || y == 15;
          idx[y * w + code * 16 + x] = (byte) (border ? 16 + code : code);
        }
      }
    }
    return IndexedPng.encode(w, h, 8, idx, rgb);
  }

  private static void drawTile(byte[] out, Vram vram, int word, int ox, int oy) {
    int tile = word & 0x3FF;
    int row = (word >>> 10) & 0x7;
    boolean hflip = (word & 0x4000) != 0;
    boolean vflip = (word & 0x8000) != 0;
    byte[] px = vram.tile(tile);
    for (int y = 0; y < 8; y++) {
      int sy = vflip ? 7 - y : y;
      for (int x = 0; x < 8; x++) {
        int sx = hflip ? 7 - x : x;
        int p = px == null ? 0 : (px[sy * 8 + sx] & 0x0F);
        out[(oy + y) * ATLAS_PX + ox + x] = (byte) (p == 0 ? 0 : row * 16 + p);
      }
    }
  }
}
