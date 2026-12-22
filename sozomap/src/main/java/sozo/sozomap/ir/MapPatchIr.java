package sozo.sozomap.ir;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Clean-room sparse map patch IR ({@code mods/maps/*.map.patch.json}). Contains ZERO untouched
 * vanilla map tiles or copyrighted ROM data—only logical cell overrides, object deltas, and scene
 * metadata edits relative to the lifted baseline.
 */
public final class MapPatchIr {
  public static final String PATCH_FORMAT_V1 = "sozo-map-patch/1";

  private MapPatchIr() {}

  public record MapPatch(
      String targetMap,
      String scope,
      List<LayoutOp> layoutOps,
      List<CellPatch> bg1Cells,
      List<RectFillPatch> bg1Rects,
      List<CellPatch> bg2Cells,
      List<RectFillPatch> bg2Rects,
      List<MetatileCollisionPatch> metatileCollisions,
      List<WarpDelta> warps,
      List<CameraPanDelta> cameraPans,
      List<EntityDelta> entities,
      List<ChestDelta> chests,
      List<TileSwapDelta> tileSwaps,
      List<MarkerDelta> markers,
      SceneMetaPatch sceneMeta,
      List<String> extensionsUsed,
      List<String> extensionsRequired) {
    public MapPatch {
      Objects.requireNonNull(targetMap, "targetMap");
      scope = (scope == null || scope.isEmpty()) ? "local" : scope;
      layoutOps = copyList(layoutOps);
      bg1Cells = copyList(bg1Cells);
      bg1Rects = copyList(bg1Rects);
      bg2Cells = copyList(bg2Cells);
      bg2Rects = copyList(bg2Rects);
      metatileCollisions = copyList(metatileCollisions);
      warps = copyList(warps);
      cameraPans = copyList(cameraPans);
      entities = copyList(entities);
      chests = copyList(chests);
      tileSwaps = copyList(tileSwaps);
      markers = copyList(markers);
      extensionsUsed = copyList(extensionsUsed);
      extensionsRequired = copyList(extensionsRequired);
    }

    /** Backward-compatible 16-arg constructor without {@code markers}. */
    public MapPatch(
        String targetMap,
        String scope,
        List<LayoutOp> layoutOps,
        List<CellPatch> bg1Cells,
        List<RectFillPatch> bg1Rects,
        List<CellPatch> bg2Cells,
        List<RectFillPatch> bg2Rects,
        List<MetatileCollisionPatch> metatileCollisions,
        List<WarpDelta> warps,
        List<CameraPanDelta> cameraPans,
        List<EntityDelta> entities,
        List<ChestDelta> chests,
        List<TileSwapDelta> tileSwaps,
        SceneMetaPatch sceneMeta,
        List<String> extensionsUsed,
        List<String> extensionsRequired) {
      this(
          targetMap,
          scope,
          layoutOps,
          bg1Cells,
          bg1Rects,
          bg2Cells,
          bg2Rects,
          metatileCollisions,
          warps,
          cameraPans,
          entities,
          chests,
          tileSwaps,
          List.of(),
          sceneMeta,
          extensionsUsed,
          extensionsRequired);
    }

    /** Backward-compatible 15-arg constructor without {@code layoutOps} or {@code markers}. */
    public MapPatch(
        String targetMap,
        String scope,
        List<CellPatch> bg1Cells,
        List<RectFillPatch> bg1Rects,
        List<CellPatch> bg2Cells,
        List<RectFillPatch> bg2Rects,
        List<MetatileCollisionPatch> metatileCollisions,
        List<WarpDelta> warps,
        List<CameraPanDelta> cameraPans,
        List<EntityDelta> entities,
        List<ChestDelta> chests,
        List<TileSwapDelta> tileSwaps,
        SceneMetaPatch sceneMeta,
        List<String> extensionsUsed,
        List<String> extensionsRequired) {
      this(
          targetMap,
          scope,
          List.of(),
          bg1Cells,
          bg1Rects,
          bg2Cells,
          bg2Rects,
          metatileCollisions,
          warps,
          cameraPans,
          entities,
          chests,
          tileSwaps,
          List.of(),
          sceneMeta,
          extensionsUsed,
          extensionsRequired);
    }

    public boolean isEmpty() {
      return layoutOps.isEmpty()
          && bg1Cells.isEmpty()
          && bg1Rects.isEmpty()
          && bg2Cells.isEmpty()
          && bg2Rects.isEmpty()
          && metatileCollisions.isEmpty()
          && warps.isEmpty()
          && cameraPans.isEmpty()
          && entities.isEmpty()
          && chests.isEmpty()
          && tileSwaps.isEmpty()
          && markers.isEmpty()
          && (sceneMeta == null || sceneMeta.isEmpty());
    }
  }

  /**
   * Declarative rule for the {@code "auto_bg2"} layout op: when cell {@code (cx, cy)} matches
   * {@code bg1Any} (and optional {@code belowBg1Any} at {@code (cx, cy+1)} and {@code aboveBg1Any}
   * at {@code (cx, cy-1)}), paints BG2 using the repeating 2D {@code bg2Pattern} matrix.
   */
  public record AutoBg2Rule(
      List<Integer> bg1Any,
      List<Integer> belowBg1Any,
      List<Integer> aboveBg1Any,
      int[][] bg2Pattern,
      boolean onlyIfBg2Zero) {
    public AutoBg2Rule {
      bg1Any = copyList(bg1Any);
      if (bg1Any.isEmpty()) {
        throw new IllegalArgumentException("AutoBg2Rule bg1_any must be non-empty");
      }
      for (Integer id : bg1Any) {
        validateMetatileId(id, "bg1_any");
      }
      belowBg1Any = copyList(belowBg1Any);
      for (Integer id : belowBg1Any) {
        validateMetatileId(id, "below_bg1_any");
      }
      aboveBg1Any = copyList(aboveBg1Any);
      for (Integer id : aboveBg1Any) {
        validateMetatileId(id, "above_bg1_any");
      }
      Objects.requireNonNull(bg2Pattern, "bg2Pattern");
      if (bg2Pattern.length == 0) {
        throw new IllegalArgumentException("AutoBg2Rule bg2_pattern must be non-empty");
      }
      int[][] copy = new int[bg2Pattern.length][];
      for (int r = 0; r < bg2Pattern.length; r++) {
        int[] row = Objects.requireNonNull(bg2Pattern[r], "bg2Pattern[" + r + "]");
        if (row.length == 0) {
          throw new IllegalArgumentException(
              "AutoBg2Rule bg2_pattern row " + r + " must be non-empty");
        }
        copy[r] = row.clone();
        for (int c = 0; c < copy[r].length; c++) {
          if (copy[r][c] < 0 || copy[r][c] > 255) {
            throw new IllegalArgumentException(
                "AutoBg2Rule bg2_pattern metatile out of range [0..255]: " + copy[r][c]);
          }
        }
      }
      bg2Pattern = copy;
    }

    public AutoBg2Rule(List<Integer> bg1Any, int[][] bg2Pattern) {
      this(bg1Any, List.of(), List.of(), bg2Pattern, false);
    }

    @Override
    public int[][] bg2Pattern() {
      int[][] copy = new int[bg2Pattern.length][];
      for (int i = 0; i < bg2Pattern.length; i++) {
        copy[i] = bg2Pattern[i].clone();
      }
      return copy;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof AutoBg2Rule other)) return false;
      return onlyIfBg2Zero == other.onlyIfBg2Zero
          && Objects.equals(bg1Any, other.bg1Any)
          && Objects.equals(belowBg1Any, other.belowBg1Any)
          && Objects.equals(aboveBg1Any, other.aboveBg1Any)
          && Arrays.deepEquals(bg2Pattern, other.bg2Pattern);
    }

    @Override
    public int hashCode() {
      int h = Objects.hash(bg1Any, belowBg1Any, aboveBg1Any, Boolean.valueOf(onlyIfBg2Zero));
      return 31 * h + Arrays.deepHashCode(bg2Pattern);
    }

    @Override
    public String toString() {
      return "AutoBg2Rule[bg1Any="
          + bg1Any
          + ", belowBg1Any="
          + belowBg1Any
          + ", aboveBg1Any="
          + aboveBg1Any
          + ", bg2Pattern="
          + Arrays.deepToString(bg2Pattern)
          + ", onlyIfBg2Zero="
          + onlyIfBg2Zero
          + "]";
    }

    private static void validateMetatileId(Integer id, String field) {
      if (id == null || id.intValue() < 0 || id.intValue() > 255) {
        throw new IllegalArgumentException(
            "AutoBg2Rule " + field + " metatile out of range [0..255]: " + id);
      }
    }
  }

  /**
   * Clean-room structural layout transform applied before cell/rect overrides:
   * <ul>
   *   <li>{@code "resize"}: resizes {@code layer} to {@code widthScreens*16} x {@code
   *       heightScreens*16}, preserving existing tiles at {@code (0,0)} and filling new cells with
   *       {@code fillMetatile}.
   *   <li>{@code "copy_rect"}: copies {@code width x height} from {@code (srcX,srcY)} to {@code
   *       (dstX,dstY)} via a snapshot buffer.
   *   <li>{@code "splice_columns"}: shifts {@code x >= at} right by {@code count} across rows
   *       {@code [yStart, yEnd)} and fills {@code [at, at + count)} either by copying columns
   *       starting at {@code copyFrom} (wrapping by {@code copyWidth}) or with {@code fillMetatile}.
   *   <li>{@code "tile_pattern"}: fills {@code (dstX,dstY,width,height)} with repeating 2D {@code
   *       pattern} anchored at {@code (anchorX,anchorY)} (preserves checkerboard parity).
   *   <li>{@code "shift_objects"}: shifts entities/warps/chests/pans/swaps/point-markers inside
   *       {@code [minX..maxX] x [minY..maxY]} by {@code (dx,dy)} tiles and optionally stretches zone
   *       markers spanning {@code stretchZonesAtX}.
   *   <li>{@code "stamp"}: copies {@code width x height} from {@code (srcX,srcY)} to {@code
   *       (dstX,dstY)} across BG1 and BG2 (with optional {@code clearBg2} and {@code shutDoors}
   *       replacement of BG1 {@code 0x00} door voids).
   *   <li>{@code "auto_bg2"}: declaratively paints BG2 across {@code (dstX,dstY,width,height)} by
   *       evaluating ordered {@link AutoBg2Rule} entries against BG1 cells and neighbors.
   * </ul>
   */
  public record LayoutOp(
      String op,
      String layer,
      Integer widthScreens,
      Integer heightScreens,
      Integer fillMetatile,
      Integer srcX,
      Integer srcY,
      Integer width,
      Integer height,
      Integer dstX,
      Integer dstY,
      Integer at,
      Integer count,
      Integer copyFrom,
      Integer copyWidth,
      Integer yStart,
      Integer yEnd,
      List<List<Integer>> pattern,
      Integer anchorX,
      Integer anchorY,
      Integer minX,
      Integer maxX,
      Integer minY,
      Integer maxY,
      Integer dx,
      Integer dy,
      Integer stretchZonesAtX,
      boolean clearBg2,
      Integer shutDoors,
      List<AutoBg2Rule> rules) {
    public LayoutOp {
      Objects.requireNonNull(op, "op");
      if (!"resize".equals(op)
          && !"copy_rect".equals(op)
          && !"splice_columns".equals(op)
          && !"tile_pattern".equals(op)
          && !"shift_objects".equals(op)
          && !"stamp".equals(op)
          && !"auto_bg2".equals(op)) {
        throw new IllegalArgumentException(
            "LayoutOp must be resize|copy_rect|splice_columns|tile_pattern|shift_objects|stamp|auto_bg2, got: "
                + op);
      }
      if (layer == null || layer.isBlank()) {
        layer = "auto_bg2".equals(op) ? "bg2" : "both";
      } else {
        layer = layer.trim().toLowerCase(Locale.ROOT);
      }
      if (!"bg1".equals(layer) && !"bg2".equals(layer) && !"both".equals(layer)) {
        throw new IllegalArgumentException("LayoutOp layer must be bg1|bg2|both, got: " + layer);
      }
      if (pattern != null) {
        List<List<Integer>> rows = new ArrayList<>(pattern.size());
        for (List<Integer> r : pattern) {
          rows.add(copyList(r));
        }
        pattern = Collections.unmodifiableList(rows);
      }
      if (shutDoors != null && (shutDoors.intValue() < 0 || shutDoors.intValue() > 255)) {
        throw new IllegalArgumentException(
            "LayoutOp shut_doors metatile out of range [0..255]: " + shutDoors);
      }
      if (rules != null) {
        rules = copyList(rules);
      }
    }

    /** Backward-compatible 27-arg constructor without {@code clearBg2}, {@code shutDoors}, {@code rules}. */
    public LayoutOp(
        String op,
        String layer,
        Integer widthScreens,
        Integer heightScreens,
        Integer fillMetatile,
        Integer srcX,
        Integer srcY,
        Integer width,
        Integer height,
        Integer dstX,
        Integer dstY,
        Integer at,
        Integer count,
        Integer copyFrom,
        Integer copyWidth,
        Integer yStart,
        Integer yEnd,
        List<List<Integer>> pattern,
        Integer anchorX,
        Integer anchorY,
        Integer minX,
        Integer maxX,
        Integer minY,
        Integer maxY,
        Integer dx,
        Integer dy,
        Integer stretchZonesAtX) {
      this(
          op,
          layer,
          widthScreens,
          heightScreens,
          fillMetatile,
          srcX,
          srcY,
          width,
          height,
          dstX,
          dstY,
          at,
          count,
          copyFrom,
          copyWidth,
          yStart,
          yEnd,
          pattern,
          anchorX,
          anchorY,
          minX,
          maxX,
          minY,
          maxY,
          dx,
          dy,
          stretchZonesAtX,
          false,
          null,
          null);
    }

    public static LayoutOp resize(String layer, int widthScreens, int heightScreens, int fill) {
      return new LayoutOp(
          "resize",
          layer,
          Integer.valueOf(widthScreens),
          Integer.valueOf(heightScreens),
          Integer.valueOf(fill),
          null, null, null, null, null, null,
          null, null, null, null, null, null,
          null, null, null,
          null, null, null, null, null, null, null,
          false, null, null);
    }

    public static LayoutOp copyRect(
        String layer, int srcX, int srcY, int width, int height, int dstX, int dstY) {
      return new LayoutOp(
          "copy_rect",
          layer,
          null, null, null,
          Integer.valueOf(srcX),
          Integer.valueOf(srcY),
          Integer.valueOf(width),
          Integer.valueOf(height),
          Integer.valueOf(dstX),
          Integer.valueOf(dstY),
          null, null, null, null, null, null,
          null, null, null,
          null, null, null, null, null, null, null,
          false, null, null);
    }

    public static LayoutOp spliceColumns(
        String layer,
        int at,
        int count,
        Integer copyFrom,
        Integer copyWidth,
        Integer yStart,
        Integer yEnd,
        Integer fill) {
      return new LayoutOp(
          "splice_columns",
          layer,
          null, null, fill,
          null, null, null, null, null, null,
          Integer.valueOf(at),
          Integer.valueOf(count),
          copyFrom,
          copyWidth,
          yStart,
          yEnd,
          null, null, null,
          null, null, null, null, null, null, null,
          false, null, null);
    }

    public static LayoutOp tilePattern(
        String layer,
        int x,
        int y,
        int width,
        int height,
        List<List<Integer>> pattern,
        int anchorX,
        int anchorY) {
      return new LayoutOp(
          "tile_pattern",
          layer,
          null, null, null,
          null, null,
          Integer.valueOf(width),
          Integer.valueOf(height),
          Integer.valueOf(x),
          Integer.valueOf(y),
          null, null, null, null, null, null,
          pattern,
          Integer.valueOf(anchorX),
          Integer.valueOf(anchorY),
          null, null, null, null, null, null, null,
          false, null, null);
    }

    public static LayoutOp shiftObjects(
        int minX, int maxX, int minY, int maxY, int dx, int dy, Integer stretchZonesAtX) {
      return new LayoutOp(
          "shift_objects",
          "both",
          null, null, null,
          null, null, null, null, null, null,
          null, null, null, null, null, null,
          null, null, null,
          Integer.valueOf(minX),
          Integer.valueOf(maxX),
          Integer.valueOf(minY),
          Integer.valueOf(maxY),
          Integer.valueOf(dx),
          Integer.valueOf(dy),
          stretchZonesAtX,
          false, null, null);
    }

    public static LayoutOp stamp(
        int srcX,
        int srcY,
        int width,
        int height,
        int dstX,
        int dstY,
        boolean clearBg2,
        Integer shutDoors) {
      return new LayoutOp(
          "stamp",
          "both",
          null, null, null,
          Integer.valueOf(srcX),
          Integer.valueOf(srcY),
          Integer.valueOf(width),
          Integer.valueOf(height),
          Integer.valueOf(dstX),
          Integer.valueOf(dstY),
          null, null, null, null, null, null,
          null, null, null,
          null, null, null, null, null, null, null,
          clearBg2,
          shutDoors,
          null);
    }

    public static LayoutOp stamp(int srcX, int srcY, int width, int height, int dstX, int dstY) {
      return stamp(srcX, srcY, width, height, dstX, dstY, false, null);
    }

    public static LayoutOp autoBg2(
        int x,
        int y,
        int width,
        int height,
        int anchorX,
        int anchorY,
        List<AutoBg2Rule> rules) {
      return new LayoutOp(
          "auto_bg2",
          "bg2",
          null, null, null,
          null, null,
          Integer.valueOf(width),
          Integer.valueOf(height),
          Integer.valueOf(x),
          Integer.valueOf(y),
          null, null, null, null, null, null,
          null,
          Integer.valueOf(anchorX),
          Integer.valueOf(anchorY),
          null, null, null, null, null, null, null,
          false,
          null,
          Objects.requireNonNull(rules, "rules"));
    }

    public static LayoutOp autoBg2(int x, int y, int width, int height, List<AutoBg2Rule> rules) {
      return autoBg2(x, y, width, height, 0, 0, rules);
    }
  }

  public record CellPatch(int x, int y, int metatile) {
    public CellPatch {
      if (x < 0 || y < 0 || metatile < 0 || metatile > 255) {
        throw new IllegalArgumentException(
            "Invalid cell patch (" + x + "," + y + ")=" + metatile);
      }
    }
  }

  public record RectFillPatch(int x, int y, int width, int height, int metatile) {
    public RectFillPatch {
      if (x < 0 || y < 0 || width <= 0 || height <= 0 || metatile < 0 || metatile > 255) {
        throw new IllegalArgumentException(
            "Invalid rect fill (" + x + "," + y + "," + width + "," + height + ")=" + metatile);
      }
    }
  }

  public record MetatileCollisionPatch(String layer, int metatile, int collision) {
    public MetatileCollisionPatch {
      Objects.requireNonNull(layer, "layer");
      if (metatile < 0 || metatile > 255 || collision < 0 || collision > 15) {
        throw new IllegalArgumentException(
            "Invalid metatile collision patch: mt=" + metatile + " col=" + collision);
      }
    }
  }

  /** Delta op: {@code "add"}, {@code "replace"}, or {@code "remove"}. */
  public record WarpDelta(
      String op,
      Integer index,
      Integer tileX,
      Integer tileY,
      Integer width,
      Integer height,
      String destMap,
      Integer destX,
      Integer destY,
      Integer facing,
      Integer camBounds) {
    public WarpDelta {
      validateOp(op);
    }
  }

  public record CameraPanDelta(
      String op,
      Integer index,
      Integer tileX,
      Integer tileY,
      Integer width,
      Integer height,
      Integer camBounds,
      Integer mode,
      Integer paramA,
      Integer paramB,
      Integer paramC,
      Integer paramD,
      Integer paramE) {
    public CameraPanDelta {
      validateOp(op);
    }
  }

  public record EntityDelta(
      String op,
      Integer index,
      Integer tileX,
      Integer tileY,
      Integer oamCfg,
      String actor,
      Integer entityType,
      Integer rewardFlag,
      Integer enemyParam) {
    public EntityDelta {
      validateOp(op);
    }
  }

  public record ChestDelta(
      String op,
      Integer index,
      Integer tileX,
      Integer tileY,
      String flag,
      String item) {
    public ChestDelta {
      validateOp(op);
    }
  }

  public record TileSwapDelta(
      String op,
      String id,
      Integer layer,
      Integer srcTileX,
      Integer srcTileY,
      Integer dstTileX,
      Integer dstTileY,
      Integer width,
      Integer height) {
    public TileSwapDelta {
      validateOp(op);
    }
  }

  public record MarkerDelta(
      String op,
      String id,
      Integer x,
      Integer y,
      Integer width,
      Integer height,
      String kind,
      String anchor) {
    public MarkerDelta {
      validateOp(op);
      if (anchor != null) {
        String norm = anchor.trim().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) {
          anchor = null;
        } else {
          if (!"center".equals(norm) && !"feet".equals(norm)) {
            throw new IllegalArgumentException(
                "MarkerDelta anchor must be center|feet, got: " + anchor);
          }
          anchor = norm;
        }
      }
    }

    /** Backward-compatible 7-arg constructor without {@code anchor}. */
    public MarkerDelta(
        String op,
        String id,
        Integer x,
        Integer y,
        Integer width,
        Integer height,
        String kind) {
      this(op, id, x, y, width, height, kind, null);
    }
  }

  public record SceneMetaPatch(
      Integer ppuPreset,
      Integer clearReward,
      Integer playableWidthTiles,
      Integer playableHeightTiles,
      boolean override) {
    public SceneMetaPatch(Integer ppuPreset, Integer clearReward) {
      this(ppuPreset, clearReward, null, null, false);
    }

    public SceneMetaPatch(
        Integer ppuPreset,
        Integer clearReward,
        Integer playableWidthTiles,
        Integer playableHeightTiles) {
      this(ppuPreset, clearReward, playableWidthTiles, playableHeightTiles, false);
    }

    public boolean isEmpty() {
      return ppuPreset == null
          && clearReward == null
          && playableWidthTiles == null
          && playableHeightTiles == null;
    }
  }

  private static void validateOp(String op) {
    if (!"add".equals(op) && !"replace".equals(op) && !"remove".equals(op)) {
      throw new IllegalArgumentException("Delta op must be add|replace|remove, got: " + op);
    }
  }

  private static <T> List<T> copyList(List<T> in) {
    return in == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(in));
  }
}
