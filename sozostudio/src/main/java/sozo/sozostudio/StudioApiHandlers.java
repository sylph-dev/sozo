package sozo.sozostudio;

import static sozo.sozostudio.StudioHttpUtil.*;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import sozo.kintsugi.bps.BpsCodec;
import sozo.kintsugi.bps.BpsException;
import sozo.kintsugi.ips.IpsCodec;
import sozo.kintsugi.ips.IpsException;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;
import sozo.plugin.api.RomHeaderUtils;
import sozo.sozostudio.CorePaletteStore.PaletteData;
import sozo.sozostudio.CorePaletteStore.PaletteSummary;
import sozo.sozostudio.CoreStudioHost.PluginSnapshot;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.SozoStudioPlugin.PaletteTarget;
import sozo.sozostudio.plugin.SozoStudioPlugin.StudioTabSpec;
import sozo.sozostudio.plugin.SozoStudioPlugin.WorkspaceViewSpec;
import sozo.sozostudio.plugin.StudioSession;
import sozo.sozostudio.plugin.StudioSession.PackOutcomeSummary;

/**
 * Pure game-agnostic REST router and Sylph A/B proxy/embed handler for {@link SozoStudioServer}.
 *
 * <p>Handles Core endpoints ({@code /api/status}, {@code /api/plugin}, {@code /api/palettes/*},
 * {@code /api/pack-and-reload}, {@code /api/sylph/*}, {@code /api/sylph-b/*}, {@code
 * /embed/sylph-a/*}, {@code /embed/sylph-b/*}) and delegates all game-specific endpoints to the
 * active {@link StudioSession}.
 */
public final class StudioApiHandlers {
  private static final Duration SYLPH_CONNECT_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration SYLPH_REQUEST_TIMEOUT = Duration.ofSeconds(30);

  /**
   * Explicit allowlist of safe Sylph Web {@code /api/tool} invocations (playtest, observation,
   * screenshots, state save/reload, CGRAM memory edits, ROM hot-reload, and read-only
   * introspection).
   */
  public static final Set<String> SAFE_SYLPH_TOOLS =
      Collections.unmodifiableSet(
          new LinkedHashSet<>(
              Arrays.asList(
                  "sylph_help",
                  "sylph_prescan",
                  "sylph_rom_map",
                  "sylph_text",
                  "sylph_step",
                  "sylph_sim",
                  "sylph_plan",
                  "sylph_run_until",
                  "sylph_perf",
                  "sylph_probe",
                  "sylph_state",
                  "sylph_timetravel",
                  "sylph_observe",
                  "sylph_screenshot",
                  "sylph_audio",
                  "sylph_cpu",
                  "sylph_read",
                  "sylph_diff",
                  "sylph_kb",
                  "sylph_oam",
                  "sylph_map",
                  "sylph_assets",
                  "sylph_inspect_point",
                  "sylph_disasm",
                  "sylph_decompile",
                  "sylph_xrefs",
                  "sylph_functions",
                  "sylph_structs",
                  "sylph_mode",
                  "sylph_poke",
                  "sylph_mem",
                  "sylph_reload_rom")));

  private static final Set<String> SAFE_SYLPH_STATE_OPS =
      Set.of("list", "save", "load", "delete", "info");
  private static final Set<String> SAFE_RELOAD_MODES =
      Set.of("keep_state", "load_state", "cold_boot");
  private static final Set<String> SAFE_SWAP_SOURCES =
      Set.of("current", "base", "packed");
  private static final int MAX_ROM_NAME_LENGTH = 128;
  private static final Pattern WORKSPACE_VIEW_ID = Pattern.compile("^[a-z0-9-]+$");
  private static final String PLUGIN_URL_PREFIX = "/plugin/";
  private static final Set<String> BUILTIN_WORKSPACE_VIEWS =
      Set.of("workbench", "search", "research", "play", "palettes", "compare", "classic");
  private static final Set<String> SAFE_SYLPH_SIM_ARGS =
      Set.of(
          "from_slot",
          "candidates",
          "commit",
          "workers",
          "lean",
          "allow_rom_mismatch",
          "max_frames",
          "stop_on",
          "seed",
          "watch",
          "sample_every",
          "timeout_ms");

  private final CoreStudioHost host;
  private final CoreIdeResourceProvider ideFallback;
  private final ResearchApi research;
  private final ReplayApi replays;
  private final String sylphBaseUrl;
  private final String sylphCompareBaseUrl;
  private final String sylphPassword;
  private final HttpClient httpClient;

  private final StudioAuth auth;
  private volatile Path lastPackedRom;

  StudioApiHandlers(CoreStudioHost host, StudioAuth auth) {
    this.auth = auth;
    this.host = Objects.requireNonNull(host, "host");
    this.ideFallback = new CoreIdeResourceProvider(host.config());
    this.research = new ResearchApi(host.config(), this::callResearchTool);
    this.replays = new ReplayApi(host.config());
    this.sylphBaseUrl = normalizeBaseUrl(host.config().sylphUrl());
    this.sylphCompareBaseUrl = normalizeBaseUrl(host.config().sylphCompareUrl());
    this.sylphPassword = host.config().sylphPassword();
    if (this.sylphBaseUrl != null || this.sylphCompareBaseUrl != null) {
      this.httpClient = HttpClient.newBuilder().connectTimeout(SYLPH_CONNECT_TIMEOUT).build();
    } else {
      this.httpClient = null;
    }
  }

  private static String normalizeBaseUrl(String rawUrl) {
    if (rawUrl == null || rawUrl.isBlank()) {
      return null;
    }
    String trimmed = rawUrl.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }

