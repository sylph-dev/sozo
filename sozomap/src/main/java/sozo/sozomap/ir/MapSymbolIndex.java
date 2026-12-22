package sozo.sozomap.ir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;

/**
 * Bidirectional cross-domain symbol registry linking numeric IDs / SNES24 addresses with readable
 * symbolic names across {@code kintsugi}, {@code luascript}, and {@code sozomap}.
 */
public final class MapSymbolIndex {
  private static final Pattern SC_ADDR_PAT =
      Pattern.compile("^(?:sc|raw)\\.bank([0-9a-fA-F]{2})\\.[epar]([0-9a-fA-F]{4})$");

  private final Map<Integer, String> mapIdToName;
  private final Map<String, Integer> mapNameToId;
  private final Map<Integer, String> itemIdToName;
  private final Map<String, Integer> itemNameToId;
  private final Map<Integer, String> flagIdToName;
  private final Map<String, Integer> flagNameToId;
  private final Map<Integer, String> bgmIdToName;
  private final Map<String, Integer> bgmNameToId;
  private final Map<String, String> symToActorName;
  private final Map<String, String> actorNameToSym;
  private final Map<Integer, String> snes24ToActorSym;
  private final Map<String, Integer> actorSymToSnes24;

  private MapSymbolIndex(
      Map<Integer, String> mapIdToName,
      Map<String, Integer> mapNameToId,
      Map<Integer, String> itemIdToName,
      Map<String, Integer> itemNameToId,
      Map<Integer, String> flagIdToName,
      Map<String, Integer> flagNameToId,
      Map<Integer, String> bgmIdToName,
      Map<String, Integer> bgmNameToId,
      Map<String, String> symToActorName,
      Map<String, String> actorNameToSym,
      Map<Integer, String> snes24ToActorSym,
      Map<String, Integer> actorSymToSnes24) {
    this.mapIdToName = Collections.unmodifiableMap(mapIdToName);
    this.mapNameToId = Collections.unmodifiableMap(mapNameToId);
    this.itemIdToName = Collections.unmodifiableMap(itemIdToName);
    this.itemNameToId = Collections.unmodifiableMap(itemNameToId);
    this.flagIdToName = Collections.unmodifiableMap(flagIdToName);
    this.flagNameToId = Collections.unmodifiableMap(flagNameToId);
    this.bgmIdToName = Collections.unmodifiableMap(bgmIdToName);
    this.bgmNameToId = Collections.unmodifiableMap(bgmNameToId);
    this.symToActorName = Collections.unmodifiableMap(symToActorName);
    this.actorNameToSym = Collections.unmodifiableMap(actorNameToSym);
    this.snes24ToActorSym = Collections.unmodifiableMap(snes24ToActorSym);
    this.actorSymToSnes24 = Collections.unmodifiableMap(actorSymToSnes24);
  }

  public static MapSymbolIndex empty() {
    return new MapSymbolIndex(
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap(),
        Collections.emptyMap());
  }

