package sozo.luascript.names;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;

/**
 * Bidirectional clean-room lookup table loaded from {@code script_names.json}.
 *
 * <p>Each {@link Section} maps a canonical key (such as a block symbol or hex ID) to a unique
 * human-readable name within that section, and vice versa. Missing sections are treated as empty;
 * duplicate names within a section are rejected at load time.
 */
public final class NamesMap {

  /** Sections defined in {@code script_names.json}. */
  public enum Section {
    FLAGS("flags"),
    FLAGS10_BITS("flags10_bits"),
    ENTITIES("entities"),
    PROCS("procs"),
    WARPS("warps"),
    AUX("aux"),
    FUNCTIONS("functions"),
    MAPS("maps"),
    ITEMS("items"),
    SFX("sfx"),
    BGM("bgm"),
    SPRITES("sprites"),
    BOSSES("bosses"),
    VEL("vel");

    private final String jsonKey;

    Section(String jsonKey) {
      this.jsonKey = jsonKey;
    }

    /** Returns the lowercase JSON object key corresponding to this section. */
    public String jsonKey() {
      return jsonKey;
    }
  }

  /**
   * Optional explicit role/metadata override from the top-level {@code "role_overrides"} section in
   * {@code script_names.json}.
   */
  public record RoleOverride(
      String role,
      String as,
      String module,
      String nativeHook,
      List<String> touches,
      String refactorNote) {
    public RoleOverride {
      if (role == null || role.isEmpty()) {
        throw new IllegalArgumentException("role_overrides entry must have non-empty \"role\"");
      }
      touches =
          touches == null || touches.isEmpty()
              ? Collections.<String>emptyList()
              : Collections.unmodifiableList(new ArrayList<String>(touches));
    }
  }

  private static final NamesMap EMPTY = new NamesMap(emptySections(), Collections.emptyMap());

  private final EnumMap<Section, SectionTable> tables;
  private final Map<String, RoleOverride> roleOverrides;
  private final Map<Integer, String> flagById;
  private final Map<Integer, String> flags10ByMask;
  private final Map<Integer, String> velByIndex;

  private NamesMap(
      EnumMap<Section, SectionTable> tables, Map<String, RoleOverride> roleOverrides) {
    this.tables = tables;
    this.roleOverrides = roleOverrides;
    this.flagById = buildIntIndex(Section.FLAGS, tables.get(Section.FLAGS));
    this.flags10ByMask = buildIntIndex(Section.FLAGS10_BITS, tables.get(Section.FLAGS10_BITS));
    this.velByIndex = buildIntIndex(Section.VEL, tables.get(Section.VEL));
  }

  /** Returns an empty {@link NamesMap} with no entries in any section. */
  public static NamesMap empty() {
    return EMPTY;
  }

  /**
   * Loads a {@link NamesMap} from the JSON file at {@code json}.
   *
   * <p>Missing or {@code null} sections are tolerated and treated as empty. Duplicate names within
   * a section, non-object section values, or non-string/empty entry values throw {@link
   * IllegalArgumentException}.
   */
  public static NamesMap load(Path json) throws IOException {
    Objects.requireNonNull(json, "json");
    JsonObject root = JsonParser.parseObject(json);
    EnumMap<Section, SectionTable> loaded = new EnumMap<>(Section.class);
    for (Section section : Section.values()) {
      JsonValue raw = root.get(section.jsonKey());
      if (raw == null || raw instanceof JsonNull) {
        loaded.put(section, SectionTable.EMPTY);
        continue;
      }
      if (!(raw instanceof JsonObject obj)) {
        throw new IllegalArgumentException(
            "Section \"" + section.jsonKey() + "\" must be a JSON object");
      }
      loaded.put(section, parseSection(section, obj));
    }
    Map<String, RoleOverride> overrides = parseRoleOverrides(root.get("role_overrides"));
    return new NamesMap(loaded, overrides);
  }

  /** Returns the human-readable name for {@code key} in {@code section}, or {@code null}. */
  public String name(Section section, String key) {
    Objects.requireNonNull(section, "section");
    if (key == null) {
      return null;
    }
    return tables.get(section).byKey.get(key);
  }

  /** Returns the canonical key for {@code name} in {@code section}, or {@code null}. */
  public String key(Section section, String name) {
    Objects.requireNonNull(section, "section");
    if (name == null) {
      return null;
    }
    return tables.get(section).byName.get(name);
  }

  /** Returns an unmodifiable key-to-name view for {@code section}. */
  public Map<String, String> entries(Section section) {
    Objects.requireNonNull(section, "section");
    return tables.get(section).byKey;
  }

