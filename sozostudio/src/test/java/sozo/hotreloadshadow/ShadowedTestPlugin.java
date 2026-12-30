package sozo.hotreloadshadow;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import sozo.sozostudio.SozoStudioServer;
import sozo.sozostudio.StudioHttpUtil;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.StudioSession;

/**
 * Test-only plugin placed on the parent application classpath outside {@code sozo.sozostudio.*} to
 * verify that {@link sozo.sozostudio.ChildFirstPluginClassLoader} loads freshly compiled child
 * bytecode instead of returning the stale parent-classpath class of the same name.
 */
public final class ShadowedTestPlugin implements SozoStudioPlugin {
  @Override
  public String gameId() {
    return "shadow";
  }

  @Override
  public String studioTitle() {
    return "Shadow Parent";
  }

  @Override
  public String subtitle() {
    return "parent";
  }

  @Override
  public String brandAccent() {
    return "#38bdf8";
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
  public Optional<byte[]> loadWebResource(String fileName) {
    if ("marker.txt".equals(fileName)) {
      return Optional.of("parent-marker".getBytes(StandardCharsets.UTF_8));
    }
    return Optional.empty();
  }

  @Override
  public StudioSession createSession(SozoStudioServer.Config config) {
    return new StudioSession() {
      @Override
      public boolean handleApi(
          HttpExchange exchange, String method, String rawPath, String[] segs) throws IOException {
        if ("GET".equals(method) && "/api/shadow".equals(rawPath)) {
          StudioHttpUtil.sendBytes(
              exchange,
              200,
              "text/plain; charset=utf-8",
              "parent-app-classpath".getBytes(StandardCharsets.UTF_8));
          return true;
        }
        return false;
      }
    };
  }
}
