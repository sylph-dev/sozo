package sozo.kintsugi.lift;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import sozo.kintsugi.Kintsugi;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.Provenance;
import sozo.kintsugi.ir.RawPackStore;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.LiftContext;
import sozo.kintsugi.profile.LiftContributor;
import sozo.kintsugi.profile.RegionCodec;
import sozo.kintsugi.profile.RegionDef;
import sozo.kintsugi.rom.RomImage;

/**
 * Lifts a SNES {@link RomImage} into a deterministic Lifted Format v0 project directory.
 *
 * <p>Writes into a sibling staging directory and swaps atomically into place so a failed lift
 * never leaves a partial project behind.
 */
public final class ProjectLifter {
  private ProjectLifter() {}

  public static LiftResult lift(Path romPath, Path outputDir, LiftOptions options)
      throws IOException {
    Objects.requireNonNull(romPath, "romPath");
    RomImage rom = RomImage.load(romPath);
    return lift(rom, outputDir, options);
  }

  public static LiftResult lift(RomImage rom, Path outputDir, LiftOptions options)
      throws IOException {
    Objects.requireNonNull(rom, "rom");
    Objects.requireNonNull(outputDir, "outputDir");
    LiftOptions opts = options != null ? options : LiftOptions.defaults();

    GameProfile profile = resolveProfile(rom, opts);
    profile.validate();
    validateRomAgainstProfile(rom, profile);

    Path absOut = outputDir.toAbsolutePath().normalize();
    if (Files.isSymbolicLink(absOut)) {
      throw new IOException("Refusing to lift into symbolic link: " + absOut);
    }
    if (Files.exists(absOut)) {
      if (!Files.isDirectory(absOut)) {
        if (!opts.force()) {
          throw new IOException("Output path exists and is not a directory: " + absOut);
        }
      } else if (!isEmptyDirectory(absOut) && !opts.force()) {
        throw new IOException(
            "Output directory is not empty (pass --force to overwrite): " + absOut);
      }
    }

    Path parent = absOut.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    String token = UUID.randomUUID().toString();
    Path stageDir =
        (parent != null ? parent : Paths.get("."))
            .resolve(".kintsugi-lift-" + token);
    Files.createDirectories(stageDir);

    boolean committed = false;
    try {
      StagedLift staged = executeLift(rom, profile, stageDir, opts);
      swapDirectory(stageDir, absOut);
      committed = true;
      return new LiftResult(
          absOut, staged.manifest, staged.atomCount, staged.fileCount, opts.rawCache());
    } finally {
      if (!committed) {
        deleteQuietly(stageDir);
      }
    }
  }

  private record StagedLift(Manifest manifest, int atomCount, int fileCount) {}