  /** Returns the number of entries in {@code section}. */
  public int size(Section section) {
    Objects.requireNonNull(section, "section");
    return tables.get(section).byKey.size();
  }

  /** Returns {@code true} if no section or override table contains any entry. */
  public boolean isEmpty() {
    if (!roleOverrides.isEmpty()) {
      return false;
    }
    for (Section section : Section.values()) {
      if (!tables.get(section).byKey.isEmpty()) {
        return false;
      }
    }
    return true;
  }

  /** Returns the explicit {@link RoleOverride} for {@code symbol}, or {@code null}. */
  public RoleOverride roleOverride(String symbol) {
    return symbol == null ? null : roleOverrides.get(symbol);
  }

  /** Returns an unmodifiable symbol-to-override map from {@code "role_overrides"}. */
  public Map<String, RoleOverride> roleOverrides() {
    return roleOverrides;
  }

  /** Looks up a block name across {@link Section#ENTITIES}, {@link Section#PROCS}, and {@link Section#AUX}. */
  public String blockName(String symbol) {
    if (symbol == null) {
      return null;
    }
    String n = name(Section.ENTITIES, symbol);
    if (n != null) {
      return n;
    }
    n = name(Section.PROCS, symbol);
    if (n != null) {
      return n;
    }
    n = name(Section.WARPS, symbol);
    if (n != null) {
      return n;
    }
    return name(Section.AUX, symbol);
  }

  /** Looks up a block symbol across {@link Section#ENTITIES}, {@link Section#PROCS}, and {@link Section#AUX}. */
  public String blockSymbol(String name) {
    if (name == null) {
      return null;
    }
    String k = key(Section.ENTITIES, name);
    if (k != null) {
      return k;
    }
    k = key(Section.PROCS, name);
    if (k != null) {
      return k;
    }
    k = key(Section.WARPS, name);
    if (k != null) {
      return k;
    }
    return key(Section.AUX, name);
  }

  /** Returns the flag name for integer flag ID {@code id}, or {@code null} if unnamed. */
  public String flagName(int id) {
    return flagById.get(id);
  }

  /** Returns the integer flag ID for {@code name}, or {@code null} if unknown or non-numeric. */
  public Integer flagId(String name) {
    String k = key(Section.FLAGS, name);
    return k == null ? null : tryParseIntKey(k);
  }

  /** Returns the {@code flags10} bit name for {@code mask}, or {@code null} if unnamed. */
  public String flags10BitName(int mask) {
    return flags10ByMask.get(mask);
  }

  /** Returns the integer {@code flags10} bitmask for {@code name}, or {@code null} if unknown. */
  public Integer flags10BitMask(String name) {
    String k = key(Section.FLAGS10_BITS, name);
    return k == null ? null : tryParseIntKey(k);
  }

  /** Returns the velocity entry (px/frame string or curve name) for {@code index}, or {@code null}. */
  public String velName(int index) {
    return velByIndex.get(index);
  }

  /** Returns the integer velocity index for {@code name}, or {@code null} if unknown. */
  public Integer velIndex(String name) {
    String k = key(Section.VEL, name);
    return k == null ? null : tryParseIntKey(k);
  }

  private static SectionTable parseSection(Section section, JsonObject obj) {
    if (obj.isEmpty()) {
      return SectionTable.EMPTY;
    }
    Map<String, String> byKey = new LinkedHashMap<>();
    Map<String, String> byName = new LinkedHashMap<>();
    for (Map.Entry<String, JsonValue> entry : obj.entries()) {
      String k = entry.getKey();
      JsonValue v = entry.getValue();
      if (!(v instanceof JsonString str)) {
        throw new IllegalArgumentException(
            "Section \"" + section.jsonKey() + "\" key \"" + k + "\" must map to a string");
      }
      String name = str.value();
      if (name.isEmpty()) {
        throw new IllegalArgumentException(
            "Section \"" + section.jsonKey() + "\" key \"" + k + "\" maps to an empty name");
      }
      String prevKey = byName.put(name, k);
      if (prevKey != null) {
        throw new IllegalArgumentException(
            "Duplicate name \""
                + name
                + "\" in section \""
                + section.jsonKey()
                + "\" (keys \""
                + prevKey
                + "\" and \""
                + k
                + "\")");
      }
      byKey.put(k, name);
    }
    return new SectionTable(
        Collections.unmodifiableMap(byKey), Collections.unmodifiableMap(byName));
  }

