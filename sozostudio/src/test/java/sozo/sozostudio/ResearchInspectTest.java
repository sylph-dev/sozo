package sozo.sozostudio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;

public final class ResearchInspectTest {
  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  private static JsonObject range(String space, int address, int length) {
    return JsonObject.builder()
        .put("space", space)
        .put("address", address)
        .put("length", length)
        .build();
  }

  private Path rom() throws IOException {
    byte[] bytes = new byte[0x8000 + 512];
    bytes[512] = 0x78;
    bytes[512 + 0x7fd5] = 0x20;
    bytes[bytes.length - 1] = 0x5a;
    return Files.write(temp.newFile().toPath(), bytes);
  }

  @Test
  public void offlineBaseSkipsCopierHeaderAndClipsAtEnd() throws IOException {
    ResearchInspect inspector =
        new ResearchInspect(
            (tool, args) -> {
              throw new IOException("offline");
            },
            rom());
    JsonObject result = inspector.handle("inspect", range("rom", 0x7fff, 12));
    assertEquals("5a", result.getString("hex"));
    assertEquals(1, result.getInt("length"));
    assertEquals(0xffff, result.getInt("cpu"));
    assertEquals("offline", result.getString("warning"));
    assertEquals("base", result.getString("source"));
    assertThrows(
        IllegalArgumentException.class, () -> inspector.handle("inspect", range("rom", 0x8000, 1)));
  }

  @Test
  public void differentLiveBytesHideUnrelatedCode() throws IOException {
    ResearchInspect inspector =
        new ResearchInspect(
            (tool, args) -> {
              assertEquals("sylph_read", tool);
              assertEquals(0x8000, args.getInt("address"));
              return JsonObject.builder().put("data", "ea").build();
            },
            rom());
    JsonObject result = inspector.handle("inspect", range("rom", 0, 1));
    assertEquals("78", result.getString("hex"));
    assertTrue(result.getString("warning").contains("differ"));
    assertTrue(result.getArray("lines").isEmpty());
  }

  @Test
  public void cpuLinksOnlyDecodedInstructionsInRange() throws IOException {
    ResearchInspect inspector =
        new ResearchInspect(
            (tool, args) -> {
              if (!tool.equals("sylph_read")) assertEquals("$00:8000", args.getString("address"));
              return switch (tool) {
                case "sylph_read" -> JsonObject.builder().put("data", "78").build();
                case "sylph_disasm" ->
                    JsonParser.parseObject(
                        """
                        {"rom_offset":"0x000000","lines_meta":[
                        {"addr":"00:8000","bytes":"78","text":"SEI","cdl_executed":true},
                        {"addr":"00:8001","bytes":"18","text":"CLC"}]}
                        """);
                case "sylph_xrefs" -> JsonObject.empty();
                case "sylph_decompile" -> {
                  assertTrue(!args.getBool("snap_to_entry"));
                  yield JsonObject.builder().put("code", "/* SEI */").build();
                }
                default -> throw new AssertionError(tool);
              };
            },
            null);
    JsonObject result = inspector.handle("inspect", range("cpu", 0x8000, 1));
    assertEquals(0, result.getInt("rom"));
    assertEquals(1, result.getArray("lines").size());
    assertTrue(result.getArray("lines").get(0).asObject().getBool("executed"));
    assertTrue(result.getString("disassembly").contains("SEI"));
    assertEquals("/* SEI */", result.getString("ir"));
  }

  @Test
  public void watchesDoNotQueryReferencesAndInspectionUsesAbsoluteBusLabel() throws IOException {
    ResearchInspect inspector =
        new ResearchInspect(
            (tool, args) -> {
              if (tool.equals("sylph_read")) {
                assertEquals("wram", args.getString("region"));
                assertEquals(0x10010, args.getInt("address"));
                return JsonObject.builder().put("data", "55").build();
              }
              assertEquals("sylph_xrefs", tool);
              assertEquals("$7F:0010", args.getString("address"));
              return JsonObject.builder().put("read_count", 4).build();
            },
            null);
    JsonObject sample = inspector.handle("watch", range("wram", 0x10010, 1));
    assertEquals("55", sample.getString("hex"));
    assertTrue(!sample.containsKey("xrefs"));
    JsonObject view = inspector.handle("inspect", range("cpu", 0x7f0010, 1));
    assertEquals(4, view.getObject("xrefs").getInt("read_count"));
  }

  @Test
  public void mapIsReadOnlyAndDoesNotDuplicateSegments() throws IOException {
    ResearchInspect inspector =
        new ResearchInspect(
            (tool, args) -> {
              assertEquals("sylph_rom_map", tool);
              assertEquals("get", args.getString("op"));
              return JsonParser.parseObject(
                  """
                  {"coverage":{"rom_size_bytes":32768},"mapper":"LoROM","regions":[],
                  "banks":[{"bank":0,"segments":[]}]}
                  """);
            },
            null);
    JsonObject view = inspector.handle("coverage", JsonObject.empty());
    assertEquals(32768, view.getInt("rom_size_bytes"));
    assertEquals(1, view.getArray("banks").get(0).asObject().size());
    assertThrows(
        JsonException.class,
        () -> inspector.handle("coverage", JsonObject.builder().put("op", "save").build()));
  }

  @Test
  public void invalidRequestsCannotReachEmulator() {
    ResearchInspect inspector =
        new ResearchInspect(
            (tool, args) -> {
              throw new AssertionError(tool);
            },
            null);
    assertThrows(
        IllegalArgumentException.class, () -> inspector.handle("watch", range("wram", 0x1ffff, 2)));
    assertThrows(
        IllegalArgumentException.class, () -> inspector.handle("watch", range("rom", 0, 1)));
    assertThrows(
        IllegalArgumentException.class, () -> inspector.handle("inspect", range("cpu", 0, 257)));
    assertThrows(
        IllegalArgumentException.class, () -> inspector.handle("inspect", range("rom", -1, 1)));
    assertThrows(
        IllegalArgumentException.class, () -> inspector.handle("write", range("wram", 0, 1)));
  }
}
