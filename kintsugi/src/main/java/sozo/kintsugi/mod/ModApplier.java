package sozo.kintsugi.mod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.Provenance;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;

/**
 * Applies resolved {@link ModPackage}s onto a {@link ProjectFileOverlay} while tracking per-key /
 * per-pointer / per-symbol writers and failing closed with {@link ModConflict} on unordered
 * overlapping edits.
 */
public final class ModApplier {
  private static final String WHOLE_FILE_KEY = "*";
  private static final String ZERO_SHA256 =
      "0000000000000000000000000000000000000000000000000000000000000000";

  private ModApplier() {}

  public record ApplySummary(
      ProjectFileOverlay overlay,
      ModResolver.ResolvedMods resolved,
      List<String> warnings,
      List<Atom> addedAtoms) {
    /** Backward-compatible 3-argument constructor for callers with no added atoms. */
    public ApplySummary(
        ProjectFileOverlay overlay, ModResolver.ResolvedMods resolved, List<String> warnings) {
      this(overlay, resolved, warnings, Collections.emptyList());
    }

    public ApplySummary {
      warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
      addedAtoms =
          addedAtoms == null
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(addedAtoms));
    }
  }

  public static ApplySummary apply(
      Path projectDir, List<ModPackage> mods, String target, Set<String> supportedExtensions)
      throws IOException {
    Objects.requireNonNull(projectDir, "projectDir");
    ProjectFileOverlay overlay = new ProjectFileOverlay(projectDir);
    Manifest manifest =
        IrJson.manifestFromJson(JsonParser.parseObject(overlay.read(ProjectPaths.MANIFEST)));
    return apply(overlay, manifest, mods, target, supportedExtensions);
  }

  public static ApplySummary apply(
      ProjectFileOverlay overlay,
      Manifest projectManifest,
      List<ModPackage> mods,
      String target,
      Set<String> supportedExtensions)
      throws IOException {
    ModResolver.ResolvedMods resolved =
        ModResolver.resolve(mods, projectManifest, target, supportedExtensions);
    // targetPath -> (pointerOrSymbol -> lastWriterModId)
    Map<String, Map<String, String>> writers = new LinkedHashMap<>();
    List<ModConflict> conflicts = new ArrayList<>();
    List<String> warnings = new ArrayList<>();

    boolean hasAnyAddedAtoms = false;
    for (ModPackage mod : resolved.ordered()) {
      if (!mod.manifest().addAtoms().isEmpty()) {
        hasAnyAddedAtoms = true;
        break;
      }
    }
    Provenance baseProvenance = null;
    List<Symbol> baseSymbols = null;
    List<Relocation> baseRelocations = null;
    Set<String> baseAtomIds = Collections.emptySet();
    Set<String> baseSymbolIds = Collections.emptySet();
    Map<String, Atom> addedAtomsById = new LinkedHashMap<>();
    Map<String, String> addedAtomOwner = new LinkedHashMap<>();
    Map<String, List<Symbol>> addedSymbolsByAtom = new LinkedHashMap<>();
    Map<String, List<Relocation>> addedRelocsByAtom = new LinkedHashMap<>();
    Map<String, String> addedSymbolOwner = new HashMap<>();
    Map<String, String> addedSymbolAtom = new HashMap<>();
    if (hasAnyAddedAtoms) {
      baseProvenance =
          IrJson.provenanceFromJson(readRequiredMetadataObject(overlay, ProjectPaths.PROVENANCE));
      baseSymbols =
          IrJson.symbolsFromJson(readRequiredMetadataObject(overlay, ProjectPaths.SYMBOLS));
      baseRelocations =
          IrJson.relocationsFromJson(readRequiredMetadataObject(overlay, ProjectPaths.RELOCATIONS));
      baseAtomIds = new HashSet<>(baseProvenance.atoms().size() * 2 + 1);
      for (Atom a : baseProvenance.atoms()) {
        baseAtomIds.add(a.id());
      }
      baseSymbolIds = new HashSet<>(baseSymbols.size() * 2 + 1);
      for (Symbol s : baseSymbols) {
        baseSymbolIds.add(s.id());
      }
    }

    for (ModPackage mod : resolved.ordered()) {
      String modId = mod.manifest().id();
      for (ModManifest.PatchEntry entry : mod.manifest().patches()) {
        String targetPath = entry.target();
        if (isCoreMetadataPath(targetPath)) {
          throw new ModException(
              "Mod " + modId + " cannot directly patch core metadata file: " + targetPath);
        }
        byte[] patchBytes = mod.readFile(entry.file());
        Set<String> touched;
        switch (entry.kind()) {
          case JSON_PATCH -> {
            JsonValue base = JsonParser.parse(overlay.read(targetPath));
            JsonPatcher.ApplyResult res =
                JsonPatcher.applyRfc6902(base, JsonParser.parse(patchBytes).asArray());
            overlay.write(targetPath, JsonCanonical.formatBytes(res.value()));
            touched = res.touchedPointers();
            warnings.addAll(res.warnings());
          }
          case JSON_MERGE -> {
            JsonValue base = JsonParser.parse(overlay.read(targetPath));
            JsonPatcher.ApplyResult res =
                JsonPatcher.applyRfc7396(base, JsonParser.parse(patchBytes));
            overlay.write(targetPath, JsonCanonical.formatBytes(res.value()));
            touched = res.touchedPointers();
            warnings.addAll(res.warnings());
          }
          case RECORD_PATCH -> {
            JsonObject base = JsonParser.parseObject(overlay.read(targetPath));
            JsonPatcher.ApplyResult res =
                JsonPatcher.applyRecordPatch(base, JsonParser.parseObject(patchBytes));
            overlay.write(targetPath, JsonCanonical.formatBytes(res.value()));
            touched = res.touchedPointers();
            warnings.addAll(res.warnings());
          }
          case REPLACE_FILE -> {
            overlay.write(targetPath, patchBytes);
            touched = Collections.singleton(WHOLE_FILE_KEY);
          }
          case KASM_OVERRIDE -> {
            String baseText =
                overlay.exists(targetPath)
                    ? new String(overlay.read(targetPath), StandardCharsets.UTF_8)
                    : "";
            String patchText = new String(patchBytes, StandardCharsets.UTF_8);
            KasmMergeResult merged = mergeKasmBlocks(baseText, patchText);
            overlay.write(targetPath, merged.text.getBytes(StandardCharsets.UTF_8));
            touched = merged.symbols;
          }
          default -> throw new IllegalStateException("Unhandled patch kind: " + entry.kind());
        }

        recordWritesAndCheckConflicts(writers, targetPath, touched, modId, resolved, conflicts);
      }

      for (ModManifest.AddedAtom entry : mod.manifest().addAtoms()) {
        applyAddedAtom(
            mod,
            entry,
            overlay,
            writers,
            resolved,
            conflicts,
            baseAtomIds,
            baseSymbolIds,
            addedAtomsById,
            addedAtomOwner,
            addedSymbolsByAtom,
            addedRelocsByAtom,
            addedSymbolOwner,
            addedSymbolAtom);
      }
    }

    if (!conflicts.isEmpty()) {
      throw new ModException(
          "Detected " + conflicts.size() + " unordered mod conflict(s): " + conflicts.get(0),
          conflicts);
    }

    List<Atom> addedAtoms = Collections.emptyList();
    if (!addedAtomsById.isEmpty()) {
      addedAtoms = new ArrayList<>(addedAtomsById.values());
      List<Atom> mergedAtoms =
          new ArrayList<>(baseProvenance.atoms().size() + addedAtoms.size());
      mergedAtoms.addAll(baseProvenance.atoms());
      mergedAtoms.addAll(addedAtoms);
      overlay.write(
          ProjectPaths.PROVENANCE,
          JsonCanonical.formatBytes(
              IrJson.toJson(
                  new Provenance(
                      mergedAtoms, baseProvenance.groups(), baseProvenance.sharedBytes()))));

      List<Symbol> mergedSymbols = new ArrayList<>(baseSymbols.size() + addedAtoms.size());
      mergedSymbols.addAll(baseSymbols);
      for (List<Symbol> syms : addedSymbolsByAtom.values()) {
        mergedSymbols.addAll(syms);
      }
      overlay.write(
          ProjectPaths.SYMBOLS, JsonCanonical.formatBytes(IrJson.symbolsToJson(mergedSymbols)));

      List<Relocation> mergedRelocs = new ArrayList<>(baseRelocations.size() + addedAtoms.size());
      mergedRelocs.addAll(baseRelocations);
      for (List<Relocation> rels : addedRelocsByAtom.values()) {
        mergedRelocs.addAll(rels);
      }
      overlay.write(
          ProjectPaths.RELOCATIONS,
          JsonCanonical.formatBytes(IrJson.relocationsToJson(mergedRelocs)));
    }
    return new ApplySummary(overlay, resolved, warnings, addedAtoms);
  }

  static boolean isCoreMetadataPath(String path) {
    return ProjectPaths.MANIFEST.equals(path)
        || ProjectPaths.PROVENANCE.equals(path)
        || ProjectPaths.SYMBOLS.equals(path)
        || ProjectPaths.RELOCATIONS.equals(path);
  }

  private static JsonObject readRequiredMetadataObject(ProjectFileOverlay overlay, String path)
      throws IOException {
    if (!overlay.exists(path)) {
      throw new ModException("Project missing required metadata file for add_atoms: " + path);
    }
    return JsonParser.parseObject(overlay.read(path));
  }

  private static void applyAddedAtom(
      ModPackage mod,
      ModManifest.AddedAtom entry,
      ProjectFileOverlay overlay,
      Map<String, Map<String, String>> writers,
      ModResolver.ResolvedMods resolved,
      List<ModConflict> conflicts,
      Set<String> baseAtomIds,
      Set<String> baseSymbolIds,
      Map<String, Atom> addedAtomsById,
      Map<String, String> addedAtomOwner,
      Map<String, List<Symbol>> addedSymbolsByAtom,
      Map<String, List<Relocation>> addedRelocsByAtom,
      Map<String, String> addedSymbolOwner,
      Map<String, String> addedSymbolAtom)
      throws IOException {
    String modId = mod.manifest().id();
    String atomId = entry.id();
    String contentRef = entry.contentRef();
    ModLoader.validateRelativeFileName(contentRef);
    if (isCoreMetadataPath(contentRef)) {
      throw new ModException(
          "Mod "
              + modId
              + " add_atoms entry '"
              + atomId
              + "' cannot target core metadata file: "
              + contentRef);
    }
    if (entry.file() != null) {
      ModLoader.validateRelativeFileName(entry.file());
    }

    if (baseAtomIds.contains(atomId)) {
      throw new ModException(
          "Mod " + modId + " cannot add atom duplicating existing project atom: " + atomId);
    }

    String prevAtomMod = addedAtomOwner.get(atomId);
    boolean replacingAddedAtom = false;
    if (prevAtomMod != null) {
      if (prevAtomMod.equals(modId)) {
        throw new ModException("Mod " + modId + " declares duplicate add_atoms id: " + atomId);
      }
      if (!resolved.isOrderedBefore(prevAtomMod, modId)) {
        conflicts.add(
            new ModConflict(
                prevAtomMod,
                modId,
                ProjectPaths.PROVENANCE,
                "atom:" + atomId,
                "Unordered duplicate added atom with " + prevAtomMod));
        return;
      }
      replacingAddedAtom = true;
    }

    List<Symbol> effSyms = entry.effectiveSymbols();
    Set<String> seenInEntry = new HashSet<>(effSyms.size() * 2 + 1);
    boolean symConflict = false;
    for (Symbol sym : effSyms) {
      String symId = sym.id();
      if (!seenInEntry.add(symId)) {
        throw new ModException(
            "Mod "
                + modId
                + " add_atoms entry '"
                + atomId
                + "' declares duplicate symbol: "
                + symId);
      }
      if (baseSymbolIds.contains(symId)) {
        throw new ModException(
            "Mod "
                + modId
                + " add_atoms entry '"
                + atomId
                + "' declares symbol duplicating existing project symbol: "
                + symId);
      }
      String prevSymMod = addedSymbolOwner.get(symId);
      String prevSymAtom = addedSymbolAtom.get(symId);
      if (prevSymMod != null && !(replacingAddedAtom && atomId.equals(prevSymAtom))) {
        if (prevSymMod.equals(modId)) {
          throw new ModException(
              "Mod " + modId + " declares duplicate add_atoms symbol: " + symId);
        }
        if (!resolved.isOrderedBefore(prevSymMod, modId)) {
          conflicts.add(
              new ModConflict(
                  prevSymMod,
                  modId,
                  ProjectPaths.SYMBOLS,
                  "symbol:" + symId,
                  "Unordered duplicate added symbol with " + prevSymMod));
          symConflict = true;
        }
      }
    }

    if (entry.file() != null) {
      byte[] data = mod.readFile(entry.file());
      if ("opaque".equals(entry.codec()) && data.length == 0) {
        throw new ModException(
            "Mod " + modId + " add_atoms entry '" + atomId + "' opaque payload must be non-empty");
      }
      Map<String, String> existingWriters = writers.get(contentRef);
      if (overlay.exists(contentRef)
          && (existingWriters == null || !existingWriters.containsKey(WHOLE_FILE_KEY))) {
        throw new ModException(
            "Mod "
                + modId
                + " add_atoms entry '"
                + atomId
                + "' cannot overwrite existing project file: "
                + contentRef);
      }
      recordWritesAndCheckConflicts(
          writers, contentRef, Collections.singleton(WHOLE_FILE_KEY), modId, resolved, conflicts);
      overlay.write(contentRef, data);
    } else if (!overlay.exists(contentRef)) {
      throw new ModException(
          "Mod "
              + modId
              + " add_atoms entry '"
              + atomId
              + "' references missing content_ref: "
              + contentRef);
    }

    if (symConflict) {
      return;
    }

    if (replacingAddedAtom) {
      List<Symbol> oldSyms = addedSymbolsByAtom.remove(atomId);
      if (oldSyms != null) {
        for (Symbol old : oldSyms) {
          addedSymbolOwner.remove(old.id());
          addedSymbolAtom.remove(old.id());
        }
      }
      addedRelocsByAtom.remove(atomId);
    }

    for (Symbol sym : effSyms) {
      String prevSymAtom = addedSymbolAtom.get(sym.id());
      if (prevSymAtom != null) {
        List<Symbol> prevList = addedSymbolsByAtom.get(prevSymAtom);
        if (prevList != null) {
          prevList.removeIf(s -> s.id().equals(sym.id()));
        }
      }
      addedSymbolOwner.put(sym.id(), modId);
      addedSymbolAtom.put(sym.id(), atomId);
    }

    Atom atom =
        Atom.builder(atomId, entry.kind())
            .contentRef(contentRef)
            .codec(entry.codec())
            .codecParams(entry.codecParams())
            .singleSpan(new Span(0, 0, sentinelBusAddr(entry.busView())))
            .origRawSha256(ZERO_SHA256)
            .origDecodedSha256(ZERO_SHA256)
            .rawBlobRef(null)
            .pinned(false)
            .relocatable(Relocatability.TRUE)
            .allowedPools(entry.pools())
            .alignment(entry.alignment())
            .crossing(entry.crossing())
            .sramReferenced(false)
            .build();
    addedAtomsById.put(atomId, atom);
    addedAtomOwner.put(atomId, modId);
    addedSymbolsByAtom.put(atomId, new ArrayList<>(effSyms));
    addedRelocsByAtom.put(atomId, new ArrayList<>(entry.relocations()));
  }

  private static String sentinelBusAddr(BusView busView) {
    return switch (busView) {
      case FAST_HI -> BusView.FAST_HI.formatBusAddr(0x008000);
      case HIROM_FULL -> BusView.HIROM_FULL.formatBusAddr(0);
      case EX_SLOW -> BusView.EX_SLOW.formatBusAddr(0x400000);
      case LOROM_FAST -> BusView.LOROM_FAST.formatBusAddr(0);
      case LOROM_SLOW -> BusView.LOROM_SLOW.formatBusAddr(0);
    };
  }

  private static void recordWritesAndCheckConflicts(
      Map<String, Map<String, String>> writers,
      String targetPath,
      Set<String> touched,
      String modId,
      ModResolver.ResolvedMods resolved,
      List<ModConflict> conflicts) {
    Map<String, String> byKey = writers.computeIfAbsent(targetPath, k -> new LinkedHashMap<>());
    for (String key : touched) {
      // Check whole-file writer vs specific key, specific key vs whole-file, or exact/prefix key.
      for (Map.Entry<String, String> existing : byKey.entrySet()) {
        String prevKey = existing.getKey();
        String prevMod = existing.getValue();
        if (prevMod.equals(modId)) {
          continue;
        }
        if (keysOverlap(prevKey, key) && !resolved.isOrderedBefore(prevMod, modId)) {
          conflicts.add(
              new ModConflict(
                  prevMod,
                  modId,
                  targetPath,
                  key,
                  "Unordered overlap with " + prevMod + " (" + prevKey + ")"));
        }
      }
      byKey.put(key, modId);
    }
  }

  private static boolean keysOverlap(String a, String b) {
    if (WHOLE_FILE_KEY.equals(a) || WHOLE_FILE_KEY.equals(b) || a.equals(b)) {
      return true;
    }
    if (a.isEmpty() || b.isEmpty()) {
      return true;
    }
    return a.startsWith(b + "/") || b.startsWith(a + "/");
  }

  record KasmBlock(String symbol, int start, int end, String text) {}

  record KasmMergeResult(String text, Set<String> symbols) {}

  static KasmMergeResult mergeKasmBlocks(String baseText, String patchText) {
    List<KasmBlock> patchBlocks = scanKasmBlocks(patchText);
    if (patchBlocks.isEmpty()) {
      throw new ModException("kasm_override file contains no named top-level blocks");
    }
    Map<String, KasmBlock> patchBySym = new LinkedHashMap<>();
    Set<String> syms = new LinkedHashSet<>();
    for (KasmBlock b : patchBlocks) {
      patchBySym.put(b.symbol(), b);
      syms.add("kasm:" + b.symbol());
    }

    List<KasmBlock> baseBlocks = scanKasmBlocks(baseText);
    StringBuilder out = new StringBuilder(baseText.length() + patchText.length());
    Set<String> replaced = new LinkedHashSet<>();
    int cursor = 0;
    for (KasmBlock bb : baseBlocks) {
      KasmBlock replacement = patchBySym.get(bb.symbol());
      if (replacement != null) {
        out.append(baseText, cursor, bb.start());
        out.append(replacement.text());
        cursor = bb.end();
        replaced.add(bb.symbol());
      }
    }
    out.append(baseText, cursor, baseText.length());

    for (KasmBlock pb : patchBlocks) {
      if (!replaced.contains(pb.symbol())) {
        if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
          out.append('\n');
        }
        out.append('\n').append(pb.text()).append('\n');
      }
    }
    return new KasmMergeResult(out.toString(), syms);
  }

  static List<KasmBlock> scanKasmBlocks(String text) {
    List<KasmBlock> blocks = new ArrayList<>();
    int n = text.length();
    int i = 0;
    while (i < n) {
      int lineStart = i;
      int lineEnd = text.indexOf('\n', i);
      if (lineEnd < 0) {
        lineEnd = n;
      }
      String line = text.substring(lineStart, lineEnd);
      String trimmed = stripLineComment(line).trim();
      String symbol = parseBlockHeaderSymbol(trimmed);
      if (symbol != null) {
        int bracePos = findOpeningBrace(text, lineStart, lineEnd);
        if (bracePos < 0) {
          throw new ModException("kasm block missing opening '{': " + symbol);
        }
        int closePos = findMatchingBrace(text, bracePos);
        if (closePos < 0) {
          throw new ModException("kasm block missing closing '}': " + symbol);
        }
        blocks.add(
            new KasmBlock(symbol, lineStart, closePos + 1, text.substring(lineStart, closePos + 1)));
        i = closePos + 1;
        while (i < n && (text.charAt(i) == ' ' || text.charAt(i) == '\t' || text.charAt(i) == '\r')) {
          i++;
        }
        if (i < n && text.charAt(i) == '\n') {
          i++;
        }
      } else {
        i = lineEnd < n ? lineEnd + 1 : n;
      }
    }
    return blocks;
  }

  private static String parseBlockHeaderSymbol(String trimmed) {
    if (trimmed.isEmpty() || !trimmed.endsWith("{")) {
      return null;
    }
    int sp = 0;
    while (sp < trimmed.length() && trimmed.charAt(sp) != ' ' && trimmed.charAt(sp) != '\t') {
      sp++;
    }
    if (sp == 0 || sp >= trimmed.length()) {
      return null;
    }
    String kw = trimmed.substring(0, sp);
    if (!("entity".equals(kw)
        || "aux".equals(kw)
        || "proc".equals(kw)
        || "data".equals(kw)
        || "raw".equals(kw))) {
      return null;
    }
    String rest = trimmed.substring(sp + 1).trim();
    int end = 0;
    while (end < rest.length()) {
      char c = rest.charAt(end);
      if (c == ' ' || c == '\t' || c == '{') {
        break;
      }
      end++;
    }
    return end > 0 ? rest.substring(0, end) : null;
  }

  private static String stripLineComment(String line) {
    boolean inStr = false;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == '"' && (i == 0 || line.charAt(i - 1) != '\\')) {
        inStr = !inStr;
      } else if (c == ';' && !inStr) {
        return line.substring(0, i);
      }
    }
    return line;
  }

  private static int findOpeningBrace(String text, int start, int end) {
    boolean inStr = false;
    for (int i = start; i < end; i++) {
      char c = text.charAt(i);
      if (c == '"' && (i == start || text.charAt(i - 1) != '\\')) {
        inStr = !inStr;
      } else if (!inStr && c == ';') {
        return -1;
      } else if (!inStr && c == '{') {
        return i;
      }
    }
    return -1;
  }

  private static int findMatchingBrace(String text, int openPos) {
    int depth = 0;
    boolean inStr = false;
    boolean inComment = false;
    for (int i = openPos; i < text.length(); i++) {
      char c = text.charAt(i);
      if (inComment) {
        if (c == '\n') {
          inComment = false;
        }
        continue;
      }
      if (c == '"' && (i == openPos || text.charAt(i - 1) != '\\')) {
        inStr = !inStr;
      } else if (!inStr) {
        if (c == ';') {
          inComment = true;
        } else if (c == '{') {
          depth++;
        } else if (c == '}') {
          depth--;
          if (depth == 0) {
            return i;
          }
        }
      }
    }
    return -1;
  }
}
