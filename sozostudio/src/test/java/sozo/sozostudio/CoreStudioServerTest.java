package sozo.sozostudio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.SozoStudioPluginRegistry;

/** Pure game-agnostic Core Studio SDK tests (zero game-specific dependencies). */
public final class CoreStudioServerTest {

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void registryFallsBackToGenericStudioPluginWhenNoGamePluginsPresent() {
    SozoStudioPluginRegistry reg = SozoStudioPluginRegistry.loadDefault();
    SozoStudioPlugin plugin = reg.resolve("auto", "unknown");
    assertEquals("generic", plugin.gameId());
    assertEquals("Sozo Studio", plugin.studioTitle());
    assertTrue(plugin.tabs().stream().anyMatch(t -> "palettes".equals(t.id())));
    assertTrue(plugin.tabs().stream().anyMatch(t -> "compare".equals(t.id())));
  }

  @Test
  public void cliParsesCoreFlagsCleanly() throws Exception {
    Path projectDir = tempFolder.newFolder("core-cli-proj").toPath();
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    SozoStudioServer.Config cfg =
        SozoStudioCli.parseArgs(
            new String[] {
              "--project", projectDir.toString(),
              "--game", "generic",
              "--port", "0",
              "--sylph-url", "http://127.0.0.1:9996",
              "--sylph-compare-url", "http://127.0.0.1:9997",
              "--sylph-password", "sylph"
            },
            new PrintStream(baos, true, StandardCharsets.UTF_8));
    assertNotNull(cfg);
    assertEquals("generic", cfg.gameId());
    assertEquals("http://127.0.0.1:9996", cfg.sylphUrl());
    assertEquals("http://127.0.0.1:9997", cfg.sylphCompareUrl());
    assertEquals("sylph", cfg.sylphPassword());
  }

