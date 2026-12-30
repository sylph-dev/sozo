package sozo.sozostudio;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.hotreloadshadow.ShadowedTestPlugin;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.sozostudio.SozoStudioCli.UsageException;
import sozo.sozostudio.SozoStudioServer.Config;
import sozo.sozostudio.plugin.SozoStudioPlugin;

public final class PluginHotReloadTest {
  private static final String TEST_CREDENTIAL = "test-session-token";
  private static final String LOGIN_FORM = "password=" + TEST_CREDENTIAL;
  private static final String SERVICE_FILE =
      "META-INF/services/sozo.sozostudio.plugin.SozoStudioPlugin";
  private static final String HOT_PLUGIN_CLASS = "sozo.hotplugintest.TestHotPlugin";

  /**
   * Shared parent-first bridge (lives under {@code sozo.sozostudio.}) so dynamically compiled
   * plugin generations can coordinate latches and lifecycle events with the test thread.
   */
  public static final class Hooks {
    public static final List<String> EVENTS = new CopyOnWriteArrayList<>();
    public static volatile CountDownLatch slowEntered = new CountDownLatch(1);
    public static volatile CountDownLatch slowRelease = new CountDownLatch(1);
    public static volatile CountDownLatch v2Closed = new CountDownLatch(1);

    private Hooks() {}

    static void reset() {
      EVENTS.clear();
      slowEntered = new CountDownLatch(1);
      slowRelease = new CountDownLatch(1);
      v2Closed = new CountDownLatch(1);
    }

    public static void record(String event) {
      EVENTS.add(event);
      if ("v2-closed".equals(event)) {
        v2Closed.countDown();
      }
    }

    public static void awaitSlowRelease() {
      record("v2-entered");
      slowEntered.countDown();
      try {
        if (!slowRelease.await(15, TimeUnit.SECONDS)) {
          throw new IllegalStateException("Timed out waiting to release slow request");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted waiting to release slow request", e);
      }
    }
  }

  private final HttpClient client = HttpClient.newHttpClient();
  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  @Before
  public void setUp() {
    Hooks.reset();
  }

  @Test
  public void disabledByDefaultEndpointsReturn404AndLegacyConstructorsWork() throws Exception {
    Path project = temp.newFolder("proj-disabled").toPath();
    Path webDir = temp.newFolder("web-only").toPath();
    Files.writeString(webDir.resolve("note.txt"), "disk-only", UTF_8);

    Config c11 = new Config(project, null, null, null, null, null, null, null, "127.0.0.1", 0, null);
    assertFalse(c11.pluginReload().isHotReloadEnabled());
    assertFalse(c11.pluginReload().isWebDirEnabled());

    Config c14 =
        new Config(
            project, null, null, null, null, null, null, null, "127.0.0.1", 0, null, "generic",
            null, null);
    assertFalse(c14.pluginReload().isHotReloadEnabled());

    Config c16 =
        new Config(
            project, null, null, null, null, null, null, null, "127.0.0.1", 0, null, "generic",
            null, null, TEST_CREDENTIAL, null);
    assertFalse(c16.pluginReload().isHotReloadEnabled());

    Config c18 =
        new Config(
            project, null, null, null, null, null, null, null, "127.0.0.1", 0, null, "generic",
            null, null, null, null, "main", Map.of());
    assertFalse(c18.pluginReload().isHotReloadEnabled());

    try (SozoStudioServer server = new SozoStudioServer(c16)) {
      server.start();
      String cookie = login(server);
      assertEquals(404, send(server, "GET", "/api/dev/plugin", cookie, null, null).statusCode());
      assertEquals(
          404,
          send(server, "POST", "/api/dev/plugin/reload", cookie, "", server.baseUrl())
              .statusCode());
    }

    // --plugin-web-dir alone serves /plugin/* from disk without enabling /api/dev/plugin*.
    Config webOnly = Config.forProject(project).withPort(0).withPluginWebDir(webDir);
    assertFalse(webOnly.pluginReload().isHotReloadEnabled());
    assertTrue(webOnly.pluginReload().isWebDirEnabled());
    try (SozoStudioServer server = new SozoStudioServer(webOnly)) {
      server.start();
      assertEquals(404, send(server, "GET", "/api/dev/plugin", null, null, null).statusCode());
      assertEquals(
          404, send(server, "POST", "/api/dev/plugin/reload", null, "", null).statusCode());
      HttpResponse<String> file = send(server, "GET", "/plugin/note.txt", null, null, null);
      assertEquals(200, file.statusCode());
      assertEquals("disk-only", file.body());
    }
  }

