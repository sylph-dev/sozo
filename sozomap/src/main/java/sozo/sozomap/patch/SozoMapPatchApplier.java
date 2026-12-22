package sozo.sozomap.patch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import sozo.sozomap.ir.Metatile;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.sozomap.ir.MapPatchIr.AutoBg2Rule;
import sozo.sozomap.ir.MapPatchIr.CameraPanDelta;
import sozo.sozomap.ir.MapPatchIr.CellPatch;
import sozo.sozomap.ir.MapPatchIr.ChestDelta;
import sozo.sozomap.ir.MapPatchIr.EntityDelta;
import sozo.sozomap.ir.MapPatchIr.LayoutOp;
import sozo.sozomap.ir.MapPatchIr.MapPatch;
import sozo.sozomap.ir.MapPatchIr.MarkerDelta;
import sozo.sozomap.ir.MapPatchIr.MetatileCollisionPatch;
import sozo.sozomap.ir.MapPatchIr.RectFillPatch;
import sozo.sozomap.ir.MapPatchIr.SceneMetaPatch;
import sozo.sozomap.ir.MapPatchIr.TileSwapDelta;
import sozo.sozomap.ir.MapPatchIr.WarpDelta;
import sozo.sozomap.ir.MapSceneIr.CameraPanObject;
import sozo.sozomap.ir.MapSceneIr.ChestObject;
import sozo.sozomap.ir.MapSceneIr.EntitySpawnObject;
import sozo.sozomap.ir.MapSceneIr.MarkerObject;
import sozo.sozomap.ir.MapSceneIr.RoomMap;
import sozo.sozomap.ir.MapSceneIr.SceneMetadata;
import sozo.sozomap.ir.MapSceneIr.TileLayerData;
import sozo.sozomap.ir.MapSceneIr.TileSwapObject;
import sozo.sozomap.ir.MapSceneIr.TilesetAsset;
import sozo.sozomap.ir.MapSceneIr.WarpObject;
import sozo.sozomap.ir.MapSymbolIndex;

/**
 * Deterministically stacks and applies clean-room {@link MapPatch} deltas onto a baseline {@link
 * RoomMap}, detecting multi-patch conflicts on overlapping cells, metatile collisions, object
 * indices, and scene metadata.
 */
public final class SozoMapPatchApplier {

  private SozoMapPatchApplier() {}

  /** Conflict resolution strategy when stacking multiple patches onto the same room. */
  public enum ConflictMode {
    /** Throw {@link PatchConflictException} if any two patches write conflicting values. */
    FAIL_ON_CONFLICT,
    /** Apply patches in order so later patches win, while recording all conflicts in {@link ApplyResult}. */
    LAST_WINS
  }

  /** Describes one conflict detected between two patches during ordered stacking. */
  public record PatchConflict(
      String kind,
      String target,
      int patchIndexA,
      int patchIndexB,
      String valueA,
      String valueB,
      String message) {
    public PatchConflict {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(target, "target");
      Objects.requireNonNull(valueA, "valueA");
      Objects.requireNonNull(valueB, "valueB");
      Objects.requireNonNull(message, "message");
    }
  }

  /** Exception thrown under {@link ConflictMode#FAIL_ON_CONFLICT} when conflicts are detected. */
  public static final class PatchConflictException extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final List<PatchConflict> conflicts;

    public PatchConflictException(List<PatchConflict> conflicts) {
      super(buildMessage(conflicts));
      this.conflicts = Collections.unmodifiableList(new ArrayList<>(conflicts));
    }

    public List<PatchConflict> conflicts() {
      return conflicts;
    }

