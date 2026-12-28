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
import java.util.ArrayList;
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

/**
 * Project-local persistence for isolated replay test cases and bounded run history under {@code
 * .sozo/replays/}, scoped by base ROM identity (or project path when no base ROM is configured).
 *
 * <p>Mirrors {@link ResearchStore}: validates all fields strictly, forbids symlinked storage
 * directories, locks cross-thread and cross-process, writes atomically via temp file + rename, and
 * guards mutations with SHA-256 optimistic-concurrency revisions.
 */
public final class ReplayStore {
  static final int MAX_BYTES = 8 * 1024 * 1024;
  static final int MAX_CASES = 500;
  static final int MAX_HISTORY = 200;
  static final int MAX_APPEND_BATCH = 50;

  private static final Set<String> REQUEST_KEYS =
      Set.of("revision", "case", "deleteCase", "appendHistory", "clearHistory");
  private static final Set<String> CASE_KEYS =
      Set.of("id", "title", "slot", "timeline", "expected", "allowRomMismatch");
  private static final Set<String> HISTORY_KEYS =
      Set.of("id", "caseId", "title", "slot", "timeline", "expected", "actual", "status", "text", "timestamp");
  private static final Set<String> STATUS_VALUES = Set.of("PASS", "FAIL", "ERROR");

  private final String rom;
  private final Path file;

  public ReplayStore(Path projectDir, String rom) {
    check(rom != null && !rom.isBlank(), "Missing ROM identity");
    this.rom = rom;
    this.file =
        projectDir
            .toAbsolutePath()
            .normalize()
            .resolve(".sozo/replays")
            .resolve(hash(rom.getBytes(StandardCharsets.UTF_8)) + ".json");
  }

