package sozo.sozostudio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.SozoStudioPlugin.WorkspaceViewSpec;

/** Tests for optional plugin-supplied IDE workspace views and iframe embedding headers. */
public final class WorkspaceViewTest {

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void workspaceViewsDefaultToEmptyAndSerializeEmptyArray() throws Exception {
    SozoStudioPlugin minimal = minimalPlugin(null, false);
    assertTrue(minimal.workspaceViews().isEmpty());

    Path projectDir = tempFolder.newFolder("ws-default").toPath();
    SozoStudioServer.Config cfg = SozoStudioServer.Config.forProject(projectDir).withPort(0);
    try (SozoStudioServer server = new SozoStudioServer(cfg, minimal)) {
      server.start();
      HttpClient client = HttpClient.newHttpClient();
      for (String path : List.of("/api/status", "/api/plugin")) {
        JsonObject body = getJson(client, server.baseUrl() + path);
        JsonObject sp = body.getObject("studio_plugin");
        assertTrue(path + " should include workspace_views", sp.containsKey("workspace_views"));
        assertEquals(0, sp.getArray("workspace_views").size());
      }
    }
  }

  @Test
  public void nullWorkspaceViewsListSerializesSafelyAsEmptyArray() throws Exception {
    SozoStudioPlugin nullReturning = minimalPlugin(null, true);
    Path projectDir = tempFolder.newFolder("ws-null").toPath();
    SozoStudioServer.Config cfg = SozoStudioServer.Config.forProject(projectDir).withPort(0);
    try (SozoStudioServer server = new SozoStudioServer(cfg, nullReturning)) {
      server.start();
      HttpClient client = HttpClient.newHttpClient();
      for (String path : List.of("/api/status", "/api/plugin")) {
        JsonObject sp = getJson(client, server.baseUrl() + path).getObject("studio_plugin");
        assertEquals(0, sp.getArray("workspace_views").size());
      }
    }
  }

