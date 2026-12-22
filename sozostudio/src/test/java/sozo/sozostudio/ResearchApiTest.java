package sozo.sozostudio;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.sozostudio.SozoStudioServer.Config;

public final class ResearchApiTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final HttpClient client = HttpClient.newHttpClient();
  private String endpoint;
  private static final String JSON = "application/json; charset=utf-8";

  @Test
  public void identityIgnoresCopierHeaderAndDistinguishesProjects() throws Exception {
    Path project = temporary.newFolder().toPath();
    Config config = Config.forProject(project);
    String fallback = ResearchApi.identity(config);
    assertTrue(fallback.startsWith("project:"));
    assertNotEquals(
        fallback, ResearchApi.identity(Config.forProject(temporary.newFolder().toPath())));
    byte[] payload = new byte[32768];
    payload[3] = (byte) 0xca;
    byte[] headered = new byte[512 + payload.length];
    System.arraycopy(payload, 0, headered, 512, payload.length);
    String expected =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    for (byte[] bytes : new byte[][] {payload, headered}) {
      Path file = Files.write(project.resolve("source.sfc"), bytes);
      assertEquals(expected, ResearchApi.identity(config.withBaseRomPath(file)));
    }
  }

  @Test
  public void storeHttpRoundTripAndConflict() throws Exception {
    try (SozoStudioServer server = start()) {
      endpoint = "http://127.0.0.1:" + server.port() + "/api/research";
      JsonObject initial = request("", null, null, 200);
      JsonObject entry =
          JsonObject.builder().put("id", "m:1").put("symbol", "Timer").put("type", "u8").build();
      String edit =
          JsonObject.builder()
              .put("entry", entry)
              .put("revision", initial.getString("revision"))
              .build()
              .toCompactString();
      JsonObject changed = request("", edit, JSON, 200);
      assertEquals(entry, changed.getArray("entries").get(0));
      request("", edit, JSON, 409);
      assertEquals(changed, request("", null, null, 200));
      String delete =
          JsonObject.builder()
              .put("delete", "m:1")
              .put("revision", changed.getString("revision"))
              .build()
              .toCompactString();
      assertEquals(0, request("", delete, JSON, 200).getArray("entries").size());
    }
  }

  @Test
  public void routesAreTypedBoundedAndRequireJson() throws Exception {
    try (SozoStudioServer server = start()) {
      endpoint = "http://127.0.0.1:" + server.port() + "/api/research";
      request("/tool", "{}", JSON, 404);
      request("/inspect/extra", "{}", JSON, 404);
      request("/inspect", null, null, 405);
      request("", "{}", "text/plain", 415);
      request("/experiment", "{}", "application/jsonp", 415);
      request("", "[]", JSON, 400);
      request("", " ".repeat((1 << 20) + 1), JSON, 413);
      request("/watch", "{\"space\":\"wram\",\"address\":16,\"length\":1}", JSON, 503);
    }
  }

  @Test
  public void unwrapsSylphTelemetryWithoutChangingQuotedNumbers() throws Exception {
    String envelope =
        """
        {"ok":true,"result":{"elapsed_ms":1.5e-3,"counter":18446744073709551615,
         "signed":-8,"note":"\\\"1.5\\\" at $00:8000"}}
        """;
    JsonObject result = ResearchApi.result(200, envelope.getBytes(UTF_8));
    assertEquals("1.5e-3", result.getString("elapsed_ms"));
    assertEquals("18446744073709551615", result.getString("counter"));
    assertEquals(-8, result.getInt("signed"));
    assertEquals("\"1.5\" at $00:8000", result.getString("note"));
    assertThrows(IOException.class, () -> ResearchApi.result(500, envelope.getBytes(UTF_8)));
    assertThrows(
        IOException.class, () -> ResearchApi.result(200, "{\"ok\":false}".getBytes(UTF_8)));
    assertThrows(IOException.class, () -> ResearchApi.result(200, "not JSON".getBytes(UTF_8)));
  }

  private SozoStudioServer start() throws IOException {
    Config config = Config.forProject(temporary.newFolder().toPath()).withPort(0);
    SozoStudioServer server = new SozoStudioServer(config);
    server.start();
    return server;
  }

  private JsonObject request(String suffix, String body, String type, int expected)
      throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint + suffix));
    if (body != null) {
      request.header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofString(body));
    }
    HttpResponse<String> response =
        client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(response.body(), expected, response.statusCode());
    return JsonParser.parseObject(response.body());
  }
}
