package sozo.sozomap.lift;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import sozo.sozomap.ir.Metatile;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;
import sozo.sozomap.ir.CollisionType;
import sozo.sozomap.ir.MapSceneIr;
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

/**
 * Emits canonical Tiled 1.10+ JSON ({@code .tmj}, {@code .tsj}, {@code .tiled-project}, {@code
 * .world}) plus the lossless Sozo companions ({@code scene.sozo.json}, {@code .meta.sozo.json}).
 *
 * <p>All output is integer-only canonical JSON (sorted keys, LF) via {@link JsonCanonical}, so
 * re-lifting an unchanged project is byte-identical. Field names are the contract consumed by
 * {@code sozo.sozomap.pack.TiledParser}.
 */
public final class TiledEmitter {
  public static final String TILED_VERSION = "1.10.2";
  public static final String TILED_FORMAT_VERSION = "1.10";
  public static final String TRANSPARENT_COLOR = "#ff00ff";
  public static final String COLLISION_TILESET_ID = "collision";

  public static final String LAYER_BG1 = "BG1";
  public static final String LAYER_BG2 = "BG2";
  public static final String LAYER_COLLISION = "Collision";
  public static final String LAYER_WARPS = "Warps";
  public static final String LAYER_CAMERA_PANS = "CameraPans";
  public static final String LAYER_ENTITIES = "Entities";
  public static final String LAYER_CHESTS = "Chests";
  public static final String LAYER_TILE_SWAPS = "TileSwaps";

  public static final String CLASS_WARP = "Warp";
  public static final String CLASS_CAMERA_PAN = "CameraPan";
  public static final String CLASS_ENTITY = "Entity";
  public static final String CLASS_CHEST = "Chest";
  public static final String CLASS_TILE_SWAP = "TileSwap";

  private static final int PX = MapSceneIr.METATILE_PX;

  private TiledEmitter() {}

  // ---------------------------------------------------------------- tilesets

  /** {@code tilesets/<id>.tsj}: 256 tiles, 16x16, 16 columns, per-tile collision properties. */
  public static JsonObject tilesetTsj(TilesetAsset ts) {
    JsonArray.Builder tiles = JsonArray.builder();
    List<Metatile> mts = ts.metatiles();
    for (int i = 0; i < 256; i++) {
      int coll = i < mts.size() ? mts.get(i).collision() : 0;
      tiles.add(
          JsonObject.builder()
              .put("id", i)
              .put(
                  "properties",
                  JsonArray.of(
                      intProp("collision", coll),
                      stringProp("collision_name", CollisionType.fromCode(coll).id())))
              .build());
    }
    return JsonObject.builder()
        .put("columns", 16)
        .put("image", ts.id() + ".png")
        .put("imageheight", MetatileAtlasRenderer.ATLAS_PX)
        .put("imagewidth", MetatileAtlasRenderer.ATLAS_PX)
        .put("margin", 0)
        .put("name", ts.id())
        .put(
            "properties",
            JsonArray.of(
                fileProp("sozo_meta", ts.id() + ".meta.sozo.json"),
                stringProp("metatile_atom", ts.metatileAtomId())))
        .put("spacing", 0)
        .put("tilecount", 256)
        .put("tiledversion", TILED_VERSION)
        .put("tileheight", PX)
        .put("tiles", tiles.build())
        .put("tilewidth", PX)
        .put("transparentcolor", TRANSPARENT_COLOR)
        .put("type", "tileset")
        .put("version", TILED_FORMAT_VERSION)
        .build();
  }

