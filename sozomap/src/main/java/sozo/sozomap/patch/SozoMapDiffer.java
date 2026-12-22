package sozo.sozomap.patch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import sozo.sozomap.ir.Metatile;
import sozo.sozomap.ir.MapPatchIr;
import sozo.sozomap.ir.MapPatchIr.CameraPanDelta;
import sozo.sozomap.ir.MapPatchIr.CellPatch;
import sozo.sozomap.ir.MapPatchIr.ChestDelta;
import sozo.sozomap.ir.MapPatchIr.EntityDelta;
import sozo.sozomap.ir.MapPatchIr.MapPatch;
import sozo.sozomap.ir.MapPatchIr.MetatileCollisionPatch;
import sozo.sozomap.ir.MapPatchIr.RectFillPatch;
import sozo.sozomap.ir.MapPatchIr.SceneMetaPatch;
import sozo.sozomap.ir.MapPatchIr.TileSwapDelta;
import sozo.sozomap.ir.MapPatchIr.WarpDelta;
import sozo.sozomap.ir.MapSceneIr;
import sozo.sozomap.ir.MapSceneIr.CameraPanObject;
import sozo.sozomap.ir.MapSceneIr.ChestObject;
import sozo.sozomap.ir.MapSceneIr.EntitySpawnObject;
import sozo.sozomap.ir.MapSceneIr.RoomMap;
import sozo.sozomap.ir.MapSceneIr.TileLayerData;
import sozo.sozomap.ir.MapSceneIr.TileSwapObject;
import sozo.sozomap.ir.MapSceneIr.TilesetAsset;
import sozo.sozomap.ir.MapSceneIr.WarpObject;

/**
 * Computes clean-room sparse {@link MapPatchIr.MapPatch} deltas between a baseline {@link
 * MapSceneIr.RoomMap} (and optional tilesets) and an edited version.
 *
 * <p>Guarantees R6 clean-room minimality: untouched vanilla tiles and unchanged objects are never
 * emitted, and contiguous changed regions of identical metatile ID are coalesced into compact
 * {@link RectFillPatch} entries.
 */
public final class SozoMapDiffer {

  private SozoMapDiffer() {}

  /** Computes a {@code "local"}-scoped patch between {@code base} and {@code edited} rooms. */
  public static MapPatch diff(RoomMap base, RoomMap edited) {
    return diff(base, edited, null, null, null, null, "local");
  }

  /** Computes a scoped patch between {@code base} and {@code edited} rooms without tileset diffs. */
  public static MapPatch diff(RoomMap base, RoomMap edited, String scope) {
    return diff(base, edited, null, null, null, null, scope);
  }

