package sozo.kintsugi.json;

/** Singleton JSON {@code null} value. */
public final class JsonNull implements JsonValue {
  public static final JsonNull INSTANCE = new JsonNull();

  private JsonNull() {}

  @Override
  public String kindName() {
    return "null";
  }

  @Override
  public String toString() {
    return "null";
  }
}