  private static Map<String, RoleOverride> parseRoleOverrides(JsonValue raw) {
    if (raw == null || raw instanceof JsonNull) {
      return Collections.emptyMap();
    }
    if (!(raw instanceof JsonObject obj)) {
      throw new IllegalArgumentException("Section \"role_overrides\" must be a JSON object");
    }
    if (obj.isEmpty()) {
      return Collections.emptyMap();
    }
    Map<String, RoleOverride> out = new LinkedHashMap<>();
    for (Map.Entry<String, JsonValue> entry : obj.entries()) {
      String sym = entry.getKey();
      if (!(entry.getValue() instanceof JsonObject spec)) {
        throw new IllegalArgumentException(
            "role_overrides entry \"" + sym + "\" must be a JSON object");
      }
      String role = optionalNonEmptyString(spec, sym, "role");
      if (role == null) {
        throw new IllegalArgumentException(
            "role_overrides entry \"" + sym + "\" must define non-empty \"role\"");
      }
      String as = optionalNonEmptyString(spec, sym, "as");
      String module = optionalNonEmptyString(spec, sym, "module");
      String nativeHook = optionalNonEmptyString(spec, sym, "native");
      String refactorNote = optionalNonEmptyString(spec, sym, "refactor_note");
      List<String> touches = parseTouches(spec.get("touches"), sym);
      out.put(sym, new RoleOverride(role, as, module, nativeHook, touches, refactorNote));
    }
    return Collections.unmodifiableMap(out);
  }

  private static String optionalNonEmptyString(JsonObject spec, String sym, String field) {
    JsonValue val = spec.get(field);
    if (val == null || val instanceof JsonNull) {
      return null;
    }
    if (!(val instanceof JsonString str)) {
      throw new IllegalArgumentException(
          "role_overrides \"" + sym + "\" field \"" + field + "\" must be a string");
    }
    if (str.value().isEmpty()) {
      throw new IllegalArgumentException(
          "role_overrides \"" + sym + "\" field \"" + field + "\" must not be empty");
    }
    return str.value();
  }

  private static List<String> parseTouches(JsonValue raw, String sym) {
    if (raw == null || raw instanceof JsonNull) {
      return Collections.emptyList();
    }
    if (!(raw instanceof JsonArray arr)) {
      throw new IllegalArgumentException(
          "role_overrides \"" + sym + "\" field \"touches\" must be a JSON array");
    }
    List<String> out = new ArrayList<>(arr.size());
    for (JsonValue item : arr) {
      if (!(item instanceof JsonString str) || str.value().isEmpty()) {
        throw new IllegalArgumentException(
            "role_overrides \"" + sym + "\" field \"touches\" entries must be non-empty strings");
      }
      out.add(str.value());
    }
    return Collections.unmodifiableList(out);
  }

  private static EnumMap<Section, SectionTable> emptySections() {
    EnumMap<Section, SectionTable> map = new EnumMap<>(Section.class);
    for (Section section : Section.values()) {
      map.put(section, SectionTable.EMPTY);
    }
    return map;
  }

  private static Map<Integer, String> buildIntIndex(Section section, SectionTable table) {
    if (table.byKey.isEmpty()) {
      return Collections.emptyMap();
    }
    Map<Integer, String> out = new HashMap<>();
    for (Map.Entry<String, String> entry : table.byKey.entrySet()) {
      Integer parsed = tryParseIntKey(entry.getKey());
      if (parsed == null) {
        continue;
      }
      String prev = out.put(parsed, entry.getValue());
      if (prev != null) {
        throw new IllegalArgumentException(
            "Duplicate numeric key "
                + entry.getKey()
                + " in section \""
                + section.jsonKey()
                + "\" (names \""
                + prev
                + "\" and \""
                + entry.getValue()
                + "\")");
      }
    }
    return Collections.unmodifiableMap(out);
  }

  private static Integer tryParseIntKey(String raw) {
    if (raw == null || raw.isEmpty()) {
      return null;
    }
    String s = raw.trim();
    if (s.isEmpty()) {
      return null;
    }
    try {
      String lower = s.toLowerCase(Locale.ROOT);
      if (lower.startsWith("0x")) {
        return Integer.parseInt(lower.substring(2), 16);
      }
      if (lower.startsWith("$")) {
        return Integer.parseInt(lower.substring(1), 16);
      }
      return Integer.parseInt(s, 10);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static final class SectionTable {
    static final SectionTable EMPTY =
        new SectionTable(Collections.emptyMap(), Collections.emptyMap());

    final Map<String, String> byKey;
    final Map<String, String> byName;

    SectionTable(Map<String, String> byKey, Map<String, String> byName) {
      this.byKey = byKey;
      this.byName = byName;
    }
  }
}
