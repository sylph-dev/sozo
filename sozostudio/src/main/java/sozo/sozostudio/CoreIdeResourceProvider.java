package sozo.sozostudio;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;

/**
 * Fallback project resource discovery for Sozo Studio Core's IDE protocol ({@code
 * /api/ide/resources}, {@code /api/ide/resource}, {@code /api/ide/map-preview}) when no
 * game-specific IDE provider handles the request.
 *
 * <p>Scans only real files inside the configured project workspace. Writes via {@code POST
 * /api/ide/resource} are strictly allowlisted to overlay files under {@code mods/} (never raw ROMs
 * or lifted baseline IR) and enforce optimistic concurrency via SHA-256 {@code revision} checks.
 * Sparse {@code .map.patch.json} overlays saved via this endpoint must parse as valid JSON objects;
 * structured grid edits ({@code POST /api/ide/map}) require a game-specific plugin session.
 */
public final class CoreIdeResourceProvider {
  private static final int MAX_SCAN_DEPTH = 6;
  private static final int MAX_RESOURCES = 512;
  private static final int MAX_PREVIEW_PNG_BYTES = 8 * 1024 * 1024;

  private final SozoStudioServer.Config config;
  private final boolean readOnly;
  private final Object lock = new Object();

  public CoreIdeResourceProvider(SozoStudioServer.Config config) {
    this(config, false);
  }

  public CoreIdeResourceProvider(SozoStudioServer.Config config, boolean readOnly) {
    this.config = Objects.requireNonNull(config, "config");
    this.readOnly = readOnly;
  }

  /** Creates a read-only resource provider confined to a secondary region's project directory. */
  public static CoreIdeResourceProvider forRegion(Path projectDir) {
    return new CoreIdeResourceProvider(SozoStudioServer.Config.forProject(projectDir), true);
  }

  public record DiscoveredEntry(
      String id,
      String kind,
      String label,
      String folder,
      Path file,
      String language,
      boolean editable,
      String help) {}

  public record SaveResult(boolean ok, int status, String error, JsonObject detail) {}

  public JsonObject listResources() throws IOException {
    synchronized (lock) {
      Map<String, DiscoveredEntry> entries = scanProjectUnlocked();
      JsonArray.Builder arr = JsonArray.builder();
      for (DiscoveredEntry e : entries.values()) {
        JsonObject.Builder item =
            JsonObject.builder()
                .put("folder", e.folder())
                .put("id", e.id())
                .put("kind", e.kind())
                .put("label", e.label())
                .put("refs", JsonArray.builder().build());
        if (e.help() != null && !e.help().isEmpty()) {
          item.put("help", e.help());
        }
        arr.add(item.build());
      }
      return JsonObject.builder().put("resources", arr.build()).build();
    }
  }

  public JsonObject getResource(String id) throws IOException {
    if (id == null || id.isBlank()) {
      return null;
    }
    synchronized (lock) {
      DiscoveredEntry entry = scanProjectUnlocked().get(id);
      if (entry == null || !isConfinedRegularFile(entry.file())) {
        return null;
      }
      return encodeDetail(entry);
    }
  }