  private static StagedLift executeLift(
      RomImage rom, GameProfile profile, Path stageDir, LiftOptions opts) throws IOException {
    CodecRegistry codecs = opts.codecs();
    Collector ctx = new Collector(rom, profile, stageDir);

    List<RegionDef> sortedRegions = new ArrayList<>(profile.regions());
    sortedRegions.sort(
        new Comparator<RegionDef>() {
          @Override
          public int compare(RegionDef a, RegionDef b) {
            int c = Integer.compare(a.offset(), b.offset());
            return c != 0 ? c : a.id().compareTo(b.id());
          }
        });

    Set<String> claimedIds = new HashSet<>();
    for (LiftContributor contributor : codecs.contributors()) {
      List<RegionDef> claimed = new ArrayList<>();
      for (RegionDef r : sortedRegions) {
        if (!claimedIds.contains(r.id()) && contributor.claims(r, profile)) {
          claimed.add(r);
          claimedIds.add(r.id());
        }
      }
      if (!claimed.isEmpty()) {
        contributor.liftClaimed(Collections.unmodifiableList(claimed), ctx);
      }
    }

    for (RegionDef r : sortedRegions) {
      if (!claimedIds.contains(r.id())) {
        RegionCodec codec = codecs.require(r.codec());
        codec.lift(r, ctx);
      }
    }

    // Carry forward profile-declared groups and shared_bytes whose owners are still present and
    // were not superseded by a LiftContributor.
    Set<String> emittedAtomIds = new HashSet<>();
    for (Atom a : ctx.atoms) {
      emittedAtomIds.add(a.id());
    }
    Set<String> emittedGroupIds = new HashSet<>();
    for (Group g : ctx.groups) {
      emittedGroupIds.add(g.id());
    }
    for (Group g : profile.groups()) {
      if (!emittedGroupIds.contains(g.id()) && allPresent(g.members(), emittedAtomIds)) {
        ctx.addGroup(g);
        emittedGroupIds.add(g.id());
      }
    }
    Set<Integer> emittedSharedOffsets = new HashSet<>();
    for (SharedBytes sb : ctx.sharedBytes) {
      emittedSharedOffsets.add(sb.fileOffset());
    }
    for (SharedBytes sb : profile.sharedBytes()) {
      if (!emittedSharedOffsets.contains(sb.fileOffset()) && allOwnersPresent(sb, emittedAtomIds)) {
        ctx.addSharedBytes(sb);
        emittedSharedOffsets.add(sb.fileOffset());
      }
    }

    // Sort all IR collections deterministically (R5).
    ctx.atoms.sort(
        new Comparator<Atom>() {
          @Override
          public int compare(Atom a, Atom b) {
            int c = Integer.compare(a.firstSpan().offset(), b.firstSpan().offset());
            return c != 0 ? c : a.id().compareTo(b.id());
          }
        });
    ctx.symbols.sort(
        new Comparator<Symbol>() {
          @Override
          public int compare(Symbol a, Symbol b) {
            return a.id().compareTo(b.id());
          }
        });
    ctx.relocations.sort(
        new Comparator<Relocation>() {
          @Override
          public int compare(Relocation a, Relocation b) {
            int c = a.atomId().compareTo(b.atomId());
            if (c != 0) {
              return c;
            }
            c = Integer.compare(a.siteOffset(), b.siteOffset());
            if (c != 0) {
              return c;
            }
            return a.kind().wireName().compareTo(b.kind().wireName());
          }
        });
    ctx.groups.sort(
        new Comparator<Group>() {
          @Override
          public int compare(Group a, Group b) {
            return a.id().compareTo(b.id());
          }
        });
    ctx.sharedBytes.sort(
        new Comparator<SharedBytes>() {
          @Override
          public int compare(SharedBytes a, SharedBytes b) {
            int c = Integer.compare(a.fileOffset(), b.fileOffset());
            return c != 0 ? c : Integer.compare(a.length(), b.length());
          }
        });

    reanchorSymbolsOnSplitRegions(ctx, profile, emittedAtomIds);
    validateUniqueIds(ctx);

    Provenance provenance = new Provenance(ctx.atoms, ctx.groups, ctx.sharedBytes);
    ctx.writeFile(ProjectPaths.PROVENANCE, JsonCanonical.formatBytes(IrJson.toJson(provenance)));
    ctx.writeFile(ProjectPaths.SYMBOLS, JsonCanonical.formatBytes(IrJson.symbolsToJson(ctx.symbols)));
    ctx.writeFile(
        ProjectPaths.RELOCATIONS,
        JsonCanonical.formatBytes(IrJson.relocationsToJson(ctx.relocations)));

    String inventorySha = InventoryHasher.hashEntries(ctx.inventory);
    Manifest manifest =
        new Manifest(
            Manifest.FORMAT_V0,
            Manifest.SCHEMA_VERSION_V0,
            Kintsugi.VERSION,
            profile.namespace(),
            profile.profileVersion(),
            rom.sha256(),
            rom.sizeBytes(),
            profile.mapMode(),
            profile.fastRom(),
            rom.hadCopierHeader(),
            false,
            Collections.emptyList(),
            Collections.emptyList(),
            JsonObject.empty(),
            opts.rawCache() ? ProjectPaths.RAW_PACK : null,
            inventorySha,
            profile.schemaSig(),
            JsonObject.empty());

    if (opts.rawCache()) {
      RawPackStore.write(stageDir.resolve(ProjectPaths.RAW_PACK), ctx.rawBlobs);
    }

    // Write manifest.json last and fsync it.
    byte[] manifestBytes = JsonCanonical.formatBytes(IrJson.toJson(manifest));
    Path manifestPath = stageDir.resolve(ProjectPaths.MANIFEST);
    writeFsync(manifestPath, manifestBytes);

    return new StagedLift(manifest, ctx.atoms.size(), ctx.inventory.size() + 1);
  }

