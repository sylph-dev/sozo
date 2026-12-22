package sozo.sozostudio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;

/**
 * Automated tests for the Contract v1 synthetic {@link SyntheticIdeFixturePlugin} (editable map
 * grid + atomic {@code POST /api/ide/map} + translation/original compare + stale revision 409) and
 * generic folder deduplication in {@link CoreIdeResourceProvider}.
 */
public final class SyntheticIdeSessionTest {

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void genericFallbackDeduplicatesRedundantSubfolderName() throws Exception {
    Path projectDir = tempFolder.newFolder("dedup-proj").toPath();
    Path modsLua = projectDir.resolve("mods/lua");
    Files.createDirectories(modsLua);
    Files.writeString(modsLua.resolve("intro.lua"), "-- hello\n", StandardCharsets.UTF_8);

    CoreIdeResourceProvider provider =
        new CoreIdeResourceProvider(SozoStudioServer.Config.forProject(projectDir));
    JsonArray resources = provider.listResources().getArray("resources");
    assertEquals(1, resources.size());
    assertEquals("Mods/Lua", resources.get(0).asObject().getString("folder"));
  }

  @Test
  public void syntheticSessionSupportsEditableMapAndTranslationCompare() throws Exception {
    Path projectDir = tempFolder.newFolder("synth-session-proj").toPath();
    SozoStudioServer.Config cfg =
        SozoStudioServer.Config.forProject(projectDir)
            .withPort(0)
            .withGameId("synth")
            .withSylphUrl("none");

    try (SozoStudioServer server = new SozoStudioServer(cfg, new SyntheticIdeFixturePlugin())) {
      server.start();
      String base = "http://127.0.0.1:" + server.port();
      HttpClient client = HttpClient.newHttpClient();

      // 1. Resources index
      HttpResponse<String> listResp =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/api/ide/resources")).GET().build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, listResp.statusCode());
      assertEquals(3, JsonParser.parseObject(listResp.body()).getArray("resources").size());

      // 2. Editable map grid + atomic POST /api/ide/map + 409 stale guard
      HttpResponse<String> mapResp =
          client.send(
              HttpRequest.newBuilder(
                      URI.create(base + "/api/ide/resource?id=" + URLEncoder.encode("map:plaza", StandardCharsets.UTF_8)))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, mapResp.statusCode());
      JsonObject mapDet = JsonParser.parseObject(mapResp.body());
      assertEquals("m1", mapDet.getString("revision"));
      assertEquals(48, mapDet.getObject("grid").getArray("cells").size());

      HttpResponse<String> editOk =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/api/ide/map"))
                  .header("Content-Type", "application/json")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          "{\"id\":\"map:plaza\",\"revision\":\"m1\",\"layer\":\"BG1\",\"changes\":[{\"x\":2,\"y\":1,\"before\":2,\"after\":3}]}",
                          StandardCharsets.UTF_8))
                  .build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, editOk.statusCode());
      JsonObject mapAfter = JsonParser.parseObject(editOk.body());
      assertEquals("m2", mapAfter.getString("revision"));
      assertEquals(3, mapAfter.getObject("grid").getArray("cells").get(1 * 8 + 2).asInt());

      HttpResponse<String> editStale =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/api/ide/map"))
                  .header("Content-Type", "application/json")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          "{\"id\":\"map:plaza\",\"revision\":\"m1\",\"layer\":\"BG1\",\"changes\":[{\"x\":2,\"y\":1,\"before\":2,\"after\":3}]}",
                          StandardCharsets.UTF_8))
                  .build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(409, editStale.statusCode());

      // 3. Translation compare resource has immutable original + editable working text
      HttpResponse<String> strResp =
          client.send(
              HttpRequest.newBuilder(
                      URI.create(base + "/api/ide/resource?id=" + URLEncoder.encode("str:intro", StandardCharsets.UTF_8)))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, strResp.statusCode());
      JsonObject strDet = JsonParser.parseObject(strResp.body());
      assertTrue(strDet.getString("original").contains("Welcome to the harbor plaza."));
      assertTrue(strDet.getString("text").contains("sun-lit harbor plaza!"));
    }
  }
}