  private boolean isConfinedRegularFile(Path file) throws IOException {
    Path projDir = config.projectDir().toAbsolutePath().normalize();
    if (!Files.isDirectory(projDir)) {
      return false;
    }
    Path norm = file.toAbsolutePath().normalize();
    if (!norm.startsWith(projDir) || Files.isSymbolicLink(norm)) {
      return false;
    }
    if (!Files.isRegularFile(norm, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    Path cur = projDir;
    for (Path segment : projDir.relativize(norm)) {
      cur = cur.resolve(segment);
      if (Files.isSymbolicLink(cur)) {
        return false;
      }
    }
    Path realRoot = projDir.toRealPath();
    return norm.toRealPath().startsWith(realRoot);
  }

  public SaveResult saveResource(String id, String newText, String expectedRevision)
      throws IOException {
    if (readOnly) {
      return new SaveResult(false, 403, "Secondary region resources are read-only", null);
    }
    if (id == null || id.isBlank()) {
      return new SaveResult(false, 400, "Missing required field: id", null);
    }
    if (newText == null) {
      return new SaveResult(false, 400, "Missing required field: text", null);
    }
    synchronized (lock) {
      DiscoveredEntry entry = scanProjectUnlocked().get(id);
      if (entry == null) {
        return new SaveResult(false, 404, "Resource not found: " + id, null);
      }
      if (!entry.editable()) {
        return new SaveResult(false, 403, "Resource is read-only: " + id, null);
      }
      Path modsRoot = config.modsDir().toAbsolutePath().normalize();
      Path target = entry.file().toAbsolutePath().normalize();
      if (!target.startsWith(modsRoot)) {
        return new SaveResult(
            false, 403, "Writes are restricted to workspace overlays under mods/", null);
      }
      String currentRev = sha256Hex(Files.readAllBytes(target));
      if (expectedRevision == null || !expectedRevision.equals(currentRev)) {
        return new SaveResult(
            false,
            409,
            "Stale revision for " + id + " (expected " + currentRev + ", got " + expectedRevision + ")",
            encodeDetail(entry));
      }
      if (target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".map.patch.json")) {
        try {
          JsonValue parsed = JsonParser.parse(newText);
          if (!parsed.isObject()) {
            return new SaveResult(false, 400, "Map patch overlay must be a JSON object", null);
          }
        } catch (JsonException e) {
          return new SaveResult(false, 400, "Invalid JSON in map patch overlay: " + e.getMessage(), null);
        }
      }
      Files.writeString(target, newText, StandardCharsets.UTF_8);
      return new SaveResult(true, 200, null, encodeDetail(entry));
    }
  }

  /**
   * Returns an optional PNG preview for a discovered map/data resource, or {@code null} when no
   * preview image or indexed-PNG tile atlas is available. Strictly confines all referenced paths
   * inside the project workspace without following escaping symlinks.
   */
  public byte[] loadMapPreview(String id) throws IOException {
    if (id == null || id.isBlank()) {
      return null;
    }
    synchronized (lock) {
      DiscoveredEntry entry = scanProjectUnlocked().get(id);
      if (entry == null
          || !Files.isRegularFile(entry.file(), LinkOption.NOFOLLOW_LINKS)
          || (!"map".equals(entry.kind()) && !"data".equals(entry.kind()))) {
        return null;
      }
      Path projRoot = config.projectDir().toAbsolutePath().normalize().toRealPath();
      Path file = entry.file().toAbsolutePath().normalize();
      if (!file.toRealPath().startsWith(projRoot)) {
        return null;
      }
      Path parent = file.getParent();
      String fileName = file.getFileName().toString();
      String lower = fileName.toLowerCase(Locale.ROOT);
      if (lower.endsWith(".json") && Files.size(file) <= 2 * 1024 * 1024) {
        try {
          JsonValue parsed = JsonParser.parse(Files.readAllBytes(file));
          if (parsed.isObject()) {
            JsonObject obj = parsed.asObject();
            String previewRef = obj.getOptionalString("preview");
            if (previewRef == null || previewRef.isBlank()) {
              previewRef = obj.getOptionalString("image");
            }
            if (previewRef != null && !previewRef.isBlank()) {
              byte[] png = readConfinedPng(projRoot, parent, previewRef);
              if (png != null) {
                return png;
              }
            }
            String tilesetRef = obj.getOptionalString("tileset");
            JsonArray cellsArr = obj.getOptionalArray("cells");
            if (tilesetRef != null
                && !tilesetRef.isBlank()
                && cellsArr != null
                && obj.containsKey("width")
                && obj.containsKey("height")) {
              byte[] atlasBytes = readConfinedPng(projRoot, parent, tilesetRef);
              if (atlasBytes != null) {
                int w = obj.getInt("width");
                int h = obj.getInt("height");
                int tileSize = obj.containsKey("tileSize") ? obj.getInt("tileSize") : 16;
                int cols = obj.containsKey("tilesetColumns") ? obj.getInt("tilesetColumns") : 0;
                int firstId = obj.containsKey("tileFirstId") ? obj.getInt("tileFirstId") : 0;
                if (w > 0 && h > 0 && (long) w * h == cellsArr.size()) {
                  int[] cells = new int[cellsArr.size()];
                  for (int i = 0; i < cells.length; i++) {
                    cells[i] = cellsArr.get(i).asInt();
                  }
                  IndexedPng.Image atlas = IndexedPng.decode(atlasBytes);
                  return MapPreviewRenderer.renderFromAtlas(w, h, cells, atlas, tileSize, cols, firstId);
                }
              }
            }
          }
        } catch (JsonException | IllegalArgumentException ignored) {
          // Fall through to sibling preview lookup.
        }
      }
      String stem =
          lower.endsWith(".map.patch.json")
              ? fileName.substring(0, fileName.length() - ".map.patch.json".length())
              : (lower.endsWith(".json") ? fileName.substring(0, fileName.length() - 5) : fileName);
      return readConfinedPng(projRoot, parent, stem + ".png");
    }
  }

  private static byte[] readConfinedPng(Path projRootReal, Path baseDir, String relativeRef)
      throws IOException {
    if (baseDir == null || relativeRef == null || relativeRef.isBlank() || relativeRef.length() > 512) {
      return null;
    }
    if (!relativeRef.toLowerCase(Locale.ROOT).endsWith(".png")) {
      return null;
    }
    Path candidate;
    try {
      Path rel = Path.of(relativeRef);
      if (rel.isAbsolute()) {
        return null;
      }
      candidate = baseDir.resolve(rel).normalize();
    } catch (InvalidPathException e) {
      return null;
    }
    if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    Path real = candidate.toRealPath();
    if (!real.startsWith(projRootReal) || Files.size(real) > MAX_PREVIEW_PNG_BYTES) {
      return null;
    }
    byte[] bytes = Files.readAllBytes(real);
    if (bytes.length < 8
        || bytes[0] != (byte) 0x89
        || bytes[1] != 'P'
        || bytes[2] != 'N'
        || bytes[3] != 'G') {
      return null;
    }
    return bytes;
  }

  private JsonObject encodeDetail(DiscoveredEntry e) throws IOException {
    byte[] bytes = Files.readAllBytes(e.file());
    String text = new String(bytes, StandardCharsets.UTF_8);
    String rev = sha256Hex(bytes);
    Path rel = config.projectDir().toAbsolutePath().normalize().relativize(e.file().toAbsolutePath().normalize());
    String details =
        String.format(
            Locale.ROOT,
            "Path: %s · Size: %,d bytes · %s",
            rel.toString().replace('\\', '/'),
            bytes.length,
            e.editable() ? "Editable overlay" : "Read-only baseline");
    JsonObject.Builder b =
        JsonObject.builder()
            .put("details", details)
            .put("editable", e.editable())
            .put("id", e.id())
            .put("refs", JsonArray.builder().build())
            .put("revision", rev)
            .put("text", text);
    if (e.language() != null) {
      b.put("language", e.language());
    }
    return b.build();
  }

  private Map<String, DiscoveredEntry> scanProjectUnlocked() throws IOException {
    List<DiscoveredEntry> found = new ArrayList<>();
    Path projRoot = config.projectDir().toAbsolutePath().normalize();
    Path modsRoot = config.modsDir().toAbsolutePath().normalize();
    Path kintsugiRoot = config.kintsugiDir().toAbsolutePath().normalize();

    // 1. Palettes under ir/kintsugi/palettes/pal_*.json
    Path palDir = kintsugiRoot.resolve("palettes");
    if (Files.isDirectory(palDir)) {
      walkFiles(
          palDir,
          2,
          found,
          f -> {
            String name = f.getFileName().toString();
            if (!name.startsWith("pal_") || !name.endsWith(".json")) {
              return null;
            }
            String id = "core:palette:" + name.substring(0, name.length() - 5);
            return new DiscoveredEntry(
                id,
                "palette",
                name.substring(0, name.length() - 5),
                "Palettes",
                f,
                "json",
                false,
                "BGR555 palette in ir/kintsugi/palettes/. Edit and live-poke via the Palette Lab.");
          });
    }

    // 2. Editable workspace overlays under mods/
    if (Files.isDirectory(modsRoot)) {
      walkFiles(
          modsRoot,
          MAX_SCAN_DEPTH,
          found,
          f -> {
            String name = f.getFileName().toString();
            String lower = name.toLowerCase(Locale.ROOT);
            String rel = modsRoot.relativize(f).toString().replace('\\', '/');
            String id = "core:mod:" + rel;
            if (lower.endsWith(".lua")) {
              return new DiscoveredEntry(
                  id,
                  "lua",
                  name,
                  subFolder("Mods/Lua", rel),
                  f,
                  "lua",
                  !readOnly,
                  readOnly
                      ? "Read-only secondary-region Lua overlay under mods/."
                      : "Editable Lua overlay under mods/. Saved directly with revision check.");
            }
            if (lower.endsWith(".map.patch.json")) {
              return new DiscoveredEntry(
                  id,
                  "map",
                  name,
                  subFolder("Mods/Maps", rel),
                  f,
                  "json",
                  !readOnly,
                  readOnly
                      ? "Read-only secondary-region map patch overlay under mods/."
                      : "Editable clean-room map patch overlay under mods/.");
            }
            if (lower.endsWith(".sprite.patch.json")) {
              return new DiscoveredEntry(
                  id,
                  "sprite",
                  name,
                  subFolder("Mods/Sprites", rel),
                  f,
                  "json",
                  !readOnly,
                  readOnly
                      ? "Read-only secondary-region sprite patch overlay under mods/."
                      : "Editable clean-room sprite patch overlay under mods/.");
            }
            if (lower.endsWith(".json") || lower.endsWith(".txt") || lower.endsWith(".toml")) {
              return new DiscoveredEntry(
                  id,
                  "data",
                  name,
                  subFolder("Mods/Data", rel),
                  f,
                  lower.endsWith(".json") ? "json" : "text",
                  !readOnly,
                  readOnly
                      ? "Read-only secondary-region overlay file under mods/."
                      : "Editable overlay file under mods/.");
            }
            return null;
          });
    }

    // 3. Read-only text JSONs under ir/kintsugi/text/
    Path textDir = kintsugiRoot.resolve("text");
    if (Files.isDirectory(textDir)) {
      walkFiles(
          textDir,
          2,
          found,
          f -> {
            String name = f.getFileName().toString();
            if (!name.endsWith(".json")) {
              return null;
            }
            return new DiscoveredEntry(
                "core:text:" + name,
                "string",
                name,
                "Text",
                f,
                "json",
                false,
                "Read-only lifted text table under ir/kintsugi/text/.");
          });
    }

    // 4. Project manifest if present
    Path manifest = kintsugiRoot.resolve("manifest.json");
    if (Files.isRegularFile(manifest)) {
      found.add(
          new DiscoveredEntry(
              "core:project:manifest",
              "data",
              "manifest.json",
              "Project",
              manifest,
              "json",
              false,
              "Kintsugi IR manifest for " + projRoot.getFileName()));
    }

    found.sort(
        Comparator.comparing(DiscoveredEntry::folder)
            .thenComparing(DiscoveredEntry::label)
            .thenComparing(DiscoveredEntry::id));

    Map<String, DiscoveredEntry> out = new LinkedHashMap<>();
    for (DiscoveredEntry e : found) {
      if (out.size() >= MAX_RESOURCES) {
        break;
      }
      out.put(e.id(), e);
    }
    return out;
  }

  private interface EntryMapper {
    DiscoveredEntry map(Path file);
  }

  private static void walkFiles(
      Path root, int maxDepth, List<DiscoveredEntry> out, EntryMapper mapper) throws IOException {
    Files.walkFileTree(
        root,
        java.util.Collections.emptySet(),
        maxDepth,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            if (out.size() >= MAX_RESOURCES) {
              return FileVisitResult.TERMINATE;
            }
            if (attrs.isRegularFile() && attrs.size() <= 2 * 1024 * 1024) {
              DiscoveredEntry e = mapper.map(file);
              if (e != null) {
                out.add(e);
              }
            }
            return FileVisitResult.CONTINUE;
          }
        });
  }

  private static String subFolder(String base, String relPath) {
    int slash = relPath.lastIndexOf('/');
    if (slash <= 0) {
      return base;
    }
    String dir = relPath.substring(0, slash);
    String baseTail = base.contains("/") ? base.substring(base.lastIndexOf('/') + 1) : base;
    if (dir.equalsIgnoreCase(baseTail)) {
      return base;
    }
    if (dir.toLowerCase(Locale.ROOT).startsWith(baseTail.toLowerCase(Locale.ROOT) + "/")) {
      dir = dir.substring(baseTail.length() + 1);
    }
    return dir.isEmpty() ? base : base + "/" + dir;
  }

  private static String sha256Hex(byte[] data) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] dig = md.digest(data);
      StringBuilder sb = new StringBuilder(dig.length * 2);
      for (byte b : dig) {
        sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
