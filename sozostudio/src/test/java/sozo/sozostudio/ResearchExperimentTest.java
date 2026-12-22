package sozo.sozostudio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonInt;
import sozo.kintsugi.json.JsonObject;

public final class ResearchExperimentTest {
  private static JsonObject.Builder plan() {
    return JsonObject.builder()
        .put("space", "wram")
        .put("address", 16)
        .put("length", 2)
        .put("frames", 1);
  }

  @Test
  public void pairedRunsCompareWithControlAndSeparateIoFromWrites() throws IOException {
    CopyProbe probe = new CopyProbe();
    JsonObject result =
        ResearchExperiment.run(
            probe, plan().put("mutation", "ab 00").put("expected", "abab").build());
    assertEquals("0100", result.getString("before"));
    assertEquals("0101", result.getString("control"));
    assertEquals("ABAB", result.getString("after"));
    assertEquals(2, result.getObject("delta").getInt("wram_changed"));
    assertTrue(result.getBool("changed"));
    assertTrue(result.getBool("asserted"));
    assertTrue(result.getBool("passed"));
    assertEquals(1, result.getArray("trace").size());
    JsonObject write = result.getArray("trace").get(0).asObject();
    assertEquals(17, write.getInt("address"));
    assertEquals(171, write.getInt("value"));
    assertEquals("write", write.getString("kind"));
    assertEquals("$00:4210", result.getArray("ioReads").get(0).asObject().getString("address"));
    assertFalse(result.getBool("readsSupported"));
    assertFalse(result.getBool("truncated"));
    assertFalse(probe.open);
  }

  @Test
  public void unmodifiedRunCanFailAnAssertionAndSignalOverflow() throws IOException {
    CopyProbe probe = new CopyProbe();
    probe.overflow = true;
    JsonObject result = ResearchExperiment.run(probe, plan().put("expected", "FFFF").build());
    assertFalse(result.getBool("passed"));
    assertTrue(result.getBool("truncated"));
    assertEquals(0, result.getObject("delta").getInt("wram_changed"));
    assertFalse(probe.open);
  }

  @Test
  public void interruptedRunCannotReportSuccessAndReleasesFork() {
    CopyProbe probe = new CopyProbe();
    probe.interrupt = true;
    assertThrows(IOException.class, () -> ResearchExperiment.run(probe, plan().build()));
    assertFalse(probe.open);
  }

  @Test
  public void unsafeRequestsRejectedBeforeOpeningFork() {
    ResearchTools unused =
        (tool, args) -> {
          throw new AssertionError("unexpected probe");
        };
    for (JsonObject request :
        List.of(
            plan().putOrReplace("address", JsonInt.of(131071)).build(),
            plan().put("handle", "p1").build(),
            plan().put("mutation", "0x01").build(),
            plan().put("expected", "FF").build(),
            JsonObject.builder()
                .put("space", "cpu")
                .put("address", 1)
                .put("length", 1)
                .put("frames", 1)
                .build(),
            JsonObject.builder()
                .put("space", "wram")
                .put("address", 0)
                .put("length", 1)
                .put("frames", 121)
                .build())) {
      assertThrows(IllegalArgumentException.class, () -> ResearchExperiment.run(unused, request));
    }
  }

  /** A tiny machine that copies WRAM[16] to WRAM[17] on each frame. */
  private static final class CopyProbe implements ResearchTools {
    private final List<String> snapshots = new ArrayList<>();
    private String bytes = "0100";
    private boolean open;
    private boolean journal;
    private boolean overflow;
    private boolean interrupt;

    @Override
    public JsonObject call(String tool, JsonObject args) {
      assertEquals("sylph_probe", tool);
      String op = args.getString("op");
      JsonObject.Builder response = JsonObject.builder();
      if (op.equals("open")) {
        assertFalse(open);
        open = true;
        return response.put("handle", "p8").build();
      }
      assertTrue(open);
      assertEquals("p8", args.getString("handle"));
      if (op.equals("read") || op.equals("write")) {
        assertEquals("wram", args.getString("region"));
        assertEquals(16, args.getInt("address"));
      }
      switch (op) {
        case "read" -> response.put("hex", bytes);
        case "snapshot" -> {
          snapshots.add(bytes);
          response.put("snapshot", "s" + snapshots.size());
        }
        case "restore" -> {
          bytes = snapshot(args);
          response.put("restored", args.getString("snapshot"));
        }
        case "write" -> {
          bytes = args.getString("hex");
          response.put("written", bytes.length() / 2).put("tainted_live", false);
        }
        case "journal" -> {
          switch (args.getString("action")) {
            case "enable" -> journal = true;
            case "clear" -> journal = false;
            case "get" -> {
              assertTrue(journal);
              response
                  .put("total", 3)
                  .put("overflowed", overflow)
                  .put(
                      "events",
                      JsonArray.builder()
                          .add(event("io_read").put("address", "$00:4210").build())
                          .add(event("wram_write").put("wram", 17).build())
                          .add(event("wram_write").put("wram", 18).build())
                          .build());
            }
            default -> throw new AssertionError(args);
          }
        }
        case "frames" -> {
          bytes = bytes.substring(0, 2).repeat(2);
          response.put("frames_run", journal && interrupt ? 0 : args.getInt("count"));
        }
        case "diff" ->
            response
                .put("wram_changed", snapshot(args).equals(bytes) ? 0 : 2)
                .put("wram", JsonArray.empty())
                .put("cpu", JsonObject.empty());
        case "close" -> {
          open = false;
          response.put("closed", "p8");
        }
        default -> throw new AssertionError(op);
      }
      return response.build();
    }

    private String snapshot(JsonObject args) {
      return snapshots.get(Integer.parseInt(args.getString("snapshot").substring(1)) - 1);
    }

    private JsonObject.Builder event(String kind) {
      return JsonObject.builder()
          .put("kind", kind)
          .put("value", Integer.parseInt(bytes.substring(0, 2), 16))
          .put("pc", "$00:8009")
          .put("frame", 1);
    }
  }
}