  /**
   * Computes a clean-room sparse {@link MapPatch} from {@code base} to {@code edited}, optionally
   * including BG1/BG2 metatile collision overrides.
   */
  public static MapPatch diff(
      RoomMap base,
      RoomMap edited,
      TilesetAsset baseBg1Ts,
      TilesetAsset editedBg1Ts,
      TilesetAsset baseBg2Ts,
      TilesetAsset editedBg2Ts,
      String scope) {
    Objects.requireNonNull(base, "base");
    Objects.requireNonNull(edited, "edited");
    if (base.mapId() != edited.mapId()) {
      throw new IllegalArgumentException(
          "Cannot diff different mapIds: base=" + base.mapId() + ", edited=" + edited.mapId());
    }

    List<CellPatch> bg1Cells = new ArrayList<>();
    List<RectFillPatch> bg1Rects = new ArrayList<>();
    diffLayer("BG1", base.bg1(), edited.bg1(), bg1Cells, bg1Rects);

    List<CellPatch> bg2Cells = new ArrayList<>();
    List<RectFillPatch> bg2Rects = new ArrayList<>();
    diffLayer("BG2", base.bg2(), edited.bg2(), bg2Cells, bg2Rects);

    List<MetatileCollisionPatch> mtCols = new ArrayList<>();
    diffMetatileCollisions("bg1", baseBg1Ts, editedBg1Ts, mtCols);
    diffMetatileCollisions("bg2", baseBg2Ts, editedBg2Ts, mtCols);

    List<WarpDelta> warps = diffWarps(base.warps(), edited.warps());
    List<CameraPanDelta> pans = diffCameraPans(base.cameraPans(), edited.cameraPans());
    List<EntityDelta> entities = diffEntities(base.entities(), edited.entities());
    List<ChestDelta> chests = diffChests(base.chests(), edited.chests());
    List<TileSwapDelta> tileSwaps = diffTileSwaps(base.tileSwaps(), edited.tileSwaps());

    SceneMetaPatch sceneMeta = diffSceneMeta(base.scene(), edited.scene());
    List<String> extUsed =
        addedStrings(base.scene().extensionsUsed(), edited.scene().extensionsUsed());
    List<String> extRequired =
        addedStrings(base.scene().extensionsRequired(), edited.scene().extensionsRequired());

    return new MapPatch(
        PatchSymbols.formatTargetMap(base),
        scope,
        bg1Cells,
        bg1Rects,
        bg2Cells,
        bg2Rects,
        mtCols,
        warps,
        pans,
        entities,
        chests,
        tileSwaps,
        sceneMeta,
        extUsed,
        extRequired);
  }

