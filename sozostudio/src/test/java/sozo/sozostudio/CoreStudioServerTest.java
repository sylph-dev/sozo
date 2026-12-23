package sozo.sozostudio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.SozoStudioPluginRegistry;
import sozo.sozostudio.plugin.StudioSession;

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

  @Test
  public void romSwapProxyPackAndReloadModesAndSylphReloadToolValidation() throws Exception {
    Path projectDir = tempFolder.newFolder("rom-swap-proj").toPath();
    Path buildDir = projectDir.resolve("build");
    Files.createDirectories(buildDir);
    Path baseRom = projectDir.resolve("base.sfc");
    Files.write(baseRom, new byte[64]);
    Path packedRom = buildDir.resolve("packed_out.sfc");
    Files.write(packedRom, new byte[128]);

    AtomicInteger packCalls = new AtomicInteger();
    SozoStudioPlugin packPlugin =
        new SozoStudioPlugin() {
          @Override
          public String gameId() {
            return "pack-fixture";
          }

          @Override
          public String studioTitle() {
            return "Pack Fixture";
          }

          @Override
          public String subtitle() {
            return "Test";
          }

          @Override
          public String brandAccent() {
            return "#4c9be8";
          }

          @Override
          public List<StudioTabSpec> tabs() {
            return List.of();
          }

          @Override
          public List<PaletteTarget> featuredPalettes() {
            return List.of();
          }

          @Override
          public List<String> budgetNotes() {
            return List.of();
          }

          @Override
          public StudioSession createSession(SozoStudioServer.Config config) {
            return new StudioSession() {
              @Override
              public boolean supportsPackRom() {
                return true;
              }

              @Override
              public Optional<PackOutcomeSummary> packRom(JsonObject requestBody) {
                packCalls.incrementAndGet();
                return Optional.of(
                    new PackOutcomeSummary(packedRom, 128L, 0x1234, true, "deadbeef", 12L));
              }
            };
          }
        };

    List<RecordedSwap> swapsA = Collections.synchronizedList(new ArrayList<>());
    List<RecordedSwap> swapsB = Collections.synchronizedList(new ArrayList<>());
    HttpServer mockA = createSwapMockSylph(swapsA, "alpha.sfc");
    HttpServer mockB = createSwapMockSylph(swapsB, "beta.sfc");
    mockA.start();
    mockB.start();

    try {
      String urlA = "http://127.0.0.1:" + mockA.getAddress().getPort();
      String urlB = "http://127.0.0.1:" + mockB.getAddress().getPort();
      SozoStudioServer.Config cfg =
          SozoStudioServer.Config.forProject(projectDir)
              .withPort(0)
              .withBaseRomPath(baseRom)
              .withSylphUrl(urlA)
              .withSylphCompareUrl(urlB)
              .withSylphPassword("sylph");

      try (SozoStudioServer server = new SozoStudioServer(cfg, packPlugin)) {
        server.start();
        String base = server.baseUrl();
        HttpClient client = HttpClient.newHttpClient();

        // 1. JSON reload: default current + keep_state omits path
        HttpResponse<String> r1 =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, r1.statusCode());
        JsonObject r1Json = JsonParser.parseObject(r1.body());
        assertTrue(r1Json.getBool("ok"));
        assertEquals("keep_state", r1Json.getString("mode"));
        RecordedSwap s1 = swapsA.get(swapsA.size() - 1);
        assertEquals("/api/rom/swap", s1.path);
        assertEquals("sylph", s1.password);
        JsonObject fwd1 = JsonParser.parseObject(new String(s1.body, StandardCharsets.UTF_8));
        assertFalse(fwd1.containsKey("path"));
        assertEquals("keep_state", fwd1.getString("mode"));
        assertTrue(fwd1.getBool("allow_rom_mismatch"));

        // 2. JSON reload: source="base", mode="cold_boot", allow_rom_mismatch=false on Target B
        HttpResponse<String> r2 =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph-b/rom/swap"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"source\":\"base\",\"mode\":\"cold_boot\",\"allow_rom_mismatch\":false}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, r2.statusCode());
        RecordedSwap s2 = swapsB.get(swapsB.size() - 1);
        JsonObject fwd2 = JsonParser.parseObject(new String(s2.body, StandardCharsets.UTF_8));
        assertEquals(baseRom.toAbsolutePath().normalize().toString(), fwd2.getString("path"));
        assertEquals("cold_boot", fwd2.getString("mode"));
        assertFalse(fwd2.getBool("allow_rom_mismatch"));

        // 3. JSON reload: load_state with safe slot
        HttpResponse<String> r3 =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"source\":\"current\",\"mode\":\"load_state\",\"slot\":\"cp_01\"}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, r3.statusCode());
        JsonObject fwd3 =
            JsonParser.parseObject(
                new String(swapsA.get(swapsA.size() - 1).body, StandardCharsets.UTF_8));
        assertEquals("load_state", fwd3.getString("mode"));
        assertEquals("cp_01", fwd3.getString("slot"));

        // 4. source="packed" fails with 400 before any pack
        HttpResponse<String> packedBefore =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"source\":\"packed\"}", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(400, packedBefore.statusCode());

        // 5. Validation errors: client path, bad mode, missing/unsafe slot, bad source -> 400
        for (String badBody :
            List.of(
                "{\"path\":\"/etc/passwd\"}",
                "{\"source\":\"disk\"}",
                "{\"mode\":\"invalid_mode\"}",
                "{\"mode\":\"load_state\"}",
                "{\"mode\":\"load_state\",\"slot\":\"../evil\"}")) {
          HttpResponse<String> bad =
              client.send(
                  HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                      .header("Content-Type", "application/json")
                      .POST(HttpRequest.BodyPublishers.ofString(badBody, StandardCharsets.UTF_8))
                      .build(),
                  HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
          assertEquals("Expected 400 for " + badBody, 400, bad.statusCode());
        }

        // 6. Unsupported Content-Type -> 415
        HttpResponse<String> badCt =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                    .header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString("hi", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(415, badCt.statusCode());

        // 7. Binary upload swap with custom sanitized headers
        byte[] romBytes = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05};
        HttpResponse<String> binOk =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                    .header("Content-Type", "application/octet-stream")
                    .header("X-Sylph-Rom-Name", "My Hack (v1).sfc")
                    .header("X-Sylph-Reload-Mode", "load_state")
                    .header("X-Sylph-Slot", "slot_a")
                    .header("X-Sylph-Allow-Rom-Mismatch", "false")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(romBytes))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, binOk.statusCode());
        RecordedSwap binRec = swapsA.get(swapsA.size() - 1);
        assertEquals("sylph", binRec.password);
        assertEquals("My_Hack__v1_.sfc", binRec.romName);
        assertEquals("load_state", binRec.reloadMode);
        assertEquals("slot_a", binRec.slot);
        assertEquals("false", binRec.allowMismatch);
        assertEquals(romBytes.length, binRec.body.length);

        // 8. Binary upload defaults & validation (empty, bad filename, bad mode, bad slot)
        HttpResponse<String> binDef =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph-b/rom/swap"))
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(romBytes))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, binDef.statusCode());
        RecordedSwap binDefRec = swapsB.get(swapsB.size() - 1);
        assertEquals("swapped.sfc", binDefRec.romName);
        assertEquals("keep_state", binDefRec.reloadMode);
        assertEquals("true", binDefRec.allowMismatch);

        assertEquals(
            400,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                        .header("Content-Type", "application/octet-stream")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[0]))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());

        for (String badName : List.of("../evil.sfc", "dir/a.sfc", "a\\b.sfc", "bad.txt", ".sfc")) {
          assertEquals(
              "Expected 400 for bad name " + badName,
              400,
              client
                  .send(
                      HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                          .header("Content-Type", "application/octet-stream")
                          .header("X-Sylph-Rom-Name", badName)
                          .POST(HttpRequest.BodyPublishers.ofByteArray(romBytes))
                          .build(),
                      HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                  .statusCode());
        }

        assertEquals(
            400,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                        .header("Content-Type", "application/octet-stream")
                        .header("X-Sylph-Reload-Mode", "bogus")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(romBytes))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());

        assertEquals(
            400,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                        .header("Content-Type", "application/octet-stream")
                        .header("X-Sylph-Reload-Mode", "load_state")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(romBytes))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());

        // 9. Oversized > 16 MiB binary upload -> 413 (both early Content-Length & streaming cap)
        String oversizedResp = sendRawOversizedHeader(server.port(), "/api/sylph/rom/swap", 16 * 1024 * 1024 + 1);
        assertTrue("Expected 413, got: " + oversizedResp, oversizedResp.startsWith("HTTP/1.1 413"));
        String chunkedOversizedResp =
            sendChunkedOversizedUpload(server.port(), "/api/sylph/rom/swap", 16 * 1024 * 1024 + 1);
        assertTrue("Expected 413 on chunked overflow, got: " + chunkedOversizedResp, chunkedOversizedResp.startsWith("HTTP/1.1 413"));

        // 10. Pack & Reload validates mode/slot BEFORE packing
        assertEquals(0, packCalls.get());
        assertEquals(
            400,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/pack-and-reload"))
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                "{\"mode\":\"bogus\"}", StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
        assertEquals(
            400,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/pack-and-reload"))
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                "{\"mode\":\"load_state\"}", StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
        assertEquals(0, packCalls.get());

        // Valid Pack & Reload with load_state surfaces metadata and records lastPackedRom
        HttpResponse<String> packOk =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/pack-and-reload"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"target\":\"a\",\"mode\":\"load_state\",\"slot\":\"cp_pack\",\"allow_rom_mismatch\":false}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, packOk.statusCode());
        assertEquals(1, packCalls.get());
        JsonObject packJson = JsonParser.parseObject(packOk.body());
        assertTrue(packJson.getBool("reloaded"));
        assertEquals("load_state", packJson.getString("mode"));
        assertEquals("cp_pack", packJson.getString("loaded_slot"));
        assertEquals("alpha.sfc", packJson.getString("rom_name"));
        assertEquals(77L, packJson.getLong("frame"));
        assertEquals("hash77", packJson.getString("state_hash"));

        // Now source="packed" resolves to the last packed ROM
        HttpResponse<String> packedAfter =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"source\":\"packed\",\"mode\":\"cold_boot\"}",
                            StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, packedAfter.statusCode());
        JsonObject fwdPacked =
            JsonParser.parseObject(
                new String(swapsA.get(swapsA.size() - 1).body, StandardCharsets.UTF_8));
        assertEquals(packedRom.toAbsolutePath().normalize().toString(), fwdPacked.getString("path"));

        // 11. sylph_reload_rom via /api/sylph/tool: omitted path allowed, mode/slot validated
        assertEquals(
            200,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                "{\"tool\":\"sylph_reload_rom\",\"args\":{\"mode\":\"cold_boot\"}}",
                                StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
        assertEquals(
            200,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                "{\"tool\":\"sylph_reload_rom\",\"args\":{\"path\":\"\",\"mode\":\"load_state\",\"slot\":\"cp_ok\"}}",
                                StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
        assertEquals(
            403,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                "{\"tool\":\"sylph_reload_rom\",\"args\":{\"mode\":\"bad\"}}",
                                StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
        assertEquals(
            403,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                "{\"tool\":\"sylph_reload_rom\",\"args\":{\"mode\":\"load_state\"}}",
                                StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
        assertEquals(
            403,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/tool"))
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                "{\"tool\":\"sylph_reload_rom\",\"args\":{\"mode\":\"load_state\",\"slot\":\"../x\"}}",
                                StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
      }

      // 12. Auth (401 anon, 403 bad Origin) & 503 when Target B disabled
      SozoStudioServer.Config authCfg =
          SozoStudioServer.Config.forProject(projectDir)
              .withPort(0)
              .withSylphUrl(urlA)
              .withSylphPassword("sylph")
              .withPassword("secret-pass");
      try (SozoStudioServer authServer = new SozoStudioServer(authCfg)) {
        authServer.start();
        String base = authServer.baseUrl();
        HttpClient client = HttpClient.newHttpClient();

        // 401 unauthenticated
        assertEquals(
            401,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());

        // Login
        HttpResponse<String> login =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/login"))
                    .header("Origin", base)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "password=secret-pass", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(303, login.statusCode());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];

        // 403 wrong Origin
        assertEquals(
            403,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                        .header("Cookie", cookie)
                        .header("Origin", "https://evil.invalid")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());

        // 200 with valid session + exact Origin
        assertEquals(
            200,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph/rom/swap"))
                        .header("Cookie", cookie)
                        .header("Origin", base)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());

        // 503 when Target B disabled
        assertEquals(
            503,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/sylph-b/rom/swap"))
                        .header("Cookie", cookie)
                        .header("Origin", base)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .statusCode());
      }
    } finally {
      mockA.stop(0);
      mockB.stop(0);
    }
  }

  private record RecordedSwap(
      String path,
      String password,
      String contentType,
      String romName,
      String reloadMode,
      String slot,
      String allowMismatch,
      byte[] body) {}

  private static HttpServer createSwapMockSylph(List<RecordedSwap> log, String defaultRomName)
      throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext(
        "/",
        ex -> {
          String path = ex.getRequestURI().getRawPath();
          String pwd = ex.getRequestHeaders().getFirst("X-Sylph-Password");
          String ct = ex.getRequestHeaders().getFirst("Content-Type");
          String romName = ex.getRequestHeaders().getFirst("X-Sylph-Rom-Name");
          String reloadMode = ex.getRequestHeaders().getFirst("X-Sylph-Reload-Mode");
          String slot = ex.getRequestHeaders().getFirst("X-Sylph-Slot");
          String allowMismatch = ex.getRequestHeaders().getFirst("X-Sylph-Allow-Rom-Mismatch");
          byte[] body = ex.getRequestBody().readAllBytes();
          log.add(new RecordedSwap(path, pwd, ct, romName, reloadMode, slot, allowMismatch, body));

          String resp;
          if ("/api/rom/swap".equals(path)) {
            String usedMode = reloadMode != null ? reloadMode : "keep_state";
            String usedSlot = slot;
            if (ct != null && ct.contains("application/json")) {
              JsonObject j = JsonParser.parseObject(new String(body, StandardCharsets.UTF_8));
              usedMode = j.getOptionalString("mode") != null ? j.getOptionalString("mode") : "keep_state";
              usedSlot = j.getOptionalString("slot");
            }
            String name = romName != null ? romName : defaultRomName;
            JsonObject.Builder rb =
                JsonObject.builder()
                    .put("frame", 42)
                    .put("mode", usedMode)
                    .put("ok", true)
                    .put("rom_name", name)
                    .put("state_hash", "hash42");
            if (usedSlot != null) {
              rb.put("loaded_slot", usedSlot);
            }
            resp = rb.build().toString();
          } else if ("/api/tool".equals(path)) {
            JsonObject req = JsonParser.parseObject(new String(body, StandardCharsets.UTF_8));
            JsonObject args = req.getOptionalObject("args");
            String usedMode =
                args != null && args.getOptionalString("mode") != null
                    ? args.getOptionalString("mode")
                    : "keep_state";
            String usedSlot = args != null ? args.getOptionalString("slot") : null;
            JsonObject.Builder res =
                JsonObject.builder()
                    .put("frame", 77)
                    .put("mode", usedMode)
                    .put("rom_name", defaultRomName)
                    .put("state_hash", "hash77");
            if (usedSlot != null) {
              res.put("loaded_slot", usedSlot);
            }
            resp = JsonObject.builder().put("ok", true).put("result", res.build()).build().toString();
          } else {
            resp = "{\"ok\":true}";
          }
          byte[] out = resp.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
          ex.sendResponseHeaders(200, out.length);
          ex.getResponseBody().write(out);
          ex.close();
        });
    return s;
  }

  private static String sendRawOversizedHeader(int port, String path, long contentLength)
      throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5000);
      String req =
          "POST "
              + path
              + " HTTP/1.1\r\n"
              + "Host: 127.0.0.1:"
              + port
              + "\r\n"
              + "Content-Type: application/octet-stream\r\n"
              + "Content-Length: "
              + contentLength
              + "\r\n"
              + "Connection: close\r\n\r\n";
      OutputStream os = socket.getOutputStream();
      os.write(req.getBytes(StandardCharsets.US_ASCII));
      os.flush();
      socket.shutdownOutput();
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
    }
  }

  private static String sendChunkedOversizedUpload(int port, String path, int totalBytes)
      throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5000);
      OutputStream os = socket.getOutputStream();
      String headers =
          "POST "
              + path
              + " HTTP/1.1\r\n"
              + "Host: 127.0.0.1:"
              + port
              + "\r\n"
              + "Content-Type: application/octet-stream\r\n"
              + "Transfer-Encoding: chunked\r\n"
              + "Connection: close\r\n\r\n";
      os.write(headers.getBytes(StandardCharsets.US_ASCII));
      byte[] chunk = new byte[65536];
      int remaining = totalBytes;
      try {
        while (remaining > 0) {
          int n = Math.min(remaining, chunk.length);
          os.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII));
          os.write(chunk, 0, n);
          os.write("\r\n".getBytes(StandardCharsets.US_ASCII));
          remaining -= n;
        }
        os.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        os.flush();
      } catch (IOException ignored) {
        // Server may close the socket as soon as the 16 MiB streaming cap is exceeded and 413 is sent.
      }
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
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
