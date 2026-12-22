package sozo.sozostudio;

import static sozo.sozostudio.StudioHttpUtil.sendError;
import static sozo.sozostudio.StudioHttpUtil.sendJson;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ConcurrentModificationException;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;

/** Project research records and bounded, typed requests to the attached emulator. */
final class ResearchApi {
  private static final int MAX_REQUEST_BYTES = 1 << 20;
  private static final Set<String> OPERATIONS =
      Set.of("inspect", "watch", "coverage", "experiment");
  private static final Set<String> INSPECT_TOOLS =
      Set.of("sylph_read", "sylph_disasm", "sylph_xrefs", "sylph_decompile", "sylph_rom_map");
  private static final Set<String> PROBE_OPERATIONS =
      Set.of("open", "snapshot", "restore", "read", "write", "frames", "diff", "journal", "close");
  private static final Pattern JSON_TOKEN =
      Pattern.compile(
          "\"(?:[^\"\\\\]++|\\\\.)*+\"|(-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");
  private final SozoStudioServer.Config config;
  private final ResearchTools tools;
  private ResearchStore store;

  ResearchApi(SozoStudioServer.Config config, ResearchTools tools) {
    this.config = config;
    this.tools = tools;
  }

  private synchronized ResearchStore store() throws IOException {
    if (store == null) {
      store = new ResearchStore(config.projectDir(), identity(config));
    }
    return store;
  }

  static String identity(SozoStudioServer.Config config) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
    Path rom = config.baseRomPath();
    if (rom == null || Files.notExists(rom)) {
      digest.update(config.projectDir().toString().getBytes(StandardCharsets.UTF_8));
      return "project:" + HexFormat.of().formatHex(digest.digest());
    }
    long size = Files.size(rom);
    try (InputStream input = Files.newInputStream(rom)) {
      // Copier headers are not part of the ROM address space.
      if (size > 512 && size % 0x8000 == 512) {
        input.skipNBytes(512);
      }
      new DigestInputStream(input, digest).transferTo(OutputStream.nullOutputStream());
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  void handle(HttpExchange exchange, String method, String[] segments) throws IOException {
    String operation = segments.length == 2 ? "records" : segments[2];
    boolean records = segments.length == 2;
    if (!records && (segments.length != 3 || !OPERATIONS.contains(operation))) {
      sendError(exchange, 404, "Unknown research endpoint");
      return;
    }
    if (records && "GET".equals(method)) {
      sendJson(exchange, 200, store().read());
      return;
    }
    if (!"POST".equals(method)) {
      exchange.getResponseHeaders().set("Allow", records ? "GET, POST" : "POST");
      sendError(exchange, 405, "Method not allowed");
      return;
    }
    String type = exchange.getRequestHeaders().getFirst("Content-Type");
    if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
      sendError(exchange, 415, "Expected application/json");
      return;
    }
    byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
    if (bytes.length > MAX_REQUEST_BYTES) {
      sendError(exchange, 413, "Research request too large");
      return;
    }
    JsonObject request = JsonParser.parseObject(bytes);
    JsonObject response;
    try {
      if (records) {
        response = store().update(request);
      } else if ("experiment".equals(operation)) {
        response = ResearchExperiment.run(this::experimentTool, request);
      } else {
        ResearchInspect inspect = new ResearchInspect(this::inspectTool, config.baseRomPath());
        response = inspect.handle(operation, request);
      }
    } catch (ConcurrentModificationException stale) {
      sendError(exchange, 409, stale.getMessage());
      return;
    } catch (IOException failure) {
      if (records) {
        throw failure;
      }
      sendError(exchange, 503, failure.getMessage());
      return;
    }
    sendJson(exchange, 200, response);
  }

  private JsonObject experimentTool(String tool, JsonObject args) throws IOException {
    if (!"sylph_probe".equals(tool) || !PROBE_OPERATIONS.contains(args.getString("op"))) {
      throw new IllegalArgumentException("Unsupported experiment operation");
    }
    return tools.call(tool, args);
  }

  private JsonObject inspectTool(String tool, JsonObject args) throws IOException {
    if (!INSPECT_TOOLS.contains(tool)) {
      throw new IllegalArgumentException("Unsupported inspection tool: " + tool);
    }
    return tools.call(tool, args);
  }

  // The project JSON model only supports signed integers. Preserve decimal telemetry and
  // unsigned counters as exact text. Match complete strings first, including escaped quotes,
  // so the contents of disassembly, labels and notes are never rewritten.
  private static JsonObject parseEnvelope(byte[] bytes) {
    String text = new String(bytes, StandardCharsets.UTF_8);
    Matcher tokens = JSON_TOKEN.matcher(text);
    StringBuilder normalized = new StringBuilder();
    while (tokens.find()) {
      String number = tokens.group(1);
      if (number != null) {
        try {
          Long.parseLong(number);
        } catch (NumberFormatException unsupportedNumber) {
          tokens.appendReplacement(normalized, "\"$1\"");
        }
      }
    }
    return JsonParser.parseObject(tokens.appendTail(normalized).toString());
  }

  static JsonObject result(int status, byte[] bytes) throws IOException {
    try {
      JsonObject envelope = parseEnvelope(bytes);
      if (status < 200 || status >= 300 || !envelope.getBool("ok")) {
        String message = envelope.getOptionalString("error");
        throw new IOException(
            message == null ? "Sylph tool failed (HTTP " + status + ")" : message);
      }
      return envelope.getObject("result");
    } catch (JsonException e) {
      throw new IOException("Invalid Sylph response (HTTP " + status + ")", e);
    }
  }
}
