package sozo.sozostudio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;
import sozo.plugin.api.RomHeaderUtils;
import sozo.sozostudio.LocalizationStore.Document;
import sozo.sozostudio.LocalizationStore.ImportEntry;
import sozo.sozostudio.LocalizationStore.RegionMeta;
import sozo.sozostudio.LocalizationStore.SourceSpan;

/**
 * Reusable, pure Java 17 resolver for multi-region BYOR ROM verification and cross-region
 * asset/code imports.
 *
 * <p>ROM reads are strictly read-only and strip optional 512-byte SMC copier headers for standard
 * SNES ROM sizes via {@link RomHeaderUtils}. Donor project resource reads enforce {@link
 * ProjectPaths#resolveSafe(Path, String)}, symlink-escape checks, and real-path confinement. All
 * returned diagnostics omit raw host filesystem paths.
 */
public final class CrossRegionResolver {
  public static final int MAX_ROM_BYTES = RomImage.MAX_ROM_BYTES;
  public static final int MAX_RESOURCE_BYTES = 16 * 1024 * 1024;
  public static final int MAX_API_READ_BYTES = 65536;
  public static final int DEFAULT_DIFF_LIMIT = 512;
  public static final int MAX_DIFF_LIMIT = 4096;

  private final String primaryRegion;
  private final String sharedSylphUrl;
  private final SozoStudioServer.Config config;
  private final Map<String, RegionBinding> explicitBindings;
  private final LocalizationStore store;
  private final Map<String, CachedRom> romCache = new ConcurrentHashMap<>();

  public CrossRegionResolver(SozoStudioServer.Config config, LocalizationStore store) {
    this.config = Objects.requireNonNull(config, "config");
    this.store = Objects.requireNonNull(store, "store");
    this.primaryRegion = config.primaryRegion();
    this.sharedSylphUrl = config.sylphUrl();
    this.explicitBindings = config.regions();
  }

  /**
   * Standalone constructor for plugins and packers that already hold a normalized map of region
   * bindings without constructing a full {@link SozoStudioServer.Config}.
   */
  public CrossRegionResolver(
      String primaryRegion, Map<String, RegionBinding> bindings, LocalizationStore store) {
    this.config = null;
    this.store = Objects.requireNonNull(store, "store");
    this.primaryRegion =
        (primaryRegion == null || primaryRegion.isBlank())
            ? RegionBinding.DEFAULT_PRIMARY
            : RegionBinding.validateId(primaryRegion.trim());
    this.sharedSylphUrl = null;
    Map<String, RegionBinding> copy = new LinkedHashMap<>();
    if (bindings != null) {
      for (Map.Entry<String, RegionBinding> e : bindings.entrySet()) {
        String id = RegionBinding.validateId(e.getKey());
        RegionBinding val = Objects.requireNonNull(e.getValue(), "binding");
        if (!id.equals(val.id())) {
          throw new IllegalArgumentException("Binding key mismatch for region: " + id);
        }
        copy.put(id, val);
      }
    }
    this.explicitBindings = Collections.unmodifiableMap(copy);
  }

  /** Merged status of a declared and/or locally bound region (never contains host paths). */
  public record RegionStatus(
      String id,
      boolean primary,
      String label,
      String role,
      boolean declared,
      boolean romLoaded,
      String romName,
      String romSha256,
      String expectedSha256,
      Boolean sha256Match,
      Long sizeBytes,
      String mapper,
      String notes,
      boolean sylphConfigured,
      String sylphMode,
      String sylphRegion,
      boolean projectLoaded,
      String error) {}

  /** Outcome of resolving a single cross-region import entry. */
  public record ResolvedImport(
      String id,
      boolean ok,
      String status,
      long bytes,
      String sha256,
      byte[] data,
      String error) {
    /** Returns a defensive copy of resolved bytes, or {@code null} when resolution failed. */
    public byte[] copyData() {
      return data == null ? null : data.clone();
    }
  }

  /** Single differing byte entry returned by {@link #diffRomSlices}. */
  public record ByteDiff(int index, long offset, long otherOffset, int a, int b) {}

  /** Result of comparing equal-length ROM slices from two regions. */
  public record DiffResult(
      String region,
      String other,
      long offset,
      long otherOffset,
      int length,
      int diffCount,
      boolean truncated,
      List<ByteDiff> diffs) {}

  private record CachedRom(
      Path path,
      long rawSize,
      long lastModifiedMillis,
      byte[] headerless,
      String sha256,
      String mapper,
      String romName) {}

