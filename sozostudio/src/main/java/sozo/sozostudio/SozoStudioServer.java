package sozo.sozostudio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import sozo.sozostudio.plugin.SozoStudioPlugin;

/**
 * Pure game-agnostic embedded HTTP server for Sozo Studio Core. Serves either the active {@link
 * SozoStudioPlugin}'s bundled Web UI or Core's built-in Palette &amp; A/B Sylph Comparator UI at
 * {@code /}, along with REST endpoints under {@code /api/} and embedded Sylph reverse proxies under
 * {@code /embed/sylph-a/*} and {@code /embed/sylph-b/*}.
 */
public final class SozoStudioServer implements AutoCloseable {
  public static final String VERSION = "0.2.0-SNAPSHOT";
  /** Local only unless explicitly configured. */
  public static final String DEFAULT_HOST = "127.0.0.1";
  public static final int DEFAULT_PORT = 9998;
  public static final String DEFAULT_SYLPH_URL = "http://127.0.0.1:9999";

  private static final String WEB_RESOURCE_PREFIX = "/sozo/sozostudio/web/";
  private static final Set<String> IDE_ASSETS =
      Set.of(
          "/ide/shell.js", "/ide/shell.css",
          "/ide/editor.js", "/ide/editor.css",
          "/ide/play.js", "/ide/play.css",
          "/ide/assist.js", "/ide/assist.css",
          "/ide/search.js", "/ide/search.css",
          "/ide/research.js", "/ide/research.css",
          "/ide/research-lab.js");
  private static final Map<String, String> CLASSIC_FILES =
      Map.of(
          "/classic/", "index.html",
          "/classic/index.html", "index.html",
          "/classic/style.css", "style.css",
          "/classic/app.js", "app.js",
          "/style.css", "style.css",
          "/app.js", "app.js");

  private final Config config;
  private final CoreStudioHost host;
  private final StudioApiHandlers api;
  private final StudioAuth auth;
  private final HttpServer server;
  private final ExecutorService executor;
  private volatile boolean started;
  private volatile boolean stopped;

