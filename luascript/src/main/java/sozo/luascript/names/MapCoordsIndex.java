package sozo.luascript.names;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;

/**
 * Immutable compile-time spatial coordinate table loaded from {@code map_coords.json} (emitted by
 * {@code sozomap coords} / {@code sozomap pack --emit-map-coords}).
 *
 * <p>Resolves {@code MAP.<field>}, {@code MAP.<obj>.<field>}, {@code <MAP_SYMBOL>.<field>}, and
 * {@code <MAP_SYMBOL>.<obj>.<field>} directly into compile-time integer constants with zero SNES
 * runtime overhead.
 */
public final class MapCoordsIndex {
  public static final String FORMAT_V1 = "sozo-map-coords/1";
  private static final MapCoordsIndex EMPTY = new MapCoordsIndex(Collections.emptyMap());

  public record MapEntry(
      String symbol,
      String slug,
      Map<String, Integer> scalars,
      Map<String, Map<String, Integer>> objects) {
    public MapEntry {
      Objects.requireNonNull(symbol, "symbol");
      scalars = Collections.unmodifiableMap(new LinkedHashMap<>(scalars));
      Map<String, Map<String, Integer>> copy = new LinkedHashMap<>();
      for (Map.Entry<String, Map<String, Integer>> e : objects.entrySet()) {
        copy.put(e.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(e.getValue())));
      }
      objects = Collections.unmodifiableMap(copy);
    }

    public Integer scalar(String field) {
      return field == null ? null : scalars.get(field.toLowerCase(Locale.ROOT));
    }

    public Integer objectField(String objName, String field) {
      if (objName == null || field == null) {
        return null;
      }
      Map<String, Integer> obj = objects.get(objName.toLowerCase(Locale.ROOT));
      if (obj == null) {
        return null;
      }
      String lf = field.toLowerCase(Locale.ROOT);
      Integer direct = obj.get(lf);
      if (direct != null) {
        return direct;
      }
      if ("feet_x".equals(lf)) {
        Integer x = obj.get("x");
        return x != null ? Integer.valueOf((x.intValue() / 16) * 16 + 8) : null;
      }
      if ("feet_y".equals(lf)) {
        Integer y = obj.get("y");
        return y != null ? Integer.valueOf((y.intValue() / 16 + 1) * 16) : null;
      }
      return null;
    }

    /**
     * Resolves a 2D pixel coordinate pair for an object point alias: {@code "feet"} &rarr; {@code
     * (feet_x, feet_y)} or {@code "center"} &rarr; {@code (x, y)}.
     */
    public int[] objectPoint(String objName, String pointKind) {
      if (objName == null || pointKind == null) {
        return null;
      }
      String lk = pointKind.toLowerCase(Locale.ROOT);
      if ("feet".equals(lk)) {
        Integer fx = objectField(objName, "feet_x");
        Integer fy = objectField(objName, "feet_y");
        return (fx != null && fy != null) ? new int[] {fx.intValue(), fy.intValue()} : null;
      }
      if ("center".equals(lk)) {
        Integer cx = objectField(objName, "x");
        Integer cy = objectField(objName, "y");
        return (cx != null && cy != null) ? new int[] {cx.intValue(), cy.intValue()} : null;
      }
      return null;
    }

    public boolean hasObject(String objName) {
      return objName != null && objects.containsKey(objName.toLowerCase(Locale.ROOT));
    }
  }

  private final Map<String, MapEntry> byLookupKey;

  private MapCoordsIndex(Map<String, MapEntry> byLookupKey) {
    this.byLookupKey = Collections.unmodifiableMap(new LinkedHashMap<>(byLookupKey));
  }

  public static MapCoordsIndex empty() {
    return EMPTY;
  }

  public static MapCoordsIndex load(Path path) throws IOException {
    Objects.requireNonNull(path, "path");
    if (!Files.isRegularFile(path)) {
      throw new IOException("Map coords file not found: " + path);
    }
    return fromJson(JsonParser.parseObject(path));
  }

  public static MapCoordsIndex fromJson(JsonObject root) {
    Objects.requireNonNull(root, "root");
    String fmt = root.getString("format");
    if (!FORMAT_V1.equals(fmt)) {
      throw new IllegalArgumentException("Unsupported map coords format: " + fmt);
    }
    JsonObject mapsObj = root.getObject("maps");
    Map<String, MapEntry> byKey = new LinkedHashMap<>();
    for (String mapSym : mapsObj.keys()) {
      JsonObject mo = mapsObj.getObject(mapSym);
      String slug = mo.getOptionalString("slug");
      Map<String, Integer> scalars = new LinkedHashMap<>();
      for (String k : mo.keys()) {
        JsonValue v = mo.get(k);
        if (v != null && v.isInt()) {
          scalars.put(k.toLowerCase(Locale.ROOT), Integer.valueOf(v.asInt()));
        }
      }
      Map<String, Map<String, Integer>> objects = new LinkedHashMap<>();
      JsonObject objs = mo.getOptionalObject("objects");
      if (objs != null) {
        for (String ok : objs.keys()) {
          JsonObject oo = objs.getObject(ok);
          Map<String, Integer> fields = new LinkedHashMap<>();
          for (String fk : oo.keys()) {
            JsonValue fv = oo.get(fk);
            if (fv != null && fv.isInt()) {
              fields.put(fk.toLowerCase(Locale.ROOT), Integer.valueOf(fv.asInt()));
            }
          }
          objects.put(ok.toLowerCase(Locale.ROOT), fields);
        }
      }
      MapEntry entry = new MapEntry(mapSym, slug, scalars, objects);
      byKey.put(mapSym.toLowerCase(Locale.ROOT), entry);
      if (slug != null && !slug.trim().isEmpty()) {
        byKey.putIfAbsent(slug.toLowerCase(Locale.ROOT), entry);
      }
    }
    return new MapCoordsIndex(byKey);
  }

  public boolean isEmpty() {
    return byLookupKey.isEmpty();
  }

  public MapEntry findMap(String mapName) {
    if (mapName == null || mapName.trim().isEmpty()) {
      return null;
    }
    return byLookupKey.get(mapName.trim().toLowerCase(Locale.ROOT));
  }

  public boolean hasMap(String mapName) {
    return findMap(mapName) != null;
  }

  public Integer resolveMapScalar(String mapName, String field) {
    MapEntry m = findMap(mapName);
    return m == null ? null : m.scalar(field);
  }

  public Integer resolveObjectField(String mapName, String objName, String field) {
    MapEntry m = findMap(mapName);
    return m == null ? null : m.objectField(objName, field);
  }

  public int[] resolveObjectPoint(String mapName, String objName, String pointKind) {
    MapEntry m = findMap(mapName);
    return m == null ? null : m.objectPoint(objName, pointKind);
  }
}
