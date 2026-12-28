package sozo.sozostudio;

import java.util.Objects;
import sozo.kintsugi.codec.png.IndexedPng;

/**
 * Pure-Java indexed-PNG tilemap compositor used by Studio's optional {@code /api/ide/map-preview}
 * fallback endpoint when a map resource references a tile atlas PNG.
 *
 * <p>Relies solely on {@link IndexedPng} so {@code sozostudio} stays decoupled from {@code
 * sozomap} and {@code java.awt}.
 */
public final class MapPreviewRenderer {
  public static final int MAX_PREVIEW_DIM_PX = 4096;
  public static final long MAX_PREVIEW_PIXELS = 4L * 1024L * 1024L;

  private MapPreviewRenderer() {}

  /**
   * Renders a {@code gridWidth x gridHeight} tile grid using {@code atlas} into a deterministic
   * 8-bit indexed PNG. Out-of-range tile IDs leave background index {@code 0}.
   */
  public static byte[] renderFromAtlas(
      int gridWidth,
      int gridHeight,
      int[] cells,
      IndexedPng.Image atlas,
      int tileSize,
      int columns,
      int firstId) {
    Objects.requireNonNull(cells, "cells");
    Objects.requireNonNull(atlas, "atlas");
    if (gridWidth <= 0 || gridHeight <= 0) {
      throw new IllegalArgumentException("Invalid grid dimensions: " + gridWidth + "x" + gridHeight);
    }
    if (tileSize <= 0 || tileSize > 128) {
      throw new IllegalArgumentException("Invalid tileSize: " + tileSize);
    }
    long cellCount = (long) gridWidth * gridHeight;
    if (cells.length != cellCount) {
      throw new IllegalArgumentException("Expected " + cellCount + " cells, got " + cells.length);
    }
    long outWLong = (long) gridWidth * tileSize;
    long outHLong = (long) gridHeight * tileSize;
    if (outWLong > MAX_PREVIEW_DIM_PX
        || outHLong > MAX_PREVIEW_DIM_PX
        || outWLong * outHLong > MAX_PREVIEW_PIXELS) {
      throw new IllegalArgumentException(
          "Preview image exceeds size limit: " + outWLong + "x" + outHLong);
    }
    int atlasCols = columns > 0 ? columns : (atlas.width() / tileSize);
    int atlasRows = atlas.height() / tileSize;
    if (atlasCols <= 0 || atlasRows <= 0 || atlasCols * tileSize > atlas.width()) {
      throw new IllegalArgumentException("Atlas is smaller than one tile");
    }

    int outW = (int) outWLong;
    int outH = (int) outHLong;
    byte[] out = new byte[outW * outH];
    byte[] src = atlas.indices();
    int srcW = atlas.width();
    int maxTiles = atlasCols * atlasRows;

    for (int gy = 0; gy < gridHeight; gy++) {
      int dstBaseY = gy * tileSize;
      for (int gx = 0; gx < gridWidth; gx++) {
        int localId = cells[gy * gridWidth + gx] - firstId;
        if (localId < 0 || localId >= maxTiles) {
          continue;
        }
        int sx = (localId % atlasCols) * tileSize;
        int sy = (localId / atlasCols) * tileSize;
        int dstBaseX = gx * tileSize;
        for (int py = 0; py < tileSize; py++) {
          System.arraycopy(src, (sy + py) * srcW + sx, out, (dstBaseY + py) * outW + dstBaseX, tileSize);
        }
      }
    }
    return IndexedPng.encode(outW, outH, 8, out, atlas.paletteRgb());
  }
}
