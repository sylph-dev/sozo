package sozo.sozostudio;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.sozostudio.SozoStudioServer.Config;

public final class StudioAuthTest {
  private static final String FORM = "password=local%26test";
  private final HttpClient client = HttpClient.newHttpClient();
  @Rule public final TemporaryFolder project = new TemporaryFolder();

  private Config config() {
    return Config.forProject(project.getRoot().toPath())
        .withPassword("local&test")
        .withPort(0)
        .withSylphPassword("upstream-only");
  }

  private HttpResponse<String> request(
      SozoStudioServer server, String path, String cookie, String body, String origin)
      throws Exception {
    HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(server.baseUrl() + path));
    if (cookie != null) req.header("Cookie", cookie);
    if (origin != null) req.header("Origin", origin);
    if (body != null)
      req.header("Content-Type", "application/x-www-form-urlencoded")
          .POST(HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> response = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    assertFalse(response.body().contains("local&test"));
    assertFalse(response.body().contains("upstream-only"));
    return response;
  }

  private String login(SozoStudioServer server) throws Exception {
    HttpResponse<String> response = request(server, "/login", null, FORM, server.baseUrl());
    assertEquals(303, response.statusCode());
    assertEquals("/", response.headers().firstValue("Location").orElseThrow());
    String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
    assertTrue(cookie.startsWith("studio_session_" + server.port() + "="));
    assertTrue(cookie.contains("HttpOnly"));
    assertTrue(cookie.contains("SameSite=Strict"));
    assertTrue(cookie.contains("Max-Age=28800"));
    assertFalse(cookie.contains("Domain="));
    return cookie.split(";", 2)[0];
  }

  @Test
  public void gatePrecedesEveryDispatcherAndRevokesSessions() throws Exception {
    try (SozoStudioServer server = new SozoStudioServer(config());
        SozoStudioServer other = new SozoStudioServer(config())) {
      server.start();
      other.start();
      assertEquals(303, request(server, "/", null, null, null).statusCode());
      assertEquals(200, request(server, "/login", null, null, null).statusCode());
      for (String path :
          List.of(
              "/classic/",
              "/classic/plugin/a",
              "/plugin/a",
              "/ide/shell.js",
              "/api/status",
              "/api/research/notes",
              "/api/sylph/tool",
              "/embed/sylph-a/events",
              "/embed/sylph-b/api/play/stream",
              "/unknown")) {
        assertEquals(path, 401, request(server, path, null, null, null).statusCode());
      }
      assertEquals(401, request(server, "/api/ide/resource", null, "", null).statusCode());
      assertEquals(
          400, request(server, "/login?password=not-accepted", null, FORM, null).statusCode());
      assertEquals(
          401, request(server, "/login", null, "password=upstream-only", null).statusCode());
      String foreign = "https://unrelated.invalid";
      assertEquals(403, request(server, "/login", null, FORM, foreign).statusCode());
      String cookie = login(server);
      assertNotEquals(cookie, login(server));
      assertEquals(401, request(other, "/api/status", cookie, null, null).statusCode());
      assertTrue(request(server, "/", cookie, null, null).body().contains("/logout"));
      assertEquals(200, request(server, "/api/status", cookie, null, null).statusCode());
      assertEquals(403, request(server, "/api/ide/resource", cookie, "", foreign).statusCode());
      assertEquals(403, request(server, "/logout", cookie, "", "null").statusCode());
      assertEquals(405, request(server, "/logout", cookie, null, null).statusCode());
      HttpResponse<String> logout = request(server, "/logout", cookie, "", null);
      assertEquals(303, logout.statusCode());
      assertTrue(logout.headers().firstValue("Set-Cookie").orElseThrow().contains("Max-Age=0"));
      assertEquals(401, request(server, "/api/status", cookie, null, null).statusCode());
    }
  }

