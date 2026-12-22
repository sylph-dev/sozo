package sozo.kintsugi.json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Immutable JSON object whose keys are unique and sorted in UTF-16 code-unit order (Java {@link
 * String#compareTo}, matching RFC 8785 §3.2.3).
 *
 * <p>Equality and hash code depend strictly on key/value pairs, not on formatting hints.
 */
public final class JsonObject implements JsonValue {
  public static final String USER_KEY_PREFIX = "user_";
  private static final JsonObject EMPTY = new JsonObject(Collections.emptyMap(), false);

  private final Map<String, JsonValue> members;
  private final boolean preferSingleLine;

  private JsonObject(Map<String, JsonValue> members, boolean preferSingleLine) {
    this.members = members;
    this.preferSingleLine = preferSingleLine;
  }

  static JsonObject fromTrustedSortedMap(TreeMap<String, JsonValue> sorted) {
    if (sorted.isEmpty()) {
      return EMPTY;
    }
    return new JsonObject(Collections.unmodifiableMap(sorted), false);
  }

  public static JsonObject empty() {
    return EMPTY;
  }

  public static Builder builder() {
    return new Builder();
  }

  public int size() {
    return members.size();
  }

  public boolean isEmpty() {
    return members.isEmpty();
  }

  public boolean containsKey(String key) {
    Objects.requireNonNull(key, "key");
    return members.containsKey(key);
  }

  /** Returns the value for {@code key}, or {@code null} if absent. */
  public JsonValue get(String key) {
    Objects.requireNonNull(key, "key");
    return members.get(key);
  }

  /** Returns the value for {@code key}, throwing {@link JsonException} if absent. */
  public JsonValue require(String key) {
    JsonValue v = get(key);
    if (v == null) {
      throw new JsonException("Missing required JSON field: \"" + key + "\"");
    }
    return v;
  }

  public String getString(String key) {
    JsonValue v = require(key);
    if (v instanceof JsonString s) {
      return s.value();
    }
    throw fieldTypeMismatch(key, "string", v);
  }

  /** Returns the string for {@code key}, or {@code null} if the value is JSON {@code null}; throws if absent. */
  public String getNullableString(String key) {
    JsonValue v = require(key);
    if (v instanceof JsonNull) {
      return null;
    }
    if (v instanceof JsonString s) {
      return s.value();
    }
    throw fieldTypeMismatch(key, "string or null", v);
  }

  /** Returns the string for {@code key}, or {@code null} if absent or JSON {@code null}. */
  public String getOptionalString(String key) {
    JsonValue v = get(key);
    if (v == null || v instanceof JsonNull) {
      return null;
    }
    if (v instanceof JsonString s) {
      return s.value();
    }
    throw fieldTypeMismatch(key, "string or null", v);
  }

  public long getLong(String key) {
    JsonValue v = require(key);
    if (v instanceof JsonInt i) {
      return i.value();
    }
    throw fieldTypeMismatch(key, "integer", v);
  }

  public long getOptionalLong(String key, long defaultValue) {
    JsonValue v = get(key);
    if (v == null || v instanceof JsonNull) {
      return defaultValue;
    }
    if (v instanceof JsonInt i) {
      return i.value();
    }
    throw fieldTypeMismatch(key, "integer", v);
  }

  public int getInt(String key) {
    JsonValue v = require(key);
    if (v instanceof JsonInt i) {
      return i.intValue();
    }
    throw fieldTypeMismatch(key, "integer", v);
  }

  public int getOptionalInt(String key, int defaultValue) {
    JsonValue v = get(key);
    if (v == null || v instanceof JsonNull) {
      return defaultValue;
    }
    if (v instanceof JsonInt i) {
      return i.intValue();
    }
    throw fieldTypeMismatch(key, "integer", v);
  }

  public boolean getBool(String key) {
    JsonValue v = require(key);
    if (v instanceof JsonBool b) {
      return b.value();
    }
    throw fieldTypeMismatch(key, "boolean", v);
  }

  public boolean getOptionalBool(String key, boolean defaultValue) {
    JsonValue v = get(key);
    if (v == null || v instanceof JsonNull) {
      return defaultValue;
    }
    if (v instanceof JsonBool b) {
      return b.value();
    }
    throw fieldTypeMismatch(key, "boolean", v);
  }

  public JsonArray getArray(String key) {
    JsonValue v = require(key);
    if (v instanceof JsonArray a) {
      return a;
    }
    throw fieldTypeMismatch(key, "array", v);
  }

  public JsonArray getOptionalArray(String key) {
    JsonValue v = get(key);
    if (v == null || v instanceof JsonNull) {
      return null;
    }
    if (v instanceof JsonArray a) {
      return a;
    }
    throw fieldTypeMismatch(key, "array or null", v);
  }

  public JsonObject getObject(String key) {
    JsonValue v = require(key);
    if (v instanceof JsonObject o) {
      return o;
    }
    throw fieldTypeMismatch(key, "object", v);
  }

  public JsonObject getOptionalObject(String key) {
    JsonValue v = get(key);
    if (v == null || v instanceof JsonNull) {
      return null;
    }
    if (v instanceof JsonObject o) {
      return o;
    }
    throw fieldTypeMismatch(key, "object or null", v);
  }

  /** Keys in canonical UTF-16 code-unit order. */
  public Set<String> keys() {
    return members.keySet();
  }

  /** Entries in canonical UTF-16 code-unit order. */
  public Set<Map.Entry<String, JsonValue>> entries() {
    return members.entrySet();
  }

  /** Unmodifiable map view in canonical UTF-16 code-unit order. */
  public Map<String, JsonValue> asMap() {
    return members;
  }

  /**
   * Throws {@link JsonException} if this object contains any key not in {@code allowedKeys}
   * (optionally permitting keys prefixed with {@link #USER_KEY_PREFIX}).
   */
  public void rejectUnknownKeys(Set<String> allowedKeys, boolean allowUserPrefix) {
    Objects.requireNonNull(allowedKeys, "allowedKeys");
    List<String> unknown = null;
    for (String k : members.keySet()) {
      if (!allowedKeys.contains(k) && !(allowUserPrefix && k.startsWith(USER_KEY_PREFIX))) {
        if (unknown == null) {
          unknown = new ArrayList<>();
        }
        unknown.add(k);
      }
    }
    if (unknown != null) {
      throw new JsonException("Unknown JSON field(s): " + unknown);
    }
  }

  /** Returns a new {@link JsonObject} containing only {@code user_*} fields from this object. */
  public JsonObject userFields() {
    TreeMap<String, JsonValue> out = new TreeMap<>();
    for (Map.Entry<String, JsonValue> e : members.entrySet()) {
      if (e.getKey().startsWith(USER_KEY_PREFIX)) {
        out.put(e.getKey(), e.getValue());
      }
    }
    return fromTrustedSortedMap(out);
  }

  /** Copies all {@code user_*} fields from this object into {@code target}. */
  public void copyUserFieldsTo(Builder target) {
    Objects.requireNonNull(target, "target");
    for (Map.Entry<String, JsonValue> e : members.entrySet()) {
      if (e.getKey().startsWith(USER_KEY_PREFIX)) {
        target.put(e.getKey(), e.getValue());
      }
    }
  }

  /** Returns {@code true} if every member value is a scalar (null, boolean, integer, or string). */
  public boolean isFlat() {
    for (JsonValue v : members.values()) {
      if (v instanceof JsonArray || v instanceof JsonObject) {
        return false;
      }
    }
    return true;
  }

  /** Returns a view sharing the same entries with the single-line pretty-print hint updated. */
  public JsonObject withSingleLine(boolean singleLine) {
    if (this.preferSingleLine == singleLine) {
      return this;
    }
    return new JsonObject(this.members, singleLine);
  }

  boolean preferSingleLine() {
    return preferSingleLine;
  }

  @Override
  public String kindName() {
    return "object";
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof JsonObject other)) {
      return false;
    }
    return members.equals(other.members);
  }

  @Override
  public int hashCode() {
    return members.hashCode();
  }

  @Override
  public String toString() {
    return JsonCanonical.formatCompact(this);
  }

  private static JsonException fieldTypeMismatch(String key, String expected, JsonValue actual) {
    return new JsonException(
        "JSON field \"" + key + "\": expected " + expected + " but found " + actual.kindName());
  }

  /** Mutable builder producing an immutable, UTF-16-sorted {@link JsonObject}. */
  public static final class Builder {
    private final TreeMap<String, JsonValue> members = new TreeMap<>();
    private boolean preferSingleLine;

    private Builder() {}

    /** Adds {@code key -> value}, rejecting {@code null} keys, lone surrogates, and duplicates. */
    public Builder put(String key, JsonValue value) {
      Objects.requireNonNull(key, "key");
      JsonString.validateScalarValues(key);
      JsonValue v = value == null ? JsonNull.INSTANCE : value;
      if (members.containsKey(key)) {
        throw new JsonException("Duplicate JSON object key: \"" + key + "\"");
      }
      members.put(key, v);
      return this;
    }

    /** Inserts or replaces {@code key -> value}. */
    public Builder putOrReplace(String key, JsonValue value) {
      Objects.requireNonNull(key, "key");
      JsonString.validateScalarValues(key);
      members.put(key, value == null ? JsonNull.INSTANCE : value);
      return this;
    }

    public Builder put(String key, String value) {
      return put(key, value == null ? JsonNull.INSTANCE : new JsonString(value));
    }

    public Builder put(String key, long value) {
      return put(key, new JsonInt(value));
    }

    public Builder put(String key, boolean value) {
      return put(key, JsonBool.of(value));
    }

    public Builder putNull(String key) {
      return put(key, JsonNull.INSTANCE);
    }

    public Builder putAll(JsonObject other) {
      Objects.requireNonNull(other, "other");
      for (Map.Entry<String, JsonValue> e : other.members.entrySet()) {
        put(e.getKey(), e.getValue());
      }
      return this;
    }

    /** Marks this object for single-line formatting under {@link JsonCanonical#format(JsonValue)}. */
    public Builder singleLine() {
      this.preferSingleLine = true;
      return this;
    }

    public Builder singleLine(boolean singleLine) {
      this.preferSingleLine = singleLine;
      return this;
    }

    public int size() {
      return members.size();
    }

    public JsonObject build() {
      if (members.isEmpty() && !preferSingleLine) {
        return EMPTY;
      }
      return new JsonObject(
          Collections.unmodifiableMap(new TreeMap<>(members)), preferSingleLine);
    }
  }
}
