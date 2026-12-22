package sozo.luascript.viewport;

import java.util.BitSet;
import java.util.Objects;

/**
 * Clean-room map bounds and 2D tile collision validator for widescreen script spawns and movement
 * paths.
 *
 * <p>Backed by {@code (mapWidthPx, mapHeightPx, tileSizePx)} (default {@code 16px}) and an optional
 * solid-tile grid/bitset compatible with Kintsugi lifted map collision layers (e.g. bit-9 {@code
 * 0x0200} metatile flags).
 *
 * <p>Actor bounding boxes centered at {@code (x, y)} with half-extents {@code (halfW, halfH)} cover
 * {@code [x - halfW, x + halfW - 1]} (or the single pixel {@code [x, x]} when {@code halfW == 0}),
 * so a 16x16 actor ({@code halfW=8, halfH=8}) centered on tile {@code (tx, ty)} occupies only that
 * tile without false adjacency collisions.
 */
public final class CollisionBoundsValidator {
  public static final int DEFAULT_TILE_SIZE_PX = 16;

  /** Immutable 2D pixel coordinate. */
  public record Point(int x, int y) {}

  /** Outcome of a spawn-point or walk-segment validation check. */
  public record ValidationResult(boolean valid, int x, int y, String reason) {
    public ValidationResult {
      Objects.requireNonNull(reason, "reason");
    }

    public static ValidationResult ok(int x, int y) {
      return new ValidationResult(true, x, y, "ok");
    }

    public static ValidationResult rejected(int x, int y, String reason) {
      return new ValidationResult(false, x, y, reason);
    }
  }

  private final int mapWidthPx;
  private final int mapHeightPx;
  private final int tileSizePx;
  private final int tilesX;
  private final int tilesY;
  private final BitSet solidTiles;

  public CollisionBoundsValidator(int mapWidthPx, int mapHeightPx) {
    this(mapWidthPx, mapHeightPx, DEFAULT_TILE_SIZE_PX, (BitSet) null);
  }

  public CollisionBoundsValidator(int mapWidthPx, int mapHeightPx, int tileSizePx) {
    this(mapWidthPx, mapHeightPx, tileSizePx, (BitSet) null);
  }

  public CollisionBoundsValidator(
      int mapWidthPx, int mapHeightPx, int tileSizePx, boolean[][] solidGrid) {
    this(mapWidthPx, mapHeightPx, tileSizePx, gridToBitSet(mapWidthPx, mapHeightPx, tileSizePx, solidGrid));
  }

  public CollisionBoundsValidator(
      int mapWidthPx, int mapHeightPx, int tileSizePx, BitSet solidTiles) {
    if (mapWidthPx <= 0) {
      throw new IllegalArgumentException("mapWidthPx must be > 0: " + mapWidthPx);
    }
    if (mapHeightPx <= 0) {
      throw new IllegalArgumentException("mapHeightPx must be > 0: " + mapHeightPx);
    }
    if (tileSizePx <= 0) {
      throw new IllegalArgumentException("tileSizePx must be > 0: " + tileSizePx);
    }
    this.mapWidthPx = mapWidthPx;
    this.mapHeightPx = mapHeightPx;
    this.tileSizePx = tileSizePx;
    this.tilesX = (mapWidthPx + tileSizePx - 1) / tileSizePx;
    this.tilesY = (mapHeightPx + tileSizePx - 1) / tileSizePx;
    this.solidTiles = solidTiles == null ? new BitSet(tilesX * tilesY) : (BitSet) solidTiles.clone();
  }

  /**
   * Builds a validator from a flat row-major metatile word array (such as Kintsugi lifted map
   * layers with a configurable solid-tile bit mask).
   */
  public static CollisionBoundsValidator fromMetatileLayer(
      int mapWidthPx, int mapHeightPx, int tileSizePx, int[] tileWords, int solidMask) {
    Objects.requireNonNull(tileWords, "tileWords");
    if (tileSizePx <= 0) {
      throw new IllegalArgumentException("tileSizePx must be > 0: " + tileSizePx);
    }
    int txCount = (mapWidthPx + tileSizePx - 1) / tileSizePx;
    int tyCount = (mapHeightPx + tileSizePx - 1) / tileSizePx;
    BitSet bits = new BitSet(txCount * tyCount);
    int limit = Math.min(tileWords.length, txCount * tyCount);
    for (int i = 0; i < limit; i++) {
      if ((tileWords[i] & solidMask) != 0) {
        bits.set(i);
      }
    }
    return new CollisionBoundsValidator(mapWidthPx, mapHeightPx, tileSizePx, bits);
  }