  /** Immutable server configuration. */
  public record Config(
      Path projectDir,
      Path kintsugiDir,
      Path mapsDir,
      Path spritesDir,
      Path modsDir,
      Path buildDir,
      Path namesPath,
      Path baseRomPath,
      String host,
      int port,
      String sylphUrl,
      String gameId,
      String sylphCompareUrl,
      String sylphPassword,
      String password,
      String publicOrigin,
      String primaryRegion,
      Map<String, RegionBinding> regions,
      PluginReloadConfig pluginReload) {

    /** Backward-compatible 18-argument configuration without plugin hot-reload. */
    public Config(
        Path projectDir,
        Path kintsugiDir,
        Path mapsDir,
        Path spritesDir,
        Path modsDir,
        Path buildDir,
        Path namesPath,
        Path baseRomPath,
        String host,
        int port,
        String sylphUrl,
        String gameId,
        String sylphCompareUrl,
        String sylphPassword,
        String password,
        String publicOrigin,
        String primaryRegion,
        Map<String, RegionBinding> regions) {
      this(
          projectDir,
          kintsugiDir,
          mapsDir,
          spritesDir,
          modsDir,
          buildDir,
          namesPath,
          baseRomPath,
          host,
          port,
          sylphUrl,
          gameId,
          sylphCompareUrl,
          sylphPassword,
          password,
          publicOrigin,
          primaryRegion,
          regions,
          PluginReloadConfig.DISABLED);
    }

    /** Backward-compatible 16-argument single-region configuration. */
    public Config(
        Path projectDir,
        Path kintsugiDir,
        Path mapsDir,
        Path spritesDir,
        Path modsDir,
        Path buildDir,
        Path namesPath,
        Path baseRomPath,
        String host,
        int port,
        String sylphUrl,
        String gameId,
        String sylphCompareUrl,
        String sylphPassword,
        String password,
        String publicOrigin) {
      this(
          projectDir,
          kintsugiDir,
          mapsDir,
          spritesDir,
          modsDir,
          buildDir,
          namesPath,
          baseRomPath,
          host,
          port,
          sylphUrl,
          gameId,
          sylphCompareUrl,
          sylphPassword,
          password,
          publicOrigin,
          RegionBinding.DEFAULT_PRIMARY,
          Map.of());
    }

    /** Backward-compatible local configuration without incoming authentication. */
    public Config(
        Path projectDir, Path kintsugiDir, Path mapsDir, Path spritesDir, Path modsDir,
        Path buildDir, Path namesPath, Path baseRomPath, String host, int port,
        String sylphUrl, String gameId, String sylphCompareUrl, String sylphPassword) {
      this(projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir, namesPath,
          baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword, null, null);
    }

    @Override
    public String toString() {
      return "Config[host="
          + host
          + ", port="
          + port
          + ", authentication="
          + (password != null)
          + ", primaryRegion="
          + primaryRegion
          + ", regionCount="
          + regionIds().size()
          + ", pluginHotReload="
          + pluginReload.isHotReloadEnabled()
          + "]";
    }

    /** Backward-compatible 11-argument constructor (auto game detection, no compare URL). */
    public Config(
        Path projectDir,
        Path kintsugiDir,
        Path mapsDir,
        Path spritesDir,
        Path modsDir,
        Path buildDir,
        Path namesPath,
        Path baseRomPath,
        String host,
        int port,
        String sylphUrl) {
      this(
          projectDir,
          kintsugiDir,
          mapsDir,
          spritesDir,
          modsDir,
          buildDir,
          namesPath,
          baseRomPath,
          host,
          port,
          sylphUrl,
          "auto",
          null,
          null);
    }

    public Config {
      Objects.requireNonNull(projectDir, "projectDir");
      Path proj = projectDir.toAbsolutePath().normalize();
      projectDir = proj;
      kintsugiDir =
          kintsugiDir != null ? kintsugiDir.toAbsolutePath().normalize() : proj.resolve("ir/kintsugi");
      mapsDir = mapsDir != null ? mapsDir.toAbsolutePath().normalize() : proj.resolve("ir/maps");
      spritesDir =
          spritesDir != null ? spritesDir.toAbsolutePath().normalize() : proj.resolve("ir/sprites");
      modsDir = modsDir != null ? modsDir.toAbsolutePath().normalize() : proj.resolve("mods");
      buildDir = buildDir != null ? buildDir.toAbsolutePath().normalize() : proj.resolve("build");
      namesPath = namesPath != null ? namesPath.toAbsolutePath().normalize() : null;
      baseRomPath = baseRomPath != null ? baseRomPath.toAbsolutePath().normalize() : null;
      host = (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
      if (port < 0 || port > 65535) {
        throw new IllegalArgumentException("Port out of range [0..65535]: " + port);
      }
      sylphUrl = normalizeHttpUrl(sylphUrl, "sylphUrl");
      sylphCompareUrl = normalizeHttpUrl(sylphCompareUrl, "sylphCompareUrl");
      gameId = (gameId == null || gameId.isBlank()) ? "auto" : gameId.trim().toLowerCase(Locale.ROOT);
      if (password != null && password.isBlank()) {
        throw new IllegalArgumentException("Studio password cannot be blank");
      }
      if (publicOrigin != null) {
        publicOrigin = StudioAuth.validateOrigin(publicOrigin);
        if (password == null) throw new IllegalArgumentException("--public-origin requires --password");
      }
      sylphPassword = (sylphPassword == null || sylphPassword.isEmpty()) ? null : sylphPassword;
      if (sylphPassword != null) {
        try {
          java.net.http.HttpRequest.newBuilder().header("X-Sylph-Password", sylphPassword);
        } catch (IllegalArgumentException e) {
          throw new IllegalArgumentException("Invalid Sylph password header");
        }
      }
      primaryRegion =
          (primaryRegion == null || primaryRegion.isBlank())
              ? RegionBinding.DEFAULT_PRIMARY
              : RegionBinding.validateId(primaryRegion.trim());
      if (regions == null || regions.isEmpty()) {
        regions = Map.of();
      } else {
        Map<String, RegionBinding> copy = new LinkedHashMap<>(regions.size());
        for (Map.Entry<String, RegionBinding> entry : regions.entrySet()) {
          String key = RegionBinding.validateId(entry.getKey());
          RegionBinding binding = Objects.requireNonNull(entry.getValue(), "region binding");
          if (!key.equals(binding.id())) {
            throw new IllegalArgumentException(
                "Region map key '" + key + "' does not match binding id '" + binding.id() + "'");
          }
          copy.put(key, binding);
        }
        regions = Collections.unmodifiableMap(copy);
      }
      pluginReload = pluginReload != null ? pluginReload : PluginReloadConfig.DISABLED;
    }

    static String normalizeHttpUrl(String raw, String field) {
      if (raw == null) {
        return null;
      }
      String s = raw.trim();
      if (s.isEmpty() || "none".equalsIgnoreCase(s) || "off".equalsIgnoreCase(s)) {
        return null;
      }
      java.net.URI uri;
      try {
        uri = java.net.URI.create(s);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("Invalid " + field);
      }
      if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
          || uri.getRawFragment() != null) {
        throw new IllegalArgumentException(field + " must be a base URL without credentials, query or fragment");
      }
      String lower = s.toLowerCase(Locale.ROOT);
      if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
        throw new IllegalArgumentException(field + " must start with http:// or https://");
      }
      while (s.endsWith("/")) {
        s = s.substring(0, s.length() - 1);
      }
      return s;
    }

