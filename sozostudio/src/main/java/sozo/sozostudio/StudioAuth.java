package sozo.sozostudio;

import static java.nio.charset.StandardCharsets.UTF_8;
import static sozo.sozostudio.StudioHttpUtil.sendError;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-listener authentication boundary, before any plugin, asset or proxy dispatch. */
final class StudioAuth {
  private static final Duration LIFETIME = Duration.ofHours(8);
  private static final int MAX_SESSIONS = 256;
  private static final int MAX_FORM_BYTES = 8192;
  private final Map<String, Instant> sessions = new LinkedHashMap<>();
  private final SecureRandom random = new SecureRandom();
  private final String publicOrigin;
  private final byte[] password;
  private final Clock clock;

  StudioAuth(SozoStudioServer.Config config) {
    this(config, Clock.systemUTC());
  }

  StudioAuth(SozoStudioServer.Config config, Clock clock) {
    this.clock = clock;
    publicOrigin = config.publicOrigin();
    password = config.password() == null ? null : config.password().getBytes(UTF_8);
  }

  static String validateOrigin(String origin) {
    URI uri;
    try {
      uri = URI.create(origin);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid --public-origin");
    }
    if (uri.getHost() == null
        || uri.getPort() == 0
        || uri.getPort() > 65535
        || !origin.equals(
            "https://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort()))) {
      throw new IllegalArgumentException(
          "--public-origin must be https://host[:port] without a path");
    }
    return uri.getPort() == 443 ? "https://" + uri.getHost() : origin;
  }

  boolean allow(HttpExchange exchange) throws IOException {
    Headers response = exchange.getResponseHeaders();
    response.set("Cache-Control", "no-store");
    response.set("Referrer-Policy", "same-origin");
    response.set("X-Frame-Options", "SAMEORIGIN");
    String method = exchange.getRequestMethod();
    boolean read = method.equals("GET") || method.equals("HEAD");
    if (!validRequest(exchange, read)) {
      sendError(exchange, 403, "Request origin not allowed");
      return false;
    }
    if (password == null) return true;
    String path = exchange.getRequestURI().getRawPath();
    if ("/login".equals(path)) {
      if (exchange.getRequestURI().getRawQuery() != null) {
        sendError(exchange, 400, "Login does not accept query parameters");
      } else if (read) {
        loginPage(exchange, false);
      } else if (method.equals("POST")) {
        login(exchange);
      } else {
        sendError(exchange, 405, "Use GET or POST");
      }
      return false;
    }
    if (!authenticated(exchange)) {
      if (read && ("/".equals(path) || "/index.html".equals(path))) redirect(exchange, "/login");
      else sendError(exchange, 401, "Sign in to Studio");
      return false;
    }
    if ("/logout".equals(path)) {
      if (method.equals("POST")) {
        revoke(token(exchange));
        setCookie(exchange, "", 0);
        redirect(exchange, "/login");
      } else {
        sendError(exchange, 405, "Use POST");
      }
      return false;
    }
    return true;
  }

  // Never derive the public origin or cookie security from forwarded headers. Direct HTTP
  // accepts only local authorities, even when authentication is disabled (DNS rebinding).
  private boolean validRequest(HttpExchange exchange, boolean read) {
    Headers headers = exchange.getRequestHeaders();
    if (headers.getOrDefault("Host", List.of()).size() != 1) return false;
    String host = headers.getFirst("Host");
    String expected = publicOrigin;
    if (expected != null) {
      if (!expected.equalsIgnoreCase("https://" + host)) return false;
    } else {
      String address = exchange.getLocalAddress().getAddress().getHostAddress();
      if (address.contains(":")) address = "[" + address + "]";
      int port = exchange.getLocalAddress().getPort();
      String suffix = port == 80 ? "" : ":" + port;
      if (!(address + suffix).equalsIgnoreCase(host)
          && !("localhost" + suffix).equalsIgnoreCase(host)
          && !(address.equals("[0:0:0:0:0:0:0:1]") && ("[::1]" + suffix).equals(host)))
        return false;
      expected = "http://" + host;
    }
    if (read) return true;
    List<String> origins = headers.get("Origin");
    String site = headers.getFirst("Sec-Fetch-Site");
    if (site != null && !site.equals("same-origin")) return false;
    if (origins != null) return origins.size() == 1 && expected.equalsIgnoreCase(origins.get(0));
    // Local non-browser tooling may omit Origin. Never infer local access from a proxy hop.
    return publicOrigin == null
        && site == null
        && !headers.containsKey("Referer")
        && exchange.getRemoteAddress().getAddress().isLoopbackAddress();
  }

  private void login(HttpExchange exchange) throws IOException {
    String type = exchange.getRequestHeaders().getFirst("Content-Type");
    if (type == null
        || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/x-www-form-urlencoded")) {
      sendError(exchange, 415, "Use a login form");
      return;
    }
    byte[] bytes = exchange.getRequestBody().readNBytes(MAX_FORM_BYTES + 1);
    if (bytes.length > MAX_FORM_BYTES) {
      sendError(exchange, 413, "Login form too large");
      return;
    }
    String body = new String(bytes, UTF_8);
    String supplied;
    try {
      if (!body.startsWith("password=") || body.contains("&")) throw new IllegalArgumentException();
      supplied = URLDecoder.decode(body.substring("password=".length()), UTF_8);
    } catch (IllegalArgumentException e) {
      sendError(exchange, 400, "Invalid login form");
      return;
    }
    if (!MessageDigest.isEqual(password, supplied.getBytes(UTF_8))) {
      loginPage(exchange, true);
      return;
    }
    revoke(token(exchange));
    setCookie(exchange, issue(), LIFETIME.toSeconds());
    redirect(exchange, "/");
  }

  private static void redirect(HttpExchange exchange, String location) throws IOException {
    exchange.getResponseHeaders().set("Location", location);
    exchange.sendResponseHeaders(303, -1);
  }

  private String cookieName(HttpExchange exchange) {
    return (publicOrigin == null ? "" : "__Host-")
        + "studio_session_"
        + exchange.getLocalAddress().getPort();
  }

  private void setCookie(HttpExchange exchange, String id, long age) {
    exchange
        .getResponseHeaders()
        .set(
            "Set-Cookie",
            cookieName(exchange)
                + "="
                + id
                + "; Path=/; Max-Age="
                + age
                + "; HttpOnly; SameSite=Strict"
                + (publicOrigin == null ? "" : "; Secure"));
  }

  private String token(HttpExchange exchange) {
    String prefix = cookieName(exchange) + "=";
    for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", List.of())) {
      for (String part : header.split(";")) {
        String cookie = part.trim();
        if (cookie.startsWith(prefix)) return cookie.substring(prefix.length());
      }
    }
    return null;
  }

