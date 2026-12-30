package sozo.sozostudio;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonInt;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;

/**
 * Thread-safe, strictly clean-room store for {@code ir/kintsugi/localization.json}.
 *
 * <p>Stores only BYOR metadata (region labels, roles, optional expected SHA-256 hashes, sizes,
 * mappers, and notes) plus declarative cross-region asset/code import entries. Local filesystem
 * paths and raw ROM bytes are strictly disallowed. The manifest file is optional and created only
 * on write; projects without one behave identically to single-ROM workspaces.
 */
public final class LocalizationStore {
  public static final String SCHEMA = "sozo-localization/1";
  public static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
  public static final int MAX_SPAN_BYTES = 16 * 1024 * 1024;
  public static final long MAX_DECLARED_ROM_BYTES = 64L * 1024 * 1024;
  public static final int MAX_REGIONS = 64;
  public static final int MAX_IMPORTS = 4096;

  public static final Set<String> ALLOWED_KINDS =
      Set.of("asset", "code", "palette", "text", "map", "sprite", "audio", "raw");
  public static final Set<String> ALLOWED_MODES = Set.of("reference", "overlay", "patch");

  private static final Set<String> ROOT_KEYS =
      Set.of("schema", "primary_region", "regions", "imports");
  private static final Set<String> REGION_KEYS =
      Set.of("id", "label", "role", "expected_sha256", "size_bytes", "mapper", "notes");
  private static final Set<String> IMPORT_KEYS =
      Set.of(
          "id",
          "target_resource",
          "source_region",
          "kind",
          "source_resource",
          "source_span",
          "mode",
          "notes");
  private static final Set<String> SPAN_KEYS = Set.of("offset", "length");

  private static final Path VALIDATION_ROOT = Path.of("/").toAbsolutePath().normalize();

  private final Path kintsugiDir;
  private final Path file;
  private final String defaultPrimaryRegion;
  private final Object lock = new Object();

  public LocalizationStore(Path kintsugiDir, String defaultPrimaryRegion) {
    this.kintsugiDir = Objects.requireNonNull(kintsugiDir, "kintsugiDir").toAbsolutePath().normalize();
    this.file = this.kintsugiDir.resolve(ProjectPaths.LOCALIZATION);
    this.defaultPrimaryRegion =
        (defaultPrimaryRegion == null || defaultPrimaryRegion.isBlank())
            ? RegionBinding.DEFAULT_PRIMARY
            : RegionBinding.validateId(defaultPrimaryRegion.trim());
  }

  /** Returns the canonical path of {@code localization.json}. */
  public Path file() {
    return file;
  }

  /** Returns {@code true} if {@code localization.json} exists as a regular non-symlink file. */
  public boolean exists() {
    return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
  }

  /** Trackable metadata for one declared region (zero paths, zero ROM bytes). */
  public record RegionMeta(
      String id,
      String label,
      String role,
      String expectedSha256,
      Long sizeBytes,
      String mapper,
      String notes) {
    public RegionMeta {
      id = RegionBinding.validateId(id);
      label = cleanRequiredOrDefault(label, id.toUpperCase(Locale.ROOT), 128, "label");
      role = cleanRequiredOrDefault(role, "reference", 64, "role");
      if (expectedSha256 != null) {
        String trimmed = expectedSha256.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
          expectedSha256 = null;
        } else {
          if (!Hashes.isSha256Hex(trimmed)) {
            throw new IllegalArgumentException(
                "expected_sha256 must be a 64-character lowercase hex SHA-256 digest");
          }
          expectedSha256 = trimmed;
        }
      }
      if (sizeBytes != null && (sizeBytes < 1 || sizeBytes > MAX_DECLARED_ROM_BYTES)) {
        throw new IllegalArgumentException(
            "size_bytes must be between 1 and " + MAX_DECLARED_ROM_BYTES);
      }
      mapper = cleanOptional(mapper, 64, "mapper", false);
      notes = cleanOptional(notes, 4096, "notes", true);
    }