  /** Lists all known regions (primary first, followed by remaining bound/declared IDs sorted). */
  public List<RegionStatus> listRegions() throws IOException {
    return listRegions(false);
  }

  List<RegionStatus> listRegions(boolean ignoreStoreErrors) throws IOException {
    Document doc = readDocument(ignoreStoreErrors);
    TreeSet<String> others = new TreeSet<>();
    if (config != null) {
      for (String id : config.regionIds()) {
        if (!id.equals(primaryRegion)) {
          others.add(id);
        }
      }
    } else {
      for (String id : explicitBindings.keySet()) {
        if (!id.equals(primaryRegion)) {
          others.add(id);
        }
      }
    }
    for (RegionMeta meta : doc.regions()) {
      if (!meta.id().equals(primaryRegion)) {
        others.add(meta.id());
      }
    }
    List<RegionStatus> out = new ArrayList<>(1 + others.size());
    out.add(buildStatus(primaryRegion, doc));
    for (String id : others) {
      out.add(buildStatus(id, doc));
    }
    return Collections.unmodifiableList(out);
  }

  /** Returns the status for {@code regionId} if bound or declared, else empty. */
  public Optional<RegionStatus> regionStatus(String regionId) throws IOException {
    String id = RegionBinding.validateId(regionId);
    Document doc = readDocument(false);
    if (!id.equals(primaryRegion) && effectiveBinding(id) == null && doc.region(id).isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(buildStatus(id, doc));
  }

  /** Returns {@code true} if {@code regionId} is the primary region, bound, or declared. */
  public boolean hasRegion(String regionId) throws IOException {
    if (!RegionBinding.isValidId(regionId)) {
      return false;
    }
    if (regionId.equals(primaryRegion) || effectiveBinding(regionId) != null) {
      return true;
    }
    return readDocument(false).region(regionId).isPresent();
  }

  /** Returns a defensive copy of the headerless ROM bytes for {@code regionId}. */
  public byte[] readRomBytes(String regionId) throws IOException {
    CachedRom rom = loadRomRequired(regionId);
    return rom.headerless().clone();
  }

  /** Reads a bounded read-only slice from {@code regionId}'s headerless ROM. */
  public byte[] readRomSlice(String regionId, long offset, int length) throws IOException {
    if (offset < 0) {
      throw new IllegalArgumentException("Offset must be non-negative");
    }
    if (length < 1 || length > MAX_ROM_BYTES) {
      throw new IllegalArgumentException("Length must be between 1 and " + MAX_ROM_BYTES);
    }
    CachedRom rom = loadRomRequired(regionId);
    int size = rom.headerless().length;
    if (offset >= size || length > size - offset) {
      throw new IllegalArgumentException(
          String.format(
              Locale.ROOT,
              "Slice [0x%X, +%d) exceeds region '%s' ROM size (%d bytes)",
              offset,
              length,
              regionId,
              size));
    }
    int start = (int) offset;
    return Arrays.copyOfRange(rom.headerless(), start, start + length);
  }

  /**
   * Reads a file from {@code regionId}'s bound project directory after strict path-traversal and
   * symlink-escape checks.
   */
  public byte[] readProjectResource(String regionId, String relPath) throws IOException {
    String id = RegionBinding.validateId(regionId);
    if (relPath == null || relPath.isBlank()) {
      throw new IllegalArgumentException("Resource path must not be blank");
    }
    RegionBinding binding = effectiveBinding(id);
    if (binding == null || binding.projectDir() == null || !Files.isDirectory(binding.projectDir())) {
      throw new MissingRegionDataException("Region '" + id + "' has no bound project directory");
    }
    Path projectDir = binding.projectDir().toAbsolutePath().normalize();
    Path resolved = ProjectPaths.resolveSafe(projectDir, relPath);
    Path realRoot;
    try {
      realRoot = projectDir.toRealPath();
    } catch (IOException e) {
      throw new IOException("Unable to access project directory for region '" + id + "'");
    }
    try {
      ProjectPaths.checkNoSymlinkEscape(projectDir, resolved);
    } catch (IOException e) {
      throw new SecurityException(
          "Symbolic links are forbidden for region '" + id + "' resource: " + relPath);
    }
    if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
      throw new MissingRegionDataException(
          "Resource not found in region '" + id + "': " + relPath);
    }
    Path realTarget = resolved.toRealPath();
    if (!realTarget.startsWith(realRoot) || realTarget.equals(realRoot)) {
      throw new SecurityException(
          "Resource escapes project root for region '" + id + "': " + relPath);
    }
    long size = Files.size(realTarget);
    if (size > MAX_RESOURCE_BYTES) {
      throw new IOException(
          "Resource exceeds maximum size (" + MAX_RESOURCE_BYTES + " bytes): " + relPath);
    }
    return Files.readAllBytes(realTarget);
  }

