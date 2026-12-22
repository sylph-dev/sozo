package sozo.sozosprite.compile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import sozo.sozosprite.ir.SpriteGeometry.Anchor;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.kintsugi.ir.Hashes;

/** Pass two: cover painted pixels with wire-representable, single-palette OAM pieces. */
public final class OamTiler {
  private OamTiler() {}

  /** Row-major, unflipped 4bpp indices (one byte per pixel), with a provisional tile number. */
  public record Tile(Piece piece, byte[] pixels) {
    public Tile {
      if (pixels.length != piece.sizePx() * piece.sizePx())
        throw new IllegalArgumentException("Bad tile size");
      pixels = pixels.clone();
    }

    @Override
    public byte[] pixels() {
      return pixels.clone();
    }

    public String canonicalKey() {
      return canonical(pixels).key();
    }
  }

  record Pattern(String key, int flips) {}

  static Pattern canonical(byte[] pixels) {
    byte[] best = pixels;
    int orientation = 0;
    int size = pixels.length == 64 ? 8 : 16;
    for (int f = 1; f < 4; f++) {
      byte[] other = new byte[pixels.length];
      for (int y = 0; y < size; y++) {
        int src = ((f & 2) == 0 ? y : size - 1 - y) * size;
        for (int x = 0; x < size; x++) {
          other[y * size + x] = pixels[src + ((f & 1) == 0 ? x : size - 1 - x)];
        }
      }
      if (Hashes.compareUnsignedBytes(other, best) < 0) {
        best = other;
        orientation = f;
      }
    }
    return new Pattern(Hashes.toHexLower(best), orientation);
  }

  /** Tile a 0..15 indexed painting with index zero transparent. */
  public static List<Tile> tile(
      int width,
      int height,
      int originX,
      int originY,
      byte[] indices,
      int paletteRow,
      int priority,
      Anchor anchor) {
    return cover(width, height, originX, originY, indices, paletteRow, priority, anchor, false);
  }

  /** Lifted canvases encode the OBJ row in the upper nibble. Each piece can use only one row. */
  public static List<Tile> tileRows(
      int width,
      int height,
      int originX,
      int originY,
      byte[] indices,
      int priority,
      Anchor anchor) {
    return cover(width, height, originX, originY, indices, 0, priority, anchor, true);
  }

  private static List<Tile> cover(
      int width,
      int height,
      int ox,
      int oy,
      byte[] indices,
      int row,
      int priority,
      Anchor a,
      boolean rows) {
    if (width <= 0
        || height <= 0
        || (long) width * height != indices.length
        || row < 0
        || row > 7
        || priority < 0
        || priority > 3) {
      throw new IllegalArgumentException("Invalid canvas dimensions or OAM attributes");
    }
    byte[] work = indices.clone();
    for (byte pixel : work) {
      if ((pixel & 255) > (rows ? 127 : 15) || (pixel != 0 && (pixel & 15) == 0)) {
        throw new IllegalArgumentException("Invalid OBJ color index: " + (pixel & 255));
      }
    }
    List<Tile> result = new ArrayList<>();
    for (int i = 0; i < work.length; i++) {
      if (work[i] == 0) continue;
      int x = i % width, y = i / width;
      int colorRow = work[i] >> 4;
      // The first uncovered pixel fixes the top edge, except at an anchor boundary. Slide
      // horizontally to maximize coverage; prefer 8x8 if 16x16 would only add padding.
      int best = 0, left = 0, top = 0, size = 0;
      for (int s = 8; s <= 16; s += 8) {
        int y0 = Math.min(y, oy + Math.min(a.yVFlip() - s, 255 - a.y()));
        int minY = oy + Math.max(-a.y(), a.yVFlip() - s - 255);
        if (y0 < minY || y0 + s <= y) continue;
        int min = Math.max(x - s + 1, ox - a.x());
        int max = Math.min(x, ox + a.xHFlip() - s);
        for (int x0 = max; x0 >= min; x0--) {
          int count = 0;
          for (int yy = y; yy < Math.min(y0 + s, height); yy++) {
            for (int xx = Math.max(0, x0); xx < Math.min(x0 + s, width); xx++) {
              int v = work[yy * width + xx];
              if (v != 0 && (v >> 4) == colorRow) count++;
            }
          }
          if (count > best) {
            left = x0;
            top = y0;
            best = count;
            size = s;
          }
        }
      }
      if (size == 0)
        throw new IllegalArgumentException("Pixel (" + x + "," + y + ") outside anchor " + a);
      byte[] pixels = new byte[size * size];
      for (int yy = Math.max(0, top); yy < Math.min(height, top + size); yy++) {
        for (int xx = Math.max(0, left); xx < Math.min(width, left + size); xx++) {
          int pos = yy * width + xx;
          if ((work[pos] >> 4) != colorRow) continue;
          pixels[(yy - top) * size + xx - left] = (byte) (work[pos] & 15);
          work[pos] = 0;
        }
      }
      int dx = left - ox, dy = top - oy;
      Piece p =
          new Piece(
              size,
              0,
              dx,
              -dx - size,
              dy,
              -dy - size,
              0,
              rows ? colorRow : row,
              priority,
              false,
              false);
      p.rawDxNormal(a);
      p.rawDxHFlip(a);
      p.rawDyNormal(a);
      p.rawDyVFlip(a);
      result.add(new Tile(p, pixels));
    }
    return Collections.unmodifiableList(result);
  }
}