    public JsonObject toJson() {
      JsonObject.Builder b =
          JsonObject.builder().put("id", id).put("label", label).put("role", role);
      if (expectedSha256 != null) {
        b.put("expected_sha256", expectedSha256);
      }
      if (sizeBytes != null) {
        b.put("size_bytes", sizeBytes);
      }
      if (mapper != null) {
        b.put("mapper", mapper);
      }
      if (notes != null) {
        b.put("notes", notes);
      }
      return b.build();
    }
  }

  /** Headerless ROM byte span specified by offset and positive length. */
  public record SourceSpan(long offset, int length) {
    public SourceSpan {
      if (offset < 0 || offset > MAX_DECLARED_ROM_BYTES) {
        throw new IllegalArgumentException(
            "source_span offset must be between 0 and " + MAX_DECLARED_ROM_BYTES);
      }
      if (length < 1 || length > MAX_SPAN_BYTES) {
        throw new IllegalArgumentException(
            "source_span length must be between 1 and " + MAX_SPAN_BYTES);
      }
      if (offset > Long.MAX_VALUE - length) {
        throw new IllegalArgumentException("source_span offset + length overflow");
      }
    }

    /** Inclusive end offset ({@code offset + length - 1}). */
    public long endInclusive() {
      return offset + length - 1L;
    }

    /** Formats canonically as an inclusive hex range ({@code 0xSTART..0xEND}). */
    public String formatInclusive() {
      return String.format(Locale.ROOT, "0x%06X..0x%06X", offset, endInclusive());
    }

    /**
     * Parses a {@code source_span} from either a JSON string ({@code "0xSTART..0xEND"} inclusive or
     * {@code "0xSTART+0xLEN"}) or a JSON object ({@code {"offset": ..., "length": ...}}).
     */
    public static SourceSpan parse(JsonValue value) {
      if (value == null || value instanceof JsonNull) {
        return null;
      }
      if (value instanceof JsonString s) {
        return parseString(s.value());
      }
      if (value instanceof JsonObject o) {
        o.rejectUnknownKeys(SPAN_KEYS, false);
        long off = parseUnsignedJsonLong(o.require("offset"), "source_span.offset");
        long len = parseUnsignedJsonLong(o.require("length"), "source_span.length");
        if (len < 1 || len > MAX_SPAN_BYTES) {
          throw new IllegalArgumentException(
              "source_span.length must be between 1 and " + MAX_SPAN_BYTES);
        }
        return new SourceSpan(off, (int) len);
      }
      throw new IllegalArgumentException(
          "source_span must be a string (0xSTART..0xEND or 0xSTART+0xLEN) or {offset, length} object");
    }

    /** Parses {@code "0xSTART..0xEND"} (inclusive) or {@code "0xSTART+0xLEN"}. */
    public static SourceSpan parseString(String raw) {
      if (raw == null || raw.isBlank()) {
        throw new IllegalArgumentException("source_span must not be blank");
      }
      String s = raw.trim();
      int dots = s.indexOf("..");
      int plus = s.indexOf('+');
      if (dots >= 0 && plus < 0 && s.indexOf("..", dots + 2) < 0) {
        String startStr = s.substring(0, dots).trim();
        String endStr = s.substring(dots + 2).trim();
        long start = parseUnsignedLong(startStr, "source_span start");
        long end = parseUnsignedLong(endStr, "source_span end");
        if (end < start) {
          throw new IllegalArgumentException("source_span end must be >= start");
        }
        long len = (end - start) + 1L;
        if (len <= 0 || len > MAX_SPAN_BYTES) {
          throw new IllegalArgumentException(
              "source_span length must be between 1 and " + MAX_SPAN_BYTES);
        }
        return new SourceSpan(start, (int) len);
      }
      if (plus >= 0 && dots < 0 && s.indexOf('+', plus + 1) < 0) {
        String startStr = s.substring(0, plus).trim();
        String lenStr = s.substring(plus + 1).trim();
        long start = parseUnsignedLong(startStr, "source_span start");
        long len = parseUnsignedLong(lenStr, "source_span length");
        if (len < 1 || len > MAX_SPAN_BYTES) {
          throw new IllegalArgumentException(
              "source_span length must be between 1 and " + MAX_SPAN_BYTES);
        }
        return new SourceSpan(start, (int) len);
      }
      throw new IllegalArgumentException(
          "Invalid source_span; expected 0xSTART..0xEND (inclusive) or 0xSTART+0xLEN");
    }
  }

  /** Declarative cross-region import referencing a donor ROM span or donor project resource. */
  public record ImportEntry(
      String id,
      String targetResource,
      String sourceRegion,
      String kind,
      String sourceResource,
      SourceSpan sourceSpan,
      String mode,
      String notes) {
    public ImportEntry {
      if (!StudioHttpUtil.isSafeSegment(id) || id.length() > 128 || "resolve".equals(id)) {
        throw new IllegalArgumentException(
            "Import id must match [A-Za-z0-9._-]+ (1–128 chars, excluding '.', '..', and 'resolve')");
      }
      targetResource = validateTargetResource(targetResource);
      sourceRegion = RegionBinding.validateId(sourceRegion);
      if (kind == null || kind.isBlank()) {
        throw new IllegalArgumentException("Import kind is required");
      }
      kind = kind.trim().toLowerCase(Locale.ROOT);
      if (!ALLOWED_KINDS.contains(kind)) {
        throw new IllegalArgumentException(
            "Invalid import kind '" + kind + "' (expected one of " + ALLOWED_KINDS + ")");
      }
      if (mode == null || mode.isBlank()) {
        mode = "reference";
      } else {
        mode = mode.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_MODES.contains(mode)) {
          throw new IllegalArgumentException(
              "Invalid import mode '" + mode + "' (expected one of " + ALLOWED_MODES + ")");
        }
      }
      if (sourceResource != null && sourceResource.isBlank()) {
        sourceResource = null;
      }
      if (sourceResource != null) {
        sourceResource = sourceResource.trim();
        validateSourceResourcePath(sourceResource);
      }
      boolean hasRes = sourceResource != null;
      boolean hasSpan = sourceSpan != null;
      if (hasRes == hasSpan) {
        throw new IllegalArgumentException(
            "Import must specify exactly one of source_resource or source_span");
      }
      notes = cleanOptional(notes, 4096, "notes", true);
    }

    public JsonObject toJson() {
      JsonObject.Builder b =
          JsonObject.builder()
              .put("id", id)
              .put("kind", kind)
              .put("mode", mode)
              .put("source_region", sourceRegion)
              .put("target_resource", targetResource);
      if (sourceResource != null) {
        b.put("source_resource", sourceResource);
      }
      if (sourceSpan != null) {
        b.put("source_span", sourceSpan.formatInclusive());
      }
      if (notes != null) {
        b.put("notes", notes);
      }
      return b.build();
    }
  }

  /** Parsed {@code localization.json} snapshot. */
  public record Document(
      String schema,
      String primaryRegion,
      List<RegionMeta> regions,
      List<ImportEntry> imports) {
    public Document {
      if (!SCHEMA.equals(schema)) {
        throw new IllegalArgumentException("Unsupported localization schema: " + schema);
      }
      primaryRegion = RegionBinding.validateId(primaryRegion);
      regions = Collections.unmodifiableList(new ArrayList<>(Objects.requireNonNull(regions)));
      imports = Collections.unmodifiableList(new ArrayList<>(Objects.requireNonNull(imports)));
    }

    public Optional<RegionMeta> region(String id) {
      if (id == null) {
        return Optional.empty();
      }
      for (RegionMeta r : regions) {
        if (id.equals(r.id())) {
          return Optional.of(r);
        }
      }
      return Optional.empty();
    }

    public Optional<ImportEntry> importEntry(String id) {
      if (id == null) {
        return Optional.empty();
      }
      for (ImportEntry e : imports) {
        if (id.equals(e.id())) {
          return Optional.of(e);
        }
      }
      return Optional.empty();
    }

    public JsonObject toJson() {
      JsonArray.Builder regArr = JsonArray.builder();
      for (RegionMeta r : regions) {
        regArr.add(r.toJson());
      }
      JsonArray.Builder impArr = JsonArray.builder();
      for (ImportEntry e : imports) {
        impArr.add(e.toJson());
      }
      return JsonObject.builder()
          .put("imports", impArr.build())
          .put("primary_region", primaryRegion)
          .put("regions", regArr.build())
          .put("schema", schema)
          .build();
    }
  }

  /** Reads {@code localization.json}, or returns an empty document when absent (never writes). */
  public Document read() throws IOException {
    synchronized (lock) {
      return readUnlocked();
    }
  }

  /** Creates or updates a declared region entry and atomically persists {@code localization.json}. */
  public Document putRegion(RegionMeta meta) throws IOException {
    Objects.requireNonNull(meta, "meta");
    synchronized (lock) {
      Document cur = readUnlocked();
      Map<String, RegionMeta> map = new LinkedHashMap<>();
      for (RegionMeta r : cur.regions()) {
        map.put(r.id(), r);
      }
      if (!map.containsKey(meta.id()) && map.size() >= MAX_REGIONS) {
        throw new IllegalArgumentException("Maximum number of declared regions reached: " + MAX_REGIONS);
      }
      map.put(meta.id(), meta);
      List<RegionMeta> sorted = new ArrayList<>(map.values());
      String primary = cur.primaryRegion();
      sorted.sort(
          Comparator.comparing((RegionMeta r) -> !r.id().equals(primary))
              .thenComparing(RegionMeta::id));
      Document next = new Document(SCHEMA, primary, sorted, cur.imports());
      writeUnlocked(next);
      return next;
    }
  }

  /**
   * Deletes a declared region entry. Refuses deleting the primary region.
   *
   * @return {@code true} if the entry existed and was removed; {@code false} otherwise
   */
  public boolean deleteRegion(String regionId, String activePrimaryRegion) throws IOException {
    String id = RegionBinding.validateId(regionId);
    synchronized (lock) {
      Document cur = readUnlocked();
      if (id.equals(cur.primaryRegion())
          || (activePrimaryRegion != null && id.equals(activePrimaryRegion))) {
        throw new IllegalArgumentException("Cannot delete primary region: " + id);
      }
      List<RegionMeta> nextRegions = new ArrayList<>(cur.regions().size());
      boolean removed = false;
      for (RegionMeta r : cur.regions()) {
        if (id.equals(r.id())) {
          removed = true;
        } else {
          nextRegions.add(r);
        }
      }
      if (!removed) {
        return false;
      }
      Document next = new Document(SCHEMA, cur.primaryRegion(), nextRegions, cur.imports());
      writeUnlocked(next);
      return true;
    }
  }

  /** Creates or replaces a cross-region import entry and atomically persists {@code localization.json}. */
  public Document putImport(ImportEntry entry) throws IOException {
    Objects.requireNonNull(entry, "entry");
    synchronized (lock) {
      Document cur = readUnlocked();
      Map<String, ImportEntry> map = new LinkedHashMap<>();
      for (ImportEntry e : cur.imports()) {
        map.put(e.id(), e);
      }
      if (!map.containsKey(entry.id()) && map.size() >= MAX_IMPORTS) {
        throw new IllegalArgumentException("Maximum number of imports reached: " + MAX_IMPORTS);
      }
      map.put(entry.id(), entry);
      List<ImportEntry> sorted = new ArrayList<>(map.values());
      sorted.sort(Comparator.comparing(ImportEntry::id));
      Document next = new Document(SCHEMA, cur.primaryRegion(), cur.regions(), sorted);
      writeUnlocked(next);
      return next;
    }
  }

  /** Deletes an import entry by ID. Returns {@code true} if present and removed. */
  public boolean deleteImport(String importId) throws IOException {
    if (!StudioHttpUtil.isSafeSegment(importId)) {
      throw new IllegalArgumentException("Invalid import id");
    }
    synchronized (lock) {
      Document cur = readUnlocked();
      List<ImportEntry> nextImports = new ArrayList<>(cur.imports().size());
      boolean removed = false;
      for (ImportEntry e : cur.imports()) {
        if (importId.equals(e.id())) {
          removed = true;
        } else {
          nextImports.add(e);
        }
      }
      if (!removed) {
        return false;
      }
      Document next = new Document(SCHEMA, cur.primaryRegion(), cur.regions(), nextImports);
      writeUnlocked(next);
      return true;
    }
  }

  /** Parses and validates a {@link RegionMeta} from JSON. */
  public static RegionMeta parseRegionMeta(JsonObject obj) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(REGION_KEYS, false);
    String id = obj.getString("id");
    String label = obj.getOptionalString("label");
    String role = obj.getOptionalString("role");
    String sha = obj.getOptionalString("expected_sha256");
    Long size = null;
    if (obj.containsKey("size_bytes") && !(obj.get("size_bytes") instanceof JsonNull)) {
      size = obj.getLong("size_bytes");
    }
    String mapper = obj.getOptionalString("mapper");
    String notes = obj.getOptionalString("notes");
    return new RegionMeta(id, label, role, sha, size, mapper, notes);
  }

  /** Parses and validates an {@link ImportEntry} from JSON. */
  public static ImportEntry parseImportEntry(JsonObject obj) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(IMPORT_KEYS, false);
    String id = obj.getString("id");
    String target = obj.getString("target_resource");
    String sourceRegion = obj.getString("source_region");
    String kind = obj.getString("kind");
    String sourceResource = obj.getOptionalString("source_resource");
    SourceSpan span = obj.containsKey("source_span") ? SourceSpan.parse(obj.get("source_span")) : null;
    String mode = obj.getOptionalString("mode");
    String notes = obj.getOptionalString("notes");
    return new ImportEntry(id, target, sourceRegion, kind, sourceResource, span, mode, notes);
  }

  /** Parses an unsigned integer expressed in decimal or hex ({@code 0x...} / {@code $...}). */
  public static long parseUnsignedLong(String raw, String field) {
    if (raw == null || raw.isBlank()) {
      throw new IllegalArgumentException("Missing " + field);
    }
    String s = raw.trim();
    try {
      long value;
      if (s.startsWith("0x") || s.startsWith("0X")) {
        String digits = s.substring(2);
        if (digits.isEmpty() || !isHexDigits(digits)) {
          throw new IllegalArgumentException("Invalid hex value for " + field);
        }
        value = Long.parseLong(digits, 16);
      } else if (s.startsWith("$")) {
        String digits = s.substring(1);
        if (digits.isEmpty() || !isHexDigits(digits)) {
          throw new IllegalArgumentException("Invalid hex value for " + field);
        }
        value = Long.parseLong(digits, 16);
      } else {
        if (!isDecDigits(s)) {
          throw new IllegalArgumentException("Invalid integer value for " + field);
        }
        value = Long.parseLong(s, 10);
      }
      if (value < 0) {
        throw new IllegalArgumentException(field + " must be non-negative");
      }
      return value;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Integer overflow for " + field, e);
    }
  }

  private static long parseUnsignedJsonLong(JsonValue value, String field) {
    if (value instanceof JsonInt i) {
      if (i.value() < 0) {
        throw new IllegalArgumentException(field + " must be non-negative");
      }
      return i.value();
    }
    if (value instanceof JsonString s) {
      return parseUnsignedLong(s.value(), field);
    }
    throw new IllegalArgumentException(field + " must be an integer or hex string");
  }

  private Document readUnlocked() throws IOException {
    if (Files.isSymbolicLink(kintsugiDir)) {
      throw new IOException("Kintsugi directory must not be a symbolic link");
    }
    if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
      return new Document(SCHEMA, defaultPrimaryRegion, List.of(), List.of());
    }
    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("localization.json must be a regular file");
    }
    long size = Files.size(file);
    if (size > MAX_FILE_BYTES) {
      throw new IOException("localization.json exceeds maximum size of " + MAX_FILE_BYTES + " bytes");
    }
    try {
      JsonObject root = JsonParser.parseObject(file);
      root.rejectUnknownKeys(ROOT_KEYS, false);
      String schema = root.getString("schema");
      if (!SCHEMA.equals(schema)) {
        throw new IOException("Unsupported localization.json schema: " + schema);
      }
      String primary =
          root.containsKey("primary_region") && !(root.get("primary_region") instanceof JsonNull)
              ? RegionBinding.validateId(root.getString("primary_region"))
              : defaultPrimaryRegion;
      Map<String, RegionMeta> seenRegions = new LinkedHashMap<>();
      JsonArray regArr = root.getOptionalArray("regions");
      if (regArr != null) {
        if (regArr.size() > MAX_REGIONS) {
          throw new IOException("localization.json exceeds maximum region count");
        }
        for (int i = 0; i < regArr.size(); i++) {
          RegionMeta meta = parseRegionMeta(regArr.get(i).asObject());
          if (seenRegions.putIfAbsent(meta.id(), meta) != null) {
            throw new IOException("Duplicate region ID in localization.json: " + meta.id());
          }
        }
      }
      Map<String, ImportEntry> seenImports = new LinkedHashMap<>();
      JsonArray impArr = root.getOptionalArray("imports");
      if (impArr != null) {
        if (impArr.size() > MAX_IMPORTS) {
          throw new IOException("localization.json exceeds maximum import count");
        }
        for (int i = 0; i < impArr.size(); i++) {
          ImportEntry entry = parseImportEntry(impArr.get(i).asObject());
          if (seenImports.putIfAbsent(entry.id(), entry) != null) {
            throw new IOException("Duplicate import ID in localization.json: " + entry.id());
          }
        }
      }
      return new Document(
          schema,
          primary,
          new ArrayList<>(seenRegions.values()),
          new ArrayList<>(seenImports.values()));
    } catch (JsonException | IllegalArgumentException e) {
      throw new IOException("Invalid localization.json: " + e.getMessage(), e);
    }
  }

  private void writeUnlocked(Document doc) throws IOException {
    if (Files.isSymbolicLink(kintsugiDir)) {
      throw new IOException("Kintsugi directory must not be a symbolic link");
    }
    Files.createDirectories(kintsugiDir);
    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(file)) {
      throw new IOException("localization.json must not be a symbolic link");
    }
    byte[] payload = JsonCanonical.formatBytes(doc.toJson());
    if (payload.length > MAX_FILE_BYTES) {
      throw new IOException("localization.json exceeds maximum size of " + MAX_FILE_BYTES + " bytes");
    }
    Path tmp = Files.createTempFile(kintsugiDir, ".localization-", ".tmp");
    try {
      Files.write(tmp, payload);
      try {
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static String validateTargetResource(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new IllegalArgumentException("target_resource is required");
    }
    String s = raw.trim();
    if (s.length() > 512) {
      throw new IllegalArgumentException("target_resource exceeds 512 characters");
    }
    if (s.startsWith("/") || s.indexOf('\\') >= 0 || containsDisallowedControl(s, false)) {
      throw new IllegalArgumentException("Unsafe target_resource identifier");
    }
    for (String seg : s.split("/", -1)) {
      if ("..".equals(seg)) {
        throw new IllegalArgumentException("target_resource must not contain '..'");
      }
    }
    return s;
  }

  private static void validateSourceResourcePath(String relPath) {
    if (relPath.length() > 512 || containsDisallowedControl(relPath, false)) {
      throw new IllegalArgumentException("Unsafe source_resource path");
    }
    ProjectPaths.resolveSafe(VALIDATION_ROOT, relPath);
  }

  private static String cleanRequiredOrDefault(String raw, String fallback, int maxLen, String field) {
    String cleaned = cleanOptional(raw, maxLen, field, false);
    return cleaned != null ? cleaned : fallback;
  }

  private static String cleanOptional(String raw, int maxLen, String field, boolean allowNewlines) {
    if (raw == null) {
      return null;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    if (trimmed.length() > maxLen) {
      throw new IllegalArgumentException(field + " exceeds maximum length of " + maxLen);
    }
    if (containsDisallowedControl(trimmed, allowNewlines)) {
      throw new IllegalArgumentException(field + " contains disallowed control characters");
    }
    return trimmed;
  }

  private static boolean containsDisallowedControl(String s, boolean allowNewlines) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == 0x7F || (c >= 0x80 && c <= 0x9F)) {
        return true;
      }
      if (c < 0x20) {
        if (!(allowNewlines && (c == '\n' || c == '\r' || c == '\t'))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isHexDigits(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
        return false;
      }
    }
    return true;
  }

  private static boolean isDecDigits(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }
}
