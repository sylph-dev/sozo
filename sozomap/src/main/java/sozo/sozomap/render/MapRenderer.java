package sozo.sozomap.render;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import sozo.sozomap.ir.Metatile;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.sozomap.ir.CollisionType;
import sozo.sozomap.ir.MapSceneIr;
import sozo.sozomap.ir.MapSceneIr.MarkerObject;
import sozo.sozomap.ir.MapSceneIr.RoomMap;
import sozo.sozomap.ir.MapSceneIr.TileLayerData;
import sozo.sozomap.ir.MapSceneIr.TilesetAsset;
import sozo.sozomap.pack.TiledParser;

/**
 * Pure-Java 17 / Android API 28+ safe PNG renderer for lifted and patched {@link RoomMap} rooms.
 *
 * <p>Composites BG1 + BG2 (treating BG2 metatile {@code 0} and palette index {@code 0} as
 * transparent over BG1), scales via nearest-neighbor ({@code 1..4}), draws optional tile/screen
 * grids, collision tints, and marker/zone overlays with crisp pixel labels, and encodes a standard
 * 24-bit RGB PNG without AWT or ImageIO.
 */
public final class MapRenderer {
  private static final int TILE_PX = MapSceneIr.METATILE_PX;
  private static final int BG_CLEAR_RGB = 0x080A0F;
  private static final byte[] PNG_SIG = {
    (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A
  };

  private MapRenderer() {}

  /** Rendering options for {@link MapRenderer}. */
  public record RenderOptions(boolean markers, boolean collision, boolean grid, int scale) {
    public RenderOptions {
      if (scale < 1 || scale > 4) {
        throw new IllegalArgumentException("Render scale must be in [1..4], got: " + scale);
      }
    }

    public static RenderOptions defaults() {
      return new RenderOptions(false, false, false, 1);
    }
  }

  /** Rendered RGB framebuffer ({@code 0x00RRGGBB} row-major). */
  public record RenderedImage(int width, int height, int[] rgb) {
    public RenderedImage {
      if (width <= 0 || height <= 0) {
        throw new IllegalArgumentException("Invalid rendered dimensions: " + width + "x" + height);
      }
      Objects.requireNonNull(rgb, "rgb");
      if (rgb.length != width * height) {
        throw new IllegalArgumentException(
            "rgb length " + rgb.length + " != " + width + " * " + height);
      }
    }

    public int pixelRgb(int x, int y) {
      return rgb[y * width + x] & 0xFFFFFF;
    }

    public byte[] toPngBytes() {
      return encodeRgbPng(width, height, rgb);
    }
  }

  /**
   * Loads BG1/BG2 metatile atlas PNGs (and optional BG1 tileset metadata if {@code
   * bg1TilesetOrNull} is null and {@code options.collision()} is enabled) from a lifted {@code
   * mapsDir} workspace and renders {@code room} to an in-memory {@link RenderedImage}.
   */
  public static RenderedImage renderImageFromWorkspace(
      Path mapsDir, RoomMap room, TilesetAsset bg1TilesetOrNull, RenderOptions options)
      throws IOException {
    Objects.requireNonNull(mapsDir, "mapsDir");
    Objects.requireNonNull(room, "room");
    RenderOptions opts = options == null ? RenderOptions.defaults() : options;

    IndexedPng.Image bg1Atlas = loadAtlas(mapsDir, room.bg1());
    IndexedPng.Image bg2Atlas = loadAtlas(mapsDir, room.bg2());
    TilesetAsset bg1Ts = bg1TilesetOrNull;
    if (bg1Ts == null && opts.collision() && room.bg1() != null && room.bg1().tilesetId() != null) {
      Path tsj = mapsDir.resolve("tilesets").resolve(room.bg1().tilesetId() + ".tsj");
      if (Files.isRegularFile(tsj)) {
        bg1Ts = TiledParser.parseTileset(tsj);
      }
    }
    return renderRoom(room, bg1Atlas, bg2Atlas, bg1Ts, opts);
  }

  /**
   * Loads BG1/BG2 metatile atlas PNGs (and optional BG1 tileset metadata if {@code
   * bg1TilesetOrNull} is null and {@code options.collision()} is enabled) from a lifted {@code
   * mapsDir} workspace and renders {@code room} to PNG bytes.
   */
  public static byte[] renderFromWorkspace(
      Path mapsDir, RoomMap room, TilesetAsset bg1TilesetOrNull, RenderOptions options)
      throws IOException {
    return renderImageFromWorkspace(mapsDir, room, bg1TilesetOrNull, options).toPngBytes();
  }

  /** Renders {@code room} directly to PNG bytes using preloaded atlases and tileset metadata. */
  public static byte[] renderRoomPng(
      RoomMap room,
      IndexedPng.Image bg1Atlas,
      IndexedPng.Image bg2Atlas,
      TilesetAsset bg1TilesetOrNull,
      RenderOptions options) {
    return renderRoom(room, bg1Atlas, bg2Atlas, bg1TilesetOrNull, options).toPngBytes();
  }

  /** Renders {@code room} to an in-memory RGB framebuffer. */
  public static RenderedImage renderRoom(
      RoomMap room,
      IndexedPng.Image bg1Atlas,
      IndexedPng.Image bg2Atlas,
      TilesetAsset bg1TilesetOrNull,
      RenderOptions options) {
    Objects.requireNonNull(room, "room");
    RenderOptions opts = options == null ? RenderOptions.defaults() : options;

    TileLayerData bg1 = room.bg1();
    TileLayerData bg2 = room.bg2();
    int tilesW = Math.max(room.widthTiles(), Math.max(bg1 != null ? bg1.width() : 0, bg2 != null ? bg2.width() : 0));
    int tilesH = Math.max(room.heightTiles(), Math.max(bg1 != null ? bg1.height() : 0, bg2 != null ? bg2.height() : 0));
    if (tilesW <= 0) tilesW = MapSceneIr.SCREEN_METATILES;
    if (tilesH <= 0) tilesH = MapSceneIr.SCREEN_METATILES;

    int baseW = tilesW * TILE_PX;
    int baseH = tilesH * TILE_PX;
    int[] baseRgb = new int[baseW * baseH];
    Arrays.fill(baseRgb, BG_CLEAR_RGB);

    if (bg1 != null && bg1Atlas != null) {
      drawLayer(baseRgb, baseW, baseH, bg1, bg1Atlas, false);
    }
    if (bg2 != null && bg2Atlas != null) {
      drawLayer(baseRgb, baseW, baseH, bg2, bg2Atlas, true);
    }

    int scale = opts.scale();
    int outW = baseW * scale;
    int outH = baseH * scale;
    int[] outRgb = scale == 1 ? baseRgb : scaleNearest(baseRgb, baseW, baseH, scale);

    if (opts.collision() && bg1 != null && bg1TilesetOrNull != null) {
      drawCollisionOverlay(outRgb, outW, outH, bg1, bg1TilesetOrNull, scale);
    }
    if (opts.grid()) {
      drawGridOverlay(outRgb, outW, outH, tilesW, tilesH, room, scale);
    }
    if (opts.markers()) {
      drawMarkersOverlay(outRgb, outW, outH, room.markers(), scale);
    }

    return new RenderedImage(outW, outH, outRgb);
  }

  private static IndexedPng.Image loadAtlas(Path mapsDir, TileLayerData layer) throws IOException {
    if (layer == null || layer.tilesetId() == null || layer.tilesetId().isBlank()) {
      return null;
    }
    Path png = mapsDir.resolve("tilesets").resolve(layer.tilesetId() + ".png");
    if (!Files.isRegularFile(png)) {
      return null;
    }
    return IndexedPng.decode(Files.readAllBytes(png));
  }

  private static void drawLayer(
      int[] dst,
      int dstW,
      int dstH,
      TileLayerData layer,
      IndexedPng.Image atlas,
      boolean skipMetatileZero) {
    byte[] idx = atlas.indices();
    byte[] plte = atlas.paletteRgb();
    int atlasW = atlas.width();
    int atlasH = atlas.height();
    int plteCount = plte.length / 3;
    int[] paletteRgb = new int[plteCount];
    for (int i = 0; i < plteCount; i++) {
      int off = i * 3;
      paletteRgb[i] =
          ((plte[off] & 0xFF) << 16)
              | ((plte[off + 1] & 0xFF) << 8)
              | (plte[off + 2] & 0xFF);
    }

    int lw = layer.width();
    int lh = layer.height();
    for (int ty = 0; ty < lh; ty++) {
      int dy0 = ty * TILE_PX;
      if (dy0 >= dstH) break;
      for (int tx = 0; tx < lw; tx++) {
        int dx0 = tx * TILE_PX;
        if (dx0 >= dstW) break;
        int mt = layer.cell(tx, ty);
        if (skipMetatileZero && mt == 0) {
          continue;
        }
        int sx0 = (mt & 15) * TILE_PX;
        int sy0 = (mt >>> 4) * TILE_PX;
        if (sx0 + TILE_PX > atlasW || sy0 + TILE_PX > atlasH) {
          continue;
        }
        for (int py = 0; py < TILE_PX; py++) {
          int dy = dy0 + py;
          if (dy >= dstH) break;
          int srcRow = (sy0 + py) * atlasW + sx0;
          int dstRow = dy * dstW + dx0;
          for (int px = 0; px < TILE_PX; px++) {
            int dx = dx0 + px;
            if (dx >= dstW) break;
            int ci = idx[srcRow + px] & 0xFF;
            if (ci != 0 && ci < plteCount) {
              dst[dstRow + px] = paletteRgb[ci];
            }
          }
        }
      }
    }
  }

  private static int[] scaleNearest(int[] src, int srcW, int srcH, int scale) {
    int outW = srcW * scale;
    int outH = srcH * scale;
    int[] out = new int[outW * outH];
    for (int y = 0; y < srcH; y++) {
      int srcRow = y * srcW;
      int dstRow0 = y * scale * outW;
      for (int x = 0; x < srcW; x++) {
        int c = src[srcRow + x];
        int bx = x * scale;
        for (int sx = 0; sx < scale; sx++) {
          out[dstRow0 + bx + sx] = c;
        }
      }
      for (int sy = 1; sy < scale; sy++) {
        System.arraycopy(out, dstRow0, out, dstRow0 + sy * outW, outW);
      }
    }
    return out;
  }

  private static void drawCollisionOverlay(
      int[] rgb, int w, int h, TileLayerData bg1, TilesetAsset ts, int scale) {
    List<Metatile> mts = ts.metatiles();
    int tilePx = TILE_PX * scale;
    for (int ty = 0; ty < bg1.height(); ty++) {
      for (int tx = 0; tx < bg1.width(); tx++) {
        int mt = bg1.cell(tx, ty);
        int code = mt < mts.size() ? mts.get(mt).collision() : 0;
        if (code == 0) {
          continue;
        }
        int r;
        int g;
        int b;
        int a;
        if (code == 15) {
          // Solid: semi-transparent red
          r = 255;
          g = 40;
          b = 40;
          a = 128;
        } else if (code == 1) {
          // Stairs: semi-transparent cyan
          r = 0;
          g = 220;
          b = 255;
          a = 120;
        } else if (code == 6 || code == 9) {
          // Diagonal slopes: semi-transparent yellow
          r = 255;
          g = 216;
          b = 32;
          a = 128;
        } else {
          CollisionType ct = CollisionType.fromCode(code);
          r = ct.red();
          g = ct.green();
          b = ct.blue();
          a = Math.min(140, Math.max(80, (ct.alpha() * 3) / 4));
        }
        int x0 = tx * tilePx;
        int y0 = ty * tilePx;
        blendRect(rgb, w, h, x0, y0, tilePx, tilePx, r, g, b, a);
        strokeRect(rgb, w, h, x0, y0, tilePx, tilePx, r / 2, g / 2, b / 2, Math.min(200, a + 40), 1);
        if (scale >= 2) {
          String hex = Integer.toHexString(code).toUpperCase(java.util.Locale.ROOT);
          int gx = x0 + (tilePx - 5) / 2;
          int gy = y0 + (tilePx - 7) / 2;
          drawText(rgb, w, h, hex, gx + 1, gy + 1, 0x000000);
          drawText(rgb, w, h, hex, gx, gy, 0xFFFFFF);
        }
      }
    }
  }

  private static void drawGridOverlay(
      int[] rgb, int w, int h, int tilesW, int tilesH, RoomMap room, int scale) {
    int tilePx = TILE_PX * scale;
    // 16px tile grid
    for (int tx = 0; tx <= tilesW; tx++) {
      int x = Math.min(w - 1, tx * tilePx);
      boolean screenBoundary = (tx % MapSceneIr.SCREEN_METATILES) == 0;
      if (screenBoundary) {
        drawVLine(rgb, w, h, x, 0, h - 1, 255, 232, 80, 195);
        if (scale >= 2 && x + 1 < w) {
          drawVLine(rgb, w, h, x + 1, 0, h - 1, 255, 232, 80, 140);
        }
      } else {
        drawVLine(rgb, w, h, x, 0, h - 1, 255, 255, 255, 56);
      }
    }
    for (int ty = 0; ty <= tilesH; ty++) {
      int y = Math.min(h - 1, ty * tilePx);
      boolean screenBoundary = (ty % MapSceneIr.SCREEN_METATILES) == 0;
      if (screenBoundary) {
        drawHLine(rgb, w, h, 0, w - 1, y, 255, 232, 80, 195);
        if (scale >= 2 && y + 1 < h) {
          drawHLine(rgb, w, h, 0, w - 1, y + 1, 255, 232, 80, 140);
        }
      } else {
        drawHLine(rgb, w, h, 0, w - 1, y, 255, 255, 255, 56);
      }
    }
    // Optional playable bounds indicator when narrower/shorter than canvas
    Integer pw = room.scene().playableWidthTiles();
    if (pw != null && pw.intValue() > 0 && pw.intValue() < tilesW) {
      int bx = pw.intValue() * tilePx;
      for (int y = 0; y < h; y++) {
        if (((y / 6) & 1) == 0) {
          blendPixel(rgb, w, h, bx, y, 255, 190, 48, 220);
          if (bx + 1 < w) blendPixel(rgb, w, h, bx + 1, y, 255, 190, 48, 220);
        }
      }
    }
    Integer ph = room.scene().playableHeightTiles();
    if (ph != null && ph.intValue() > 0 && ph.intValue() < tilesH) {
      int by = ph.intValue() * tilePx;
      for (int x = 0; x < w; x++) {
        if (((x / 6) & 1) == 0) {
          blendPixel(rgb, w, h, x, by, 255, 190, 48, 220);
          if (by + 1 < h) blendPixel(rgb, w, h, x, by + 1, 255, 190, 48, 220);
        }
      }
    }
  }

  private static void drawMarkersOverlay(
      int[] rgb, int w, int h, List<MarkerObject> markers, int scale) {
    if (markers == null || markers.isEmpty()) {
      return;
    }
    int border = scale >= 2 ? 2 : 1;
    // Zones first so point markers sit cleanly on top.
    for (MarkerObject m : markers) {
      if (!m.isZone()) continue;
      int zx = m.x() * scale;
      int zy = m.y() * scale;
      int zw = Math.max(4, m.width() * scale);
      int zh = Math.max(4, m.height() * scale);
      blendRect(rgb, w, h, zx, zy, zw, zh, 56, 217, 245, 36);
      strokeRect(rgb, w, h, zx, zy, zw, zh, 56, 217, 245, 235, border);
      drawLabelPill(rgb, w, h, m.id(), zx + border + 1, zy + border + 1, 0x38D9F5);
    }
    for (MarkerObject m : markers) {
      if (m.isZone()) continue;
      int cx = m.x() * scale;
      int cy = m.y() * scale;
      int half = Math.max(3, 3 * scale);
      int bx = cx - half;
      int by = cy - half;
      int bs = half * 2 + 1;
      blendRect(rgb, w, h, bx, by, bs, bs, 255, 230, 64, 72);
      strokeRect(rgb, w, h, bx, by, bs, bs, 56, 217, 245, 255, 1);
      // Crosshair + bright center dot
      drawHLine(rgb, w, h, cx - half - 2, cx + half + 2, cy, 255, 230, 64, 240);
      drawVLine(rgb, w, h, cx, cy - half - 2, cy + half + 2, 255, 230, 64, 240);
      blendRect(rgb, w, h, cx - 1, cy - 1, 3, 3, 255, 48, 96, 255);
      int labelY = by - 12 >= 0 ? by - 12 : by + bs + 2;
      drawLabelPill(rgb, w, h, m.id(), bx, labelY, 0xFFE640);
    }
  }

  private static void drawLabelPill(
      int[] rgb, int w, int h, String text, int x, int y, int fgRgb) {
    if (text == null || text.isEmpty()) return;
    int padX = 2;
    int padY = 2;
    int textW = text.length() * 6 - 1;
    int pillW = textW + padX * 2;
    int pillH = 7 + padY * 2;
    int px = Math.max(0, Math.min(w - pillW, x));
    int py = Math.max(0, Math.min(h - pillH, y));
    blendRect(rgb, w, h, px, py, pillW, pillH, 10, 14, 22, 215);
    strokeRect(rgb, w, h, px, py, pillW, pillH, (fgRgb >>> 16) & 0xFF, (fgRgb >>> 8) & 0xFF, fgRgb & 0xFF, 160, 1);
    drawText(rgb, w, h, text, px + padX, py + padY, fgRgb);
  }

  private static void blendRect(
      int[] rgb, int w, int h, int x0, int y0, int rw, int rh, int r, int g, int b, int a) {
    int x1 = Math.max(0, x0);
    int y1 = Math.max(0, y0);
    int x2 = Math.min(w, x0 + rw);
    int y2 = Math.min(h, y0 + rh);
    if (x1 >= x2 || y1 >= y2 || a <= 0) return;
    for (int y = y1; y < y2; y++) {
      int row = y * w;
      for (int x = x1; x < x2; x++) {
        rgb[row + x] = blendColor(rgb[row + x], r, g, b, a);
      }
    }
  }

  private static void strokeRect(
      int[] rgb, int w, int h, int x0, int y0, int rw, int rh, int r, int g, int b, int a, int thick) {
    if (rw <= 0 || rh <= 0) return;
    int t = Math.max(1, Math.min(thick, Math.min(rw, rh)));
    for (int k = 0; k < t; k++) {
      drawHLine(rgb, w, h, x0, x0 + rw - 1, y0 + k, r, g, b, a);
      drawHLine(rgb, w, h, x0, x0 + rw - 1, y0 + rh - 1 - k, r, g, b, a);
      drawVLine(rgb, w, h, x0 + k, y0 + t, y0 + rh - 1 - t, r, g, b, a);
      drawVLine(rgb, w, h, x0 + rw - 1 - k, y0 + t, y0 + rh - 1 - t, r, g, b, a);
    }
  }

  private static void drawHLine(
      int[] rgb, int w, int h, int x1, int x2, int y, int r, int g, int b, int a) {
    if (y < 0 || y >= h) return;
    int sx = Math.max(0, Math.min(x1, x2));
    int ex = Math.min(w - 1, Math.max(x1, x2));
    int row = y * w;
    for (int x = sx; x <= ex; x++) {
      rgb[row + x] = blendColor(rgb[row + x], r, g, b, a);
    }
  }

  private static void drawVLine(
      int[] rgb, int w, int h, int x, int y1, int y2, int r, int g, int b, int a) {
    if (x < 0 || x >= w) return;
    int sy = Math.max(0, Math.min(y1, y2));
    int ey = Math.min(h - 1, Math.max(y1, y2));
    for (int y = sy; y <= ey; y++) {
      rgb[y * w + x] = blendColor(rgb[y * w + x], r, g, b, a);
    }
  }

  private static void blendPixel(
      int[] rgb, int w, int h, int x, int y, int r, int g, int b, int a) {
    if (x < 0 || y < 0 || x >= w || y >= h) return;
    rgb[y * w + x] = blendColor(rgb[y * w + x], r, g, b, a);
  }

  private static int blendColor(int dstRgb, int r, int g, int b, int a) {
    if (a >= 255) {
      return ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }
    int dr = (dstRgb >>> 16) & 0xFF;
    int dg = (dstRgb >>> 8) & 0xFF;
    int db = dstRgb & 0xFF;
    int inv = 255 - a;
    int nr = (r * a + dr * inv + 127) / 255;
    int ng = (g * a + dg * inv + 127) / 255;
    int nb = (b * a + db * inv + 127) / 255;
    return (nr << 16) | (ng << 8) | nb;
  }

  // ------------------------------------------------------------------ 5x7 crisp bitmap font

  private static void drawText(int[] rgb, int w, int h, String text, int x0, int y0, int fgRgb) {
    int cx = x0;
    for (int i = 0; i < text.length(); i++) {
      byte[] glyph = glyph5x7(text.charAt(i));
      for (int row = 0; row < 7; row++) {
        int py = y0 + row;
        if (py < 0 || py >= h) continue;
        int bits = glyph[row] & 0x1F;
        int dstRow = py * w;
        for (int col = 0; col < 5; col++) {
          if ((bits & (1 << (4 - col))) != 0) {
            int px = cx + col;
            if (px >= 0 && px < w) {
              rgb[dstRow + px] = fgRgb;
            }
          }
        }
      }
      cx += 6;
    }
  }

  private static byte[] glyph5x7(char c) {
    char u = (c >= 'a' && c <= 'z') ? (char) (c - 32) : c;
    return switch (u) {
      case ' ' -> new byte[] {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
      case '0' -> new byte[] {0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E};
      case '1' -> new byte[] {0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E};
      case '2' -> new byte[] {0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F};
      case '3' -> new byte[] {0x1E, 0x01, 0x01, 0x0E, 0x01, 0x01, 0x1E};
      case '4' -> new byte[] {0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02};
      case '5' -> new byte[] {0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E};
      case '6' -> new byte[] {0x0E, 0x10, 0x10, 0x1E, 0x11, 0x11, 0x0E};
      case '7' -> new byte[] {0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08};
      case '8' -> new byte[] {0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E};
      case '9' -> new byte[] {0x0E, 0x11, 0x11, 0x0F, 0x01, 0x01, 0x0E};
      case 'A' -> new byte[] {0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11};
      case 'B' -> new byte[] {0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E};
      case 'C' -> new byte[] {0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E};
      case 'D' -> new byte[] {0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C};
      case 'E' -> new byte[] {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F};
      case 'F' -> new byte[] {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10};
      case 'G' -> new byte[] {0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0E};
      case 'H' -> new byte[] {0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11};
      case 'I' -> new byte[] {0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E};
      case 'J' -> new byte[] {0x07, 0x02, 0x02, 0x02, 0x12, 0x12, 0x0C};
      case 'K' -> new byte[] {0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11};
      case 'L' -> new byte[] {0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F};
      case 'M' -> new byte[] {0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11};
      case 'N' -> new byte[] {0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11};
      case 'O' -> new byte[] {0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E};
      case 'P' -> new byte[] {0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10};
      case 'Q' -> new byte[] {0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D};
      case 'R' -> new byte[] {0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11};
      case 'S' -> new byte[] {0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E};
      case 'T' -> new byte[] {0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04};
      case 'U' -> new byte[] {0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E};
      case 'V' -> new byte[] {0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04};
      case 'W' -> new byte[] {0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11};
      case 'X' -> new byte[] {0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11};
      case 'Y' -> new byte[] {0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04};
      case 'Z' -> new byte[] {0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F};
      case '_' -> new byte[] {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F};
      case '-' -> new byte[] {0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00};
      case '.' -> new byte[] {0x00, 0x00, 0x00, 0x00, 0x00, 0x0C, 0x0C};
      case ':' -> new byte[] {0x00, 0x0C, 0x0C, 0x00, 0x0C, 0x0C, 0x00};
      case '/' -> new byte[] {0x01, 0x02, 0x02, 0x04, 0x08, 0x08, 0x10};
      case '(' -> new byte[] {0x02, 0x04, 0x08, 0x08, 0x08, 0x04, 0x02};
      case ')' -> new byte[] {0x08, 0x04, 0x02, 0x02, 0x02, 0x04, 0x08};
      case '+' -> new byte[] {0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00};
      default -> new byte[] {0x0E, 0x11, 0x02, 0x04, 0x04, 0x00, 0x04}; // '?'
    };
  }

  // ------------------------------------------------------------------ Pure-Java RGB PNG encoder

  /** Encodes a row-major {@code 0x00RRGGBB} pixel array as a standard 24-bit RGB PNG (color type 2). */
  public static byte[] encodeRgbPng(int width, int height, int[] rgb) {
    if (width <= 0 || height <= 0) {
      throw new IllegalArgumentException("Invalid PNG dimensions: " + width + "x" + height);
    }
    if (rgb == null || rgb.length != width * height) {
      throw new IllegalArgumentException("rgb length must equal width * height");
    }

    int rowBytes = 1 + width * 3;
    byte[] scanlines = new byte[height * rowBytes];
    int dst = 0;
    for (int y = 0; y < height; y++) {
      scanlines[dst++] = 0; // PNG filter: None
      int srcRow = y * width;
      for (int x = 0; x < width; x++) {
        int c = rgb[srcRow + x];
        scanlines[dst++] = (byte) ((c >>> 16) & 0xFF);
        scanlines[dst++] = (byte) ((c >>> 8) & 0xFF);
        scanlines[dst++] = (byte) (c & 0xFF);
      }
    }

    byte[] ihdr = new byte[13];
    putU32Be(ihdr, 0, width);
    putU32Be(ihdr, 4, height);
    ihdr[8] = 8; // bit depth
    ihdr[9] = 2; // color type 2 = truecolor RGB
    ihdr[10] = 0; // compression: deflate
    ihdr[11] = 0; // filter: adaptive
    ihdr[12] = 0; // interlace: none

    byte[] idat = deflateZlib(scanlines);

    ByteArrayOutputStream out = new ByteArrayOutputStream(64 + idat.length);
    out.write(PNG_SIG, 0, PNG_SIG.length);
    writeChunk(out, "IHDR", ihdr);
    writeChunk(out, "IDAT", idat);
    writeChunk(out, "IEND", new byte[0]);
    return out.toByteArray();
  }

  private static byte[] deflateZlib(byte[] raw) {
    Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
    try {
      deflater.setInput(raw);
      deflater.finish();
      ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, raw.length / 4));
      byte[] buf = new byte[8192];
      while (!deflater.finished()) {
        int n = deflater.deflate(buf);
        if (n > 0) {
          baos.write(buf, 0, n);
        }
      }
      return baos.toByteArray();
    } finally {
      deflater.end();
    }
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
}
