package sozo.sozostudio;

import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;

/** Shared HTTP/JSON/path utilities used by Sozo Studio Core and game-specific studio plugins. */
public final class StudioHttpUtil {
  public static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
  public static final int MAX_PATCH_UPLOAD_BYTES = 4 * 1024 * 1024;
  public static final int MAX_ROM_UPLOAD_BYTES = 16 * 1024 * 1024;
  private static final Pattern SAFE_SEGMENT = Pattern.compile("^[A-Za-z0-9._-]+$");

  private StudioHttpUtil() {}

  public static boolean isSafeSegment(String segment) {
    return segment != null
        && !segment.isEmpty()
        && !".".equals(segment)
        && !"..".equals(segment)
        && SAFE_SEGMENT.matcher(segment).matches();
  }

  public static void requireMethod(HttpExchange exchange, String actual, String expected)
      throws IOException {
    if (!expected.equals(actual)) {
      exchange.getResponseHeaders().set("Allow", expected);
      sendError(exchange, 405, "Method not allowed: " + actual + " (expected " + expected + ")");
      throw new MethodHandledException();
    }
  }

  public static void sendJson(HttpExchange exchange, int status, JsonValue value)
      throws IOException {
    byte[] bytes = JsonCanonical.formatCompactBytes(value);
    sendBytes(exchange, status, "application/json; charset=utf-8", bytes);
  }

  public static void sendError(HttpExchange exchange, int status, String message)
      throws IOException {
    JsonObject err =
        JsonObject.builder()
            .put("error", message != null ? message : "Error")
            .put("ok", false)
            .put("status", status)
            .build();
    sendJson(exchange, status, err);
  }