  void handle(HttpExchange exchange) throws IOException {
    String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
    String rawPath = exchange.getRequestURI().getRawPath();
    if (rawPath == null) {
      sendError(exchange, 400, "Missing request path");
      return;
    }
    if (rawPath.length() > 1 && rawPath.endsWith("/")) {
      rawPath = rawPath.substring(0, rawPath.length() - 1);
    }
    String[] segs = splitPath(rawPath);
    if (segs.length < 2 || !"api".equals(segs[0])) {
      sendError(exchange, 404, "Unknown endpoint: " + rawPath);
      return;
    }

    try {
      dispatch(exchange, method, rawPath, segs);
    } catch (MethodHandledException ignored) {
      // 405 response already sent
    } catch (PayloadTooLargeException e) {
      exchange.getResponseHeaders().set("Connection", "close");
      sendError(exchange, 413, e.getMessage());
    } catch (BadRequestException e) {
      sendError(exchange, 400, e.getMessage());
    } catch (IllegalArgumentException | JsonException e) {
      sendError(exchange, 400, e.getMessage());
    } catch (IOException e) {
      sendError(exchange, 500, e.getMessage() != null ? e.getMessage() : "I/O error");
    } catch (RuntimeException e) {
      sendError(exchange, 500, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
    }
  }

  private void dispatch(HttpExchange exchange, String method, String rawPath, String[] segs)
      throws IOException {
    String root = segs[1];
    switch (root) {
      case "research" -> {
        research.handle(exchange, method, segs);
        return;
      }
      case "replays" -> {
        replays.handle(exchange, method, segs);
        return;
      }
      case "ide" -> {
        if (host.session().handleApi(exchange, method, rawPath, segs)) {
          return;
        }
        handleIdeFallback(exchange, method, rawPath, segs);
        return;
      }
      case "status" -> {
        if (segs.length == 2) {
          requireMethod(exchange, method, "GET");
          handleStatus(exchange);
          return;
        }
      }
      case "plugin" -> {
        if (segs.length == 2) {
          requireMethod(exchange, method, "GET");
          handlePlugin(exchange);
          return;
        }
      }
      case "palettes" -> {
        if (segs.length == 2) {
          requireMethod(exchange, method, "GET");
          handleListPalettes(exchange);
          return;
        }
        String palId = decodeSegment(segs[2]);
        if (segs.length == 3) {
          if ("GET".equals(method)) {
            handleGetPalette(exchange, palId);
            return;
          }
          if ("POST".equals(method)) {
            handleSavePalette(exchange, palId);
            return;
          }
          exchange.getResponseHeaders().set("Allow", "GET, POST");
          sendError(exchange, 405, "Method not allowed: " + method);
          return;
        }
        if (segs.length == 4 && "poke".equals(segs[3])) {
          requireMethod(exchange, method, "POST");
          handlePokePalette(exchange, palId);
          return;
        }
      }
      case "pack-and-reload" -> {
        if (segs.length == 2) {
          requireMethod(exchange, method, "POST");
          handlePackAndReload(exchange);
          return;
        }
      }
      case "sylph" -> {
        if (segs.length == 3 && "tool".equals(segs[2])) {
          requireMethod(exchange, method, "POST");
          handleSylphTool(exchange, sylphBaseUrl);
          return;
        }
        if (segs.length == 3 && "status".equals(segs[2])) {
          requireMethod(exchange, method, "GET");
          handleSylphStatus(exchange, sylphBaseUrl);
          return;
        }
        if (segs.length == 3 && "frame.png".equals(segs[2])) {
          requireMethod(exchange, method, "GET");
          handleSylphFrame(exchange, sylphBaseUrl);
          return;
        }
        if (segs.length == 3 && "sync-ab".equals(segs[2])) {
          requireMethod(exchange, method, "POST");
          handleSylphSyncAb(exchange);
          return;
        }
        if (segs.length == 3 && "sync-state".equals(segs[2])) {
          requireMethod(exchange, method, "POST");
          handleSylphSyncState(exchange);
          return;
        }
        if (segs.length == 4 && "rom".equals(segs[2]) && "swap".equals(segs[3])) {
          requireMethod(exchange, method, "POST");
          handleSylphRomSwap(exchange, sylphBaseUrl);
          return;
        }
      }
      case "sylph-b" -> {
        if (segs.length == 3 && "tool".equals(segs[2])) {
          requireMethod(exchange, method, "POST");
          handleSylphTool(exchange, sylphCompareBaseUrl);
          return;
        }
        if (segs.length == 3 && "status".equals(segs[2])) {
          requireMethod(exchange, method, "GET");
          handleSylphStatus(exchange, sylphCompareBaseUrl);
          return;
        }
        if (segs.length == 3 && "frame.png".equals(segs[2])) {
          requireMethod(exchange, method, "GET");
          handleSylphFrame(exchange, sylphCompareBaseUrl);
          return;
        }
        if (segs.length == 4 && "rom".equals(segs[2]) && "swap".equals(segs[3])) {
          requireMethod(exchange, method, "POST");
          handleSylphRomSwap(exchange, sylphCompareBaseUrl);
          return;
        }
      }
      default -> {
        // Delegate to active game studio plugin session below
      }
    }

    if (host.session().handleApi(exchange, method, rawPath, segs)) {
      return;
    }
    sendError(exchange, 404, "Unknown endpoint: " + rawPath);
  }

  // ------------------------------------------------------------------ IDE fallback

  private void handleIdeFallback(
      HttpExchange exchange, String method, String rawPath, String[] segs) throws IOException {
    if (segs.length == 3 && "resources".equals(segs[2])) {
      requireMethod(exchange, method, "GET");
      sendJson(exchange, 200, ideFallback.listResources());
      return;
    }
    if (segs.length == 3 && "resource".equals(segs[2])) {
      if ("GET".equals(method)) {
        String id = parseQuery(exchange.getRequestURI().getRawQuery()).get("id");
        if (id == null || id.isBlank()) {
          sendError(exchange, 400, "Missing required query parameter: id");
          return;
        }
        JsonObject detail = ideFallback.getResource(id);
        if (detail == null) {
          sendError(exchange, 404, "Resource not found: " + id);
          return;
        }
        sendJson(exchange, 200, detail);
        return;
      }
      if ("POST".equals(method)) {
        JsonObject body = parseJsonBody(exchange);
        String id = body.getOptionalString("id");
        String text = body.getOptionalString("text");
        String revision = body.getOptionalString("revision");
        CoreIdeResourceProvider.SaveResult res = ideFallback.saveResource(id, text, revision);
        if (!res.ok()) {
          JsonObject.Builder err =
              JsonObject.builder()
                  .put("error", res.error() != null ? res.error() : "Save failed")
                  .put("ok", false)
                  .put("status", res.status());
          if (res.detail() != null) {
            err.put("current", res.detail());
          }
          sendJson(exchange, res.status(), err.build());
          return;
        }
        sendJson(exchange, 200, res.detail());
        return;
      }
      exchange.getResponseHeaders().set("Allow", "GET, POST");
      sendError(exchange, 405, "Method not allowed: " + method);
      return;
    }
    if (segs.length == 3 && "map-preview".equals(segs[2])) {
      requireMethod(exchange, method, "GET");
      String id = parseQuery(exchange.getRequestURI().getRawQuery()).get("id");
      if (id == null || id.isBlank()) {
        sendError(exchange, 400, "Missing required query parameter: id");
        return;
      }
      byte[] png = ideFallback.loadMapPreview(id);
      if (png == null) {
        sendError(exchange, 404, "No map preview available for: " + id);
        return;
      }
      sendBytes(exchange, 200, "image/png", png);
      return;
    }
    if (segs.length == 3 && "map".equals(segs[2])) {
      requireMethod(exchange, method, "POST");
      sendError(exchange, 501, "Map grid editing is not supported in generic studio mode");
      return;
    }
    sendError(exchange, 404, "Unknown IDE endpoint: " + rawPath);
  }

  // ------------------------------------------------------------------ core handlers

  private void handleStatus(HttpExchange exchange) throws IOException {
    SozoStudioServer.Config cfg = host.config();
    PluginSnapshot plugin = host.gamePlugin();
    SozoStudioPlugin studioPlugin = host.studioPlugin();

    JsonObject.Builder b =
        JsonObject.builder()
            .put("build_dir", cfg.buildDir().toAbsolutePath().normalize().toString())
            .put("has_kintsugi", host.hasKintsugi())
            .put("kintsugi_dir", cfg.kintsugiDir().toAbsolutePath().normalize().toString())
            .put("maps_dir", cfg.mapsDir().toAbsolutePath().normalize().toString())
            .put("mods_dir", cfg.modsDir().toAbsolutePath().normalize().toString())
            .put("ok", true)
            .put("pack_reload_enabled", host.session().supportsPackRom() && (sylphBaseUrl != null || sylphCompareBaseUrl != null))
            .put("plugin_capabilities", JsonArray.ofStrings(plugin.enabledCapabilities()))
            .put("plugin_display_name", plugin.displayName())
            .put("plugin_id", plugin.id())
            .put("project_dir", cfg.projectDir().toAbsolutePath().normalize().toString())
            .put("safe_sylph_tools", JsonArray.ofStrings(SAFE_SYLPH_TOOLS))
            .put("sprites_dir", cfg.spritesDir().toAbsolutePath().normalize().toString())
            .put("studio_plugin", encodeStudioPlugin(studioPlugin))
            .put("sylph_compare_enabled", sylphCompareBaseUrl != null)
            .put("sylph_compare_url", nullableString(sylphCompareBaseUrl))
            .put("sylph_enabled", sylphBaseUrl != null)
            .put("sylph_password_configured", sylphPassword != null)
            .put("sylph_url", nullableString(sylphBaseUrl))
            .put("version", SozoStudioServer.VERSION);

    host.session().enrichStatus(b);
    sendJson(exchange, 200, b.build());
  }

  private void handlePlugin(HttpExchange exchange) throws IOException {
    PluginSnapshot p = host.gamePlugin();
    SozoStudioPlugin studioPlugin = host.studioPlugin();
    JsonObject caps =
        JsonObject.builder()
            .put("audio", p.audio())
            .put("map", p.map())
            .put("script", p.script())
            .put("sprite", p.sprite())
            .put("text", p.text())
            .build();
    sendJson(
        exchange,
        200,
        JsonObject.builder()
            .put("available_plugins", JsonArray.ofStrings(p.availablePlugins()))
            .put("capabilities", caps)
            .put("display_name", p.displayName())
            .put("enabled_capabilities", JsonArray.ofStrings(p.enabledCapabilities()))
            .put("id", p.id())
            .put("ok", true)
            .put("revisions", JsonArray.ofStrings(p.revisions()))
            .put("studio_plugin", encodeStudioPlugin(studioPlugin))
            .build());
  }

  private static JsonObject encodeStudioPlugin(SozoStudioPlugin sp) {
    JsonArray.Builder tabs = JsonArray.builder();
    for (StudioTabSpec t : sp.tabs()) {
      tabs.add(
          JsonObject.builder()
              .put("description", t.description())
              .put("id", t.id())
              .put("key", t.shortcutKey())
              .put("label", t.label())
              .build());
    }
    JsonArray.Builder pals = JsonArray.builder();
    for (PaletteTarget pt : sp.featuredPalettes()) {
      pals.add(
          JsonObject.builder()
              .put("default_cgram_start", pt.defaultCgramStart())
              .put("id", pt.id())
              .put("label", pt.label())
              .put("notes", pt.notes())
              .put("src_start_color", pt.srcStartColor())
              .put("sync_extra", pt.syncExtra())
              .build());
    }
    JsonArray.Builder workspaceViews = JsonArray.builder();
    List<WorkspaceViewSpec> declaredViews = sp.workspaceViews();
    if (declaredViews != null) {
      Set<String> seenViewIds = new HashSet<>();
      for (WorkspaceViewSpec view : declaredViews) {
        if (view == null) {
          continue;
        }
        String id = view.id();
        String label = view.label() != null ? view.label().trim() : "";
        String url = view.url();
        if (id == null
            || !WORKSPACE_VIEW_ID.matcher(id).matches()
            || BUILTIN_WORKSPACE_VIEWS.contains(id)
            || label.isEmpty()
            || !isSafePluginWorkspaceUrl(url)
            || !seenViewIds.add(id)) {
          continue;
        }
        String title =
            (view.title() == null || view.title().isBlank()) ? label : view.title().trim();
        workspaceViews.add(
            JsonObject.builder()
                .put("id", id)
                .put("label", label)
                .put("title", title)
                .put("url", url)
                .build());
      }
    }
    return JsonObject.builder()
        .put("brand_accent", sp.brandAccent())
        .put("budget_notes", JsonArray.ofStrings(sp.budgetNotes()))
        .put("featured_palettes", pals.build())
        .put("game_id", sp.gameId())
        .put("studio_title", sp.studioTitle())
        .put("subtitle", sp.subtitle())
        .put("tabs", tabs.build())
        .put("workspace_views", workspaceViews.build())
        .build();
  }

  private static boolean isSafePluginWorkspaceUrl(String url) {
    if (url == null
        || !url.startsWith(PLUGIN_URL_PREFIX)
        || url.length() <= PLUGIN_URL_PREFIX.length()
        || url.contains("..")
        || url.contains("//")
        || url.indexOf('\\') >= 0) {
      return false;
    }
    char first = url.charAt(PLUGIN_URL_PREFIX.length());
    if (first == '?' || first == '#') {
      return false;
    }
    for (int i = 0; i < url.length(); i++) {
      char c = url.charAt(i);
      if (Character.isWhitespace(c) || c <= 0x20 || (c >= 0x7f && c <= 0x9f)) {
        return false;
      }
    }
    return true;
  }

  // ------------------------------------------------------------------ palettes

  private void handleListPalettes(HttpExchange exchange) throws IOException {
    List<PaletteSummary> list = host.paletteStore().listPalettes();
    JsonArray.Builder arr = JsonArray.builder();
    for (PaletteSummary p : list) {
      arr.add(
          JsonObject.builder()
              .put("color_count", p.colorCount())
              .put("default_cgram_start", p.defaultCgramStart())
              .put("featured", p.featured())
              .put("id", p.id())
              .put("label", p.label())
              .put("notes", p.notes())
              .put("row_count", p.rowCount())
              .put("src_start_color", p.srcStartColor())
              .put("sync_extra", p.syncExtra())
              .build());
    }
    sendJson(
        exchange,
        200,
        JsonObject.builder().put("count", list.size()).put("palettes", arr.build()).build());
  }

  private void handleGetPalette(HttpExchange exchange, String palId) throws IOException {
    PaletteData data = host.paletteStore().loadPalette(palId);
    if (data == null) {
      sendError(exchange, 404, "Palette not found: " + palId);
      return;
    }
    sendJson(exchange, 200, encodePaletteData(data));
  }

  private void handleSavePalette(HttpExchange exchange, String palId) throws IOException {
    JsonObject body = parseJsonBody(exchange);
    JsonArray rowsArr = body.getArray("rows");
    boolean syncExtra =
        body.getOptionalBool("sync_extra", body.getOptionalBool("sync_will_cycles", false));
    List<List<Integer>> rows = parsePaletteRows(rowsArr);
    PaletteData saved = host.paletteStore().savePalette(palId, rows);
    if (saved == null) {
      sendError(exchange, 404, "Palette not found: " + palId);
      return;
    }
    host.session().afterPaletteSaved(palId, rows, syncExtra);
    sendJson(exchange, 200, encodePaletteData(saved));
  }

  private void handlePokePalette(HttpExchange exchange, String palId) throws IOException {
    JsonObject body = parseOptionalJsonBody(exchange);
    String targetSel = body != null ? body.getOptionalString("target") : null;
    String baseUrl = resolveTargetSylphUrl(targetSel);
    if (baseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Target Sylph Web server is not configured");
      return;
    }
    PaletteData diskData = host.paletteStore().loadPalette(palId);
    if (diskData == null && (body == null || body.getOptionalArray("rows") == null)) {
      sendError(exchange, 404, "Palette not found: " + palId);
      return;
    }
    List<List<Integer>> rows =
        (body != null && body.getOptionalArray("rows") != null)
            ? parsePaletteRows(body.getArray("rows"))
            : diskData.rows();
    int cgramStart =
        body != null && body.containsKey("cgram_start")
            ? body.getInt("cgram_start")
            : (diskData != null ? diskData.defaultCgramStart() : 16);
    int rowIndex = body != null && body.containsKey("row_index") ? body.getInt("row_index") : -1;

    StringBuilder hexBytes = new StringBuilder();
    int startColor = cgramStart;
    int colorCount = 0;
    if (rowIndex >= 0 && rowIndex < rows.size()) {
      startColor = cgramStart + rowIndex * 16;
      for (int c : rows.get(rowIndex)) {
        appendLe16Hex(hexBytes, c & 0x7FFF);
        colorCount++;
      }
    } else {
      for (List<Integer> r : rows) {
        for (int c : r) {
          appendLe16Hex(hexBytes, c & 0x7FFF);
          colorCount++;
        }
      }
    }
    int byteAddr = (startColor & 0xFF) * 2;
    JsonObject toolReq =
        JsonObject.builder()
            .put("tool", "sylph_poke")
            .put(
                "args",
                JsonObject.builder()
                    .put("address", byteAddr)
                    .put("hex", hexBytes.toString())
                    .put("op", "write")
                    .put("space", "cgram")
                    .build())
            .build();
    HttpResponse<byte[]> resp =
        sendSylphPost(baseUrl, "/api/tool", JsonCanonical.formatCompactBytes(toolReq));
    sendJson(
        exchange,
        resp.statusCode(),
        JsonObject.builder()
            .put("byte_addr", byteAddr)
            .put("cgram_start", startColor)
            .put("color_count", colorCount)
            .put("ok", resp.statusCode() >= 200 && resp.statusCode() < 300)
            .put("sylph_status", resp.statusCode())
            .put("target_url", baseUrl)
            .build());
  }

  private void handlePackAndReload(HttpExchange exchange) throws IOException {
    JsonObject body = parseOptionalJsonBody(exchange);
    String mode = validateReloadMode(body);
    String slot = validateReloadSlot(mode, body != null ? body.getOptionalString("slot") : null);
    boolean allowRomMismatch =
        body == null || body.getOptionalBool("allow_rom_mismatch", true);

    Optional<PackOutcomeSummary> packed = host.session().packRom(body);
    if (packed.isEmpty()) {
      sendError(exchange, 501, "Active studio plugin does not implement ROM packing");
      return;
    }
    PackOutcomeSummary pr = packed.get();
    Path normalizedOut = pr.outputRom().toAbsolutePath().normalize();
    lastPackedRom = normalizedOut;
    String outRomPath = normalizedOut.toString();
    String targetSel = body != null ? body.getOptionalString("target") : null;

    String baseUrl = resolveTargetSylphUrl(targetSel);
    boolean reloaded = false;
    int reloadStatus = 0;
    String reloadError = null;
    String reloadedRomName = null;
    String reloadedMode = mode;
    String loadedSlot = null;
    Long reloadedFrame = null;
    String stateHash = null;
    if (baseUrl != null && httpClient != null) {
      JsonObject.Builder reloadArgs =
          JsonObject.builder()
              .put("allow_rom_mismatch", allowRomMismatch)
              .put("keep_state", "keep_state".equals(mode))
              .put("mode", mode)
              .put("path", outRomPath);
      if ("load_state".equals(mode)) {
        reloadArgs.put("slot", slot);
      }
      JsonObject reloadReq =
          JsonObject.builder()
              .put("tool", "sylph_reload_rom")
              .put("args", reloadArgs.build())
              .build();
      try {
        HttpResponse<byte[]> resp =
            sendSylphPost(baseUrl, "/api/tool", JsonCanonical.formatCompactBytes(reloadReq));
        reloadStatus = resp.statusCode();
        String respText = new String(resp.body(), StandardCharsets.UTF_8);
        boolean jsonOk = true;
        try {
          JsonObject respJson = JsonParser.parse(respText).asObject();
          if (respJson.containsKey("ok") && !respJson.getBool("ok")) {
            jsonOk = false;
            reloadError = respJson.getOptionalString("error");
            if (reloadError == null) {
              reloadError = respText;
            }
          } else {
            JsonObject resObj = respJson.getOptionalObject("result");
            JsonObject meta = resObj != null ? resObj : respJson;
            reloadedRomName = meta.getOptionalString("rom_name");
            String returnedMode = meta.getOptionalString("mode");
            if (returnedMode != null && !returnedMode.isBlank()) {
              reloadedMode = returnedMode;
            }
            loadedSlot = meta.getOptionalString("loaded_slot");
            if (meta.containsKey("frame") && !(meta.get("frame") instanceof JsonNull)) {
              reloadedFrame = meta.getLong("frame");
            }
            stateHash = meta.getOptionalString("state_hash");
          }
        } catch (JsonException ignored) {
          // Non-JSON response falls back to HTTP status
        }
        reloaded = reloadStatus >= 200 && reloadStatus < 300 && jsonOk;
        if (!reloaded && reloadError == null) {
          reloadError = respText;
        }
      } catch (IOException e) {
        reloadError = e.getMessage();
      }
    }

    JsonObject.Builder out =
        JsonObject.builder()
            .put("checksum_hex", String.format(Locale.ROOT, "0x%04X", pr.checksum() & 0xFFFF))
            .put("checksum_valid", pr.checksumValid())
            .put("elapsed_ms", pr.elapsedMs())
            .put("mode", reloadedMode)
            .put("ok", true)
            .put("output_rom", outRomPath)
            .put("reload_error", nullableString(reloadError))
            .put("reload_status", reloadStatus)
            .put("reloaded", reloaded)
            .put("sha256", pr.sha256())
            .put("size_bytes", pr.sizeBytes())
            .put("target_url", nullableString(baseUrl));
    if (reloadedRomName != null) {
      out.put("rom_name", reloadedRomName);
    }
    if (loadedSlot != null) {
      out.put("loaded_slot", loadedSlot);
    }
    if (reloadedFrame != null) {
      out.put("frame", reloadedFrame);
    }
    if (stateHash != null) {
      out.put("state_hash", stateHash);
    }
    sendJson(exchange, 200, out.build());
  }

  private void handleSylphRomSwap(HttpExchange exchange, String targetBaseUrl) throws IOException {
    if (targetBaseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web proxy is disabled for this target");
      return;
    }
    String rawCt = exchange.getRequestHeaders().getFirst("Content-Type");
    String mediaType =
        rawCt == null ? "" : rawCt.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    if ("application/json".equals(mediaType)) {
      handleSylphRomSwapJson(exchange, targetBaseUrl);
      return;
    }
    if ("application/octet-stream".equals(mediaType)) {
      handleSylphRomSwapBinary(exchange, targetBaseUrl);
      return;
    }
    sendError(
        exchange,
        415,
        "Unsupported Content-Type: expected application/json or application/octet-stream");
  }

  private void handleSylphRomSwapJson(HttpExchange exchange, String targetBaseUrl)
      throws IOException {
    JsonObject body = parseOptionalJsonBody(exchange);
    if (body == null) {
      body = JsonObject.empty();
    }
    if (body.containsKey("path") || body.containsKey("file")) {
      throw new BadRequestException(
          "Client-supplied path is disallowed; use source (current, base, or packed)");
    }
    String rawSource = body.getOptionalString("source");
    String source =
        (rawSource == null) ? "current" : rawSource.trim().toLowerCase(Locale.ROOT);
    if (!SAFE_SWAP_SOURCES.contains(source)) {
      throw new BadRequestException(
          "Invalid ROM source: " + rawSource + " (expected current, base, or packed)");
    }
    String mode = validateReloadMode(body);
    String slot = validateReloadSlot(mode, body.getOptionalString("slot"));
    boolean allowRomMismatch = body.getOptionalBool("allow_rom_mismatch", true);

    Path resolvedPath = null;
    if ("base".equals(source)) {
      Path baseRom = host.config().baseRomPath();
      if (baseRom == null || !Files.isRegularFile(baseRom)) {
        throw new BadRequestException("Base ROM path is not configured or does not exist");
      }
      resolvedPath = baseRom.toAbsolutePath().normalize();
    } else if ("packed".equals(source)) {
      Path packed = lastPackedRom;
      if (packed == null) {
        packed = host.session().lastPackedRom().map(p -> p.toAbsolutePath().normalize()).orElse(null);
      }
      if (packed == null || !Files.isRegularFile(packed)) {
        throw new BadRequestException("No packed ROM is available; run Pack & Reload first");
      }
      resolvedPath = packed;
    }

    JsonObject.Builder fwd =
        JsonObject.builder()
            .put("allow_rom_mismatch", allowRomMismatch)
            .put("mode", mode);
    if (resolvedPath != null) {
      fwd.put("path", resolvedPath.toString());
    }
    if ("load_state".equals(mode)) {
      fwd.put("slot", slot);
    }

    try {
      HttpResponse<byte[]> resp =
          sendSylphPost(targetBaseUrl, "/api/rom/swap", JsonCanonical.formatCompactBytes(fwd.build()));
      String ct =
          resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
      sendBytes(exchange, resp.statusCode(), ct, resp.body());
    } catch (IOException e) {
      sendError(
          exchange, 502, "Failed to reach Sylph Web at " + targetBaseUrl + ": " + e.getMessage());
    }
  }

  private void handleSylphRomSwapBinary(HttpExchange exchange, String targetBaseUrl)
      throws IOException {
    String romName = sanitizeRomUploadName(exchange.getRequestHeaders().getFirst("X-Sylph-Rom-Name"));
    boolean isBps = romName.endsWith(".bps");
    boolean isIps = romName.endsWith(".ips");
    boolean isPatch = isBps || isIps;
    int maxUploadBytes = isPatch ? MAX_PATCH_UPLOAD_BYTES : MAX_ROM_UPLOAD_BYTES;
    // Reject declared oversized bodies before allocating or parsing.
    byte[] payload = readBodyBytesBounded(exchange, maxUploadBytes);
    String rawModeHeader = exchange.getRequestHeaders().getFirst("X-Sylph-Reload-Mode");
    String mode = validateReloadModeHeader(rawModeHeader);
    String slot = validateReloadSlot(mode, exchange.getRequestHeaders().getFirst("X-Sylph-Slot"));
    boolean allowRomMismatch =
        parseBooleanHeader(
            "X-Sylph-Allow-Rom-Mismatch",
            exchange.getRequestHeaders().getFirst("X-Sylph-Allow-Rom-Mismatch"),
            true);
    if (payload.length == 0) {
      throw new BadRequestException(isPatch ? "Empty patch upload body" : "Empty ROM upload body");
    }

    byte[] rawRom;
    String forwardedName;
    if (isPatch) {
      Path baseRom = host.config().baseRomPath();
      if (baseRom == null || !Files.isRegularFile(baseRom)) {
        throw new BadRequestException("Patch swap requires a configured base ROM (--base-rom)");
      }
      long baseSize = Files.size(baseRom);
      if (baseSize > (long) MAX_ROM_UPLOAD_BYTES + RomHeaderUtils.SMC_HEADER_BYTES) {
        throw new BadRequestException("Configured base ROM exceeds maximum supported size");
      }
      byte[] baseBytes = RomHeaderUtils.stripSmcHeader(Files.readAllBytes(baseRom));
      try {
        rawRom =
            isBps
                ? BpsCodec.apply(baseBytes, payload)
                : IpsCodec.apply(baseBytes, payload, MAX_ROM_UPLOAD_BYTES);
      } catch (BpsException e) {
        String msg = e.getMessage() != null ? e.getMessage() : "Invalid BPS patch";
        if (msg.toLowerCase(Locale.ROOT).contains("mismatch")) {
          sendError(exchange, 409, "BPS patch mismatch: " + msg);
          return;
        }
        throw new BadRequestException("Invalid BPS patch: " + msg);
      } catch (IpsException e) {
        String msg = e.getMessage() != null ? e.getMessage() : "Invalid IPS patch";
        throw new BadRequestException("Invalid IPS patch: " + msg);
      }
      if (rawRom.length > MAX_ROM_UPLOAD_BYTES) {
        throw new PayloadTooLargeException(
            "Patched ROM exceeds maximum size of " + MAX_ROM_UPLOAD_BYTES + " bytes");
      }
      forwardedName = romName.substring(0, romName.length() - 4) + ".sfc";
    } else {
      rawRom = payload;
      forwardedName = romName;
    }

    HttpRequest.Builder rb =
        HttpRequest.newBuilder(URI.create(targetBaseUrl + "/api/rom/swap"))
            .timeout(SYLPH_REQUEST_TIMEOUT)
            .header("Content-Type", "application/octet-stream")
            .header("X-Sylph-Rom-Name", forwardedName)
            .header("X-Sylph-Reload-Mode", mode)
            .header("X-Sylph-Allow-Rom-Mismatch", Boolean.toString(allowRomMismatch))
            .POST(HttpRequest.BodyPublishers.ofByteArray(rawRom));
    if ("load_state".equals(mode)) {
      rb.header("X-Sylph-Slot", slot);
    }
    if (sylphPassword != null) {
      rb.header("X-Sylph-Password", sylphPassword);
    }
    try {
      HttpResponse<byte[]> resp =
          httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
      String ct =
          resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
      sendBytes(exchange, resp.statusCode(), ct, resp.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      sendError(exchange, 502, "Sylph Web request interrupted");
    } catch (IOException e) {
      sendError(
          exchange, 502, "Failed to reach Sylph Web at " + targetBaseUrl + ": " + e.getMessage());
    }
  }

  private static String validateReloadMode(JsonObject body) {
    if (body == null || !body.containsKey("mode") || body.get("mode") instanceof JsonNull) {
      return "keep_state";
    }
    String rawMode = body.getOptionalString("mode");
    return validateReloadModeValue(rawMode);
  }

  private static String validateReloadModeHeader(String rawHeader) {
    if (rawHeader == null) {
      return "keep_state";
    }
    return validateReloadModeValue(rawHeader);
  }

  private static String validateReloadModeValue(String rawMode) {
    if (rawMode == null || rawMode.isBlank()) {
      throw new BadRequestException(
          "Invalid reload mode (expected keep_state, load_state, or cold_boot)");
    }
    String norm = rawMode.trim().toLowerCase(Locale.ROOT);
    if (!SAFE_RELOAD_MODES.contains(norm)) {
      throw new BadRequestException(
          "Invalid reload mode: " + rawMode + " (expected keep_state, load_state, or cold_boot)");
    }
    return norm;
  }

  private static String validateReloadSlot(String mode, String rawSlot) {
    if ("load_state".equals(mode)) {
      if (rawSlot == null || rawSlot.isBlank()) {
        throw new BadRequestException("Missing required slot for load_state mode");
      }
      String trimmed = rawSlot.trim();
      if (!isSafeSegment(trimmed)) {
        throw new BadRequestException(
            "Invalid named state slot (must be safe identifier without path separators): "
                + rawSlot);
      }
      return trimmed;
    }
    if (rawSlot != null && !rawSlot.isEmpty()) {
      String trimmed = rawSlot.trim();
      if (!trimmed.isEmpty() && !isSafeSegment(trimmed)) {
        throw new BadRequestException(
            "Invalid named state slot (must be safe identifier without path separators): "
                + rawSlot);
      }
      return trimmed.isEmpty() ? null : trimmed;
    }
    return null;
  }

  private static String sanitizeRomUploadName(String rawName) {
    if (rawName == null) {
      return "swapped.sfc";
    }
    String trimmed = rawName.trim();
    if (trimmed.isEmpty() || trimmed.length() > MAX_ROM_NAME_LENGTH) {
      throw new BadRequestException("Invalid X-Sylph-Rom-Name header");
    }
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if (c < 0x20 || c == 0x7F || c == '/' || c == '\\') {
        throw new BadRequestException("Invalid X-Sylph-Rom-Name header");
      }
    }
    if (trimmed.contains("..")) {
      throw new BadRequestException("Invalid X-Sylph-Rom-Name header: path traversal disallowed");
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    if (!lower.endsWith(".sfc")
        && !lower.endsWith(".smc")
        && !lower.endsWith(".bps")
        && !lower.endsWith(".ips")) {
      throw new BadRequestException("X-Sylph-Rom-Name must end with .sfc, .smc, .bps, or .ips");
    }
    String stem = trimmed.substring(0, trimmed.length() - 4);
    String ext = lower.substring(trimmed.length() - 4);
    if (stem.isEmpty()) {
      throw new BadRequestException("X-Sylph-Rom-Name must have a non-empty filename stem");
    }
    StringBuilder clean = new StringBuilder(stem.length() + 4);
    for (int i = 0; i < stem.length(); i++) {
      char c = stem.charAt(i);
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '.'
          || c == '_'
          || c == '-') {
        clean.append(c);
      } else {
        clean.append('_');
      }
    }
    String result = clean.append(ext).toString();
    if (result.contains("..") || !isSafeSegment(result)) {
      throw new BadRequestException("Invalid X-Sylph-Rom-Name header");
    }
    return result;
  }

  private static boolean parseBooleanHeader(String headerName, String raw, boolean defaultValue) {
    if (raw == null) {
      return defaultValue;
    }
    String norm = raw.trim().toLowerCase(Locale.ROOT);
    if ("true".equals(norm)) {
      return true;
    }
    if ("false".equals(norm)) {
      return false;
    }
    throw new BadRequestException("Invalid " + headerName + " header (expected true or false)");
  }

  // ------------------------------------------------------------------ sylph proxy & embed

  private void handleSylphSyncAb(HttpExchange exchange) throws IOException {
    performSylphSync(exchange, "a", "b", true, false, 2, true);
  }

  private void handleSylphSyncState(HttpExchange exchange) throws IOException {
    JsonObject body = parseOptionalJsonBody(exchange);
    if (body == null) {
      body = JsonObject.empty();
    }
    if (body.containsKey("path") || body.containsKey("file")) {
      throw new BadRequestException("Client-supplied state paths are disallowed");
    }
    String rawFrom = body.getOptionalString("from");
    if (rawFrom == null) {
      rawFrom = body.getOptionalString("source");
    }
    String from = normalizeSyncEndpoint(rawFrom == null ? "a" : rawFrom, "from");
    String rawTo = body.getOptionalString("to");
    if (rawTo == null) {
      rawTo = body.getOptionalString("target");
    }
    String to = normalizeSyncEndpoint(rawTo == null ? ("a".equals(from) ? "b" : "a") : rawTo, "to");
    if (from.equals(to)) {
      throw new BadRequestException("Sync source and target must differ");
    }
    boolean allowRomMismatch = body.getOptionalBool("allow_rom_mismatch", true);
    boolean alignPause = body.getOptionalBool("align_pause", true);
    int stepFrames = 0;
    if (body.containsKey("step_frames") && !(body.get("step_frames") instanceof JsonNull)) {
      long sf = body.getLong("step_frames");
      if (sf < 0 || sf > 8) {
        throw new BadRequestException("step_frames must be between 0 and 8");
      }
      stepFrames = (int) sf;
    }
    performSylphSync(exchange, from, to, allowRomMismatch, alignPause, stepFrames, false);
  }

  private static String normalizeSyncEndpoint(String raw, String field) {
    String norm = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    if ("a".equals(norm) || "primary".equals(norm)) {
      return "a";
    }
    if ("b".equals(norm) || "compare".equals(norm)) {
      return "b";
    }
    throw new BadRequestException("Invalid " + field + " target: " + raw + " (expected a or b)");
  }

  private void performSylphSync(
      HttpExchange exchange,
      String from,
      String to,
      boolean allowRomMismatch,
      boolean alignPause,
      int stepFrames,
      boolean legacyShape)
      throws IOException {
    if (sylphBaseUrl == null || sylphCompareBaseUrl == null || httpClient == null) {
      sendError(
          exchange,
          503,
          "A/B state sync requires both --sylph-url (A) and --sylph-compare-url (B)");
      return;
    }
    String fromUrl = "a".equals(from) ? sylphBaseUrl : sylphCompareBaseUrl;
    String toUrl = "a".equals(to) ? sylphBaseUrl : sylphCompareBaseUrl;
    String fromLabel = from.toUpperCase(Locale.ROOT);
    String toLabel = to.toUpperCase(Locale.ROOT);

    boolean pauseAligned = false;
    byte[] pausePayload = "{\"p1_mask\":0,\"running\":false}".getBytes(StandardCharsets.UTF_8);
    if (alignPause) {
      try {
        HttpResponse<byte[]> pResp = sendSylphPost(fromUrl, "/api/play/control", pausePayload);
        pauseAligned = pResp.statusCode() >= 200 && pResp.statusCode() < 300;
      } catch (IOException ignored) {
        pauseAligned = false;
      }
    }

    Path tmpState = Files.createTempFile("sozo-studio-sync-state-", ".state");
    try {
      String statePath = tmpState.toAbsolutePath().normalize().toString();
      JsonObject exportReq =
          JsonObject.builder()
              .put("tool", "sylph_state")
              .put("args", JsonObject.builder().put("op", "export").put("slot", statePath).build())
              .build();
      HttpResponse<byte[]> expResp =
          sendSylphPost(fromUrl, "/api/tool", JsonCanonical.formatCompactBytes(exportReq));
      JsonObject expJson = tryParseJsonObject(expResp.body());
      if (expResp.statusCode() < 200
          || expResp.statusCode() >= 300
          || (expJson != null
              && expJson.containsKey("ok")
              && expJson.get("ok").isBool()
              && !expJson.getBool("ok"))) {
        sendError(
            exchange,
            502,
            "Failed to export state from Sylph " + fromLabel + " (" + expResp.statusCode() + ")");
        return;
      }

      JsonObject importReq =
          JsonObject.builder()
              .put("tool", "sylph_state")
              .put(
                  "args",
                  JsonObject.builder()
                      .put("allow_rom_mismatch", allowRomMismatch)
                      .put("op", "import")
                      .put("slot", statePath)
                      .build())
              .build();
      HttpResponse<byte[]> impResp =
          sendSylphPost(toUrl, "/api/tool", JsonCanonical.formatCompactBytes(importReq));
      JsonObject impJson = tryParseJsonObject(impResp.body());
      if (impResp.statusCode() < 200
          || impResp.statusCode() >= 300
          || (impJson != null
              && impJson.containsKey("ok")
              && impJson.get("ok").isBool()
              && !impJson.getBool("ok"))) {
        sendError(
            exchange,
            502,
            "Failed to import state into Sylph " + toLabel + " (" + impResp.statusCode() + ")");
        return;
      }

      if (stepFrames > 0) {
        JsonObject stepReq =
            JsonObject.builder()
                .put("tool", "sylph_step")
                .put("args", JsonObject.builder().put("frames", stepFrames).build())
                .build();
        sendSylphPost(toUrl, "/api/tool", JsonCanonical.formatCompactBytes(stepReq));
      }

      if (alignPause) {
        try {
          HttpResponse<byte[]> pResp = sendSylphPost(toUrl, "/api/play/control", pausePayload);
          pauseAligned = pauseAligned && pResp.statusCode() >= 200 && pResp.statusCode() < 300;
        } catch (IOException ignored) {
          pauseAligned = false;
        }
      }

      if (legacyShape) {
        sendJson(
            exchange,
            200,
            JsonObject.builder()
                .put("ok", true)
                .put("sylph_a", sylphBaseUrl)
                .put("sylph_b", sylphCompareBaseUrl)
                .build());
        return;
      }

      JsonObject meta = impJson != null ? impJson.getOptionalObject("result") : null;
      if (meta == null && expJson != null) {
        meta = expJson.getOptionalObject("result");
      }
      JsonObject.Builder out =
          JsonObject.builder()
              .put("allow_rom_mismatch", allowRomMismatch)
              .put("from", from)
              .put("ok", true)
              .put("pause_aligned", pauseAligned)
              .put("to", to);
      if (meta != null) {
        if (meta.containsKey("frame") && meta.get("frame").isInt()) {
          out.put("frame", meta.getLong("frame"));
        }
        String stateHash = meta.getOptionalString("state_hash");
        if (stateHash != null) {
          out.put("state_hash", stateHash);
        }
        if (meta.containsKey("bytes") && meta.get("bytes").isInt()) {
          out.put("bytes", meta.getLong("bytes"));
        }
      }
      sendJson(exchange, 200, out.build());
    } finally {
      Files.deleteIfExists(tmpState);
    }
  }

  private static JsonObject tryParseJsonObject(byte[] body) {
    if (body == null || body.length == 0) {
      return null;
    }
    try {
      JsonValue v = JsonParser.parse(body);
      return v.isObject() ? v.asObject() : null;
    } catch (JsonException ignored) {
      return null;
    }
  }

  private JsonObject callResearchTool(String tool, JsonObject args) throws IOException {
    if (sylphBaseUrl == null) {
      throw new IOException("Sylph Web is not configured");
    }
    JsonObject request = JsonObject.builder().put("tool", tool).put("args", args).build();
    HttpResponse<byte[]> response =
        sendSylphPost(sylphBaseUrl, "/api/tool", JsonCanonical.formatCompactBytes(request));
    return ResearchApi.result(response.statusCode(), response.body());
  }

  private void handleSylphTool(HttpExchange exchange, String targetBaseUrl) throws IOException {
    if (targetBaseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web proxy is disabled for this target");
      return;
    }
    byte[] rawBody = readBodyBytes(exchange);
    if (rawBody.length == 0) {
      sendError(exchange, 400, "Empty request body");
      return;
    }
    String bodyText = new String(rawBody, StandardCharsets.UTF_8);
    String tool = extractToolName(bodyText);
    if (tool == null || tool.isBlank()) {
      sendError(exchange, 400, "Request body must be a JSON object containing string field \"tool\"");
      return;
    }
    if (!SAFE_SYLPH_TOOLS.contains(tool)) {
      sendError(exchange, 403, "Sylph tool is not in the Studio safe proxy allowlist: " + tool);
      return;
    }
    String safetyErr = validateSylphToolArgs(tool, bodyText);
    if (safetyErr != null) {
      sendError(exchange, 403, safetyErr);
      return;
    }
    try {
      HttpResponse<byte[]> resp = sendSylphPost(targetBaseUrl, "/api/tool", rawBody);
      String ct = resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
      sendBytes(exchange, resp.statusCode(), ct, resp.body());
    } catch (IOException e) {
      sendError(exchange, 502, "Failed to reach Sylph Web at " + targetBaseUrl + ": " + e.getMessage());
    }
  }

  /**
   * Enforces strict argument safety for proxied Sylph tools: {@code sylph_state} allows ONLY named
   * save/list/load/delete/info slots (no arbitrary filesystem import/export paths), and {@code
   * sylph_reload_rom} allows ONLY ROMs inside {@code buildDir} or matching {@code baseRomPath}.
   */
  private String validateSylphToolArgs(String tool, String bodyText) {
    if (!"sylph_state".equals(tool) && !"sylph_reload_rom".equals(tool) && !"sylph_sim".equals(tool)) {
      return null;
    }
    JsonObject root;
    try {
      root = JsonParser.parse(bodyText).asObject();
    } catch (JsonException e) {
      return "Invalid JSON payload for " + tool;
    }
    JsonObject args = root.getOptionalObject("args");
    if (args == null) {
      args = root.getOptionalObject("arguments");
    }
    if ("sylph_sim".equals(tool)) {
      if (args == null) {
        return null;
      }
      for (Map.Entry<String, JsonValue> entry : args.entries()) {
        String key = entry.getKey();
        if (!SAFE_SYLPH_SIM_ARGS.contains(key)) {
          return "Disallowed sylph_sim parameter via Studio proxy: " + key;
        }
      }
      if (args.containsKey("commit")) {
        JsonValue commitVal = args.get("commit");
        if (!commitVal.isString() || !"none".equalsIgnoreCase(commitVal.asString().trim())) {
          return "sylph_sim commit option is disallowed via Studio proxy (must be omitted or 'none')";
        }
      }
      return null;
    }
    if ("sylph_state".equals(tool)) {
      if (args == null) {
        return null;
      }
      String op = args.getOptionalString("op");
      if (op == null || op.isBlank()) {
        op = args.getOptionalString("action");
      }
      if (op != null && !op.isBlank()) {
        String normOp = op.trim().toLowerCase(Locale.ROOT);
        if (!SAFE_SYLPH_STATE_OPS.contains(normOp)) {
          return "Disallowed sylph_state operation via proxy: " + op
              + " (only named save/list/load/delete/info allowed)";
        }
      }
      if (args.containsKey("path") || args.containsKey("file")) {
        return "Arbitrary file path parameters are disallowed for sylph_state";
      }
      String slot = args.getOptionalString("slot");
      if (slot == null) {
        slot = args.getOptionalString("name");
      }
      if (slot != null && !slot.isEmpty() && !isSafeSegment(slot)) {
        return "Invalid named state slot (must be safe identifier without path separators): " + slot;
      }
      return null;
    }
    if ("sylph_reload_rom".equals(tool)) {
      if (args == null) {
        return null;
      }
      String rawPath = args.getOptionalString("path");
      if (rawPath != null && !rawPath.isBlank()) {
        Path requested;
        try {
          requested = Path.of(rawPath).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
          return "Invalid path for sylph_reload_rom";
        }
        Path buildDir = host.config().buildDir().toAbsolutePath().normalize();
        Path baseRom = host.config().baseRomPath();
        boolean inBuild = requested.startsWith(buildDir);
        boolean isBase = baseRom != null && requested.equals(baseRom.toAbsolutePath().normalize());
        if (!inBuild && !isBase) {
          return "sylph_reload_rom path must reside inside project build directory or match baseRomPath";
        }
      }
      String mode = "keep_state";
      if (args.containsKey("mode") && !(args.get("mode") instanceof JsonNull)) {
        String rawMode = args.getOptionalString("mode");
        if (rawMode == null || rawMode.isBlank()) {
          return "Invalid sylph_reload_rom mode (expected keep_state, load_state, or cold_boot)";
        }
        String normMode = rawMode.trim().toLowerCase(Locale.ROOT);
        if (!SAFE_RELOAD_MODES.contains(normMode)) {
          return "Invalid sylph_reload_rom mode: " + rawMode;
        }
        mode = normMode;
      }
      String slot = args.getOptionalString("slot");
      if ("load_state".equals(mode)) {
        if (slot == null || slot.isBlank() || !isSafeSegment(slot.trim())) {
          return "sylph_reload_rom mode 'load_state' requires a safe named slot";
        }
      } else if (slot != null && !slot.isEmpty() && !isSafeSegment(slot.trim())) {
        return "Invalid named state slot for sylph_reload_rom: " + slot;
      }
      return null;
    }
    return null;
  }

  private void handleSylphStatus(HttpExchange exchange, String targetBaseUrl) throws IOException {
    if (targetBaseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web proxy is disabled for this target");
      return;
    }
    proxySylphGet(exchange, targetBaseUrl, "/api/status", "application/json; charset=utf-8");
  }

  private void handleSylphFrame(HttpExchange exchange, String targetBaseUrl) throws IOException {
    if (targetBaseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web proxy is disabled for this target");
      return;
    }
    proxySylphGet(exchange, targetBaseUrl, "/frame.png", "image/png");
  }

  void handleSylphEmbed(HttpExchange exchange, boolean isCompare) throws IOException {
    String targetBaseUrl = isCompare ? sylphCompareBaseUrl : sylphBaseUrl;
    String mountPrefix = isCompare ? "/embed/sylph-b" : "/embed/sylph-a";
    if (targetBaseUrl == null || httpClient == null) {
      sendError(
          exchange,
          503,
          "Sylph " + (isCompare ? "B (compare)" : "A (primary)") + " is not configured");
      return;
    }
    String rawPath = exchange.getRequestURI().getRawPath();
    String subPath = rawPath.substring(mountPrefix.length());
    if (subPath.isEmpty()) {
      subPath = "/";
    }
    String rawQuery = exchange.getRequestURI().getRawQuery();
    String targetUri =
        targetBaseUrl + subPath + (rawQuery != null && !rawQuery.isEmpty() ? "?" + rawQuery : "");
    String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);

    HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(targetUri));
    if (sylphPassword != null) {
      rb.header("X-Sylph-Password", sylphPassword);
    }

