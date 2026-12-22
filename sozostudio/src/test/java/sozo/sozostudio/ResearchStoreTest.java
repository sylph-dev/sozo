package sozo.sozostudio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;

public final class ResearchStoreTest {
  private static final JsonObject ENTRY =
      JsonParser.parseObject(
          """
          {"id":"probe:1","symbol":"counter","type":"byte","resource":"map:1",
           "space":"wram","address":131071,"length":1,"confidence":100,
           "notes":"観察","nativeStatus":"verified","evidence":["measured"],
           "steps":["step"],"regressions":["check"],
           "relationships":[{"kind":"reads","target":"flag:1"}]}
          """);

  @Rule public final TemporaryFolder temp = new TemporaryFolder();
  private Path project;
  private ResearchStore store;
  private JsonObject empty;

  @Before
  public void setUp() throws Exception {
    project = temp.newFolder().toPath();
    store = new ResearchStore(project, "sample");
    empty = store.read();
  }

  private static JsonObject save(JsonObject snapshot, JsonObject entry) {
    return JsonObject.builder()
        .put("revision", snapshot.getString("revision"))
        .put("entry", entry)
        .build();
  }

  @Test
  public void readsWithoutCreatingStorageAndIsolatesProjectsAndRoms() throws Exception {
    assertFalse(Files.exists(project.resolve(".sozo")));
    JsonObject result = store.update(save(empty, ENTRY));
    assertEquals(ENTRY, result.getArray("entries").get(0));
    assertEquals(result, new ResearchStore(project, "sample").read());
    assertEquals(empty, new ResearchStore(temp.newFolder().toPath(), "sample").read());
    ResearchStore other = new ResearchStore(project, "different");
    assertEquals(0, other.read().getArray("entries").size());
    assertThrows(ConcurrentModificationException.class, () -> other.update(save(empty, ENTRY)));
    other.update(save(other.read(), ENTRY));
    assertEquals(result, store.read());
  }

  @Test
  public void replaceDeleteAndRevertInvalidateOldRevisions() throws Exception {
    JsonObject first = store.update(save(empty, ENTRY));
    JsonObject minimal =
        JsonParser.parseObject(
            """
            {"id":"probe:1","type":"flag","symbol":"enabled"}
            """);
    JsonObject second = store.update(save(first, minimal));
    assertEquals(1, second.getArray("entries").size());
    assertEquals(minimal, second.getArray("entries").get(0));
    assertThrows(ConcurrentModificationException.class, () -> store.update(save(first, ENTRY)));
    JsonObject deletion =
        JsonObject.builder()
            .put("revision", second.getString("revision"))
            .put("delete", "probe:1")
            .build();
    JsonObject deleted = store.update(deletion);
    assertNotEquals(empty.getString("revision"), deleted.getString("revision"));
    assertEquals(0, store.read().getArray("entries").size());
    assertThrows(ConcurrentModificationException.class, () -> store.update(deletion));
  }

  @Test
  public void competingSessionsCommitOnlyOnce() throws Exception {
    var executor = Executors.newFixedThreadPool(2);
    Callable<Integer> write =
        () -> {
          try {
            new ResearchStore(project, "sample").update(save(empty, ENTRY));
            return 1;
          } catch (ConcurrentModificationException expected) {
            return 0;
          }
        };
    try {
      var results = executor.invokeAll(List.of(write, write));
      assertEquals(1, results.get(0).get() + results.get(1).get());
      assertEquals(ENTRY, store.read().getArray("entries").get(0));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void invalidRequestsDoNotChangeContentOrRevision() throws Exception {
    JsonObject saved = store.update(save(empty, ENTRY));
    for (String patch :
        List.of(
            "{\"id\":\"../bad\"}",
            "{\"symbol\":\" \"}",
            "{\"type\":null}",
            "{\"space\":\"unknown\"}",
            "{\"address\":-1}",
            "{\"space\":\"cpu\",\"address\":16777216}",
            "{\"length\":2}",
            "{\"length\":0}",
            "{\"confidence\":101}",
            "{\"confidence\":-1}",
            "{\"evidence\":[2]}",
            "{\"relationships\":[{\"kind\":\"uses\"}]}",
            "{\"unknown\":true}")) {
      JsonObject.Builder invalid = JsonObject.builder().putAll(ENTRY);
      JsonParser.parseObject(patch).asMap().forEach(invalid::putOrReplace);
      assertThrows(
          patch, IllegalArgumentException.class, () -> store.update(save(saved, invalid.build())));
    }
    JsonObject ambiguous =
        JsonObject.builder().putAll(save(saved, ENTRY)).put("delete", "probe:1").build();
    assertThrows(IllegalArgumentException.class, () -> store.update(ambiguous));
    assertThrows(IllegalArgumentException.class, () -> store.update(JsonObject.empty()));
    assertEquals(saved, store.read());
  }

  @Test
  public void externalEditConflictsAndCorruptDataIsNotOverwritten() throws Exception {
    JsonObject saved = store.update(save(empty, ENTRY));
    Path file;
    try (var files = Files.newDirectoryStream(project.resolve(".sozo/research"), "*.json")) {
      file = files.iterator().next();
    }
    Files.writeString(file, Files.readString(file).replace("counter", "external"));
    assertThrows(ConcurrentModificationException.class, () -> store.update(save(saved, ENTRY)));
    Files.writeString(file, "{");
    assertThrows(IOException.class, store::read);
    assertThrows(IOException.class, () -> store.update(save(saved, ENTRY)));
    assertEquals("{", Files.readString(file));
  }
}
