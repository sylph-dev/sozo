package sozo.kintsugi.json;

/** Immutable JSON boolean value ({@code true} or {@code false}). */
public final class JsonBool implements JsonValue {
  public static final JsonBool TRUE = new JsonBool(true);
  public static final JsonBool FALSE = new JsonBool(false);

  private final boolean value;

  private JsonBool(boolean value) {
    this.value = value;
  }

  public static JsonBool of(boolean value) {
    return value ? TRUE : FALSE;
  }

  public boolean value() {
    return value;
  }

  @Override
  public String kindName() {
    return "boolean";
  }

  @Override
  public String toString() {
    return value ? "true" : "false";
  }
}