  private static BitSet gridToBitSet(
      int mapWidthPx, int mapHeightPx, int tileSizePx, boolean[][] solidGrid) {
    if (solidGrid == null) {
      return null;
    }
    if (tileSizePx <= 0) {
      throw new IllegalArgumentException("tileSizePx must be > 0: " + tileSizePx);
    }
    int txCount = (mapWidthPx + tileSizePx - 1) / tileSizePx;
    int tyCount = (mapHeightPx + tileSizePx - 1) / tileSizePx;
    BitSet bits = new BitSet(txCount * tyCount);
    int rows = Math.min(solidGrid.length, tyCount);
    for (int ty = 0; ty < rows; ty++) {
      boolean[] row = solidGrid[ty];
      if (row == null) {
        continue;
      }
      int cols = Math.min(row.length, txCount);
      for (int tx = 0; tx < cols; tx++) {
        if (row[tx]) {
          bits.set(ty * txCount + tx);
        }
      }
    }
    return bits;
  }

  public int mapWidthPx() {
    return mapWidthPx;
  }

  public int mapHeightPx() {
    return mapHeightPx;
  }

  public int tileSizePx() {
    return tileSizePx;
  }

  public int tilesX() {
    return tilesX;
  }

  public int tilesY() {
    return tilesY;
  }

  /** Returns {@code true} if tile {@code (tx, ty)} is outside the map grid or marked solid. */
  public boolean isSolidTile(int tx, int ty) {
    if (tx < 0 || tx >= tilesX || ty < 0 || ty >= tilesY) {
      return true;
    }
    return solidTiles.get(ty * tilesX + tx);
  }

  /**
   * Returns {@code true} if the actor footprint centered at {@code (x, y)} with half-extents {@code
   * (halfW, halfH)} lies entirely within {@code [0, mapWidthPx) x [0, mapHeightPx)}.
   */
  public boolean isInsideMap(int x, int y, int halfW, int halfH) {
    checkHalfExtents(halfW, halfH);
    int minX = x - halfW;
    int maxX = (halfW == 0) ? x : (x + halfW - 1);
    int minY = y - halfH;
    int maxY = (halfH == 0) ? y : (y + halfH - 1);
    return minX >= 0 && maxX < mapWidthPx && minY >= 0 && maxY < mapHeightPx;
  }

  /**
   * Returns {@code true} if the actor footprint is inside map bounds and overlaps zero solid tiles.
   */
  public boolean isWalkable(int x, int y, int halfW, int halfH) {
    if (!isInsideMap(x, y, halfW, halfH)) {
      return false;
    }
    int minX = x - halfW;
    int maxX = (halfW == 0) ? x : (x + halfW - 1);
    int minY = y - halfH;
    int maxY = (halfH == 0) ? y : (y + halfH - 1);
    int tx0 = minX / tileSizePx;
    int tx1 = maxX / tileSizePx;
    int ty0 = minY / tileSizePx;
    int ty1 = maxY / tileSizePx;
    for (int ty = ty0; ty <= ty1; ty++) {
      for (int tx = tx0; tx <= tx1; tx++) {
        if (isSolidTile(tx, ty)) {
          return false;
        }
      }
    }
    return true;
  }

  /** Clamps {@code (x, y)} so that a footprint of {@code (halfW, halfH)} stays inside map bounds. */
  public Point clampToMapBounds(int x, int y, int halfW, int halfH) {
    checkHalfExtents(halfW, halfH);
    int loX = Math.min(halfW, mapWidthPx / 2);
    int hiX = (halfW == 0) ? Math.max(0, mapWidthPx - 1) : Math.max(loX, mapWidthPx - halfW);
    int loY = Math.min(halfH, mapHeightPx / 2);
    int hiY = (halfH == 0) ? Math.max(0, mapHeightPx - 1) : Math.max(loY, mapHeightPx - halfH);
    return new Point(clamp(x, loX, hiX), clamp(y, loY, hiY));
  }

  /** Validates whether {@code (x, y)} is an in-bounds, walkable spawn position. */
  public ValidationResult validateSpawnPoint(int x, int y, int halfW, int halfH) {
    checkHalfExtents(halfW, halfH);
    if (!isInsideMap(x, y, halfW, halfH)) {
      return ValidationResult.rejected(x, y, "out_of_map_bounds");
    }
    if (!isWalkable(x, y, halfW, halfH)) {
      return ValidationResult.rejected(x, y, "solid_tile_collision");
    }
    return ValidationResult.ok(x, y);
  }

