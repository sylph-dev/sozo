package sozo.kintsugi.mod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;
import sozo.kintsugi.mod.ModApplier.KasmBlock;
import sozo.kintsugi.mod.ModApplier.KasmMergeResult;
import sozo.kintsugi.mod.ModDrafter.DraftFormat;
import sozo.kintsugi.mod.ModManifest.AddedAtom;
import sozo.kintsugi.mod.ModManifest.AddedSymbol;
import sozo.kintsugi.mod.ModManifest.ModRequirement;
import sozo.kintsugi.mod.ModManifest.PatchEntry;
import sozo.kintsugi.mod.ModManifest.PatchKind;

/**
 * Clean-room flattener that collapses a resolved stack of {@code kintsugi-mod/0} packages against a
 * lifted base project into a single minimal deterministic mod package.
 *
 * <p>Emits only net-changed deltas against base: sparse RFC 7396 ({@link PatchKind#JSON_MERGE}) or
 * RFC 6902 ({@link PatchKind#JSON_PATCH}) for JSON files, minimal per-symbol {@link
 * PatchKind#KASM_OVERRIDE} for {@code .kasm} scripts, net {@code add_atoms}, and {@link
 * PatchKind#REPLACE_FILE} for modified/added binary assets. Reverted or untouched items are omitted
 * so zero untouched game text or base ROM bytes leak into the squashed archive.
 */
public final class ModSquasher {
  private static final String DEFAULT_VERSION = "0.1.0";

