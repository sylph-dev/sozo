package sozo.sozomap.pack;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import sozo.sozomap.ir.Metatile;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;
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
import sozo.sozomap.ir.MapSymbolIndex;

/** Reader for finite, uncompressed JSON Tiled maps and lossless Sozo sidecars. */
public final class TiledParser {
  private TiledParser() {}

  private static JsonObject properties(JsonObject owner) {
    JsonObject.Builder result = JsonObject.builder();
    JsonArray fields = owner.getOptionalArray("properties");
    if (fields != null) {
      for (JsonValue v : fields) {
        JsonObject field = v.asObject();
        result.put(field.getString("name"), field.require("value"));
      }
    }
    return result.build();
  }

  public static TilesetAsset parseTileset(Path tsj) throws IOException {
    String file = tsj.getFileName().toString();
    if (!file.endsWith(".tsj")) throw new IOException("Expected a .tsj file: " + tsj);
    String id = file.substring(0, file.length() - 4);
    JsonObject ts = JsonParser.parseObject(tsj);
    JsonObject meta = JsonParser.parseObject(tsj.resolveSibling(id + ".meta.sozo.json"));
    if (!MapSceneIr.METATILE_META_FORMAT_V1.equals(meta.getString("format"))
        || !id.equals(meta.getString("id"))
        || ts.getInt("tilecount") != 256
        || ts.getInt("tilewidth") != 16
        || ts.getInt("tileheight") != 16) {
      throw new IOException("Unsupported tileset or inconsistent metadata: " + tsj);
    }
    JsonObject raw = JsonObject.builder().put("metatiles", meta.getArray("metatiles")).build();
    List<Metatile> tiles = new ArrayList<>(Metatile.decodeMetatilesJson(raw));
    if (tiles.size() != 256) throw new IOException("Expected 256 metatiles in " + id);
    boolean[] seen = new boolean[256];
    for (JsonValue v : ts.getArray("tiles")) {
      JsonObject tile = v.asObject();
      int i = tile.getInt("id");
      if (i < 0 || i >= tiles.size() || seen[i]) throw new IOException("Invalid tile ID: " + i);
      seen[i] = true;
      Metatile m = tiles.get(i);
      int collision = properties(tile).getOptionalInt("collision", m.collision());
      tiles.set(i, new Metatile(m.tl(), m.tr(), m.bl(), m.br(), collision));
    }
    return new TilesetAsset(
        id,
        meta.getString("metatile_atom"),
        meta.getOptionalString("palette_atom"),
        meta.getArray("gfx_atoms").asStringList(),
        tiles);
  }

  private static SceneMetadata scene(JsonObject o) throws IOException {
    if (!MapSceneIr.SCENE_FORMAT_V1.equals(o.getString("format"))) {
      throw new IOException("Unsupported scene format: " + o.getString("format"));
    }
    List<JsonObject> commands = new ArrayList<>();
    for (JsonValue v : o.getArray("commands")) commands.add(v.asObject());
    return new SceneMetadata(
        o.getInt("map_id"),
        o.getInt("reserved"),
        o.getString("symbol"),
        o.getInt("ppu_preset"),
        o.getInt("clear_reward"),
        o.getOptionalString("warp_list_id"),
        o.getInt("warp_terminator"),
        o.getInt("pan_terminator"),
        o.getOptionalString("spawn_list_id"),
        o.getOptionalString("banner_ref"),
        o.getOptionalString("chest_list_id"),
        o.getInt("chest_terminator"),
        o.getOptionalString("shared_asset_policy"),
        commands,
        o.getArray("extensions_used").asStringList(),
        o.getArray("extensions_required").asStringList(),
        o.containsKey("playable_width_tiles") ? Integer.valueOf(o.getInt("playable_width_tiles")) : null,
        o.containsKey("playable_height_tiles") ? Integer.valueOf(o.getInt("playable_height_tiles")) : null);
  }

  private static TileLayerData layer(JsonObject map, JsonObject layer) throws IOException {
    if (layer == null) return null;
    JsonObject p = properties(layer);
    String name = layer.getString("name");
    String ts = p.getString("tileset");
    int width = p.getInt("sozo_width");
    int height = p.getInt("sozo_height");
    int stride = layer.getInt("width");
    int rows = layer.getInt("height");
    JsonArray data = layer.getArray("data");
    if (width <= 0
        || height <= 0
        || width > stride
        || height > rows
        || (long) stride * rows != data.size()) {
      throw new IOException("Invalid dimensions for " + name);
    }
    List<Integer> firstGids = new ArrayList<>();
    for (JsonValue v : map.getArray("tilesets")) {
      JsonObject ref = v.asObject();
      String source = ref.getString("source");
      if (source.endsWith("/" + ts + ".tsj") || source.equals(ts + ".tsj"))
        firstGids.add(ref.getInt("firstgid"));
    }
    if (firstGids.isEmpty()) throw new IOException("Missing Tiled reference for " + ts);
    int[] cells = new int[width * height];
    for (int i = 0; i < data.size(); i++) {
      int x = i % stride;
      int y = i / stride;
      long gid = data.get(i).asLong();
      if (x >= width || y >= height) {
        if (gid != 0) throw new IOException("Cannot paint outside " + name + " at " + x + "," + y);
        continue;
      }
      int cell = -1;
      for (int first : firstGids) {
        if (gid >= first && gid - first < 256) cell = (int) (gid - first);
      }
      if (cell < 0)
        throw new IOException("Unsupported " + name + " GID " + gid + " at " + x + "," + y);
      cells[y * width + x] = cell;
    }
    return new TileLayerData(name, p.getString("layout_atom"), ts, width, height, cells);
  }