  /**
   * Loads names from optional {@code script_names.json}, optional {@code kintsugi} project
   * ({@code symbols.json} / {@code provenance.json}), and optional {@code lua/symbol_index.tsv}.
   */
  public static MapSymbolIndex load(
      Path scriptNamesJson, Path kintsugiDir, Path luaSymbolIndexTsv) throws IOException {
    Map<Integer, String> mapIdToName = new LinkedHashMap<>();
    Map<String, Integer> mapNameToId = new LinkedHashMap<>();
    Map<Integer, String> itemIdToName = new LinkedHashMap<>();
    Map<String, Integer> itemNameToId = new LinkedHashMap<>();
    Map<Integer, String> flagIdToName = new LinkedHashMap<>();
    Map<String, Integer> flagNameToId = new LinkedHashMap<>();
    Map<Integer, String> bgmIdToName = new LinkedHashMap<>();
    Map<String, Integer> bgmNameToId = new LinkedHashMap<>();
    Map<String, String> symToActorName = new LinkedHashMap<>();
    Map<String, String> actorNameToSym = new LinkedHashMap<>();
    Map<Integer, String> snes24ToActorSym = new LinkedHashMap<>();
    Map<String, Integer> actorSymToSnes24 = new LinkedHashMap<>();

    if (scriptNamesJson != null && Files.isRegularFile(scriptNamesJson)) {
      JsonObject root = JsonParser.parseObject(Files.readString(scriptNamesJson, StandardCharsets.UTF_8));
      readHexSection(root, "maps", 0xFF, mapIdToName, mapNameToId);
      readHexSection(root, "items", 0xFF, itemIdToName, itemNameToId);
      readHexSection(root, "flags", 0xFFFF, flagIdToName, flagNameToId);
      readHexSection(root, "bgm", 0xFF, bgmIdToName, bgmNameToId);
      readActorSection(root, "entities", symToActorName, actorNameToSym, snes24ToActorSym, actorSymToSnes24);
      readActorSection(root, "procs", symToActorName, actorNameToSym, snes24ToActorSym, actorSymToSnes24);
    }

    if (kintsugiDir != null) {
      Path provPath = kintsugiDir.resolve("provenance.json");
      if (Files.isRegularFile(provPath)) {
        JsonObject prov = JsonParser.parseObject(Files.readString(provPath, StandardCharsets.UTF_8));
        JsonArray atoms = prov.getOptionalArray("atoms");
        if (atoms != null) {
          for (JsonValue av : atoms) {
            JsonObject ao = av.asObject();
            String id = ao.getString("id");
            if (id.startsWith("sc.") || id.startsWith("raw.")) {
              JsonArray spans = ao.getOptionalArray("spans");
              if (spans != null && !spans.isEmpty()) {
                String bus = spans.get(0).asObject().getString("bus_addr");
                int snes24 = parseBusAddr(bus);
                if (snes24 >= 0) {
                  snes24ToActorSym.putIfAbsent(Integer.valueOf(snes24), id);
                  actorSymToSnes24.putIfAbsent(id, Integer.valueOf(snes24));
                }
              }
            }
          }
        }
      }
    }

    if (luaSymbolIndexTsv != null && Files.isRegularFile(luaSymbolIndexTsv)) {
      for (String line : Files.readAllLines(luaSymbolIndexTsv, StandardCharsets.UTF_8)) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("snes")) {
          continue;
        }
        String[] cols = trimmed.split("\t");
        if (cols.length >= 2) {
          int snes24 = parseBusAddr(cols[0].trim());
          String sym = cols[1].trim();
          if (snes24 >= 0 && !sym.isEmpty()) {
            snes24ToActorSym.putIfAbsent(Integer.valueOf(snes24), sym);
            actorSymToSnes24.putIfAbsent(sym, Integer.valueOf(snes24));
          }
        }
      }
    }

    return new MapSymbolIndex(
        mapIdToName,
        mapNameToId,
        itemIdToName,
        itemNameToId,
        flagIdToName,
        flagNameToId,
        bgmIdToName,
        bgmNameToId,
        symToActorName,
        actorNameToSym,
        snes24ToActorSym,
        actorSymToSnes24);
  }

  public String mapName(int mapId) {
    String n = mapIdToName.get(Integer.valueOf(mapId & 0xFF));
    return n != null ? n : String.format(Locale.ROOT, "MAP_%02X", mapId & 0xFF);
  }

  public String mapSlug(int mapId) {
    return String.format(Locale.ROOT, "%02x_%s", mapId & 0xFF, mapName(mapId).toLowerCase(Locale.ROOT));
  }

  public int resolveMapId(String token) {
    String t = stripPrefix(token, "MAPS.");
    Integer byName = mapNameToId.get(t.toUpperCase(Locale.ROOT));
    if (byName != null) {
      return byName.intValue();
    }
    return parseIntHexOrDec(t, 0xFF, "map_id");
  }

  public String itemName(int itemId) {
    String n = itemIdToName.get(Integer.valueOf(itemId & 0xFF));
    return n != null ? n : TableBinary.hex8(itemId & 0xFF);
  }

  public int resolveItemId(String token) {
    String t = stripPrefix(token, "ITEM.");
    Integer byName = itemNameToId.get(t.toUpperCase(Locale.ROOT));
    if (byName != null) {
      return byName.intValue();
    }
    return parseIntHexOrDec(t, 0xFF, "item_id");
  }

  public String flagName(int flagId) {
    String n = flagIdToName.get(Integer.valueOf(flagId & 0xFFFF));
    return n != null ? n : TableBinary.hex8(flagId & 0xFF);
  }

  public int resolveFlagId(String token) {
    String t = stripPrefix(stripPrefix(token, "FLAGS."), "FLAG.");
    Integer byName = flagNameToId.get(t.toUpperCase(Locale.ROOT));
    if (byName != null) {
      return byName.intValue();
    }
    return parseIntHexOrDec(t, 0xFFFF, "flag_id");
  }

  public String bgmName(int bgmId) {
    String n = bgmIdToName.get(Integer.valueOf(bgmId & 0xFF));
    return n != null ? n : TableBinary.hex8(bgmId & 0xFF);
  }

  /** Resolves a SNES24 script address to its human actor name (or Kintsugi symbol, or hex24). */
  public String actorNameForSnes24(int snes24) {
    String sym = snes24ToActorSym.get(Integer.valueOf(snes24 & 0xFFFFFF));
    if (sym != null) {
      String human = symToActorName.get(sym);
      return human != null ? human : sym;
    }
    return TableBinary.hex24(snes24 & 0xFFFFFF);
  }

  /** Returns the Kintsugi symbol (e.g. {@code sc.bank84.e80a8}) for a SNES24 address, or null. */
  public String actorSymbolForSnes24(int snes24) {
    return snes24ToActorSym.get(Integer.valueOf(snes24 & 0xFFFFFF));
  }

  /** Resolves a human actor name, Kintsugi symbol, or {@code 0xNNNNNN} string to SNES24. */
  public int resolveActorSnes24(String token) {
    String t = token.trim();
    String sym = actorNameToSym.get(t);
    if (sym != null) {
      Integer addr = actorSymToSnes24.get(sym);
      if (addr != null) {
        return addr.intValue();
      }
      int parsed = parseSymAddr(sym);
      if (parsed >= 0) {
        return parsed;
      }
    }
    Integer direct = actorSymToSnes24.get(t);
    if (direct != null) {
      return direct.intValue();
    }
    int fromSym = parseSymAddr(t);
    if (fromSym >= 0) {
      return fromSym;
    }
    if (t.startsWith("$")) {
      int parsed = parseBusAddr(t);
      if (parsed >= 0) {
        return parsed;
      }
    }
    return parseIntHexOrDec(t, 0xFFFFFF, "script_snes24");
  }

  public Map<Integer, String> allMapNames() {
    return mapIdToName;
  }

  public Map<String, String> allActorNames() {
    return symToActorName;
  }

  private static void readHexSection(
      JsonObject root,
      String key,
      int max,
      Map<Integer, String> idToName,
      Map<String, Integer> nameToId) {
    JsonObject sec = root.getOptionalObject(key);
    if (sec == null) {
      return;
    }
    for (Map.Entry<String, JsonValue> e : sec.entries()) {
      int id = parseIntHexOrDec(e.getKey(), max, key);
      String name = e.getValue().asString();
      idToName.put(Integer.valueOf(id), name);
      nameToId.put(name.toUpperCase(Locale.ROOT), Integer.valueOf(id));
    }
  }

  private static void readActorSection(
      JsonObject root,
      String key,
      Map<String, String> symToName,
      Map<String, String> nameToSym,
      Map<Integer, String> snes24ToSym,
      Map<String, Integer> symToSnes24) {
    JsonObject sec = root.getOptionalObject(key);
    if (sec == null) {
      return;
    }
    for (Map.Entry<String, JsonValue> e : sec.entries()) {
      String sym = e.getKey();
      String name = e.getValue().asString();
      symToName.put(sym, name);
      nameToSym.putIfAbsent(name, sym);
      int addr = parseSymAddr(sym);
      if (addr >= 0) {
        snes24ToSym.putIfAbsent(Integer.valueOf(addr), sym);
        symToSnes24.putIfAbsent(sym, Integer.valueOf(addr));
      }
    }
  }

  private static int parseSymAddr(String sym) {
    Matcher m = SC_ADDR_PAT.matcher(sym);
    if (!m.matches()) {
      return -1;
    }
    int bank = Integer.parseInt(m.group(1), 16);
    int off = Integer.parseInt(m.group(2), 16);
    return ((bank & 0xFF) << 16) | (off & 0xFFFF);
  }

  private static int parseBusAddr(String s) {
    String t = s.trim();
    if (t.startsWith("$")) {
      t = t.substring(1);
    }
    int colon = t.indexOf(':');
    if (colon > 0) {
      int bank = Integer.parseInt(t.substring(0, colon), 16);
      int off = Integer.parseInt(t.substring(colon + 1), 16);
      return ((bank & 0xFF) << 16) | (off & 0xFFFF);
    }
    if (t.startsWith("0x") || t.startsWith("0X")) {
      return Integer.parseInt(t.substring(2), 16) & 0xFFFFFF;
    }
    return -1;
  }

  private static String stripPrefix(String s, String prefix) {
    String t = s.trim();
    if (t.toUpperCase(Locale.ROOT).startsWith(prefix)) {
      return t.substring(prefix.length());
    }
    return t;
  }

  private static int parseIntHexOrDec(String s, int max, String label) {
    String t = s.trim();
    int v = (t.startsWith("0x") || t.startsWith("0X"))
        ? Integer.parseInt(t.substring(2), 16)
        : Integer.parseInt(t);
    if (v < 0 || v > max) {
      throw new IllegalArgumentException(label + " out of range [0.." + max + "]: " + s);
    }
    return v;
  }
}