  @Test
  public void filtersInvalidUrlsAndCollidingIdsAndServesEmbeddablePluginHtml() throws Exception {
    List<WorkspaceViewSpec> declared =
        Arrays.asList(
            null,
            new WorkspaceViewSpec(
                "overview", "  Overview  ", "/plugin/overview.html", "  Project Overview  "),
            new WorkspaceViewSpec("metrics-2", "Metrics", "/plugin/metrics.html?tab=all", null),
            new WorkspaceViewSpec("blank-title", "Atlas", "/plugin/atlas.html#top", "   "),
            // Duplicate ID must be ignored (first wins)
            new WorkspaceViewSpec("overview", "Duplicate", "/plugin/dup.html", "Dup"),
            // Built-in collisions
            new WorkspaceViewSpec("workbench", "WB", "/plugin/x.html", "WB"),
            new WorkspaceViewSpec("search", "Search", "/plugin/x.html", "Search"),
            new WorkspaceViewSpec("research", "Research", "/plugin/x.html", "Research"),
            new WorkspaceViewSpec("play", "Play", "/plugin/x.html", "Play"),
            new WorkspaceViewSpec("palettes", "Palettes", "/plugin/x.html", "Palettes"),
            new WorkspaceViewSpec("compare", "Compare", "/plugin/x.html", "Compare"),
            new WorkspaceViewSpec("classic", "Classic", "/plugin/x.html", "Classic"),
            // Malformed IDs
            new WorkspaceViewSpec(null, "NullId", "/plugin/x.html", "NullId"),
            new WorkspaceViewSpec("", "EmptyId", "/plugin/x.html", "EmptyId"),
            new WorkspaceViewSpec("UpperCase", "Upper", "/plugin/x.html", "Upper"),
            new WorkspaceViewSpec("has_underscore", "Under", "/plugin/x.html", "Under"),
            new WorkspaceViewSpec("has space", "Space", "/plugin/x.html", "Space"),
            new WorkspaceViewSpec("../escape", "Escape", "/plugin/x.html", "Escape"),
            new WorkspaceViewSpec("a/b", "Slash", "/plugin/x.html", "Slash"),
            // Blank or missing labels
            new WorkspaceViewSpec("no-label", null, "/plugin/x.html", "Title"),
            new WorkspaceViewSpec("blank-label", "   ", "/plugin/x.html", "Title"),
            // Unsafe URLs
            new WorkspaceViewSpec("ext", "Ext", "https://evil.test/view.html", "Ext"),
            new WorkspaceViewSpec("http", "Http", "http://127.0.0.1/plugin/x.html", "Http"),
            new WorkspaceViewSpec("js", "Js", "javascript:alert(1)", "Js"),
            new WorkspaceViewSpec("proto", "Proto", "//evil.test/view.html", "Proto"),
            new WorkspaceViewSpec("dbl", "Double", "/plugin//double.html", "Double"),
            new WorkspaceViewSpec("dotdot", "DotDot", "/plugin/../classic/index.html", "DotDot"),
            new WorkspaceViewSpec("dotdot2", "DotDot2", "/plugin/a..b.html", "DotDot2"),
            new WorkspaceViewSpec("ws", "WS", "/plugin/has space.html", "WS"),
            new WorkspaceViewSpec("tab", "Tab", "/plugin/has\ttab.html", "Tab"),
            new WorkspaceViewSpec("nl", "NL", "/plugin/has\nnl.html", "NL"),
            new WorkspaceViewSpec("bs", "BS", "/plugin/back\\slash.html", "BS"),
            new WorkspaceViewSpec("outside", "Outside", "/classic/", "Outside"),
            new WorkspaceViewSpec("bare", "Bare", "/plugin/", "Bare"),
            new WorkspaceViewSpec("queryonly", "QueryOnly", "/plugin/?k=v", "QueryOnly"),
            new WorkspaceViewSpec("hashonly", "HashOnly", "/plugin/#frag", "HashOnly"),
            new WorkspaceViewSpec("emptyurl", "EmptyUrl", "", "EmptyUrl"),
            new WorkspaceViewSpec("nullurl", "NullUrl", null, "NullUrl"));

    SozoStudioPlugin plugin = minimalPlugin(declared, true);
    Path projectDir = tempFolder.newFolder("ws-filtered").toPath();
    SozoStudioServer.Config cfg = SozoStudioServer.Config.forProject(projectDir).withPort(0);
    try (SozoStudioServer server = new SozoStudioServer(cfg, plugin)) {
      server.start();
      HttpClient client = HttpClient.newHttpClient();

      for (String path : List.of("/api/status", "/api/plugin")) {
        JsonObject sp = getJson(client, server.baseUrl() + path).getObject("studio_plugin");
        JsonArray views = sp.getArray("workspace_views");
        assertEquals(path + " should serialize only valid views", 3, views.size());

        JsonObject first = views.get(0).asObject();
        assertEquals(Set.of("id", "label", "title", "url"), first.keys());
        assertEquals("overview", first.getString("id"));
        assertEquals("Overview", first.getString("label"));
        assertEquals("Project Overview", first.getString("title"));
        assertEquals("/plugin/overview.html", first.getString("url"));

        JsonObject second = views.get(1).asObject();
        assertEquals("metrics-2", second.getString("id"));
        assertEquals("Metrics", second.getString("label"));
        assertEquals("Metrics", second.getString("title"));
        assertEquals("/plugin/metrics.html?tab=all", second.getString("url"));

        JsonObject third = views.get(2).asObject();
        assertEquals("blank-title", third.getString("id"));
        assertEquals("Atlas", third.getString("label"));
        assertEquals("Atlas", third.getString("title"));
        assertEquals("/plugin/atlas.html#top", third.getString("url"));
      }

      HttpResponse<String> htmlResp =
          client.send(
              HttpRequest.newBuilder(URI.create(server.baseUrl() + "/plugin/overview.html"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, htmlResp.statusCode());
      assertEquals(
          "text/html; charset=utf-8",
          htmlResp.headers().firstValue("Content-Type").orElse(""));
      assertEquals(
          "SAMEORIGIN", htmlResp.headers().firstValue("X-Frame-Options").orElse(""));
      assertFalse(htmlResp.headers().firstValue("Content-Security-Policy").isPresent());
      assertTrue(htmlResp.body().contains("Overview Fixture"));
    }
  }

  private static JsonObject getJson(HttpClient client, String url) throws Exception {
    HttpResponse<String> resp =
        client.send(
            HttpRequest.newBuilder(URI.create(url)).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    assertEquals("Expected 200 for " + url, 200, resp.statusCode());
    return JsonParser.parseObject(resp.body());
  }

  private static SozoStudioPlugin minimalPlugin(
      List<WorkspaceViewSpec> views, boolean overrideWorkspaceViews) {
    if (!overrideWorkspaceViews) {
      return new SozoStudioPlugin() {
        @Override
        public String gameId() {
          return "fixture";
        }

        @Override
        public String studioTitle() {
          return "Fixture Studio";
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
      };
    }
    return new SozoStudioPlugin() {
      @Override
      public String gameId() {
        return "fixture";
      }

      @Override
      public String studioTitle() {
        return "Fixture Studio";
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
      public List<WorkspaceViewSpec> workspaceViews() {
        return views;
      }

      @Override
      public Optional<byte[]> loadWebResource(String fileName) {
        if ("overview.html".equals(fileName)) {
          return Optional.of("<!doctype html><h1>Overview Fixture</h1>".getBytes(StandardCharsets.UTF_8));
        }
        return Optional.empty();
      }
    };
  }
}
