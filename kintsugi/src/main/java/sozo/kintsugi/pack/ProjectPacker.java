package sozo.kintsugi.pack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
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
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.mod.ModApplier;
import sozo.kintsugi.mod.ModLoader;
import sozo.kintsugi.mod.ModManifest;
import sozo.kintsugi.mod.ModPackage;
import sozo.kintsugi.mod.ProjectFileOverlay;
import sozo.kintsugi.pack.link.LinkAtom;
import sozo.kintsugi.pack.link.LinkCoverage;
import sozo.kintsugi.pack.link.LinkInput;
import sozo.kintsugi.pack.link.LinkOptions;
import sozo.kintsugi.pack.link.LinkResult;
import sozo.kintsugi.pack.link.PlacedAtom;
import sozo.kintsugi.pack.link.RomLinker;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.MemoryPool;
import sozo.kintsugi.profile.PackContext;
import sozo.kintsugi.profile.RegionCodec;
import sozo.kintsugi.profile.RegionDef;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;

/**
 * Rebuilds a headerless SNES ROM image from a Lifted Format v0 project directory.
 *
 * <p>Implements the multi-stage pack pipeline:
 *
 * <ol>
 *   <li>Load and validate {@code manifest.json}, {@code provenance.json}, {@code symbols.json}, and
 *       {@code relocations.json}, then apply any requested IR mods ({@code --mod}) onto a
 *       copy-on-write {@link ProjectFileOverlay} (never mutating the project directory on disk).
 *   <li>Dirty-check and encode (or pass through verbatim from {@code .kintsugi/raw.pack} / {@code
 *       --base-rom}), verifying clean injective pre-relocation {@code sha256 == orig_raw_sha256}
 *       before linking.
 *   <li>Delegate whole-ROM placement, {@code shared_bytes} handling, optional {@code --expand 4M},
 *       relocation patching, opt-in {@code BranchRelaxer}, checksum updates, and {@code .sym}/{@code
 *       .map} generation to {@link RomLinker}.
 * </ol>
 */
public final class ProjectPacker {
  private ProjectPacker() {}