  boolean authenticated(HttpExchange exchange) {
    return password == null || valid(token(exchange));
  }

  synchronized String issue() {
    Instant now = clock.instant();
    sessions.values().removeIf(expiry -> !now.isBefore(expiry));
    if (sessions.size() >= MAX_SESSIONS) sessions.remove(sessions.keySet().iterator().next());
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    String id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    sessions.put(id, now.plus(LIFETIME));
    return id;
  }

  synchronized boolean valid(String id) {
    Instant expiry = sessions.get(id);
    return expiry != null && clock.instant().isBefore(expiry);
  }

  private synchronized void revoke(String id) {
    sessions.remove(id);
  }

  private static void loginPage(HttpExchange exchange, boolean failed) throws IOException {
    exchange
        .getResponseHeaders()
        .set(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none';"
                + " frame-ancestors 'none'");
    String html =
        """
        <!doctype html><html lang=en><meta charset=utf-8>
        <meta name=viewport content="width=device-width, initial-scale=1">
        <title>Sign in · Sozo Studio</title>
        <style>
          *{box-sizing:border-box}body{margin:0;display:grid;place-items:center;min-height:100dvh;
          background:#11171c;color:#eef4f5;font:1rem/1.5 system-ui,sans-serif;color-scheme:dark}
          main{width:min(22rem,90vw)}h1{font-size:1.65rem;letter-spacing:-.035em;margin:0 0 1.5rem}
          input,button{font:inherit;display:block;width:100%;padding:.7rem;border-radius:.4rem}
          input{border:1px solid #63747f;background:#1a252d;margin:.4rem 0 1rem}
          button{cursor:pointer;border:0;background:#89dfcb;color:#102128;font-weight:650}
          button:hover{background:#b0f2e3}p{color:#ffb8aa}
        </style><main><h1>Sozo Studio</h1><form method=post action=/login>
        <label>Password<input type=password name=password autocomplete=current-password required autofocus></label>
        %s<button>Sign in</button></form></main></html>
        """
            .replace("%s", failed ? "<p role=alert>Incorrect password. Try again.</p>" : "");
    StudioHttpUtil.sendBytes(
        exchange, failed ? 401 : 200, "text/html; charset=utf-8", html.getBytes(UTF_8));
  }
}