  /** Resolves all declared imports, or only those whose ID is in {@code filterIds} when non-null. */
  public List<ResolvedImport> resolveImports(Set<String> filterIds) throws IOException {
    Document doc = readDocument(false);
    Map<String, ImportEntry> byId = new LinkedHashMap<>();
    for (ImportEntry e : doc.imports()) {
      byId.put(e.id(), e);
    }
    List<ResolvedImport> out = new ArrayList<>();
    if (filterIds == null) {
      for (ImportEntry e : doc.imports()) {
        out.add(resolveImportInternal(e, doc));
      }
      return Collections.unmodifiableList(out);
    }
    for (String id : filterIds) {
      ImportEntry e = byId.get(id);
      if (e == null) {
        out.add(
            new ResolvedImport(
                id, false, "missing_import", 0, null, null, "Import not found: " + id));
      } else {
        out.add(resolveImportInternal(e, doc));
      }
    }
    return Collections.unmodifiableList(out);
  }

  /** Resolves a single declared import by ID. */
  public ResolvedImport resolveImport(String importId) throws IOException {
    Document doc = readDocument(false);
    Optional<ImportEntry> entry = doc.importEntry(importId);
    if (entry.isEmpty()) {
      return new ResolvedImport(
          importId, false, "missing_import", 0, null, null, "Import not found: " + importId);
    }
    return resolveImportInternal(entry.get(), doc);
  }

  /** Resolves a supplied {@link ImportEntry} against current bindings and expected SHA-256 metadata. */
  public ResolvedImport resolveImport(ImportEntry entry) throws IOException {
    Objects.requireNonNull(entry, "entry");
    return resolveImportInternal(entry, readDocument(false));
  }

  /** Compares equal-length ROM slices from two regions, returning bounded diff entries. */
  public DiffResult diffRomSlices(
      String regionA, long offsetA, String regionB, long offsetB, int length, int maxDiffs)
      throws IOException {
    String idA = RegionBinding.validateId(regionA);
    String idB = RegionBinding.validateId(regionB);
    if (length < 1 || length > MAX_API_READ_BYTES) {
      throw new IllegalArgumentException(
          "length must be between 1 and " + MAX_API_READ_BYTES);
    }
    int cap = Math.max(1, Math.min(MAX_DIFF_LIMIT, maxDiffs));
    byte[] sliceA = readRomSlice(idA, offsetA, length);
    byte[] sliceB = readRomSlice(idB, offsetB, length);
    List<ByteDiff> diffs = new ArrayList<>();
    int diffCount = 0;
    boolean truncated = false;
    for (int i = 0; i < length; i++) {
      int a = sliceA[i] & 0xFF;
      int b = sliceB[i] & 0xFF;
      if (a != b) {
        diffCount++;
        if (diffs.size() < cap) {
          diffs.add(new ByteDiff(i, offsetA + i, offsetB + i, a, b));
        } else {
          truncated = true;
        }
      }
    }
    return new DiffResult(
        idA, idB, offsetA, offsetB, length, diffCount, truncated, Collections.unmodifiableList(diffs));
  }

