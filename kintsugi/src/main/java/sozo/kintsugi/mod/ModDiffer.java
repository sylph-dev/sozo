package sozo.kintsugi.mod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.Provenance;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;
import sozo.kintsugi.mod.ModDrafter.DraftFormat;
import sozo.kintsugi.mod.ModDrafter.KasmBlockSpan;
import sozo.kintsugi.mod.ModDrafter.WriterIndex;
import sozo.kintsugi.mod.ModManifest.AddedAtom;
import sozo.kintsugi.mod.ModManifest.AddedSymbol;
import sozo.kintsugi.mod.ModManifest.ModRequirement;
import sozo.kintsugi.mod.ModManifest.PatchEntry;
import sozo.kintsugi.mod.ModManifest.PatchKind;
import sozo.kintsugi.rom.MapMode;

/**
 * Clean-room, deterministic project-and-overlay differ emitting sparse {@code kintsugi-mod/0}
 * packages across all Kintsugi IR resource kinds:
 *
 * <ul>
 *   <li>Sparse RFC 7396 ({@link PatchKind#JSON_MERGE}, default) or RFC 6902 ({@link
 *       PatchKind#JSON_PATCH}) for {@code *.json} catalogs, tables, maps, palettes, and sprites;
 *   <li>Symbol-level {@link PatchKind#KASM_OVERRIDE} for edited or appended top-level blocks in
 *       {@code .kasm} scripts (falling back to {@link PatchKind#REPLACE_FILE} if top-level comments
 *       change or blocks are deleted);
 *   <li>{@link PatchKind#REPLACE_FILE} for modified/added binary, PNG, BRR, SPC, and opaque assets;
 *   <li>{@link AddedAtom} entries extracted from new {@code provenance.json}/{@code
 *       symbols.json}/{@code relocations.json} definitions (plus automatic {@code load_after} when
 *       refining predecessor mod edits or linking to predecessor added symbols).
 * </ul>
 *
 * <p>Enforces R6 clean-room checks via {@link ModLoader.ContentPolicy} and emits byte-deterministic
 * timezone-invariant {@code .zip} archives or directory packages via {@link ModDrafter}'s writers.
 */
public final class ModDiffer {
  private static final String DEFAULT_VERSION = "0.1.0";
  private static final String FILES_PREFIX = "files/";
  private static final String PATCHES_PREFIX = "patches/";
  private static final String JSON_EXT = ".json";
  private static final String KASM_EXT = ".kasm";

  private static final Set<String> VALID_TARGETS =
      Collections.unmodifiableSet(
          new HashSet<>(Arrays.asList(ModManifest.TARGET_ROM, ModManifest.TARGET_ANDROID)));