  public static void sendBytes(
      HttpExchange exchange, int status, String contentType, byte[] bytes) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", contentType);
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
      exchange.sendResponseHeaders(status, -1);
      return;
    }
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(bytes);
    }
  }

  /**
   * Sends {@code data} with {@code Accept-Ranges: bytes} and RFC 9110 single-range {@code
   * bytes=start-end} / {@code bytes=start-} / {@code bytes=-suffix} support for {@code GET} and
   * {@code HEAD} requests (useful for seekable {@code <audio>} playback).
   *
   * <p>Missing, unsupported-unit, multi-range, or syntactically invalid {@code Range} headers fall
   * back to {@code 200 OK} with the full payload; syntactically valid but unsatisfiable ranges
   * respond with {@code 416 Range Not Satisfiable} and {@code Content-Range: bytes *&#47;total}.
   */
  public static void sendBytesWithRange(HttpExchange exchange, String contentType, byte[] data)
      throws IOException {
    Objects.requireNonNull(data, "data");
    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
    String method = exchange.getRequestMethod();
    List<String> rangeHeaders = exchange.getRequestHeaders().get("Range");
    if ((!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method))
        || rangeHeaders == null
        || rangeHeaders.size() != 1) {
      sendSlice(exchange, 200, contentType, data, 0, data.length);
      return;
    }

    String raw = rangeHeaders.get(0);
    if (raw == null) {
      sendSlice(exchange, 200, contentType, data, 0, data.length);
      return;
    }
    String trimmed = raw.trim();
    if (!trimmed.regionMatches(true, 0, "bytes=", 0, 6)) {
      sendSlice(exchange, 200, contentType, data, 0, data.length);
      return;
    }
    String spec = trimmed.substring(6).trim();
    int dash = spec.indexOf('-');
    if (spec.isEmpty() || spec.indexOf(',') >= 0 || dash < 0) {
      sendSlice(exchange, 200, contentType, data, 0, data.length);
      return;
    }

    String startStr = spec.substring(0, dash).trim();
    String endStr = spec.substring(dash + 1).trim();
    int total = data.length;
    long start;
    long end;
    if (startStr.isEmpty() && endStr.isEmpty()) {
      sendSlice(exchange, 200, contentType, data, 0, total);
      return;
    } else if (startStr.isEmpty()) {
      long suffix = parseAsciiUnsignedLong(endStr);
      if (suffix < 0) {
        sendSlice(exchange, 200, contentType, data, 0, total);
        return;
      }
      if (suffix == 0 || total == 0) {
        sendRangeNotSatisfiable(exchange, total);
        return;
      }
      start = Math.max(0L, total - suffix);
      end = total - 1L;
    } else if (endStr.isEmpty()) {
      long s = parseAsciiUnsignedLong(startStr);
      if (s < 0) {
        sendSlice(exchange, 200, contentType, data, 0, total);
        return;
      }
      if (s >= total) {
        sendRangeNotSatisfiable(exchange, total);
        return;
      }
      start = s;
      end = total - 1L;
    } else {
      long s = parseAsciiUnsignedLong(startStr);
      long e = parseAsciiUnsignedLong(endStr);
      if (s < 0 || e < 0 || e < s) {
        sendSlice(exchange, 200, contentType, data, 0, total);
        return;
      }
      if (s >= total) {
        sendRangeNotSatisfiable(exchange, total);
        return;
      }
      start = s;
      end = Math.min(e, total - 1L);
    }

    exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + total);
    sendSlice(exchange, 206, contentType, data, (int) start, (int) (end - start + 1L));
  }

  private static void sendSlice(
      HttpExchange exchange, int status, String contentType, byte[] data, int offset, int length)
      throws IOException {
    exchange.getResponseHeaders().set("Content-Type", contentType);
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod()) || length == 0) {
      exchange.getResponseHeaders().set("Content-Length", Integer.toString(length));
      exchange.sendResponseHeaders(status, -1);
      return;
    }
    exchange.sendResponseHeaders(status, length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(data, offset, length);
    }
  }

  private static void sendRangeNotSatisfiable(HttpExchange exchange, int total) throws IOException {
    exchange.getResponseHeaders().set("Content-Range", "bytes */" + total);
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(416, -1);
  }

  private static long parseAsciiUnsignedLong(String s) {
    if (s.isEmpty()) {
      return -1L;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return -1L;
      }
    }
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException overflow) {
      return Long.MAX_VALUE;
    }
  }

  public static JsonObject parseJsonBody(HttpExchange exchange) throws IOException {
    byte[] bytes = readBodyBytes(exchange);
    if (bytes.length == 0) {
      throw new BadRequestException("Request body must be a JSON object");
    }
    return JsonParser.parse(bytes).asObject();
  }

  public static JsonObject parseOptionalJsonBody(HttpExchange exchange) throws IOException {
    byte[] bytes = readBodyBytes(exchange);
    if (bytes.length == 0) {
      return null;
    }
    String trimmed = new String(bytes, StandardCharsets.UTF_8).trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    return JsonParser.parse(trimmed).asObject();
  }

  public static byte[] readBodyBytes(HttpExchange exchange) throws IOException {
    try (InputStream is = exchange.getRequestBody()) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int total = 0;
      int n;
      while ((n = is.read(buf)) >= 0) {
        total += n;
        if (total > MAX_BODY_BYTES) {
          throw new BadRequestException(
              "Request body exceeds maximum size of " + MAX_BODY_BYTES + " bytes");
        }
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    }
  }

  /**
   * Reads a request body up to {@code maxBytes}, checking {@code Content-Length} up front and
   * enforcing a strict streaming cap so oversized uploads fail with {@link
   * PayloadTooLargeException} (HTTP 413).
   */
  public static byte[] readBodyBytesBounded(HttpExchange exchange, int maxBytes)
      throws IOException {
    String clHeader = exchange.getRequestHeaders().getFirst("Content-Length");
    if (clHeader != null && !clHeader.isBlank()) {
      long declared;
      try {
        declared = Long.parseLong(clHeader.trim());
      } catch (NumberFormatException e) {
        throw new BadRequestException("Invalid Content-Length header");
      }
      if (declared < 0) {
        throw new BadRequestException("Invalid Content-Length header");
      }
      if (declared > maxBytes) {
        throw new PayloadTooLargeException(
            "Request body exceeds maximum size of " + maxBytes + " bytes");
      }
    }
    try (InputStream is = exchange.getRequestBody()) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      long total = 0;
      int n;
      while ((n = is.read(buf)) >= 0) {
        total += n;
        if (total > maxBytes) {
          throw new PayloadTooLargeException(
              "Request body exceeds maximum size of " + maxBytes + " bytes");
        }
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    }
  }

  public static String[] splitPath(String rawPath) {
    String stripped = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
    if (stripped.isEmpty()) {
      return new String[0];
    }
    return stripped.split("/");
  }

  public static String decodeSegment(String raw) {
    return URLDecoder.decode(raw, StandardCharsets.UTF_8);
  }

  public static Map<String, String> parseQuery(String rawQuery) {
    if (rawQuery == null || rawQuery.isEmpty()) {
      return Collections.emptyMap();
    }
    Map<String, String> out = new LinkedHashMap<>();
    for (String pair : rawQuery.split("&")) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      if (eq < 0) {
        out.put(decodeSegment(pair), "");
      } else {
        out.put(decodeSegment(pair.substring(0, eq)), decodeSegment(pair.substring(eq + 1)));
      }
    }
    return out;
  }

  public static JsonValue nullableString(String s) {
    return s == null ? JsonNull.INSTANCE : new JsonString(s);
  }

  public static String hex8(int v) {
    return String.format(Locale.ROOT, "0x%02X", v & 0xFF);
  }

  public static String hex16(int v) {
    return String.format(Locale.ROOT, "0x%04X", v & 0xFFFF);
  }

  public static String hex24(int v) {
    return String.format(Locale.ROOT, "0x%06X", v & 0xFFFFFF);
  }

  public static final class BadRequestException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public BadRequestException(String message) {
      super(message);
    }
  }

  public static final class PayloadTooLargeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public PayloadTooLargeException(String message) {
      super(message);
    }
  }

  /** Internal control-flow exception after a 405 response has already been written. */
  public static final class MethodHandledException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}