  /** {@code tilesets/<id>.meta.sozo.json}: lossless 256-metatile words + provenance atoms. */
  public static JsonObject tilesetMeta(TilesetAsset ts, JsonObject renderInfoOrNull) {
    JsonArray.Builder mts = JsonArray.builder();
    for (Metatile m : ts.metatiles()) {
      mts.add(
          JsonObject.builder()
              .singleLine()
              .put("bl", hex16(m.bl()))
              .put("br", hex16(m.br()))
              .put("collision", m.collision())
              .put("tl", hex16(m.tl()))
              .put("tr", hex16(m.tr()))
              .build());
    }
    JsonObject.Builder b =
        JsonObject.builder()
            .put("format", MapSceneIr.METATILE_META_FORMAT_V1)
            .put("gfx_atoms", JsonArray.ofStrings(ts.gfxAtomIds()).withSingleLine(true))
            .put("id", ts.id())
            .put("metatile_atom", ts.metatileAtomId())
            .put("metatiles", mts.build())
            .put("palette_atom", nullableString(ts.paletteAtomId()));
    if (renderInfoOrNull != null) {
      b.put("render", renderInfoOrNull);
    }
    return b.build();
  }

  /** Shared {@code tilesets/collision.tsj} legend (16 tiles; tile id == collision code). */
  public static JsonObject collisionTsj() {
    JsonArray.Builder tiles = JsonArray.builder();
    for (int i = 0; i < 16; i++) {
      tiles.add(
          JsonObject.builder()
              .put("id", i)
              .put(
                  "properties",
                  JsonArray.of(
                      intProp("collision", i),
                      stringProp("collision_name", CollisionType.fromCode(i).id())))
              .build());
    }
    return JsonObject.builder()
        .put("columns", 16)
        .put("image", COLLISION_TILESET_ID + ".png")
        .put("imageheight", PX)
        .put("imagewidth", 16 * PX)
        .put("margin", 0)
        .put("name", COLLISION_TILESET_ID)
        .put("spacing", 0)
        .put("tilecount", 16)
        .put("tiledversion", TILED_VERSION)
        .put("tileheight", PX)
        .put("tiles", tiles.build())
        .put("tilewidth", PX)
        .put("transparentcolor", TRANSPARENT_COLOR)
        .put("type", "tileset")
        .put("version", TILED_FORMAT_VERSION)
        .build();
  }

  /** Writes {@code .tsj}, {@code .meta.sozo.json} and {@code .png} for one tileset. */
  public static void writeTileset(
      Path outMapsDir, TilesetAsset ts, byte[] atlasPng, JsonObject renderInfoOrNull)
      throws IOException {
    Path dir = outMapsDir.resolve("tilesets");
    Files.createDirectories(dir);
    JsonCanonical.write(dir.resolve(ts.id() + ".tsj"), tilesetTsj(ts));
    JsonCanonical.write(dir.resolve(ts.id() + ".meta.sozo.json"), tilesetMeta(ts, renderInfoOrNull));
    writeIfChanged(dir.resolve(ts.id() + ".png"), atlasPng);
  }

  public static void writeCollisionTileset(Path outMapsDir) throws IOException {
    Path dir = outMapsDir.resolve("tilesets");
    Files.createDirectories(dir);
    JsonCanonical.write(dir.resolve(COLLISION_TILESET_ID + ".tsj"), collisionTsj());
    writeIfChanged(
        dir.resolve(COLLISION_TILESET_ID + ".png"), MetatileAtlasRenderer.renderCollisionPng());
  }

  // ---------------------------------------------------------------- rooms