    if (("/events".equals(subPath) || "/api/play/stream".equals(subPath)) && "GET".equals(method)) {
      HttpRequest req = rb.GET().build();
      try {
        HttpResponse<InputStream> resp =
            httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        String ct =
            resp.headers().firstValue("Content-Type").orElse("text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Content-Type", ct);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(resp.statusCode(), 0);
        try (InputStream in = resp.body(); OutputStream out = exchange.getResponseBody()) {
          byte[] buf = new byte[4096];
          int n;
          while ((n = in.read(buf)) >= 0 && auth.authenticated(exchange)) {
            out.write(buf, 0, n);
            out.flush();
          }
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (IOException ignored) {
        // Client closed SSE stream
      }
      return;
    }

    rb.timeout(SYLPH_REQUEST_TIMEOUT);
    if ("POST".equals(method)) {
      byte[] body = readBodyBytes(exchange);
      String reqCt = exchange.getRequestHeaders().getFirst("Content-Type");
      if (reqCt != null && !reqCt.isBlank()) {
        rb.header("Content-Type", reqCt);
      }
      rb.POST(HttpRequest.BodyPublishers.ofByteArray(body));
    } else {
      rb.GET();
    }

    try {
      HttpResponse<byte[]> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
      String ct = resp.headers().firstValue("Content-Type").orElse("application/octet-stream");
      byte[] outBytes = resp.body();
      if (ct.toLowerCase(Locale.ROOT).contains("text/html")) {
        String html = new String(outBytes, StandardCharsets.UTF_8);
        html = rewriteSylphEmbedHtml(html, mountPrefix);
        outBytes = html.getBytes(StandardCharsets.UTF_8);
      }
      sendBytes(exchange, resp.statusCode(), ct, outBytes);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      sendError(exchange, 502, "Sylph Web embed request interrupted");
    } catch (IOException e) {
      sendError(exchange, 502, "Failed to reach Sylph Web at " + targetBaseUrl + ": " + e.getMessage());
    }
  }

  static String rewriteSylphEmbedHtml(String html, String mountPrefix) {
    return html.replace("'/api/", "'" + mountPrefix + "/api/")
        .replace("\"/api/", "\"" + mountPrefix + "/api/")
        .replace("`/api/", "`" + mountPrefix + "/api/")
        .replace("'/events'", "'" + mountPrefix + "/events'")
        .replace("\"/events\"", "\"" + mountPrefix + "/events\"")
        .replace("'/frame.png'", "'" + mountPrefix + "/frame.png'")
        .replace("\"/frame.png\"", "\"" + mountPrefix + "/frame.png\"");
  }

  private String resolveTargetSylphUrl(String targetSel) {
    if ("b".equalsIgnoreCase(targetSel) || "compare".equalsIgnoreCase(targetSel)) {
      return sylphCompareBaseUrl != null ? sylphCompareBaseUrl : sylphBaseUrl;
    }
    if ("a".equalsIgnoreCase(targetSel) || "primary".equalsIgnoreCase(targetSel)) {
      return sylphBaseUrl;
    }
    return sylphCompareBaseUrl != null ? sylphCompareBaseUrl : sylphBaseUrl;
  }

  private HttpResponse<byte[]> sendSylphPost(String baseUrl, String path, byte[] rawBody)
      throws IOException {
    HttpRequest.Builder rb =
        HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(SYLPH_REQUEST_TIMEOUT)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody));
    if (sylphPassword != null) {
      rb.header("X-Sylph-Password", sylphPassword);
    }
    try {
      return httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Sylph Web request interrupted", e);
    }
  }

  private void proxySylphGet(
      HttpExchange exchange, String targetBaseUrl, String path, String defaultContentType)
      throws IOException {
    URI target = URI.create(targetBaseUrl + path);
    HttpRequest.Builder rb = HttpRequest.newBuilder(target).timeout(SYLPH_REQUEST_TIMEOUT).GET();
    if (sylphPassword != null) {
      rb.header("X-Sylph-Password", sylphPassword);
    }
    try {
      HttpResponse<byte[]> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
      String ct = resp.headers().firstValue("Content-Type").orElse(defaultContentType);
      sendBytes(exchange, resp.statusCode(), ct, resp.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      sendError(exchange, 502, "Sylph Web request interrupted");
    } catch (IOException e) {
      sendError(exchange, 502, "Failed to reach Sylph Web at " + targetBaseUrl + ": " + e.getMessage());
    }
  }

  private static List<List<Integer>> parsePaletteRows(JsonArray rowsArr) {
    List<List<Integer>> out = new ArrayList<>(rowsArr.size());
    for (int i = 0; i < rowsArr.size(); i++) {
      JsonArray rowArr = rowsArr.get(i).asArray();
      List<Integer> row = new ArrayList<>(rowArr.size());
      for (int j = 0; j < rowArr.size(); j++) {
        row.add(CorePaletteStore.parseBgr555Value(rowArr.get(j)));
      }
      out.add(row);
    }
    return out;
  }

  private static JsonObject encodePaletteData(PaletteData d) {
    JsonArray.Builder rows = JsonArray.builder();
    for (List<Integer> r : d.rows()) {
      JsonArray.Builder rowJson = JsonArray.builder();
      for (int c : r) {
        rowJson.add(new JsonString(String.format(Locale.ROOT, "0x%04x", c & 0x7FFF)));
      }
      rows.add(rowJson.build());
    }
    return JsonObject.builder()
        .put("color_count", d.colorCount())
        .put("default_cgram_start", d.defaultCgramStart())
        .put("id", d.id())
        .put("label", d.label())
        .put("notes", d.notes())
        .put("ok", true)
        .put("rows", rows.build())
        .put("src_start_color", d.srcStartColor())
        .put("sync_extra", d.syncExtra())
        .build();
  }

  private static void appendLe16Hex(StringBuilder sb, int v) {
    int lo = v & 0xFF;
    int hi = (v >> 8) & 0xFF;
    sb.append(String.format(Locale.ROOT, "%02X%02X", lo, hi));
  }

  static String extractToolName(String json) {
    try {
      JsonValue parsed = JsonParser.parse(json);
      if (!parsed.isObject()) {
        return null;
      }
      return parsed.asObject().getOptionalString("tool");
    } catch (JsonException ignored) {
      return scanTopLevelToolField(json);
    }
  }

  private static String scanTopLevelToolField(String s) {
    int n = s.length();
    int i = skipWs(s, 0);
    if (i >= n || s.charAt(i) != '{') {
      return null;
    }
    int depth = 0;
    boolean inString = false;
    while (i < n) {
      char c = s.charAt(i);
      if (inString) {
        if (c == '\\') {
          i += 2;
          continue;
        }
        if (c == '"') {
          inString = false;
        }
        i++;
        continue;
      }
      if (c == '{' || c == '[') {
        depth++;
        i++;
      } else if (c == '}' || c == ']') {
        depth--;
        i++;
      } else if (c == '"' && depth == 1) {
        int[] end = {0};
        String str = readJsonString(s, i, end);
        if (str == null) {
          return null;
        }
        int afterKey = skipWs(s, end[0]);
        if (afterKey < n && s.charAt(afterKey) == ':') {
          int valStart = skipWs(s, afterKey + 1);
          if ("tool".equals(str) && valStart < n && s.charAt(valStart) == '"') {
            int[] valEnd = {0};
            return readJsonString(s, valStart, valEnd);
          }
        }
        i = end[0];
      } else if (c == '"') {
        inString = true;
        i++;
      } else {
        i++;
      }
    }
    return null;
  }

  private static int skipWs(String s, int i) {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
    return i;
  }

  private static String readJsonString(String s, int start, int[] outEnd) {
    StringBuilder sb = new StringBuilder();
    int i = start + 1;
    int n = s.length();
    while (i < n) {
      char c = s.charAt(i++);
      if (c == '"') {
        outEnd[0] = i;
        return sb.toString();
      }
      if (c == '\\') {
        if (i >= n) {
          return null;
        }
        char esc = s.charAt(i++);
        switch (esc) {
          case '"', '\\', '/' -> sb.append(esc);
          case 'b' -> sb.append('\b');
          case 'f' -> sb.append('\f');
          case 'n' -> sb.append('\n');
          case 'r' -> sb.append('\r');
          case 't' -> sb.append('\t');
          case 'u' -> {
            if (i + 4 > n) {
              return null;
            }
            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
            i += 4;
          }
          default -> {
            return null;
          }
        }
      } else {
        sb.append(c);
      }
    }
    return null;
  }
}
