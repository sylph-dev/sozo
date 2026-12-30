package sozo.sozostudio;

import static sozo.sozostudio.StudioHttpUtil.*;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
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
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import sozo.kintsugi.bps.BpsCodec;
import sozo.kintsugi.bps.BpsException;
import sozo.kintsugi.ips.IpsCodec;
import sozo.kintsugi.ips.IpsException;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonBool;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonInt;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;
import sozo.plugin.api.RomHeaderUtils;
import sozo.sozostudio.CorePaletteStore.PaletteData;
import sozo.sozostudio.CorePaletteStore.PaletteSummary;
import sozo.sozostudio.CoreStudioHost.PluginSnapshot;
import sozo.sozostudio.CrossRegionResolver.ByteDiff;
import sozo.sozostudio.CrossRegionResolver.DiffResult;
import sozo.sozostudio.CrossRegionResolver.MissingRegionDataException;
import sozo.sozostudio.CrossRegionResolver.RegionStatus;
import sozo.sozostudio.CrossRegionResolver.ResolvedImport;
import sozo.sozostudio.LocalizationStore.Document;
import sozo.sozostudio.LocalizationStore.ImportEntry;
import sozo.sozostudio.LocalizationStore.RegionMeta;
import sozo.sozostudio.ReloadablePluginSlot.Lease;
import sozo.sozostudio.ReloadablePluginSlot.ReloadResult;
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
                  "sylph_reload_rom",
                  "sylph_lockstep")));

  private static final int MAX_REGION_JSON_BYTES = 1 << 20;
  private static final int MAX_LOCKSTEP_JSON_BYTES = 64 * 1024;
  private static final Set<String> SAFE_LOCKSTEP_OPS =
      Set.of(
          "status",
          "regions",
          "configure",
          "step",
          "save_pair",
          "load_pair",
          "list_pairs",
          "delete_pair",
          "diff");
  private static final Set<String> SAFE_LOCKSTEP_DIFF_MODES =
      Set.of("screen", "wram", "rom", "symbols");
  private static final Set<String> LOCKSTEP_POST_KEYS =
      Set.of("enabled", "members", "offsets", "broadcast_input");
  private static final Set<String> PUT_REGION_KEYS =
      Set.of("label", "role", "expected_sha256", "size_bytes", "mapper", "notes", "capture_sha256");
  private static final Set<String> RESOLVE_IMPORTS_KEYS = Set.of("ids");
  private static final Set<String> SAFE_REGION_GET_PATHS =
      Set.of(
          "/api/status",
          "/frame.png",
          "/api/inspect",
          "/api/panels",
          "/api/plugins/logs",
          "/api/play/control",
          "/api/play/input");
  private static final Set<String> SAFE_REGION_POST_PATHS =
      Set.of("/api/cancel", "/api/panels", "/api/play/control", "/api/play/input");
  private static final Set<String> SAFE_REGION_STREAM_PATHS =
      Set.of("/events", "/api/play/stream");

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
  private final Map<String, CoreIdeResourceProvider> regionIdeProviders = new ConcurrentHashMap<>();
  private final Map<String, CorePaletteStore> regionPaletteStores = new ConcurrentHashMap<>();
  private final ResearchApi research;
  private final ReplayApi replays;
  private final String sylphBaseUrl;
  private final String sylphCompareBaseUrl;
  private final String sylphPassword;
  private final HttpClient httpClient;

  private final StudioAuth auth;
  private volatile Path lastPackedRom;

  private record SylphTarget(String baseUrl, String sylphRegion, boolean dedicated) {
    String sharedRegion() {
      return dedicated ? null : sylphRegion;
    }
  }

  StudioApiHandlers(CoreStudioHost host, StudioAuth auth) {
    this.auth = auth;
    this.host = Objects.requireNonNull(host, "host");
    this.ideFallback = new CoreIdeResourceProvider(host.config());
    ResearchTools researchTools =
        new ResearchTools() {
          @Override
          public JsonObject call(String tool, JsonObject args) throws IOException {
            return callResearchTool(null, tool, args);
          }

          @Override
          public JsonObject call(String regionId, String tool, JsonObject args)
              throws IOException {
            return callResearchTool(regionId, tool, args);
          }
        };
    this.research = new ResearchApi(host.config(), researchTools, host.crossRegionResolver());
    this.replays = new ReplayApi(host.config());
    this.sylphBaseUrl = normalizeBaseUrl(host.config().sylphUrl());
    this.sylphCompareBaseUrl = normalizeBaseUrl(host.config().sylphCompareUrl());
    this.sylphPassword = host.config().sylphPassword();
    if (this.sylphBaseUrl != null
        || this.sylphCompareBaseUrl != null
        || host.config().hasAnyRegionSylphUrl()) {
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
    } catch (SecurityException e) {
      sendError(exchange, 403, e.getMessage() != null ? e.getMessage() : "Forbidden");
    } catch (MissingRegionDataException e) {
      sendError(exchange, 404, e.getMessage());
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
      case "dev" -> {
        if (segs.length == 3 && "plugin".equals(segs[2])) {
          Optional<ReloadablePluginSlot> slot = host.pluginReloadSlot();
          if (slot.isEmpty()) {
            sendError(exchange, 404, "Plugin hot-reload is disabled");
            return;
          }
          requireMethod(exchange, method, "GET");
          handleDevPluginStatus(exchange, slot.get());
          return;
        }
        if (segs.length == 4 && "plugin".equals(segs[2]) && "reload".equals(segs[3])) {
          Optional<ReloadablePluginSlot> slot = host.pluginReloadSlot();
          if (slot.isEmpty()) {
            sendError(exchange, 404, "Plugin hot-reload is disabled");
            return;
          }
          requireMethod(exchange, method, "POST");
          handleDevPluginReload(exchange, slot.get());
          return;
        }
      }
      case "ide" -> {
        String region = parseOptionalRegionQuery(exchange);
        boolean handledByPlugin;
        try (Lease lease = host.acquirePluginLease()) {
          handledByPlugin =
              (region == null || lease.session().supportsRegionIde())
                  && lease.session().handleApi(exchange, method, rawPath, segs);
        }
        if (handledByPlugin) {
          return;
        }
        handleIdeFallback(exchange, method, rawPath, segs, region);
        return;
      }
      case "regions" -> {
        handleRegions(exchange, method, rawPath, segs);
        return;
      }
      case "sylph-region" -> {
        handleSylphRegionProxy(exchange, method, rawPath, segs);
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
        String region = parseOptionalRegionQuery(exchange);
        if (segs.length == 2) {
          requireMethod(exchange, method, "GET");
          handleListPalettes(exchange, region);
          return;
        }
        String palId = decodeSegment(segs[2]);
        if (segs.length == 3) {
          if ("GET".equals(method)) {
            handleGetPalette(exchange, palId, region);
            return;
          }
          if ("POST".equals(method)) {
            if (region != null) {
              sendError(exchange, 403, "Secondary region palettes are read-only: " + region);
              return;
            }
            handleSavePalette(exchange, palId);
            return;
          }
          exchange.getResponseHeaders().set("Allow", "GET, POST");
          sendError(exchange, 405, "Method not allowed: " + method);
          return;
        }
        if (segs.length == 4 && "poke".equals(segs[3])) {
          requireMethod(exchange, method, "POST");
          handlePokePalette(exchange, palId, region);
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
        if (segs.length == 3 && "regions".equals(segs[2])) {
          requireMethod(exchange, method, "GET");
          handleSylphRegions(exchange);
          return;
        }
        if (segs.length == 3 && "lockstep".equals(segs[2])) {
          if (!"GET".equals(method) && !"POST".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "GET, POST");
            sendError(exchange, 405, "Method not allowed: " + method);
            return;
          }
          handleSylphLockstep(exchange, method);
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

    boolean handled;
    try (Lease lease = host.acquirePluginLease()) {
      handled = lease.session().handleApi(exchange, method, rawPath, segs);
    }
    if (handled) {
      return;
    }
    sendError(exchange, 404, "Unknown endpoint: " + rawPath);
  }

  // ------------------------------------------------------------------ IDE fallback

  private void handleIdeFallback(
      HttpExchange exchange, String method, String rawPath, String[] segs, String region)
      throws IOException {
    CoreIdeResourceProvider provider = ideFallback;
    if (region != null) {
      RegionBinding binding = host.config().regionBinding(region);
      if (binding == null && !host.crossRegionResolver().hasRegion(region)) {
        sendError(exchange, 404, "Unknown region: " + region);
        return;
      }
      if (binding == null || binding.projectDir() == null || !Files.isDirectory(binding.projectDir())) {
        sendError(
            exchange, 404, "Region '" + region + "' has no bound lifted project directory");
        return;
      }
      if ("POST".equals(method)) {
        sendError(exchange, 403, "Secondary region resources are read-only: " + region);
        return;
      }
      Path projDir = binding.projectDir();
      provider =
          regionIdeProviders.computeIfAbsent(region, ignored -> CoreIdeResourceProvider.forRegion(projDir));
    }
    if (segs.length == 3 && "resources".equals(segs[2])) {
      requireMethod(exchange, method, "GET");
      sendJson(exchange, 200, provider.listResources());
      return;
    }
    if (segs.length == 3 && "resource".equals(segs[2])) {
      if ("GET".equals(method)) {
        String id = parseQuery(exchange.getRequestURI().getRawQuery()).get("id");
        if (id == null || id.isBlank()) {
          sendError(exchange, 400, "Missing required query parameter: id");
          return;
        }
        JsonObject detail = provider.getResource(id);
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
        CoreIdeResourceProvider.SaveResult res = provider.saveResource(id, text, revision);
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
      byte[] png = provider.loadMapPreview(id);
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

  private void handleDevPluginStatus(HttpExchange exchange, ReloadablePluginSlot slot)
      throws IOException {
    ReloadablePluginSlot.Status st = slot.status();
    sendJson(
        exchange,
        200,
        JsonObject.builder()
            .put("classpath_entries_count", st.classpathEntriesCount())
            .put("enabled", st.enabled())
            .put("generation", st.generation())
            .put("last_error", nullableString(st.lastError()))
            .put("last_reload_ms", st.lastReloadMs())
            .put("loaded_at", nullableString(st.loadedAt() != null ? st.loadedAt().toString() : null))
            .put("plugin_class", nullableString(st.pluginClass()))
            .put("reload_count", st.reloadCount())
            .put("watching", st.watching())
            .put("web_dir_enabled", st.webDirEnabled())
            .build());
  }

  private void handleDevPluginReload(HttpExchange exchange, ReloadablePluginSlot slot)
      throws IOException {
    ReloadResult res = slot.reload();
    if (res.ok()) {
      sendJson(
          exchange,
          200,
          JsonObject.builder()
              .put("elapsed_ms", res.elapsedMs())
              .put("generation", res.generation())
              .put("ok", true)
              .put("plugin_class", nullableString(res.pluginClass()))
              .build());
      return;
    }
    sendJson(
        exchange,
        500,
        JsonObject.builder()
            .put("error", res.error() != null ? res.error() : "Plugin reload failed")
            .put("generation", res.generation())
            .put("ok", false)
            .build());
  }

  private void handleStatus(HttpExchange exchange) throws IOException {
    SozoStudioServer.Config cfg = host.config();

    List<RegionStatus> regionStatuses;
    String regionsError = null;
    try {
      regionStatuses = host.crossRegionResolver().listRegions();
    } catch (IOException e) {
      regionsError = "localization.json could not be parsed";
      regionStatuses = host.crossRegionResolver().listRegions(true);
    }
    JsonArray.Builder regionsArr = JsonArray.builder();
    for (RegionStatus rs : regionStatuses) {
      regionsArr.add(encodeRegionStatus(rs));
    }

    JsonObject payload;
    try (Lease lease = host.acquirePluginLease()) {
      PluginSnapshot plugin = lease.gamePlugin();
      SozoStudioPlugin studioPlugin = lease.plugin();
      StudioSession session = lease.session();
      JsonObject.Builder b =
          JsonObject.builder()
              .put("build_dir", cfg.buildDir().toAbsolutePath().normalize().toString())
              .put("has_kintsugi", host.hasKintsugi())
              .put("kintsugi_dir", cfg.kintsugiDir().toAbsolutePath().normalize().toString())
              .put("maps_dir", cfg.mapsDir().toAbsolutePath().normalize().toString())
              .put("mods_dir", cfg.modsDir().toAbsolutePath().normalize().toString())
              .put("multi_region", regionStatuses.size() > 1)
              .put("ok", true)
              .put(
                  "pack_reload_enabled",
                  session.supportsPackRom() && (sylphBaseUrl != null || sylphCompareBaseUrl != null))
              .put("plugin_capabilities", JsonArray.ofStrings(plugin.enabledCapabilities()))
              .put("plugin_display_name", plugin.displayName())
              .put("plugin_id", plugin.id())
              .put("primary_region", cfg.primaryRegion())
              .put("project_dir", cfg.projectDir().toAbsolutePath().normalize().toString())
              .put("regions", regionsArr.build())
              .put("safe_sylph_tools", JsonArray.ofStrings(SAFE_SYLPH_TOOLS))
              .put("sprites_dir", cfg.spritesDir().toAbsolutePath().normalize().toString())
              .put("studio_plugin", encodeStudioPlugin(studioPlugin))
              .put("sylph_compare_enabled", sylphCompareBaseUrl != null)
              .put("sylph_compare_url", nullableString(sylphCompareBaseUrl))
              .put("sylph_enabled", sylphBaseUrl != null)
              .put("sylph_password_configured", sylphPassword != null)
              .put("sylph_url", nullableString(sylphBaseUrl))
              .put("version", SozoStudioServer.VERSION);
      if (regionsError != null) {
        b.put("regions_error", regionsError);
      }

      session.enrichStatus(b);
      payload = b.build();
    }
    sendJson(exchange, 200, payload);
  }

  private void handlePlugin(HttpExchange exchange) throws IOException {
    JsonObject payload;
    try (Lease lease = host.acquirePluginLease()) {
      PluginSnapshot p = lease.gamePlugin();
      SozoStudioPlugin studioPlugin = lease.plugin();
      JsonObject caps =
          JsonObject.builder()
              .put("audio", p.audio())
              .put("map", p.map())
              .put("script", p.script())
              .put("sprite", p.sprite())
              .put("text", p.text())
              .build();
      payload =
          JsonObject.builder()
              .put("available_plugins", JsonArray.ofStrings(p.availablePlugins()))
              .put("capabilities", caps)
              .put("display_name", p.displayName())
              .put("enabled_capabilities", JsonArray.ofStrings(p.enabledCapabilities()))
              .put("id", p.id())
              .put("ok", true)
              .put("revisions", JsonArray.ofStrings(p.revisions()))
              .put("studio_plugin", encodeStudioPlugin(studioPlugin))
              .build();
    }
    sendJson(exchange, 200, payload);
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

  private CorePaletteStore resolvePaletteStore(String region) throws IOException {
    if (region == null) {
      return host.paletteStore();
    }
    RegionBinding binding = host.config().regionBinding(region);
    if (binding == null && !host.crossRegionResolver().hasRegion(region)) {
      throw new MissingRegionDataException("Unknown region: " + region);
    }
    if (binding == null || binding.projectDir() == null || !Files.isDirectory(binding.projectDir())) {
      throw new MissingRegionDataException(
          "Region '" + region + "' has no bound lifted project directory");
    }
    Path kintsugi = binding.projectDir().resolve("ir/kintsugi");
    return regionPaletteStores.computeIfAbsent(
        region, ignored -> new CorePaletteStore(kintsugi, host::studioPlugin));
  }

  private void handleListPalettes(HttpExchange exchange, String region) throws IOException {
    CorePaletteStore store = resolvePaletteStore(region);
    List<PaletteSummary> list;
    try (Lease lease = host.acquirePluginLease()) {
      list = store.listPalettes(lease.plugin());
    }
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

  private void handleGetPalette(HttpExchange exchange, String palId, String region)
      throws IOException {
    CorePaletteStore store = resolvePaletteStore(region);
    PaletteData data;
    try (Lease lease = host.acquirePluginLease()) {
      data = store.loadPalette(palId, lease.plugin());
    }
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
    PaletteData saved;
    try (Lease lease = host.acquirePluginLease()) {
      saved = host.paletteStore().savePalette(palId, rows, lease.plugin());
      if (saved != null) {
        lease.session().afterPaletteSaved(palId, rows, syncExtra);
      }
    }
    if (saved == null) {
      sendError(exchange, 404, "Palette not found: " + palId);
      return;
    }
    sendJson(exchange, 200, encodePaletteData(saved));
  }

  private void handlePokePalette(HttpExchange exchange, String palId, String queryRegion)
      throws IOException {
    JsonObject body = parseOptionalJsonBody(exchange);
    String bodyRegion = body != null ? body.getOptionalString("region") : null;
    String region =
        (bodyRegion != null && !bodyRegion.isBlank())
            ? RegionBinding.validateId(bodyRegion.trim())
            : queryRegion;
    if (host.config().primaryRegion().equals(region)) {
      region = null;
    }
    String baseUrl;
    String sharedSylphRegion = null;
    if (region != null) {
      SylphTarget target = resolveSylphTargetForRegion(region);
      if (target == null) {
        sendError(exchange, 404, "Unknown region: " + region);
        return;
      }
      baseUrl = target.baseUrl();
      sharedSylphRegion = target.sharedRegion();
    } else {
      String targetSel = body != null ? body.getOptionalString("target") : null;
      baseUrl = resolveTargetSylphUrl(targetSel);
    }
    if (baseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Target Sylph Web server is not configured");
      return;
    }
    CorePaletteStore pokeStore = resolvePaletteStore(queryRegion);
    PaletteData diskData;
    try (Lease lease = host.acquirePluginLease()) {
      diskData = pokeStore.loadPalette(palId, lease.plugin());
    }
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
    JsonObject.Builder toolReqBuilder =
        JsonObject.builder()
            .put("tool", "sylph_poke")
            .put(
                "args",
                JsonObject.builder()
                    .put("address", byteAddr)
                    .put("hex", hexBytes.toString())
                    .put("op", "write")
                    .put("space", "cgram")
                    .build());
    String toolPath = "/api/tool";
    if (sharedSylphRegion != null) {
      toolReqBuilder.put("region", sharedSylphRegion);
      toolPath = appendQueryParam(toolPath, null, "region", sharedSylphRegion);
    }
    HttpResponse<byte[]> resp =
        sendSylphPost(baseUrl, toolPath, JsonCanonical.formatCompactBytes(toolReqBuilder.build()));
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

    Optional<PackOutcomeSummary> packed;
    try (Lease lease = host.acquirePluginLease()) {
      packed = lease.session().packRom(body);
    }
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
    handleSylphRomSwap(exchange, targetBaseUrl, null, host.config().baseRomPath());
  }

  private void handleSylphRomSwap(
      HttpExchange exchange, String targetBaseUrl, String forcedSylphRegion, Path regionBaseRom)
      throws IOException {
    if (targetBaseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web proxy is disabled for this target");
      return;
    }
    String rawCt = exchange.getRequestHeaders().getFirst("Content-Type");
    String mediaType =
        rawCt == null ? "" : rawCt.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    if ("application/json".equals(mediaType)) {
      handleSylphRomSwapJson(exchange, targetBaseUrl, forcedSylphRegion, regionBaseRom);
      return;
    }
    if ("application/octet-stream".equals(mediaType)) {
      handleSylphRomSwapBinary(exchange, targetBaseUrl, forcedSylphRegion, regionBaseRom);
      return;
    }
    sendError(
        exchange,
        415,
        "Unsupported Content-Type: expected application/json or application/octet-stream");
  }

  private void handleSylphRomSwapJson(
      HttpExchange exchange, String targetBaseUrl, String forcedSylphRegion, Path regionBaseRom)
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
      Path baseRom = regionBaseRom;
      if (baseRom == null || !Files.isRegularFile(baseRom)) {
        throw new BadRequestException("Base ROM path is not configured or does not exist");
      }
      resolvedPath = baseRom.toAbsolutePath().normalize();
    } else if ("packed".equals(source)) {
      Path packed = lastPackedRom;
      if (packed == null) {
        try (Lease lease = host.acquirePluginLease()) {
          packed =
              lease.session().lastPackedRom().map(p -> p.toAbsolutePath().normalize()).orElse(null);
        }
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

    String swapPath =
        forcedSylphRegion != null
            ? appendQueryParam("/api/rom/swap", null, "region", forcedSylphRegion)
            : "/api/rom/swap";
    try {
      HttpResponse<byte[]> resp =
          sendSylphPost(targetBaseUrl, swapPath, JsonCanonical.formatCompactBytes(fwd.build()));
      String ct =
          resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
      sendBytes(exchange, resp.statusCode(), ct, resp.body());
    } catch (IOException e) {
      sendError(
          exchange, 502, "Failed to reach Sylph Web at " + targetBaseUrl + ": " + e.getMessage());
    }
  }

  private void handleSylphRomSwapBinary(
      HttpExchange exchange, String targetBaseUrl, String forcedSylphRegion, Path regionBaseRom)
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
      Path baseRom = regionBaseRom;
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

    String swapBinPath =
        forcedSylphRegion != null
            ? appendQueryParam("/api/rom/swap", null, "region", forcedSylphRegion)
            : "/api/rom/swap";
    HttpRequest.Builder rb =
        HttpRequest.newBuilder(URI.create(targetBaseUrl + swapBinPath))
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

  private JsonObject callResearchTool(String regionId, String tool, JsonObject args)
      throws IOException {
    String baseUrl;
    String sharedRegion = null;
    if (regionId != null) {
      SylphTarget target = resolveSylphTargetForRegion(regionId);
      if (target == null) {
        throw new IOException("Unknown region: " + regionId);
      }
      baseUrl = target.baseUrl();
      sharedRegion = target.sharedRegion();
      if (baseUrl == null || httpClient == null) {
        throw new IOException("Sylph Web is not configured for region: " + regionId);
      }
    } else if (host.config().hasDedicatedSylph(host.config().primaryRegion())) {
      baseUrl = host.config().effectiveSylphUrl(host.config().primaryRegion());
    } else {
      baseUrl = sylphBaseUrl;
      if (baseUrl == null || httpClient == null) {
        throw new IOException("Sylph Web is not configured");
      }
    }
    JsonObject.Builder reqBuilder = JsonObject.builder().put("tool", tool).put("args", args);
    String path = "/api/tool";
    if (sharedRegion != null) {
      reqBuilder.put("region", sharedRegion);
      path = appendQueryParam(path, null, "region", sharedRegion);
    }
    HttpResponse<byte[]> response =
        sendSylphPost(baseUrl, path, JsonCanonical.formatCompactBytes(reqBuilder.build()));
    return ResearchApi.result(response.statusCode(), response.body());
  }

  private void handleSylphTool(HttpExchange exchange, String targetBaseUrl) throws IOException {
    handleSylphTool(exchange, targetBaseUrl, null);
  }

  private void handleSylphTool(
      HttpExchange exchange, String targetBaseUrl, String forcedSylphRegion) throws IOException {
    if (targetBaseUrl == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web proxy is disabled for this target");
      return;
    }
    byte[] rawBody = readBodyBytesBounded(exchange, MAX_BODY_BYTES);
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
    byte[] forwardBody = rawBody;
    String upstreamPath = "/api/tool";
    if (forcedSylphRegion != null) {
      JsonObject parsed;
      try {
        parsed = JsonParser.parseObject(rawBody);
      } catch (JsonException e) {
        sendError(exchange, 400, "Request body must be a valid JSON object");
        return;
      }
      JsonObject rewritten =
          JsonObject.builder()
              .putAll(parsed)
              .putOrReplace("region", new JsonString(forcedSylphRegion))
              .build();
      forwardBody = JsonCanonical.formatCompactBytes(rewritten);
      upstreamPath = appendQueryParam("/api/tool", null, "region", forcedSylphRegion);
    }
    try {
      HttpResponse<byte[]> resp = sendSylphPost(targetBaseUrl, upstreamPath, forwardBody);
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
    if (!"sylph_state".equals(tool)
        && !"sylph_reload_rom".equals(tool)
        && !"sylph_sim".equals(tool)
        && !"sylph_lockstep".equals(tool)) {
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
    if ("sylph_lockstep".equals(tool)) {
      return validateLockstepArgs(args);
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
    proxySylphEmbed(exchange, targetBaseUrl, mountPrefix, subPath, null);
  }

  void handleSylphRegionEmbed(HttpExchange exchange, String rawPath) throws IOException {
    String prefix = "/embed/sylph-region/";
    String rest = rawPath.substring(prefix.length());
    if (rest.isEmpty()) {
      sendError(exchange, 404, "Missing region ID");
      return;
    }
    int slash = rest.indexOf('/');
    String rawId = slash < 0 ? rest : rest.substring(0, slash);
    String subPath = slash < 0 ? "/" : rest.substring(slash);
    String regionId;
    try {
      regionId = RegionBinding.validateId(decodeSegment(rawId));
    } catch (IllegalArgumentException e) {
      sendError(exchange, 400, e.getMessage());
      return;
    }
    if (!isSafeUpstreamSubPath(subPath)) {
      sendError(exchange, 400, "Invalid embed subpath");
      return;
    }
    SylphTarget target;
    try {
      target = resolveSylphTargetForRegion(regionId);
    } catch (IOException e) {
      sendError(exchange, 500, "Unable to resolve region configuration");
      return;
    }
    if (target == null) {
      sendError(exchange, 404, "Unknown region: " + regionId);
      return;
    }
    if (target.baseUrl() == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web is not configured for region: " + regionId);
      return;
    }
    String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
    if ("/api/tool".equals(subPath) && "POST".equals(method)) {
      try {
        handleSylphTool(exchange, target.baseUrl(), target.sharedRegion());
      } catch (PayloadTooLargeException e) {
        exchange.getResponseHeaders().set("Connection", "close");
        sendError(exchange, 413, e.getMessage());
      } catch (BadRequestException e) {
        sendError(exchange, 400, e.getMessage());
      }
      return;
    }
    String mountPrefix = "/embed/sylph-region/" + regionId;
    proxySylphEmbed(exchange, target.baseUrl(), mountPrefix, subPath, target.sharedRegion());
  }

  private void proxySylphEmbed(
      HttpExchange exchange,
      String targetBaseUrl,
      String mountPrefix,
      String subPath,
      String forcedSylphRegion)
      throws IOException {
    String rawQuery = exchange.getRequestURI().getRawQuery();
    String targetPathAndQuery =
        forcedSylphRegion != null
            ? appendQueryParam(subPath, rawQuery, "region", forcedSylphRegion)
            : (subPath + (rawQuery != null && !rawQuery.isEmpty() ? "?" + rawQuery : ""));
    String targetUri = targetBaseUrl + targetPathAndQuery;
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
      byte[] body;
      try {
        body = readBodyBytesBounded(exchange, MAX_BODY_BYTES);
      } catch (PayloadTooLargeException e) {
        exchange.getResponseHeaders().set("Connection", "close");
        sendError(exchange, 413, e.getMessage());
        return;
      } catch (BadRequestException e) {
        sendError(exchange, 400, e.getMessage());
        return;
      }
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
        .replace("'/events?", "'" + mountPrefix + "/events?")
        .replace("\"/events?", "\"" + mountPrefix + "/events?")
        .replace("`/events", "`" + mountPrefix + "/events")
        .replace("'/frame.png'", "'" + mountPrefix + "/frame.png'")
        .replace("\"/frame.png\"", "\"" + mountPrefix + "/frame.png\"")
        .replace("'/frame.png?", "'" + mountPrefix + "/frame.png?")
        .replace("\"/frame.png?", "\"" + mountPrefix + "/frame.png?")
        .replace("`/frame.png", "`" + mountPrefix + "/frame.png");
  }

  // ------------------------------------------------------------------ multi-region API & proxy

  private String parseOptionalRegionQuery(HttpExchange exchange) {
    String raw = parseQuery(exchange.getRequestURI().getRawQuery()).get("region");
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String trimmed = raw.trim();
    if (host.config().primaryRegion().equals(trimmed)) {
      return null;
    }
    try {
      return RegionBinding.validateId(trimmed);
    } catch (IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage());
    }
  }

  private void handleRegions(HttpExchange exchange, String method, String rawPath, String[] segs)
      throws IOException {
    if (segs.length == 2) {
      requireMethod(exchange, method, "GET");
      List<RegionStatus> statuses = host.crossRegionResolver().listRegions();
      Document doc = host.localizationStore().read();
      JsonArray.Builder arr = JsonArray.builder();
      for (RegionStatus rs : statuses) {
        arr.add(encodeRegionStatus(rs));
      }
      sendJson(
          exchange,
          200,
          JsonObject.builder()
              .put("imports_count", doc.imports().size())
              .put("multi_region", statuses.size() > 1)
              .put("ok", true)
              .put("primary_region", host.config().primaryRegion())
              .put("regions", arr.build())
              .build());
      return;
    }
    if ("imports".equals(segs[2])) {
      handleRegionImports(exchange, method, rawPath, segs);
      return;
    }
    String regionId = decodeSegment(segs[2]);
    if (segs.length == 3) {
      if ("PUT".equals(method)) {
        handlePutRegion(exchange, regionId);
        return;
      }
      if ("DELETE".equals(method)) {
        handleDeleteRegion(exchange, regionId);
        return;
      }
      exchange.getResponseHeaders().set("Allow", "PUT, DELETE");
      sendError(exchange, 405, "Method not allowed: " + method);
      return;
    }
    if (segs.length == 4 && "read".equals(segs[3])) {
      requireMethod(exchange, method, "GET");
      handleReadRegionRom(exchange, regionId);
      return;
    }
    if (segs.length == 4 && "diff".equals(segs[3])) {
      requireMethod(exchange, method, "GET");
      handleDiffRegionRom(exchange, regionId);
      return;
    }
    sendError(exchange, 404, "Unknown regions endpoint: " + rawPath);
  }

  private void handlePutRegion(HttpExchange exchange, String rawRegionId) throws IOException {
    String id = RegionBinding.validateId(rawRegionId);
    JsonObject body = parseBoundedJsonObject(exchange, MAX_REGION_JSON_BYTES);
    body.rejectUnknownKeys(PUT_REGION_KEYS, false);

    Document curDoc = host.localizationStore().read();
    RegionMeta existing = curDoc.region(id).orElse(null);
    boolean isPrimary = id.equals(host.config().primaryRegion());

    String label =
        body.containsKey("label")
            ? body.getOptionalString("label")
            : (existing != null ? existing.label() : id.toUpperCase(Locale.ROOT));
    String role =
        body.containsKey("role")
            ? body.getOptionalString("role")
            : (existing != null ? existing.role() : (isPrimary ? "primary" : "reference"));
    String expectedSha =
        body.containsKey("expected_sha256")
            ? body.getOptionalString("expected_sha256")
            : (existing != null ? existing.expectedSha256() : null);
    Long sizeBytes;
    if (body.containsKey("size_bytes")) {
      JsonValue sv = body.get("size_bytes");
      sizeBytes = (sv instanceof JsonNull) ? null : body.getLong("size_bytes");
    } else {
      sizeBytes = existing != null ? existing.sizeBytes() : null;
    }
    String mapper =
        body.containsKey("mapper")
            ? body.getOptionalString("mapper")
            : (existing != null ? existing.mapper() : null);
    String notes =
        body.containsKey("notes")
            ? body.getOptionalString("notes")
            : (existing != null ? existing.notes() : null);

    boolean captureSha = body.getOptionalBool("capture_sha256", false);
    if (captureSha) {
      Optional<RegionStatus> current = host.crossRegionResolver().regionStatus(id);
      if (current.isEmpty() || !current.get().romLoaded()) {
        sendError(exchange, 400, "No local ROM is loaded for region: " + id);
        return;
      }
      RegionStatus rs = current.get();
      expectedSha = rs.romSha256();
      sizeBytes = rs.sizeBytes();
      if (rs.mapper() != null) {
        mapper = rs.mapper();
      }
    }

    RegionMeta updated = new RegionMeta(id, label, role, expectedSha, sizeBytes, mapper, notes);
    host.localizationStore().putRegion(updated);
    RegionStatus status = host.crossRegionResolver().regionStatus(id).orElseThrow();
    sendJson(
        exchange,
        200,
        JsonObject.builder().put("ok", true).put("region", encodeRegionStatus(status)).build());
  }

  private void handleDeleteRegion(HttpExchange exchange, String rawRegionId) throws IOException {
    String id = RegionBinding.validateId(rawRegionId);
    boolean removed = host.localizationStore().deleteRegion(id, host.config().primaryRegion());
    if (!removed) {
      sendError(exchange, 404, "Declared region not found: " + id);
      return;
    }
    sendJson(exchange, 200, JsonObject.builder().put("deleted", id).put("ok", true).build());
  }

  private void handleReadRegionRom(HttpExchange exchange, String rawRegionId) throws IOException {
    String id = RegionBinding.validateId(rawRegionId);
    Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
    long offset = LocalizationStore.parseUnsignedLong(q.get("offset"), "offset");
    long lenLong = LocalizationStore.parseUnsignedLong(q.get("length"), "length");
    if (lenLong < 1 || lenLong > CrossRegionResolver.MAX_API_READ_BYTES) {
      throw new BadRequestException(
          "length must be between 1 and " + CrossRegionResolver.MAX_API_READ_BYTES);
    }
    int length = (int) lenLong;
    byte[] slice = host.crossRegionResolver().readRomSlice(id, offset, length);
    sendJson(
        exchange,
        200,
        JsonObject.builder()
            .put("base64", Base64.getEncoder().encodeToString(slice))
            .put("hex", Hashes.toHexLower(slice))
            .put("length", slice.length)
            .put("offset", offset)
            .put("offset_hex", formatOffsetHex(offset))
            .put("ok", true)
            .put("region", id)
            .put("sha256", Hashes.sha256Hex(slice))
            .build());
  }

  private void handleDiffRegionRom(HttpExchange exchange, String rawRegionId) throws IOException {
    String id = RegionBinding.validateId(rawRegionId);
    Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
    String otherRaw = q.get("other");
    if (otherRaw == null || otherRaw.isBlank()) {
      throw new BadRequestException("Missing required query parameter: other");
    }
    String other = RegionBinding.validateId(otherRaw.trim());
    long offset = LocalizationStore.parseUnsignedLong(q.get("offset"), "offset");
    String otherOffRaw = q.get("other_offset");
    long otherOffset =
        (otherOffRaw == null || otherOffRaw.isBlank())
            ? offset
            : LocalizationStore.parseUnsignedLong(otherOffRaw, "other_offset");
    long lenLong = LocalizationStore.parseUnsignedLong(q.get("length"), "length");
    if (lenLong < 1 || lenLong > CrossRegionResolver.MAX_API_READ_BYTES) {
      throw new BadRequestException(
          "length must be between 1 and " + CrossRegionResolver.MAX_API_READ_BYTES);
    }
    int limit = CrossRegionResolver.DEFAULT_DIFF_LIMIT;
    String limitRaw = q.get("limit");
    if (limitRaw != null && !limitRaw.isBlank()) {
      long limLong = LocalizationStore.parseUnsignedLong(limitRaw, "limit");
      if (limLong < 1 || limLong > CrossRegionResolver.MAX_DIFF_LIMIT) {
        throw new BadRequestException(
            "limit must be between 1 and " + CrossRegionResolver.MAX_DIFF_LIMIT);
      }
      limit = (int) limLong;
    }
    DiffResult diff =
        host.crossRegionResolver().diffRomSlices(id, offset, other, otherOffset, (int) lenLong, limit);
    JsonArray.Builder diffsArr = JsonArray.builder();
    for (ByteDiff d : diff.diffs()) {
      diffsArr.add(
          JsonObject.builder()
              .put("a", d.a())
              .put("a_hex", String.format(Locale.ROOT, "0x%02X", d.a()))
              .put("b", d.b())
              .put("b_hex", String.format(Locale.ROOT, "0x%02X", d.b()))
              .put("index", d.index())
              .put("offset", d.offset())
              .put("offset_hex", formatOffsetHex(d.offset()))
              .put("other_offset", d.otherOffset())
              .put("other_offset_hex", formatOffsetHex(d.otherOffset()))
              .build());
    }
    sendJson(
        exchange,
        200,
        JsonObject.builder()
            .put("diff_count", diff.diffCount())
            .put("diffs", diffsArr.build())
            .put("length", diff.length())
            .put("offset", diff.offset())
            .put("offset_hex", formatOffsetHex(diff.offset()))
            .put("ok", true)
            .put("other", diff.other())
            .put("other_offset", diff.otherOffset())
            .put("other_offset_hex", formatOffsetHex(diff.otherOffset()))
            .put("region", diff.region())
            .put("truncated", diff.truncated())
            .build());
  }

  private void handleRegionImports(
      HttpExchange exchange, String method, String rawPath, String[] segs) throws IOException {
    if (segs.length == 3) {
      if ("GET".equals(method)) {
        Document doc = host.localizationStore().read();
        JsonArray.Builder arr = JsonArray.builder();
        for (ImportEntry e : doc.imports()) {
          arr.add(e.toJson());
        }
        sendJson(
            exchange,
            200,
            JsonObject.builder()
                .put("count", doc.imports().size())
                .put("imports", arr.build())
                .put("ok", true)
                .build());
        return;
      }
      if ("POST".equals(method)) {
        JsonObject body = parseBoundedJsonObject(exchange, MAX_REGION_JSON_BYTES);
        ImportEntry entry = LocalizationStore.parseImportEntry(body);
        host.localizationStore().putImport(entry);
        sendJson(
            exchange,
            200,
            JsonObject.builder().put("import", entry.toJson()).put("ok", true).build());
        return;
      }
      exchange.getResponseHeaders().set("Allow", "GET, POST");
      sendError(exchange, 405, "Method not allowed: " + method);
      return;
    }
    if (segs.length == 4 && "resolve".equals(segs[3])) {
      requireMethod(exchange, method, "POST");
      JsonObject body = parseOptionalBoundedJsonObject(exchange, MAX_REGION_JSON_BYTES);
      Set<String> filterIds = null;
      if (body != null) {
        body.rejectUnknownKeys(RESOLVE_IMPORTS_KEYS, false);
        JsonArray idsArr = body.getOptionalArray("ids");
        if (idsArr != null) {
          filterIds = new LinkedHashSet<>(idsArr.size());
          for (int i = 0; i < idsArr.size(); i++) {
            String item = idsArr.get(i).asString();
            if (!isSafeSegment(item)) {
              throw new BadRequestException("Invalid import id in filter: " + item);
            }
            filterIds.add(item);
          }
        }
      }
      List<ResolvedImport> resolved = host.crossRegionResolver().resolveImports(filterIds);
      JsonArray.Builder results = JsonArray.builder();
      int passed = 0;
      for (ResolvedImport r : resolved) {
        if (r.ok()) {
          passed++;
        }
        JsonObject.Builder rb =
            JsonObject.builder()
                .put("bytes", r.bytes())
                .put("id", r.id())
                .put("ok", r.ok())
                .put("status", r.status());
        if (r.sha256() != null) {
          rb.put("sha256", r.sha256());
        }
        if (r.error() != null) {
          rb.put("error", r.error());
        }
        results.add(rb.build());
      }
      int failed = resolved.size() - passed;
      sendJson(
          exchange,
          200,
          JsonObject.builder()
              .put("all_ok", failed == 0)
              .put("count", resolved.size())
              .put("failed", failed)
              .put("ok", true)
              .put("passed", passed)
              .put("results", results.build())
              .build());
      return;
    }
    if (segs.length == 4) {
      requireMethod(exchange, method, "DELETE");
      String importId = decodeSegment(segs[3]);
      boolean removed = host.localizationStore().deleteImport(importId);
      if (!removed) {
        sendError(exchange, 404, "Import not found: " + importId);
        return;
      }
      sendJson(
          exchange, 200, JsonObject.builder().put("deleted", importId).put("ok", true).build());
      return;
    }
    sendError(exchange, 404, "Unknown region imports endpoint: " + rawPath);
  }

  private void handleSylphRegionProxy(
      HttpExchange exchange, String method, String rawPath, String[] segs) throws IOException {
    if (segs.length < 4) {
      sendError(exchange, 404, "Unknown region Sylph proxy endpoint: " + rawPath);
      return;
    }
    String regionId = RegionBinding.validateId(decodeSegment(segs[2]));
    String prefix = "/api/sylph-region/" + segs[2];
    String subPath = rawPath.startsWith(prefix) ? rawPath.substring(prefix.length()) : "";
    if (!isSafeUpstreamSubPath(subPath)) {
      throw new BadRequestException("Invalid Sylph proxy subpath");
    }
    SylphTarget target = resolveSylphTargetForRegion(regionId);
    if (target == null) {
      sendError(exchange, 404, "Unknown region: " + regionId);
      return;
    }
    if (target.baseUrl() == null || httpClient == null) {
      sendError(exchange, 503, "Sylph Web is not configured for region: " + regionId);
      return;
    }
    String sharedRegion = target.sharedRegion();
    String rawQuery = exchange.getRequestURI().getRawQuery();

    if ("/tool".equals(subPath) || "/api/tool".equals(subPath)) {
      requireMethod(exchange, method, "POST");
      handleSylphTool(exchange, target.baseUrl(), sharedRegion);
      return;
    }
    if ("/rom/swap".equals(subPath) || "/api/rom/swap".equals(subPath)) {
      requireMethod(exchange, method, "POST");
      handleSylphRomSwap(
          exchange, target.baseUrl(), sharedRegion, host.config().regionRomPath(regionId));
      return;
    }
    if ("/status".equals(subPath)) {
      subPath = "/api/status";
    }
    if (SAFE_REGION_STREAM_PATHS.contains(subPath)) {
      requireMethod(exchange, method, "GET");
      proxySylphEmbed(
          exchange, target.baseUrl(), "/embed/sylph-region/" + regionId, subPath, sharedRegion);
      return;
    }
    String upstreamPath =
        sharedRegion != null
            ? appendQueryParam(subPath, rawQuery, "region", sharedRegion)
            : (subPath + (rawQuery != null && !rawQuery.isEmpty() ? "?" + rawQuery : ""));
    if ("GET".equals(method) && SAFE_REGION_GET_PATHS.contains(subPath)) {
      String defaultCt =
          "/frame.png".equals(subPath) ? "image/png" : "application/json; charset=utf-8";
      proxySylphGet(exchange, target.baseUrl(), upstreamPath, defaultCt);
      return;
    }
    if ("POST".equals(method) && SAFE_REGION_POST_PATHS.contains(subPath)) {
      byte[] body = readBodyBytesBounded(exchange, MAX_REGION_JSON_BYTES);
      try {
        HttpResponse<byte[]> resp = sendSylphPost(target.baseUrl(), upstreamPath, body);
        String ct =
            resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
        sendBytes(exchange, resp.statusCode(), ct, resp.body());
      } catch (IOException e) {
        sendError(
            exchange, 502, "Failed to reach Sylph Web for region '" + regionId + "'");
      }
      return;
    }
    if (SAFE_REGION_GET_PATHS.contains(subPath) || SAFE_REGION_POST_PATHS.contains(subPath)) {
      sendError(exchange, 405, "Method not allowed: " + method);
      return;
    }
    sendError(exchange, 404, "Unknown region Sylph proxy endpoint: " + rawPath);
  }

  private void handleSylphRegions(HttpExchange exchange) throws IOException {
    proxyOptionalMultiRomEndpoint(exchange, "GET", "/api/regions", null);
  }

  private void handleSylphLockstep(HttpExchange exchange, String method) throws IOException {
    byte[] payload = null;
    if ("POST".equals(method)) {
      JsonObject body = parseBoundedJsonObject(exchange, MAX_LOCKSTEP_JSON_BYTES);
      validateLockstepConfigBody(body);
      payload = JsonCanonical.formatCompactBytes(body);
    }
    proxyOptionalMultiRomEndpoint(exchange, method, "/api/lockstep", payload);
  }

  private void proxyOptionalMultiRomEndpoint(
      HttpExchange exchange, String method, String upstreamPath, byte[] postBody)
      throws IOException {
    if (sylphBaseUrl == null || httpClient == null) {
      sendJson(
          exchange,
          200,
          JsonObject.builder()
              .put("error", "Sylph Web proxy is disabled")
              .put("ok", false)
              .put("online", false)
              .put("supported", false)
              .build());
      return;
    }
    try {
      HttpResponse<byte[]> resp;
      if ("POST".equals(method)) {
        resp = sendSylphPost(sylphBaseUrl, upstreamPath, postBody);
      } else {
        HttpRequest.Builder rb =
            HttpRequest.newBuilder(URI.create(sylphBaseUrl + upstreamPath))
                .timeout(SYLPH_REQUEST_TIMEOUT)
                .GET();
        if (sylphPassword != null) {
          rb.header("X-Sylph-Password", sylphPassword);
        }
        try {
          resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("Sylph Web request interrupted", e);
        }
      }
      int code = resp.statusCode();
      if (code == 404 || code == 405 || code == 501 || code == 502 || code == 503) {
        sendJson(
            exchange,
            200,
            JsonObject.builder()
                .put("error", "Multi-ROM endpoint unavailable on attached Sylph (HTTP " + code + ")")
                .put("ok", false)
                .put("online", code < 500)
                .put("supported", false)
                .put("upstream_status", code)
                .build());
        return;
      }
      if (code >= 200 && code < 300) {
        JsonObject parsed = tryParseJsonObject(resp.body());
        if (parsed != null) {
          JsonObject.Builder out = JsonObject.builder().putAll(parsed);
          if (!parsed.containsKey("supported")) {
            out.put("supported", true);
          }
          sendJson(exchange, 200, out.build());
          return;
        }
      }
      String ct =
          resp.headers().firstValue("Content-Type").orElse("application/json; charset=utf-8");
      sendBytes(exchange, code, ct, resp.body());
    } catch (IOException e) {
      sendJson(
          exchange,
          200,
          JsonObject.builder()
              .put("error", "Attached Sylph Web server is unreachable")
              .put("ok", false)
              .put("online", false)
              .put("supported", false)
              .put("upstream_status", 502)
              .build());
    }
  }

  private static void validateLockstepConfigBody(JsonObject body) {
    body.rejectUnknownKeys(LOCKSTEP_POST_KEYS, false);
    if (body.containsKey("enabled") && !(body.get("enabled") instanceof JsonNull)) {
      if (!(body.get("enabled") instanceof JsonBool)) {
        throw new BadRequestException("enabled must be a boolean");
      }
    }
    if (body.containsKey("broadcast_input") && !(body.get("broadcast_input") instanceof JsonNull)) {
      if (!(body.get("broadcast_input") instanceof JsonBool)) {
        throw new BadRequestException("broadcast_input must be a boolean");
      }
    }
    if (body.containsKey("members") && !(body.get("members") instanceof JsonNull)) {
      JsonArray members = body.getArray("members");
      if (members.size() > LocalizationStore.MAX_REGIONS) {
        throw new BadRequestException("Too many lockstep members");
      }
      for (int i = 0; i < members.size(); i++) {
        RegionBinding.validateSylphRegion(members.get(i).asString());
      }
    }
    if (body.containsKey("offsets") && !(body.get("offsets") instanceof JsonNull)) {
      JsonObject offsets = body.getObject("offsets");
      if (offsets.size() > LocalizationStore.MAX_REGIONS) {
        throw new BadRequestException("Too many lockstep offsets");
      }
      for (Map.Entry<String, JsonValue> entry : offsets.entries()) {
        RegionBinding.validateSylphRegion(entry.getKey());
        if (!(entry.getValue() instanceof JsonInt iv)) {
          throw new BadRequestException("offsets values must be integers");
        }
        if (iv.value() < -6000 || iv.value() > 6000) {
          throw new BadRequestException("offsets must be in [-6000, 6000]");
        }
      }
    }
  }

  private static String validateLockstepArgs(JsonObject args) {
    if (args == null) {
      return null;
    }
    if (args.containsKey("path") || args.containsKey("file")) {
      return "Arbitrary file path parameters are disallowed for sylph_lockstep";
    }
    String op = args.getOptionalString("op");
    if (op != null && !op.isBlank()) {
      String normOp = op.trim().toLowerCase(Locale.ROOT);
      if (!SAFE_LOCKSTEP_OPS.contains(normOp)) {
        return "Disallowed sylph_lockstep operation via proxy: " + op;
      }
      if ("diff".equals(normOp)) {
        String mode = args.getOptionalString("mode");
        if (mode != null && !mode.isBlank()) {
          String normMode = mode.trim().toLowerCase(Locale.ROOT);
          if (!SAFE_LOCKSTEP_DIFF_MODES.contains(normMode)) {
            return "Invalid sylph_lockstep diff mode: " + mode;
          }
        }
      }
    }
    for (String slotKey : List.of("slot", "name", "pair")) {
      String val = args.getOptionalString(slotKey);
      if (val != null && !val.isEmpty() && !isSafeSegment(val)) {
        return "Invalid " + slotKey + " identifier for sylph_lockstep: " + val;
      }
    }
    for (String regKey : List.of("region", "other", "region_a", "region_b")) {
      String val = args.getOptionalString(regKey);
      if (val != null && !val.isEmpty() && !RegionBinding.ID_PATTERN.matcher(val).matches()) {
        return "Invalid " + regKey + " slug for sylph_lockstep";
      }
    }
    JsonArray members = args.getOptionalArray("members");
    if (members != null) {
      for (int i = 0; i < members.size(); i++) {
        JsonValue v = members.get(i);
        if (!v.isString() || !RegionBinding.ID_PATTERN.matcher(v.asString()).matches()) {
          return "Invalid member region slug in sylph_lockstep";
        }
      }
    }
    return null;
  }

  private SylphTarget resolveSylphTargetForRegion(String regionId) throws IOException {
    RegionBinding binding = host.config().regionBinding(regionId);
    if (binding == null) {
      if (!host.crossRegionResolver().hasRegion(regionId)) {
        return null;
      }
      return new SylphTarget(null, null, false);
    }
    if (host.config().hasDedicatedSylph(regionId)) {
      return new SylphTarget(
          normalizeBaseUrl(host.config().effectiveSylphUrl(regionId)),
          binding.sylphRegion(),
          true);
    }
    if (sylphBaseUrl != null) {
      return new SylphTarget(sylphBaseUrl, binding.sylphRegion(), false);
    }
    return new SylphTarget(null, null, false);
  }

  private static JsonObject encodeRegionStatus(RegionStatus rs) {
    JsonObject.Builder b =
        JsonObject.builder()
            .put("declared", rs.declared())
            .put("id", rs.id())
            .put("label", rs.label())
            .put("primary", rs.primary())
            .put("project_loaded", rs.projectLoaded())
            .put("role", rs.role())
            .put("rom_loaded", rs.romLoaded())
            .put("sylph_configured", rs.sylphConfigured())
            .put("sylph_mode", rs.sylphMode());
    if (rs.romName() != null) {
      b.put("rom_name", rs.romName());
    }
    if (rs.romSha256() != null) {
      b.put("rom_sha256", rs.romSha256());
    }
    if (rs.expectedSha256() != null) {
      b.put("expected_sha256", rs.expectedSha256());
    }
    if (rs.sha256Match() != null) {
      b.put("sha256_match", rs.sha256Match());
    }
    if (rs.sizeBytes() != null) {
      b.put("size_bytes", rs.sizeBytes());
    }
    if (rs.mapper() != null) {
      b.put("mapper", rs.mapper());
    }
    if (rs.notes() != null) {
      b.put("notes", rs.notes());
    }
    if (rs.sylphRegion() != null) {
      b.put("sylph_region", rs.sylphRegion());
    }
    if (rs.error() != null) {
      b.put("error", rs.error());
    }
    return b.build();
  }

  private static JsonObject parseBoundedJsonObject(HttpExchange exchange, int maxBytes)
      throws IOException {
    byte[] bytes = readBodyBytesBounded(exchange, maxBytes);
    if (bytes.length == 0) {
      throw new BadRequestException("Request body must be a JSON object");
    }
    return JsonParser.parseObject(bytes);
  }

  private static JsonObject parseOptionalBoundedJsonObject(HttpExchange exchange, int maxBytes)
      throws IOException {
    byte[] bytes = readBodyBytesBounded(exchange, maxBytes);
    if (bytes.length == 0) {
      return null;
    }
    String trimmed = new String(bytes, StandardCharsets.UTF_8).trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    return JsonParser.parseObject(trimmed);
  }

  static String appendQueryParam(String path, String rawQuery, String key, String value) {
    StringBuilder q = new StringBuilder();
    if (rawQuery != null && !rawQuery.isEmpty()) {
      for (String pair : rawQuery.split("&")) {
        if (pair.isEmpty()) {
          continue;
        }
        int eq = pair.indexOf('=');
        String rawKey = eq < 0 ? pair : pair.substring(0, eq);
        String decodedKey;
        try {
          decodedKey = decodeSegment(rawKey);
        } catch (IllegalArgumentException e) {
          decodedKey = rawKey;
        }
        if (key.equals(decodedKey)) {
          continue;
        }
        if (q.length() > 0) {
          q.append('&');
        }
        q.append(pair);
      }
    }
    if (q.length() > 0) {
      q.append('&');
    }
    q.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
        .append('=')
        .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
    return path + "?" + q;
  }

  private static boolean isSafeUpstreamSubPath(String subPath) {
    if (subPath == null
        || subPath.isEmpty()
        || !subPath.startsWith("/")
        || subPath.length() > 512
        || subPath.contains("..")
        || subPath.contains("//")
        || subPath.indexOf('\\') >= 0
        || subPath.indexOf('\0') >= 0) {
      return false;
    }
    String lower = subPath.toLowerCase(Locale.ROOT);
    if (lower.contains("%2e")
        || lower.contains("%2f")
        || lower.contains("%5c")
        || lower.contains("%00")) {
      return false;
    }
    for (int i = 0; i < subPath.length(); i++) {
      char c = subPath.charAt(i);
      if (c <= 0x20 || (c >= 0x7F && c <= 0x9F)) {
        return false;
      }
    }
    return true;
  }

  private static String formatOffsetHex(long offset) {
    return String.format(Locale.ROOT, "0x%06X", offset);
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