  private static boolean allPresent(List<String> ids, Set<String> emitted) {
    for (String id : ids) {
      if (!emitted.contains(id)) {
        return false;
      }
    }
    return true;
  }

  private static boolean allOwnersPresent(SharedBytes sb, Set<String> emitted) {
    for (SharedBytes.Owner o : sb.owners()) {
      if (!emitted.contains(o.atomId())) {
        return false;
      }
    }
    return true;
  }

  /**
   * When an earlier-priority contributor emits a symbol anchored to a profile {@link RegionDef} ID
   * that a later contributor claims and splits into finer atoms (e.g., M3 script refs into M2 text
   * pools), re-anchor the symbol onto the emitted atom/span covering the same physical ROM offset.
   */
  private static void reanchorSymbolsOnSplitRegions(
      Collector ctx, GameProfile profile, Set<String> emittedAtomIds) {
    Map<String, RegionDef> regionsById = null;
    for (int i = 0; i < ctx.symbols.size(); i++) {
      Symbol sym = ctx.symbols.get(i);
      if (emittedAtomIds.contains(sym.atomId())) {
        continue;
      }
      if (regionsById == null) {
        regionsById = new HashMap<>();
        for (RegionDef r : profile.regions()) {
          regionsById.put(r.id(), r);
        }
      }
      RegionDef r = regionsById.get(sym.atomId());
      if (r == null) {
        throw new IllegalStateException(
            "Symbol " + sym.id() + " references unknown atom/region: " + sym.atomId());
      }
      int absOff = r.offset() + sym.localOffset();
      Symbol reanchored = findContainingAtomSymbol(sym, absOff, ctx.atoms);
      if (reanchored == null) {
        throw new IllegalStateException(
            "Symbol "
                + sym.id()
                + " at 0x"
                + Integer.toHexString(absOff)
                + " (from split region "
                + r.id()
                + ") is not covered by any emitted atom");
      }
      ctx.symbols.set(i, reanchored);
    }
  }

  private static Symbol findContainingAtomSymbol(Symbol sym, int absOff, List<Atom> atoms) {
    for (Atom a : atoms) {
      int cursor = 0;
      for (Span s : a.spans()) {
        if (absOff >= s.offset() && absOff < s.offset() + s.length()) {
          return new Symbol(sym.id(), a.id(), cursor + (absOff - s.offset()), sym.exported());
        }
        cursor += s.length();
      }
    }
    return null;
  }

  private static void validateUniqueIds(Collector ctx) {
    Set<String> atomIds = new HashSet<>();
    for (Atom a : ctx.atoms) {
      if (!atomIds.add(a.id())) {
        throw new IllegalStateException("Duplicate emitted atom id: " + a.id());
      }
    }
    Set<String> symIds = new HashSet<>();
    for (Symbol s : ctx.symbols) {
      if (!symIds.add(s.id())) {
        throw new IllegalStateException("Duplicate emitted symbol id: " + s.id());
      }
    }
    Set<String> groupIds = new HashSet<>();
    for (Group g : ctx.groups) {
      if (!groupIds.add(g.id())) {
        throw new IllegalStateException("Duplicate emitted group id: " + g.id());
      }
    }
  }

  private static GameProfile resolveProfile(RomImage rom, LiftOptions opts) {
    if (opts.explicitProfile() != null) {
      return opts.explicitProfile();
    }
    if (opts.profileNamespace() != null) {
      return opts.profiles().require(opts.profileNamespace());
    }
    return opts.profiles().detect(rom);
  }

  private static void validateRomAgainstProfile(RomImage rom, GameProfile profile) {
    if (rom.sizeBytes() != profile.expectedRomSize()) {
      throw new IllegalArgumentException(
          "ROM size mismatch for profile "
              + profile.namespace()
              + ": expected "
              + profile.expectedRomSize()
              + ", got "
              + rom.sizeBytes());
    }
    if (rom.header().mapMode() != profile.mapMode() || rom.header().fastRom() != profile.fastRom()) {
      throw new IllegalArgumentException(
          "ROM map mode mismatch for profile "
              + profile.namespace()
              + ": expected "
              + profile.mapMode()
              + " (fast="
              + profile.fastRom()
              + "), got "
              + rom.header().formattedMapMode());
    }
    if (profile.expectedSha256() != null && !profile.expectedSha256().equals(rom.sha256())) {
      throw new IllegalArgumentException(
          "ROM SHA-256 mismatch for profile "
              + profile.namespace()
              + ": expected "
              + profile.expectedSha256()
              + ", got "
              + rom.sha256());
    }
  }

