package sozo.kintsugi.json;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/** Immutable JSON array. Equality and hash code depend strictly on elements, not layout hints. */
public final class JsonArray implements JsonValue, Iterable<JsonValue> {
  private static final JsonArray EMPTY = new JsonArray(Collections.emptyList(), false);

  private final List<JsonValue> elements;
  private final boolean preferSingleLine;

  private JsonArray(List<JsonValue> elements, boolean preferSingleLine) {
    this.elements = elements;
    this.preferSingleLine = preferSingleLine;
  }

  public static JsonArray empty() {
    return EMPTY;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static JsonArray of(JsonValue... values) {
    Objects.requireNonNull(values, "values");
    if (values.length == 0) {
      return EMPTY;
    }
    List<JsonValue> copy = new ArrayList<>(values.length);
    for (JsonValue v : values) {
      copy.add(v == null ? JsonNull.INSTANCE : v);
    }
    return new JsonArray(Collections.unmodifiableList(copy), false);
  }

  public static JsonArray ofStrings(Collection<String> values) {
    Objects.requireNonNull(values, "values");
    if (values.isEmpty()) {
      return EMPTY;
    }
    List<JsonValue> copy = new ArrayList<>(values.size());
    for (String s : values) {
      copy.add(s == null ? JsonNull.INSTANCE : new JsonString(s));
    }
    return new JsonArray(Collections.unmodifiableList(copy), false);
  }

  public static JsonArray ofInts(int... values) {
    Objects.requireNonNull(values, "values");
    if (values.length == 0) {
      return EMPTY;
    }
    List<JsonValue> copy = new ArrayList<>(values.length);
    for (int v : values) {
      copy.add(new JsonInt(v));
    }
    return new JsonArray(Collections.unmodifiableList(copy), false);
  }

  public static JsonArray ofLongs(long... values) {
    Objects.requireNonNull(values, "values");
    if (values.length == 0) {
      return EMPTY;
    }
    List<JsonValue> copy = new ArrayList<>(values.length);
    for (long v : values) {
      copy.add(new JsonInt(v));
    }
    return new JsonArray(Collections.unmodifiableList(copy), false);
  }

  public int size() {
    return elements.size();
  }

  public boolean isEmpty() {
    return elements.isEmpty();
  }

  public JsonValue get(int index) {
    return elements.get(index);
  }

  public List<JsonValue> elements() {
    return elements;
  }

  /** Returns all elements as an unmodifiable list of strings, throwing if any is not a string. */
  public List<String> asStringList() {
    if (elements.isEmpty()) {
      return Collections.emptyList();
    }
    List<String> out = new ArrayList<>(elements.size());
    for (int i = 0; i < elements.size(); i++) {
      out.add(elements.get(i).asString());
    }
    return Collections.unmodifiableList(out);
  }

  /** Returns {@code true} if every element is a scalar (null, boolean, integer, or string). */
  public boolean isFlat() {
    for (int i = 0; i < elements.size(); i++) {
      JsonValue v = elements.get(i);
      if (v instanceof JsonArray || v instanceof JsonObject) {
        return false;
      }
    }
    return true;
  }

  /** Returns a view sharing the same elements with the single-line pretty-print hint updated. */
  public JsonArray withSingleLine(boolean singleLine) {
    if (this.preferSingleLine == singleLine) {
      return this;
    }
    return new JsonArray(this.elements, singleLine);
  }

  boolean preferSingleLine() {
    return preferSingleLine;
  }

  @Override
  public Iterator<JsonValue> iterator() {
    return elements.iterator();
  }

  @Override
  public String kindName() {
    return "array";
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof JsonArray other)) {
      return false;
    }
    return elements.equals(other.elements);
  }

  @Override
  public int hashCode() {
    return elements.hashCode();
  }

  @Override
  public String toString() {
    return JsonCanonical.formatCompact(this);
  }

  /** Mutable builder producing an immutable {@link JsonArray}. */
  public static final class Builder {
    private final List<JsonValue> elements = new ArrayList<>();
    private boolean preferSingleLine;

    private Builder() {}

    public Builder add(JsonValue value) {
      elements.add(value == null ? JsonNull.INSTANCE : value);
      return this;
    }

    public Builder add(String value) {
      elements.add(value == null ? JsonNull.INSTANCE : new JsonString(value));
      return this;
    }

    public Builder add(long value) {
      elements.add(new JsonInt(value));
      return this;
    }

    public Builder add(boolean value) {
      elements.add(JsonBool.of(value));
      return this;
    }

    public Builder addNull() {
      elements.add(JsonNull.INSTANCE);
      return this;
    }

    public Builder addAll(Collection<? extends JsonValue> values) {
      Objects.requireNonNull(values, "values");
      for (JsonValue v : values) {
        add(v);
      }
      return this;
    }

    /** Marks this array for single-line formatting under {@link JsonCanonical#format(JsonValue)}. */
    public Builder singleLine() {
      this.preferSingleLine = true;
      return this;
    }

    public Builder singleLine(boolean singleLine) {
      this.preferSingleLine = singleLine;
      return this;
    }

    public int size() {
      return elements.size();
    }

    public JsonArray build() {
      if (elements.isEmpty() && !preferSingleLine) {
        return EMPTY;
      }
      return new JsonArray(
          Collections.unmodifiableList(new ArrayList<>(elements)), preferSingleLine);
    }
  }
}
