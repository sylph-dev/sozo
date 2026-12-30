package sozo.sozostudio;

import static sozo.sozostudio.StudioHttpUtil.parseQuery;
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
import java.util.LinkedHashMap;
import java.util.Map;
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
  private final CrossRegionResolver resolver;
  private ResearchStore store;
  private final Map<String, ResearchStore> regionStores = new LinkedHashMap<>();

  ResearchApi(SozoStudioServer.Config config, ResearchTools tools) {
    this(config, tools, null);
  }

  ResearchApi(SozoStudioServer.Config config, ResearchTools tools, CrossRegionResolver resolver) {
    this.config = config;
    this.tools = tools;
    this.resolver = resolver;
  }

  private synchronized ResearchStore store(String regionId) throws IOException {
    if (regionId == null || regionId.equals(config.primaryRegion())) {
      if (store == null) {
        store = new ResearchStore(config.projectDir(), identity(config));
      }
      return store;
    }
    ResearchStore existing = regionStores.get(regionId);
    if (existing == null) {
      existing = new ResearchStore(config.projectDir(), identityForRegion(config, regionId));
      regionStores.put(regionId, existing);
    }
    return existing;
  }

  static String identity(SozoStudioServer.Config config) throws IOException {
    return identityForRom(config.baseRomPath(), config.projectDir(), null);
  }

  static String identityForRegion(SozoStudioServer.Config config, String regionId)
      throws IOException {
    if (regionId == null || regionId.equals(config.primaryRegion())) {
      return identity(config);
    }
    return identityForRom(config.regionRomPath(regionId), config.projectDir(), regionId);
  }

  private static String identityForRom(Path rom, Path projectDir, String regionSuffix)
      throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
    if (rom == null || Files.notExists(rom)) {
      digest.update(projectDir.toString().getBytes(StandardCharsets.UTF_8));
      if (regionSuffix != null) {
        digest.update((byte) 0);
        digest.update(regionSuffix.getBytes(StandardCharsets.UTF_8));
      }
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
    String rawRegion = parseQuery(exchange.getRequestURI().getRawQuery()).get("region");
    String targetRegion = null;
    if (rawRegion != null && !rawRegion.isBlank()) {
      String trimmed = rawRegion.trim();
      if (!trimmed.equals(config.primaryRegion())) {
        RegionBinding.validateId(trimmed);
        boolean known =
            config.regionBinding(trimmed) != null
                || (resolver != null && resolver.hasRegion(trimmed));
        if (!known) {
          sendError(exchange, 404, "Unknown region: " + trimmed);
          return;
        }
        targetRegion = trimmed;
      }
    }
    final String selectedRegion = targetRegion;
    if (records && "GET".equals(method)) {
      sendJson(exchange, 200, store(selectedRegion).read());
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
        response = store(selectedRegion).update(request);
      } else if ("experiment".equals(operation)) {
        response =
            ResearchExperiment.run(
                (tool, args) -> experimentTool(selectedRegion, tool, args), request);
      } else {
        Path rom =
            selectedRegion == null ? config.baseRomPath() : config.regionRomPath(selectedRegion);
        ResearchInspect inspect =
            new ResearchInspect((tool, args) -> inspectTool(selectedRegion, tool, args), rom);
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

  private JsonObject experimentTool(String regionId, String tool, JsonObject args)
      throws IOException {
    if (!"sylph_probe".equals(tool) || !PROBE_OPERATIONS.contains(args.getString("op"))) {
      throw new IllegalArgumentException("Unsupported experiment operation");
    }
    return tools.call(regionId, tool, args);
  }

  private JsonObject inspectTool(String regionId, String tool, JsonObject args) throws IOException {
    if (!INSPECT_TOOLS.contains(tool)) {
      throw new IllegalArgumentException("Unsupported inspection tool: " + tool);
    }
    return tools.call(regionId, tool, args);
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