  /**
   * {@code rooms/<slug>/map.tmj}. {@code tilesets} supplies BG1 metatile collision for the derived
   * Collision layer (may be empty / missing the id, in which case collision renders as open).
   */
  public static JsonObject roomTmj(RoomMap room, Map<String, TilesetAsset> tilesets) {
    TileLayerData bg1 = room.bg1();
    TileLayerData bg2 = room.bg2();
    boolean hasLayout = bg1 != null || bg2 != null;
    int w = hasLayout ? Math.max(room.widthTiles(), 1) : MapSceneIr.SCREEN_METATILES;
    int h = hasLayout ? Math.max(room.heightTiles(), 1) : MapSceneIr.SCREEN_METATILES;

    // Tileset references (dedupe identical BG1/BG2 tilesets).
    JsonArray.Builder tsRefs = JsonArray.builder();
    int nextGid = 1;
    int bg1First = 0;
    int bg2First = 0;
    if (bg1 != null) {
      bg1First = nextGid;
      tsRefs.add(tilesetRef(bg1First, tilesetSource(bg1.tilesetId())));
      nextGid += 256;
    }
    if (bg2 != null) {
      if (bg1 != null && Objects.equals(bg1.tilesetId(), bg2.tilesetId())) {
        bg2First = bg1First;
      } else {
        bg2First = nextGid;
        tsRefs.add(tilesetRef(bg2First, tilesetSource(bg2.tilesetId())));
        nextGid += 256;
      }
    }
    int collFirst = 0;
    if (bg1 != null) {
      collFirst = nextGid;
      tsRefs.add(tilesetRef(collFirst, tilesetSource(COLLISION_TILESET_ID)));
      nextGid += 16;
    }

    JsonArray.Builder layers = JsonArray.builder();
    int layerId = 1;
    if (bg2 != null) {
      layers.add(tileLayer(layerId++, LAYER_BG2, bg2, bg2First, w, h));
    }
    if (bg1 != null) {
      layers.add(tileLayer(layerId++, LAYER_BG1, bg1, bg1First, w, h));
      TilesetAsset ts = tilesets == null ? null : tilesets.get(bg1.tilesetId());
      layers.add(collisionLayer(layerId++, bg1, ts, collFirst, w, h));
    }
    int[] objectId = {1};
    List<JsonValue> warps = new ArrayList<>();
    for (WarpObject o : room.warps()) {
      warps.add(warpObject(objectId[0]++, o));
    }
    List<JsonValue> pans = new ArrayList<>();
    for (CameraPanObject o : room.cameraPans()) {
      pans.add(panObject(objectId[0]++, o));
    }
    List<JsonValue> ents = new ArrayList<>();
    for (EntitySpawnObject o : room.entities()) {
      ents.add(entityObject(objectId[0]++, o));
    }
    List<JsonValue> chests = new ArrayList<>();
    for (ChestObject o : room.chests()) {
      chests.add(chestObject(objectId[0]++, o));
    }
    List<JsonValue> swaps = new ArrayList<>();
    for (TileSwapObject o : room.tileSwaps()) {
      swaps.add(tileSwapObject(objectId[0]++, o));
    }
    layers.add(objectLayer(layerId++, LAYER_WARPS, warps, "#40a0ff"));
    layers.add(objectLayer(layerId++, LAYER_CAMERA_PANS, pans, "#a0a0a0"));
    layers.add(objectLayer(layerId++, LAYER_ENTITIES, ents, "#40ff60"));
    layers.add(objectLayer(layerId++, LAYER_CHESTS, chests, "#ffd040"));
    layers.add(objectLayer(layerId++, LAYER_TILE_SWAPS, swaps, "#ff60c0"));
    if (!room.markers().isEmpty()) {
      List<JsonValue> markerObjs = new ArrayList<>();
      for (MarkerObject m : room.markers()) {
        markerObjs.add(markerObject(objectId[0]++, m));
      }
      layers.add(objectLayer(layerId++, "Markers", markerObjs, "#38bdf8"));
    }

    SceneMetadata s = room.scene();
    return JsonObject.builder()
        .put("compressionlevel", -1)
        .put("height", h)
        .put("infinite", false)
        .put("layers", layers.build())
        .put("nextlayerid", layerId)
        .put("nextobjectid", objectId[0])
        .put("orientation", "orthogonal")
        .put(
            "properties",
            JsonArray.of(
                intProp("map_id", room.mapId()),
                boolProp("sozo_has_layout", hasLayout),
                fileProp("sozo_scene", "scene.sozo.json"),
                stringProp("symbol", s.symbol())))
        .put("renderorder", "right-down")
        .put("tiledversion", TILED_VERSION)
        .put("tileheight", PX)
        .put("tilesets", tsRefs.build())
        .put("tilewidth", PX)
        .put("type", "map")
        .put("version", TILED_FORMAT_VERSION)
        .put("width", w)
        .build();
  }

