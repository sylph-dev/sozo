package sozo.kintsugi.json;

/**
 * Immutable canonical JSON value (integer-only RFC 8259 subset).
 */
public sealed interface JsonValue
    permits JsonNull, JsonBool, JsonInt, JsonString, JsonArray, JsonObject {

  default boolean isNull() {
    return this instanceof JsonNull;
  }

  default boolean isBool() {
    return this instanceof JsonBool;
  }

  default boolean isInt() {
    return this instanceof JsonInt;
  }

  default boolean isString() {
    return this instanceof JsonString;
  }

  default boolean isArray() {
    return this instanceof JsonArray;
  }

  default boolean isObject() {
    return this instanceof JsonObject;
  }

  default boolean asBool() {
    if (this instanceof JsonBool b) {
      return b.value();
    }
    throw typeMismatch("boolean");
  }

  default long asLong() {
    if (this instanceof JsonInt i) {
      return i.value();
    }
    throw typeMismatch("integer");
  }

  default int asInt() {
    if (this instanceof JsonInt i) {
      return i.intValue();
    }
    throw typeMismatch("integer");
  }

  default String asString() {
    if (this instanceof JsonString s) {
      return s.value();
    }
    throw typeMismatch("string");
  }

  default JsonArray asArray() {
    if (this instanceof JsonArray a) {
      return a;
    }
    throw typeMismatch("array");
  }

  default JsonObject asObject() {
    if (this instanceof JsonObject o) {
      return o;
    }
    throw typeMismatch("object");
  }

  /** Formats this value as canonical pretty-printed JSON with a trailing LF. */
  default String toCanonicalString() {
    return JsonCanonical.format(this);
  }

  /** Formats this value as compact RFC 8785-style canonical JSON without trailing newline. */
  default String toCompactString() {
    return JsonCanonical.formatCompact(this);
  }

  /** Encodes {@link #toCanonicalString()} as UTF-8 bytes without a BOM. */
  default byte[] toCanonicalBytes() {
    return JsonCanonical.formatBytes(this);
  }

  /** Human-readable JSON kind name for diagnostics. */
  String kindName();

  private JsonException typeMismatch(String expected) {
    return new JsonException("Expected JSON " + expected + " but found " + kindName());
  }
}
