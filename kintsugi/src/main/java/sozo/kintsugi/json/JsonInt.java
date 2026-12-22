package sozo.kintsugi.json;

/** Immutable signed 64-bit JSON integer value. */
public record JsonInt(long value) implements JsonValue {

  public static JsonInt of(long value) {
    return new JsonInt(value);
  }

  /** Returns {@link #value()} as a signed 32-bit {@code int}, throwing if out of range. */
  public int intValue() {
    if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
      throw new JsonException("JSON integer out of 32-bit signed range: " + value);
    }
    return (int) value;
  }

  @Override
  public String kindName() {
    return "integer";
  }

  @Override
  public String toString() {
    return Long.toString(value);
  }
}