    public static Config forProject(Path projectDir) {
      return new Config(
          projectDir, null, null, null, null, null, null, null, DEFAULT_HOST, DEFAULT_PORT, null);
    }

    /** Returns ordered region IDs with {@link #primaryRegion()} first and others sorted. */
    public List<String> regionIds() {
      if (regions.isEmpty()) {
        return List.of(primaryRegion);
      }
      TreeSet<String> others = new TreeSet<>(regions.keySet());
      others.remove(primaryRegion);
      if (others.isEmpty()) {
        return List.of(primaryRegion);
      }
      List<String> out = new ArrayList<>(1 + others.size());
      out.add(primaryRegion);
      out.addAll(others);
      return Collections.unmodifiableList(out);
    }

    /**
     * Returns the effective {@link RegionBinding} for {@code id}, or {@code null} if unknown. The
     * primary region automatically reflects {@link #baseRomPath()}, {@link #sylphUrl()}, and {@link
     * #projectDir()} when not overridden by an explicit primary entry.
     */
    public RegionBinding regionBinding(String id) {
      if (id == null || id.isEmpty()) {
        return null;
      }
      if (primaryRegion.equals(id)) {
        RegionBinding explicit = regions.get(primaryRegion);
        Path rom = baseRomPath != null ? baseRomPath : (explicit != null ? explicit.romPath() : null);
        String url =
            (explicit != null && explicit.sylphUrl() != null) ? explicit.sylphUrl() : sylphUrl;
        String sylphReg = explicit != null ? explicit.sylphRegion() : primaryRegion;
        Path proj =
            (explicit != null && explicit.projectDir() != null)
                ? explicit.projectDir()
                : projectDir;
        return new RegionBinding(primaryRegion, rom, url, sylphReg, proj);
      }
      return regions.get(id);
    }

    /** Returns the effective local ROM path for {@code id}, or {@code null} if unbound. */
    public Path regionRomPath(String id) {
      RegionBinding binding = regionBinding(id);
      return binding != null ? binding.romPath() : null;
    }

    /** Returns {@code true} when more than one region is bound in this configuration. */
    public boolean hasMultipleRegions() {
      return regionIds().size() > 1;
    }

    /** Returns {@code true} if {@code id} has an explicit dedicated Sylph server URL. */
    public boolean hasDedicatedSylph(String id) {
      if (id == null || id.isEmpty()) {
        return false;
      }
      RegionBinding raw = regions.get(id);
      return raw != null && raw.sylphUrl() != null;
    }

    /** Returns {@code true} if any region binding specifies a dedicated Sylph server URL. */
    public boolean hasAnyRegionSylphUrl() {
      for (RegionBinding binding : regions.values()) {
        if (binding.sylphUrl() != null) {
          return true;
        }
      }
      return false;
    }

    /** Returns the Sylph base URL for {@code id} (dedicated or shared), or {@code null}. */
    public String effectiveSylphUrl(String id) {
      if (hasDedicatedSylph(id)) {
        return regions.get(id).sylphUrl();
      }
      return regionBinding(id) != null ? sylphUrl : null;
    }

    /** Returns the Sylph region ID for {@code id}, or {@code null} if {@code id} is unknown. */
    public String effectiveSylphRegion(String id) {
      RegionBinding binding = regionBinding(id);
      return binding != null ? binding.sylphRegion() : null;
    }