  private static void writeFsync(Path path, byte[] bytes) throws IOException {
    try (FileChannel ch =
        FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      ByteBuffer bb = ByteBuffer.wrap(bytes);
      while (bb.hasRemaining()) {
        ch.write(bb);
      }
      ch.force(true);
    }
  }

  private static void swapDirectory(Path stageDir, Path targetDir) throws IOException {
    Path backup = null;
    if (Files.exists(targetDir)) {
      Path parent = targetDir.getParent();
      backup =
          (parent != null ? parent : Paths.get("."))
              .resolve(".kintsugi-old-" + UUID.randomUUID());
      moveDir(targetDir, backup);
    }
    try {
      moveDir(stageDir, targetDir);
    } catch (IOException e) {
      if (backup != null && Files.exists(backup) && !Files.exists(targetDir)) {
        try {
          moveDir(backup, targetDir);
        } catch (IOException suppressed) {
          e.addSuppressed(suppressed);
        }
      }
      throw e;
    }
    if (backup != null) {
      deleteQuietly(backup);
    }
  }

  private static void moveDir(Path src, Path dst) throws IOException {
    try {
      Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(src, dst);
    }
  }

  private static boolean isEmptyDirectory(Path dir) throws IOException {
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
      return !ds.iterator().hasNext();
    }
  }

  private static void deleteQuietly(Path root) {
    if (!Files.exists(root)) {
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
      // Best-effort cleanup of temp staging/backup directory.
    }
  }

  private static final class Collector implements LiftContext {
    private final RomImage rom;
    private final GameProfile profile;
    private final Path stageDir;
    private final List<Atom> atoms = new ArrayList<>();
    private final List<Symbol> symbols = new ArrayList<>();
    private final List<Relocation> relocations = new ArrayList<>();
    private final List<Group> groups = new ArrayList<>();
    private final List<SharedBytes> sharedBytes = new ArrayList<>();
    private final Map<String, byte[]> rawBlobs = new LinkedHashMap<>();
    private final Map<String, InventoryHasher.Entry> inventory = new HashMap<>();

    Collector(RomImage rom, GameProfile profile, Path stageDir) {
      this.rom = rom;
      this.profile = profile;
      this.stageDir = stageDir;
    }

    @Override
    public RomImage rom() {
      return rom;
    }

    @Override
    public GameProfile profile() {
      return profile;
    }

    @Override
    public void writeFile(String relPosixPath, byte[] bytes) throws IOException {
      Objects.requireNonNull(bytes, "bytes");
      Path dst = ProjectPaths.resolveSafe(stageDir, relPosixPath);
      if (inventory.containsKey(relPosixPath)) {
        throw new IllegalStateException("Duplicate file emitted during lift: " + relPosixPath);
      }
      Path parent = dst.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.write(dst, bytes);
      if (!InventoryHasher.isExcluded(relPosixPath)) {
        inventory.put(relPosixPath, new InventoryHasher.Entry(bytes.length, Hashes.sha256Hex(bytes)));
      }
    }

    @Override
    public void putRawBlob(String ref, byte[] rawBytes) {
      Objects.requireNonNull(ref, "ref");
      Objects.requireNonNull(rawBytes, "rawBytes");
      byte[] prev = rawBlobs.putIfAbsent(ref, rawBytes.clone());
      if (prev != null && !RawPackStore.bytesEqual(prev, rawBytes)) {
        throw new IllegalStateException("Conflicting raw blob for ref: " + ref);
      }
    }

    @Override
    public void addAtom(Atom atom) {
      atoms.add(Objects.requireNonNull(atom, "atom"));
    }

    @Override
    public void addSymbol(Symbol symbol) {
      symbols.add(Objects.requireNonNull(symbol, "symbol"));
    }

    @Override
    public void addRelocation(Relocation relocation) {
      relocations.add(Objects.requireNonNull(relocation, "relocation"));
    }

    @Override
    public void addGroup(Group group) {
      groups.add(Objects.requireNonNull(group, "group"));
    }

    @Override
    public void addSharedBytes(SharedBytes sb) {
      sharedBytes.add(Objects.requireNonNull(sb, "sharedBytes"));
    }
  }
}