  private static final Set<String> BANNED_EXTENSIONS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(
                  "dex", "so", "jar", "class", "apk", "aab", "exe", "dll", "sh", "bat", "zip",
                  "7z", "rar", "tar", "gz", "sfc", "smc", "ips")));

  private static final Comparator<String> UTF8_ORDER =
      new Comparator<String>() {
        @Override
        public int compare(String a, String b) {
          return Hashes.compareUtf8Unsigned(a, b);
        }
      };

  private static final Comparator<PatchEntry> PATCH_ENTRY_ORDER =
      new Comparator<PatchEntry>() {
        @Override
        public int compare(PatchEntry a, PatchEntry b) {
          int c = a.target().compareTo(b.target());
          return c != 0 ? c : a.file().compareTo(b.file());
        }
      };

  private ModSquasher() {}

  /** Outcome returned by {@link #squash(SquashRequest)}, including clean-room summary fields. */
  public record SquashResult(
      boolean ok,
      String modId,
      String version,
      Path outPath,
      String sha256,
      String contentSha256,
      int inputModCount,
      List<String> inputModIds,
      int patchCount,
      int addedAtomCount,
      List<String> patchFiles,
      List<String> warnings,
      List<String> errors) {
    public SquashResult {
      Objects.requireNonNull(modId, "modId");
      Objects.requireNonNull(version, "version");
      Objects.requireNonNull(outPath, "outPath");
      inputModIds = copyStrings(inputModIds);
      patchFiles = copyStrings(patchFiles);
      warnings = copyStrings(warnings);
      errors = copyStrings(errors);
    }

    /** Serializes this squash summary to canonical JSON for CLI/agent callers. */
    public JsonObject toJson() {
      JsonObject.Builder b =
          JsonObject.builder()
              .put("ok", ok)
              .put("mod_id", modId)
              .put("version", version)
              .put("out_path", outPath.toString())
              .put("input_mod_count", inputModCount)
              .put("input_mod_ids", JsonArray.ofStrings(inputModIds))
              .put("patch_count", patchCount)
              .put("added_atom_count", addedAtomCount)
              .put("patch_files", JsonArray.ofStrings(patchFiles))
              .put("warnings", JsonArray.ofStrings(warnings))
              .put("errors", JsonArray.ofStrings(errors));
      putNullableString(b, "sha256", sha256);
      putNullableString(b, "content_sha256", contentSha256);
      return b.build();
    }
  }

  /** Immutable configuration for {@link #squash(SquashRequest)}. */
  public static final class SquashRequest {
    private final String modId;
    private final String version;
    private final Path liftedDir;
    private final Path outPath;
    private final DraftFormat format;
    private final ModStack stack;
    private final List<Path> modPaths;
    private final List<ModPackage> modPackages;
    private final String target;
    private final boolean explicitTargetSet;
    private final List<String> explicitTargets;
    private final Set<String> supportedExtensions;
    private final ModLoader.ContentPolicy contentPolicy;
    private final boolean allowNoop;
    private final JsonObject userFields;

    private SquashRequest(Builder b) {
      this.modId = requireTrimmedNonEmpty(b.modId, "modId");
      this.version = requireTrimmedNonEmpty(b.version, "version");
      this.liftedDir = Objects.requireNonNull(b.liftedDir, "liftedDir");
      this.outPath = Objects.requireNonNull(b.outPath, "outPath");
      this.format = Objects.requireNonNull(b.format, "format");
      this.stack = b.stack;
      this.modPaths = Collections.unmodifiableList(new ArrayList<>(b.modPaths));
      this.modPackages = Collections.unmodifiableList(new ArrayList<>(b.modPackages));
      if (this.stack == null && this.modPaths.isEmpty() && this.modPackages.isEmpty()) {
        throw new IllegalArgumentException("At least one input mod or stack must be provided to squash");
      }
      this.target = requireTrimmedNonEmpty(b.target, "target");
      this.explicitTargetSet = b.explicitTargetSet;
      if (!ModManifest.TARGET_ROM.equals(this.target)
          && !ModManifest.TARGET_ANDROID.equals(this.target)) {
        throw new IllegalArgumentException(
            "Invalid target \"" + this.target + "\" (expected rom or android)");
      }
      if (b.explicitTargets != null && !b.explicitTargets.isEmpty()) {
        Set<String> dedup = new LinkedHashSet<>();
        for (String t : b.explicitTargets) {
          Objects.requireNonNull(t, "target entry");
          if (!ModManifest.TARGET_ROM.equals(t) && !ModManifest.TARGET_ANDROID.equals(t)) {
            throw new IllegalArgumentException("Invalid mod target \"" + t + "\"");
          }
          dedup.add(t);
        }
        this.explicitTargets = Collections.unmodifiableList(new ArrayList<>(dedup));
      } else {
        this.explicitTargets = Collections.emptyList();
      }
      this.supportedExtensions =
          Collections.unmodifiableSet(new LinkedHashSet<>(b.supportedExtensions));
      this.contentPolicy =
          b.contentPolicy != null ? b.contentPolicy : ModLoader.ContentPolicy.none();
      this.allowNoop = b.allowNoop;
      this.userFields = b.userFields != null ? b.userFields : JsonObject.empty();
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

    public Path liftedDir() {
      return liftedDir;
    }

    public Path outPath() {
      return outPath;
    }

    public DraftFormat format() {
      return format;
    }

    public ModStack stack() {
      return stack;
    }

    public List<Path> modPaths() {
      return modPaths;
    }

    public List<ModPackage> modPackages() {
      return modPackages;
    }

    public String target() {
      return target;
    }

    public List<String> explicitTargets() {
      return explicitTargets;
    }

    public Set<String> supportedExtensions() {
      return supportedExtensions;
    }

    public ModLoader.ContentPolicy contentPolicy() {
      return contentPolicy;
    }

    public boolean allowNoop() {
      return allowNoop;
    }

    public JsonObject userFields() {
      return userFields;
    }

    /** Fluent builder for {@link SquashRequest}. */
    public static final class Builder {
      private String modId;
      private String version = DEFAULT_VERSION;
      private Path liftedDir;
      private Path outPath;
      private DraftFormat format = DraftFormat.ZIP;
      private ModStack stack;
      private final List<Path> modPaths = new ArrayList<>();
      private final List<ModPackage> modPackages = new ArrayList<>();
      private String target = ModManifest.TARGET_ROM;
      private boolean explicitTargetSet;
      private List<String> explicitTargets;
      private final Set<String> supportedExtensions = new LinkedHashSet<>();
      private ModLoader.ContentPolicy contentPolicy = ModLoader.ContentPolicy.none();
      private boolean allowNoop;
      private JsonObject userFields = JsonObject.empty();

      private Builder() {}

      public Builder modId(String modId) {
        this.modId = modId;
        return this;
      }

      public Builder version(String version) {
        this.version = version;
        return this;
      }

      public Builder liftedDir(Path liftedDir) {
        this.liftedDir = liftedDir;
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

      public Builder stack(ModStack stack) {
        this.stack = stack;
        return this;
      }

      public Builder mods(List<Path> modPaths) {
        this.modPaths.clear();
        if (modPaths != null) {
          for (Path p : modPaths) {
            this.modPaths.add(Objects.requireNonNull(p, "modPath"));
          }
        }
        return this;
      }

      public Builder addMod(Path modPath) {
        this.modPaths.add(Objects.requireNonNull(modPath, "modPath"));
        return this;
      }

      public Builder modPackages(List<ModPackage> pkgs) {
        this.modPackages.clear();
        if (pkgs != null) {
          for (ModPackage p : pkgs) {
            this.modPackages.add(Objects.requireNonNull(p, "modPackage"));
          }
        }
        return this;
      }

      public Builder addModPackage(ModPackage pkg) {
        this.modPackages.add(Objects.requireNonNull(pkg, "modPackage"));
        return this;
      }

      public Builder target(String target) {
        this.target = target;
        this.explicitTargetSet = true;
        return this;
      }

      public Builder targets(List<String> targets) {
        this.explicitTargets = targets == null ? null : new ArrayList<>(targets);
        return this;
      }

      public Builder supportedExtensions(Set<String> extensions) {
        this.supportedExtensions.clear();
        if (extensions != null) {
          for (String ext : extensions) {
            this.supportedExtensions.add(Objects.requireNonNull(ext, "extension"));
          }
        }
        return this;
      }

      public Builder contentPolicy(ModLoader.ContentPolicy policy) {
        this.contentPolicy = policy != null ? policy : ModLoader.ContentPolicy.none();
        return this;
      }

      public Builder allowNoop(boolean allowNoop) {
        this.allowNoop = allowNoop;
        return this;
      }

      public Builder userFields(JsonObject userFields) {
        this.userFields = userFields != null ? userFields : JsonObject.empty();
        return this;
      }

      public SquashRequest build() {
        return new SquashRequest(this);
      }
    }
  }

  /**
   * Flattens the requested mod stack against {@link SquashRequest#liftedDir()} and writes a
   * deterministic, minimal clean-room {@code kintsugi-mod/0} archive or directory to {@link
   * SquashRequest#outPath()}. Never mutates {@code liftedDir}.
   */
  public static SquashResult squash(SquashRequest request) throws IOException {
    Objects.requireNonNull(request, "request");

    Path liftedRoot = validateLiftedDir(request.liftedDir());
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

    List<ModPackage> inputMods = new ArrayList<>(request.modPaths().size() + request.modPackages().size());
    String effectiveTarget = request.target();
    if (request.stack() != null) {
      Path manifestPath = ProjectPaths.resolveSafe(liftedRoot, ProjectPaths.MANIFEST);
      ProjectPaths.checkNoSymlinkEscape(liftedRoot, manifestPath);
      if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new NoSuchFileException("Missing project file: " + ProjectPaths.MANIFEST);
      }
      Manifest baseManifest =
          IrJson.manifestFromJson(JsonParser.parseObject(Files.readAllBytes(manifestPath)));
      request.stack().validateAgainst(baseManifest);
      inputMods.addAll(request.stack().loadMods(request.contentPolicy()));
      if (!request.explicitTargetSet) {
        effectiveTarget = request.stack().effectiveTarget(effectiveTarget);
      }
    }
    for (Path p : request.modPaths()) {
      inputMods.add(ModLoader.load(p, request.contentPolicy()));
    }
    for (ModPackage p : request.modPackages()) {
      if (request.contentPolicy().isEnabled()) {
        for (String name : p.filePaths()) {
          request.contentPolicy().checkFile(name, p.readFile(name));
        }
      }
      inputMods.add(p);
    }

    SquashedPlan plan =
        buildSquashedPlan(
            liftedRoot,
            inputMods,
            request.modId(),
            request.version(),
            effectiveTarget,
            request.explicitTargets(),
            request.supportedExtensions(),
            request.contentPolicy(),
            request.userFields());

    if (plan.patchCount == 0 && plan.addedAtomCount == 0 && !request.allowNoop()) {
      List<String> noopErr =
          Collections.singletonList(
              "Squashed diff is empty (all changes reverted or no-op); refusing to emit empty mod.");
      return new SquashResult(
          false,
          request.modId(),
          request.version(),
          absOut,
          null,
          null,
          plan.inputModIds.size(),
          plan.inputModIds,
          0,
          0,
          Collections.emptyList(),
          plan.warnings,
          noopErr);
    }

    ModPackage pkg = plan.modPackage;
    String contentSha = pkg.contentSha256();
    Map<String, byte[]> files = plan.files;
    String outSha;
    if (request.format() == DraftFormat.ZIP) {
      byte[] zipBytes = buildDeterministicZipBytes(files);
      outSha = Hashes.sha256Hex(zipBytes);
      writeFileAtomic(absOut, zipBytes);
    } else {
      writeDirAtomic(absOut, files);
      outSha = contentSha;
    }

    return new SquashResult(
        true,
        request.modId(),
        request.version(),
        absOut,
        outSha,
        contentSha,
        plan.inputModIds.size(),
        plan.inputModIds,
        plan.patchCount,
        plan.addedAtomCount,
        plan.patchFiles,
        plan.warnings,
        Collections.emptyList());
  }

  /**
   * Flattens {@code mods} in memory against {@code liftedDir} and returns the validated squashed
   * {@link ModPackage} without writing to disk.
   */
  public static ModPackage squashToPackage(
      Path liftedDir,
      List<ModPackage> mods,
      String modId,
      String version,
      String target,
      Set<String> supportedExtensions,
      ModLoader.ContentPolicy contentPolicy)
      throws IOException {
    Objects.requireNonNull(mods, "mods");
    if (mods.isEmpty()) {
      throw new IllegalArgumentException("At least one input mod must be provided to squash");
    }
    Path liftedRoot = validateLiftedDir(liftedDir);
    ModLoader.ContentPolicy pol =
        contentPolicy != null ? contentPolicy : ModLoader.ContentPolicy.none();
    if (pol.isEnabled()) {
      for (ModPackage p : mods) {
        for (String name : p.filePaths()) {
          pol.checkFile(name, p.readFile(name));
        }
      }
    }
    return buildSquashedPlan(
            liftedRoot,
            mods,
            requireTrimmedNonEmpty(modId, "modId"),
            requireTrimmedNonEmpty(version, "version"),
            requireTrimmedNonEmpty(target, "target"),
            Collections.emptyList(),
            supportedExtensions != null ? supportedExtensions : Collections.emptySet(),
            pol,
            JsonObject.empty())
        .modPackage;
  }

  private record SquashedPlan(
      ModPackage modPackage,
      Map<String, byte[]> files,
      List<String> inputModIds,
      int patchCount,
      int addedAtomCount,
      List<String> patchFiles,
      List<String> warnings) {}

  private static SquashedPlan buildSquashedPlan(
      Path liftedRoot,
      List<ModPackage> inputMods,
      String modId,
      String version,
      String target,
      List<String> explicitTargets,
      Set<String> supportedExtensions,
      ModLoader.ContentPolicy contentPolicy,
      JsonObject userFields)
      throws IOException {
    Path manifestPath = ProjectPaths.resolveSafe(liftedRoot, ProjectPaths.MANIFEST);
    ProjectPaths.checkNoSymlinkEscape(liftedRoot, manifestPath);
    if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new NoSuchFileException("Kintsugi manifest not found: " + manifestPath);
    }
    Manifest baseManifest =
        IrJson.manifestFromJson(JsonParser.parseObject(Files.readAllBytes(manifestPath)));

    ProjectFileOverlay pristineBase = new ProjectFileOverlay(liftedRoot);
    ProjectFileOverlay workingOverlay = new ProjectFileOverlay(liftedRoot);
    ModApplier.ApplySummary summary =
        ModApplier.apply(workingOverlay, baseManifest, inputMods, target, supportedExtensions);
    List<ModPackage> orderedMods = summary.resolved().ordered();

    List<String> inputModIds = new ArrayList<>(orderedMods.size());
    Set<String> squashedIdSet = new HashSet<>(orderedMods.size() * 2);
    for (ModPackage m : orderedMods) {
      inputModIds.add(m.manifest().id());
      squashedIdSet.add(m.manifest().id());
    }

    // Reconstruct net AddedAtom metadata in resolved order (matching ModApplier overwrite rules).
    NetAddedAtoms netAdded = computeNetAddedAtoms(orderedMods);
    Set<String> addedContentRefs = new HashSet<>();
    for (AddedAtom a : netAdded.atoms) {
      addedContentRefs.add(a.contentRef());
    }

    Map<String, byte[]> outFiles = new LinkedHashMap<>();
    Set<String> usedPaths = new HashSet<>();
    usedPaths.add(ModLoader.MOD_MANIFEST_NAME);
    List<PatchEntry> patchEntries = new ArrayList<>();
    Set<String> newAtomFileTargets = new LinkedHashSet<>();

    Map<String, byte[]> overrides = workingOverlay.overrides();
    List<String> changedPaths = new ArrayList<>(overrides.keySet());
    changedPaths.sort(UTF8_ORDER);

    for (String relPath : changedPaths) {
      if (ModApplier.isCoreMetadataPath(relPath)) {
        continue;
      }
      boolean existsInBase = pristineBase.exists(relPath);
      if (!existsInBase && addedContentRefs.contains(relPath)) {
        // Brand-new file owned by add_atoms; attached directly on the AddedAtom entry below.
        newAtomFileTargets.add(relPath);
        continue;
      }

      byte[] finalBytes = workingOverlay.read(relPath);
      if (!existsInBase) {
        String modFile = allocateUniquePath("files/" + relPath, usedPaths);
        validateEmittedFile(modFile, finalBytes, contentPolicy);
        outFiles.put(modFile, finalBytes);
        patchEntries.add(new PatchEntry(PatchKind.REPLACE_FILE, relPath, modFile));
        continue;
      }

      byte[] baseBytes = pristineBase.read(relPath);
      if (Arrays.equals(baseBytes, finalBytes)) {
        continue;
      }

      if (relPath.endsWith(".json")) {
        JsonPatchAttempt attempt = tryDiffJson(baseBytes, finalBytes);
        if (attempt != null) {
          if (attempt.unchanged) {
            continue;
          }
          String suffix = attempt.kind == PatchKind.JSON_MERGE ? ".merge.json" : ".patch.json";
          String modFile = allocatePatchPath(relPath, ".json", suffix, usedPaths);
          validateEmittedFile(modFile, attempt.patchBytes, contentPolicy);
          outFiles.put(modFile, attempt.patchBytes);
          patchEntries.add(new PatchEntry(attempt.kind, relPath, modFile));
          continue;
        }
      }

      if (relPath.endsWith(".kasm")) {
        String baseText = new String(baseBytes, StandardCharsets.UTF_8);
        String finalText = new String(finalBytes, StandardCharsets.UTF_8);
        String overrideText = tryMinimalKasmOverride(baseText, finalText);
        if (overrideText != null) {
          byte[] ovBytes = overrideText.getBytes(StandardCharsets.UTF_8);
          String modFile = allocatePatchPath(relPath, ".kasm", ".override.kasm", usedPaths);
          validateEmittedFile(modFile, ovBytes, contentPolicy);
          outFiles.put(modFile, ovBytes);
          patchEntries.add(new PatchEntry(PatchKind.KASM_OVERRIDE, relPath, modFile));
          continue;
        }
      }

      String modFile = allocateUniquePath("files/" + relPath, usedPaths);
      validateEmittedFile(modFile, finalBytes, contentPolicy);
      outFiles.put(modFile, finalBytes);
      patchEntries.add(new PatchEntry(PatchKind.REPLACE_FILE, relPath, modFile));
    }

    // Materialize final add_atoms and attach net file payloads for non-base content_refs.
    Set<String> emittedNewAtomFiles = new HashSet<>();
    List<AddedAtom> squashedAddedAtoms = new ArrayList<>(netAdded.atoms.size());
    for (AddedAtom rawAtom : netAdded.atoms) {
      String contentRef = rawAtom.contentRef();
      boolean existsInBase = pristineBase.exists(contentRef);
      String atomFile = null;
      if (!existsInBase) {
        if (!emittedNewAtomFiles.contains(contentRef)) {
          if (!workingOverlay.exists(contentRef)) {
            throw new ModException(
                "Squashed add_atoms entry '"
                    + rawAtom.id()
                    + "' references missing content_ref: "
                    + contentRef);
          }
          byte[] payload = workingOverlay.read(contentRef);
          atomFile = allocateUniquePath("files/" + contentRef, usedPaths);
          validateEmittedFile(atomFile, payload, contentPolicy);
          outFiles.put(atomFile, payload);
          emittedNewAtomFiles.add(contentRef);
        }
      } else if (newAtomFileTargets.contains(contentRef)) {
        // Unreachable since !existsInBase was false, kept clear.
        atomFile = null;
      }
      List<AddedSymbol> syms = netAdded.symbolsByAtom.get(rawAtom.id());
      squashedAddedAtoms.add(
          new AddedAtom(
              rawAtom.id(),
              rawAtom.kind(),
              rawAtom.codec(),
              rawAtom.busView(),
              rawAtom.pools(),
              contentRef,
              atomFile,
              rawAtom.codecParams(),
              syms,
              rawAtom.relocations(),
              rawAtom.alignment(),
              rawAtom.crossing()));
    }

    patchEntries.sort(PATCH_ENTRY_ORDER);

    List<String> targets = resolveSquashedTargets(orderedMods, target, explicitTargets);
    List<String> extensionsRequired = collectExtensions(orderedMods);
    List<String> externalLoadAfter = collectExternalLoadAfter(orderedMods, squashedIdSet, modId);
    List<ModRequirement> externalRequires = collectExternalRequires(orderedMods, squashedIdSet, modId);

    ModManifest squashedManifest =
        new ModManifest(
            ModManifest.SCHEMA_V0,
            modId,
            version,
            baseManifest.namespace(),
            baseManifest.baseRomSha256(),
            targets,
            extensionsRequired,
            externalLoadAfter,
            patchEntries,
            userFields,
            squashedAddedAtoms,
            externalRequires);

    byte[] modJsonBytes = JsonCanonical.formatBytes(ModManifestJson.toJson(squashedManifest));
    if (modJsonBytes.length > ModLoader.MAX_MOD_JSON_BYTES) {
      throw new ModException(
          "Squashed mod.json exceeds maximum size (" + ModLoader.MAX_MOD_JSON_BYTES + " B)");
    }
    validateEmittedFile(ModLoader.MOD_MANIFEST_NAME, modJsonBytes, contentPolicy);
    outFiles.put(ModLoader.MOD_MANIFEST_NAME, modJsonBytes);

    if (outFiles.size() > ModLoader.MAX_ENTRIES) {
      throw new ModException(
          "Squashed mod exceeds maximum entry count (" + ModLoader.MAX_ENTRIES + ")");
    }
    long totalBytes = 0;
    for (byte[] data : outFiles.values()) {
      totalBytes += data.length;
      if (totalBytes > ModLoader.MAX_TOTAL_UNCOMPRESSED) {
        throw new ModException("Squashed mod exceeds maximum uncompressed budget");
      }
    }

    ModPackage pkg = new ModPackage(squashedManifest, outFiles);
    List<String> patchFiles = new ArrayList<>(patchEntries.size());
    for (PatchEntry pe : patchEntries) {
      patchFiles.add(pe.file());
    }
    patchFiles.sort(UTF8_ORDER);

    return new SquashedPlan(
        pkg,
        outFiles,
        inputModIds,
        patchEntries.size(),
        squashedAddedAtoms.size(),
        patchFiles,
        summary.warnings());
  }

  private record NetAddedAtoms(
      List<AddedAtom> atoms, Map<String, List<AddedSymbol>> symbolsByAtom) {}

  private static NetAddedAtoms computeNetAddedAtoms(List<ModPackage> orderedMods) {
    Map<String, AddedAtom> byId = new LinkedHashMap<>();
    Map<String, List<AddedSymbol>> explicitSymsByAtom = new LinkedHashMap<>();
    Map<String, Boolean> autoExportedByAtom = new HashMap<>();
    Map<String, String> ownerAtomBySymbol = new HashMap<>();

    for (ModPackage mod : orderedMods) {
      for (AddedAtom entry : mod.manifest().addAtoms()) {
        String atomId = entry.id();
        if (byId.containsKey(atomId)) {
          List<AddedSymbol> prevList = explicitSymsByAtom.get(atomId);
          if (prevList != null) {
            for (AddedSymbol prevSym : prevList) {
              if (atomId.equals(ownerAtomBySymbol.get(prevSym.id()))) {
                ownerAtomBySymbol.remove(prevSym.id());
              }
            }
          }
          if (Boolean.TRUE.equals(autoExportedByAtom.get(atomId))
              && atomId.equals(ownerAtomBySymbol.get(atomId))) {
            ownerAtomBySymbol.remove(atomId);
          }
        }
        byId.put(atomId, entry);
        boolean autoExported = entry.symbols().isEmpty();
        autoExportedByAtom.put(atomId, autoExported);
        List<AddedSymbol> active = new ArrayList<>();
        List<AddedSymbol> declared =
            autoExported
                ? Collections.singletonList(AddedSymbol.exportedAtZero(atomId))
                : entry.symbols();
        for (AddedSymbol s : declared) {
          String prevOwner = ownerAtomBySymbol.get(s.id());
          if (prevOwner != null && !prevOwner.equals(atomId)) {
            List<AddedSymbol> prevSyms = explicitSymsByAtom.get(prevOwner);
            if (prevSyms != null) {
              prevSyms.removeIf(x -> x.id().equals(s.id()));
            }
            autoExportedByAtom.put(prevOwner, Boolean.FALSE);
          }
          ownerAtomBySymbol.put(s.id(), atomId);
          active.add(s);
        }
        explicitSymsByAtom.put(atomId, autoExported ? Collections.emptyList() : active);
      }
    }

    Map<String, List<AddedSymbol>> finalSyms = new LinkedHashMap<>(byId.size() * 2 + 1);
    for (Map.Entry<String, AddedAtom> e : byId.entrySet()) {
      String atomId = e.getKey();
      if (Boolean.TRUE.equals(autoExportedByAtom.get(atomId))) {
        finalSyms.put(atomId, Collections.emptyList());
      } else {
        finalSyms.put(
            atomId, Collections.unmodifiableList(new ArrayList<>(explicitSymsByAtom.get(atomId))));
      }
    }
    return new NetAddedAtoms(new ArrayList<>(byId.values()), finalSyms);
  }

  private static List<String> resolveSquashedTargets(
      List<ModPackage> orderedMods, String requiredTarget, List<String> explicitTargets) {
    if (explicitTargets != null && !explicitTargets.isEmpty()) {
      for (ModPackage m : orderedMods) {
        for (String t : explicitTargets) {
          if (!m.manifest().supportsTarget(t)) {
            throw new ModException(
                "Input mod "
                    + m.manifest().id()
                    + " does not support requested squashed target: "
                    + t);
          }
        }
      }
      return explicitTargets;
    }
    List<String> out = new ArrayList<>(2);
    for (String candidate : Arrays.asList(ModManifest.TARGET_ROM, ModManifest.TARGET_ANDROID)) {
      boolean allSupport = true;
      for (ModPackage m : orderedMods) {
        if (!m.manifest().supportsTarget(candidate)) {
          allSupport = false;
          break;
        }
      }
      if (allSupport) {
        out.add(candidate);
      }
    }
    if (!out.contains(requiredTarget)) {
      out.add(requiredTarget);
    }
    return Collections.unmodifiableList(out);
  }

  private static List<String> collectExtensions(List<ModPackage> orderedMods) {
    TreeSet<String> sorted = new TreeSet<>();
    for (ModPackage m : orderedMods) {
      sorted.addAll(m.manifest().extensionsRequired());
    }
    return sorted.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(sorted));
  }

  private static List<String> collectExternalLoadAfter(
      List<ModPackage> orderedMods, Set<String> squashedIds, String squashedModId) {
    TreeSet<String> sorted = new TreeSet<>();
    for (ModPackage m : orderedMods) {
      for (String after : m.manifest().loadAfter()) {
        if (!squashedIds.contains(after)) {
          if (squashedModId.equals(after)) {
            throw new ModException(
                "Squashed mod ID \"" + squashedModId + "\" collides with external load_after");
          }
          sorted.add(after);
        }
      }
    }
    return sorted.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(sorted));
  }

  private static List<ModRequirement> collectExternalRequires(
      List<ModPackage> orderedMods, Set<String> squashedIds, String squashedModId) {
    Map<String, String> byId = new TreeMap<>();
    for (ModPackage m : orderedMods) {
      for (ModRequirement req : m.manifest().requires()) {
        if (squashedIds.contains(req.id())) {
          continue;
        }
        if (squashedModId.equals(req.id())) {
          throw new ModException(
              "Squashed mod ID \"" + squashedModId + "\" collides with external requirement");
        }
        String existing = byId.get(req.id());
        if (existing == null
            || (req.minVersion() != null
                && ModResolver.compareSemVer(req.minVersion(), existing) > 0)) {
          byId.put(req.id(), req.minVersion());
        } else if (!byId.containsKey(req.id())) {
          byId.put(req.id(), req.minVersion());
        }
      }
    }
    if (byId.isEmpty()) {
      return Collections.emptyList();
    }
    List<ModRequirement> out = new ArrayList<>(byId.size());
    for (Map.Entry<String, String> e : byId.entrySet()) {
      out.add(new ModRequirement(e.getKey(), e.getValue()));
    }
    return Collections.unmodifiableList(out);
  }

  private static final class JsonPatchAttempt {
    final boolean unchanged;
    final PatchKind kind;
    final byte[] patchBytes;

    private JsonPatchAttempt(boolean unchanged, PatchKind kind, byte[] patchBytes) {
      this.unchanged = unchanged;
      this.kind = kind;
      this.patchBytes = patchBytes;
    }

    static JsonPatchAttempt unchanged() {
      return new JsonPatchAttempt(true, null, null);
    }

    static JsonPatchAttempt patch(PatchKind kind, byte[] patchBytes) {
      return new JsonPatchAttempt(false, kind, patchBytes);
    }
  }

  private static JsonPatchAttempt tryDiffJson(byte[] baseBytes, byte[] finalBytes) {
    JsonValue baseVal;
    JsonValue finalVal;
    try {
      baseVal = JsonParser.parse(baseBytes);
      finalVal = JsonParser.parse(finalBytes);
    } catch (JsonException e) {
      return null;
    }
    if (baseVal.equals(finalVal)) {
      return JsonPatchAttempt.unchanged();
    }
    if (baseVal instanceof JsonObject baseObj && finalVal instanceof JsonObject finalObj) {
      JsonObject merge = buildMinimalMergePatch(baseObj, finalObj);
      if (merge != null) {
        JsonPatcher.ApplyResult verify = JsonPatcher.applyRfc7396(baseObj, merge);
        if (verify.warnings().isEmpty() && verify.value().equals(finalObj)) {
          return JsonPatchAttempt.patch(PatchKind.JSON_MERGE, JsonCanonical.formatBytes(merge));
        }
      }
    }
    JsonArray.Builder ops = JsonArray.builder();
    buildMinimalRfc6902(baseVal, finalVal, "", ops);
    JsonArray arr = ops.build();
    JsonPatcher.ApplyResult verify = JsonPatcher.applyRfc6902(baseVal, arr);
    if (!verify.value().equals(finalVal)) {
      throw new IllegalStateException("Internal RFC 6902 diff verification failed");
    }
    return JsonPatchAttempt.patch(PatchKind.JSON_PATCH, JsonCanonical.formatBytes(arr));
  }

  /**
   * Builds a sparse RFC 7396 merge patch when both nodes are objects and no array replacement or
   * explicit {@code null} member value is required; returns {@code null} to trigger sparse RFC 6902.
   */
  private static JsonObject buildMinimalMergePatch(JsonObject baseObj, JsonObject finalObj) {
    JsonObject.Builder b = JsonObject.builder();
    for (Map.Entry<String, JsonValue> e : baseObj.entries()) {
      String k = e.getKey();
      if (!finalObj.containsKey(k)) {
        b.putNull(k);
      } else {
        JsonValue bv = e.getValue();
        JsonValue fv = finalObj.get(k);
        if (bv.equals(fv)) {
          continue;
        }
        if (bv instanceof JsonObject bo && fv instanceof JsonObject fo) {
          JsonObject sub = buildMinimalMergePatch(bo, fo);
          if (sub == null) {
            return null;
          }
          b.put(k, sub);
        } else if (bv instanceof JsonArray || fv instanceof JsonArray || containsJsonNull(fv)) {
          return null;
        } else {
          b.put(k, fv);
        }
      }
    }
    for (Map.Entry<String, JsonValue> e : finalObj.entries()) {
      String k = e.getKey();
      if (!baseObj.containsKey(k)) {
        JsonValue fv = e.getValue();
        if (containsJsonNull(fv)) {
          return null;
        }
        b.put(k, fv);
      }
    }
    return b.build();
  }

  private static boolean containsJsonNull(JsonValue v) {
    if (v instanceof JsonNull) {
      return true;
    }
    if (v instanceof JsonObject o) {
      for (Map.Entry<String, JsonValue> e : o.entries()) {
        if (containsJsonNull(e.getValue())) {
          return true;
        }
      }
    } else if (v instanceof JsonArray a) {
      for (int i = 0; i < a.size(); i++) {
        if (containsJsonNull(a.get(i))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void buildMinimalRfc6902(
      JsonValue base, JsonValue target, String ptr, JsonArray.Builder ops) {
    if (base.equals(target)) {
      return;
    }
    if (base instanceof JsonObject bo && target instanceof JsonObject to) {
      for (Map.Entry<String, JsonValue> e : bo.entries()) {
        String k = e.getKey();
        if (!to.containsKey(k)) {
          ops.add(
              JsonObject.builder()
                  .singleLine()
                  .put("op", "remove")
                  .put("path", ptr + "/" + escapePointerToken(k))
                  .build());
        }
      }
      for (Map.Entry<String, JsonValue> e : to.entries()) {
        String k = e.getKey();
        String childPtr = ptr + "/" + escapePointerToken(k);
        JsonValue tv = e.getValue();
        if (!bo.containsKey(k)) {
          ops.add(
              JsonObject.builder()
                  .singleLine()
                  .put("op", "add")
                  .put("path", childPtr)
                  .put("value", tv)
                  .build());
        } else {
          JsonValue bv = bo.get(k);
          if (!bv.equals(tv)) {
            buildMinimalRfc6902(bv, tv, childPtr, ops);
          }
        }
      }
      return;
    }
    if (base instanceof JsonArray ba && target instanceof JsonArray ta) {
      int bLen = ba.size();
      int tLen = ta.size();
      if (bLen == tLen) {
        for (int i = 0; i < bLen; i++) {
          JsonValue bv = ba.get(i);
          JsonValue tv = ta.get(i);
          if (!bv.equals(tv)) {
            buildMinimalRfc6902(bv, tv, ptr + "/" + i, ops);
          }
        }
        return;
      }
      int min = Math.min(bLen, tLen);
      int pref = 0;
      while (pref < min && ba.get(pref).equals(ta.get(pref))) {
        pref++;
      }
      int suff = 0;
      while (suff < (min - pref)
          && ba.get(bLen - 1 - suff).equals(ta.get(tLen - 1 - suff))) {
        suff++;
      }
      if (pref + suff == bLen) {
        for (int k = pref; k < tLen - suff; k++) {
          ops.add(
              JsonObject.builder()
                  .singleLine()
                  .put("op", "add")
                  .put("path", ptr + "/" + k)
                  .put("value", ta.get(k))
                  .build());
        }
        return;
      }
      if (pref + suff == tLen) {
        int removes = bLen - tLen;
        for (int r = 0; r < removes; r++) {
          ops.add(
              JsonObject.builder()
                  .singleLine()
                  .put("op", "remove")
                  .put("path", ptr + "/" + pref)
                  .build());
        }
        return;
      }
    }
    ops.add(
        JsonObject.builder()
            .singleLine()
            .put("op", "replace")
            .put("path", ptr)
            .put("value", target)
            .build());
  }

  private static String tryMinimalKasmOverride(String baseText, String finalText) {
    List<KasmBlock> baseBlocks;
    List<KasmBlock> finalBlocks;
    try {
      baseBlocks = ModApplier.scanKasmBlocks(baseText);
      finalBlocks = ModApplier.scanKasmBlocks(finalText);
    } catch (ModException e) {
      return null;
    }
    Map<String, KasmBlock> baseBySym = new LinkedHashMap<>(baseBlocks.size() * 2 + 1);
    for (KasmBlock bb : baseBlocks) {
      baseBySym.put(bb.symbol(), bb);
    }
    List<String> changedOrAdded = new ArrayList<>();
    for (KasmBlock fb : finalBlocks) {
      KasmBlock bb = baseBySym.get(fb.symbol());
      if (bb == null || !bb.text().equals(fb.text())) {
        changedOrAdded.add(fb.text());
      }
    }
    if (changedOrAdded.isEmpty()) {
      return null;
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < changedOrAdded.size(); i++) {
      if (i > 0) {
        sb.append("\n\n");
      }
      sb.append(changedOrAdded.get(i));
    }
    sb.append('\n');
    String overrideText = sb.toString();
    try {
      KasmMergeResult check = ModApplier.mergeKasmBlocks(baseText, overrideText);
      if (check.text().equals(finalText)) {
        return overrideText;
      }
    } catch (ModException e) {
      return null;
    }
    return null;
  }

  private static String allocatePatchPath(
      String targetPath, String expectedExt, String newSuffix, Set<String> usedPaths) {
    String stem =
        targetPath.endsWith(expectedExt)
            ? targetPath.substring(0, targetPath.length() - expectedExt.length())
            : targetPath;
    return allocateUniquePath("patches/" + stem + newSuffix, usedPaths);
  }

  private static String allocateUniquePath(String desired, Set<String> usedPaths) {
    if (usedPaths.add(desired)) {
      return desired;
    }
    int dot = desired.lastIndexOf('.');
    String base = dot >= 0 ? desired.substring(0, dot) : desired;
    String ext = dot >= 0 ? desired.substring(dot) : "";
    int n = 2;
    while (true) {
      String cand = base + "_" + n + ext;
      if (usedPaths.add(cand)) {
        return cand;
      }
      n++;
    }
  }

  private static void validateEmittedFile(
      String relPath, byte[] data, ModLoader.ContentPolicy contentPolicy) {
    ModLoader.validateRelativeFileName(relPath);
    int dot = relPath.lastIndexOf('.');
    if (dot >= 0 && dot + 1 < relPath.length()) {
      String ext = relPath.substring(dot + 1).toLowerCase(Locale.ROOT);
      if (BANNED_EXTENSIONS.contains(ext)) {
        throw new ModException("Forbidden file extension in squashed mod: " + relPath);
      }
    }
    if (data.length >= 4) {
      int b0 = data[0] & 0xFF;
      int b1 = data[1] & 0xFF;
      int b2 = data[2] & 0xFF;
      int b3 = data[3] & 0xFF;
      if ((b0 == 0x7F && b1 == 'E' && b2 == 'L' && b3 == 'F')
          || (b0 == 'd' && b1 == 'e' && b2 == 'x' && b3 == '\n')
          || (b0 == 'P' && b1 == 'K' && b2 == 0x03 && b3 == 0x04)
          || (b0 == 0xCA && b1 == 0xFE && b2 == 0xBA && b3 == 0xBE)) {
        throw new ModException("Forbidden executable/archive binary magic in squashed mod: " + relPath);
      }
    }
    if (data.length >= 2
        && data[0] == 'M'
        && data[1] == 'Z'
        && !relPath.endsWith(".kasm")
        && !relPath.endsWith(".json")
        && !relPath.endsWith(".txt")
        && !relPath.endsWith(".md")) {
      throw new ModException("Forbidden PE/MZ magic in squashed mod: " + relPath);
    }
    if (contentPolicy != null && contentPolicy.isEnabled()) {
      contentPolicy.checkFile(relPath, data);
    }
  }

  private static Path validateLiftedDir(Path liftedDir) throws IOException {
    Objects.requireNonNull(liftedDir, "liftedDir");
    if (Files.isSymbolicLink(liftedDir)) {
      throw new IOException("Lifted project directory must not be a symbolic link: " + liftedDir);
    }
    Path liftedRoot = liftedDir.toAbsolutePath().normalize();
    if (Files.isSymbolicLink(liftedRoot)) {
      throw new IOException("Lifted project directory must not be a symbolic link: " + liftedRoot);
    }
    if (!Files.isDirectory(liftedRoot, LinkOption.NOFOLLOW_LINKS)) {
      throw new NoSuchFileException("Lifted project directory not found: " + liftedRoot);
    }
    return liftedRoot;
  }

  private static byte[] buildDeterministicZipBytes(Map<String, byte[]> files) throws IOException {
    List<String> sortedPaths = new ArrayList<>(files.keySet());
    sortedPaths.sort(UTF8_ORDER);
    ByteArrayOutputStream baos = new ByteArrayOutputStream(2048);
    long fixedMillis = fixedDosEpochMillis();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      zos.setLevel(ModDrafter.ZIP_COMPRESSION_LEVEL);
      for (String relPath : sortedPaths) {
        byte[] data = files.get(relPath);
        ZipEntry entry = new ZipEntry(relPath);
        entry.setMethod(ZipEntry.DEFLATED);
        entry.setTime(fixedMillis);
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
      }
    }
    return baos.toByteArray();
  }

  private static long fixedDosEpochMillis() {
    GregorianCalendar cal = new GregorianCalendar(TimeZone.getDefault(), Locale.ROOT);
    cal.clear();
    cal.set(1980, Calendar.JANUARY, 1, 0, 0, 0);
    return cal.getTimeInMillis();
  }

  private static void writeFileAtomic(Path absTarget, byte[] bytes) throws IOException {
    Path parent = absTarget.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path dir = parent != null ? parent : Paths.get(".");
    Path tmp = dir.resolve("." + absTarget.getFileName().toString() + ".tmp-" + UUID.randomUUID());
    boolean committed = false;
    try {
      try (FileChannel ch =
          FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        while (bb.hasRemaining()) {
          ch.write(bb);
        }
        ch.force(true);
      }
      moveReplacing(tmp, absTarget);
      committed = true;
    } finally {
      if (!committed) {
        Files.deleteIfExists(tmp);
      }
    }
  }

  private static void writeDirAtomic(Path absTarget, Map<String, byte[]> files) throws IOException {
    Path parent = absTarget.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path dir = parent != null ? parent : Paths.get(".");
    String baseName = absTarget.getFileName().toString();
    Path tmpDir = dir.resolve("." + baseName + ".tmp-" + UUID.randomUUID());
    Path backupDir = null;
    boolean committed = false;
    Files.createDirectory(tmpDir);
    try {
      List<String> sortedPaths = new ArrayList<>(files.keySet());
      sortedPaths.sort(UTF8_ORDER);
      for (String relPath : sortedPaths) {
        Path dest = ProjectPaths.resolveSafe(tmpDir, relPath);
        Path destParent = dest.getParent();
        if (destParent != null) {
          Files.createDirectories(destParent);
        }
        Files.write(dest, files.get(relPath), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      }
      if (Files.exists(absTarget, LinkOption.NOFOLLOW_LINKS)) {
        backupDir = dir.resolve("." + baseName + ".bak-" + UUID.randomUUID());
        moveReplacing(absTarget, backupDir);
      }
      moveReplacing(tmpDir, absTarget);
      committed = true;
    } finally {
      if (!committed) {
        deleteTreeQuietly(tmpDir);
        if (backupDir != null
            && Files.exists(backupDir, LinkOption.NOFOLLOW_LINKS)
            && !Files.exists(absTarget, LinkOption.NOFOLLOW_LINKS)) {
          try {
            moveReplacing(backupDir, absTarget);
          } catch (IOException ignored) {
            // Preserve the original failure exception.
          }
        }
      } else if (backupDir != null) {
        deleteTreeQuietly(backupDir);
      }
    }
  }

  private static void moveReplacing(Path src, Path dst) throws IOException {
    try {
      Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void deleteTreeQuietly(Path root) {
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try {
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                throws IOException {
              Files.deleteIfExists(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                throws IOException {
              Files.deleteIfExists(dir);
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException ignored) {
      // Best-effort cleanup.
    }
  }

  private static String escapePointerToken(String token) {
    return token.replace("~", "~0").replace("/", "~1");
  }

  private static String requireTrimmedNonEmpty(String value, String name) {
    Objects.requireNonNull(value, name);
    String trimmed = value.trim();
    if (trimmed.isEmpty() || trimmed.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid " + name + ": \"" + value + "\"");
    }
    return trimmed;
  }

  private static List<String> copyStrings(List<String> in) {
    if (in == null || in.isEmpty()) {
      return Collections.emptyList();
    }
    List<String> out = new ArrayList<>(in.size());
    for (String s : in) {
      out.add(Objects.requireNonNull(s, "string element"));
    }
    return Collections.unmodifiableList(out);
  }

  private static void putNullableString(JsonObject.Builder b, String key, String value) {
    if (value == null) {
      b.putNull(key);
    } else {
      b.put(key, value);
    }
  }
}