  /**
   * Validates the straight walk segment from {@code (x0, y0)} to {@code (x1, y1)} by sampling at
   * sub-tile resolution so actors cannot tunnel through solid tiles or exit map bounds.
   */
  public ValidationResult validateWalkSegment(
      int x0, int y0, int x1, int y1, int halfW, int halfH) {
    checkHalfExtents(halfW, halfH);
    int dx = x1 - x0;
    int dy = y1 - y0;
    int maxDelta = Math.max(Math.abs(dx), Math.abs(dy));
    int stepPx = Math.max(1, Math.min(4, tileSizePx / 4));
    int steps = Math.max(1, (maxDelta + stepPx - 1) / stepPx);
    for (int i = 0; i <= steps; i++) {
      int sx = x0 + (int) Math.round((dx * (double) i) / steps);
      int sy = y0 + (int) Math.round((dy * (double) i) / steps);
      ValidationResult check = validateSpawnPoint(sx, sy, halfW, halfH);
      if (!check.valid()) {
        return check;
      }
    }
    return ValidationResult.ok(x1, y1);
  }

  /**
   * Finds the nearest walkable pixel coordinate to {@code (x, y)} within {@code maxRadiusTiles}
   * tiles, returning {@code null} if no walkable tile exists in range.
   */
  public Point findNearestWalkable(int x, int y, int maxRadiusTiles) {
    return findNearestWalkable(x, y, 0, 0, maxRadiusTiles);
  }

  /**
   * Finds the nearest walkable coordinate for an actor with half-extents {@code (halfW, halfH)}
   * within {@code maxRadiusTiles} tiles, returning {@code null} if none is reachable.
   */
  public Point findNearestWalkable(int x, int y, int halfW, int halfH, int maxRadiusTiles) {
    checkHalfExtents(halfW, halfH);
    if (maxRadiusTiles < 0) {
      throw new IllegalArgumentException("maxRadiusTiles must be >= 0: " + maxRadiusTiles);
    }
    if (isWalkable(x, y, halfW, halfH)) {
      return new Point(x, y);
    }
    Point clamped = clampToMapBounds(x, y, halfW, halfH);
    int originTx = clamp(clamped.x() / tileSizePx, 0, tilesX - 1);
    int originTy = clamp(clamped.y() / tileSizePx, 0, tilesY - 1);

    Point best = null;
    long bestDistSq = Long.MAX_VALUE;
    int halfTile = tileSizePx / 2;

    for (int r = 0; r <= maxRadiusTiles; r++) {
      if (best != null && r > 1) {
        long minRingDist = (long) (r - 1) * tileSizePx;
        if (minRingDist * minRingDist >= bestDistSq) {
          break;
        }
      }
      int minTy = Math.max(0, originTy - r);
      int maxTy = Math.min(tilesY - 1, originTy + r);
      int minTx = Math.max(0, originTx - r);
      int maxTx = Math.min(tilesX - 1, originTx + r);

      for (int ty = minTy; ty <= maxTy; ty++) {
        for (int tx = minTx; tx <= maxTx; tx++) {
          if (r > 0
              && ty != originTy - r
              && ty != originTy + r
              && tx != originTx - r
              && tx != originTx + r) {
            continue;
          }
          int cx = Math.min(mapWidthPx - 1, tx * tileSizePx + halfTile);
          int cy = Math.min(mapHeightPx - 1, ty * tileSizePx + halfTile);
          if (!isWalkable(cx, cy, halfW, halfH)) {
            continue;
          }
          long ddx = (long) cx - x;
          long ddy = (long) cy - y;
          long distSq = ddx * ddx + ddy * ddy;
          if (distSq < bestDistSq) {
            bestDistSq = distSq;
            best = new Point(cx, cy);
          }
        }
      }
    }
    return best;
  }

  private static void checkHalfExtents(int halfW, int halfH) {
    if (halfW < 0 || halfH < 0) {
      throw new IllegalArgumentException(
          "halfW and halfH must be >= 0: (" + halfW + ", " + halfH + ")");
    }
  }

  private static int clamp(int value, int min, int max) {
    if (value < min) {
      return min;
    }
    if (value > max) {
      return max;
    }
    return value;
  }
}