  private static int tiles(JsonObject obj, String field) throws IOException {
    int px = obj.getInt(field);
    if (px % 16 != 0)
      throw new IOException("Object " + field + " not aligned to the 16px grid: " + px);
    return px / 16;
  }

  /** Geometry and numeric references are authoritative; Tiled's display names may be stale. */
  public static RoomMap parseRoom(Path roomDir, MapSymbolIndex symbols) throws IOException {
    JsonObject meta = JsonParser.parseObject(roomDir.resolve("scene.sozo.json"));
    SceneMetadata scene = scene(meta);
    JsonObject map = JsonParser.parseObject(roomDir.resolve("map.tmj"));
    if (properties(map).getInt("map_id") != scene.mapId()
        || map.getInt("tilewidth") != 16
        || map.getInt("tileheight") != 16
        || map.getOptionalBool("infinite", false)) {
      throw new IOException("Map and scene do not match: " + roomDir);
    }
    Map<String, JsonObject> layers = new HashMap<>();
    for (JsonValue v : map.getArray("layers")) {
      JsonObject layer = v.asObject();
      if (layers.put(layer.getString("name"), layer) != null)
        throw new IOException("Duplicate map layer: " + roomDir);
    }
    TileLayerData bg1 = layer(map, layers.get("BG1"));
    TileLayerData bg2 = layer(map, layers.get("BG2"));
    List<WarpObject> warps = new ArrayList<>();
    List<CameraPanObject> pans = new ArrayList<>();
    List<EntitySpawnObject> entities = new ArrayList<>();
    List<ChestObject> chests = new ArrayList<>();
    List<TileSwapObject> swaps = new ArrayList<>();
    for (String name : new String[] {"Warps", "CameraPans", "Entities", "Chests", "TileSwaps"}) {
      JsonObject layer = layers.get(name);
      if (layer == null) throw new IOException("Missing object layer " + name + " in " + roomDir);
      for (JsonValue v : layer.getArray("objects")) {
        JsonObject obj = v.asObject();
        JsonObject p = properties(obj);
        int x = tiles(obj, "x");
        int y = tiles(obj, "y");
        int w = tiles(obj, "width");
        int h = tiles(obj, "height");
        switch (name) {
          case "Warps" -> {
            int dest =
                p.containsKey("dest_map_id")
                    ? p.getInt("dest_map_id")
                    : symbols.resolveMapId(p.getString("dest_map"));
            warps.add(
                new WarpObject(
                    warps.size(),
                    x,
                    y,
                    w,
                    h,
                    dest,
                    symbols.mapName(dest),
                    p.getInt("dest_x"),
                    p.getInt("dest_y"),
                    p.getInt("facing"),
                    p.getInt("cam_bounds")));
          }
          case "CameraPans" ->
              pans.add(
                  new CameraPanObject(
                      pans.size(),
                      x,
                      y,
                      w,
                      h,
                      p.getInt("cam_bounds"),
                      p.getInt("mode"),
                      p.getInt("param_a"),
                      p.getInt("param_b"),
                      p.getInt("param_c"),
                      p.getInt("param_d"),
                      p.getInt("param_e")));
          case "Entities" -> {
            int addr =
                p.containsKey("script_snes24")
                    ? p.getInt("script_snes24")
                    : symbols.resolveActorSnes24(p.getString("actor"));
            entities.add(
                new EntitySpawnObject(
                    entities.size(),
                    x,
                    y,
                    p.getInt("oam_cfg"),
                    addr,
                    symbols.actorSymbolForSnes24(addr),
                    symbols.actorNameForSnes24(addr),
                    p.getInt("entity_type"),
                    p.getOptionalInt("reward_flag", 0),
                    p.getOptionalInt("enemy_param", 0)));
          }
          case "Chests" -> {
            int flag =
                p.containsKey("flag_byte")
                    ? p.getInt("flag_byte")
                    : symbols.resolveFlagId(p.getString("flag"));
            int item =
                p.containsKey("item_id")
                    ? p.getInt("item_id")
                    : symbols.resolveItemId(p.getString("item"));
            chests.add(
                new ChestObject(
                    chests.size(),
                    x,
                    y,
                    flag,
                    symbols.flagName(flag),
                    item,
                    symbols.itemName(item)));
          }
          case "TileSwaps" ->
              swaps.add(
                  new TileSwapObject(
                      p.getString("id"),
                      p.getInt("layer"),
                      p.getInt("src_tile_x"),
                      p.getInt("src_tile_y"),
                      x,
                      y,
                      w,
                      h));
          default -> throw new AssertionError(name);
        }
      }
    }
    List<MarkerObject> markers = new ArrayList<>();
    JsonObject markerLayer = layers.get("Markers");
    if (markerLayer != null && markerLayer.containsKey("objects")) {
      for (JsonValue v : markerLayer.getArray("objects")) {
        JsonObject obj = v.asObject();
        JsonObject p = properties(obj);
        String id = p.containsKey("id") ? p.getString("id") : obj.getString("name");
        String kind = p.getOptionalString("kind");
        String anchor = p.getOptionalString("anchor");
        markers.add(
            new MarkerObject(
                id,
                obj.getInt("x"),
                obj.getInt("y"),
                obj.getOptionalInt("width", 0),
                obj.getOptionalInt("height", 0),
                kind,
                anchor));
      }
    }
    return new RoomMap(
        scene.mapId(),
        scene.symbol(),
        meta.getString("slug"),
        meta.getInt("width_tiles"),
        meta.getInt("height_tiles"),
        bg1,
        bg2,
        warps,
        pans,
        entities,
        chests,
        swaps,
        markers,
        scene);
  }
}
