package sozo.sozostudio;

import static sozo.sozostudio.StudioHttpUtil.*;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.StudioSession;

/**
 * Reusable synthetic {@link SozoStudioPlugin} &amp; {@link StudioSession} test fixture exposing an
 * editable 8x6 map grid ({@code map:plaza}), a translation/original string resource ({@code
 * str:intro}), and a Lua script ({@code lua:plaza_event}) with bidirectional evidence-backed refs.
 */
public final class SyntheticIdeFixturePlugin implements SozoStudioPlugin {
  @Override
  public String gameId() {
    return "synth";
  }

  @Override
  public String studioTitle() {
    return "Synthetic Test Studio";
  }

  @Override
  public String subtitle() {
    return "Contract v1 Fixture";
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
    return List.of("Synthetic fixture for automated IDE contract testing.");
  }

  @Override
  public StudioSession createSession(SozoStudioServer.Config config) {
    return new FixtureSession();
  }

  /** Ephemeral loopback runner for automated browser smoke QA against this synthetic fixture. */
  public static void main(String[] args) throws Exception {
    SozoStudioServer.Config cfg = SozoStudioCli.parseArgs(args, "synth", System.out);
    if (cfg == null) {
      return;
    }
    try (SozoStudioServer server = new SozoStudioServer(cfg, new SyntheticIdeFixturePlugin())) {
      server.start();
      System.out.println("Synthetic Test Studio listening at " + server.baseUrl() + "/");
      System.out.flush();
      Thread.sleep(120_000L);
    }
  }

  static final class FixtureSession implements StudioSession {
    private static final int MAP_W = 8;
    private static final int MAP_H = 6;

    private final Object lock = new Object();
    private int[] mapCells = {
      1, 1, 1, 1, 1, 1, 1, 1,
      1, 2, 2, 3, 3, 2, 2, 1,
      1, 2, 3, 3, 3, 3, 2, 1,
      1, 2, 2, 3, 3, 2, 2, 1,
      1, 2, 2, 2, 2, 2, 2, 1,
      1, 1, 1, 1, 1, 1, 1, 1,
    };
    private int mapRev = 1;

    private final String strOriginal =
        "Line 1: Welcome to the harbor plaza.\nLine 2: The northern gate is sealed.\nLine 3: Speak to the elder.";
    private String strWorking =
        "Line 1: Welcome to the sun-lit harbor plaza!\nLine 2: The northern gate is sealed.\nLine 3: Speak to the village elder.";
    private int strRev = 1;

    private String luaText =
        "-- Harbor plaza entry script\n"
            + "local MAP_PLAZA = 0x01\n\n"
            + "function on_enter_plaza(hero)\n"
            + "  if hero ~= nil then\n"
            + "    show_string(\"str:intro\")\n"
            + "  end\n"
            + "  return MAP_PLAZA\n"
            + "end\n";
    private int luaRev = 1;

    @Override
    public boolean handleApi(HttpExchange exchange, String method, String rawPath, String[] segs)
        throws IOException {
      if (segs.length < 3 || !"ide".equals(segs[1])) {
        return false;
      }
      if ("resources".equals(segs[2])) {
        requireMethod(exchange, method, "GET");
        handleResources(exchange);
        return true;
      }
      if ("resource".equals(segs[2])) {
        if ("GET".equals(method)) {
          String id = parseQuery(exchange.getRequestURI().getRawQuery()).get("id");
          handleGetResource(exchange, id);
          return true;
        }
        if ("POST".equals(method)) {
          handlePostResource(exchange);
          return true;
        }
      }
      if ("map".equals(segs[2])) {
        requireMethod(exchange, method, "POST");
        handlePostMap(exchange);
        return true;
      }
      return false;
    }

    private void handleResources(HttpExchange exchange) throws IOException {
      JsonArray resources =
          JsonArray.builder()
              .add(
                  JsonObject.builder()
                      .put("folder", "Maps")
                      .put("help", "Editable 8x6 BG1 test plaza. Select cells and widen tile 3.")
                      .put("id", "map:plaza")
                      .put("kind", "map")
                      .put("label", "Harbor Plaza")
                      .put(
                          "refs",
                          JsonArray.builder()
                              .add(
                                  JsonObject.builder()
                                      .put("id", "lua:plaza_event")
                                      .put("label", "on_enter_plaza")
                                      .put("line", 4)
                                      .build())
                              .build())
                      .build())
              .add(
                  JsonObject.builder()
                      .put("folder", "Strings")
                      .put("help", "Editable dialogue string with immutable original source.")
                      .put("id", "str:intro")
                      .put("kind", "string")
                      .put("label", "Plaza Greeting")
                      .put(
                          "refs",
                          JsonArray.builder()
                              .add(
                                  JsonObject.builder()
                                      .put("id", "lua:plaza_event")
                                      .put("label", "show_string call")
                                      .put("line", 6)
                                      .build())
                              .build())
                      .build())
              .add(
                  JsonObject.builder()
                      .put("folder", "Scripts")
                      .put("help", "Lua 5.3 entry script referencing map:plaza and str:intro.")
                      .put("id", "lua:plaza_event")
                      .put("kind", "lua")
                      .put("label", "plaza_event.lua")
                      .put(
                          "refs",
                          JsonArray.builder()
                              .add(
                                  JsonObject.builder()
                                      .put("id", "map:plaza")
                                      .put("label", "Harbor Plaza")
                                      .build())
                              .add(
                                  JsonObject.builder()
                                      .put("id", "str:intro")
                                      .put("label", "Plaza Greeting")
                                      .put("line", 1)
                                      .build())
                              .build())
                      .build())
              .build();
      sendJson(exchange, 200, JsonObject.builder().put("resources", resources).build());
    }