  @Test
  public void corePaletteLabAndDualSylphAbProxyWorkWithoutGamePlugins() throws Exception {
    Path projectDir = tempFolder.newFolder("core-studio-proj").toPath();
    Path palDir = projectDir.resolve("ir/kintsugi/palettes");
    Files.createDirectories(palDir);
    Files.writeString(
        palDir.resolve("pal_demo.json"),
        "{\"color_count\":16,\"colors\":[[\"0x0000\",\"0x0842\",\"0x1084\",\"0x18c6\",\"0x2108\",\"0x1ce7\",\"0x14a5\",\"0x0c63\",\"0x0421\",\"0x0000\",\"0x0000\",\"0x0000\",\"0x0000\",\"0x0002\",\"0x0400\",\"0x0020\"]],\"encoding\":\"bgr555\"}\n",
        StandardCharsets.UTF_8);

    List<String> logA = Collections.synchronizedList(new ArrayList<>());
    List<String> logB = Collections.synchronizedList(new ArrayList<>());
    HttpServer mockA = createMockSylph(logA, "A");
    HttpServer mockB = createMockSylph(logB, "B");
    mockA.start();
    mockB.start();

    try {
      String urlA = "http://127.0.0.1:" + mockA.getAddress().getPort();
      String urlB = "http://127.0.0.1:" + mockB.getAddress().getPort();
      SozoStudioServer.Config cfg =
          SozoStudioServer.Config.forProject(projectDir)
              .withPort(0)
              .withSylphUrl(urlA)
              .withSylphCompareUrl(urlB)
              .withSylphPassword("sylph");

      try (SozoStudioServer server = new SozoStudioServer(cfg)) {
        server.start();
        String base = "http://127.0.0.1:" + server.port();
        HttpClient client = HttpClient.newHttpClient();

        // 1. Primary IDE at / + modular /ide/{shell,editor,play,assist}.{js,css} + preserved /classic/
        HttpResponse<String> htmlResp =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, htmlResp.statusCode());
        assertTrue(htmlResp.body().contains("/ide/shell.js"));
        assertTrue(htmlResp.body().contains("/ide/editor.css"));
        assertTrue(htmlResp.body().contains("/ide/play.css"));
        assertTrue(htmlResp.body().contains("/ide/assist.css"));

        for (String asset :
            List.of(
                "/ide/shell.js",
                "/ide/shell.css",
                "/ide/editor.js",
                "/ide/editor.css",
                "/ide/play.js",
                "/ide/play.css",
                "/ide/assist.js",
                "/ide/assist.css")) {
          HttpResponse<String> aResp =
              client.send(
                  HttpRequest.newBuilder(URI.create(base + asset)).GET().build(),
                  HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
          assertEquals("Expected 200 for " + asset, 200, aResp.statusCode());
        }

        HttpResponse<String> classicHtml =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/classic/")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, classicHtml.statusCode());
        assertTrue(classicHtml.body().contains("/classic/style.css"));
        assertTrue(classicHtml.body().contains("/classic/app.js"));
        assertEquals(
            200,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/classic/style.css")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
        assertEquals(
            200,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/classic/app.js")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());

        // 2. /api/status
        HttpResponse<String> statusResp =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/status")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, statusResp.statusCode());
        JsonObject status = JsonParser.parseObject(statusResp.body());
        assertTrue(status.getBool("sylph_enabled"));
        assertTrue(status.getBool("sylph_compare_enabled"));
        assertTrue(status.getBool("sylph_password_configured"));

        // 3. Generic BGR555 palette list, save, and live CGRAM poke
        HttpResponse<String> listResp =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/palettes")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, listResp.statusCode());
        JsonArray pals = JsonParser.parseObject(listResp.body()).getArray("palettes");
        assertEquals(1, pals.size());
        assertEquals("pal_demo", pals.get(0).asObject().getString("id"));

        HttpResponse<String> pokeResp =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/palettes/pal_demo/poke"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"target\":\"b\",\"cgram_start\":16}", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, pokeResp.statusCode());
        assertTrue(
            logB.stream()
                .anyMatch(s -> s.contains("pwd=sylph") && s.contains("\"sylph_mem\"") && s.contains("\"cgram\"")));

        // 4. Unsafe Sylph tool & arbitrary file operations blocked with 403; named save/load allowed
        HttpResponse<String> blocked =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"tool\":\"sylph_cmd\",\"args\":{}}", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(403, blocked.statusCode());

        HttpResponse<String> blockedImport =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"tool\":\"sylph_state\",\"args\":{\"op\":\"import\",\"slot\":\"/tmp/x.state\"}}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(403, blockedImport.statusCode());

        HttpResponse<String> allowedNamedSave =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"tool\":\"sylph_state\",\"args\":{\"op\":\"save\",\"slot\":\"boss_door\"}}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, allowedNamedSave.statusCode());

        HttpResponse<String> blockedReloadOutsideBuild =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"tool\":\"sylph_reload_rom\",\"args\":{\"path\":\"/etc/passwd\"}}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(403, blockedReloadOutsideBuild.statusCode());

        // sylph_sim with commit != "none" must be rejected with 403; commit="none" allowed
        HttpResponse<String> blockedSimCommit =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"tool\":\"sylph_sim\",\"args\":{\"from_slot\":\"s1\",\"candidates\":[\"A*2\"],\"commit\":\"first\"}}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(403, blockedSimCommit.statusCode());

        HttpResponse<String> blockedSimAutoCommit =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"tool\":\"sylph_sim\",\"args\":{\"from_slot\":\"s1\",\"candidates\":[\"A*2\"],\"auto_commit\":true}}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(403, blockedSimAutoCommit.statusCode());

        HttpResponse<String> allowedSimNone =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"tool\":\"sylph_sim\",\"args\":{\"from_slot\":\"s1\",\"candidates\":[\"A*2\"],\"commit\":\"none\"}}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, allowedSimNone.statusCode());

        // 4b. Fallback IDE resource discovery, optimistic revision save & 409 stale detection
        Path modsLua = projectDir.resolve("mods/lua");
        Files.createDirectories(modsLua);
        Files.writeString(modsLua.resolve("hello.lua"), "-- v1\n", StandardCharsets.UTF_8);

        HttpResponse<String> resList =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/ide/resources")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, resList.statusCode());
        JsonArray resources = JsonParser.parseObject(resList.body()).getArray("resources");
        assertTrue(resources.size() >= 2);

        String luaId = "core:mod:lua/hello.lua";
        HttpResponse<String> resDetail =
            client.send(
                HttpRequest.newBuilder(
                        URI.create(
                            base
                                + "/api/ide/resource?id="
                                + java.net.URLEncoder.encode(luaId, StandardCharsets.UTF_8)))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, resDetail.statusCode());
        JsonObject detail = JsonParser.parseObject(resDetail.body());
        assertEquals("lua", detail.getString("language"));
        assertTrue(detail.getBool("editable"));
        String rev1 = detail.getString("revision");

        HttpResponse<String> saveOk =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/ide/resource"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"id\":\"" + luaId + "\",\"text\":\"-- v2\\n\",\"revision\":\"" + rev1 + "\"}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, saveOk.statusCode());
        assertEquals("-- v2\n", Files.readString(modsLua.resolve("hello.lua"), StandardCharsets.UTF_8));

        // Re-submitting stale rev1 must return 409 Conflict
        HttpResponse<String> saveStale =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/ide/resource"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"id\":\"" + luaId + "\",\"text\":\"-- stale\\n\",\"revision\":\"" + rev1 + "\"}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(409, saveStale.statusCode());

        // 5. Embedded iframe proxy rewrites paths & injects X-Sylph-Password
        HttpResponse<String> embedB =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/embed/sylph-b/?view=play&embed=1&muted=1"))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, embedB.statusCode());
        assertTrue(embedB.body().contains("'/embed/sylph-b/api/play/input'"));
        assertTrue(embedB.body().contains("'/embed/sylph-b/events'"));

        // 6. Sync State A -> B
        HttpResponse<String> syncResp =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/sync-ab"))
                    .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, syncResp.statusCode());
        assertTrue(logA.stream().anyMatch(s -> s.contains("\"export\"")));
        assertTrue(logB.stream().anyMatch(s -> s.contains("\"import\"")));
      }
    } finally {
      mockA.stop(0);
      mockB.stop(0);
    }
  }

  private static HttpServer createMockSylph(List<String> log, String tag) throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/",
        ex -> {
          String pwd = ex.getRequestHeaders().getFirst("X-Sylph-Password");
          String path = ex.getRequestURI().getRawPath();
          String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          log.add(tag + " " + path + " pwd=" + pwd + " body=" + body);
          if ("/".equals(path)) {
            byte[] html =
                "<html><script>fetch('/api/play/input'); new EventSource('/events');</script></html>"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, html.length);
            ex.getResponseBody().write(html);
          } else {
            byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
          }
          ex.close();
        });
    return s;
  }
}