    private static String buildMessage(List<PatchConflict> conflicts) {
      if (conflicts.isEmpty()) {
        return "Map patch conflict";
      }
      return conflicts.size()
          + " map patch conflict(s), first: "
          + conflicts.get(0).message();
    }
  }

  /** Output of applying zero or more {@link MapPatch} deltas to a {@link RoomMap}. */
  public record ApplyResult(
      RoomMap room,
      List<MetatileCollisionPatch> metatileCollisions,
      List<PatchConflict> conflicts,
      boolean dirty) {
    public ApplyResult {
      Objects.requireNonNull(room, "room");
      metatileCollisions =
          metatileCollisions == null
              ? List.of()
              : Collections.unmodifiableList(new ArrayList<>(metatileCollisions));
      conflicts =
          conflicts == null
              ? List.of()
              : Collections.unmodifiableList(new ArrayList<>(conflicts));
    }

    public boolean hasConflicts() {
      return !conflicts.isEmpty();
    }
  }

  /** Applies a single patch using {@link ConflictMode#LAST_WINS}. */
  public static ApplyResult apply(RoomMap base, MapPatch patch, MapSymbolIndex symbols) {
    Objects.requireNonNull(patch, "patch");
    return apply(base, List.of(patch), symbols, ConflictMode.LAST_WINS);
  }

  /**
   * Stacks {@code patches} deterministically onto {@code base} using {@link ConflictMode#LAST_WINS},
   * returning the patched room, merged metatile collision overrides, and any detected conflicts.
   */
  public static ApplyResult apply(RoomMap base, List<MapPatch> patches, MapSymbolIndex symbols) {
    return apply(base, patches, symbols, ConflictMode.LAST_WINS);
  }

  /**
   * Stacks {@code patches} deterministically onto {@code base} under the requested {@link
   * ConflictMode}.
   */
  public static ApplyResult apply(
      RoomMap base, List<MapPatch> patches, MapSymbolIndex symbols, ConflictMode mode) {
    Objects.requireNonNull(base, "base");
    List<MapPatch> patchList = patches == null ? List.of() : patches;
    MapSymbolIndex sym = symbols == null ? MapSymbolIndex.empty() : symbols;
    ConflictMode effectiveMode = mode == null ? ConflictMode.LAST_WINS : mode;

    if (patchList.isEmpty()) {
      return new ApplyResult(base, List.of(), List.of(), false);
    }

    List<PatchConflict> conflicts = new ArrayList<>();

    int[] bg1Cells = base.bg1() != null ? base.bg1().copyCells() : null;
    int bg1W = base.bg1() != null ? base.bg1().width() : 0;
    int bg1H = base.bg1() != null ? base.bg1().height() : 0;
    Map<Long, CellWrite> bg1Writes = new HashMap<>();

    int[] bg2Cells = base.bg2() != null ? base.bg2().copyCells() : null;
    int bg2W = base.bg2() != null ? base.bg2().width() : 0;
    int bg2H = base.bg2() != null ? base.bg2().height() : 0;
    Map<Long, CellWrite> bg2Writes = new HashMap<>();

    Map<String, CollisionWrite> mtColWrites = new LinkedHashMap<>();

    IndexedState<WarpObject, WarpDelta> warpState =
        new IndexedState<>(base.warps(), WarpObject::index);
    IndexedState<CameraPanObject, CameraPanDelta> panState =
        new IndexedState<>(base.cameraPans(), CameraPanObject::index);
    IndexedState<EntitySpawnObject, EntityDelta> entityState =
        new IndexedState<>(base.entities(), EntitySpawnObject::index);
    IndexedState<ChestObject, ChestDelta> chestState =
        new IndexedState<>(base.chests(), ChestObject::index);

    Map<String, TileSwapObject> tileSwaps = new LinkedHashMap<>();
    Set<String> baseTileSwapIds = new HashSet<>();
    for (TileSwapObject ts : base.tileSwaps()) {
      tileSwaps.put(ts.id(), ts);
      baseTileSwapIds.add(ts.id());
    }
    Map<String, ObjWrite<TileSwapDelta>> tileSwapWrites = new HashMap<>();

    Map<String, MarkerObject> markers = new LinkedHashMap<>();
    Set<String> baseMarkerIds = new HashSet<>();
    for (MarkerObject m : base.markers()) {
      markers.put(m.id(), m);
      baseMarkerIds.add(m.id());
    }
    Map<String, ObjWrite<MarkerDelta>> markerWrites = new HashMap<>();

    int ppuPreset = base.scene().ppuPreset();
    int clearReward = base.scene().clearReward();
    Integer playableWidthTiles = base.scene().playableWidthTiles();
    Integer playableHeightTiles = base.scene().playableHeightTiles();
    MetaWrite ppuWrite = null;
    MetaWrite rewardWrite = null;
    MetaWrite playableWWrite = null;
    MetaWrite playableHWrite = null;

    Set<String> extUsed = new LinkedHashSet<>(base.scene().extensionsUsed());
    Set<String> extRequired = new LinkedHashSet<>(base.scene().extensionsRequired());

    for (int pIdx = 0; pIdx < patchList.size(); pIdx++) {
      MapPatch p = Objects.requireNonNull(patchList.get(pIdx), "patch[" + pIdx + "]");
      if (!PatchSymbols.matchesTargetMap(p.targetMap(), base, sym)) {
        throw new IllegalArgumentException(
            "Patch["
                + pIdx
                + "] target_map '"
                + p.targetMap()
                + "' does not match room "
                + base.symbol()
                + " (id="
                + TableBinary.hex8(base.mapId())
                + ")");
      }

      for (LayoutOp lo : p.layoutOps()) {
        boolean applyBg1 = "bg1".equals(lo.layer()) || "both".equals(lo.layer());
        boolean applyBg2 = "bg2".equals(lo.layer()) || "both".equals(lo.layer());
        if ("resize".equals(lo.op())) {
          int ws = requireInt(lo.widthScreens(), "width_screens", "layout_op", pIdx);
          int hs = requireInt(lo.heightScreens(), "height_screens", "layout_op", pIdx);
          int fill = lo.fillMetatile() != null ? lo.fillMetatile().intValue() : 0;
          if (ws <= 0 || hs <= 0 || ws > 0xFF || hs > 0xFF) {
            throw new IllegalArgumentException(
                "Invalid resize screen dimensions " + ws + "x" + hs + " in patch[" + pIdx + "]");
          }
          if (fill < 0 || fill > 255) {
            throw new IllegalArgumentException("Invalid resize fill metatile: " + fill);
          }
          int nw = ws * 16;
          int nh = hs * 16;
          if (applyBg1) {
            if (bg1Cells == null) {
              throw new IllegalArgumentException(
                  "Patch[" + pIdx + "] resizes bg1, but room has no bg1");
            }
            bg1Cells = resizeGrid(bg1Cells, bg1W, bg1H, nw, nh, fill);
            bg1W = nw;
            bg1H = nh;
          }
          if (applyBg2) {
            if (bg2Cells == null) {
              if ("bg2".equals(lo.layer())) {
                throw new IllegalArgumentException(
                    "Patch[" + pIdx + "] resizes bg2, but room has no bg2");
              }
            } else {
              bg2Cells = resizeGrid(bg2Cells, bg2W, bg2H, nw, nh, fill);
              bg2W = nw;
              bg2H = nh;
            }
          }
        } else if ("copy_rect".equals(lo.op())) {
          int sx = requireInt(lo.srcX(), "src_x", "layout_op", pIdx);
          int sy = requireInt(lo.srcY(), "src_y", "layout_op", pIdx);
          int cw = requireInt(lo.width(), "width", "layout_op", pIdx);
          int ch = requireInt(lo.height(), "height", "layout_op", pIdx);
          int dx = requireInt(lo.dstX(), "dst_x", "layout_op", pIdx);
          int dy = requireInt(lo.dstY(), "dst_y", "layout_op", pIdx);
          if (applyBg1) {
            if (bg1Cells == null) {
              throw new IllegalArgumentException(
                  "Patch[" + pIdx + "] copy_rect targets bg1, but room has no bg1");
            }
            copyRectInPlace("bg1", bg1Cells, bg1W, bg1H, sx, sy, cw, ch, dx, dy);
          }
          if (applyBg2) {
            if (bg2Cells == null) {
              if ("bg2".equals(lo.layer())) {
                throw new IllegalArgumentException(
                    "Patch[" + pIdx + "] copy_rect targets bg2, but room has no bg2");
              }
            } else {
              copyRectInPlace("bg2", bg2Cells, bg2W, bg2H, sx, sy, cw, ch, dx, dy);
            }
          }
        } else if ("splice_columns".equals(lo.op())) {
          int at = requireInt(lo.at(), "at", "layout_op", pIdx);
          int count = requireInt(lo.count(), "count", "layout_op", pIdx);
          int fill = lo.fillMetatile() != null ? lo.fillMetatile().intValue() : 0;
          if (applyBg1) {
            if (bg1Cells == null) {
              throw new IllegalArgumentException(
                  "Patch[" + pIdx + "] splice_columns targets bg1, but room has no bg1");
            }
            int ys = lo.yStart() != null ? lo.yStart().intValue() : 0;
            int ye = lo.yEnd() != null ? lo.yEnd().intValue() : bg1H;
            spliceColumnsInPlace(
                "bg1", bg1Cells, bg1W, bg1H, at, count, lo.copyFrom(), lo.copyWidth(), ys, ye, fill);
          }
          if (applyBg2) {
            if (bg2Cells == null) {
              if ("bg2".equals(lo.layer())) {
                throw new IllegalArgumentException(
                    "Patch[" + pIdx + "] splice_columns targets bg2, but room has no bg2");
              }
            } else {
              int ys = lo.yStart() != null ? lo.yStart().intValue() : 0;
              int ye = lo.yEnd() != null ? lo.yEnd().intValue() : bg2H;
              spliceColumnsInPlace(
                  "bg2", bg2Cells, bg2W, bg2H, at, count, lo.copyFrom(), lo.copyWidth(), ys, ye, fill);
            }
          }
        } else if ("tile_pattern".equals(lo.op())) {
          int dx = requireInt(lo.dstX(), "x", "layout_op", pIdx);
          int dy = requireInt(lo.dstY(), "y", "layout_op", pIdx);
          int cw = requireInt(lo.width(), "width", "layout_op", pIdx);
          int ch = requireInt(lo.height(), "height", "layout_op", pIdx);
          if (lo.pattern() == null || lo.pattern().isEmpty() || lo.pattern().get(0).isEmpty()) {
            throw new IllegalArgumentException("tile_pattern requires non-empty 2D pattern");
          }
          int ax = lo.anchorX() != null ? lo.anchorX().intValue() : 0;
          int ay = lo.anchorY() != null ? lo.anchorY().intValue() : 0;
          if (applyBg1) {
            if (bg1Cells == null) {
              throw new IllegalArgumentException(
                  "Patch[" + pIdx + "] tile_pattern targets bg1, but room has no bg1");
            }
            tilePatternInPlace("bg1", bg1Cells, bg1W, bg1H, dx, dy, cw, ch, lo.pattern(), ax, ay);
          }
          if (applyBg2) {
            if (bg2Cells == null) {
              if ("bg2".equals(lo.layer())) {
                throw new IllegalArgumentException(
                    "Patch[" + pIdx + "] tile_pattern targets bg2, but room has no bg2");
              }
            } else {
              tilePatternInPlace("bg2", bg2Cells, bg2W, bg2H, dx, dy, cw, ch, lo.pattern(), ax, ay);
            }
          }
        } else if ("shift_objects".equals(lo.op())) {
          int minX = lo.minX() != null ? lo.minX().intValue() : 0;
          int maxX = lo.maxX() != null ? lo.maxX().intValue() : 255;
          int minY = lo.minY() != null ? lo.minY().intValue() : 0;
          int maxY = lo.maxY() != null ? lo.maxY().intValue() : 255;
          int dx = lo.dx() != null ? lo.dx().intValue() : 0;
          int dy = lo.dy() != null ? lo.dy().intValue() : 0;
          shiftObjectsInPlace(
              warpState, panState, entityState, chestState, tileSwaps, markers,
              minX, maxX, minY, maxY, dx, dy, lo.stretchZonesAtX());
        } else if ("stamp".equals(lo.op())) {
          int sx = requireInt(lo.srcX(), "src_x", "layout_op", pIdx);
          int sy = requireInt(lo.srcY(), "src_y", "layout_op", pIdx);
          int cw = requireInt(lo.width(), "width", "layout_op", pIdx);
          int ch = requireInt(lo.height(), "height", "layout_op", pIdx);
          int dx = requireInt(lo.dstX(), "dst_x", "layout_op", pIdx);
          int dy = requireInt(lo.dstY(), "dst_y", "layout_op", pIdx);
          if (bg1Cells == null) {
            throw new IllegalArgumentException(
                "Patch[" + pIdx + "] stamp targets bg1, but room has no bg1");
          }
          copyRectInPlace("bg1", bg1Cells, bg1W, bg1H, sx, sy, cw, ch, dx, dy);
          if (lo.shutDoors() != null) {
            int doorMt = lo.shutDoors().intValue() & 0xFF;
            for (int y = dy; y < dy + ch; y++) {
              int rowOff = y * bg1W;
              for (int x = dx; x < dx + cw; x++) {
                if ((bg1Cells[rowOff + x] & 0xFF) == 0) {
                  bg1Cells[rowOff + x] = doorMt;
                }
              }
            }
          }
          if (bg2Cells != null) {
            if (lo.clearBg2()) {
              clearRectInPlace("bg2", bg2Cells, bg2W, bg2H, dx, dy, cw, ch);
            } else {
              copyRectInPlace("bg2", bg2Cells, bg2W, bg2H, sx, sy, cw, ch, dx, dy);
            }
          }
        } else if ("auto_bg2".equals(lo.op())) {
          int rx = requireInt(lo.dstX(), "x", "layout_op", pIdx);
          int ry = requireInt(lo.dstY(), "y", "layout_op", pIdx);
          int rw = requireInt(lo.width(), "width", "layout_op", pIdx);
          int rh = requireInt(lo.height(), "height", "layout_op", pIdx);
          int ax = lo.anchorX() != null ? lo.anchorX().intValue() : 0;
          int ay = lo.anchorY() != null ? lo.anchorY().intValue() : 0;
          if (lo.rules() == null || lo.rules().isEmpty()) {
            throw new IllegalArgumentException(
                "Patch[" + pIdx + "] auto_bg2 requires non-empty rules");
          }
          if (bg1Cells == null) {
            throw new IllegalArgumentException(
                "Patch[" + pIdx + "] auto_bg2 requires bg1 layer, but room has no bg1");
          }
          if (bg2Cells == null) {
            throw new IllegalArgumentException(
                "Patch[" + pIdx + "] auto_bg2 requires bg2 layer, but room has no bg2");
          }
          autoBg2InPlace(
              bg1Cells, bg1W, bg1H, bg2Cells, bg2W, bg2H, rx, ry, rw, rh, ax, ay, lo.rules());
        }
      }

      applyLayerEdits(
          "bg1", pIdx, p.bg1Rects(), p.bg1Cells(), bg1Cells, bg1W, bg1H, bg1Writes, conflicts);
      applyLayerEdits(
          "bg2", pIdx, p.bg2Rects(), p.bg2Cells(), bg2Cells, bg2W, bg2H, bg2Writes, conflicts);

      for (MetatileCollisionPatch mc : p.metatileCollisions()) {
        String layer = PatchSymbols.normalizeLayerName(mc.layer());
        if (!"bg1".equals(layer) && !"bg2".equals(layer)) {
          throw new IllegalArgumentException(
              "Invalid metatile collision layer '" + mc.layer() + "' in patch[" + pIdx + "]");
        }
        String key = layer + ":" + mc.metatile();
        CollisionWrite prev = mtColWrites.get(key);
        if (prev != null && prev.patchIndex != pIdx && prev.collision != mc.collision()) {
          conflicts.add(
              new PatchConflict(
                  "metatile_collision",
                  key,
                  prev.patchIndex,
                  pIdx,
                  String.valueOf(prev.collision),
                  String.valueOf(mc.collision()),
                  "Conflict on metatile_collision "
                      + key
                      + ": patch["
                      + prev.patchIndex
                      + "]="
                      + prev.collision
                      + " vs patch["
                      + pIdx
                      + "]="
                      + mc.collision()));
        }
        mtColWrites.put(key, new CollisionWrite(pIdx, layer, mc.metatile(), mc.collision()));
      }

      applyWarps(pIdx, p.warps(), warpState, sym, conflicts);
      applyCameraPans(pIdx, p.cameraPans(), panState, conflicts);
      applyEntities(pIdx, p.entities(), entityState, sym, conflicts);
      applyChests(pIdx, p.chests(), chestState, sym, conflicts);
      applyTileSwaps(
          pIdx, p.tileSwaps(), tileSwaps, baseTileSwapIds, tileSwapWrites, conflicts);
      applyMarkers(
          pIdx, p.markers(), markers, baseMarkerIds, markerWrites, conflicts);

      if (p.sceneMeta() != null) {
        SceneMetaPatch sm = p.sceneMeta();
        boolean allowOverride = sm.override();
        if (sm.ppuPreset() != null) {
          int v = sm.ppuPreset().intValue();
          if (!allowOverride && ppuWrite != null && ppuWrite.patchIndex != pIdx && ppuWrite.value != v) {
            conflicts.add(
                new PatchConflict(
                    "scene_meta",
                    "ppu_preset",
                    ppuWrite.patchIndex,
                    pIdx,
                    String.valueOf(ppuWrite.value),
                    String.valueOf(v),
                    "Conflict on scene_meta.ppu_preset: patch["
                        + ppuWrite.patchIndex
                        + "]="
                        + ppuWrite.value
                        + " vs patch["
                        + pIdx
                        + "]="
                        + v));
          }
          ppuPreset = v;
          ppuWrite = new MetaWrite(pIdx, v);
        }
        if (sm.clearReward() != null) {
          int v = sm.clearReward().intValue();
          if (!allowOverride && rewardWrite != null && rewardWrite.patchIndex != pIdx && rewardWrite.value != v) {
            conflicts.add(
                new PatchConflict(
                    "scene_meta",
                    "clear_reward",
                    rewardWrite.patchIndex,
                    pIdx,
                    String.valueOf(rewardWrite.value),
                    String.valueOf(v),
                    "Conflict on scene_meta.clear_reward: patch["
                        + rewardWrite.patchIndex
                        + "]="
                        + rewardWrite.value
                        + " vs patch["
                        + pIdx
                        + "]="
                        + v));
          }
          clearReward = v;
          rewardWrite = new MetaWrite(pIdx, v);
        }
        if (sm.playableWidthTiles() != null) {
          int v = sm.playableWidthTiles().intValue();
          if (!allowOverride && playableWWrite != null && playableWWrite.patchIndex != pIdx && playableWWrite.value != v) {
            conflicts.add(
                new PatchConflict(
                    "scene_meta",
                    "playable_width_tiles",
                    playableWWrite.patchIndex,
                    pIdx,
                    String.valueOf(playableWWrite.value),
                    String.valueOf(v),
                    "Conflict on scene_meta.playable_width_tiles"));
          }
          playableWidthTiles = Integer.valueOf(v);
          playableWWrite = new MetaWrite(pIdx, v);
        }
        if (sm.playableHeightTiles() != null) {
          int v = sm.playableHeightTiles().intValue();
          if (!allowOverride && playableHWrite != null && playableHWrite.patchIndex != pIdx && playableHWrite.value != v) {
            conflicts.add(
                new PatchConflict(
                    "scene_meta",
                    "playable_height_tiles",
                    playableHWrite.patchIndex,
                    pIdx,
                    String.valueOf(playableHWrite.value),
                    String.valueOf(v),
                    "Conflict on scene_meta.playable_height_tiles"));
          }
          playableHeightTiles = Integer.valueOf(v);
          playableHWrite = new MetaWrite(pIdx, v);
        }
      }

      extUsed.addAll(p.extensionsUsed());
      extRequired.addAll(p.extensionsRequired());
    }

    if (effectiveMode == ConflictMode.FAIL_ON_CONFLICT && !conflicts.isEmpty()) {
      throw new PatchConflictException(conflicts);
    }

    TileLayerData newBg1 =
        base.bg1() != null
            ? new TileLayerData(
                base.bg1().name(),
                base.bg1().layoutAtomId(),
                base.bg1().tilesetId(),
                bg1W,
                bg1H,
                bg1Cells)
            : null;
    TileLayerData newBg2 =
        base.bg2() != null
            ? new TileLayerData(
                base.bg2().name(),
                base.bg2().layoutAtomId(),
                base.bg2().tilesetId(),
                bg2W,
                bg2H,
                bg2Cells)
            : null;

    SceneMetadata newScene =
        new SceneMetadata(
            base.scene().mapId(),
            base.scene().reserved(),
            base.scene().symbol(),
            ppuPreset,
            clearReward,
            base.scene().warpListId(),
            base.scene().warpTerminator(),
            base.scene().panTerminator(),
            base.scene().spawnListId(),
            base.scene().bannerRef(),
            base.scene().chestListId(),
            base.scene().chestTerminator(),
            base.scene().sharedAssetPolicy(),
            base.scene().rawCommands(),
            new ArrayList<>(extUsed),
            new ArrayList<>(extRequired),
            playableWidthTiles,
            playableHeightTiles);

    int roomW =
        newBg1 != null
            ? (newBg2 != null ? Math.max(newBg1.width(), newBg2.width()) : newBg1.width())
            : (newBg2 != null ? newBg2.width() : base.widthTiles());
    int roomH =
        newBg1 != null
            ? (newBg2 != null ? Math.max(newBg1.height(), newBg2.height()) : newBg1.height())
            : (newBg2 != null ? newBg2.height() : base.heightTiles());

    RoomMap patched =
        new RoomMap(
            base.mapId(),
            base.symbol(),
            base.slug(),
            roomW,
            roomH,
            newBg1,
            newBg2,
            new ArrayList<>(warpState.items.values()),
            new ArrayList<>(panState.items.values()),
            new ArrayList<>(entityState.items.values()),
            new ArrayList<>(chestState.items.values()),
            new ArrayList<>(tileSwaps.values()),
            new ArrayList<>(markers.values()),
            newScene);

    List<MetatileCollisionPatch> colPatches = new ArrayList<>(mtColWrites.size());
    for (CollisionWrite cw : mtColWrites.values()) {
      colPatches.add(new MetatileCollisionPatch(cw.layer, cw.metatile, cw.collision));
    }

    boolean dirty = !patched.equals(base) || !colPatches.isEmpty();
    return new ApplyResult(patched, colPatches, conflicts, dirty);
  }

  /**
   * Applies {@link MetatileCollisionPatch} overrides for {@code layer} ({@code "bg1"} or {@code
   * "bg2"}) onto a {@link TilesetAsset}, returning an updated copy (or {@code tileset} if none
   * match).
   */
  public static TilesetAsset applyMetatileCollisions(
      TilesetAsset tileset, String layer, List<MetatileCollisionPatch> overrides) {
    Objects.requireNonNull(tileset, "tileset");
    String normLayer = PatchSymbols.normalizeLayerName(layer);
    if (overrides == null || overrides.isEmpty()) {
      return tileset;
    }
    List<Metatile> mts = new ArrayList<>(tileset.metatiles());
    boolean changed = false;
    for (MetatileCollisionPatch mc : overrides) {
      if (!normLayer.equals(PatchSymbols.normalizeLayerName(mc.layer()))) {
        continue;
      }
      int idx = mc.metatile();
      if (idx < 0 || idx >= mts.size()) {
        throw new IllegalArgumentException(
            "Metatile index " + idx + " out of bounds for tileset " + tileset.id());
      }
      Metatile old = mts.get(idx);
      if (old.collision() != mc.collision()) {
        mts.set(idx, new Metatile(old.tl(), old.tr(), old.bl(), old.br(), mc.collision()));
        changed = true;
      }
    }
    if (!changed) {
      return tileset;
    }
    return new TilesetAsset(
        tileset.id(),
        tileset.metatileAtomId(),
        tileset.paletteAtomId(),
        tileset.gfxAtomIds(),
        mts);
  }

  private static int[] resizeGrid(int[] old, int oldW, int oldH, int newW, int newH, int fill) {
    int[] next = new int[newW * newH];
    java.util.Arrays.fill(next, fill & 0xFF);
    int copyW = Math.min(oldW, newW);
    int copyH = Math.min(oldH, newH);
    for (int y = 0; y < copyH; y++) {
      System.arraycopy(old, y * oldW, next, y * newW, copyW);
    }
    return next;
  }

  private static void copyRectInPlace(
      String layerName,
      int[] grid,
      int w,
      int h,
      int sx,
      int sy,
      int cw,
      int ch,
      int dx,
      int dy) {
    if (cw <= 0 || ch <= 0) {
      throw new IllegalArgumentException(
          "copy_rect on " + layerName + " requires positive width/height, got " + cw + "x" + ch);
    }
    if (sx < 0 || sy < 0 || sx + cw > w || sy + ch > h) {
      throw new IllegalArgumentException(
          "copy_rect source ("
              + sx
              + ","
              + sy
              + ","
              + cw
              + "x"
              + ch
              + ") out of bounds for "
              + layerName
              + " ("
              + w
              + "x"
              + h
              + ")");
    }
    if (dx < 0 || dy < 0 || dx + cw > w || dy + ch > h) {
      throw new IllegalArgumentException(
          "copy_rect destination ("
              + dx
              + ","
              + dy
              + ","
              + cw
              + "x"
              + ch
              + ") out of bounds for "
              + layerName
              + " ("
              + w
              + "x"
              + h
              + ")");
    }
    int[] snap = new int[cw * ch];
    for (int y = 0; y < ch; y++) {
      System.arraycopy(grid, (sy + y) * w + sx, snap, y * cw, cw);
    }
    for (int y = 0; y < ch; y++) {
      System.arraycopy(snap, y * cw, grid, (dy + y) * w + dx, cw);
    }
  }

  private static void spliceColumnsInPlace(
      String layerName,
      int[] grid,
      int w,
      int h,
      int at,
      int count,
      Integer copyFrom,
      Integer copyWidth,
      int yStart,
      int yEnd,
      int fill) {
    if (count <= 0) {
      throw new IllegalArgumentException("splice_columns count must be > 0: " + count);
    }
    if (at < 0 || at + count > w || yStart < 0 || yEnd > h || yStart >= yEnd) {
      throw new IllegalArgumentException(
          "splice_columns out of bounds on "
              + layerName
              + " ("
              + w
              + "x"
              + h
              + "): at="
              + at
              + " count="
              + count
              + " y=["
              + yStart
              + ","
              + yEnd
              + ")");
    }
    int cw = copyWidth != null ? copyWidth.intValue() : count;
    if (copyFrom != null) {
      int cf = copyFrom.intValue();
      if (cw <= 0 || cf < 0 || cf + cw > w) {
        throw new IllegalArgumentException(
            "splice_columns copy_from=" + cf + " copy_width=" + cw + " out of bounds for " + w);
      }
    }
    int[] rowSnap = new int[w];
    for (int y = yStart; y < yEnd; y++) {
      System.arraycopy(grid, y * w, rowSnap, 0, w);
      // Shift [at .. w - count - 1] right by count
      int shiftLen = w - count - at;
      if (shiftLen > 0) {
        System.arraycopy(rowSnap, at, grid, y * w + at + count, shiftLen);
      }
      // Fill [at .. at + count - 1]
      for (int k = 0; k < count; k++) {
        int tile =
            copyFrom != null
                ? rowSnap[copyFrom.intValue() + (k % cw)]
                : (fill & 0xFF);
        grid[y * w + at + k] = tile & 0xFF;
      }
    }
  }

  private static void clearRectInPlace(
      String layerName, int[] grid, int w, int h, int dx, int dy, int cw, int ch) {
    if (cw <= 0 || ch <= 0 || dx < 0 || dy < 0 || dx + cw > w || dy + ch > h) {
      throw new IllegalArgumentException(
          "stamp clear_bg2 rect ("
              + dx
              + ","
              + dy
              + ","
              + cw
              + "x"
              + ch
              + ") out of bounds for "
              + layerName
              + " ("
              + w
              + "x"
              + h
              + ")");
    }
    for (int y = dy; y < dy + ch; y++) {
      java.util.Arrays.fill(grid, y * w + dx, y * w + dx + cw, 0);
    }
  }

  private static void autoBg2InPlace(
      int[] bg1,
      int bg1W,
      int bg1H,
      int[] bg2,
      int bg2W,
      int bg2H,
      int rx,
      int ry,
      int rw,
      int rh,
      int ax,
      int ay,
      List<AutoBg2Rule> rules) {
    if (rw <= 0
        || rh <= 0
        || rx < 0
        || ry < 0
        || rx + rw > bg1W
        || ry + rh > bg1H
        || rx + rw > bg2W
        || ry + rh > bg2H) {
      throw new IllegalArgumentException(
          "auto_bg2 rect ("
              + rx
              + ","
              + ry
              + ","
              + rw
              + "x"
              + rh
              + ") out of bounds for bg1("
              + bg1W
              + "x"
              + bg1H
              + ") / bg2("
              + bg2W
              + "x"
              + bg2H
              + ")");
    }
    for (AutoBg2Rule rule : rules) {
      boolean[] bg1Set = toMetatileLookup(rule.bg1Any());
      boolean hasBelow = !rule.belowBg1Any().isEmpty();
      boolean[] belowSet = hasBelow ? toMetatileLookup(rule.belowBg1Any()) : null;
      boolean hasAbove = !rule.aboveBg1Any().isEmpty();
      boolean[] aboveSet = hasAbove ? toMetatileLookup(rule.aboveBg1Any()) : null;
      int[][] pat = rule.bg2Pattern();
      int patH = pat.length;
      boolean onlyZero = rule.onlyIfBg2Zero();
      for (int cy = ry; cy < ry + rh; cy++) {
        int bg1Row = cy * bg1W;
        int bg2Row = cy * bg2W;
        int[] prow = pat[Math.floorMod(cy - ay, patH)];
        int patW = prow.length;
        for (int cx = rx; cx < rx + rw; cx++) {
          if (onlyZero && (bg2[bg2Row + cx] & 0xFF) != 0) {
            continue;
          }
          int cur = bg1[bg1Row + cx] & 0xFF;
          if (!bg1Set[cur]) {
            continue;
          }
          if (hasBelow) {
            if (cy + 1 >= bg1H || !belowSet[bg1[(cy + 1) * bg1W + cx] & 0xFF]) {
              continue;
            }
          }
          if (hasAbove) {
            if (cy - 1 < 0 || !aboveSet[bg1[(cy - 1) * bg1W + cx] & 0xFF]) {
              continue;
            }
          }
          bg2[bg2Row + cx] = prow[Math.floorMod(cx - ax, patW)] & 0xFF;
        }
      }
    }
  }

  private static boolean[] toMetatileLookup(List<Integer> ids) {
    boolean[] set = new boolean[256];
    for (Integer id : ids) {
      set[id.intValue() & 0xFF] = true;
    }
    return set;
  }

  private static void tilePatternInPlace(
      String layerName,
      int[] grid,
      int w,
      int h,
      int dx,
      int dy,
      int cw,
      int ch,
      List<List<Integer>> pattern,
      int anchorX,
      int anchorY) {
    if (cw <= 0 || ch <= 0 || dx < 0 || dy < 0 || dx + cw > w || dy + ch > h) {
      throw new IllegalArgumentException(
          "tile_pattern rect (" + dx + "," + dy + "," + cw + "x" + ch + ") out of bounds for " + layerName);
    }
    int ph = pattern.size();
    for (int y = dy; y < dy + ch; y++) {
      List<Integer> prow = pattern.get(Math.floorMod(y - anchorY, ph));
      int pw = prow.size();
      for (int x = dx; x < dx + cw; x++) {
        grid[y * w + x] = prow.get(Math.floorMod(x - anchorX, pw)).intValue() & 0xFF;
      }
    }
  }

  private static void shiftObjectsInPlace(
      IndexedState<WarpObject, WarpDelta> warpState,
      IndexedState<CameraPanObject, CameraPanDelta> panState,
      IndexedState<EntitySpawnObject, EntityDelta> entityState,
      IndexedState<ChestObject, ChestDelta> chestState,
      Map<String, TileSwapObject> tileSwaps,
      Map<String, MarkerObject> markers,
      int minX,
      int maxX,
      int minY,
      int maxY,
      int dx,
      int dy,
      Integer stretchZonesAtX) {
    for (Map.Entry<Integer, WarpObject> e : new ArrayList<>(warpState.items.entrySet())) {
      WarpObject w = e.getValue();
      if (w.tileX() >= minX && w.tileX() <= maxX && w.tileY() >= minY && w.tileY() <= maxY) {
        e.setValue(
            new WarpObject(
                w.index(), w.tileX() + dx, w.tileY() + dy, w.width(), w.height(),
                w.destMapId(), w.destMapSymbol(), w.destX(), w.destY(), w.facing(), w.camBounds()));
      }
    }
    for (Map.Entry<Integer, CameraPanObject> e : new ArrayList<>(panState.items.entrySet())) {
      CameraPanObject c = e.getValue();
      if (c.tileX() >= minX && c.tileX() <= maxX && c.tileY() >= minY && c.tileY() <= maxY) {
        e.setValue(
            new CameraPanObject(
                c.index(), c.tileX() + dx, c.tileY() + dy, c.width(), c.height(),
                c.camBounds(), c.mode(), c.paramA(), c.paramB(), c.paramC(), c.paramD(), c.paramE()));
      }
    }
    for (Map.Entry<Integer, EntitySpawnObject> e : new ArrayList<>(entityState.items.entrySet())) {
      EntitySpawnObject o = e.getValue();
      if (o.tileX() >= minX && o.tileX() <= maxX && o.tileY() >= minY && o.tileY() <= maxY) {
        e.setValue(
            new EntitySpawnObject(
                o.index(), o.tileX() + dx, o.tileY() + dy, o.oamCfg(), o.scriptSnes24(),
                o.actorSymbol(), o.actorName(), o.entityType(), o.rewardFlag(), o.enemyParam()));
      }
    }
    for (Map.Entry<Integer, ChestObject> e : new ArrayList<>(chestState.items.entrySet())) {
      ChestObject c = e.getValue();
      if (c.tileX() >= minX && c.tileX() <= maxX && c.tileY() >= minY && c.tileY() <= maxY) {
        e.setValue(
            new ChestObject(
                c.index(), c.tileX() + dx, c.tileY() + dy,
                c.flagByte(), c.flagName(), c.itemId(), c.itemName()));
      }
    }
    for (Map.Entry<String, TileSwapObject> e : new ArrayList<>(tileSwaps.entrySet())) {
      TileSwapObject ts = e.getValue();
      if (ts.dstTileX() >= minX && ts.dstTileX() <= maxX && ts.dstTileY() >= minY && ts.dstTileY() <= maxY) {
        e.setValue(
            new TileSwapObject(
                ts.id(), ts.layer(), ts.srcTileX(), ts.srcTileY(),
                ts.dstTileX() + dx, ts.dstTileY() + dy, ts.width(), ts.height()));
      }
    }
    int dxPx = dx * 16;
    int dyPx = dy * 16;
    int minXPx = minX * 16;
    int maxXPx = (maxX + 1) * 16;
    int minYPx = minY * 16;
    int maxYPx = (maxY + 1) * 16;
    for (Map.Entry<String, MarkerObject> e : new ArrayList<>(markers.entrySet())) {
      MarkerObject m = e.getValue();
      if (m.y() < minYPx || m.y() >= maxYPx) {
        continue;
      }
      if (m.isZone()) {
        if (stretchZonesAtX != null) {
          int cutPx = stretchZonesAtX.intValue() * 16;
          if (m.x() < cutPx && m.x() + m.width() >= cutPx) {
            e.setValue(
                new MarkerObject(
                    m.id(), m.x(), m.y() + dyPx, Math.max(0, m.width() + dxPx), m.height(), m.kind(), m.anchor()));
            continue;
          }
        }
        if (m.x() >= minXPx && m.x() < maxXPx) {
          e.setValue(
              new MarkerObject(m.id(), m.x() + dxPx, m.y() + dyPx, m.width(), m.height(), m.kind(), m.anchor()));
        }
      } else if (m.x() >= minXPx && m.x() < maxXPx) {
        e.setValue(
            new MarkerObject(m.id(), m.x() + dxPx, m.y() + dyPx, m.width(), m.height(), m.kind(), m.anchor()));
      }
    }
  }

  private static void applyMarkers(
      int patchIndex,
      List<MarkerDelta> deltas,
      Map<String, MarkerObject> markers,
      Set<String> baseIds,
      Map<String, ObjWrite<MarkerDelta>> writes,
      List<PatchConflict> conflicts) {
    for (MarkerDelta d : deltas) {
      String id = d.id();
      if (id == null || id.isBlank()) {
        throw new IllegalArgumentException("Marker delta missing id in patch[" + patchIndex + "]");
      }
      ObjWrite<MarkerDelta> prev = writes.get(id);
      if (prev != null && prev.patchIndex != patchIndex && !prev.delta.equals(d)) {
        conflicts.add(
            new PatchConflict(
                "marker",
                "markers[" + id + "]",
                prev.patchIndex,
                patchIndex,
                String.valueOf(prev.delta),
                String.valueOf(d),
                "Conflict on marker '" + id + "'"));
      }
      switch (d.op()) {
        case "remove" -> {
          if (!markers.containsKey(id)) {
            throw new IllegalArgumentException("Cannot remove missing marker: " + id);
          }
          markers.remove(id);
        }
        case "add" -> {
          if (baseIds.contains(id) || markers.containsKey(id)) {
            throw new IllegalArgumentException("Duplicate marker id: " + id);
          }
          int x = requireInt(d.x(), "x", "marker", patchIndex);
          int y = requireInt(d.y(), "y", "marker", patchIndex);
          int w = d.width() != null ? d.width().intValue() : 0;
          int h = d.height() != null ? d.height().intValue() : 0;
          markers.put(id, new MarkerObject(id, x, y, w, h, d.kind(), d.anchor()));
        }
        case "replace" -> {
          MarkerObject old = markers.get(id);
          if (old == null) {
            throw new IllegalArgumentException("Cannot replace missing marker: " + id);
          }
          markers.put(
              id,
              new MarkerObject(
                  id,
                  d.x() != null ? d.x().intValue() : old.x(),
                  d.y() != null ? d.y().intValue() : old.y(),
                  d.width() != null ? d.width().intValue() : old.width(),
                  d.height() != null ? d.height().intValue() : old.height(),
                  d.kind() != null ? d.kind() : old.kind(),
                  d.anchor() != null ? d.anchor() : old.anchor()));
        }
        default -> throw new IllegalArgumentException("Unsupported marker op: " + d.op());
      }
      writes.put(id, new ObjWrite<>(patchIndex, d));
    }
  }

  private static void applyLayerEdits(
      String layerName,
      int patchIndex,
      List<RectFillPatch> rects,
      List<CellPatch> cells,
      int[] grid,
      int w,
      int h,
      Map<Long, CellWrite> writes,
      List<PatchConflict> conflicts) {
    if (rects.isEmpty() && cells.isEmpty()) {
      return;
    }
    if (grid == null) {
      throw new IllegalArgumentException(
          "Patch[" + patchIndex + "] targets " + layerName + ", but room has no " + layerName);
    }
    for (RectFillPatch r : rects) {
      if (r.x() + r.width() > w || r.y() + r.height() > h) {
        throw new IllegalArgumentException(
            "RectFillPatch out of bounds on "
                + layerName
                + " ("
                + w
                + "x"
                + h
                + "): "
                + r);
      }
      for (int dy = 0; dy < r.height(); dy++) {
        for (int dx = 0; dx < r.width(); dx++) {
          writeCell(
              layerName,
              patchIndex,
              r.x() + dx,
              r.y() + dy,
              r.metatile(),
              grid,
              w,
              writes,
              conflicts);
        }
      }
    }
    for (CellPatch c : cells) {
      if (c.x() >= w || c.y() >= h) {
        throw new IllegalArgumentException(
            "CellPatch out of bounds on " + layerName + " (" + w + "x" + h + "): " + c);
      }
      writeCell(layerName, patchIndex, c.x(), c.y(), c.metatile(), grid, w, writes, conflicts);
    }
  }

  private static void writeCell(
      String layerName,
      int patchIndex,
      int x,
      int y,
      int metatile,
      int[] grid,
      int w,
      Map<Long, CellWrite> writes,
      List<PatchConflict> conflicts) {
    long key = (((long) y) << 32) | (x & 0xFFFFFFFFL);
    CellWrite prev = writes.get(key);
    if (prev != null && prev.patchIndex != patchIndex && prev.metatile != metatile) {
      conflicts.add(
          new PatchConflict(
              "tile_cell",
              layerName + "(" + x + "," + y + ")",
              prev.patchIndex,
              patchIndex,
              TableBinary.hex8(prev.metatile),
              TableBinary.hex8(metatile),
              "Conflict on "
                  + layerName
                  + "("
                  + x
                  + ","
                  + y
                  + "): patch["
                  + prev.patchIndex
                  + "]="
                  + TableBinary.hex8(prev.metatile)
                  + " vs patch["
                  + patchIndex
                  + "]="
                  + TableBinary.hex8(metatile)));
    }
    grid[y * w + x] = metatile & 0xFF;
    writes.put(key, new CellWrite(patchIndex, metatile & 0xFF));
  }

  private static void applyWarps(
      int patchIndex,
      List<WarpDelta> deltas,
      IndexedState<WarpObject, WarpDelta> state,
      MapSymbolIndex sym,
      List<PatchConflict> conflicts) {
    for (WarpDelta d : deltas) {
      int idx = state.resolveTargetIndex(d.op(), d.index(), "warp", patchIndex);
      state.recordConflictIfAny("warp", idx, patchIndex, d, conflicts);
      switch (d.op()) {
        case "remove" -> {
          if (!state.items.containsKey(Integer.valueOf(idx))) {
            throw new IllegalArgumentException("Cannot remove missing warp index " + idx);
          }
          state.items.remove(Integer.valueOf(idx));
        }
        case "add" -> {
          state.checkAddAllowed(idx, "warp");
          String destMapStr = requireField(d.destMap(), "dest_map", "warp", patchIndex);
          int destMapId = PatchSymbols.resolveMapId(destMapStr, sym);
          String destMapSymbol = sym.mapName(destMapId);
          state.items.put(
              Integer.valueOf(idx),
              new WarpObject(
                  idx,
                  requireInt(d.tileX(), "tile_x", "warp", patchIndex),
                  requireInt(d.tileY(), "tile_y", "warp", patchIndex),
                  requireInt(d.width(), "width", "warp", patchIndex),
                  requireInt(d.height(), "height", "warp", patchIndex),
                  destMapId,
                  destMapSymbol,
                  requireInt(d.destX(), "dest_x", "warp", patchIndex),
                  requireInt(d.destY(), "dest_y", "warp", patchIndex),
                  requireInt(d.facing(), "facing", "warp", patchIndex),
                  requireInt(d.camBounds(), "cam_bounds", "warp", patchIndex)));
        }
        case "replace" -> {
          WarpObject cur = state.requireExisting(idx, "warp");
          int destMapId = cur.destMapId();
          String destMapSymbol = cur.destMapSymbol();
          if (d.destMap() != null) {
            destMapId = PatchSymbols.resolveMapId(d.destMap(), sym);
            destMapSymbol = sym.mapName(destMapId);
          }
          state.items.put(
              Integer.valueOf(idx),
              new WarpObject(
                  idx,
                  orElse(d.tileX(), cur.tileX()),
                  orElse(d.tileY(), cur.tileY()),
                  orElse(d.width(), cur.width()),
                  orElse(d.height(), cur.height()),
                  destMapId,
                  destMapSymbol,
                  orElse(d.destX(), cur.destX()),
                  orElse(d.destY(), cur.destY()),
                  orElse(d.facing(), cur.facing()),
                  orElse(d.camBounds(), cur.camBounds())));
        }
        default -> throw new IllegalArgumentException("Unsupported warp op: " + d.op());
      }
    }
  }

  private static void applyCameraPans(
      int patchIndex,
      List<CameraPanDelta> deltas,
      IndexedState<CameraPanObject, CameraPanDelta> state,
      List<PatchConflict> conflicts) {
    for (CameraPanDelta d : deltas) {
      int idx = state.resolveTargetIndex(d.op(), d.index(), "camera_pan", patchIndex);
      state.recordConflictIfAny("camera_pan", idx, patchIndex, d, conflicts);
      switch (d.op()) {
        case "remove" -> {
          if (!state.items.containsKey(Integer.valueOf(idx))) {
            throw new IllegalArgumentException("Cannot remove missing camera_pan index " + idx);
          }
          state.items.remove(Integer.valueOf(idx));
        }
        case "add" -> {
          state.checkAddAllowed(idx, "camera_pan");
          state.items.put(
              Integer.valueOf(idx),
              new CameraPanObject(
                  idx,
                  requireInt(d.tileX(), "tile_x", "camera_pan", patchIndex),
                  requireInt(d.tileY(), "tile_y", "camera_pan", patchIndex),
                  requireInt(d.width(), "width", "camera_pan", patchIndex),
                  requireInt(d.height(), "height", "camera_pan", patchIndex),
                  requireInt(d.camBounds(), "cam_bounds", "camera_pan", patchIndex),
                  requireInt(d.mode(), "mode", "camera_pan", patchIndex),
                  requireInt(d.paramA(), "param_a", "camera_pan", patchIndex),
                  requireInt(d.paramB(), "param_b", "camera_pan", patchIndex),
                  requireInt(d.paramC(), "param_c", "camera_pan", patchIndex),
                  requireInt(d.paramD(), "param_d", "camera_pan", patchIndex),
                  requireInt(d.paramE(), "param_e", "camera_pan", patchIndex)));
        }
        case "replace" -> {
          CameraPanObject cur = state.requireExisting(idx, "camera_pan");
          state.items.put(
              Integer.valueOf(idx),
              new CameraPanObject(
                  idx,
                  orElse(d.tileX(), cur.tileX()),
                  orElse(d.tileY(), cur.tileY()),
                  orElse(d.width(), cur.width()),
                  orElse(d.height(), cur.height()),
                  orElse(d.camBounds(), cur.camBounds()),
                  orElse(d.mode(), cur.mode()),
                  orElse(d.paramA(), cur.paramA()),
                  orElse(d.paramB(), cur.paramB()),
                  orElse(d.paramC(), cur.paramC()),
                  orElse(d.paramD(), cur.paramD()),
                  orElse(d.paramE(), cur.paramE())));
        }
        default -> throw new IllegalArgumentException("Unsupported camera_pan op: " + d.op());
      }
    }
  }

  private static void applyEntities(
      int patchIndex,
      List<EntityDelta> deltas,
      IndexedState<EntitySpawnObject, EntityDelta> state,
      MapSymbolIndex sym,
      List<PatchConflict> conflicts) {
    for (EntityDelta d : deltas) {
      int idx = state.resolveTargetIndex(d.op(), d.index(), "entity", patchIndex);
      state.recordConflictIfAny("entity", idx, patchIndex, d, conflicts);
      switch (d.op()) {
        case "remove" -> {
          if (!state.items.containsKey(Integer.valueOf(idx))) {
            throw new IllegalArgumentException("Cannot remove missing entity index " + idx);
          }
          state.items.remove(Integer.valueOf(idx));
        }
        case "add" -> {
          state.checkAddAllowed(idx, "entity");
          String actorTok = requireField(d.actor(), "actor", "entity", patchIndex);
          int snes24 = sym.resolveActorSnes24(actorTok);
          String actorSym = resolveActorSym(actorTok, snes24, sym);
          String actorName = sym.actorNameForSnes24(snes24);
          int eType = requireInt(d.entityType(), "entity_type", "entity", patchIndex);
          state.items.put(
              Integer.valueOf(idx),
              new EntitySpawnObject(
                  idx,
                  requireInt(d.tileX(), "tile_x", "entity", patchIndex),
                  requireInt(d.tileY(), "tile_y", "entity", patchIndex),
                  requireInt(d.oamCfg(), "oam_cfg", "entity", patchIndex),
                  snes24,
                  actorSym,
                  actorName,
                  eType,
                  orElse(d.rewardFlag(), 0),
                  orElse(d.enemyParam(), 0)));
        }
        case "replace" -> {
          EntitySpawnObject cur = state.requireExisting(idx, "entity");
          int snes24 = cur.scriptSnes24();
          String actorSym = cur.actorSymbol();
          String actorName = cur.actorName();
          if (d.actor() != null) {
            snes24 = sym.resolveActorSnes24(d.actor());
            actorSym = resolveActorSym(d.actor(), snes24, sym);
            actorName = sym.actorNameForSnes24(snes24);
          }
          state.items.put(
              Integer.valueOf(idx),
              new EntitySpawnObject(
                  idx,
                  orElse(d.tileX(), cur.tileX()),
                  orElse(d.tileY(), cur.tileY()),
                  orElse(d.oamCfg(), cur.oamCfg()),
                  snes24,
                  actorSym,
                  actorName,
                  orElse(d.entityType(), cur.entityType()),
                  orElse(d.rewardFlag(), cur.rewardFlag()),
                  orElse(d.enemyParam(), cur.enemyParam())));
        }
        default -> throw new IllegalArgumentException("Unsupported entity op: " + d.op());
      }
    }
  }

  private static String resolveActorSym(String token, int snes24, MapSymbolIndex sym) {
    String s = sym.actorSymbolForSnes24(snes24);
    if (s != null) {
      return s;
    }
    String t = token.trim();
    if (t.startsWith("sc.") || t.startsWith("raw.")) {
      return t;
    }
    return null;
  }

  private static void applyChests(
      int patchIndex,
      List<ChestDelta> deltas,
      IndexedState<ChestObject, ChestDelta> state,
      MapSymbolIndex sym,
      List<PatchConflict> conflicts) {
    for (ChestDelta d : deltas) {
      int idx = state.resolveTargetIndex(d.op(), d.index(), "chest", patchIndex);
      state.recordConflictIfAny("chest", idx, patchIndex, d, conflicts);
      switch (d.op()) {
        case "remove" -> {
          if (!state.items.containsKey(Integer.valueOf(idx))) {
            throw new IllegalArgumentException("Cannot remove missing chest index " + idx);
          }
          state.items.remove(Integer.valueOf(idx));
        }
        case "add" -> {
          state.checkAddAllowed(idx, "chest");
          String flagTok = requireField(d.flag(), "flag", "chest", patchIndex);
          String itemTok = requireField(d.item(), "item", "chest", patchIndex);
          int flagByte = sym.resolveFlagId(flagTok);
          int itemId = sym.resolveItemId(itemTok);
          state.items.put(
              Integer.valueOf(idx),
              new ChestObject(
                  idx,
                  requireInt(d.tileX(), "tile_x", "chest", patchIndex),
                  requireInt(d.tileY(), "tile_y", "chest", patchIndex),
                  flagByte,
                  sym.flagName(flagByte),
                  itemId,
                  sym.itemName(itemId)));
        }
        case "replace" -> {
          ChestObject cur = state.requireExisting(idx, "chest");
          int flagByte = cur.flagByte();
          String flagName = cur.flagName();
          if (d.flag() != null) {
            flagByte = sym.resolveFlagId(d.flag());
            flagName = sym.flagName(flagByte);
          }
          int itemId = cur.itemId();
          String itemName = cur.itemName();
          if (d.item() != null) {
            itemId = sym.resolveItemId(d.item());
            itemName = sym.itemName(itemId);
          }
          state.items.put(
              Integer.valueOf(idx),
              new ChestObject(
                  idx,
                  orElse(d.tileX(), cur.tileX()),
                  orElse(d.tileY(), cur.tileY()),
                  flagByte,
                  flagName,
                  itemId,
                  itemName));
        }
        default -> throw new IllegalArgumentException("Unsupported chest op: " + d.op());
      }
    }
  }

  private static void applyTileSwaps(
      int patchIndex,
      List<TileSwapDelta> deltas,
      Map<String, TileSwapObject> items,
      Set<String> baseIds,
      Map<String, ObjWrite<TileSwapDelta>> writes,
      List<PatchConflict> conflicts) {
    for (TileSwapDelta d : deltas) {
      String id = requireField(d.id(), "id", "tile_swap", patchIndex);
      ObjWrite<TileSwapDelta> prev = writes.get(id);
      if (prev != null && prev.patchIndex != patchIndex && !Objects.equals(prev.delta, d)) {
        conflicts.add(
            new PatchConflict(
                "tile_swap",
                id,
                prev.patchIndex,
                patchIndex,
                prev.delta.toString(),
                d.toString(),
                "Conflict on tile_swap id='"
                    + id
                    + "' between patch["
                    + prev.patchIndex
                    + "] and patch["
                    + patchIndex
                    + "]"));
      }
      writes.put(id, new ObjWrite<>(patchIndex, d));
      switch (d.op()) {
        case "remove" -> {
          if (!items.containsKey(id)) {
            throw new IllegalArgumentException("Cannot remove missing tile_swap id=" + id);
          }
          items.remove(id);
        }
        case "add" -> {
          if (items.containsKey(id) && baseIds.contains(id) && prev == null) {
            throw new IllegalArgumentException("TileSwap id already exists for add: " + id);
          }
          items.put(
              id,
              new TileSwapObject(
                  id,
                  requireInt(d.layer(), "layer", "tile_swap", patchIndex),
                  requireInt(d.srcTileX(), "src_tile_x", "tile_swap", patchIndex),
                  requireInt(d.srcTileY(), "src_tile_y", "tile_swap", patchIndex),
                  requireInt(d.dstTileX(), "dst_tile_x", "tile_swap", patchIndex),
                  requireInt(d.dstTileY(), "dst_tile_y", "tile_swap", patchIndex),
                  requireInt(d.width(), "width", "tile_swap", patchIndex),
                  requireInt(d.height(), "height", "tile_swap", patchIndex)));
        }
        case "replace" -> {
          TileSwapObject cur = items.get(id);
          if (cur == null) {
            throw new IllegalArgumentException("Cannot replace missing tile_swap id=" + id);
          }
          items.put(
              id,
              new TileSwapObject(
                  id,
                  orElse(d.layer(), cur.layer()),
                  orElse(d.srcTileX(), cur.srcTileX()),
                  orElse(d.srcTileY(), cur.srcTileY()),
                  orElse(d.dstTileX(), cur.dstTileX()),
                  orElse(d.dstTileY(), cur.dstTileY()),
                  orElse(d.width(), cur.width()),
                  orElse(d.height(), cur.height())));
        }
        default -> throw new IllegalArgumentException("Unsupported tile_swap op: " + d.op());
      }
    }
  }

  private static <T> T requireField(T val, String field, String kind, int patchIndex) {
    if (val == null) {
      throw new IllegalArgumentException(
          "Missing required field '" + field + "' for " + kind + " add in patch[" + patchIndex + "]");
    }
    return val;
  }

  private static int requireInt(Integer val, String field, String kind, int patchIndex) {
    return requireField(val, field, kind, patchIndex).intValue();
  }

  private static int orElse(Integer v, int fallback) {
    return v != null ? v.intValue() : fallback;
  }

  private record CellWrite(int patchIndex, int metatile) {}

  private record CollisionWrite(int patchIndex, String layer, int metatile, int collision) {}

  private record MetaWrite(int patchIndex, int value) {}

  private record ObjWrite<D>(int patchIndex, D delta) {}

  private static final class IndexedState<T, D> {
    final TreeMap<Integer, T> items = new TreeMap<>();
    final Set<Integer> baseKeys = new HashSet<>();
    final Map<Integer, ObjWrite<D>> writes = new HashMap<>();
    int nextAutoIndex = 0;

    IndexedState(List<T> baseList, IndexExtractor<T> extractor) {
      for (T obj : baseList) {
        int idx = extractor.indexOf(obj);
        items.put(Integer.valueOf(idx), obj);
        baseKeys.add(Integer.valueOf(idx));
        if (idx >= nextAutoIndex) {
          nextAutoIndex = idx + 1;
        }
      }
    }

    int resolveTargetIndex(String op, Integer explicitIndex, String kind, int patchIndex) {
      if (explicitIndex != null) {
        if (explicitIndex.intValue() < 0) {
          throw new IllegalArgumentException(
              "Negative " + kind + " index " + explicitIndex + " in patch[" + patchIndex + "]");
        }
        if (explicitIndex.intValue() >= nextAutoIndex) {
          nextAutoIndex = explicitIndex.intValue() + 1;
        }
        return explicitIndex.intValue();
      }
      if ("add".equals(op)) {
        while (items.containsKey(Integer.valueOf(nextAutoIndex))) {
          nextAutoIndex++;
        }
        return nextAutoIndex++;
      }
      throw new IllegalArgumentException(
          "Missing index for " + kind + " op '" + op + "' in patch[" + patchIndex + "]");
    }

    void recordConflictIfAny(
        String kind, int idx, int patchIndex, D delta, List<PatchConflict> conflicts) {
      Integer key = Integer.valueOf(idx);
      ObjWrite<D> prev = writes.get(key);
      if (prev != null && prev.patchIndex != patchIndex && !Objects.equals(prev.delta, delta)) {
        conflicts.add(
            new PatchConflict(
                kind,
                "index=" + idx,
                prev.patchIndex,
                patchIndex,
                prev.delta.toString(),
                delta.toString(),
                "Conflict on "
                    + kind
                    + " index="
                    + idx
                    + " between patch["
                    + prev.patchIndex
                    + "] and patch["
                    + patchIndex
                    + "]"));
      }
      writes.put(key, new ObjWrite<>(patchIndex, delta));
    }

    void checkAddAllowed(int idx, String kind) {
      Integer key = Integer.valueOf(idx);
      if (items.containsKey(key) && baseKeys.contains(key)) {
        throw new IllegalArgumentException(
            kind + " index " + idx + " already exists in baseline for add");
      }
    }

    T requireExisting(int idx, String kind) {
      T cur = items.get(Integer.valueOf(idx));
      if (cur == null) {
        throw new IllegalArgumentException("Missing " + kind + " index " + idx + " for replace");
      }
      return cur;
    }
  }

  @FunctionalInterface
  private interface IndexExtractor<T> {
    int indexOf(T obj);
  }
}