  /** {@code rooms/<slug>/scene.sozo.json}: lossless scene header incl. exact raw commands. */
  public static JsonObject sceneJson(RoomMap room) {
    SceneMetadata s = room.scene();
    JsonArray.Builder cmds = JsonArray.builder();
    for (JsonObject c : s.rawCommands()) {
      cmds.add(c.withSingleLine(true));
    }
    JsonObject.Builder sb =
        JsonObject.builder()
            .put("banner_ref", nullableString(s.bannerRef()))
            .put("chest_list_id", nullableString(s.chestListId()))
            .put("chest_terminator", s.chestTerminator())
            .put("clear_reward", s.clearReward())
            .put("commands", cmds.build())
            .put("extensions_required", JsonArray.ofStrings(s.extensionsRequired()))
            .put("extensions_used", JsonArray.ofStrings(s.extensionsUsed()))
            .put("format", MapSceneIr.SCENE_FORMAT_V1)
            .put("height_tiles", room.heightTiles())
            .put("map_id", room.mapId())
            .put("pan_terminator", s.panTerminator())
            .put("ppu_preset", s.ppuPreset())
            .put("reserved", s.reserved())
            .put("shared_asset_policy", s.sharedAssetPolicy())
            .put("slug", room.slug());
    if (s.playableWidthTiles() != null) {
      sb.put("playable_width_tiles", s.playableWidthTiles().intValue());
    }
    if (s.playableHeightTiles() != null) {
      sb.put("playable_height_tiles", s.playableHeightTiles().intValue());
    }
    return sb
        .put("spawn_list_id", nullableString(s.spawnListId()))
        .put("symbol", s.symbol())
        .put("warp_list_id", nullableString(s.warpListId()))
        .put("warp_terminator", s.warpTerminator())
        .put("width_tiles", room.widthTiles())
        .build();
  }

  /** Writes {@code rooms/<slug>/map.tmj} and {@code scene.sozo.json}; returns the room dir. */
  public static Path writeRoom(Path outMapsDir, RoomMap room, Map<String, TilesetAsset> tilesets)
      throws IOException {
    Path dir = outMapsDir.resolve("rooms").resolve(room.slug());
    Files.createDirectories(dir);
    JsonCanonical.write(dir.resolve("map.tmj"), roomTmj(room, tilesets));
    JsonCanonical.write(dir.resolve("scene.sozo.json"), sceneJson(room));
    return dir;
  }

  // ---------------------------------------------------------------- project + world

  /** {@code sozo.tiled-project} with custom class property types for all object kinds. */
  public static JsonObject tiledProject() {
    JsonArray types =
        JsonArray.of(
            classType(
                1,
                CLASS_WARP,
                "#ff40a0ff",
                intMember("cam_bounds"),
                stringMember("dest_map"),
                intMember("dest_map_id"),
                intMember("dest_x"),
                intMember("dest_y"),
                intMember("facing")),
            classType(
                2,
                CLASS_CAMERA_PAN,
                "#ffa0a0a0",
                intMember("cam_bounds"),
                intMember("mode"),
                intMember("param_a"),
                intMember("param_b"),
                intMember("param_c"),
                intMember("param_d"),
                intMember("param_e")),
            classType(
                3,
                CLASS_ENTITY,
                "#ff40ff60",
                stringMember("actor"),
                stringMember("actor_symbol"),
                intMember("enemy_param"),
                intMember("entity_type"),
                intMember("oam_cfg"),
                intMember("reward_flag"),
                intMember("script_snes24")),
            classType(
                4,
                CLASS_CHEST,
                "#ffffd040",
                stringMember("flag"),
                intMember("flag_byte"),
                stringMember("item"),
                intMember("item_id")),
            classType(
                5,
                CLASS_TILE_SWAP,
                "#ffff60c0",
                stringMember("id"),
                intMember("layer"),
                intMember("src_tile_x"),
                intMember("src_tile_y")));
    return JsonObject.builder()
        .put("automappingRulesFile", "")
        .put("commands", JsonArray.empty())
        .put("compatibilityVersion", 1100)
        .put("extensionsPath", "extensions")
        .put("folders", JsonArray.ofStrings(List.of(".")))
        .put("properties", JsonArray.empty())
        .put("propertyTypes", types)
        .build();
  }