  /** Reads one immutable snapshot. Missing storage returns empty; invalid storage is never reset. */
  public JsonObject read() throws IOException {
    checkDirectories(false);
    if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
      return snapshot("", JsonArray.builder().build(), JsonArray.builder().build());
    }
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES) {
      throw new IOException("Invalid or oversized replay store file");
    }
    try {
      JsonObject document = JsonParser.parseObject(file);
      document.rejectUnknownKeys(Set.of("version", "rom", "generation", "cases", "history"), false);
      check(
          document.getLong("version") == 1 && rom.equals(document.getString("rom")),
          "Replay store version or ROM mismatch");
      JsonArray cases = document.getArray("cases");
      JsonArray history = document.getArray("history");
      indexCases(cases);
      List<JsonObject> validatedHistory = validateHistoryList(history, MAX_HISTORY);
      return snapshot(
          text(document, "generation", 64, true),
          cases,
          JsonArray.builder().addAll(validatedHistory).build());
    } catch (JsonException | IllegalArgumentException e) {
      throw new IOException("Invalid replay database: " + e.getMessage(), e);
    }
  }

  /**
   * Applies one atomic mutation ({@code case}, {@code deleteCase}, {@code appendHistory}, or {@code
   * clearHistory}), rejecting stale writers with {@link ConcurrentModificationException}.
   */
  public JsonObject update(JsonObject request) throws IOException {
    try {
      request.rejectUnknownKeys(REQUEST_KEYS, false);
      String revision = text(request, "revision", 64, true);

      boolean hasCase = request.containsKey("case");
      boolean hasDelete = request.containsKey("deleteCase");
      boolean hasAppend = request.containsKey("appendHistory");
      boolean hasClear = request.containsKey("clearHistory");
      int opCount = (hasCase ? 1 : 0) + (hasDelete ? 1 : 0) + (hasAppend ? 1 : 0) + (hasClear ? 1 : 0);
      check(
          opCount == 1,
          "Specify exactly one of case, deleteCase, appendHistory, or clearHistory");

      JsonObject newCase = hasCase ? request.getObject("case") : null;
      String caseId = hasCase ? validateCase(newCase) : (hasDelete ? safeId(request, "deleteCase") : null);
      List<JsonObject> appended =
          hasAppend ? validateHistoryList(request.getArray("appendHistory"), MAX_APPEND_BATCH) : null;
      if (hasAppend) {
        check(!appended.isEmpty(), "appendHistory must contain at least one entry");
      }
      if (hasClear) {
        check(request.getBool("clearHistory"), "clearHistory must be true");
      }

      synchronized (ReplayStore.class) {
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
            throw new IOException("Could not lock replay database");
          }
          JsonObject current = read();
          if (!revision.equals(current.getString("revision"))) {
            throw new ConcurrentModificationException("Replay suite changed; reload before saving");
          }
          Map<String, JsonObject> cases = indexCases(current.getArray("cases"));
          List<JsonObject> history = new ArrayList<>(validateHistoryList(current.getArray("history"), MAX_HISTORY));

          if (hasCase) {
            if (!cases.containsKey(caseId)) {
              check(cases.size() < MAX_CASES, "Replay suite exceeds maximum of " + MAX_CASES + " cases");
            }
            cases.put(caseId, newCase);
          } else if (hasDelete) {
            check(cases.remove(caseId) != null, "Unknown replay case id");
          } else if (hasAppend) {
            List<JsonObject> merged = new ArrayList<>(Math.min(MAX_HISTORY, appended.size() + history.size()));
            for (JsonObject item : appended) {
              if (merged.size() < MAX_HISTORY) {
                merged.add(item);
              }
            }
            for (JsonObject item : history) {
              if (merged.size() < MAX_HISTORY) {
                merged.add(item);
              }
            }
            history = merged;
          } else {
            history.clear();
          }

          return save(
              JsonArray.builder().addAll(cases.values()).build(),
              JsonArray.builder().addAll(history).build());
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
        throw new IOException("Replay directory cannot be a symbolic link");
      }
    }
  }

  private JsonObject save(JsonArray cases, JsonArray history) throws IOException {
    String generation = UUID.randomUUID().toString();
    byte[] bytes =
        JsonCanonical.formatBytes(document(cases, history).put("generation", generation).build());
    check(bytes.length <= MAX_BYTES, "Replay database exceeds 8 MiB");
    Path temp = Files.createTempFile(file.getParent(), "replays-", ".tmp");
    try {
      Files.write(temp, bytes);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
    return snapshot(generation, cases, history);
  }

  private JsonObject.Builder document(JsonArray cases, JsonArray history) {
    return JsonObject.builder()
        .put("version", 1)
        .put("rom", rom)
        .put("cases", cases)
        .put("history", history);
  }

  private JsonObject snapshot(String generation, JsonArray cases, JsonArray history) {
    JsonObject data = document(cases, history).put("generation", generation).build();
    return document(cases, history)
        .put("revision", hash(JsonCanonical.formatCompactBytes(data)))
        .build();
  }

  private static String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static Map<String, JsonObject> indexCases(JsonArray cases) {
    check(cases.size() <= MAX_CASES, "Too many replay cases");
    Map<String, JsonObject> result = new LinkedHashMap<>();
    for (JsonValue value : cases) {
      JsonObject c = value.asObject();
      check(result.put(validateCase(c), c) == null, "Duplicate replay case id");
    }
    return result;
  }

  private static String validateCase(JsonObject item) {
    item.rejectUnknownKeys(CASE_KEYS, false);
    String id = safeId(item, "id");
    text(item, "title", 256, true);
    String slot = text(item, "slot", 64, true);
    check(StudioHttpUtil.isSafeSegment(slot), "Invalid checkpoint slot name");
    text(item, "timeline", 4096, true);
    text(item, "expected", 512, true);
    if (item.containsKey("allowRomMismatch")) {
      item.getBool("allowRomMismatch");
    }
    return id;
  }

  private static List<JsonObject> validateHistoryList(JsonArray arr, int limit) {
    check(arr.size() <= limit, "Too many replay history items (max " + limit + ")");
    List<JsonObject> out = new ArrayList<>(arr.size());
    for (JsonValue v : arr) {
      JsonObject item = v.asObject();
      validateHistoryItem(item);
      out.add(item);
    }
    return out;
  }

  private static void validateHistoryItem(JsonObject item) {
    item.rejectUnknownKeys(HISTORY_KEYS, false);
    if (item.containsKey("id")) {
      safeId(item, "id");
    }
    if (item.containsKey("caseId")) {
      safeId(item, "caseId");
    }
    text(item, "title", 256, false);
    String slot = text(item, "slot", 64, false);
    if (!slot.isEmpty()) {
      check(StudioHttpUtil.isSafeSegment(slot), "Invalid checkpoint slot name in history");
    }
    text(item, "timeline", 4096, false);
    text(item, "expected", 512, false);
    text(item, "actual", 1024, false);
    String status = text(item, "status", 16, true);
    check(STATUS_VALUES.contains(status), "Invalid replay status: " + status);
    text(item, "text", 4096, false);
    text(item, "timestamp", 64, false);
  }

  private static String safeId(JsonObject object, String key) {
    String id = text(object, key, 256, true);
    check(
        !id.equals(".")
            && !id.equals("..")
            && id.chars()
                .noneMatch(
                    c -> c == '/' || c == '\\' || Character.isISOControl(c)),
        "Invalid replay id");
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
