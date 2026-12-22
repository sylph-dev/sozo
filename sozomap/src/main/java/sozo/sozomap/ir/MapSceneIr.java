package sozo.sozomap.ir;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.json.JsonObject;

/**
 * Canonical high-level Map Authoring IR shared across {@code lift}, {@code patch}, {@code pack},
 * and {@code cli}. Designed to round-trip 100% losslessly with Kintsugi IR while mapping cleanly
 * onto Tiled {@code .tmj}/{@code .tsj} and future Sozo Studio views.
 */
public final class MapSceneIr {
  public static final String SCENE_FORMAT_V1 = "sozo-map-scene/1";
  public static final String METATILE_META_FORMAT_V1 = "sozo-tileset-meta/1";
  public static final int METATILE_PX = 16;
  public static final int SCREEN_METATILES = 16;

  private MapSceneIr() {}

  /** One lifted or authored room combining layout layers, object layers, and SNES scene header. */
  public record RoomMap(
      int mapId,
      String symbol,
      String slug,
      int widthTiles,
      int heightTiles,
      TileLayerData bg1,
      TileLayerData bg2,
      List<WarpObject> warps,
      List<CameraPanObject> cameraPans,
      List<EntitySpawnObject> entities,
      List<ChestObject> chests,
      List<TileSwapObject> tileSwaps,
      List<MarkerObject> markers,
      SceneMetadata scene) {
    public RoomMap {
      if (mapId < 0 || mapId > 0xFF) {
        throw new IllegalArgumentException("mapId out of range: " + mapId);
      }
      Objects.requireNonNull(symbol, "symbol");
      Objects.requireNonNull(slug, "slug");
      if (widthTiles < 0 || heightTiles < 0) {
        throw new IllegalArgumentException("Invalid room dimensions: " + widthTiles + "x" + heightTiles);
      }
      warps = copyList(warps);
      cameraPans = copyList(cameraPans);
      entities = copyList(entities);
      chests = copyList(chests);
      tileSwaps = copyList(tileSwaps);
      markers = copyList(markers);
      Objects.requireNonNull(scene, "scene");
    }

    /** Backward-compatible constructor without markers. */
    public RoomMap(
        int mapId,
        String symbol,
        String slug,
        int widthTiles,
        int heightTiles,
        TileLayerData bg1,
        TileLayerData bg2,
        List<WarpObject> warps,
        List<CameraPanObject> cameraPans,
        List<EntitySpawnObject> entities,
        List<ChestObject> chests,
        List<TileSwapObject> tileSwaps,
        SceneMetadata scene) {
      this(
          mapId,
          symbol,
          slug,
          widthTiles,
          heightTiles,
          bg1,
          bg2,
          warps,
          cameraPans,
          entities,
          chests,
          tileSwaps,
          List.of(),
          scene);
    }

    public int effectivePlayableWidthTiles() {
      return scene.playableWidthTiles() != null ? scene.playableWidthTiles().intValue() : widthTiles;
    }

    public int effectivePlayableHeightTiles() {
      return scene.playableHeightTiles() != null ? scene.playableHeightTiles().intValue() : heightTiles;
    }
  }

