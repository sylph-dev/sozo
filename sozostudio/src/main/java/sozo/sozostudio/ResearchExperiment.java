package sozo.sozostudio;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonValue;

/** Paired control and experimental runs on a single private Sylph fork, never the live machine. */
final class ResearchExperiment {
  private static final int JOURNAL_LIMIT = 1024;
  private static final int TRACE_LIMIT = 128;
  private static final int IO_LIMIT = 32;

  private ResearchExperiment() {}

  private record Plan(int address, int length, int frames, String mutation, String expected) {
    static Plan parse(JsonObject request) {
      try {
        request.rejectUnknownKeys(
            Set.of("space", "address", "length", "frames", "mutation", "expected"), false);
        int address = request.getInt("address");
        int length = request.getInt("length");
        int frames = request.getInt("frames");
        if (!request.getString("space").equals("wram")
            || length < 1
            || length > 64
            || address < 0
            || address > 0x20000 - length) {
          throw new IllegalArgumentException("Select 1–64 bytes wholly inside WRAM");
        }
        if (frames < 1 || frames > 120) {
          throw new IllegalArgumentException("Select 1–120 frames");
        }
        return new Plan(
            address,
            length,
            frames,
            bytes(request, "mutation", length),
            bytes(request, "expected", length));
      } catch (JsonException e) {
        throw new IllegalArgumentException(e.getMessage(), e);
      }
    }

    private static String bytes(JsonObject request, String key, int length) {
      if (!request.containsKey(key)) return null;
      String text = request.getString(key);
      if (text.length() > 3 * length || !text.matches("[0-9a-fA-F]{2}(?: ?[0-9a-fA-F]{2})*")) {
        throw new IllegalArgumentException(key + " must contain hexadecimal byte pairs");
      }
      String hex = text.replace(" ", "").toUpperCase(Locale.ROOT);
      if (hex.length() != 2 * length) {
        throw new IllegalArgumentException(key + " must span the selected bytes");
      }
      return hex;
    }
  }

  static JsonObject run(ResearchTools tools, JsonObject request) throws IOException {
    Plan plan = Plan.parse(request);
    try (Fork fork = Fork.open(tools, plan)) {
      String before = fork.read();
      String origin = fork.snapshot();
      fork.advance();
      String control = fork.read();
      String baseline = fork.snapshot();

      // Restore only the fork. Do not include control activity or our own patch in the trace.
      JsonObject restored = fork.call("restore", JsonObject.builder().put("snapshot", origin));
      if (!origin.equals(restored.getString("restored")) || !before.equals(fork.read())) {
        throw new IOException("Probe did not restore the starting bytes");
      }
      if (plan.mutation() != null) fork.patch();
      fork.call("journal", JsonObject.builder().put("action", "clear"));
      fork.call("journal", JsonObject.builder().put("action", "enable").put("io_reads", true));
      fork.advance();
      String after = fork.read();
      JsonObject diff =
          fork.call("diff", JsonObject.builder().put("snapshot", baseline).put("limit", 64));
      JsonObject.Builder result =
          JsonObject.builder()
              .put("before", before)
              .put("control", control)
              .put("after", after)
              .put("changed", !before.equals(after))
              .put("asserted", plan.expected() != null)
              .put("passed", plan.expected() == null || plan.expected().equals(after))
              .put(
                  "delta",
                  JsonObject.builder()
                      .put("wram_changed", diff.getInt("wram_changed"))
                      .put("wram", diff.getArray("wram"))
                      .put("cpu", diff.getObject("cpu"))
                      .build());
      fork.trace(result);
      return result.build();
    } catch (JsonException e) {
      throw new IOException("Malformed Sylph probe response", e);
    }
  }

  private record Fork(ResearchTools tools, Plan plan, String handle) implements AutoCloseable {
    static Fork open(ResearchTools tools, Plan plan) throws IOException {
      JsonObject opened =
          tools.call(
              "sylph_probe",
              JsonObject.builder()
                  .put("op", "open")
                  .put("from", "live")
                  .put("journal", false)
                  .put("max_events", JOURNAL_LIMIT)
                  .build());
      String handle = opened.getString("handle");
      if (!handle.matches("p[0-9]+")) throw new IOException("Invalid Sylph probe handle");
      return new Fork(tools, plan, handle);
    }

    private JsonObject call(String op, JsonObject.Builder args) throws IOException {
      return tools.call("sylph_probe", args.put("op", op).put("handle", handle).build());
    }

    private JsonObject.Builder selection() {
      return JsonObject.builder().put("region", "wram").put("address", plan.address());
    }

    String read() throws IOException {
      JsonObject data = call("read", selection().put("length", plan.length()));
      String hex = data.getString("hex").replace(" ", "").toUpperCase(Locale.ROOT);
      if (hex.length() != 2 * plan.length() || !hex.matches("[0-9A-F]+")) {
        throw new IOException("Invalid WRAM read");
      }
      return hex;
    }

    void patch() throws IOException {
      JsonObject status = call("write", selection().put("hex", plan.mutation()));
      if (status.getBool("tainted_live")
          || status.getInt("written") != plan.length()
          || !plan.mutation().equals(read())) {
        throw new IOException("Could not verify fork mutation");
      }
    }

    String snapshot() throws IOException {
      return call("snapshot", JsonObject.builder()).getString("snapshot");
    }

    void advance() throws IOException {
      JsonObject run = call("frames", JsonObject.builder().put("count", plan.frames()));
      if (run.getInt("frames_run") != plan.frames()) {
        throw new IOException("Probe stopped before completing the requested frames");
      }
    }

    void trace(JsonObject.Builder result) throws IOException {
      JsonObject journal =
          call("journal", JsonObject.builder().put("action", "get").put("limit", JOURNAL_LIMIT));
      JsonArray events = journal.getArray("events");
      JsonArray.Builder trace = JsonArray.builder();
      JsonArray.Builder io = JsonArray.builder();
      boolean truncated = journal.getBool("overflowed") || journal.getInt("total") > events.size();
      for (JsonValue value : events) {
        JsonObject event = value.asObject();
        String kind = event.getString("kind");
        if (kind.equals("io_read")) {
          if (io.size() < IO_LIMIT) {
            io.add(access(event).put("address", event.getString("address")).build());
          } else {
            truncated = true;
          }
        } else if (kind.equals("wram_write")) {
          int address = event.getInt("wram");
          if (address < plan.address() || address >= plan.address() + plan.length()) continue;
          if (trace.size() < TRACE_LIMIT) {
            trace.add(access(event).put("address", address).put("kind", "write").build());
          } else {
            truncated = true;
          }
        }
      }
      // The fork journal captures I/O reads, not WRAM reads. Live reader PCs come from xrefs.
      result
          .put("trace", trace.build())
          .put("ioReads", io.build())
          .put("readsSupported", false)
          .put("truncated", truncated);
    }

    private static JsonObject.Builder access(JsonObject event) {
      return JsonObject.builder()
          .put("pc", event.getString("pc"))
          .put("value", event.getInt("value"))
          .put("frame", event.getInt("frame"));
    }

    @Override
    public void close() throws IOException {
      if (!handle.equals(call("close", JsonObject.builder()).getString("closed"))) {
        throw new IOException("Sylph did not confirm probe cleanup");
      }
    }
  }
}