  /** One room placement in {@code world/sozo.world} (pixel units). */
  public record WorldEntry(String slug, int x, int y, int widthPx, int heightPx) {}

  /**
   * Deterministic shelf layout: rooms in map-id order, 8 per row, 64 px gutters, row height = tallest
   * room in the row.
   */
  public static List<WorldEntry> layoutWorld(List<RoomMap> rooms) {
    List<RoomMap> sorted = new ArrayList<>(rooms);
    sorted.sort(Comparator.comparingInt(RoomMap::mapId));
    List<WorldEntry> out = new ArrayList<>();
    int gutter = 64;
    int perRow = 8;
    int x = 0;
    int y = 0;
    int rowH = 0;
    int col = 0;
    for (RoomMap r : sorted) {
      boolean hasLayout = r.bg1() != null || r.bg2() != null;
      int wPx = (hasLayout ? Math.max(1, r.widthTiles()) : MapSceneIr.SCREEN_METATILES) * PX;
      int hPx = (hasLayout ? Math.max(1, r.heightTiles()) : MapSceneIr.SCREEN_METATILES) * PX;
      if (col == perRow) {
        col = 0;
        x = 0;
        y += rowH + gutter;
        rowH = 0;
      }
      out.add(new WorldEntry(r.slug(), x, y, wPx, hPx));
      x += wPx + gutter;
      rowH = Math.max(rowH, hPx);
      col++;
    }
    return out;
  }

  /** {@code world/sozo.world}. */
  public static JsonObject world(List<WorldEntry> entries) {
    JsonArray.Builder maps = JsonArray.builder();
    for (WorldEntry e : entries) {
      maps.add(
          JsonObject.builder()
              .singleLine()
              .put("fileName", "../rooms/" + e.slug() + "/map.tmj")
              .put("height", e.heightPx())
              .put("width", e.widthPx())
              .put("x", e.x())
              .put("y", e.y())
              .build());
    }
    return JsonObject.builder()
        .put("maps", maps.build())
        .put("onlyShowAdjacentMaps", false)
        .put("type", "world")
        .build();
  }

  public static void writeProjectAndWorld(Path outMapsDir, List<RoomMap> rooms) throws IOException {
    Files.createDirectories(outMapsDir);
    JsonCanonical.write(outMapsDir.resolve("sozo.tiled-project"), tiledProject());
    JsonCanonical.write(outMapsDir.resolve("world/sozo.world"), world(layoutWorld(rooms)));
  }

  // ---------------------------------------------------------------- helpers

  public static String tilesetSource(String tilesetId) {
    return "../../tilesets/" + tilesetId + ".tsj";
  }

  private static JsonObject tilesetRef(int firstGid, String source) {
    return JsonObject.builder().singleLine().put("firstgid", firstGid).put("source", source).build();
  }