  /** In-memory packed ROM output used by {@link #packToBytes} and {@link ProjectVerifier}. */
  public record PackedImage(
      byte[] bytes,
      Manifest manifest,
      String sha256,
      int checksum,
      boolean checksumValid,
      boolean allClean,
      boolean identityMatch,
      boolean expanded,
      String symText,
      String mapText,
      String activeModsHash,
      List<String> warnings,
      List<PlacedAtom> placedAtoms,
      LinkCoverage coverage) {
    public PackedImage {
      warnings =
          warnings == null || warnings.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(warnings));
      placedAtoms =
          placedAtoms == null || placedAtoms.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(placedAtoms));
    }

    /** Backward-compatible 13-argument constructor (no coverage report). */
    public PackedImage(
        byte[] bytes,
        Manifest manifest,
        String sha256,
        int checksum,
        boolean checksumValid,
        boolean allClean,
        boolean identityMatch,
        boolean expanded,
        String symText,
        String mapText,
        String activeModsHash,
        List<String> warnings,
        List<PlacedAtom> placedAtoms) {
      this(
          bytes,
          manifest,
          sha256,
          checksum,
          checksumValid,
          allClean,
          identityMatch,
          expanded,
          symText,
          mapText,
          activeModsHash,
          warnings,
          placedAtoms,
          null);
    }

    /** Backward-compatible 7-argument constructor. */
    public PackedImage(
        byte[] bytes,
        Manifest manifest,
        String sha256,
        int checksum,
        boolean checksumValid,
        boolean allClean,
        boolean identityMatch) {
      this(
          bytes,
          manifest,
          sha256,
          checksum,
          checksumValid,
          allClean,
          identityMatch,
          false,
          "",
          "",
          null,
          Collections.emptyList(),
          Collections.emptyList());
    }
  }

  public static PackResult pack(Path projectDir, Path outputRom, PackOptions options)
      throws IOException {
    Objects.requireNonNull(outputRom, "outputRom");
    PackOptions opts = options != null ? options : PackOptions.defaults();
    PackedImage img = packToBytes(projectDir, opts);
    Path absOut = outputRom.toAbsolutePath().normalize();
    RomChecksumUtil.writeAtomically(absOut, img.bytes());

    Path symFile = null;
    Path mapFile = null;
    if (opts.emitSymMap()) {
      symFile = siblingSidecarPath(absOut, ".sym");
      mapFile = siblingSidecarPath(absOut, ".map");
      RomChecksumUtil.writeAtomically(symFile, img.symText().getBytes(StandardCharsets.UTF_8));
      RomChecksumUtil.writeAtomically(mapFile, img.mapText().getBytes(StandardCharsets.UTF_8));
    }
    return new PackResult(
        absOut,
        img.bytes().length,
        img.sha256(),
        img.checksum(),
        img.checksumValid(),
        img.allClean(),
        img.identityMatch(),
        img.expanded(),
        symFile,
        mapFile,
        img.activeModsHash(),
        img.warnings(),
        img.coverage());
  }

  /** Computes the sibling {@code .sym} or {@code .map} path next to {@code outputRom}. */
  public static Path siblingSidecarPath(Path outputRom, String suffix) {
    Path abs = Objects.requireNonNull(outputRom, "outputRom").toAbsolutePath().normalize();
    String name = abs.getFileName().toString();
    String lower = name.toLowerCase(Locale.ROOT);
    String stem =
        (lower.endsWith(".sfc") || lower.endsWith(".smc") || lower.endsWith(".bin"))
            ? name.substring(0, name.length() - 4)
            : name;
    return abs.resolveSibling(stem + suffix);
  }

  /** Packs {@code projectDir} into an in-memory headerless ROM byte array. */
  public static PackedImage packToBytes(Path projectDir, PackOptions options) throws IOException {
    Objects.requireNonNull(projectDir, "projectDir");
    PackOptions opts = options != null ? options : PackOptions.defaults();
    Path absDir = projectDir.toAbsolutePath().normalize();
    if (!Files.isDirectory(absDir) || Files.isSymbolicLink(absDir)) {
      throw new IOException("Project directory not found (or is a symlink): " + absDir);
    }

    ProjectFileOverlay overlay = new ProjectFileOverlay(absDir);

    // Stage 1: Load & validate manifest, provenance, symbols, relocations.
    Manifest manifest = IrJson.manifestFromJson(readJsonObject(overlay, ProjectPaths.MANIFEST));
    if (!Manifest.FORMAT_V0.equals(manifest.format())
        || manifest.schemaVersion() != Manifest.SCHEMA_VERSION_V0) {
      throw new IllegalStateException(
          "Unsupported manifest format: " + manifest.format() + " v" + manifest.schemaVersion());
    }
    Set<String> supportedExt = opts.supportedExtensions();
    for (String req : manifest.extensionsRequired()) {
      if (!supportedExt.contains(req)) {
        throw new UnsupportedOperationException("Unsupported required extension: " + req);
      }
    }

    Provenance provenance =
        IrJson.provenanceFromJson(readJsonObject(overlay, ProjectPaths.PROVENANCE));
    List<Symbol> symbols = IrJson.symbolsFromJson(readJsonObject(overlay, ProjectPaths.SYMBOLS));
    List<Relocation> staticRelocations =
        IrJson.relocationsFromJson(readJsonObject(overlay, ProjectPaths.RELOCATIONS));

    // Apply optional IR mod stack / packages onto the copy-on-write overlay.
    List<String> warnings = new ArrayList<>();
    String activeModsHash = null;
    if (opts.modStack() != null || !opts.mods().isEmpty()) {
      List<ModPackage> loadedMods = new ArrayList<>(opts.mods().size());
      if (opts.modStack() != null) {
        opts.modStack().validateAgainst(manifest);
        loadedMods.addAll(opts.modStack().loadMods(opts.modContentPolicy()));
      }
      for (Path modPath : opts.mods()) {
        loadedMods.add(ModLoader.load(modPath, opts.modContentPolicy()));
      }
      ModApplier.ApplySummary applied =
          ModApplier.apply(overlay, manifest, loadedMods, ModManifest.TARGET_ROM, supportedExt);
      activeModsHash = applied.resolved().activeModsHash();
      warnings.addAll(applied.warnings());
      if (!applied.addedAtoms().isEmpty()) {
        provenance = IrJson.provenanceFromJson(readJsonObject(overlay, ProjectPaths.PROVENANCE));
        symbols = IrJson.symbolsFromJson(readJsonObject(overlay, ProjectPaths.SYMBOLS));
        staticRelocations =
            IrJson.relocationsFromJson(readJsonObject(overlay, ProjectPaths.RELOCATIONS));
      }
    }

    GameProfile registeredProfile = resolveProfile(manifest, opts);
    GameProfile effectiveProfile =
        registeredProfile != null ? registeredProfile : buildFallbackProfile(manifest);
    CodecRegistry codecs = opts.codecs();

    RomImage baseRom = null;
    if (opts.baseRom() != null) {
      baseRom = RomImage.load(opts.baseRom());
      if (!baseRom.sha256().equals(manifest.baseRomSha256())) {
        throw new IllegalArgumentException(
            "Base ROM SHA-256 mismatch: expected "
                + manifest.baseRomSha256()
                + ", got "
                + baseRom.sha256());
      }
    }

    RawPackStore rawPack = null;
    if (manifest.rawCache() != null) {
      Path rawPackPath = ProjectPaths.resolveSafe(absDir, manifest.rawCache());
      if (Files.exists(rawPackPath)) {
        ProjectPaths.checkNoSymlinkEscape(absDir, rawPackPath);
        rawPack = RawPackStore.open(rawPackPath);
      }
    }

    Map<String, List<Relocation>> staticRelocsByAtom = new HashMap<>();
    for (Relocation r : staticRelocations) {
      staticRelocsByAtom.computeIfAbsent(r.atomId(), k -> new ArrayList<>()).add(r);
    }

    Set<String> reclaimableRegionIds = new HashSet<>();
    for (RegionDef r : effectiveProfile.regions()) {
      if (r.reclaimable()) {
        reclaimableRegionIds.add(r.id());
      }
    }

    List<Symbol> workingSymbols = new ArrayList<>(symbols);
    Map<String, Integer> symbolIdxById = new HashMap<>(symbols.size() * 2 + 1);
    for (int i = 0; i < workingSymbols.size(); i++) {
      symbolIdxById.put(workingSymbols.get(i).id(), i);
    }

    try {
      ContextImpl ctx =
          new ContextImpl(
              overlay,
              manifest,
              provenance,
              registeredProfile,
              symbols,
              staticRelocations,
              rawPack,
              baseRom,
              opts);

      // Stage 2: Dirty-check, encode/passthrough, verify clean injective SHA-256 pre-relocation.
      List<Atom> atoms = new ArrayList<>(provenance.atoms());
      List<LinkAtom> linkAtoms = new ArrayList<>(atoms.size());

      for (Atom atom : atoms) {
        RegionCodec codec = codecs.require(atom.codec());
        String currentDecodedSha = codec.canonicalDecodedSha256(atom, ctx);
        boolean isClean = currentDecodedSha.equals(atom.origDecodedSha256());
        ctx.beginAtom();

        byte[] encoded;
        boolean usedEncode;
        boolean atomClean = isClean;
        if (isClean && !codec.isInjective() && !opts.recompressAll()) {
          encoded = ctx.resolveOriginalRawBytes(atom);
          usedEncode = false;
        } else {
          encoded = codec.encode(atom, ctx);
          usedEncode = true;
          String reencSha = Hashes.sha256Hex(encoded);
          if (isClean && codec.isInjective()) {
            if (!reencSha.equals(atom.origRawSha256())) {
              throw new IllegalStateException(
                  "Clean injective atom failed byte-exact re-encode: "
                      + atom.id()
                      + " (expected "
                      + atom.origRawSha256()
                      + ", got "
                      + reencSha
                      + ")");
            }
          } else if (!reencSha.equals(atom.origRawSha256())) {
            atomClean = false;
          }
        }

        List<Relocation> emitted = ctx.drainEmittedRelocations();
        List<Relocation> staticRels = staticRelocsByAtom.get(atom.id());
        List<Relocation> atomRelocs;
        if (usedEncode && (!emitted.isEmpty() || codec.emitsRelocationsOnEncode())) {
          atomRelocs = emitted;
        } else if (usedEncode && staticRels != null && !staticRels.isEmpty()) {
          if (atom.totalOrigLength() > 0 && encoded.length != atom.totalOrigLength()) {
            throw new IllegalStateException(
                "Re-encoded atom "
                    + atom.id()
                    + " (codec "
                    + codec.id()
                    + ") changed length ("
                    + atom.totalOrigLength()
                    + " -> "
                    + encoded.length
                    + ") without regenerating its "
                    + staticRels.size()
                    + " static relocation(s)");
          }
          atomRelocs = staticRels;
        } else {
          atomRelocs = staticRels != null ? staticRels : Collections.emptyList();
        }

        boolean isReclaimablePad =
            isClean
                && atomClean
                && reclaimableRegionIds.contains(atom.id())
                && "opaque".equals(atom.codec())
                && "PADDING".equals(atom.kind());

        linkAtoms.add(new LinkAtom(atom, encoded, atomClean, isReclaimablePad, atomRelocs));
      }

      List<Symbol> effectiveSymbols =
          augmentRelocationTargetAliases(
              workingSymbols, symbolIdxById, linkAtoms, atoms, registeredProfile);

      // Stages 3-6: Whole-ROM link, relocation, optional expansion, header/checksum, .sym/.map.
      boolean emitRats = opts.emitRatsTags() || manifest.emitRatsTags();
      LinkOptions.Builder linkOptsBuilder =
          LinkOptions.builder()
              .expandTierId(opts.expand())
              .allowBreakSrmCompat(opts.breakSrmCompat())
              .emitRatsTags(emitRats)
              .relaxBranches(opts.relaxBranches())
              .compact(opts.compact())
              .compactPools(opts.compactPools())
              .defaultFillByte(effectiveProfile.defaultFill())
              .shuffleSeed(opts.shuffleSeed());
      if (opts.shuffleSeed() != null) {
        linkOptsBuilder.randomPad(opts.padMin(), opts.padMax());
      }
      LinkOptions linkOpts = linkOptsBuilder.build();
      Map<String, String> pinReasons = buildPinReasons(atoms, reclaimableRegionIds);

      LinkResult linked =
          RomLinker.link(
              new LinkInput(
                  effectiveProfile,
                  manifest.baseRomSha256(),
                  linkAtoms,
                  provenance.groups(),
                  provenance.sharedBytes(),
                  effectiveSymbols,
                  linkOpts,
                  pinReasons));

      warnings.addAll(linked.warnings());

      if (linked.allClean() && !linked.identityMatch()) {
        throw new IllegalStateException(
            "All atoms were clean, but packed ROM SHA-256 diverged: expected "
                + manifest.baseRomSha256()
                + ", got "
                + linked.sha256());
      }
      if (opts.verify() && !linked.allClean() && !linked.checksumValid()) {
        throw new IllegalStateException("Packed ROM failed checksum verification");
      }

      byte[] outBytes = linked.romBytes();
      int computedChecksum = RomImage.computeChecksum(outBytes);
      return new PackedImage(
          outBytes,
          manifest,
          linked.sha256(),
          computedChecksum,
          linked.checksumValid(),
          linked.allClean(),
          linked.identityMatch(),
          linked.expanded(),
          linked.symText(),
          linked.mapText(),
          activeModsHash,
          warnings,
          linked.placedAtoms(),
          linked.coverage());
    } finally {
      if (rawPack != null) {
        rawPack.close();
      }
    }
  }

  private static JsonObject readJsonObject(ProjectFileOverlay overlay, String relPath)
      throws IOException {
    return JsonParser.parseObject(overlay.read(relPath));
  }

  private static List<Symbol> augmentRelocationTargetAliases(
      List<Symbol> baseSymbols,
      Map<String, Integer> symbolIdxById,
      List<LinkAtom> linkAtoms,
      List<Atom> atoms,
      GameProfile profile) {
    Map<String, Atom> atomById = null;
    Map<String, RegionDef> regionById = null;
    Map<Integer, Atom> atomByStartOffset = null;
    Map<String, Symbol> added = null;

    for (LinkAtom la : linkAtoms) {
      for (Relocation rel : la.relocations()) {
        String target = rel.targetSymbol();
        if (target == null
            || symbolIdxById.containsKey(target)
            || (added != null && added.containsKey(target))) {
          continue;
        }
        if (atomById == null) {
          atomById = new HashMap<>(atoms.size() * 2 + 1);
          atomByStartOffset = new HashMap<>(atoms.size() * 2 + 1);
          for (Atom a : atoms) {
            atomById.put(a.id(), a);
            if (a.totalOrigLength() > 0) {
              atomByStartOffset.putIfAbsent(a.firstSpan().offset(), a);
            }
          }
        }
        Atom direct = atomById.get(target);
        if (direct != null) {
          if (added == null) {
            added = new LinkedHashMap<>();
          }
          added.put(target, new Symbol(target, direct.id(), 0, false));
          continue;
        }
        if (profile != null) {
          if (regionById == null) {
            regionById = new HashMap<>(profile.regions().size() * 2 + 1);
            for (RegionDef r : profile.regions()) {
              regionById.put(r.id(), r);
            }
          }
          RegionDef reg = regionById.get(target);
          if (reg != null) {
            Symbol alias = anchorAtOffset(target, reg.offset(), atomByStartOffset, atoms);
            if (alias != null) {
              if (added == null) {
                added = new LinkedHashMap<>();
              }
              added.put(target, alias);
            }
          }
        }
      }
    }
    if (added == null || added.isEmpty()) {
      return baseSymbols;
    }
    List<Symbol> merged = new ArrayList<>(baseSymbols.size() + added.size());
    merged.addAll(baseSymbols);
    merged.addAll(added.values());
    return merged;
  }

  private static Symbol anchorAtOffset(
      String symbolId, int absOff, Map<Integer, Atom> atomByStartOffset, List<Atom> atoms) {
    Atom exact = atomByStartOffset.get(absOff);
    if (exact != null) {
      return new Symbol(symbolId, exact.id(), 0, false);
    }
    for (Atom a : atoms) {
      int cursor = 0;
      for (Span s : a.spans()) {
        if (absOff >= s.offset() && absOff < s.endExclusive()) {
          return new Symbol(symbolId, a.id(), cursor + (absOff - s.offset()), false);
        }
        cursor += s.length();
      }
    }
    return null;
  }

  private static Map<String, String> buildPinReasons(
      List<Atom> atoms, Set<String> reclaimableRegionIds) {
    Map<String, String> out = new HashMap<>(atoms.size() * 2 + 1);
    for (Atom atom : atoms) {
      String id = atom.id();
      String kind = atom.kind();
      String reason;
      if ("PADDING".equals(kind)) {
        reason = reclaimableRegionIds.contains(id) ? "padding_reclaimable" : "padding_fixed";
      } else if ("HEADER".equals(kind)) {
        reason = "header_and_vectors";
      } else if ("CODE".equals(kind)) {
        reason = "core_code_unrelocated";
      } else if ("POINTER_TABLE".equals(kind) || id.startsWith("table.")) {
        reason = "pointer_table_unrelocated";
      } else if ("SCRIPT_CODE".equals(kind)
          || "SCRIPT_RAW".equals(kind)
          || "SCRIPT_TEXT".equals(kind)) {
        reason = "script_entry_refs_unrelocated";
      } else if ("GFX_TILES".equals(kind)
          || "TILEMAP".equals(kind)
          || "COMPRESSED_GFX".equals(kind)
          || "COMPRESSED_TILEMAP".equals(kind)
          || "COMPRESSED_LEVEL_DATA".equals(kind)) {
        reason = "unrelocated_static_gfx";
      } else if ("AUDIO_BRR".equals(kind)) {
        reason = "brr_walker_base_unrelocated";
      } else {
        reason = "core_data_unrelocated";
      }
      out.put(id, reason);
    }
    return out;
  }

  private static GameProfile resolveProfile(Manifest manifest, PackOptions opts) {
    if (opts.explicitProfile() != null) {
      return opts.explicitProfile();
    }
    return opts.profiles().find(manifest.namespace());
  }

  private static GameProfile buildFallbackProfile(Manifest manifest) {
    int size = manifest.baseRomSize();
    int headerOff = resolveHeaderOffset(manifest, null);
    BusView bv =
        manifest.mapMode() == MapMode.LOROM
            ? (manifest.fastRom() ? BusView.LOROM_FAST : BusView.LOROM_SLOW)
            : BusView.HIROM_FULL;
    MemoryPool pool =
        new MemoryPool(
            "base",
            0,
            size,
            Collections.singletonList(bv),
            false,
            0xFF,
            manifest.fastRom() ? "fast" : "slow",
            "base");
    return new GameProfile(
        GameProfile.FORMAT_V0,
        GameProfile.SCHEMA_VERSION_V0,
        manifest.namespace(),
        manifest.profileVersion(),
        size,
        manifest.baseRomSha256(),
        manifest.mapMode(),
        manifest.fastRom(),
        headerOff,
        0xFF,
        Collections.singletonList(pool),
        Collections.emptyList(),
        Collections.emptyList(),
        Collections.emptyList(),
        Collections.emptyList());
  }

  private static int resolveHeaderOffset(Manifest manifest, GameProfile profile) {
    if (profile != null) {
      return profile.headerOffset();
    }
    MapMode mode = manifest.mapMode();
    if (mode == MapMode.LOROM || mode == MapMode.EXLOROM || mode == MapMode.SA1) {
      return RomImage.LOROM_HEADER_OFFSET;
    }
    if (mode == MapMode.EXHIROM) {
      return RomImage.EXHIROM_HEADER_OFFSET;
    }
    return RomImage.HIROM_HEADER_OFFSET;
  }

  static Map<Integer, List<SharedBytes>> indexSharedBytes(Provenance provenance, int romSize) {
    Map<Integer, List<SharedBytes>> map = new HashMap<>();
    for (SharedBytes sb : provenance.sharedBytes()) {
      if (sb.endExclusive() > romSize) {
        throw new IllegalStateException("shared_bytes out of ROM bounds: " + sb);
      }
      for (int off = sb.fileOffset(); off < sb.endExclusive(); off++) {
        map.computeIfAbsent(off, k -> new ArrayList<>()).add(sb);
      }
    }
    return map;
  }

  static boolean isDeclaredShared(
      List<SharedBytes> list, int off, String idA, int localA, String idB, int localB) {
    if (list == null) {
      return false;
    }
    for (SharedBytes sb : list) {
      int delta = off - sb.fileOffset();
      boolean hasA = false;
      boolean hasB = false;
      for (SharedBytes.Owner o : sb.owners()) {
        if (o.atomId().equals(idA) && o.localOffset() + delta == localA) {
          hasA = true;
        }
        if (o.atomId().equals(idB) && o.localOffset() + delta == localB) {
          hasB = true;
        }
      }
      if (hasA && hasB) {
        return true;
      }
    }
    return false;
  }

  private static final class ContextImpl implements PackContext {
    private final ProjectFileOverlay overlay;
    private final Manifest manifest;
    private final Provenance provenance;
    private final GameProfile profile;
    private final List<Symbol> symbols;
    private final List<Relocation> relocations;
    private final RawPackStore rawPack;
    private final RomImage baseRom;
    private final PackOptions options;
    private final List<Relocation> currentAtomRelocations = new ArrayList<>();
    private final Map<String, Object> scratch = new HashMap<>();

    ContextImpl(
        ProjectFileOverlay overlay,
        Manifest manifest,
        Provenance provenance,
        GameProfile profile,
        List<Symbol> symbols,
        List<Relocation> relocations,
        RawPackStore rawPack,
        RomImage baseRom,
        PackOptions options) {
      this.overlay = overlay;
      this.manifest = manifest;
      this.provenance = provenance;
      this.profile = profile;
      this.symbols = symbols;
      this.relocations = relocations;
      this.rawPack = rawPack;
      this.baseRom = baseRom;
      this.options = options;
    }

    void beginAtom() {
      currentAtomRelocations.clear();
    }

    List<Relocation> drainEmittedRelocations() {
      if (currentAtomRelocations.isEmpty()) {
        return Collections.emptyList();
      }
      List<Relocation> copy = new ArrayList<>(currentAtomRelocations);
      currentAtomRelocations.clear();
      return copy;
    }

    @Override
    public Path projectDir() {
      return overlay.baseDir();
    }

    @Override
    public Manifest manifest() {
      return manifest;
    }

    @Override
    public Provenance provenance() {
      return provenance;
    }

    @Override
    public GameProfile profile() {
      return profile;
    }

    @Override
    public List<Symbol> symbols() {
      return symbols;
    }

    @Override
    public List<Relocation> relocations() {
      return relocations;
    }

    @Override
    public byte[] readFile(String relPosixPath) throws IOException {
      if (!overlay.exists(relPosixPath)) {
        throw new IOException("Missing referenced project file: " + relPosixPath);
      }
      return overlay.read(relPosixPath);
    }

    @Override
    public byte[] resolveOriginalRawBytes(Atom atom) throws IOException {
      byte[] raw = null;
      if (rawPack != null && atom.rawBlobRef() != null && rawPack.contains(atom.rawBlobRef())) {
        raw = rawPack.read(atom.rawBlobRef());
      } else if (baseRom != null) {
        raw = RawPackStore.sliceFromRom(baseRom, atom.spans());
      }
      if (raw == null) {
        throw new IllegalStateException(
            "Cannot pack clean non-injective atom \""
                + atom.id()
                + "\": neither "
                + ProjectPaths.RAW_PACK
                + " nor --base-rom is available");
      }
      String sha = Hashes.sha256Hex(raw);
      if (!sha.equals(atom.origRawSha256())) {
        throw new IllegalStateException(
            "Original raw byte SHA-256 mismatch for atom \""
                + atom.id()
                + "\": expected "
                + atom.origRawSha256()
                + ", got "
                + sha);
      }
      return raw;
    }

    @Override
    public boolean recompressAll() {
      return options.recompressAll();
    }

    @Override
    public void emitRelocation(Relocation relocation) {
      currentAtomRelocations.add(Objects.requireNonNull(relocation, "relocation"));
    }

    @Override
    public Map<String, Object> scratch() {
      return scratch;
    }
  }
}
