package sozo.sozostudio;

import static sozo.sozostudio.StudioHttpUtil.readBodyBytesBounded;
import static sozo.sozostudio.StudioHttpUtil.sendError;
import static sozo.sozostudio.StudioHttpUtil.sendJson;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.ConcurrentModificationException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;

/** HTTP handler for {@code GET /api/replays} and {@code POST /api/replays}. */
final class ReplayApi {
  private static final int MAX_REQUEST_BYTES = 1 << 20;

  private final SozoStudioServer.Config config;
  private ReplayStore store;

  ReplayApi(SozoStudioServer.Config config) {
    this.config = config;
  }

  private synchronized ReplayStore store() throws IOException {
    if (store == null) {
      store = new ReplayStore(config.projectDir(), ResearchApi.identity(config));
    }
    return store;
  }

  void handle(HttpExchange exchange, String method, String[] segments) throws IOException {
    if (segments.length != 2) {
      sendError(exchange, 404, "Unknown replay endpoint");
      return;
    }
    if ("GET".equals(method)) {
      sendJson(exchange, 200, store().read());
      return;
    }
    if (!"POST".equals(method)) {
      exchange.getResponseHeaders().set("Allow", "GET, POST");
      sendError(exchange, 405, "Method not allowed");
      return;
    }
    String type = exchange.getRequestHeaders().getFirst("Content-Type");
    if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
      sendError(exchange, 415, "Expected application/json");
      return;
    }
    byte[] bytes = readBodyBytesBounded(exchange, MAX_REQUEST_BYTES);
    JsonObject request = JsonParser.parseObject(bytes);
    try {
      sendJson(exchange, 200, store().update(request));
    } catch (ConcurrentModificationException stale) {
      JsonObject current = store().read();
      sendJson(
          exchange,
          409,
          JsonObject.builder()
              .put("ok", false)
              .put("status", 409)
              .put("error", stale.getMessage())
              .put("current", current)
              .build());
    }
  }
}