  private static final Set<String> CORE_METADATA_PATHS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(
                  ProjectPaths.MANIFEST,
                  ProjectPaths.PROVENANCE,
                  ProjectPaths.SYMBOLS,
                  ProjectPaths.RELOCATIONS)));

  private ModDiffer() {}

  /** Outcome returned by {@link #diff(DiffRequest)}, including emitted patch and atom summaries. */
  public record DiffResult(
      boolean ok,
      String modId,
      String version,
      Path outPath,
      String sha256,
      String contentSha256,
      int patchCount,
      int addedAtomCount,
      List<String> patchFiles,
      List<PatchEntry> patches,
      List<AddedAtom> addedAtoms,
      List<String> loadAfter,
      List<ModRequirement> requires,
      List<String> warnings,
      List<String> errors) {
    /** Backward-compatible 14-argument constructor (no {@code requires} list). */
    public DiffResult(
        boolean ok,
        String modId,
        String version,
        Path outPath,
        String sha256,
        String contentSha256,
        int patchCount,
        int addedAtomCount,
        List<String> patchFiles,
        List<PatchEntry> patches,
        List<AddedAtom> addedAtoms,
        List<String> loadAfter,
        List<String> warnings,
        List<String> errors) {
      this(
          ok,
          modId,
          version,
          outPath,
          sha256,
          contentSha256,
          patchCount,
          addedAtomCount,
          patchFiles,
          patches,
          addedAtoms,
          loadAfter,
          Collections.emptyList(),
          warnings,
          errors);
    }

    public DiffResult {
      Objects.requireNonNull(modId, "modId");
      Objects.requireNonNull(version, "version");
      Objects.requireNonNull(outPath, "outPath");
      patchFiles = ModDrafter.copyStrings(patchFiles);
      patches =
          patches == null || patches.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(patches));
      addedAtoms =
          addedAtoms == null || addedAtoms.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(addedAtoms));
      loadAfter = ModDrafter.copyStrings(loadAfter);
      requires =
          requires == null || requires.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(requires));
      warnings = ModDrafter.copyStrings(warnings);
      errors = ModDrafter.copyStrings(errors);
    }

    /** Serializes this diff result to canonical JSON for CLI/agent callers. */
    public JsonObject toJson() {
      JsonArray.Builder addedArr = JsonArray.builder();
      for (AddedAtom a : addedAtoms) {
        addedArr.add(a.id());
      }
      JsonArray.Builder reqArr = JsonArray.builder();
      for (ModRequirement r : requires) {
        JsonObject.Builder rb = JsonObject.builder().singleLine().put("id", r.id());
        if (r.minVersion() != null) {
          rb.put("min_version", r.minVersion());
        }
        reqArr.add(rb.build());
      }
      JsonObject.Builder b =
          JsonObject.builder()
              .put("ok", ok)
              .put("mod_id", modId)
              .put("version", version)
              .put("out_path", outPath.toString())
              .put("patch_count", patchCount)
              .put("added_atom_count", addedAtomCount)
              .put("added_atoms", addedArr.build())
              .put("patch_files", JsonArray.ofStrings(patchFiles))
              .put("load_after", JsonArray.ofStrings(loadAfter))
              .put("requires", reqArr.build())
              .put("warnings", JsonArray.ofStrings(warnings))
              .put("errors", JsonArray.ofStrings(errors));
      ModDrafter.putNullableString(b, "sha256", sha256);
      ModDrafter.putNullableString(b, "content_sha256", contentSha256);
      return b.build();
    }
  }

  /** Immutable, validated input configuration for {@link #diff(DiffRequest)}. */
  public static final class DiffRequest {
    private final String modId;
    private final String version;
    private final Path baseDir;
    private final Path modifiedDir;
    private final ProjectFileOverlay modifiedOverlay;
    private final ModStack baseStack;
    private final List<Path> baseModPaths;
    private final List<ModPackage> baseMods;
    private final Path outPath;
    private final DraftFormat format;
    private final PatchKind jsonPatchKind;
    private final List<String> targets;
    private final List<String> extensionsRequired;
    private final List<String> loadAfter;
    private final List<ModRequirement> requires;
    private final Set<String> supportedExtensions;
    private final ModLoader.ContentPolicy contentPolicy;
    private final boolean autoLoadAfter;
    private final boolean autoRequires;
    private final boolean allowNoop;

    private DiffRequest(Builder b) {
      this.modId = ModDrafter.requireTrimmedNonEmpty(b.modId, "modId");
      this.version = ModDrafter.requireTrimmedNonEmpty(b.version, "version");
      this.baseDir = Objects.requireNonNull(b.baseDir, "baseDir");
      if ((b.modifiedDir == null) == (b.modifiedOverlay == null)) {
        throw new IllegalArgumentException(
            "Specify exactly one of modifiedDir or modifiedOverlay");
      }
      this.modifiedDir = b.modifiedDir;
      this.modifiedOverlay = b.modifiedOverlay;
      this.outPath = Objects.requireNonNull(b.outPath, "outPath");
      this.format = Objects.requireNonNull(b.format, "format");
      this.jsonPatchKind = Objects.requireNonNull(b.jsonPatchKind, "jsonPatchKind");
      if (this.jsonPatchKind != PatchKind.JSON_MERGE && this.jsonPatchKind != PatchKind.JSON_PATCH) {
        throw new IllegalArgumentException(
            "Unsupported JSON patch kind: "
                + this.jsonPatchKind.wireName()
                + " (expected json_merge or json_patch)");
      }
      Set<String> dedupTargets = new LinkedHashSet<>();
      for (String t : b.targets) {
        Objects.requireNonNull(t, "target");
        if (!VALID_TARGETS.contains(t)) {
          throw new IllegalArgumentException(
              "Invalid mod target \"" + t + "\" (expected rom or android)");
        }
        dedupTargets.add(t);
      }
      if (dedupTargets.isEmpty()) {
        throw new IllegalArgumentException("targets must be non-empty (expected rom and/or android)");
      }
      this.targets = Collections.unmodifiableList(new ArrayList<>(dedupTargets));

      TreeSet<String> sortedExt = new TreeSet<>();
      for (String ext : b.extensionsRequired) {
        sortedExt.add(ModDrafter.requireTrimmedNonEmpty(ext, "extensionsRequired entry"));
      }
      this.extensionsRequired = Collections.unmodifiableList(new ArrayList<>(sortedExt));

      TreeSet<String> sortedAfter = new TreeSet<>();
      for (String after : b.loadAfter) {
        sortedAfter.add(ModDrafter.requireTrimmedNonEmpty(after, "loadAfter entry"));
      }
      if (sortedAfter.contains(this.modId)) {
        throw new IllegalArgumentException(
            "Mod \"" + this.modId + "\" cannot declare load_after on itself");
      }
      this.loadAfter = Collections.unmodifiableList(new ArrayList<>(sortedAfter));

      Map<String, ModRequirement> reqById = new TreeMap<>();
      for (ModRequirement req : b.requires) {
        Objects.requireNonNull(req, "requires entry");
        if (this.modId.equals(req.id())) {
          throw new IllegalArgumentException(
              "Mod \"" + this.modId + "\" cannot require itself");
        }
        if (reqById.put(req.id(), req) != null) {
          throw new IllegalArgumentException("Duplicate mod requirement: \"" + req.id() + "\"");
        }
      }
      this.requires = Collections.unmodifiableList(new ArrayList<>(reqById.values()));

      this.baseStack = b.baseStack;
      List<Path> basePathCopy = new ArrayList<>(b.baseModPaths.size());
      for (Path bp : b.baseModPaths) {
        basePathCopy.add(Objects.requireNonNull(bp, "baseModPath"));
      }
      this.baseModPaths = Collections.unmodifiableList(basePathCopy);

      List<ModPackage> baseCopy = new ArrayList<>(b.baseMods.size());
      for (ModPackage bm : b.baseMods) {
        Objects.requireNonNull(bm, "baseMod");
        if (this.modId.equals(bm.manifest().id())) {
          throw new IllegalArgumentException(
              "Mod \"" + this.modId + "\" cannot stack on top of itself");
        }
        baseCopy.add(bm);
      }
      this.baseMods = Collections.unmodifiableList(baseCopy);

      Set<String> extCopy = new LinkedHashSet<>();
      for (String se : b.supportedExtensions) {
        extCopy.add(ModDrafter.requireTrimmedNonEmpty(se, "supportedExtensions entry"));
      }
      this.supportedExtensions = Collections.unmodifiableSet(extCopy);
      this.contentPolicy =
          b.contentPolicy != null ? b.contentPolicy : ModLoader.ContentPolicy.none();
      this.autoLoadAfter = b.autoLoadAfter;
      this.autoRequires = b.autoRequires;
      this.allowNoop = b.allowNoop;
    }

    public static Builder builder() {
      return new Builder();
    }

    public String modId() {
      return modId;
    }

    public String version() {
      return version;
    }

    public Path baseDir() {
      return baseDir;
    }

    public Path modifiedDir() {
      return modifiedDir;
    }

    public ProjectFileOverlay modifiedOverlay() {
      return modifiedOverlay;
    }

    public ModStack baseStack() {
      return baseStack;
    }

    public List<Path> baseModPaths() {
      return baseModPaths;
    }

    public List<ModPackage> baseMods() {
      return baseMods;
    }

    public Path outPath() {
      return outPath;
    }

    public DraftFormat format() {
      return format;
    }

    public PatchKind jsonPatchKind() {
      return jsonPatchKind;
    }

    public List<String> targets() {
      return targets;
    }

    public List<String> extensionsRequired() {
      return extensionsRequired;
    }

    public List<String> loadAfter() {
      return loadAfter;
    }

    public List<ModRequirement> requires() {
      return requires;
    }

    public Set<String> supportedExtensions() {
      return supportedExtensions;
    }

    public ModLoader.ContentPolicy contentPolicy() {
      return contentPolicy;
    }

    public boolean autoLoadAfter() {
      return autoLoadAfter;
    }

    public boolean autoRequires() {
      return autoRequires;
    }

    public boolean allowNoop() {
      return allowNoop;
    }

    /** Fluent builder for {@link DiffRequest}. */
    public static final class Builder {
      private String modId;
      private String version = DEFAULT_VERSION;
      private Path baseDir;
      private Path modifiedDir;
      private ProjectFileOverlay modifiedOverlay;
      private ModStack baseStack;
      private List<Path> baseModPaths = new ArrayList<>();
      private List<ModPackage> baseMods = new ArrayList<>();
      private Path outPath;
      private DraftFormat format = DraftFormat.ZIP;
      private PatchKind jsonPatchKind = PatchKind.JSON_MERGE;
      private List<String> targets =
          new ArrayList<>(Arrays.asList(ModManifest.TARGET_ROM, ModManifest.TARGET_ANDROID));
      private List<String> extensionsRequired = new ArrayList<>();
      private List<String> loadAfter = new ArrayList<>();
      private List<ModRequirement> requires = new ArrayList<>();
      private Set<String> supportedExtensions = new LinkedHashSet<>();
      private ModLoader.ContentPolicy contentPolicy = ModLoader.ContentPolicy.none();
      private boolean autoLoadAfter = true;
      private boolean autoRequires = true;
      private boolean allowNoop;

      private Builder() {}

      public Builder modId(String modId) {
        this.modId = modId;
        return this;
      }

      public Builder version(String version) {
        this.version = version;
        return this;
      }

      public Builder baseDir(Path baseDir) {
        this.baseDir = baseDir;
        return this;
      }

      public Builder modifiedDir(Path modifiedDir) {
        this.modifiedDir = modifiedDir;
        return this;
      }

      public Builder modifiedOverlay(ProjectFileOverlay modifiedOverlay) {
        this.modifiedOverlay = modifiedOverlay;
        return this;
      }

      public Builder baseStack(ModStack baseStack) {
        this.baseStack = baseStack;
        return this;
      }

      public Builder baseModPaths(List<Path> baseModPaths) {
        this.baseModPaths =
            baseModPaths == null ? new ArrayList<>() : new ArrayList<>(baseModPaths);
        return this;
      }

      public Builder addBaseModPath(Path baseModPath) {
        this.baseModPaths.add(Objects.requireNonNull(baseModPath, "baseModPath"));
        return this;
      }

      public Builder baseMods(List<ModPackage> baseMods) {
        this.baseMods = baseMods == null ? new ArrayList<>() : new ArrayList<>(baseMods);
        return this;
      }

      public Builder addBaseMod(ModPackage baseMod) {
        this.baseMods.add(Objects.requireNonNull(baseMod, "baseMod"));
        return this;
      }

      public Builder outPath(Path outPath) {
        this.outPath = outPath;
        return this;
      }

      public Builder format(DraftFormat format) {
        this.format = format;
        return this;
      }

      public Builder jsonPatchKind(PatchKind jsonPatchKind) {
        this.jsonPatchKind = jsonPatchKind;
        return this;
      }

      public Builder targets(List<String> targets) {
        Objects.requireNonNull(targets, "targets");
        this.targets = new ArrayList<>(targets);
        return this;
      }

      public Builder extensionsRequired(List<String> extensionsRequired) {
        this.extensionsRequired =
            extensionsRequired == null ? new ArrayList<>() : new ArrayList<>(extensionsRequired);
        return this;
      }

      public Builder loadAfter(List<String> loadAfter) {
        this.loadAfter = loadAfter == null ? new ArrayList<>() : new ArrayList<>(loadAfter);
        return this;
      }

      public Builder requires(List<ModRequirement> requires) {
        this.requires = requires == null ? new ArrayList<>() : new ArrayList<>(requires);
        return this;
      }

      public Builder addRequirement(ModRequirement req) {
        this.requires.add(Objects.requireNonNull(req, "req"));
        return this;
      }

      public Builder addRequirement(String id, String minVersion) {
        this.requires.add(new ModRequirement(id, minVersion));
        return this;
      }

      public Builder supportedExtensions(Set<String> supportedExtensions) {
        this.supportedExtensions =
            supportedExtensions == null
                ? new LinkedHashSet<>()
                : new LinkedHashSet<>(supportedExtensions);
        return this;
      }

      public Builder contentPolicy(ModLoader.ContentPolicy contentPolicy) {
        this.contentPolicy =
            contentPolicy != null ? contentPolicy : ModLoader.ContentPolicy.none();
        return this;
      }

      public Builder autoLoadAfter(boolean autoLoadAfter) {
        this.autoLoadAfter = autoLoadAfter;
        return this;
      }

      public Builder autoRequires(boolean autoRequires) {
        this.autoRequires = autoRequires;
        return this;
      }

      public Builder allowNoop(boolean allowNoop) {
        this.allowNoop = allowNoop;
        return this;
      }

      public DiffRequest build() {
        return new DiffRequest(this);
      }
    }
  }

  /**
   * Computes the sparse delta between {@code baseDir + baseMods} and {@code modifiedDir} (or {@code
   * modifiedOverlay}) and emits a clean-room {@code kintsugi-mod/0} archive or directory.
   */
  public static DiffResult diff(DiffRequest request) throws IOException {
    Objects.requireNonNull(request, "request");

    ProjectFileOverlay beforeOverlay = ModDrafter.openValidatedOverlay(request.baseDir());
    ProjectFileOverlay afterOverlay =
        request.modifiedDir() != null
            ? ModDrafter.openValidatedOverlay(request.modifiedDir())
            : validateOverlayRoot(request.modifiedOverlay());

    Path absOut = request.outPath().toAbsolutePath().normalize();
    if (Files.isSymbolicLink(absOut)) {
      throw new IOException("Output path must not be a symbolic link: " + absOut);
    }
    if (request.format() == DraftFormat.ZIP
        && Files.exists(absOut, LinkOption.NOFOLLOW_LINKS)
        && Files.isDirectory(absOut, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Output ZIP path exists and is a directory: " + absOut);
    }
    if (request.format() == DraftFormat.DIR
        && Files.exists(absOut, LinkOption.NOFOLLOW_LINKS)
        && !Files.isDirectory(absOut, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Output path exists and is not a directory: " + absOut);
    }

    if (!beforeOverlay.exists(ProjectPaths.MANIFEST)) {
      throw new IOException("Base project missing " + ProjectPaths.MANIFEST);
    }
    if (!afterOverlay.exists(ProjectPaths.MANIFEST)) {
      throw new IOException("Modified project missing " + ProjectPaths.MANIFEST);
    }
    Manifest beforeManifest =
        IrJson.manifestFromJson(JsonParser.parseObject(beforeOverlay.read(ProjectPaths.MANIFEST)));
    Manifest afterManifest =
        IrJson.manifestFromJson(JsonParser.parseObject(afterOverlay.read(ProjectPaths.MANIFEST)));
    if (!beforeManifest.namespace().equals(afterManifest.namespace())) {
      throw new IllegalArgumentException(
          "Namespace mismatch between base ("
              + beforeManifest.namespace()
              + ") and modified ("
              + afterManifest.namespace()
              + ")");
    }
    if (!beforeManifest.baseRomSha256().equals(afterManifest.baseRomSha256())) {
      throw new IllegalArgumentException(
          "base_rom_sha256 mismatch between base ("
              + beforeManifest.baseRomSha256()
              + ") and modified ("
              + afterManifest.baseRomSha256()
              + ")");
    }

    List<ModPackage> effectiveBaseMods =
        ModDrafter.resolveBaseMods(
            request.modId(),
            request.baseStack(),
            request.baseModPaths(),
            request.baseMods(),
            beforeManifest,
            request.contentPolicy());
    Map<String, ModPackage> baseById = new HashMap<>();
    WriterIndex writerIndex = WriterIndex.empty();
    if (!effectiveBaseMods.isEmpty()) {
      for (ModPackage bm : effectiveBaseMods) {
        baseById.put(bm.manifest().id(), bm);
      }
      String applyTarget =
          request.targets().contains(ModManifest.TARGET_ROM)
              ? ModManifest.TARGET_ROM
              : request.targets().get(0);
      Set<String> effectiveExts = new LinkedHashSet<>(request.supportedExtensions());
      effectiveExts.addAll(request.extensionsRequired());
      ModApplier.ApplySummary applied =
          ModApplier.apply(
              beforeOverlay, beforeManifest, effectiveBaseMods, applyTarget, effectiveExts);
      writerIndex = WriterIndex.collect(applied.resolved().ordered());
    }

    TreeSet<String> beforeFiles = collectOverlayPaths(beforeOverlay);
    TreeSet<String> afterFiles = collectOverlayPaths(afterOverlay);
    for (String bf : beforeFiles) {
      if (!CORE_METADATA_PATHS.contains(bf) && !afterFiles.contains(bf)) {
        throw new IllegalArgumentException(
            "Cannot represent deleted project file in kintsugi-mod/0: " + bf);
      }
    }

    List<String> warnings = new ArrayList<>();
    Set<String> autoLoadAfterIds = new TreeSet<>();
    Map<String, byte[]> files = new LinkedHashMap<>();

    // 1. Extract add_atoms from provenance.json / symbols.json / relocations.json diffs.
    Set<String> handledAddedFiles = new HashSet<>();
    List<AddedAtom> addedAtoms =
        extractAddedAtoms(
            beforeManifest,
            beforeOverlay,
            afterOverlay,
            beforeFiles,
            afterFiles,
            writerIndex,
            request.autoLoadAfter() || request.autoRequires(),
            request.contentPolicy(),
            autoLoadAfterIds,
            handledAddedFiles,
            files,
            warnings);

    // 2. Diff all modified and newly created non-core files.
    List<PatchEntry> patchEntries = new ArrayList<>();
    List<String> sortedAfterPaths = new ArrayList<>(afterFiles);
    sortedAfterPaths.sort(ModDrafter.UTF8_ORDER);

    for (String relPath : sortedAfterPaths) {
      if (CORE_METADATA_PATHS.contains(relPath) || handledAddedFiles.contains(relPath)) {
        continue;
      }
      byte[] afterBytes = afterOverlay.read(relPath);
      if (!beforeFiles.contains(relPath)) {
        String bundledPath = FILES_PREFIX + relPath;
        putEmittedFile(files, bundledPath, afterBytes, request.contentPolicy());
        patchEntries.add(new PatchEntry(PatchKind.REPLACE_FILE, relPath, bundledPath));
        if ((request.autoLoadAfter() || request.autoRequires()) && !writerIndex.isEmpty()) {
          writerIndex.collectOverlappingWriters(
              relPath, Collections.singleton(ModDrafter.WHOLE_FILE_KEY), autoLoadAfterIds);
        }
        continue;
      }

      byte[] beforeBytes = beforeOverlay.read(relPath);
      if (Arrays.equals(beforeBytes, afterBytes)) {
        continue;
      }

      String lower = relPath.toLowerCase(Locale.ROOT);
      if (lower.endsWith(JSON_EXT)) {
        diffJsonFile(
            relPath,
            beforeBytes,
            afterBytes,
            request,
            writerIndex,
            autoLoadAfterIds,
            files,
            patchEntries);
      } else if (lower.endsWith(KASM_EXT)) {
        diffKasmFile(
            relPath,
            beforeBytes,
            afterBytes,
            request,
            writerIndex,
            autoLoadAfterIds,
            files,
            patchEntries);
      } else {
        String bundledPath = FILES_PREFIX + relPath;
        putEmittedFile(files, bundledPath, afterBytes, request.contentPolicy());
        patchEntries.add(new PatchEntry(PatchKind.REPLACE_FILE, relPath, bundledPath));
        if ((request.autoLoadAfter() || request.autoRequires()) && !writerIndex.isEmpty()) {
          writerIndex.collectOverlappingWriters(
              relPath, Collections.singleton(ModDrafter.WHOLE_FILE_KEY), autoLoadAfterIds);
        }
      }
    }

    if (patchEntries.isEmpty() && addedAtoms.isEmpty() && !request.allowNoop()) {
      return new DiffResult(
          false,
          request.modId(),
          request.version(),
          absOut,
          null,
          null,
          0,
          0,
          Collections.emptyList(),
          Collections.emptyList(),
          Collections.emptyList(),
          Collections.emptyList(),
          Collections.emptyList(),
          warnings,
          Collections.singletonList(
              "No differences found between base and modified project; refusing to emit empty mod."));
    }

    TreeSet<String> effectiveLoadAfter = new TreeSet<>(request.loadAfter());
    if (request.autoLoadAfter()) {
      effectiveLoadAfter.addAll(autoLoadAfterIds);
    }
    effectiveLoadAfter.remove(request.modId());
    List<String> loadAfterList = Collections.unmodifiableList(new ArrayList<>(effectiveLoadAfter));
    List<ModRequirement> requiresList =
        request.autoRequires()
            ? ModDrafter.mergeAutoRequires(
                request.modId(), request.requires(), autoLoadAfterIds, baseById)
            : ModDrafter.mergeAutoRequires(
                request.modId(), request.requires(), Collections.emptySet(), baseById);

    patchEntries.sort(ModDrafter.PATCH_ENTRY_ORDER);
    ModManifest modManifest =
        new ModManifest(
            ModManifest.SCHEMA_V0,
            request.modId(),
            request.version(),
            beforeManifest.namespace(),
            beforeManifest.baseRomSha256(),
            request.targets(),
            request.extensionsRequired(),
            loadAfterList,
            patchEntries,
            JsonObject.empty(),
            addedAtoms,
            requiresList);
    byte[] modJsonBytes = JsonCanonical.formatBytes(ModManifestJson.toJson(modManifest));
    if (modJsonBytes.length > ModLoader.MAX_MOD_JSON_BYTES) {
      throw new ModException(
          "mod.json exceeds maximum size (" + ModLoader.MAX_MOD_JSON_BYTES + " B)");
    }
    putEmittedFile(files, ModLoader.MOD_MANIFEST_NAME, modJsonBytes, request.contentPolicy());

    if (files.size() > ModLoader.MAX_ENTRIES) {
      throw new ModException("Mod exceeds maximum entry count (" + ModLoader.MAX_ENTRIES + ")");
    }
    long totalBytes = 0;
    for (byte[] data : files.values()) {
      totalBytes += data.length;
      if (totalBytes > ModLoader.MAX_TOTAL_UNCOMPRESSED) {
        throw new ModException("Mod exceeds maximum uncompressed budget");
      }
    }

    ModPackage pkg = new ModPackage(modManifest, files);
    String contentSha256 = pkg.contentSha256();
    String outSha256;
    if (request.format() == DraftFormat.ZIP) {
      byte[] zipBytes = ModDrafter.buildDeterministicZipBytes(files);
      outSha256 = Hashes.sha256Hex(zipBytes);
      ModDrafter.writeFileAtomic(absOut, zipBytes);
    } else {
      ModDrafter.writeDirAtomic(absOut, files);
      outSha256 = contentSha256;
    }

    List<String> patchFiles = new ArrayList<>(patchEntries.size());
    for (PatchEntry pe : patchEntries) {
      patchFiles.add(pe.file());
    }
    Collections.sort(patchFiles);

    return new DiffResult(
        true,
        request.modId(),
        request.version(),
        absOut,
        outSha256,
        contentSha256,
        patchEntries.size(),
        addedAtoms.size(),
        patchFiles,
        patchEntries,
        addedAtoms,
        loadAfterList,
        requiresList,
        warnings,
        Collections.emptyList());
  }

  private static List<AddedAtom> extractAddedAtoms(
      Manifest manifest,
      ProjectFileOverlay beforeOverlay,
      ProjectFileOverlay afterOverlay,
      Set<String> beforeFiles,
      Set<String> afterFiles,
      WriterIndex writerIndex,
      boolean autoLoadAfter,
      ModLoader.ContentPolicy contentPolicy,
      Set<String> autoLoadAfterIds,
      Set<String> handledAddedFiles,
      Map<String, byte[]> files,
      List<String> warnings)
      throws IOException {
    Provenance beforeProv = readProvenanceOrEmpty(beforeOverlay);
    Provenance afterProv = readProvenanceOrEmpty(afterOverlay);
    List<Symbol> beforeSyms = readSymbolsOrEmpty(beforeOverlay);
    List<Symbol> afterSyms = readSymbolsOrEmpty(afterOverlay);
    List<Relocation> afterRelocs = readRelocationsOrEmpty(afterOverlay);

    Map<String, Atom> beforeAtomById = new HashMap<>(beforeProv.atoms().size() * 2 + 1);
    for (Atom a : beforeProv.atoms()) {
      beforeAtomById.put(a.id(), a);
    }
    Set<String> beforeSymIds = new HashSet<>(beforeSyms.size() * 2 + 1);
    for (Symbol s : beforeSyms) {
      beforeSymIds.add(s.id());
    }

    Map<String, List<Symbol>> afterSymsByAtom = new HashMap<>();
    for (Symbol s : afterSyms) {
      afterSymsByAtom.computeIfAbsent(s.atomId(), k -> new ArrayList<>()).add(s);
    }
    Map<String, List<Relocation>> afterRelocsByAtom = new HashMap<>();
    for (Relocation r : afterRelocs) {
      afterRelocsByAtom.computeIfAbsent(r.atomId(), k -> new ArrayList<>()).add(r);
    }

    List<Atom> candidateNewAtoms = new ArrayList<>();
    for (Atom afterAtom : afterProv.atoms()) {
      Atom beforeAtom = beforeAtomById.get(afterAtom.id());
      if (beforeAtom == null) {
        candidateNewAtoms.add(afterAtom);
      } else if (!beforeAtom.equals(afterAtom)) {
        warnings.add(
            "Existing provenance atom '"
                + afterAtom.id()
                + "' metadata changed; kintsugi-mod/0 add_atoms only declares new atoms");
      }
    }
    if (candidateNewAtoms.isEmpty()) {
      return Collections.emptyList();
    }
    candidateNewAtoms.sort(Comparator.comparing(Atom::id));

    List<AddedAtom> addedAtoms = new ArrayList<>(candidateNewAtoms.size());
    for (Atom atom : candidateNewAtoms) {
      String contentRef = atom.contentRef();
      if (contentRef == null || contentRef.isEmpty()) {
        throw new IllegalArgumentException(
            "Newly added atom '" + atom.id() + "' is missing content_ref");
      }
      ModLoader.validateRelativeFileName(contentRef);
      if (CORE_METADATA_PATHS.contains(contentRef)) {
        throw new IllegalArgumentException(
            "Newly added atom '" + atom.id() + "' cannot target core metadata: " + contentRef);
      }
      if (!afterFiles.contains(contentRef)) {
        throw new IllegalArgumentException(
            "Newly added atom '"
                + atom.id()
                + "' references missing file in modified project: "
                + contentRef);
      }

      List<Symbol> rawSyms =
          afterSymsByAtom.getOrDefault(atom.id(), Collections.emptyList());
      List<AddedSymbol> modSyms = new ArrayList<>(rawSyms.size());
      for (Symbol s : rawSyms) {
        if (beforeSymIds.contains(s.id())) {
          throw new IllegalArgumentException(
              "Newly added atom '"
                  + atom.id()
                  + "' symbol '"
                  + s.id()
                  + "' collides with existing base symbol");
        }
        modSyms.add(new AddedSymbol(s.id(), s.localOffset(), s.exported()));
      }

      List<Relocation> rels =
          afterRelocsByAtom.getOrDefault(atom.id(), Collections.emptyList());
      if (autoLoadAfter && !writerIndex.isEmpty()) {
        for (Relocation r : rels) {
          if (r.targetSymbol() != null) {
            String owner = writerIndex.ownerOfSymbol(r.targetSymbol());
            if (owner != null) {
              autoLoadAfterIds.add(owner);
            }
          }
        }
      }

      String bundledFile = null;
      if (!beforeFiles.contains(contentRef) && handledAddedFiles.add(contentRef)) {
        bundledFile = FILES_PREFIX + contentRef;
        byte[] rawPayload = afterOverlay.read(contentRef);
        putEmittedFile(files, bundledFile, rawPayload, contentPolicy);
      }

      List<String> pools =
          atom.allowedPools().isEmpty()
              ? Collections.singletonList("ANY")
              : atom.allowedPools();
      addedAtoms.add(
          new AddedAtom(
              atom.id(),
              atom.kind(),
              atom.codec(),
              inferBusView(manifest, atom),
              pools,
              contentRef,
              bundledFile,
              atom.codecParams(),
              modSyms,
              rels,
              atom.alignment(),
              atom.crossing()));
    }
    return addedAtoms;
  }

  private static void diffJsonFile(
      String relPath,
      byte[] beforeBytes,
      byte[] afterBytes,
      DiffRequest request,
      WriterIndex writerIndex,
      Set<String> autoLoadAfterIds,
      Map<String, byte[]> files,
      List<PatchEntry> patchEntries) {
    JsonValue beforeVal = JsonParser.parse(beforeBytes);
    JsonValue afterVal = JsonParser.parse(afterBytes);
    if (beforeVal.equals(afterVal)) {
      return;
    }

    String stem = relPath.substring(0, relPath.length() - JSON_EXT.length());
    PatchKind kind = request.jsonPatchKind();
    if (kind == PatchKind.JSON_MERGE && !canUseLosslessMerge(beforeVal, afterVal)) {
      kind = PatchKind.JSON_PATCH;
    }

    String relFile;
    JsonValue patchDoc;
    Set<String> touchedPointers = new LinkedHashSet<>();

    if (kind == PatchKind.JSON_MERGE) {
      patchDoc = diffJsonMerge(beforeVal, afterVal, "", touchedPointers);
      JsonPatcher.ApplyResult check = JsonPatcher.applyRfc7396(beforeVal, patchDoc);
      if (!check.value().equals(afterVal)) {
        // Fallback to lossless RFC 6902 if an edge case prevents exact merge equality.
        kind = PatchKind.JSON_PATCH;
        touchedPointers.clear();
        patchDoc = buildRfc6902Array(beforeVal, afterVal, touchedPointers);
        relFile = PATCHES_PREFIX + stem + ".patch.json";
      } else {
        relFile = PATCHES_PREFIX + stem + ".merge.json";
      }
    } else {
      patchDoc = buildRfc6902Array(beforeVal, afterVal, touchedPointers);
      JsonPatcher.ApplyResult check = JsonPatcher.applyRfc6902(beforeVal, patchDoc.asArray());
      if (!check.value().equals(afterVal)) {
        throw new IllegalStateException("RFC 6902 diff round-trip mismatch on " + relPath);
      }
      relFile = PATCHES_PREFIX + stem + ".patch.json";
    }

    byte[] patchBytes = JsonCanonical.formatBytes(patchDoc);
    putEmittedFile(files, relFile, patchBytes, request.contentPolicy());
    patchEntries.add(new PatchEntry(kind, relPath, relFile));

    if ((request.autoLoadAfter() || request.autoRequires()) && !writerIndex.isEmpty()) {
      writerIndex.collectOverlappingWriters(relPath, touchedPointers, autoLoadAfterIds);
      if (isEditableTextCatalog(relPath)) {
        for (String lid : collectModifiedTextLineIds(touchedPointers)) {
          writerIndex.collectTextLinePredecessors(relPath, lid, autoLoadAfterIds);
        }
      }
    }
  }

  private static void diffKasmFile(
      String relPath,
      byte[] beforeBytes,
      byte[] afterBytes,
      DiffRequest request,
      WriterIndex writerIndex,
      Set<String> autoLoadAfterIds,
      Map<String, byte[]> files,
      List<PatchEntry> patchEntries) {
    String beforeText = new String(beforeBytes, StandardCharsets.UTF_8);
    String afterText = new String(afterBytes, StandardCharsets.UTF_8);

    KasmDiffCandidate candidate = tryBuildKasmOverride(beforeText, afterText);
    if (candidate != null) {
      String stem = relPath.substring(0, relPath.length() - KASM_EXT.length());
      String relFile = PATCHES_PREFIX + stem + KASM_EXT;
      byte[] patchBytes = candidate.patchText().getBytes(StandardCharsets.UTF_8);
      putEmittedFile(files, relFile, patchBytes, request.contentPolicy());
      patchEntries.add(new PatchEntry(PatchKind.KASM_OVERRIDE, relPath, relFile));
      if ((request.autoLoadAfter() || request.autoRequires()) && !writerIndex.isEmpty()) {
        writerIndex.collectOverlappingWriters(relPath, candidate.touchedSymbols(), autoLoadAfterIds);
      }
    } else {
      String bundledPath = FILES_PREFIX + relPath;
      putEmittedFile(files, bundledPath, afterBytes, request.contentPolicy());
      patchEntries.add(new PatchEntry(PatchKind.REPLACE_FILE, relPath, bundledPath));
      if ((request.autoLoadAfter() || request.autoRequires()) && !writerIndex.isEmpty()) {
        writerIndex.collectOverlappingWriters(
            relPath, Collections.singleton(ModDrafter.WHOLE_FILE_KEY), autoLoadAfterIds);
      }
    }
  }

  private record KasmDiffCandidate(String patchText, Set<String> touchedSymbols) {}

  private static KasmDiffCandidate tryBuildKasmOverride(String beforeText, String afterText) {
    List<KasmBlockSpan> beforeBlocks;
    List<KasmBlockSpan> afterBlocks;
    try {
      beforeBlocks = ModDrafter.scanKasmBlocks(beforeText);
      afterBlocks = ModDrafter.scanKasmBlocks(afterText);
    } catch (ModException e) {
      return null;
    }
    if (afterBlocks.isEmpty()) {
      return null;
    }

    Map<String, String> beforeBySym = new LinkedHashMap<>(beforeBlocks.size() * 2 + 1);
    for (KasmBlockSpan b : beforeBlocks) {
      if (beforeBySym.put(b.symbol(), b.text()) != null) {
        return null;
      }
    }
    Map<String, String> afterBySym = new LinkedHashMap<>(afterBlocks.size() * 2 + 1);
    for (KasmBlockSpan b : afterBlocks) {
      if (afterBySym.put(b.symbol(), b.text()) != null) {
        return null;
      }
    }
    // kasm_override cannot delete existing blocks.
    for (String beforeSym : beforeBySym.keySet()) {
      if (!afterBySym.containsKey(beforeSym)) {
        return null;
      }
    }

    // Outside-block text (headers/top-level comments) cannot change via kasm_override.
    if (!outsideBlockNonWhitespace(beforeText, beforeBlocks)
        .equals(outsideBlockNonWhitespace(afterText, afterBlocks))) {
      return null;
    }

    List<KasmBlockSpan> changedBlocks = new ArrayList<>();
    Set<String> touchedSymbols = new LinkedHashSet<>();
    for (KasmBlockSpan ab : afterBlocks) {
      String prev = beforeBySym.get(ab.symbol());
      if (prev == null || !prev.equals(ab.text())) {
        changedBlocks.add(ab);
        touchedSymbols.add("kasm:" + ab.symbol());
      }
    }
    if (changedBlocks.isEmpty()) {
      return null;
    }

    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < changedBlocks.size(); i++) {
      if (i > 0) {
        sb.append('\n');
      }
      sb.append(changedBlocks.get(i).text()).append('\n');
    }
    String patchText = sb.toString();

    // Verify ModApplier.mergeKasmBlocks reproduces all blocks in order and exact text cleanly.
    String mergedText = ModDrafter.mergeKasmBlocksText(beforeText, patchText);
    List<KasmBlockSpan> mergedBlocks = ModDrafter.scanKasmBlocks(mergedText);
    if (mergedBlocks.size() != afterBlocks.size()) {
      return null;
    }
    for (int i = 0; i < afterBlocks.size(); i++) {
      KasmBlockSpan mb = mergedBlocks.get(i);
      KasmBlockSpan ab = afterBlocks.get(i);
      if (!mb.symbol().equals(ab.symbol()) || !mb.text().equals(ab.text())) {
        return null;
      }
    }
    return new KasmDiffCandidate(patchText, touchedSymbols);
  }

  private static String outsideBlockNonWhitespace(String text, List<KasmBlockSpan> blocks) {
    StringBuilder sb = new StringBuilder();
    int cursor = 0;
    for (KasmBlockSpan b : blocks) {
      appendNonWs(sb, text, cursor, b.start());
      cursor = b.end();
    }
    appendNonWs(sb, text, cursor, text.length());
    return sb.toString();
  }

  private static void appendNonWs(StringBuilder sb, String text, int start, int end) {
    for (int i = start; i < end; i++) {
      char c = text.charAt(i);
      if (!Character.isWhitespace(c)) {
        sb.append(c);
      }
    }
  }

  /**
   * Returns {@code false} if {@code after} explicitly stores {@link JsonNull} as an object member
   * value (which RFC 7396 merge patch would delete or omit instead of setting {@code null}).
   */
  private static boolean canUseLosslessMerge(JsonValue before, JsonValue after) {
    if (after instanceof JsonObject afterObj) {
      for (Map.Entry<String, JsonValue> e : afterObj.entries()) {
        JsonValue v = e.getValue();
        if (v instanceof JsonNull) {
          return false;
        }
        if (!canUseLosslessMerge(null, v)) {
          return false;
        }
      }
    }
    return !(after instanceof JsonNull);
  }

  private static JsonValue diffJsonMerge(
      JsonValue before, JsonValue after, String pointer, Set<String> touched) {
    if (!(before instanceof JsonObject bObj) || !(after instanceof JsonObject aObj)) {
      touched.add(pointer);
      return after;
    }
    JsonObject.Builder out = JsonObject.builder();
    for (Map.Entry<String, JsonValue> e : bObj.entries()) {
      String k = e.getKey();
      String childPtr = pointer + "/" + ModDrafter.escapePointerToken(k);
      if (!aObj.containsKey(k)) {
        out.putNull(k);
        touched.add(childPtr);
      } else {
        JsonValue av = aObj.get(k);
        if (!e.getValue().equals(av)) {
          out.put(k, diffJsonMerge(e.getValue(), av, childPtr, touched));
        }
      }
    }
    for (Map.Entry<String, JsonValue> e : aObj.entries()) {
      String k = e.getKey();
      if (!bObj.containsKey(k)) {
        String childPtr = pointer + "/" + ModDrafter.escapePointerToken(k);
        out.put(k, diffJsonMerge(JsonObject.empty(), e.getValue(), childPtr, touched));
      }
    }
    return out.build();
  }

  private static JsonArray buildRfc6902Array(
      JsonValue before, JsonValue after, Set<String> touched) {
    List<JsonObject> ops = new ArrayList<>();
    diffJsonPatch(before, after, "", ops, touched);
    JsonArray.Builder arr = JsonArray.builder();
    for (JsonObject op : ops) {
      arr.add(op);
    }
    return arr.build();
  }

  private static void diffJsonPatch(
      JsonValue before,
      JsonValue after,
      String pointer,
      List<JsonObject> ops,
      Set<String> touched) {
    if (before.equals(after)) {
      return;
    }
    if (before instanceof JsonObject bObj && after instanceof JsonObject aObj) {
      TreeSet<String> allKeys = new TreeSet<>(bObj.keys());
      allKeys.addAll(aObj.keys());
      for (String k : allKeys) {
        String childPtr = pointer + "/" + ModDrafter.escapePointerToken(k);
        boolean inB = bObj.containsKey(k);
        boolean inA = aObj.containsKey(k);
        if (inB && !inA) {
          ops.add(JsonObject.builder().singleLine().put("op", "remove").put("path", childPtr).build());
          touched.add(childPtr);
        } else if (!inB && inA) {
          ops.add(
              JsonObject.builder()
                  .singleLine()
                  .put("op", "add")
                  .put("path", childPtr)
                  .put("value", aObj.get(k))
                  .build());
          touched.add(childPtr);
        } else {
          diffJsonPatch(bObj.get(k), aObj.get(k), childPtr, ops, touched);
        }
      }
      return;
    }
    if (before instanceof JsonArray bArr && after instanceof JsonArray aArr) {
      if (bArr.size() == aArr.size()) {
        for (int i = 0; i < bArr.size(); i++) {
          diffJsonPatch(bArr.get(i), aArr.get(i), pointer + "/" + i, ops, touched);
        }
        return;
      }
      if (aArr.size() > bArr.size()) {
        for (int i = 0; i < bArr.size(); i++) {
          diffJsonPatch(bArr.get(i), aArr.get(i), pointer + "/" + i, ops, touched);
        }
        for (int i = bArr.size(); i < aArr.size(); i++) {
          ops.add(
              JsonObject.builder()
                  .singleLine()
                  .put("op", "add")
                  .put("path", pointer + "/-")
                  .put("value", aArr.get(i))
                  .build());
        }
        touched.add(pointer);
        return;
      }
    }
    ops.add(
        JsonObject.builder()
            .singleLine()
            .put("op", "replace")
            .put("path", pointer)
            .put("value", after)
            .build());
    touched.add(pointer);
  }

  private static boolean isEditableTextCatalog(String relPath) {
    return relPath.startsWith("text/")
        && relPath.endsWith(JSON_EXT)
        && !ModDrafter.DICTIONARIES_PATH.equals(relPath);
  }

  private static Set<String> collectModifiedTextLineIds(Set<String> pointers) {
    Set<String> ids = new LinkedHashSet<>();
    for (String ptr : pointers) {
      if (!ptr.startsWith("/strings/")) {
        continue;
      }
      String rest = ptr.substring("/strings/".length());
      int slash = rest.indexOf('/');
      String escId = slash >= 0 ? rest.substring(0, slash) : rest;
      if (!escId.isEmpty()) {
        ids.add(ModDrafter.unescapePointerToken(escId));
      }
    }
    return ids;
  }

  private static void putEmittedFile(
      Map<String, byte[]> files, String relPath, byte[] data, ModLoader.ContentPolicy policy) {
    ModDrafter.validateEmittedFile(relPath, data);
    if (policy != null) {
      policy.checkFile(relPath, data);
    }
    files.put(relPath, data);
  }

  private static ProjectFileOverlay validateOverlayRoot(ProjectFileOverlay overlay)
      throws IOException {
    Objects.requireNonNull(overlay, "modifiedOverlay");
    ModDrafter.openValidatedOverlay(overlay.baseDir());
    return overlay;
  }

  private static TreeSet<String> collectOverlayPaths(ProjectFileOverlay overlay)
      throws IOException {
    TreeSet<String> paths = new TreeSet<>(ModDrafter.UTF8_ORDER);
    Path root = overlay.baseDir();
    walkProjectDir(root, root, paths);
    for (String overPath : overlay.overrides().keySet()) {
      if (!isIgnoredProjectPath(overPath)) {
        ModLoader.validateRelativeFileName(overPath);
        paths.add(overPath);
      }
    }
    return paths;
  }

  private static void walkProjectDir(Path root, Path current, TreeSet<String> outPaths)
      throws IOException {
    List<Path> children = new ArrayList<>();
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(current)) {
      for (Path p : ds) {
        children.add(p);
      }
    }
    Collections.sort(children);
    for (Path p : children) {
      if (Files.isSymbolicLink(p)) {
        throw new ModException("Symbolic links are forbidden inside project: " + p);
      }
      String name = p.getFileName().toString();
      if (".kintsugi".equals(name) || ".git".equals(name)) {
        continue;
      }
      Path norm = p.toAbsolutePath().normalize();
      if (!norm.startsWith(root)) {
        throw new ModException("Project entry escapes root: " + p);
      }
      if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
        walkProjectDir(root, norm, outPaths);
      } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
        String rel = root.relativize(norm).toString().replace('\\', '/');
        if (!isIgnoredProjectPath(rel)) {
          ModLoader.validateRelativeFileName(rel);
          outPaths.add(rel);
        }
      }
    }
  }

  private static boolean isIgnoredProjectPath(String relPath) {
    return relPath.startsWith(".kintsugi/") || relPath.equals(".kintsugi");
  }

  private static Provenance readProvenanceOrEmpty(ProjectFileOverlay overlay) throws IOException {
    if (!overlay.exists(ProjectPaths.PROVENANCE)) {
      return new Provenance(Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
    }
    return IrJson.provenanceFromJson(JsonParser.parseObject(overlay.read(ProjectPaths.PROVENANCE)));
  }

  private static List<Symbol> readSymbolsOrEmpty(ProjectFileOverlay overlay) throws IOException {
    if (!overlay.exists(ProjectPaths.SYMBOLS)) {
      return Collections.emptyList();
    }
    return IrJson.symbolsFromJson(JsonParser.parseObject(overlay.read(ProjectPaths.SYMBOLS)));
  }

  private static List<Relocation> readRelocationsOrEmpty(ProjectFileOverlay overlay)
      throws IOException {
    if (!overlay.exists(ProjectPaths.RELOCATIONS)) {
      return Collections.emptyList();
    }
    return IrJson.relocationsFromJson(
        JsonParser.parseObject(overlay.read(ProjectPaths.RELOCATIONS)));
  }

  private static BusView inferBusView(Manifest manifest, Atom atom) {
    String busAddr = atom.firstSpan().busAddr();
    int snes24 = HexUtil.parseBusAddr(busAddr);
    int bank = (snes24 >>> 16) & 0xFF;
    int addr = snes24 & 0xFFFF;
    if (manifest.mapMode() == MapMode.LOROM || manifest.mapMode() == MapMode.EXLOROM) {
      return bank >= 0x80 ? BusView.LOROM_FAST : BusView.LOROM_SLOW;
    }
    if (bank >= 0x80 && bank <= 0xBF && addr >= 0x8000) {
      return BusView.FAST_HI;
    }
    if (bank >= 0xC0) {
      return BusView.HIROM_FULL;
    }
    if (bank >= 0x40 && bank <= 0x7D) {
      return BusView.EX_SLOW;
    }
    for (String p : atom.allowedPools()) {
      if ("ANY_FAST_HI".equals(p) || p.endsWith("_hi")) {
        return BusView.FAST_HI;
      }
    }
    return BusView.HIROM_FULL;
  }
}
