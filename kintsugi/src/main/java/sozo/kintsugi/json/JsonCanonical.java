package sozo.kintsugi.json;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Canonical JSON formatting helpers conforming to Lifted Format v0 and RFC 8785 key ordering.
 *
 * <p>All object keys are emitted in UTF-16 code-unit order ({@link #compareUtf16(String, String)}).
 * Pretty canonical output uses 2-space indentation, LF line endings, and a single trailing LF;
 * compact output omits all insignificant whitespace and has no trailing newline.
 */
public final class JsonCanonical {
  private JsonCanonical() {}

  /**
   * Formats {@code value} as canonical pretty-printed JSON (2-space indent, UTF-16 sorted keys, LF,
   * trailing LF), honoring {@code singleLine()} hints attached to {@link JsonObject}/{@link
   * JsonArray} builders.
   */
  public static String format(JsonValue value) {
    return formatInternal(value, true, true, 0);
  }

  /**
   * Formats {@code value} as canonical pretty-printed JSON ignoring builder {@code singleLine()}
   * hints (only empty {@code {}} and {@code []} remain on one line). Strictly value-determined and
   * idempotent across parse/format cycles.
   */
  public static String formatPretty(JsonValue value) {
    return formatInternal(value, true, false, 0);
  }

  /**
   * Formats {@code value} as canonical pretty-printed JSON, inlining any flat (scalar-only) object
   * or array whose single-line length does not exceed {@code maxInlineWidth} characters. Strictly
   * value-determined and idempotent across parse/format cycles.
   */
  public static String format(JsonValue value, int maxInlineWidth) {
    if (maxInlineWidth < 0) {
      throw new IllegalArgumentException("maxInlineWidth must be >= 0: " + maxInlineWidth);
    }
    return formatInternal(value, true, false, maxInlineWidth);
  }

  /**
   * Formats {@code value} as compact RFC 8785-style canonical JSON (UTF-16 sorted keys, no
   * insignificant whitespace, no trailing newline). Suitable for hashing or minified bundle tables.
   */
  public static String formatCompact(JsonValue value) {
    return formatInternal(value, false, false, 0);
  }

  /** Encodes {@link #format(JsonValue)} as UTF-8 bytes without a BOM. */
  public static byte[] formatBytes(JsonValue value) {
    return format(value).getBytes(StandardCharsets.UTF_8);
  }

  /** Encodes {@link #formatCompact(JsonValue)} as UTF-8 bytes without a BOM. */
  public static byte[] formatCompactBytes(JsonValue value) {
    return formatCompact(value).getBytes(StandardCharsets.UTF_8);
  }

  /** Writes {@link #formatBytes(JsonValue)} to {@code path}, creating parent directories if needed. */
  public static void write(Path path, JsonValue value) throws IOException {
    Objects.requireNonNull(path, "path");
    Path parent = path.toAbsolutePath().normalize().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.write(path, formatBytes(value));
  }

  /**
   * Compares two JSON strings in UTF-16 code-unit order per RFC 8785 §3.2.3 (supplementary code
   * points above {@code U+FFFF} sort by their high surrogate {@code U+D800..U+DBFF}, before {@code
   * U+E000..U+FFFF}).
   */
  public static int compareUtf16(String a, String b) {
    return a.compareTo(b);
  }

  private static String formatInternal(
      JsonValue value, boolean pretty, boolean honorHints, int maxInlineWidth) {
    Objects.requireNonNull(value, "value");
    StringWriter sw = new StringWriter(128);
    try (JsonWriter jw = new JsonWriter(sw, pretty)) {
      jw.writeValue(value, honorHints, maxInlineWidth);
      if (pretty) {
        jw.trailingNewline();
      }
    } catch (IOException e) {
      throw new IllegalStateException("Unexpected IOException formatting JSON", e);
    }
    return sw.toString();
  }
}
