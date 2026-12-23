package sozo.sozostudio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
      String publicOrigin) {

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
      return "Config[host=" + host + ", port=" + port + ", authentication=" + (password != null) + "]";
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
    }

    private static String normalizeHttpUrl(String raw, String field) {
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

    public Config withPassword(String newPassword) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir, namesPath, baseRomPath,
          host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword, newPassword, publicOrigin);
    }

    public Config withPort(int newPort) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, newPort, sylphUrl, gameId, sylphCompareUrl, sylphPassword, password, publicOrigin);
    }

    public Config withSylphUrl(String newSylphUrl) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, newSylphUrl, gameId, sylphCompareUrl, sylphPassword, password, publicOrigin);
    }

    public Config withSylphCompareUrl(String newCompareUrl) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, newCompareUrl, sylphPassword, password, publicOrigin);
    }

    public Config withSylphPassword(String newPassword) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, newPassword, password, publicOrigin);
    }

    public Config withGameId(String newGameId) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, newGameId, sylphCompareUrl, sylphPassword, password, publicOrigin);
    }

    public Config withNamesPath(Path newNamesPath) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          newNamesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword, password, publicOrigin);
    }

    public Config withBaseRomPath(Path newBaseRomPath) {
      return new Config(
          projectDir, kintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, newBaseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword, password, publicOrigin);
    }

    public Config withKintsugiDir(Path newKintsugiDir) {
      return new Config(
          projectDir, newKintsugiDir, mapsDir, spritesDir, modsDir, buildDir,
          namesPath, baseRomPath, host, port, sylphUrl, gameId, sylphCompareUrl, sylphPassword, password, publicOrigin);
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
    this.host = new CoreStudioHost(config, pluginOverride);
    this.auth = new StudioAuth(config);
    this.api = new StudioApiHandlers(host, auth);
    this.server = HttpServer.create(bindAddr, 0);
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

  public void start() {
    if (!started && !stopped) {
      started = true;
      server.start();
    }
  }

  public void stop() {
    if (!stopped) {
      stopped = true;
      server.stop(0);
      executor.shutdownNow();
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
    if (!StudioHttpUtil.isSafeSegment(fileName)) {
      StudioHttpUtil.sendError(exchange, 404, "Not found: /plugin/" + fileName);
      return;
    }
    Optional<byte[]> bytes = host.studioPlugin().loadWebResource(fileName);
    if (bytes.isEmpty()) {
      StudioHttpUtil.sendError(exchange, 404, "Plugin resource not found: " + fileName);
      return;
    }
    StudioHttpUtil.sendBytes(exchange, 200, contentTypeFor(fileName), bytes.get());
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
      Optional<byte[]> pluginOverride = host.studioPlugin().loadWebResource(classicFile);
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
    if (fileName.endsWith(".js")) return "application/javascript; charset=utf-8";
    if (fileName.endsWith(".png")) return "image/png";
    if (fileName.endsWith(".json")) return "application/json; charset=utf-8";
    return "application/octet-stream";
  }
}