  private static JsonObject tileLayer(int id, String name, TileLayerData layer, int firstGid, int w, int h) {
    JsonArray.Builder data = JsonArray.builder().singleLine();
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        if (x < layer.width() && y < layer.height()) {
          data.add(firstGid + layer.cell(x, y));
        } else {
          data.add(0);
        }
      }
    }
    return JsonObject.builder()
        .put("data", data.build())
        .put("height", h)
        .put("id", id)
        .put("name", name)
        .put("opacity", 1)
        .put(
            "properties",
            JsonArray.of(
                stringProp("layout_atom", layer.layoutAtomId() == null ? "" : layer.layoutAtomId()),
                intProp("sozo_height", layer.height()),
                intProp("sozo_width", layer.width()),
                stringProp("tileset", layer.tilesetId() == null ? "" : layer.tilesetId())))
        .put("type", "tilelayer")
        .put("visible", true)
        .put("width", w)
        .put("x", 0)
        .put("y", 0)
        .build();
  }

  private static JsonObject collisionLayer(
      int id, TileLayerData bg1, TilesetAsset ts, int firstGid, int w, int h) {
    JsonArray.Builder data = JsonArray.builder().singleLine();
    for (int y = 0; y < h; y++) {
      for (int x = 0; x < w; x++) {
        if (x < bg1.width() && y < bg1.height()) {
          int cell = bg1.cell(x, y);
          int coll =
              ts != null && cell < ts.metatiles().size() ? ts.metatiles().get(cell).collision() : 0;
          data.add(firstGid + coll);
        } else {
          data.add(0);
        }
      }
    }
    return JsonObject.builder()
        .put("data", data.build())
        .put("height", h)
        .put("id", id)
        .put("name", LAYER_COLLISION)
        .put("opacity", 1)
        .put("properties", JsonArray.of(boolProp("sozo_derived", true)))
        .put("type", "tilelayer")
        .put("visible", false)
        .put("width", w)
        .put("x", 0)
        .put("y", 0)
        .build();
  }

  private static JsonObject objectLayer(int id, String name, List<JsonValue> objects, String color) {
    return JsonObject.builder()
        .put("color", color)
        .put("draworder", "index")
        .put("id", id)
        .put("name", name)
        .put("objects", JsonArray.builder().addAll(objects).build())
        .put("opacity", 1)
        .put("type", "objectgroup")
        .put("visible", true)
        .put("x", 0)
        .put("y", 0)
        .build();
  }

  private static JsonObject rectObject(
      int id, String name, String type, int tx, int ty, int tw, int th, JsonArray props) {
    return JsonObject.builder()
        .put("height", th * PX)
        .put("id", id)
        .put("name", name)
        .put("properties", props)
        .put("rotation", 0)
        .put("type", type)
        .put("visible", true)
        .put("width", tw * PX)
        .put("x", tx * PX)
        .put("y", ty * PX)
        .build();
  }

  private static JsonObject warpObject(int id, WarpObject o) {
    String dest = o.destMapSymbol() == null ? "" : o.destMapSymbol();
    return rectObject(
        id,
        String.format(java.util.Locale.ROOT, "warp_%02d_to_%s", o.index(), dest),
        CLASS_WARP,
        o.tileX(),
        o.tileY(),
        o.width(),
        o.height(),
        JsonArray.of(
            intProp("cam_bounds", o.camBounds()),
            stringProp("dest_map", dest),
            intProp("dest_map_id", o.destMapId()),
            intProp("dest_x", o.destX()),
            intProp("dest_y", o.destY()),
            intProp("facing", o.facing())));
  }

  private static JsonObject panObject(int id, CameraPanObject o) {
    return rectObject(
        id,
        String.format(java.util.Locale.ROOT, "pan_%02d", o.index()),
        CLASS_CAMERA_PAN,
        o.tileX(),
        o.tileY(),
        o.width(),
        o.height(),
        JsonArray.of(
            intProp("cam_bounds", o.camBounds()),
            intProp("mode", o.mode()),
            intProp("param_a", o.paramA()),
            intProp("param_b", o.paramB()),
            intProp("param_c", o.paramC()),
            intProp("param_d", o.paramD()),
            intProp("param_e", o.paramE())));
  }

  private static JsonObject entityObject(int id, EntitySpawnObject o) {
    String actor = o.actorName() == null ? "" : o.actorName();
    return rectObject(
        id,
        actor,
        CLASS_ENTITY,
        o.tileX(),
        o.tileY(),
        1,
        1,
        JsonArray.of(
            stringProp("actor", actor),
            stringProp("actor_symbol", o.actorSymbol() == null ? "" : o.actorSymbol()),
            intProp("enemy_param", o.enemyParam()),
            intProp("entity_type", o.entityType()),
            intProp("oam_cfg", o.oamCfg()),
            intProp("reward_flag", o.rewardFlag()),
            intProp("script_snes24", o.scriptSnes24())));
  }

  private static JsonObject chestObject(int id, ChestObject o) {
    String item = o.itemName() == null ? "" : o.itemName();
    return rectObject(
        id,
        String.format(java.util.Locale.ROOT, "chest_%02d_%s", o.index(), item),
        CLASS_CHEST,
        o.tileX(),
        o.tileY(),
        1,
        1,
        JsonArray.of(
            stringProp("flag", o.flagName() == null ? "" : o.flagName()),
            intProp("flag_byte", o.flagByte()),
            stringProp("item", item),
            intProp("item_id", o.itemId())));
  }

  private static JsonObject tileSwapObject(int id, TileSwapObject o) {
    return rectObject(
        id,
        o.id(),
        CLASS_TILE_SWAP,
        o.dstTileX(),
        o.dstTileY(),
        o.width(),
        o.height(),
        JsonArray.of(
            stringProp("id", o.id()),
            intProp("layer", o.layer()),
            intProp("src_tile_x", o.srcTileX()),
            intProp("src_tile_y", o.srcTileY())));
  }

  private static JsonObject markerObject(int id, MarkerObject m) {
    JsonObject.Builder b =
        JsonObject.builder()
            .put("height", m.height())
            .put("id", id)
            .put("name", m.id())
            .put("point", !m.isZone())
            .put(
                "properties",
                JsonArray.of(
                    stringProp("anchor", m.anchor()),
                    stringProp("id", m.id()),
                    stringProp("kind", m.kind())))
            .put("rotation", 0)
            .put("type", "SozoMarker")
            .put("visible", true)
            .put("width", m.width())
            .put("x", m.x())
            .put("y", m.y());
    return b.build();
  }

  private static JsonObject classType(int id, String name, String color, JsonObject... members) {
    return JsonObject.builder()
        .put("color", color)
        .put("drawFill", true)
        .put("id", id)
        .put("members", JsonArray.of(members))
        .put("name", name)
        .put("type", "class")
        .put("useAs", JsonArray.ofStrings(List.of("object")))
        .build();
  }

  private static JsonObject intMember(String name) {
    return JsonObject.builder().singleLine().put("name", name).put("type", "int").put("value", 0).build();
  }

  private static JsonObject stringMember(String name) {
    return JsonObject.builder().singleLine().put("name", name).put("type", "string").put("value", "").build();
  }

  static JsonObject intProp(String name, long value) {
    return JsonObject.builder().singleLine().put("name", name).put("type", "int").put("value", value).build();
  }

  static JsonObject stringProp(String name, String value) {
    return JsonObject.builder()
        .singleLine()
        .put("name", name)
        .put("type", "string")
        .put("value", value == null ? "" : value)
        .build();
  }

  static JsonObject boolProp(String name, boolean value) {
    return JsonObject.builder().singleLine().put("name", name).put("type", "bool").put("value", value).build();
  }

  static JsonObject fileProp(String name, String value) {
    return JsonObject.builder().singleLine().put("name", name).put("type", "file").put("value", value).build();
  }

  private static JsonValue nullableString(String s) {
    return s == null ? JsonNull.INSTANCE : new JsonString(s);
  }

  private static String hex16(int v) {
    return String.format(java.util.Locale.ROOT, "0x%04x", v & 0xFFFF);
  }

  private static void writeIfChanged(Path p, byte[] bytes) throws IOException {
    if (Files.isRegularFile(p) && java.util.Arrays.equals(Files.readAllBytes(p), bytes)) {
      return;
    }
    Files.write(p, bytes);
  }
}