  @Test
  public void loopbackDefaultsAndCliSecrets() throws Exception {
    Config parsed =
        SozoStudioCli.parseArgs(
            new String[] {
              "--project",
              project.getRoot().toString(),
              "--password",
              "local&test",
              "--sylph-password",
              "upstream-only"
            },
            System.out);
    assertEquals("127.0.0.1", parsed.host());
    assertEquals("local&test", parsed.withGameId("generic").withPort(0).password());
    assertEquals("upstream-only", parsed.sylphPassword());
    assertFalse(parsed.toString().contains("local&test"));
    assertFalse(parsed.toString().contains("upstream-only"));
    assertFalse(
        assertThrows(
                SozoStudioCli.UsageException.class,
                () -> SozoStudioCli.parseArgs(new String[] {"--password=local&test"}, System.out))
            .getMessage()
            .contains("local&test"));
    assertFalse(
        assertThrows(
                IllegalArgumentException.class, () -> config().withSylphPassword("upstream-only\n"))
            .getMessage()
            .contains("upstream-only"));
    assertThrows(IllegalArgumentException.class, () -> config().withPassword(" "));
    assertThrows(
        IllegalArgumentException.class,
        () -> config().withSylphUrl("http://user:pass@example.org"));
    for (String invalid :
        List.of(
            "*",
            "https://*.example.org",
            "http://example.org",
            "https://example.org/path",
            "https://example.org?query",
            "https://user@example.org")) {
      assertThrows(IllegalArgumentException.class, () -> StudioAuth.validateOrigin(invalid));
    }
    Config wildcard =
        new Config(
            project.getRoot().toPath(), null, null, null, null, null, null, null, "*", 0, null);
    assertThrows(IOException.class, () -> new SozoStudioServer(wildcard));
    assertThrows(
        IOException.class, () -> new SozoStudioServer(wildcard.withPassword("local&test")));
    try (SozoStudioServer local = new SozoStudioServer(config().withPassword(null))) {
      local.start();
      assertEquals(200, request(local, "/api/status", null, null, null).statusCode());
      assertEquals(
          403, request(local, "/api/ide/resource", null, "", "https://other.invalid").statusCode());
    }
  }

  @Test
  public void absoluteServerSideExpiry() {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    Clock clock =
        new Clock() {
          @Override
          public Instant instant() {
            return now.get();
          }

          @Override
          public ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
          }
        };
    StudioAuth auth = new StudioAuth(config(), clock);
    String token = auth.issue();
    assertTrue(auth.valid(token));
    now.set(Instant.EPOCH.plusSeconds(28800));
    assertFalse(auth.valid(token));
  }

  @Test
  public void externalOriginUsesOnlyConfiguredAuthority() throws Exception {
    Config parsed =
        SozoStudioCli.parseArgs(
            new String[] {
              "--project",
              project.getRoot().toString(),
              "--password",
              "local&test",
              "--public-origin",
              "https://studio.example.org"
            },
            System.out);
    try (SozoStudioServer server = new SozoStudioServer(parsed.withPort(0))) {
      server.start();
      String host = "studio.example.org";
      assertTrue(
          publicLogin(server, "invalid.example.org", server.baseUrl()).startsWith("HTTP/1.1 403"));
      assertTrue(publicLogin(server, host, null).startsWith("HTTP/1.1 403"));
      assertTrue(publicLogin(server, host, "http://" + host).startsWith("HTTP/1.1 403"));
      String response = publicLogin(server, host, server.baseUrl());
      assertTrue(response.startsWith("HTTP/1.1 303"));
      assertTrue(response.contains("__Host-studio_session_"));
      assertTrue(response.contains("; Secure"));
    }
  }

  // Exercise an ingress-preserved Host on an ephemeral local listener without changing JVM policy.
  private static String publicLogin(SozoStudioServer server, String host, String origin)
      throws IOException {
    try (Socket socket = new Socket("127.0.0.1", server.port())) {
      socket.setSoTimeout(5000);
      String request =
          "POST /login HTTP/1.1\r\nHost: "
              + host
              + "\r\nConnection: close\r\n"
              + (origin == null ? "" : "Origin: " + origin + "\r\n")
              + "X-Forwarded-Host: studio.example.org\r\nX-Forwarded-Proto: https\r\n"
              + "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: "
              + FORM.length()
              + "\r\n\r\n"
              + FORM;
      socket.getOutputStream().write(request.getBytes(US_ASCII));
      return new String(socket.getInputStream().readAllBytes(), US_ASCII);
    }
  }

  @Test
  public void streamsKeepNoBufferingAndOnlyForwardUpstreamCredential() throws Exception {
    HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    upstream.createContext(
        "/",
        exchange -> {
          try {
            boolean expected =
                "upstream-only".equals(exchange.getRequestHeaders().getFirst("X-Sylph-Password"))
                    && !exchange.getRequestHeaders().containsKey("Cookie");
            exchange.sendResponseHeaders(expected ? 200 : 403, 1);
            exchange.getResponseBody().write('x');
          } finally {
            exchange.close();
          }
        });
    upstream.start();
    String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
    try (SozoStudioServer server = new SozoStudioServer(config().withSylphUrl(url))) {
      server.start();
      String cookie = login(server);
      for (String path : List.of("/events", "/api/play/stream")) {
        HttpResponse<String> response =
            request(server, "/embed/sylph-a" + path, cookie, null, null);
        assertEquals(200, response.statusCode());
        assertEquals("no", response.headers().firstValue("X-Accel-Buffering").orElseThrow());
        assertEquals("x", response.body());
      }
    } finally {
      upstream.stop(0);
    }
  }
}
