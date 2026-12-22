package sozo.sozostudio;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ConcurrentModificationException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;

/** Project-local user research. Plugin seeds are merged by readers, never copied on first use. */
public final class ResearchStore {
  private static final int MAX_BYTES = 16 * 1024 * 1024;
  private static final Set<String> ENTRY_FIELDS =
      Set.of(
          "id",
          "symbol",
          "type",
          "resource",
          "address",
          "length",
          "space",
          "confidence",
          "notes",
          "evidence",
          "steps",
          "regressions",
          "relationships",
          "nativeStatus");
  private final String rom;
  private final Path file;

  public ResearchStore(Path projectDir, String rom) {
    check(rom != null && !rom.isBlank(), "Missing ROM identity");
    this.rom = rom;
    file =
        projectDir
            .toAbsolutePath()
            .normalize()
            .resolve(".sozo/research")
            .resolve(hash(rom.getBytes(StandardCharsets.UTF_8)) + ".json");
  }

  /** Reads one immutable snapshot. Missing storage is empty; invalid storage is never reset. */
  public JsonObject read() throws IOException {
    checkDirectories(false);
    if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
      return snapshot("", JsonArray.builder().build());
    }
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES) {
      throw new IOException("Invalid or oversized research file");
    }
    try {
      JsonObject document = JsonParser.parseObject(file);
      document.rejectUnknownKeys(Set.of("version", "rom", "generation", "entries"), false);
      check(
          document.getLong("version") == 1 && rom.equals(document.getString("rom")),
          "Research version or ROM mismatch");
      JsonArray entries = document.getArray("entries");
      index(entries);
      return snapshot(text(document, "generation", 64, true), entries);
    } catch (JsonException | IllegalArgumentException e) {
      throw new IOException("Invalid research database: " + e.getMessage(), e);
    }
  }

  /**
   * Replaces one entry or deletes one id, rejecting stale writers across sessions and processes.
   */
  public JsonObject update(JsonObject request) throws IOException {
    try {
      request.rejectUnknownKeys(Set.of("revision", "entry", "delete"), false);
      String revision = text(request, "revision", 64, true);
      boolean deleting = request.containsKey("delete");
      check(deleting != request.containsKey("entry"), "Specify exactly one of entry or delete");
      JsonObject entry = deleting ? null : request.getObject("entry");
      String id = deleting ? id(request, "delete") : validate(entry);
      // File locks alone throw on overlapping attempts within the same JVM.
      synchronized (ResearchStore.class) {
        checkDirectories(true);
        Path lock = file.resolveSibling(file.getFileName() + ".lock");
        try (FileChannel channel =
                FileChannel.open(
                    lock,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            FileLock held = channel.lock()) {
          if (!held.isValid()) {
            throw new IOException("Could not lock research database");
          }
          JsonObject current = read();
          if (!revision.equals(current.getString("revision"))) {
            throw new ConcurrentModificationException("Research changed; reload before saving");
          }
          Map<String, JsonObject> entries = index(current.getArray("entries"));
          if (deleting) {
            check(entries.remove(id) != null, "Unknown research id");
          } else {
            entries.put(id, entry);
          }
          return save(JsonArray.builder().addAll(entries.values()).build());
        }
      }
    } catch (JsonException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
  }

  private void checkDirectories(boolean create) throws IOException {
    for (Path dir : List.of(file.getParent().getParent(), file.getParent())) {
      if (create) {
        Files.createDirectories(dir);
      }
      if (Files.isSymbolicLink(dir)) {
        throw new IOException("Research directory cannot be a symbolic link");
      }
    }
  }

  private JsonObject save(JsonArray entries) throws IOException {
    String generation = UUID.randomUUID().toString();
    byte[] bytes =
        JsonCanonical.formatBytes(document(entries).put("generation", generation).build());
    check(bytes.length <= MAX_BYTES, "Research database exceeds 16 MiB");
    Path temp = Files.createTempFile(file.getParent(), "research-", ".tmp");
    try {
      Files.write(temp, bytes);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
    return snapshot(generation, entries);
  }

  private JsonObject.Builder document(JsonArray entries) {
    return JsonObject.builder().put("version", 1).put("rom", rom).put("entries", entries);
  }

  // Include content for manual edits and generation for edit/revert cycles.
  private JsonObject snapshot(String generation, JsonArray entries) {
    JsonObject data = document(entries).put("generation", generation).build();
    return document(entries).put("revision", hash(JsonCanonical.formatCompactBytes(data))).build();
  }

  private static String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static Map<String, JsonObject> index(JsonArray entries) {
    Map<String, JsonObject> result = new LinkedHashMap<>();
    for (JsonValue value : entries) {
      JsonObject entry = value.asObject();
      check(result.put(validate(entry), entry) == null, "Duplicate research id");
    }
    return result;
  }

  private static String validate(JsonObject entry) {
    entry.rejectUnknownKeys(ENTRY_FIELDS, false);
    String id = id(entry, "id");
    text(entry, "symbol", 512, true);
    text(entry, "type", 128, true);
    text(entry, "resource", 2048, false);
    text(entry, "nativeStatus", 2048, false);
    text(entry, "notes", 65536, false);
    if (entry.containsKey("confidence")) {
      long confidence = entry.getLong("confidence");
      check(confidence >= 0 && confidence <= 100, "Confidence must be 0–100");
    }
    String space = entry.containsKey("space") ? entry.getString("space") : "rom";
    long limit =
        switch (space) {
          case "rom" -> Integer.MAX_VALUE;
          case "wram" -> 0x20000;
          case "cpu" -> 0x1000000;
          default -> throw new IllegalArgumentException("Invalid address space");
        };
    long length = entry.containsKey("length") ? entry.getLong("length") : 1;
    check(length > 0 && length <= limit, "Invalid range length");
    if (entry.containsKey("address")) {
      long address = entry.getLong("address");
      check(address >= 0 && address <= limit - length, "Address range outside " + space);
    }
    for (String key : List.of("evidence", "steps", "regressions", "relationships")) {
      if (!entry.containsKey(key)) {
        continue;
      }
      JsonArray items = entry.getArray(key);
      check(items.size() <= 256, "Too many items in " + key);
      for (JsonValue item : items) {
        if (key.equals("relationships")) {
          JsonObject link = item.asObject();
          link.rejectUnknownKeys(Set.of("kind", "target"), false);
          text(link, "kind", 128, true);
          text(link, "target", 2048, true);
        } else {
          String line = item.asString();
          check(!line.isBlank() && line.length() <= 8192, "Invalid item in " + key);
        }
      }
    }
    return id;
  }

  private static String id(JsonObject object, String key) {
    String id = text(object, key, 256, true);
    check(
        !id.equals(".")
            && !id.equals("..")
            && id.chars()
                .noneMatch(c ->
                    c == '/'
                        || c == '\\'
                        || Character.isWhitespace(c)
                        || Character.isISOControl(c)),
        "Invalid research id");
    return id;
  }

  private static String text(JsonObject object, String key, int limit, boolean required) {
    String value = required || object.containsKey(key) ? object.getString(key) : "";
    check(value.length() <= limit && !(required && value.isBlank()), "Invalid " + key);
    return value;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
