package sozo.kintsugi.mod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;

/**
 * Declarative ordered mod-stack descriptor ({@code kintsugi-stack/0}) referencing sparse IR mod
 * packages relative to the stack file's directory (or by absolute path).
 *
 * <p>JSON schema ({@code kintsugi-stack/0}):
 *
 * <pre>{@code
 * {
 *   "base_rom_sha256": "<64 lowercase hex>",
 *   "mods": ["mods/patch1.mod.zip", "mods/patch2.mod.zip"],
 *   "namespace": "example-us-1.0",
 *   "schema": "kintsugi-stack/0",
 *   "target": "android"
 * }
 * }</pre>
 *
 * <p>{@code target} is optional ({@code "android"} or {@code "rom"}; when omitted, callers supply
 * their default via {@link #effectiveTarget(String)}). Unknown top-level keys are rejected unless
 * prefixed with {@code user_}.
 */
public record ModStack(
    String schema,
    String namespace,
    String baseRomSha256,
    String target,
    List<String> mods,
    Path baseDir,
    JsonObject userFields) {

  public static final String SCHEMA_V0 = "kintsugi-stack/0";
  public static final String TARGET_ANDROID = ModManifest.TARGET_ANDROID;
  public static final String TARGET_ROM = ModManifest.TARGET_ROM;

  private static final Set<String> ROOT_KEYS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList("base_rom_sha256", "mods", "namespace", "schema", "target")));

  public ModStack {
    if (!SCHEMA_V0.equals(schema)) {
      throw new IllegalArgumentException(
          "Unsupported mod stack schema (expected " + SCHEMA_V0 + "): " + schema);
    }
    if (namespace == null || namespace.isEmpty()) {
      throw new IllegalArgumentException("ModStack namespace must be non-empty");
    }
    if (!Hashes.isSha256Hex(baseRomSha256)) {
      throw new IllegalArgumentException("Invalid ModStack base_rom_sha256: " + baseRomSha256);
    }
    if (target != null && !TARGET_ANDROID.equals(target) && !TARGET_ROM.equals(target)) {
      throw new IllegalArgumentException(
          "Invalid ModStack target (expected \"android\" or \"rom\"): " + target);
    }
    Objects.requireNonNull(mods, "mods");
    List<String> modCopy = new ArrayList<>(mods.size());
    for (int i = 0; i < mods.size(); i++) {
      String entry = mods.get(i);
      if (entry == null || entry.isEmpty() || entry.indexOf('\0') >= 0) {
        throw new IllegalArgumentException("Invalid mod path at mods[" + i + "]: " + entry);
      }
      modCopy.add(entry);
    }
    mods = Collections.unmodifiableList(modCopy);
    baseDir = baseDir == null ? null : baseDir.toAbsolutePath().normalize();
    userFields = userFields == null ? JsonObject.empty() : userFields;
  }

  /** Convenience constructor for an in-memory stack with no base directory or {@code user_*} keys. */
  public ModStack(
      String schema, String namespace, String baseRomSha256, String target, List<String> mods) {
    this(schema, namespace, baseRomSha256, target, mods, null, JsonObject.empty());
  }

  /** Convenience constructor with an explicit resolution {@code baseDir}. */
  public ModStack(
      String schema,
      String namespace,
      String baseRomSha256,
      String target,
      List<String> mods,
      Path baseDir) {
    this(schema, namespace, baseRomSha256, target, mods, baseDir, JsonObject.empty());
  }

  /** Creates a {@value #SCHEMA_V0} stack descriptor. */
  public static ModStack of(
      String namespace, String baseRomSha256, String target, List<String> mods) {
    return new ModStack(SCHEMA_V0, namespace, baseRomSha256, target, mods);
  }

  /** Loads and validates a {@code kintsugi-stack/0} JSON file, anchoring relative mod paths to its parent directory. */
  public static ModStack load(Path stackFile) throws IOException {
    Objects.requireNonNull(stackFile, "stackFile");
    if (Files.isSymbolicLink(stackFile)) {
      throw new ModException("Mod stack file must not be a symbolic link: " + stackFile);
    }
    Path abs = stackFile.toAbsolutePath().normalize();
    if (!Files.isRegularFile(abs, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Mod stack file not found: " + abs);
    }
    JsonObject obj = JsonParser.parseObject(Files.readAllBytes(abs));
    return fromJson(obj, abs.getParent());
  }

  /** Parses a {@code kintsugi-stack/0} JSON object with no base directory. */
  public static ModStack fromJson(JsonObject obj) {
    return fromJson(obj, null);
  }

  /** Parses a {@code kintsugi-stack/0} JSON object anchored to {@code baseDir}. */
  public static ModStack fromJson(JsonObject obj, Path baseDir) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(ROOT_KEYS, true);
    String schema = obj.getString("schema");
    String namespace = obj.getString("namespace");
    String baseRomSha256 = obj.getString("base_rom_sha256");
    String target = obj.getOptionalString("target");
    List<String> mods = obj.getArray("mods").asStringList();
    return new ModStack(schema, namespace, baseRomSha256, target, mods, baseDir, obj.userFields());
  }

  /** Serializes this stack to canonical RFC 8259 JSON. */
  public JsonObject toJson() {
    JsonObject.Builder b =
        JsonObject.builder()
            .put("base_rom_sha256", baseRomSha256)
            .put("mods", JsonArray.ofStrings(mods))
            .put("namespace", namespace)
            .put("schema", schema);
    if (target != null) {
      b.put("target", target);
    }
    userFields.copyUserFieldsTo(b);
    return b.build();
  }

  /** Writes this stack as canonical UTF-8 JSON to {@code stackFile} (rejecting symlinks). */
  public void writeTo(Path stackFile) throws IOException {
    Objects.requireNonNull(stackFile, "stackFile");
    if (Files.isSymbolicLink(stackFile)) {
      throw new IOException("Refusing to write mod stack through symbolic link: " + stackFile);
    }
    Path abs = stackFile.toAbsolutePath().normalize();
    Path parent = abs.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.write(abs, JsonCanonical.formatBytes(toJson()));
  }

  /** Returns {@link #target()} if declared, otherwise {@code defaultTarget}. */
  public String effectiveTarget(String defaultTarget) {
    return target != null ? target : Objects.requireNonNull(defaultTarget, "defaultTarget");
  }

  /**
   * Resolves all declared {@link #mods()} entries into normalized filesystem paths using {@link
   * #baseDir()} (or the current working directory if {@code baseDir} is {@code null}).
   */
  public List<Path> resolveModPaths() {
    return resolveModPaths(baseDir != null ? baseDir : Paths.get("."));
  }

  /** Resolves all declared {@link #mods()} entries relative to {@code resolveBaseDir}. */
  public List<Path> resolveModPaths(Path resolveBaseDir) {
    Objects.requireNonNull(resolveBaseDir, "resolveBaseDir");
    Path normBase = resolveBaseDir.toAbsolutePath().normalize();
    List<Path> out = new ArrayList<>(mods.size());
    for (int i = 0; i < mods.size(); i++) {
      Path raw = Paths.get(mods.get(i));
      Path resolved = raw.isAbsolute() ? raw.normalize() : normBase.resolve(raw).normalize();
      out.add(resolved);
    }
    return Collections.unmodifiableList(out);
  }

  /** Loads all declared mod packages in order using {@link ModLoader.ContentPolicy#none()}. */
  public List<ModPackage> loadMods() throws IOException {
    return loadMods(ModLoader.ContentPolicy.none());
  }

  /** Loads all declared mod packages in order under {@code policy}. */
  public List<ModPackage> loadMods(ModLoader.ContentPolicy policy) throws IOException {
    return loadMods(baseDir != null ? baseDir : Paths.get("."), policy);
  }

  /** Loads all declared mod packages resolved against {@code resolveBaseDir} under {@code policy}. */
  public List<ModPackage> loadMods(Path resolveBaseDir, ModLoader.ContentPolicy policy)
      throws IOException {
    ModLoader.ContentPolicy effectivePolicy =
        policy != null ? policy : ModLoader.ContentPolicy.none();
    List<Path> paths = resolveModPaths(resolveBaseDir);
    List<ModPackage> out = new ArrayList<>(paths.size());
    for (int i = 0; i < paths.size(); i++) {
      out.add(ModLoader.load(paths.get(i), effectivePolicy));
    }
    return Collections.unmodifiableList(out);
  }

  /** Fails closed with {@link ModException} if this stack's namespace or base ROM hash mismatches {@code projectManifest}. */
  public void validateAgainst(Manifest projectManifest) {
    Objects.requireNonNull(projectManifest, "projectManifest");
    if (!namespace.equals(projectManifest.namespace())) {
      throw new ModException(
          "ModStack targets namespace \""
              + namespace
              + "\", project is \""
              + projectManifest.namespace()
              + "\"");
    }
    if (!baseRomSha256.equals(projectManifest.baseRomSha256())) {
      throw new ModException(
          "ModStack targets base ROM "
              + baseRomSha256
              + ", project is "
              + projectManifest.baseRomSha256());
    }
  }

  /** Returns a copy of this stack with {@link #baseDir()} updated. */
  public ModStack withBaseDir(Path newBaseDir) {
    return new ModStack(schema, namespace, baseRomSha256, target, mods, newBaseDir, userFields);
  }

  /** Returns a copy of this stack with {@code modPath} appended to {@link #mods()}. */
  public ModStack withModAppended(String modPath) {
    List<String> next = new ArrayList<>(mods.size() + 1);
    next.addAll(mods);
    next.add(modPath);
    return new ModStack(schema, namespace, baseRomSha256, target, next, baseDir, userFields);
  }
}