  /** Row-major 16x16 metatile grid for BG1 or BG2 ({@code cells[y * width + x] in 0..255}). */
  public record TileLayerData(
      String name,
      String layoutAtomId,
      String tilesetId,
      int width,
      int height,
      int[] cells) {
    public TileLayerData {
      Objects.requireNonNull(name, "name");
      if (width <= 0 || height <= 0) {
        throw new IllegalArgumentException("Layer dimensions must be positive: " + width + "x" + height);
      }
      Objects.requireNonNull(cells, "cells");
      if (cells.length != width * height) {
        throw new IllegalArgumentException(
            "cells length " + cells.length + " != " + width + " * " + height);
      }
      cells = cells.clone();
    }

    public int cell(int x, int y) {
      return cells[y * width + x] & 0xFF;
    }

    public int[] copyCells() {
      return cells.clone();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof TileLayerData other)) return false;
      return width == other.width
          && height == other.height
          && Objects.equals(name, other.name)
          && Objects.equals(layoutAtomId, other.layoutAtomId)
          && Objects.equals(tilesetId, other.tilesetId)
          && Arrays.equals(cells, other.cells);
    }

    @Override
    public int hashCode() {
      int h = Objects.hash(name, layoutAtomId, tilesetId, width, height);
      return 31 * h + Arrays.hashCode(cells);
    }
  }

  /** One warp trigger rectangle (from {@code tables/warps_and_pans.json}). */
  public record WarpObject(
      int index,
      int tileX,
      int tileY,
      int width,
      int height,
      int destMapId,
      String destMapSymbol,
      int destX,
      int destY,
      int facing,
      int camBounds) {}

  /** One camera pan trigger rectangle (from {@code tables/warps_and_pans.json}). */
  public record CameraPanObject(
      int index,
      int tileX,
      int tileY,
      int width,
      int height,
      int camBounds,
      int mode,
      int paramA,
      int paramB,
      int paramC,
      int paramD,
      int paramE) {}

  /** One actor spawn point (from {@code tables/entity_spawns.json}) with symbolic actor name. */
  public record EntitySpawnObject(
      int index,
      int tileX,
      int tileY,
      int oamCfg,
      int scriptSnes24,
      String actorSymbol,
      String actorName,
      int entityType,
      int rewardFlag,
      int enemyParam) {
    public boolean isEnemy() {
      return entityType != 0;
    }
  }

  /** One treasure chest (from {@code tables/chests.json}). */
  public record ChestObject(
      int index,
      int tileX,
      int tileY,
      int flagByte,
      String flagName,
      int itemId,
      String itemName) {}

  /** One dynamic tile-swap record (from {@code tables/tile_swaps.json}). */
  public record TileSwapObject(
      String id,
      int layer,
      int srcTileX,
      int srcTileY,
      int dstTileX,
      int dstTileY,
      int width,
      int height) {}

  /**
   * Named spatial marker ({@code "point"} or {@code "zone"}) authored in Map IR / Tiled / Studio
   * and exported to Lua scripts as compile-time {@code MAP.<id>.*} / {@code <MAP>.<id>.*}
   * constants (zero SNES runtime overhead). Coordinates are in pixels.
   *
   * <p>Point markers support an optional {@code anchor}: {@code "center"} (default) or {@code
   * "feet"} (bottom-center of the occupied 16x16 tile).
   */
  public record MarkerObject(
      String id, int x, int y, int width, int height, String kind, String anchor) {
    public MarkerObject {
      Objects.requireNonNull(id, "id");
      if (id.isBlank()) {
        throw new IllegalArgumentException("Marker id must be non-blank");
      }
      if (width < 0 || height < 0) {
        throw new IllegalArgumentException("Marker dimensions must be >= 0: " + width + "x" + height);
      }
      kind =
          (kind == null || kind.isBlank())
              ? (width > 0 || height > 0 ? "zone" : "point")
              : kind.trim().toLowerCase(java.util.Locale.ROOT);
      anchor =
          (anchor == null || anchor.isBlank())
              ? "center"
              : anchor.trim().toLowerCase(java.util.Locale.ROOT);
      if (!"center".equals(anchor) && !"feet".equals(anchor)) {
        throw new IllegalArgumentException("Marker anchor must be center|feet, got: " + anchor);
      }
    }

    /** Backward-compatible 6-arg constructor defaulting {@code anchor} to {@code "center"}. */
    public MarkerObject(String id, int x, int y, int width, int height, String kind) {
      this(id, x, y, width, height, kind, "center");
    }

    public boolean isZone() {
      return "zone".equals(kind) || width > 0 || height > 0;
    }

    public boolean isFeetAnchored() {
      return "feet".equals(anchor);
    }
  }

  /**
   * Companion {@code scene.sozo.json} header preserving lossless SNES map script commands, table
   * list IDs, shared-asset provenance, optional playable pixel bounds, and extension declarations.
   */
  public record SceneMetadata(
      int mapId,
      int reserved,
      String symbol,
      int ppuPreset,
      int clearReward,
      String warpListId,
      int warpTerminator,
      int panTerminator,
      String spawnListId,
      String bannerRef,
      String chestListId,
      int chestTerminator,
      String sharedAssetPolicy,
      List<JsonObject> rawCommands,
      List<String> extensionsUsed,
      List<String> extensionsRequired,
      Integer playableWidthTiles,
      Integer playableHeightTiles) {
    public SceneMetadata {
      Objects.requireNonNull(symbol, "symbol");
      sharedAssetPolicy =
          sharedAssetPolicy == null || sharedAssetPolicy.isEmpty()
              ? "copy_on_write"
              : sharedAssetPolicy;
      rawCommands = copyList(rawCommands);
      extensionsUsed = copyList(extensionsUsed);
      extensionsRequired = copyList(extensionsRequired);
    }

    /** Backward-compatible 16-arg constructor without playable bounds. */
    public SceneMetadata(
        int mapId,
        int reserved,
        String symbol,
        int ppuPreset,
        int clearReward,
        String warpListId,
        int warpTerminator,
        int panTerminator,
        String spawnListId,
        String bannerRef,
        String chestListId,
        int chestTerminator,
        String sharedAssetPolicy,
        List<JsonObject> rawCommands,
        List<String> extensionsUsed,
        List<String> extensionsRequired) {
      this(
          mapId,
          reserved,
          symbol,
          ppuPreset,
          clearReward,
          warpListId,
          warpTerminator,
          panTerminator,
          spawnListId,
          bannerRef,
          chestListId,
          chestTerminator,
          sharedAssetPolicy,
          rawCommands,
          extensionsUsed,
          extensionsRequired,
          null,
          null);
    }
  }

  /** External metatile tileset ({@code tilesets/<id>.tsj} + {@code .meta.sozo.json} + {@code .png}). */
  public record TilesetAsset(
      String id,
      String metatileAtomId,
      String paletteAtomId,
      List<String> gfxAtomIds,
      List<Metatile> metatiles) {
    public TilesetAsset {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(metatileAtomId, "metatileAtomId");
      gfxAtomIds = copyList(gfxAtomIds);
      metatiles = copyList(metatiles);
    }
  }

  private static <T> List<T> copyList(List<T> in) {
    return in == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(in));
  }
}
