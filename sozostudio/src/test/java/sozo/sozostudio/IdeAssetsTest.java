package sozo.sozostudio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class IdeAssetsTest {
  @Rule public final TemporaryFolder project = new TemporaryFolder();

  @Test
  public void servesOnlyRegisteredModulesAndStylesheets() throws Exception {
    var config = new SozoStudioServer.Config(
        project.getRoot().toPath(), null, null, null, null, null, null, null, "127.0.0.1", 0, null);
    try (var server = new SozoStudioServer(config)) {
      server.start();
      HttpClient client = HttpClient.newHttpClient();
      URI root = URI.create(server.baseUrl() + "/ide/");
      for (String file : List.of(
          "shell.js", "shell.css", "editor.js", "editor.css", "play.js", "play.css",
          "assist.js", "assist.css", "search.js", "search.css", "research.js", "research.css",
          "research-lab.js")) {
        var request = HttpRequest.newBuilder(root.resolve(file)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(file, 200, response.statusCode());
        String mime = file.endsWith(".js") ? "application/javascript" : "text/css";
        assertTrue(file, response.headers().firstValue("Content-Type").orElseThrow().startsWith(mime));
        assertTrue(file, response.body().length > 0);
        try (InputStream bundled = getClass().getResourceAsStream("web/ide/" + file)) {
          assertNotNull(file, bundled);
          assertArrayEquals(file, bundled.readAllBytes(), response.body());
        }
      }
      var unregistered = HttpRequest.newBuilder(root.resolve("index.html")).GET().build();
      assertEquals(404, client.send(unregistered, HttpResponse.BodyHandlers.discarding()).statusCode());
    }
  }
}