  @Test
  public void authAndSameOriginGuardsProtectDevPluginEndpoints() throws Exception {
    Path project = temp.newFolder("proj-auth").toPath();
    Path jar = temp.getRoot().toPath().resolve("auth-plugin.jar");
    buildV1Jar(jar);

    Config cfg =
        Config.forProject(project)
            .withPort(0)
            .withPassword(TEST_CREDENTIAL)
            .withPluginClasspath(List.of(jar));

    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      server.start();
      assertEquals(401, send(server, "GET", "/api/dev/plugin", null, null, null).statusCode());
      assertEquals(
          401,
          send(server, "POST", "/api/dev/plugin/reload", null, "", server.baseUrl()).statusCode());

      String cookie = login(server);
      assertEquals(
          403,
          send(server, "POST", "/api/dev/plugin/reload", cookie, "", "https://unrelated.invalid")
              .statusCode());

      HttpResponse<String> crossSite =
          client.send(
              HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/dev/plugin/reload"))
                  .header("Cookie", cookie)
                  .header("Origin", server.baseUrl())
                  .header("Sec-Fetch-Site", "cross-site")
                  .POST(HttpRequest.BodyPublishers.ofString(""))
                  .build(),
              HttpResponse.BodyHandlers.ofString(UTF_8));
      assertEquals(403, crossSite.statusCode());

      HttpResponse<String> wrongGetMethod =
          send(server, "POST", "/api/dev/plugin", cookie, "", server.baseUrl());
      assertEquals(405, wrongGetMethod.statusCode());
      assertEquals("GET", wrongGetMethod.headers().firstValue("Allow").orElse(""));

      HttpResponse<String> wrongPostMethod =
          send(server, "GET", "/api/dev/plugin/reload", cookie, null, null);
      assertEquals(405, wrongPostMethod.statusCode());
      assertEquals("POST", wrongPostMethod.headers().firstValue("Allow").orElse(""));

      HttpResponse<String> statusResp = send(server, "GET", "/api/dev/plugin", cookie, null, null);
      assertEquals(200, statusResp.statusCode());
      assertFalse(statusResp.body().contains(temp.getRoot().toString()));
      assertFalse(statusResp.body().contains(TEST_CREDENTIAL));
      JsonObject status = JsonParser.parseObject(statusResp.body());
      assertTrue(status.getBool("enabled"));
      assertEquals(1L, status.getLong("generation"));
      assertEquals(HOT_PLUGIN_CLASS, status.getString("plugin_class"));
      assertFalse(status.getString("loaded_at").isBlank());
      assertFalse(status.getBool("watching"));
      assertFalse(status.getBool("web_dir_enabled"));
      assertEquals(1, status.getInt("classpath_entries_count"));
      assertTrue(status.getLong("last_reload_ms") >= 0L);
      assertEquals(0L, status.getLong("reload_count"));
      assertSame(JsonNull.INSTANCE, status.get("last_error"));

      HttpResponse<String> reloadResp =
          send(server, "POST", "/api/dev/plugin/reload", cookie, "", server.baseUrl());
      assertEquals(200, reloadResp.statusCode());
      JsonObject reload = JsonParser.parseObject(reloadResp.body());
      assertTrue(reload.getBool("ok"));
      assertEquals(2L, reload.getLong("generation"));
      assertEquals(HOT_PLUGIN_CLASS, reload.getString("plugin_class"));
      assertTrue(reload.getLong("elapsed_ms") >= 0L);
    }
  }

  @Test
  public void reloadLifecycleRollbackAndInFlightDrain() throws Exception {
    Path project = temp.newFolder("proj-lifecycle").toPath();
    Path jar = temp.getRoot().toPath().resolve("hot-plugin.jar");
    buildV1Jar(jar);

    Config cfg =
        Config.forProject(project)
            .withPort(0)
            .withPassword(TEST_CREDENTIAL)
            .withPluginClasspath(List.of(jar));

    Path gen3TempDir;
    ReloadablePluginSlot slot;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      server.start();
      slot = server.host().pluginReloadSlot().orElseThrow();
      String cookie = login(server);

      // v1 active (generation 1)
      Path gen1TempDir = slot.activeTempDir();
      assertNotNull(gen1TempDir);
      assertTrue(Files.isDirectory(gen1TempDir));
      assertEquals(1, slot.liveTempDirCount());
      assertTrue(Hooks.EVENTS.contains("v1-regions:main"));

      assertEquals("v1", send(server, "GET", "/api/hot/version", cookie, null, null).body());
      HttpResponse<String> resV1 = send(server, "GET", "/plugin/hello.txt", cookie, null, null);
      assertEquals(200, resV1.statusCode());
      assertEquals("v1", resV1.body());
      assertEquals("no-store", resV1.headers().firstValue("Cache-Control").orElse(""));
      assertEquals("nosniff", resV1.headers().firstValue("X-Content-Type-Options").orElse(""));

      // Overwrite SAME JAR path with v2 (new helper class, new field, new method, updated asset).
      buildV2Jar(jar);
      HttpResponse<String> r2 =
          send(server, "POST", "/api/dev/plugin/reload", cookie, "", server.baseUrl());
      assertEquals(200, r2.statusCode());
      JsonObject r2Json = JsonParser.parseObject(r2.body());
      assertTrue(r2Json.getBool("ok"));
      assertEquals(2L, r2Json.getLong("generation"));
      assertEquals(HOT_PLUGIN_CLASS, r2Json.getString("plugin_class"));

      assertEquals(
          "v2:helper:field-ok:method-ok",
          send(server, "GET", "/api/hot/version", cookie, null, null).body());
      assertEquals("v2", send(server, "GET", "/plugin/hello.txt", cookie, null, null).body());
      JsonObject studioStatus =
          JsonParser.parseObject(send(server, "GET", "/api/status", cookie, null, null).body());
      assertEquals("Hot Studio V2", studioStatus.getObject("studio_plugin").getString("studio_title"));
      assertTrue(Hooks.EVENTS.contains("v1-closed"));
      assertTrue(Hooks.EVENTS.contains("v2-regions:main"));
      assertTrue(Files.notExists(gen1TempDir));
      Path gen2TempDir = slot.activeTempDir();
      assertNotNull(gen2TempDir);
      assertNotEquals(gen1TempDir, gen2TempDir);
      assertTrue(Files.isDirectory(gen2TempDir));
      assertEquals(1, slot.liveTempDirCount());

      // Overwrite with broken v3 (createSession throws with absolute path).
      buildBrokenCreateSessionJar(jar);
      HttpResponse<String> r3 =
          send(server, "POST", "/api/dev/plugin/reload", cookie, "", server.baseUrl());
      assertEquals(500, r3.statusCode());
      JsonObject r3Json = JsonParser.parseObject(r3.body());
      assertFalse(r3Json.getBool("ok"));
      assertEquals(2L, r3Json.getLong("generation"));
      String err = r3Json.getString("error");
      assertTrue(err, err.contains("RuntimeException"));
      assertTrue(err, err.contains("boom"));
      assertFalse("Error leaked local path: " + err, err.contains(temp.getRoot().toString()));
      assertEquals(1, slot.liveTempDirCount());

      JsonObject devAfterFail =
          JsonParser.parseObject(send(server, "GET", "/api/dev/plugin", cookie, null, null).body());
      assertEquals(2L, devAfterFail.getLong("generation"));
      assertEquals(1L, devAfterFail.getLong("reload_count"));
      assertFalse(devAfterFail.getString("last_error").contains(temp.getRoot().toString()));
      // v2 remains completely untouched.
      assertEquals(
          "v2:helper:field-ok:method-ok",
          send(server, "GET", "/api/hot/version", cookie, null, null).body());
      assertEquals("v2", send(server, "GET", "/plugin/hello.txt", cookie, null, null).body());

      // Also verify constructor failure and truncated archive roll back cleanly.
      buildBrokenConstructorJar(jar);
      assertEquals(
          500,
          send(server, "POST", "/api/dev/plugin/reload", cookie, "", server.baseUrl())
              .statusCode());
      assertEquals(2L, slot.status().generation());
      assertEquals(1, slot.liveTempDirCount());

      Files.writeString(jar, "not-a-valid-zip", UTF_8);
      assertEquals(
          500,
          send(server, "POST", "/api/dev/plugin/reload", cookie, "", server.baseUrl())
              .statusCode());
      assertEquals(2L, slot.status().generation());
      assertEquals(1, slot.liveTempDirCount());

      // In-flight drain: hold a slow v2 request while reloading to v4 (generation 3).
      Future<HttpResponse<String>> slowFuture =
          pool.submit(() -> send(server, "GET", "/api/hot/slow", cookie, null, null));
      assertTrue("Slow v2 request did not start", Hooks.slowEntered.await(10, TimeUnit.SECONDS));

      buildSimpleJar(jar, "v4", "v4-asset");
      Future<HttpResponse<String>> reloadFuture =
          pool.submit(
              () -> send(server, "POST", "/api/dev/plugin/reload", cookie, "", server.baseUrl()));

      // New generation becomes active for new requests while v2 is still blocked in flight.
      awaitCondition(
          10_000L,
          () -> {
            JsonObject st =
                JsonParser.parseObject(
                    send(server, "GET", "/api/dev/plugin", cookie, null, null).body());
            return st.getLong("generation") == 3L;
          },
          "generation 3 did not become visible during slow drain");

      assertEquals("v4", send(server, "GET", "/api/hot/version", cookie, null, null).body());
      assertFalse("v2 must not be closed while slow request is still in flight",
          Hooks.EVENTS.contains("v2-closed"));

      Hooks.slowRelease.countDown();
      HttpResponse<String> slowResp = slowFuture.get(10, TimeUnit.SECONDS);
      assertEquals(200, slowResp.statusCode());
      assertEquals("v2-slow-done", slowResp.body());

      HttpResponse<String> reloadResp = reloadFuture.get(10, TimeUnit.SECONDS);
      assertEquals(200, reloadResp.statusCode());
      JsonObject reloadJson = JsonParser.parseObject(reloadResp.body());
      assertTrue(reloadJson.getBool("ok"));
      assertEquals(3L, reloadJson.getLong("generation"));
      assertTrue("v2 close() was not invoked after drain", Hooks.v2Closed.await(5, TimeUnit.SECONDS));

      int enteredIdx = Hooks.EVENTS.indexOf("v2-entered");
      int returnedIdx = Hooks.EVENTS.indexOf("v2-returned");
      int closedIdx = Hooks.EVENTS.indexOf("v2-closed");
      assertTrue("Unexpected event order: " + Hooks.EVENTS, enteredIdx >= 0);
      assertTrue("Unexpected event order: " + Hooks.EVENTS, returnedIdx > enteredIdx);
      assertTrue("Unexpected event order: " + Hooks.EVENTS, closedIdx > returnedIdx);

      JsonObject devFinal =
          JsonParser.parseObject(send(server, "GET", "/api/dev/plugin", cookie, null, null).body());
      assertEquals(3L, devFinal.getLong("generation"));
      assertEquals(2L, devFinal.getLong("reload_count"));
      assertSame(JsonNull.INSTANCE, devFinal.get("last_error"));
      assertTrue(Files.notExists(gen2TempDir));
      gen3TempDir = slot.activeTempDir();
      assertNotNull(gen3TempDir);
      assertTrue(Files.isDirectory(gen3TempDir));
    } finally {
      pool.shutdownNow();
    }