  private ResolvedImport resolveImportInternal(ImportEntry entry, Document doc) {
    String srcRegion = entry.sourceRegion();
    RegionBinding binding = effectiveBinding(srcRegion);
    Optional<RegionMeta> metaOpt = doc.region(srcRegion);
    if (!srcRegion.equals(primaryRegion) && binding == null && metaOpt.isEmpty()) {
      return new ResolvedImport(
          entry.id(),
          false,
          "missing_region",
          0,
          null,
          null,
          "Source region '" + srcRegion + "' is neither bound nor declared");
    }
    RegionStatus status = buildStatus(srcRegion, doc);
    if (entry.sourceSpan() != null) {
      if (!status.romLoaded()) {
        String reason =
            status.error() != null
                ? status.error()
                : "Donor ROM is not loaded for region '" + srcRegion + "'";
        return new ResolvedImport(
            entry.id(), false, "missing_rom", 0, null, null, reason);
      }
      if (Boolean.FALSE.equals(status.sha256Match())) {
        return new ResolvedImport(
            entry.id(),
            false,
            "hash_mismatch",
            0,
            null,
            null,
            "Donor ROM SHA-256 mismatch for region '"
                + srcRegion
                + "' (expected "
                + status.expectedSha256()
                + ", got "
                + status.romSha256()
                + ")");
      }
      SourceSpan span = entry.sourceSpan();
      try {
        byte[] slice = readRomSlice(srcRegion, span.offset(), span.length());
        return new ResolvedImport(
            entry.id(), true, "ok", slice.length, Hashes.sha256Hex(slice), slice, null);
      } catch (IllegalArgumentException e) {
        return new ResolvedImport(
            entry.id(), false, "out_of_bounds", 0, null, null, e.getMessage());
      } catch (IOException e) {
        return new ResolvedImport(
            entry.id(), false, "io_error", 0, null, null, e.getMessage());
      }
    }

    String relPath = entry.sourceResource();
    if (!status.projectLoaded()) {
      return new ResolvedImport(
          entry.id(),
          false,
          "missing_project",
          0,
          null,
          null,
          "Donor project directory is not bound for region '" + srcRegion + "'");
    }
    if (status.romLoaded() && Boolean.FALSE.equals(status.sha256Match())) {
      return new ResolvedImport(
          entry.id(),
          false,
          "hash_mismatch",
          0,
          null,
          null,
          "Donor ROM SHA-256 mismatch for region '"
              + srcRegion
              + "' (expected "
              + status.expectedSha256()
              + ", got "
              + status.romSha256()
              + ")");
    }
    try {
      byte[] data = readProjectResource(srcRegion, relPath);
      return new ResolvedImport(
          entry.id(), true, "ok", data.length, Hashes.sha256Hex(data), data, null);
    } catch (MissingRegionDataException e) {
      return new ResolvedImport(
          entry.id(), false, "missing_resource", 0, null, null, e.getMessage());
    } catch (IllegalArgumentException | SecurityException e) {
      return new ResolvedImport(
          entry.id(), false, "invalid_path", 0, null, null, e.getMessage());
    } catch (IOException e) {
      return new ResolvedImport(
          entry.id(), false, "io_error", 0, null, null, e.getMessage());
    }
  }

  private Document readDocument(boolean ignoreErrors) throws IOException {
    if (!ignoreErrors) {
      return store.read();
    }
    try {
      return store.read();
    } catch (IOException ignored) {
      return new Document(LocalizationStore.SCHEMA, primaryRegion, List.of(), List.of());
    }
  }

  private RegionBinding effectiveBinding(String id) {
    if (config != null) {
      return config.regionBinding(id);
    }
    return explicitBindings.get(id);
  }

  private boolean hasDedicatedSylph(String id) {
    if (config != null) {
      return config.hasDedicatedSylph(id);
    }
    RegionBinding raw = explicitBindings.get(id);
    return raw != null && raw.sylphUrl() != null;
  }

  private RegionStatus buildStatus(String id, Document doc) {
    boolean primary = id.equals(primaryRegion);
    RegionBinding binding = effectiveBinding(id);
    RegionMeta meta = doc.region(id).orElse(null);
    boolean declared = meta != null;
    String label = meta != null ? meta.label() : id.toUpperCase(Locale.ROOT);
    String role = meta != null ? meta.role() : (primary ? "primary" : "reference");
    String expectedSha = meta != null ? meta.expectedSha256() : null;
    String notes = meta != null ? meta.notes() : null;

    boolean romLoaded = false;
    String romName = null;
    String romSha = null;
    Long sizeBytes = meta != null ? meta.sizeBytes() : null;
    String mapper = meta != null ? meta.mapper() : null;
    String error = null;
    Path romPath = binding != null ? binding.romPath() : null;
    if (romPath != null) {
      try {
        CachedRom rom = loadRom(id, romPath);
        romLoaded = true;
        romName = rom.romName();
        romSha = rom.sha256();
        sizeBytes = (long) rom.headerless().length;
        if (rom.mapper() != null) {
          mapper = rom.mapper();
        }
      } catch (IOException e) {
        error = e.getMessage();
      }
    }
    Boolean shaMatch =
        (romLoaded && expectedSha != null) ? Boolean.valueOf(expectedSha.equals(romSha)) : null;

    String sylphMode = "none";
    boolean sylphConfigured = false;
    String sylphRegion = null;
    if (binding != null) {
      if (hasDedicatedSylph(id)) {
        sylphMode = "dedicated";
        sylphConfigured = true;
        sylphRegion = binding.sylphRegion();
      } else if (sharedSylphUrl != null) {
        sylphMode = "shared";
        sylphConfigured = true;
        sylphRegion = binding.sylphRegion();
      }
    }

    boolean projectLoaded =
        binding != null && binding.projectDir() != null && Files.isDirectory(binding.projectDir());

    return new RegionStatus(
        id,
        primary,
        label,
        role,
        declared,
        romLoaded,
        romName,
        romSha,
        expectedSha,
        shaMatch,
        sizeBytes,
        mapper,
        notes,
        sylphConfigured,
        sylphMode,
        sylphRegion,
        projectLoaded,
        error);
  }

