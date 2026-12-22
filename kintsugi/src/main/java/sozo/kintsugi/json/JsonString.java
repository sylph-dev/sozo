package sozo.kintsugi.json;

import java.util.Objects;

/** Immutable JSON string value containing only valid Unicode scalar values (no lone surrogates). */
public record JsonString(String value) implements JsonValue {

  public JsonString {
    Objects.requireNonNull(value, "value");
    validateScalarValues(value);
  }

  public static JsonString of(String value) {
    return new JsonString(value);
  }

  static void validateScalarValues(String s) {
    int n = s.length();
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= n || !Character.isLowSurrogate(s.charAt(i + 1))) {
          throw new JsonException("Unpaired high UTF-16 surrogate at index " + i);
        }
        i++;
      } else if (Character.isLowSurrogate(c)) {
        throw new JsonException("Unpaired low UTF-16 surrogate at index " + i);
      }
    }
  }

  @Override
  public String kindName() {
    return "string";
  }

  @Override
  public String toString() {
    return JsonCanonical.formatCompact(this);
  }
}
