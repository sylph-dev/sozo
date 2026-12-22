package sozo.kintsugi.json;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Entry points for parsing strict canonical RFC 8259 JSON into immutable {@link JsonValue} trees.
 */
public final class JsonParser {
  private JsonParser() {}

  /** Parses a complete JSON value from {@code input}, rejecting BOMs and trailing garbage. */
  public static JsonValue parse(String input) {
    Objects.requireNonNull(input, "input");
    try (JsonReader reader = new JsonReader(new StringReader(input))) {
      JsonValue value = reader.readValue();
      reader.expectEnd();
      return value;
    } catch (IOException e) {
      throw new IllegalStateException("Unexpected IOException reading String", e);
    }
  }

  /**
   * Parses a complete JSON value from {@code reader}, rejecting BOMs and trailing garbage. Does not
   * close {@code reader}.
   */
  public static JsonValue parse(Reader reader) throws IOException {
    Objects.requireNonNull(reader, "reader");
    JsonReader jr = new JsonReader(reader);
    JsonValue value = jr.readValue();
    jr.expectEnd();
    return value;
  }

  /** Parses a complete JSON value from UTF-8 bytes, rejecting BOMs and malformed UTF-8 sequences. */
  public static JsonValue parse(byte[] utf8Bytes) {
    Objects.requireNonNull(utf8Bytes, "utf8Bytes");
    if (utf8Bytes.length >= 3
        && (utf8Bytes[0] & 0xFF) == 0xEF
        && (utf8Bytes[1] & 0xFF) == 0xBB
        && (utf8Bytes[2] & 0xFF) == 0xBF) {
      throw new JsonException("UTF-8 BOM (EF BB BF) is not allowed", 1, 1, 0L);
    }
    CharsetDecoder decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    String text;
    try {
      CharBuffer cb = decoder.decode(ByteBuffer.wrap(utf8Bytes));
      text = cb.toString();
    } catch (CharacterCodingException e) {
      throw new JsonException("Invalid UTF-8 byte sequence in JSON input", e);
    }
    return parse(text);
  }

  /** Reads and parses a UTF-8 JSON file from {@code path}. */
  public static JsonValue parse(Path path) throws IOException {
    Objects.requireNonNull(path, "path");
    return parse(Files.readAllBytes(path));
  }

  public static JsonObject parseObject(String input) {
    return parse(input).asObject();
  }

  public static JsonObject parseObject(Reader reader) throws IOException {
    return parse(reader).asObject();
  }

  public static JsonObject parseObject(byte[] utf8Bytes) {
    return parse(utf8Bytes).asObject();
  }

  public static JsonObject parseObject(Path path) throws IOException {
    return parse(path).asObject();
  }
}