  private CachedRom loadRomRequired(String regionId) throws IOException {
    String id = RegionBinding.validateId(regionId);
    RegionBinding binding = effectiveBinding(id);
    if (binding == null || binding.romPath() == null) {
      throw new MissingRegionDataException("No local ROM is bound for region '" + id + "'");
    }
    return loadRom(id, binding.romPath());
  }

  private CachedRom loadRom(String regionId, Path romPath) throws IOException {
    Path norm = romPath.toAbsolutePath().normalize();
    if (!Files.isRegularFile(norm)) {
      romCache.remove(regionId);
      throw new MissingRegionDataException("ROM file is missing for region '" + regionId + "'");
    }
    long rawSize;
    long mtime;
    try {
      rawSize = Files.size(norm);
      mtime = Files.getLastModifiedTime(norm).toMillis();
    } catch (IOException e) {
      romCache.remove(regionId);
      throw new IOException("Unable to inspect ROM file for region '" + regionId + "'");
    }
    CachedRom cached = romCache.get(regionId);
    if (cached != null
        && cached.path().equals(norm)
        && cached.rawSize() == rawSize
        && cached.lastModifiedMillis() == mtime) {
      return cached;
    }
    long maxRaw = (long) MAX_ROM_BYTES + RomHeaderUtils.SMC_HEADER_BYTES;
    if (rawSize > maxRaw) {
      throw new IOException(
          "ROM file for region '" + regionId + "' exceeds maximum supported size");
    }
    byte[] raw;
    try {
      raw = Files.readAllBytes(norm);
    } catch (IOException e) {
      throw new IOException("Unable to read ROM file for region '" + regionId + "'");
    }
    byte[] headerless =
        (raw.length >= RomImage.MIN_ROM_BYTES + RomHeaderUtils.SMC_HEADER_BYTES
                && RomHeaderUtils.hasSmcHeader(raw))
            ? RomHeaderUtils.stripSmcHeader(raw)
            : raw;
    if (headerless.length > MAX_ROM_BYTES) {
      throw new IOException(
          "ROM file for region '" + regionId + "' exceeds maximum supported size");
    }
    String sha256 = Hashes.sha256Hex(headerless);
    String mapper = detectMapper(headerless);
    Path fileName = norm.getFileName();
    String romName = fileName != null ? fileName.toString() : "rom";
    CachedRom fresh = new CachedRom(norm, rawSize, mtime, headerless, sha256, mapper, romName);
    romCache.put(regionId, fresh);
    return fresh;
  }

  private static String detectMapper(byte[] headerless) {
    if (headerless.length < RomImage.MIN_ROM_BYTES || headerless.length > RomImage.MAX_ROM_BYTES) {
      return null;
    }
    boolean hiValid =
        headerless.length >= RomHeaderUtils.HIROM_HEADER_OFFSET + 0x20
            && RomHeaderUtils.hasValidChecksumComplement(
                headerless, RomHeaderUtils.HIROM_HEADER_OFFSET);
    boolean loValid =
        RomHeaderUtils.hasValidChecksumComplement(headerless, RomHeaderUtils.LOROM_HEADER_OFFSET);
    if (hiValid && !loValid) {
      int mm = RomHeaderUtils.readMapMode(headerless, RomHeaderUtils.HIROM_HEADER_OFFSET);
      String name = MapMode.fromByte(mm).displayName();
      return "Unknown".equalsIgnoreCase(name) ? "HiROM" : name;
    }
    if (loValid && !hiValid) {
      int mm = RomHeaderUtils.readMapMode(headerless, RomHeaderUtils.LOROM_HEADER_OFFSET);
      String name = MapMode.fromByte(mm).displayName();
      return "Unknown".equalsIgnoreCase(name) ? "LoROM" : name;
    }
    try {
      String name = RomImage.fromBytes(headerless).header().mapMode().displayName();
      return "Unknown".equalsIgnoreCase(name) ? null : name;
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }

  /** Exception indicating a referenced region ROM, project directory, or resource is absent. */
  public static final class MissingRegionDataException extends IOException {
    private static final long serialVersionUID = 1L;

    public MissingRegionDataException(String message) {
      super(message);
    }
  }
}