  private static void diffLayer(
      String label,
      TileLayerData baseLayer,
      TileLayerData editedLayer,
      List<CellPatch> outCells,
      List<RectFillPatch> outRects) {
    if (baseLayer == null && editedLayer == null) {
      return;
    }
    if (baseLayer != null && editedLayer == null) {
      throw new IllegalArgumentException("Cannot diff removed layer " + label);
    }
    int w = editedLayer.width();
    int h = editedLayer.height();
    if (baseLayer != null && (baseLayer.width() != w || baseLayer.height() != h)) {
      throw new IllegalArgumentException(
          label
              + " dimensions changed from "
              + baseLayer.width()
              + "x"
              + baseLayer.height()
              + " to "
              + w
              + "x"
              + h);
    }

    int total = w * h;
    boolean[] dirty = new boolean[total];
    int[] targetVal = new int[total];
    boolean anyDirty = false;

    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        int idx = y * w + x;
        int ev = editedLayer.cell(x, y);
        targetVal[idx] = ev;
        if (baseLayer == null || baseLayer.cell(x, y) != ev) {
          dirty[idx] = true;
          anyDirty = true;
        }
      }
    }
    if (!anyDirty) {
      return;
    }

    // Greedy maximal-area 2D coalescing over changed cells of identical metatile ID.
    // Never touches clean cells (R6 clean-room guarantee).
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        int start = y * w + x;
        if (!dirty[start]) {
          continue;
        }
        int mt = targetVal[start];
        int maxW = 0;
        while (x + maxW < w
            && dirty[y * w + (x + maxW)]
            && targetVal[y * w + (x + maxW)] == mt) {
          maxW++;
        }

        int bestW = 1;
        int bestH = 1;
        int bestArea = 1;
        int curW = maxW;
        for (int dy = 0; y + dy < h && curW > 0; dy++) {
          int rowBase = (y + dy) * w + x;
          int rowW = 0;
          while (rowW < curW && dirty[rowBase + rowW] && targetVal[rowBase + rowW] == mt) {
            rowW++;
          }
          curW = rowW;
          if (curW == 0) {
            break;
          }
          int curH = dy + 1;
          int area = curW * curH;
          if (area > bestArea) {
            bestArea = area;
            bestW = curW;
            bestH = curH;
          }
        }

        for (int dy = 0; dy < bestH; dy++) {
          int rowBase = (y + dy) * w + x;
          for (int dx = 0; dx < bestW; dx++) {
            dirty[rowBase + dx] = false;
          }
        }

        if (bestW == 1 && bestH == 1) {
          outCells.add(new CellPatch(x, y, mt));
        } else {
          outRects.add(new RectFillPatch(x, y, bestW, bestH, mt));
        }
      }
    }
  }

  private static void diffMetatileCollisions(
      String layerName,
      TilesetAsset baseTs,
      TilesetAsset editedTs,
      List<MetatileCollisionPatch> out) {
    if (baseTs == null || editedTs == null) {
      return;
    }
    List<Metatile> baseMts = baseTs.metatiles();
    List<Metatile> editedMts = editedTs.metatiles();
    int shared = Math.min(baseMts.size(), editedMts.size());
    for (int i = 0; i < shared; i++) {
      int bc = baseMts.get(i).collision();
      int ec = editedMts.get(i).collision();
      if (bc != ec) {
        out.add(new MetatileCollisionPatch(layerName, i, ec));
      }
    }
  }

  private static List<WarpDelta> diffWarps(List<WarpObject> baseList, List<WarpObject> editedList) {
    IndexedDiff<WarpObject> d = indexObjects(baseList, editedList, WarpObject::index);
    List<WarpDelta> out = new ArrayList<>();
    for (Integer idx : d.removed) {
      out.add(new WarpDelta("remove", idx, null, null, null, null, null, null, null, null, null));
    }
    for (Map.Entry<Integer, WarpObject> e : d.keptOrReplaced.entrySet()) {
      int idx = e.getKey().intValue();
      WarpObject b = d.baseByIndex.get(e.getKey());
      WarpObject ed = e.getValue();
      if (b.equals(ed)) {
        continue;
      }
      Integer tileX = b.tileX() != ed.tileX() ? Integer.valueOf(ed.tileX()) : null;
      Integer tileY = b.tileY() != ed.tileY() ? Integer.valueOf(ed.tileY()) : null;
      Integer width = b.width() != ed.width() ? Integer.valueOf(ed.width()) : null;
      Integer height = b.height() != ed.height() ? Integer.valueOf(ed.height()) : null;
      boolean destChanged =
          b.destMapId() != ed.destMapId()
              || !Objects.equals(b.destMapSymbol(), ed.destMapSymbol());
      String destMap = destChanged ? PatchSymbols.formatWarpDestMap(ed) : null;
      Integer destX = b.destX() != ed.destX() ? Integer.valueOf(ed.destX()) : null;
      Integer destY = b.destY() != ed.destY() ? Integer.valueOf(ed.destY()) : null;
      Integer facing = b.facing() != ed.facing() ? Integer.valueOf(ed.facing()) : null;
      Integer camBounds = b.camBounds() != ed.camBounds() ? Integer.valueOf(ed.camBounds()) : null;
      out.add(
          new WarpDelta(
              "replace",
              Integer.valueOf(idx),
              tileX,
              tileY,
              width,
              height,
              destMap,
              destX,
              destY,
              facing,
              camBounds));
    }
    for (Map.Entry<Integer, WarpObject> e : d.added) {
      WarpObject ed = e.getValue();
      out.add(
          new WarpDelta(
              "add",
              e.getKey(),
              Integer.valueOf(ed.tileX()),
              Integer.valueOf(ed.tileY()),
              Integer.valueOf(ed.width()),
              Integer.valueOf(ed.height()),
              PatchSymbols.formatWarpDestMap(ed),
              Integer.valueOf(ed.destX()),
              Integer.valueOf(ed.destY()),
              Integer.valueOf(ed.facing()),
              Integer.valueOf(ed.camBounds())));
    }
    return out;
  }

  private static List<CameraPanDelta> diffCameraPans(
      List<CameraPanObject> baseList, List<CameraPanObject> editedList) {
    IndexedDiff<CameraPanObject> d = indexObjects(baseList, editedList, CameraPanObject::index);
    List<CameraPanDelta> out = new ArrayList<>();
    for (Integer idx : d.removed) {
      out.add(
          new CameraPanDelta(
              "remove", idx, null, null, null, null, null, null, null, null, null, null, null));
    }
    for (Map.Entry<Integer, CameraPanObject> e : d.keptOrReplaced.entrySet()) {
      CameraPanObject b = d.baseByIndex.get(e.getKey());
      CameraPanObject ed = e.getValue();
      if (b.equals(ed)) {
        continue;
      }
      out.add(
          new CameraPanDelta(
              "replace",
              e.getKey(),
              b.tileX() != ed.tileX() ? Integer.valueOf(ed.tileX()) : null,
              b.tileY() != ed.tileY() ? Integer.valueOf(ed.tileY()) : null,
              b.width() != ed.width() ? Integer.valueOf(ed.width()) : null,
              b.height() != ed.height() ? Integer.valueOf(ed.height()) : null,
              b.camBounds() != ed.camBounds() ? Integer.valueOf(ed.camBounds()) : null,
              b.mode() != ed.mode() ? Integer.valueOf(ed.mode()) : null,
              b.paramA() != ed.paramA() ? Integer.valueOf(ed.paramA()) : null,
              b.paramB() != ed.paramB() ? Integer.valueOf(ed.paramB()) : null,
              b.paramC() != ed.paramC() ? Integer.valueOf(ed.paramC()) : null,
              b.paramD() != ed.paramD() ? Integer.valueOf(ed.paramD()) : null,
              b.paramE() != ed.paramE() ? Integer.valueOf(ed.paramE()) : null));
    }
    for (Map.Entry<Integer, CameraPanObject> e : d.added) {
      CameraPanObject ed = e.getValue();
      out.add(
          new CameraPanDelta(
              "add",
              e.getKey(),
              Integer.valueOf(ed.tileX()),
              Integer.valueOf(ed.tileY()),
              Integer.valueOf(ed.width()),
              Integer.valueOf(ed.height()),
              Integer.valueOf(ed.camBounds()),
              Integer.valueOf(ed.mode()),
              Integer.valueOf(ed.paramA()),
              Integer.valueOf(ed.paramB()),
              Integer.valueOf(ed.paramC()),
              Integer.valueOf(ed.paramD()),
              Integer.valueOf(ed.paramE())));
    }
    return out;
  }

  private static List<EntityDelta> diffEntities(
      List<EntitySpawnObject> baseList, List<EntitySpawnObject> editedList) {
    IndexedDiff<EntitySpawnObject> d = indexObjects(baseList, editedList, EntitySpawnObject::index);
    List<EntityDelta> out = new ArrayList<>();
    for (Integer idx : d.removed) {
      out.add(new EntityDelta("remove", idx, null, null, null, null, null, null, null));
    }
    for (Map.Entry<Integer, EntitySpawnObject> e : d.keptOrReplaced.entrySet()) {
      EntitySpawnObject b = d.baseByIndex.get(e.getKey());
      EntitySpawnObject ed = e.getValue();
      if (b.equals(ed)) {
        continue;
      }
      boolean actorChanged =
          b.scriptSnes24() != ed.scriptSnes24()
              || !Objects.equals(b.actorSymbol(), ed.actorSymbol())
              || !Objects.equals(b.actorName(), ed.actorName());
      out.add(
          new EntityDelta(
              "replace",
              e.getKey(),
              b.tileX() != ed.tileX() ? Integer.valueOf(ed.tileX()) : null,
              b.tileY() != ed.tileY() ? Integer.valueOf(ed.tileY()) : null,
              b.oamCfg() != ed.oamCfg() ? Integer.valueOf(ed.oamCfg()) : null,
              actorChanged ? PatchSymbols.formatActor(ed) : null,
              b.entityType() != ed.entityType() ? Integer.valueOf(ed.entityType()) : null,
              b.rewardFlag() != ed.rewardFlag() ? Integer.valueOf(ed.rewardFlag()) : null,
              b.enemyParam() != ed.enemyParam() ? Integer.valueOf(ed.enemyParam()) : null));
    }
    for (Map.Entry<Integer, EntitySpawnObject> e : d.added) {
      EntitySpawnObject ed = e.getValue();
      out.add(
          new EntityDelta(
              "add",
              e.getKey(),
              Integer.valueOf(ed.tileX()),
              Integer.valueOf(ed.tileY()),
              Integer.valueOf(ed.oamCfg()),
              PatchSymbols.formatActor(ed),
              Integer.valueOf(ed.entityType()),
              ed.entityType() != 0 || ed.rewardFlag() != 0
                  ? Integer.valueOf(ed.rewardFlag())
                  : null,
              ed.entityType() != 0 || ed.enemyParam() != 0
                  ? Integer.valueOf(ed.enemyParam())
                  : null));
    }
    return out;
  }

  private static List<ChestDelta> diffChests(
      List<ChestObject> baseList, List<ChestObject> editedList) {
    IndexedDiff<ChestObject> d = indexObjects(baseList, editedList, ChestObject::index);
    List<ChestDelta> out = new ArrayList<>();
    for (Integer idx : d.removed) {
      out.add(new ChestDelta("remove", idx, null, null, null, null));
    }
    for (Map.Entry<Integer, ChestObject> e : d.keptOrReplaced.entrySet()) {
      ChestObject b = d.baseByIndex.get(e.getKey());
      ChestObject ed = e.getValue();
      if (b.equals(ed)) {
        continue;
      }
      boolean flagChanged =
          b.flagByte() != ed.flagByte() || !Objects.equals(b.flagName(), ed.flagName());
      boolean itemChanged =
          b.itemId() != ed.itemId() || !Objects.equals(b.itemName(), ed.itemName());
      out.add(
          new ChestDelta(
              "replace",
              e.getKey(),
              b.tileX() != ed.tileX() ? Integer.valueOf(ed.tileX()) : null,
              b.tileY() != ed.tileY() ? Integer.valueOf(ed.tileY()) : null,
              flagChanged ? PatchSymbols.formatFlag(ed) : null,
              itemChanged ? PatchSymbols.formatItem(ed) : null));
    }
    for (Map.Entry<Integer, ChestObject> e : d.added) {
      ChestObject ed = e.getValue();
      out.add(
          new ChestDelta(
              "add",
              e.getKey(),
              Integer.valueOf(ed.tileX()),
              Integer.valueOf(ed.tileY()),
              PatchSymbols.formatFlag(ed),
              PatchSymbols.formatItem(ed)));
    }
    return out;
  }

  private static List<TileSwapDelta> diffTileSwaps(
      List<TileSwapObject> baseList, List<TileSwapObject> editedList) {
    Map<String, TileSwapObject> baseById = new LinkedHashMap<>();
    for (TileSwapObject ts : baseList) {
      baseById.put(ts.id(), ts);
    }
    Map<String, TileSwapObject> editedById = new LinkedHashMap<>();
    for (TileSwapObject ts : editedList) {
      editedById.put(ts.id(), ts);
    }

    List<TileSwapDelta> out = new ArrayList<>();
    for (String id : baseById.keySet()) {
      if (!editedById.containsKey(id)) {
        out.add(new TileSwapDelta("remove", id, null, null, null, null, null, null, null));
      }
    }
    for (Map.Entry<String, TileSwapObject> e : editedById.entrySet()) {
      String id = e.getKey();
      TileSwapObject ed = e.getValue();
      TileSwapObject b = baseById.get(id);
      if (b == null) {
        out.add(
            new TileSwapDelta(
                "add",
                id,
                Integer.valueOf(ed.layer()),
                Integer.valueOf(ed.srcTileX()),
                Integer.valueOf(ed.srcTileY()),
                Integer.valueOf(ed.dstTileX()),
                Integer.valueOf(ed.dstTileY()),
                Integer.valueOf(ed.width()),
                Integer.valueOf(ed.height())));
      } else if (!b.equals(ed)) {
        out.add(
            new TileSwapDelta(
                "replace",
                id,
                b.layer() != ed.layer() ? Integer.valueOf(ed.layer()) : null,
                b.srcTileX() != ed.srcTileX() ? Integer.valueOf(ed.srcTileX()) : null,
                b.srcTileY() != ed.srcTileY() ? Integer.valueOf(ed.srcTileY()) : null,
                b.dstTileX() != ed.dstTileX() ? Integer.valueOf(ed.dstTileX()) : null,
                b.dstTileY() != ed.dstTileY() ? Integer.valueOf(ed.dstTileY()) : null,
                b.width() != ed.width() ? Integer.valueOf(ed.width()) : null,
                b.height() != ed.height() ? Integer.valueOf(ed.height()) : null));
      }
    }
    return out;
  }

  private static SceneMetaPatch diffSceneMeta(
      MapSceneIr.SceneMetadata base, MapSceneIr.SceneMetadata edited) {
    Integer ppu =
        base.ppuPreset() != edited.ppuPreset() ? Integer.valueOf(edited.ppuPreset()) : null;
    Integer reward =
        base.clearReward() != edited.clearReward() ? Integer.valueOf(edited.clearReward()) : null;
    if (ppu == null && reward == null) {
      return null;
    }
    return new SceneMetaPatch(ppu, reward);
  }

  private static List<String> addedStrings(List<String> base, List<String> edited) {
    if (edited.isEmpty()) {
      return List.of();
    }
    Set<String> baseSet = new LinkedHashSet<>(base);
    List<String> out = new ArrayList<>();
    for (String s : edited) {
      if (!baseSet.contains(s) && !out.contains(s)) {
        out.add(s);
      }
    }
    return out;
  }

  @FunctionalInterface
  private interface IndexExtractor<T> {
    int indexOf(T obj);
  }

  private static final class IndexedDiff<T> {
    final Map<Integer, T> baseByIndex = new TreeMap<>();
    final List<Integer> removed = new ArrayList<>();
    final Map<Integer, T> keptOrReplaced = new TreeMap<>();
    final List<Map.Entry<Integer, T>> added = new ArrayList<>();
  }

  private static <T> IndexedDiff<T> indexObjects(
      List<T> baseList, List<T> editedList, IndexExtractor<T> extractor) {
    IndexedDiff<T> res = new IndexedDiff<>();
    int maxIdx = -1;
    for (T obj : baseList) {
      int idx = extractor.indexOf(obj);
      res.baseByIndex.put(Integer.valueOf(idx), obj);
      if (idx > maxIdx) {
        maxIdx = idx;
      }
    }
    Map<Integer, T> editedMap = new TreeMap<>();
    List<T> unkeyedOrDup = new ArrayList<>();
    for (T obj : editedList) {
      int idx = extractor.indexOf(obj);
      if (idx >= 0 && !editedMap.containsKey(Integer.valueOf(idx))) {
        editedMap.put(Integer.valueOf(idx), obj);
        if (idx > maxIdx) {
          maxIdx = idx;
        }
      } else {
        unkeyedOrDup.add(obj);
      }
    }

    for (Integer idx : res.baseByIndex.keySet()) {
      if (!editedMap.containsKey(idx)) {
        res.removed.add(idx);
      }
    }
    for (Map.Entry<Integer, T> e : editedMap.entrySet()) {
      if (res.baseByIndex.containsKey(e.getKey())) {
        res.keptOrReplaced.put(e.getKey(), e.getValue());
      } else {
        res.added.add(e);
      }
    }
    int nextIdx = maxIdx + 1;
    for (T extra : unkeyedOrDup) {
      res.added.add(Map.entry(Integer.valueOf(nextIdx++), extra));
    }
    return res;
  }
}