    private void handleGetResource(HttpExchange exchange, String id) throws IOException {
      synchronized (lock) {
        if ("map:plaza".equals(id)) {
          sendJson(exchange, 200, encodeMapDetail());
          return;
        }
        if ("str:intro".equals(id)) {
          sendJson(exchange, 200, encodeStrDetail());
          return;
        }
        if ("lua:plaza_event".equals(id)) {
          sendJson(exchange, 200, encodeLuaDetail());
          return;
        }
      }
      sendError(exchange, 404, "Unknown synthetic resource: " + id);
    }

    private void handlePostResource(HttpExchange exchange) throws IOException {
      JsonObject body = parseJsonBody(exchange);
      String id = body.getOptionalString("id");
      String text = body.getOptionalString("text");
      String rev = body.getOptionalString("revision");
      synchronized (lock) {
        if ("str:intro".equals(id)) {
          if (!("r" + strRev).equals(rev)) {
            sendError(exchange, 409, "Stale revision for str:intro");
            return;
          }
          strWorking = text;
          strRev++;
          sendJson(exchange, 200, encodeStrDetail());
          return;
        }
        if ("lua:plaza_event".equals(id)) {
          if (!("r" + luaRev).equals(rev)) {
            sendError(exchange, 409, "Stale revision for lua:plaza_event");
            return;
          }
          luaText = text;
          luaRev++;
          sendJson(exchange, 200, encodeLuaDetail());
          return;
        }
      }
      sendError(exchange, 404, "Unknown editable resource: " + id);
    }

    private void handlePostMap(HttpExchange exchange) throws IOException {
      JsonObject body = parseJsonBody(exchange);
      String id = body.getOptionalString("id");
      String rev = body.getOptionalString("revision");
      String layer = body.getOptionalString("layer");
      JsonArray changes = body.getArray("changes");
      synchronized (lock) {
        if (!"map:plaza".equals(id)) {
          sendError(exchange, 404, "Unknown map: " + id);
          return;
        }
        if (!"BG1".equals(layer)) {
          sendError(exchange, 400, "Unsupported layer: " + layer);
          return;
        }
        if (!("m" + mapRev).equals(rev)) {
          sendError(exchange, 409, "Stale revision for map:plaza");
          return;
        }
        int[] next = Arrays.copyOf(mapCells, mapCells.length);
        for (int i = 0; i < changes.size(); i++) {
          JsonObject c = changes.get(i).asObject();
          int x = c.getInt("x");
          int y = c.getInt("y");
          int before = c.getInt("before");
          int after = c.getInt("after");
          if (x < 0 || x >= MAP_W || y < 0 || y >= MAP_H) {
            sendError(exchange, 400, String.format(Locale.ROOT, "Out of bounds (%d,%d)", x, y));
            return;
          }
          int idx = y * MAP_W + x;
          if (next[idx] != before) {
            sendError(exchange, 409, String.format(Locale.ROOT, "Stale cell (%d,%d)", x, y));
            return;
          }
          next[idx] = after;
        }
        mapCells = next;
        mapRev++;
        sendJson(exchange, 200, encodeMapDetail());
      }
    }

    private JsonObject encodeMapDetail() {
      JsonObject grid =
          JsonObject.builder()
              .put("cells", JsonArray.ofInts(mapCells))
              .put("height", MAP_H)
              .put("layer", "BG1")
              .put("width", MAP_W)
              .build();
      return JsonObject.builder()
          .put("details", "Synthetic 8x6 BG1 plaza · rev m" + mapRev)
          .put("editable", true)
          .put("grid", grid)
          .put("id", "map:plaza")
          .put("revision", "m" + mapRev)
          .build();
    }

    private JsonObject encodeStrDetail() {
      return JsonObject.builder()
          .put("details", "Synthetic translation entry · rev r" + strRev)
          .put("editable", true)
          .put("id", "str:intro")
          .put("language", "text")
          .put("original", strOriginal)
          .put("revision", "r" + strRev)
          .put("text", strWorking)
          .build();
    }

    private JsonObject encodeLuaDetail() {
      return JsonObject.builder()
          .put("details", "Synthetic Lua 5.3 script · rev r" + luaRev)
          .put("editable", true)
          .put("id", "lua:plaza_event")
          .put("language", "lua")
          .put("revision", "r" + luaRev)
          .put("text", luaText)
          .build();
    }
  }
}