    // Server stop closes active generation and removes temp copy dir.
    assertTrue(Hooks.EVENTS.contains("v4-closed"));
    assertTrue(Files.notExists(gen3TempDir));
    assertEquals(0, slot.liveTempDirCount());
  }

  @Test
  public void childFirstIsolationOverridesParentClasspathAndRespectsParentFirstPackages()
      throws Exception {
    Path project = temp.newFolder("proj-shadow").toPath();
    Path shadowJar = temp.getRoot().toPath().resolve("shadow-child.jar");
    compileToJar(
        shadowJar,
        Map.of(
            "sozo.hotreloadshadow.ShadowedTestPlugin",
            """
            package sozo.hotreloadshadow;
            import com.sun.net.httpserver.HttpExchange;
            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import java.util.List;
            import java.util.Optional;
            import sozo.sozostudio.SozoStudioServer;
            import sozo.sozostudio.StudioHttpUtil;
            import sozo.sozostudio.plugin.SozoStudioPlugin;
            import sozo.sozostudio.plugin.StudioSession;
            public final class ShadowedTestPlugin implements SozoStudioPlugin {
              public String gameId() { return "shadow"; }
              public String studioTitle() { return "Shadow Child"; }
              public String subtitle() { return "child"; }
              public String brandAccent() { return "#22c55e"; }
              public List<StudioTabSpec> tabs() { return List.of(); }
              public List<PaletteTarget> featuredPalettes() { return List.of(); }
              public List<String> budgetNotes() { return List.of(); }
              public Optional<byte[]> loadWebResource(String fileName) throws IOException {
                try (InputStream is = getClass().getResourceAsStream("/plugin/" + fileName)) {
                  return is == null ? Optional.empty() : Optional.of(is.readAllBytes());
                }
              }
              public StudioSession createSession(SozoStudioServer.Config config) {
                return new StudioSession() {
                  public boolean handleApi(HttpExchange ex, String m, String p, String[] s)
                      throws IOException {
                    if ("GET".equals(m) && "/api/shadow".equals(p)) {
                      StudioHttpUtil.sendBytes(ex, 200, "text/plain; charset=utf-8",
                          "child-override".getBytes(StandardCharsets.UTF_8));
                      return true;
                    }
                    return false;
                  }
                };
              }
            }
            """),
        Map.of("plugin/marker.txt", "child-marker".getBytes(UTF_8)));

    // Pass the parent-classpath ShadowedTestPlugin as pluginOverride (without --plugin-class or
    // META-INF/services); the slot defaults pluginClass to its FQCN and loads child bytecode.
    Config cfg = Config.forProject(project).withPort(0).withPluginClasspath(List.of(shadowJar));
    try (SozoStudioServer server = new SozoStudioServer(cfg, new ShadowedTestPlugin())) {
      server.start();
      SozoStudioPlugin active = server.host().studioPlugin();
      assertNotEquals(ShadowedTestPlugin.class, active.getClass());
      assertTrue(active.getClass().getClassLoader() instanceof ChildFirstPluginClassLoader);
      assertEquals("child-override", send(server, "GET", "/api/shadow", null, null, null).body());
      assertEquals(
          "child-marker", send(server, "GET", "/plugin/marker.txt", null, null, null).body());
    }

    // Direct classloader test: parent vs child class, resources, getResources ordering, and
    // extraParentPackages override.
    Path parentDir = temp.newFolder("cl-parent").toPath();
    Path childDir = temp.newFolder("cl-child").toPath();
    compileToDir(
        parentDir,
        Map.of(
            "sozo.hotplugintest.Dual",
            "package sozo.hotplugintest; public final class Dual { public static String v() { return \"parent\"; } }",
            "com.example.shared.Shared",
            "package com.example.shared; public final class Shared { public static String v() { return \"parent-shared\"; } }"),
        Map.of("sozo/hotplugintest/res.txt", "parent-res".getBytes(UTF_8)));
    compileToDir(
        childDir,
        Map.of(
            "sozo.hotplugintest.Dual",
            "package sozo.hotplugintest; public final class Dual { public static String v() { return \"child\"; } }",
            "com.example.shared.Shared",
            "package com.example.shared; public final class Shared { public static String v() { return \"child-shared\"; } }"),
        Map.of(
            "sozo/hotplugintest/res.txt", "child-res".getBytes(UTF_8),
            "sozo/sozostudio/web/index.html", "hijacked".getBytes(UTF_8)));

    try (URLClassLoader parentCl =
            new URLClassLoader(new URL[] {parentDir.toUri().toURL()}, getClass().getClassLoader());
        ChildFirstPluginClassLoader childCl =
            new ChildFirstPluginClassLoader(
                new URL[] {childDir.toUri().toURL()}, parentCl, List.of("com.example.shared.*"))) {
      assertSame(SozoStudioPlugin.class, childCl.loadClass(SozoStudioPlugin.class.getName()));
      assertSame(JsonObject.class, childCl.loadClass(JsonObject.class.getName()));
      assertSame(String.class, childCl.loadClass(String.class.getName()));

      Class<?> dual = childCl.loadClass("sozo.hotplugintest.Dual");
      assertSame(childCl, dual.getClassLoader());
      assertEquals("child", dual.getMethod("v").invoke(null));

      Class<?> shared = childCl.loadClass("com.example.shared.Shared");
      assertSame(parentCl, shared.getClassLoader());
      assertEquals("parent-shared", shared.getMethod("v").invoke(null));

      try (InputStream is = childCl.getResourceAsStream("sozo/hotplugintest/res.txt")) {
        assertNotNull(is);
        assertEquals("child-res", new String(is.readAllBytes(), UTF_8));
      }

      List<URL> allRes = Collections.list(childCl.getResources("sozo/hotplugintest/res.txt"));
      assertEquals(2, allRes.size());
      try (InputStream first = allRes.get(0).openStream();
          InputStream second = allRes.get(1).openStream()) {
        assertEquals("child-res", new String(first.readAllBytes(), UTF_8));
        assertEquals("parent-res", new String(second.readAllBytes(), UTF_8));
      }

      // Parent-first resource prefix keeps host's built-in index.html instead of child's copy.
      try (InputStream coreHtml = childCl.getResourceAsStream("sozo/sozostudio/web/index.html")) {
        assertNotNull(coreHtml);
        assertNotEquals("hijacked", new String(coreHtml.readAllBytes(), UTF_8));
      }
      Enumeration<URL> coreUrls = childCl.getResources("sozo/sozostudio/web/index.html");
      assertTrue(coreUrls.hasMoreElements());
      assertFalse(coreUrls.nextElement().toExternalForm().contains("cl-child"));
    }
  }

  @Test
  public void directoryClasspathReloadsFreshClassesWithoutTempDir() throws Exception {
    Path project = temp.newFolder("proj-dir").toPath();
    Path classesDir = temp.newFolder("dir-classes").toPath();
    Path resourcesDir = temp.newFolder("dir-resources").toPath();
    compileSimpleToDir(classesDir, resourcesDir, "dir-v1", "dir-res-v1");

    Config cfg =
        Config.forProject(project)
            .withPort(0)
            .withPluginClasspath(List.of(classesDir, resourcesDir));

    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      server.start();
      ReloadablePluginSlot slot = server.host().pluginReloadSlot().orElseThrow();
      assertNull(slot.activeTempDir());
      assertEquals(0, slot.liveTempDirCount());
      assertEquals("dir-v1", send(server, "GET", "/api/hot/version", null, null, null).body());
      assertEquals("dir-res-v1", send(server, "GET", "/plugin/hello.txt", null, null, null).body());

      compileSimpleToDir(classesDir, resourcesDir, "dir-v2", "dir-res-v2");
      HttpResponse<String> reload =
          send(server, "POST", "/api/dev/plugin/reload", null, "", server.baseUrl());
      assertEquals(200, reload.statusCode());
      assertEquals(2L, JsonParser.parseObject(reload.body()).getLong("generation"));
      assertNull(slot.activeTempDir());
      assertEquals("dir-v2", send(server, "GET", "/api/hot/version", null, null, null).body());
      assertEquals("dir-res-v2", send(server, "GET", "/plugin/hello.txt", null, null, null).body());
    }
  }

  @Test
  public void pluginWebDirOverrideAndTraversalRejection() throws Exception {
    Path project = temp.newFolder("proj-web").toPath();
    Path webDir = temp.newFolder("web-override").toPath();
    Path outside = Files.writeString(temp.newFile("outside.txt").toPath(), "secret", UTF_8);
    Path jar = temp.getRoot().toPath().resolve("web-plugin.jar");
    buildSimpleJar(jar, "web-v1", "from-jar");

    Config cfg =
        Config.forProject(project)
            .withPort(0)
            .withPluginClasspath(List.of(jar))
            .withPluginWebDir(webDir);

    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      server.start();
      assertEquals("from-jar", send(server, "GET", "/plugin/hello.txt", null, null, null).body());
      assertEquals("from-jar", send(server, "GET", "/plugin/only-jar.txt", null, null, null).body());

      JsonObject dev =
          JsonParser.parseObject(send(server, "GET", "/api/dev/plugin", null, null, null).body());
      assertTrue(dev.getBool("web_dir_enabled"));

      Path overrideFile = webDir.resolve("hello.txt");
      Files.writeString(overrideFile, "from-disk-1", UTF_8);
      HttpResponse<String> disk1 = send(server, "GET", "/plugin/hello.txt", null, null, null);
      assertEquals(200, disk1.statusCode());
      assertEquals("from-disk-1", disk1.body());
      assertEquals("no-store", disk1.headers().firstValue("Cache-Control").orElse(""));
      assertEquals("nosniff", disk1.headers().firstValue("X-Content-Type-Options").orElse(""));

      Files.writeString(overrideFile, "from-disk-2", UTF_8);
      assertEquals(
          "from-disk-2", send(server, "GET", "/plugin/hello.txt", null, null, null).body());
      assertEquals(
          "from-disk-2", send(server, "GET", "/classic/plugin/hello.txt", null, null, null).body());
      // Missing from webDir still falls back to classloader resource.
      assertEquals("from-jar", send(server, "GET", "/plugin/only-jar.txt", null, null, null).body());

      // Symlink inside webDir pointing to another file inside webDir is allowed.
      Files.createSymbolicLink(webDir.resolve("alias.txt"), overrideFile);
      assertEquals("from-disk-2", send(server, "GET", "/plugin/alias.txt", null, null, null).body());

      // Symlink escaping webDir and broken symlink are rejected with 403.
      Files.createSymbolicLink(webDir.resolve("escape.txt"), outside);
      assertEquals(403, send(server, "GET", "/plugin/escape.txt", null, null, null).statusCode());

      Files.createSymbolicLink(
          webDir.resolve("broken.txt"), temp.getRoot().toPath().resolve("does-not-exist.txt"));
      assertEquals(403, send(server, "GET", "/plugin/broken.txt", null, null, null).statusCode());

      // Encoded traversal preserves the historical 404 status without reflecting the raw path.
      HttpResponse<String> encodedTraversal =
          send(server, "GET", "/plugin/..%2Foutside.txt", null, null, null);
      assertEquals(404, encodedTraversal.statusCode());
      assertFalse(encodedTraversal.body().contains("outside.txt"));

      // Raw traversal / NUL / encoded separator / nested path attempts are rejected with 404.
      for (String rawTarget :
          List.of(
              "/plugin/..",
              "/plugin/../outside.txt",
              "/plugin/%2e%2e/outside.txt",
              "/plugin/..%2foutside.txt",
              "/plugin/foo%00bar",
              "/plugin/a%5cb",
              "/plugin/sub/nested.txt")) {
        int code = rawHttpGetStatus(server.port(), rawTarget);
        assertEquals("Expected 404 for " + rawTarget + ", got " + code, 404, code);
      }
      assertEquals(
          405,
          send(server, "POST", "/plugin/hello.txt", null, "", server.baseUrl()).statusCode());
    }
  }

  @Test
  public void watchPluginAutomaticallyReloadsOnJarUpdate() throws Exception {
    Path project = temp.newFolder("proj-watch").toPath();
    Path jar = temp.getRoot().toPath().resolve("watch-plugin.jar");
    buildV1Jar(jar);

    Config cfg =
        Config.forProject(project)
            .withPort(0)
            .withPluginClasspath(List.of(jar))
            .withWatchPlugin(true)
            .withWatchIntervalMs(150L);

    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      server.start();
      JsonObject initial =
          JsonParser.parseObject(send(server, "GET", "/api/dev/plugin", null, null, null).body());
      assertTrue(initial.getBool("watching"));
      assertEquals(1L, initial.getLong("generation"));
      assertEquals("v1", send(server, "GET", "/api/hot/version", null, null, null).body());

      // Replace JAR via atomic rename (same path, new inode & content).
      Path staged = temp.getRoot().toPath().resolve("watch-plugin-staged.jar");
      buildV2Jar(staged);
      Files.move(staged, jar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);

      awaitCondition(
          15_000L,
          () -> {
            JsonObject st =
                JsonParser.parseObject(
                    send(server, "GET", "/api/dev/plugin", null, null, null).body());
            return st.getLong("generation") >= 2L;
          },
          "watcher did not auto-reload updated JAR");

      assertEquals(2L, server.host().pluginReloadSlot().orElseThrow().status().generation());
      assertEquals(
          "v2:helper:field-ok:method-ok",
          send(server, "GET", "/api/hot/version", null, null, null).body());
    }
  }

  @Test
  public void cliFlagsSystemPropertiesAndValidation() throws Exception {
    Path project = temp.newFolder("proj-cli").toPath();
    Path jarA = temp.newFile("a.jar").toPath();
    Path jarB = temp.newFile("b.jar").toPath();
    Path dirC = temp.newFolder("classes-c").toPath();
    Path webDir = temp.newFolder("web-cli").toPath();
    PrintStream sink = new PrintStream(new ByteArrayOutputStream(), true, UTF_8);

    String prevCp = System.getProperty("sozo.pluginClasspath");
    String prevCls = System.getProperty("sozo.pluginClass");
    String prevWeb = System.getProperty("sozo.pluginWebDir");
    try {
      System.clearProperty("sozo.pluginClasspath");
      System.clearProperty("sozo.pluginClass");
      System.clearProperty("sozo.pluginWebDir");

      Config parsed =
          SozoStudioCli.parseArgs(
              new String[] {
                "--project",
                project.toString(),
                "--plugin-classpath",
                jarA + File.pathSeparator + jarB,
                "--plugin-classpath",
                dirC.toString(),
                "--plugin-class",
                HOT_PLUGIN_CLASS,
                "--plugin-parent-packages",
                "com.example.one,com.example.two.*",
                "--plugin-parent-packages",
                "org.example.three.",
                "--plugin-web-dir",
                webDir.toString(),
                "--watch-plugin",
                "--watch-interval-ms",
                "10"
              },
              sink);
      PluginReloadConfig pr = parsed.pluginReload();
      assertTrue(pr.isHotReloadEnabled());
      assertEquals(List.of(jarA.toAbsolutePath().normalize(), jarB.toAbsolutePath().normalize(), dirC.toAbsolutePath().normalize()), pr.classpath());
      assertEquals(HOT_PLUGIN_CLASS, pr.pluginClass());
      assertEquals(
          List.of("com.example.one.", "com.example.two.", "org.example.three."),
          pr.extraParentPackages());
      assertEquals(webDir.toAbsolutePath().normalize(), pr.webDir());
      assertTrue(pr.watch());
      assertEquals(PluginReloadConfig.MIN_WATCH_INTERVAL_MS, pr.watchIntervalMs());
      assertFalse(parsed.toString().contains(temp.getRoot().toString()));
      assertFalse(pr.toString().contains(temp.getRoot().toString()));

      Config highInterval =
          SozoStudioCli.parseArgs(
              new String[] {
                "--project",
                project.toString(),
                "--plugin-classpath",
                jarA.toString(),
                "--watch-interval-ms",
                "999999"
              },
              sink);
      assertEquals(PluginReloadConfig.MAX_WATCH_INTERVAL_MS, highInterval.pluginReload().watchIntervalMs());

      // System properties act as defaults; explicit CLI overrides.
      System.setProperty("sozo.pluginClasspath", jarA.toString());
      System.setProperty("sozo.pluginClass", "sozo.example.FromProp");
      System.setProperty("sozo.pluginWebDir", webDir.toString());
      Config fromProps =
          SozoStudioCli.parseArgs(new String[] {"--project", project.toString()}, sink);
      assertEquals(List.of(jarA.toAbsolutePath().normalize()), fromProps.pluginReload().classpath());
      assertEquals("sozo.example.FromProp", fromProps.pluginReload().pluginClass());
      assertEquals(webDir.toAbsolutePath().normalize(), fromProps.pluginReload().webDir());
      assertEquals(PluginReloadConfig.DEFAULT_WATCH_INTERVAL_MS, fromProps.pluginReload().watchIntervalMs());

      Config cliOverridesProp =
          SozoStudioCli.parseArgs(
              new String[] {
                "--project", project.toString(), "--plugin-classpath", jarB.toString()
              },
              sink);
      assertEquals(
          List.of(jarB.toAbsolutePath().normalize()), cliOverridesProp.pluginReload().classpath());

      System.clearProperty("sozo.pluginClasspath");
      System.clearProperty("sozo.pluginClass");
      System.clearProperty("sozo.pluginWebDir");

      assertThrows(
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {"--project", project.toString(), "--watch-plugin"}, sink));
      assertThrows(
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {"--project", project.toString(), "--watch-interval-ms", "0"},
                  sink));
      assertThrows(
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {"--project", project.toString(), "--watch-interval-ms", "abc"},
                  sink));
      assertThrows(
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {"--project", project.toString(), "--plugin-web-dir", "   "}, sink));
      assertThrows(
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {"--project", project.toString(), "--plugin-classpath", ""}, sink));
      assertThrows(
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {
                    "--project", project.toString(), "--plugin-parent-packages", "123.bad"
                  },
                  sink));
    } finally {
      restoreProperty("sozo.pluginClasspath", prevCp);
      restoreProperty("sozo.pluginClass", prevCls);
      restoreProperty("sozo.pluginWebDir", prevWeb);
    }
  }

  @Test
  public void concurrentReloadsAreSerializedCleanly() throws Exception {
    Path project = temp.newFolder("proj-concurrent").toPath();
    Path jar = temp.getRoot().toPath().resolve("conc-plugin.jar");
    buildSimpleJar(jar, "c1", "c1");
    Config cfg = Config.forProject(project).withPort(0).withPluginClasspath(List.of(jar));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      ReloadablePluginSlot slot = server.host().pluginReloadSlot().orElseThrow();
      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      Future<ReloadablePluginSlot.ReloadResult> f1 =
          pool.submit(
              () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return slot.reload();
              });
      Future<ReloadablePluginSlot.ReloadResult> f2 =
          pool.submit(
              () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return slot.reload();
              });
      assertTrue(ready.await(5, TimeUnit.SECONDS));
      go.countDown();
      ReloadablePluginSlot.ReloadResult r1 = f1.get(15, TimeUnit.SECONDS);
      ReloadablePluginSlot.ReloadResult r2 = f2.get(15, TimeUnit.SECONDS);
      assertTrue(r1.ok());
      assertTrue(r2.ok());
      assertNotEquals(r1.generation(), r2.generation());
      assertEquals(3L, slot.status().generation());
      assertEquals(1, slot.liveTempDirCount());
    } finally {
      pool.shutdownNow();
    }
  }

  // ------------------------------------------------------------------ HTTP helpers

  private HttpResponse<String> send(
      SozoStudioServer server,
      String method,
      String path,
      String cookie,
      String body,
      String origin)
      throws Exception {
    HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(server.baseUrl() + path));
    if (cookie != null) {
      req.header("Cookie", cookie);
    }
    if (origin != null) {
      req.header("Origin", origin);
    }
    if ("POST".equals(method)) {
      req.header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body != null ? body : ""));
    } else {
      req.GET();
    }
    return client.send(req.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
  }

  private String login(SozoStudioServer server) throws Exception {
    HttpResponse<String> resp =
        client.send(
            HttpRequest.newBuilder(URI.create(server.baseUrl() + "/login"))
                .header("Origin", server.baseUrl())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(LOGIN_FORM))
                .build(),
            HttpResponse.BodyHandlers.ofString(UTF_8));
    assertEquals(303, resp.statusCode());
    return resp.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
  }

  private static int rawHttpGetStatus(int port, String rawTarget) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5_000);
      OutputStream out = socket.getOutputStream();
      String req =
          "GET " + rawTarget + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n";
      out.write(req.getBytes(US_ASCII));
      out.flush();
      byte[] buf = socket.getInputStream().readNBytes(256);
      String line = new String(buf, US_ASCII).split("\r\n", 2)[0];
      String[] parts = line.split(" ");
      return parts.length >= 2 ? Integer.parseInt(parts[1]) : -1;
    }
  }

  private interface Check {
    boolean test() throws Exception;
  }

  private static void awaitCondition(long timeoutMs, Check check, String failureMessage)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (System.nanoTime() < deadline) {
      if (check.test()) {
        return;
      }
      Thread.sleep(50L);
    }
    assertTrue(failureMessage, check.test());
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  // ------------------------------------------------------------------ synthetic plugin compilers

  private void buildV1Jar(Path jarPath) throws IOException {
    buildSimpleJar(jarPath, "v1", "v1");
  }

  private void buildSimpleJar(Path jarPath, String tag, String helloContent) throws IOException {
    Map<String, byte[]> resources = new LinkedHashMap<>();
    resources.put(SERVICE_FILE, (HOT_PLUGIN_CLASS + "\n").getBytes(UTF_8));
    resources.put("plugin/hello.txt", helloContent.getBytes(UTF_8));
    resources.put("plugin/only-jar.txt", helloContent.getBytes(UTF_8));
    compileToJar(jarPath, Map.of(HOT_PLUGIN_CLASS, simplePluginSource(tag)), resources);
  }

  private void compileSimpleToDir(
      Path classesDir, Path resourcesDir, String tag, String helloContent) throws IOException {
    compileToDir(classesDir, Map.of(HOT_PLUGIN_CLASS, simplePluginSource(tag)), Map.of());
    writeResource(resourcesDir, SERVICE_FILE, (HOT_PLUGIN_CLASS + "\n").getBytes(UTF_8));
    writeResource(resourcesDir, "plugin/hello.txt", helloContent.getBytes(UTF_8));
  }

  private static String simplePluginSource(String tag) {
    return """
        package sozo.hotplugintest;
        import com.sun.net.httpserver.HttpExchange;
        import java.io.IOException;
        import java.io.InputStream;
        import java.nio.charset.StandardCharsets;
        import java.util.List;
        import java.util.Optional;
        import sozo.sozostudio.PluginHotReloadTest.Hooks;
        import sozo.sozostudio.SozoStudioServer;
        import sozo.sozostudio.StudioHttpUtil;
        import sozo.sozostudio.plugin.RegionContext;
        import sozo.sozostudio.plugin.SozoStudioPlugin;
        import sozo.sozostudio.plugin.StudioSession;
        public final class TestHotPlugin implements SozoStudioPlugin {
          private static final String TAG = "%s";
          public String gameId() { return "hot"; }
          public String studioTitle() { return "Hot Studio " + TAG; }
          public String subtitle() { return TAG; }
          public String brandAccent() { return "#38bdf8"; }
          public List<StudioTabSpec> tabs() { return List.of(); }
          public List<PaletteTarget> featuredPalettes() { return List.of(); }
          public List<String> budgetNotes() { return List.of(); }
          public Optional<byte[]> loadWebResource(String fileName) throws IOException {
            try (InputStream is = getClass().getResourceAsStream("/plugin/" + fileName)) {
              return is == null ? Optional.empty() : Optional.of(is.readAllBytes());
            }
          }
          public StudioSession createSession(SozoStudioServer.Config config) {
            return new StudioSession() {
              public void attachRegions(RegionContext ctx) {
                Hooks.record(TAG + "-regions:" + ctx.primaryRegion());
              }
              public boolean handleApi(HttpExchange ex, String m, String p, String[] s)
                  throws IOException {
                if ("GET".equals(m) && "/api/hot/version".equals(p)) {
                  StudioHttpUtil.sendBytes(ex, 200, "text/plain; charset=utf-8",
                      TAG.getBytes(StandardCharsets.UTF_8));
                  return true;
                }
                return false;
              }
              public void close() {
                Hooks.record(TAG + "-closed");
              }
            };
          }
        }
        """
        .formatted(tag);
  }

  private void buildV2Jar(Path jarPath) throws IOException {
    String helperSrc =
        """
        package sozo.hotplugintest;
        public final class V2Helper {
          public final String bonus;
          public V2Helper(String bonus) { this.bonus = bonus; }
          public String describe() { return "helper:" + bonus + ":method-ok"; }
        }
        """;
    String pluginSrc =
        """
        package sozo.hotplugintest;
        import com.sun.net.httpserver.HttpExchange;
        import java.io.IOException;
        import java.io.InputStream;
        import java.nio.charset.StandardCharsets;
        import java.util.List;
        import java.util.Optional;
        import sozo.sozostudio.PluginHotReloadTest.Hooks;
        import sozo.sozostudio.SozoStudioServer;
        import sozo.sozostudio.StudioHttpUtil;
        import sozo.sozostudio.plugin.RegionContext;
        import sozo.sozostudio.plugin.SozoStudioPlugin;
        import sozo.sozostudio.plugin.StudioSession;
        public final class TestHotPlugin implements SozoStudioPlugin {
          private final V2Helper helper = new V2Helper("field-ok");
          public String gameId() { return "hot"; }
          public String studioTitle() { return "Hot Studio V2"; }
          public String subtitle() { return "v2"; }
          public String brandAccent() { return "#22c55e"; }
          public List<StudioTabSpec> tabs() { return List.of(); }
          public List<PaletteTarget> featuredPalettes() { return List.of(); }
          public List<String> budgetNotes() { return List.of(); }
          public Optional<byte[]> loadWebResource(String fileName) throws IOException {
            try (InputStream is = getClass().getResourceAsStream("/plugin/" + fileName)) {
              return is == null ? Optional.empty() : Optional.of(is.readAllBytes());
            }
          }
          public StudioSession createSession(SozoStudioServer.Config config) {
            return new StudioSession() {
              public void attachRegions(RegionContext ctx) {
                Hooks.record("v2-regions:" + ctx.primaryRegion());
              }
              public boolean handleApi(HttpExchange ex, String m, String p, String[] s)
                  throws IOException {
                if ("GET".equals(m) && "/api/hot/version".equals(p)) {
                  String out = "v2:" + helper.describe();
                  StudioHttpUtil.sendBytes(ex, 200, "text/plain; charset=utf-8",
                      out.getBytes(StandardCharsets.UTF_8));
                  return true;
                }
                if ("GET".equals(m) && "/api/hot/slow".equals(p)) {
                  Hooks.awaitSlowRelease();
                  StudioHttpUtil.sendBytes(ex, 200, "text/plain; charset=utf-8",
                      "v2-slow-done".getBytes(StandardCharsets.UTF_8));
                  Hooks.record("v2-returned");
                  return true;
                }
                return false;
              }
              public void close() {
                Hooks.record("v2-closed");
              }
            };
          }
        }
        """;
    Map<String, String> sources = new LinkedHashMap<>();
    sources.put("sozo.hotplugintest.V2Helper", helperSrc);
    sources.put(HOT_PLUGIN_CLASS, pluginSrc);
    Map<String, byte[]> resources = new LinkedHashMap<>();
    resources.put(SERVICE_FILE, (HOT_PLUGIN_CLASS + "\n").getBytes(UTF_8));
    resources.put("plugin/hello.txt", "v2".getBytes(UTF_8));
    compileToJar(jarPath, sources, resources);
  }

  private void buildBrokenCreateSessionJar(Path jarPath) throws IOException {
    String src =
        """
        package sozo.hotplugintest;
        import java.util.List;
        import sozo.sozostudio.SozoStudioServer;
        import sozo.sozostudio.plugin.SozoStudioPlugin;
        import sozo.sozostudio.plugin.StudioSession;
        public final class TestHotPlugin implements SozoStudioPlugin {
          public String gameId() { return "hot"; }
          public String studioTitle() { return "Broken V3"; }
          public String subtitle() { return "v3"; }
          public String brandAccent() { return "#ef4444"; }
          public List<StudioTabSpec> tabs() { return List.of(); }
          public List<PaletteTarget> featuredPalettes() { return List.of(); }
          public List<String> budgetNotes() { return List.of(); }
          public StudioSession createSession(SozoStudioServer.Config config) {
            throw new RuntimeException("boom in " + config.projectDir());
          }
        }
        """;
    compileToJar(
        jarPath,
        Map.of(HOT_PLUGIN_CLASS, src),
        Map.of(SERVICE_FILE, (HOT_PLUGIN_CLASS + "\n").getBytes(UTF_8)));
  }

  private void buildBrokenConstructorJar(Path jarPath) throws IOException {
    String src =
        """
        package sozo.hotplugintest;
        import java.util.List;
        import sozo.sozostudio.plugin.SozoStudioPlugin;
        public final class TestHotPlugin implements SozoStudioPlugin {
          public TestHotPlugin() { throw new IllegalStateException("ctor boom"); }
          public String gameId() { return "hot"; }
          public String studioTitle() { return "Broken Ctor"; }
          public String subtitle() { return "v3b"; }
          public String brandAccent() { return "#ef4444"; }
          public List<StudioTabSpec> tabs() { return List.of(); }
          public List<PaletteTarget> featuredPalettes() { return List.of(); }
          public List<String> budgetNotes() { return List.of(); }
        }
        """;
    compileToJar(
        jarPath,
        Map.of(HOT_PLUGIN_CLASS, src),
        Map.of(SERVICE_FILE, (HOT_PLUGIN_CLASS + "\n").getBytes(UTF_8)));
  }

  private void compileToJar(
      Path jarPath, Map<String, String> sources, Map<String, byte[]> resources)
      throws IOException {
    Path workDir = Files.createTempDirectory(temp.getRoot().toPath(), "compile-");
    Path classesDir = workDir.resolve("classes");
    compileToDir(classesDir, sources, resources);
    Files.createDirectories(jarPath.getParent());
    try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath));
        Stream<Path> walk = Files.walk(classesDir)) {
      List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
      for (Path file : files) {
        String name = classesDir.relativize(file).toString().replace('\\', '/');
        jos.putNextEntry(new JarEntry(name));
        jos.write(Files.readAllBytes(file));
        jos.closeEntry();
      }
    }
  }

  private void compileToDir(
      Path classesDir, Map<String, String> sources, Map<String, byte[]> resources)
      throws IOException {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull("JDK compiler (ToolProvider.getSystemJavaCompiler) is required", compiler);
    Path srcDir = Files.createTempDirectory(temp.getRoot().toPath(), "src-");
    List<Path> sourceFiles = new ArrayList<>();
    for (Map.Entry<String, String> entry : sources.entrySet()) {
      Path file = srcDir.resolve(entry.getKey().replace('.', '/') + ".java");
      Files.createDirectories(file.getParent());
      Files.writeString(file, entry.getValue(), UTF_8);
      sourceFiles.add(file);
    }
    Files.createDirectories(classesDir);
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, UTF_8)) {
      Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(sourceFiles);
      List<String> options =
          List.of(
              "--release",
              "17",
              "-classpath",
              System.getProperty("java.class.path"),
              "-d",
              classesDir.toString());
      Boolean ok = compiler.getTask(null, fm, diagnostics, options, null, units).call();
      if (!Boolean.TRUE.equals(ok)) {
        StringBuilder sb = new StringBuilder("Synthetic plugin compilation failed:\n");
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
          sb.append(d).append('\n');
        }
        throw new IOException(sb.toString());
      }
    }
    for (Map.Entry<String, byte[]> entry : resources.entrySet()) {
      writeResource(classesDir, entry.getKey(), entry.getValue());
    }
  }

  private static void writeResource(Path root, String relPath, byte[] bytes) throws IOException {
    Path file = root.resolve(relPath);
    Files.createDirectories(file.getParent());
    Files.write(file, bytes);
  }
}