    public Config withPassword(String newPassword) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir, namesPath, baseRomPath,
          host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword, newPassword, publicOrigin,
          primaryRegion, regions, pluginReload);
    }

    public Config withPort(int newPort) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, newPort, sylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, regions, pluginReload);
    }

    public Config withSylphUrl(String newSylphUrl) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, newSylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, regions, pluginReload);
    }

    public Config withSylphCompareUrl(String newCompareUrl) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, newCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, regions, pluginReload);
    }

    public Config withSylphPassword(String newPassword) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, newPassword,
          password, publicOrigin, primaryRegion, regions, pluginReload);
    }

    public Config withGameId(String newGameId) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, newGameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, regions, pluginReload);
    }

    public Config withNamesPath(Path newNamesPath) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          newNamesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, regions, pluginReload);
    }

    public Config withBaseRomPath(Path newBaseRomPath) {
      Map<String, RegionBinding> updatedRegions = regions;
      RegionBinding explicitPrimary = regions.get(primaryRegion);
      if (explicitPrimary != null) {
        Map<String, RegionBinding> copy = new LinkedHashMap<>(regions);
        copy.put(
            primaryRegion,
            new RegionBinding(
                explicitPrimary.id(),
                newBaseRomPath,
                explicitPrimary.sylphUrl(),
                explicitPrimary.sylphRegion(),
                explicitPrimary.projectDir()));
        updatedRegions = copy;
      }
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, newBaseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, updatedRegions, pluginReload);
    }

    public Config withKintsugiDir(Path newKintsugiDir) {
      return new Config(
          projectDir, newKintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, regions, pluginReload);
    }

    public Config withPrimaryRegion(String newPrimaryRegion) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, newPrimaryRegion, regions, pluginReload);
    }

    public Config withRegions(Map<String, RegionBinding> newRegions) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, newRegions, pluginReload);
    }

    public Config withPluginReload(PluginReloadConfig newPluginReload) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword,
          password, publicOrigin, primaryRegion, regions, newPluginReload);
    }

    public Config withPluginClasspath(List<Path> newClasspath) {
      return withPluginReload(pluginReload.withClasspath(newClasspath));
    }

    public Config withPluginClass(String newPluginClass) {
      return withPluginReload(pluginReload.withPluginClass(newPluginClass));
    }

    public Config withPluginWebDir(Path newWebDir) {
      return withPluginReload(pluginReload.withWebDir(newWebDir));
    }

    public Config withWatchPlugin(boolean newWatch) {
      return withPluginReload(pluginReload.withWatch(newWatch));
    }

    public Config withWatchIntervalMs(long newWatchIntervalMs) {
      return withPluginReload(pluginReload.withWatchIntervalMs(newWatchIntervalMs));
    }

    public Config withPluginParentPackages(List<String> newExtraParentPackages) {
      return withPluginReload(pluginReload.withExtraParentPackages(newExtraParentPackages));
    }
  }

  public SozoStudioServer(Config config) throws IOException {
    this(config, null);
  }

  public SozoStudioServer(Config config, SozoStudioPlugin pluginOverride) throws IOException {
    this.config = Objects.requireNonNull(config, "config");
    InetSocketAddress bindAddr =
        isWildcardHost(config.host())
            ? new InetSocketAddress(config.port())
            : new InetSocketAddress(config.host(), config.port());
    if (bindAddr.isUnresolved()) throw new IOException("Unable to resolve bind address");
    if (!bindAddr.getAddress().isLoopbackAddress() && config.publicOrigin() == null) {
      throw new IOException("Non-loopback Studio requires --password and --public-origin");
    }
    CoreStudioHost createdHost = new CoreStudioHost(config, pluginOverride);
    try {
      this.host = createdHost;
      this.auth = new StudioAuth(config);
      this.api = new StudioApiHandlers(host, auth);
      this.server = HttpServer.create(bindAddr, 0);
    } catch (Throwable t) {
      createdHost.close();
      throw t;
    }
    AtomicInteger tid = new AtomicInteger(1);
    this.executor =
        Executors.newCachedThreadPool(
            r -> {
              Thread t = new Thread(r, "sozostudio-http-" + tid.getAndIncrement());
              t.setDaemon(true);
              return t;
            });
    this.server.setExecutor(executor);
    this.server.createContext("/", this::handleRoot);
  }

  private static boolean isWildcardHost(String host) {
    return host == null || host.isBlank() || "*".equals(host) || "0.0.0.0".equals(host) || "::".equals(host);
  }

  public synchronized void start() {
    if (!started && !stopped) {
      started = true;
      host.startPluginWatcher();
      server.start();
    }
  }

  public void stop() {
    synchronized (this) {
      if (stopped) {
        return;
      }
      stopped = true;
    }
    try {
      host.stopPluginWatcher();
    } finally {
      try {
        server.stop(0);
        executor.shutdownNow();
      } finally {
        host.close();
      }
    }
  }

  @Override
  public void close() {
    stop();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  public String baseUrl() {
    if (config.publicOrigin() != null) return config.publicOrigin();
    String displayHost = isWildcardHost(config.host()) ? "127.0.0.1" : config.host();
    if (displayHost.contains(":") && !displayHost.startsWith("[")) displayHost = "[" + displayHost + "]";
    return "http://" + displayHost + ":" + port();
  }

  public Config config() {
    return config;
  }

  public CoreStudioHost host() {
    return host;
  }

  private void handleRoot(HttpExchange exchange) throws IOException {
    try {
      if (!auth.allow(exchange)) return;
      String rawPath = exchange.getRequestURI().getRawPath();
      if (rawPath != null && (rawPath.equals("/api") || rawPath.startsWith("/api/"))) {
        api.handle(exchange);
        return;
      }
      if (rawPath != null && (rawPath.equals("/embed/sylph-a") || rawPath.startsWith("/embed/sylph-a/"))) {
        api.handleSylphEmbed(exchange, false);
        return;
      }
      if (rawPath != null && (rawPath.equals("/embed/sylph-b") || rawPath.startsWith("/embed/sylph-b/"))) {
        api.handleSylphEmbed(exchange, true);
        return;
      }
      if (rawPath != null && rawPath.startsWith("/embed/sylph-region/")) {
        api.handleSylphRegionEmbed(exchange, rawPath);
        return;
      }
      if (rawPath != null && rawPath.startsWith("/classic/plugin/")) {
        handlePluginResource(exchange, rawPath.substring("/classic/plugin/".length()));
        return;
      }
      if (rawPath != null && rawPath.startsWith("/plugin/")) {
        handlePluginResource(exchange, rawPath.substring("/plugin/".length()));
        return;
      }
      if ("/classic".equals(rawPath)) {
        exchange.getResponseHeaders().set("Location", "/classic/");
        exchange.sendResponseHeaders(302, -1);
        return;
      }
      handleStatic(exchange, rawPath);
    } finally {
      exchange.close();
    }
  }

  private void handlePluginResource(HttpExchange exchange, String fileName) throws IOException {
    String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
    if (!"GET".equals(method) && !"HEAD".equals(method)) {
      exchange.getResponseHeaders().set("Allow", "GET, HEAD");
      StudioHttpUtil.sendError(exchange, 405, "Method not allowed: " + method);
      return;
    }
    if (fileName == null || hasPluginPathTraversal(fileName)) {
      StudioHttpUtil.sendError(exchange, 404, "Not found");
      return;
    }
    if (!StudioHttpUtil.isSafeSegment(fileName)) {
      StudioHttpUtil.sendError(exchange, 404, "Not found: /plugin/" + fileName);
      return;
    }
    Path webDir = config.pluginReload().webDir();
    if (webDir != null && Files.isDirectory(webDir)) {
      Path realRoot = webDir.toRealPath();
      Path candidate = webDir.resolve(fileName).normalize();
      if (!candidate.startsWith(webDir) || candidate.equals(webDir)) {
        StudioHttpUtil.sendError(exchange, 403, "Forbidden plugin resource path");
        return;
      }
      if (Files.exists(candidate)) {
        Path realCandidate = candidate.toRealPath();
        if (!realCandidate.startsWith(realRoot) || realCandidate.equals(realRoot)) {
          StudioHttpUtil.sendError(exchange, 403, "Forbidden plugin resource path");
          return;
        }
        if (Files.isRegularFile(realCandidate)) {
          byte[] diskBytes = Files.readAllBytes(realCandidate);
          exchange.getResponseHeaders().set("Cache-Control", "no-store");
          exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
          StudioHttpUtil.sendBytes(exchange, 200, contentTypeFor(fileName), diskBytes);
          return;
        }
      } else if (Files.isSymbolicLink(candidate)) {
        StudioHttpUtil.sendError(exchange, 403, "Forbidden plugin resource path");
        return;
      }
    }
    Optional<byte[]> bytes;
    try (ReloadablePluginSlot.Lease lease = host.acquirePluginLease()) {
      bytes = lease.plugin().loadWebResource(fileName);
    }
    if (bytes.isEmpty()) {
      StudioHttpUtil.sendError(exchange, 404, "Plugin resource not found: " + fileName);
      return;
    }
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
    StudioHttpUtil.sendBytes(exchange, 200, contentTypeFor(fileName), bytes.get());
  }

  private static boolean hasPluginPathTraversal(String fileName) {
    if (fileName.contains("..") || fileName.indexOf('\0') >= 0 || fileName.indexOf('\\') >= 0) {
      return true;
    }
    String lower = fileName.toLowerCase(Locale.ROOT);
    return lower.contains("%2e")
        || lower.contains("%2f")
        || lower.contains("%5c")
        || lower.contains("%00");
  }

  private void handleStatic(HttpExchange exchange, String rawPath) throws IOException {
    String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
    if (!"GET".equals(method) && !"HEAD".equals(method)) {
      exchange.getResponseHeaders().set("Allow", "GET, HEAD");
      StudioHttpUtil.sendError(exchange, 405, "Method not allowed: " + method);
      return;
    }
    if ("/favicon.ico".equals(rawPath)) {
      exchange.sendResponseHeaders(204, -1);
      return;
    }

    // 1. Primary IDE shell at / and /index.html
    if ("/".equals(rawPath) || "/index.html".equals(rawPath)) {
      serveBundledResource(exchange, WEB_RESOURCE_PREFIX + "ide/index.html", "index.html");
      return;
    }

    // 2. Only serve explicitly registered IDE modules and stylesheets.
    if (IDE_ASSETS.contains(rawPath)) {
      serveBundledResource(exchange, WEB_RESOURCE_PREFIX + rawPath.substring(1), rawPath);
      return;
    }

    // 3. Classic studio UI preserved at /classic/ (including game-specific web overrides)
    String classicFile = CLASSIC_FILES.get(rawPath);
    if (classicFile != null) {
      byte[] bytes;
      Optional<byte[]> pluginOverride;
      try (ReloadablePluginSlot.Lease lease = host.acquirePluginLease()) {
        pluginOverride = lease.plugin().loadWebResource(classicFile);
      }
      if (pluginOverride.isPresent()) {
        bytes = pluginOverride.get();
      } else {
        String resourcePath = WEB_RESOURCE_PREFIX + classicFile;
        try (InputStream is = SozoStudioServer.class.getResourceAsStream(resourcePath)) {
          if (is == null) {
            StudioHttpUtil.sendError(exchange, 500, "Missing bundled UI resource: " + resourcePath);
            return;
          }
          bytes = is.readAllBytes();
        }
      }
      if ("index.html".equals(classicFile) && rawPath.startsWith("/classic")) {
        bytes = rewriteClassicHtmlPaths(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
      }
      StudioHttpUtil.sendBytes(exchange, 200, contentTypeFor(classicFile), bytes);
      return;
    }

    StudioHttpUtil.sendError(exchange, 404, "Not found: " + rawPath);
  }

  private void serveBundledResource(HttpExchange exchange, String resourcePath, String fileName)
      throws IOException {
    byte[] bytes;
    try (InputStream is = SozoStudioServer.class.getResourceAsStream(resourcePath)) {
      if (is == null) {
        StudioHttpUtil.sendError(exchange, 500, "Missing bundled UI resource: " + resourcePath);
        return;
      }
      bytes = is.readAllBytes();
    }
    if (config.password() != null && resourcePath.endsWith("/ide/index.html")) {
      bytes = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
          .replace("<!-- Studio session -->", "<form method=post action=/logout><button class=ide-btn>Sign out</button></form>")
          .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    StudioHttpUtil.sendBytes(exchange, 200, contentTypeFor(fileName), bytes);
  }

  static String rewriteClassicHtmlPaths(String html) {
    return html.replace("href=\"/style.css\"", "href=\"/classic/style.css\"")
        .replace("href='/style.css'", "href='/classic/style.css'")
        .replace("src=\"/app.js\"", "src=\"/classic/app.js\"")
        .replace("src='/app.js'", "src='/classic/app.js'")
        .replace("href=\"style.css\"", "href=\"/classic/style.css\"")
        .replace("src=\"app.js\"", "src=\"/classic/app.js\"");
  }

  private static String contentTypeFor(String fileName) {
    if (fileName.endsWith(".html")) return "text/html; charset=utf-8";
    if (fileName.endsWith(".css")) return "text/css; charset=utf-8";
    if (fileName.endsWith(".js") || fileName.endsWith(".mjs")) {
      return "application/javascript; charset=utf-8";
    }
    if (fileName.endsWith(".txt")) return "text/plain; charset=utf-8";
    if (fileName.endsWith(".svg")) return "image/svg+xml";
    if (fileName.endsWith(".png")) return "image/png";
    if (fileName.endsWith(".json")) return "application/json; charset=utf-8";
    if (fileName.endsWith(".wasm")) return "application/wasm";
    return "application/octet-stream";
  }
}
