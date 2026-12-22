package sozo.kintsugi.mod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.json.JsonObject;

/** Parsed {@code mod.json} manifest conforming to Lifted Format v0 ({@code kintsugi-mod/0}). */
public record ModManifest(
    String schema,
    String id,
    String version,
    String namespace,
    String baseRomSha256,
    List<String> targets,
    List<String> extensionsRequired,
    List<String> loadAfter,
    List<PatchEntry> patches,
    JsonObject userFields,
    List<AddedAtom> addAtoms,
    List<ModRequirement> requires) {
  public static final String SCHEMA_V0 = "kintsugi-mod/0";
  public static final String TARGET_ANDROID = "android";
  public static final String TARGET_ROM = "rom";

  /** Supported patch application kinds for an entry in {@code mod.json#patches}. */
  public enum PatchKind {
    JSON_PATCH("json_patch"),
    JSON_MERGE("json_merge"),
    RECORD_PATCH("record_patch"),
    REPLACE_FILE("replace_file"),
    KASM_OVERRIDE("kasm_override");

    private final String wireName;

    PatchKind(String wireName) {
      this.wireName = wireName;
    }

    public String wireName() {
      return wireName;
    }

    public static PatchKind fromWireName(String name) {
      Objects.requireNonNull(name, "name");
      return switch (name) {
        case "json_patch" -> JSON_PATCH;
        case "json_merge" -> JSON_MERGE;
        case "record_patch" -> RECORD_PATCH;
        case "replace_file" -> REPLACE_FILE;
        case "kasm_override" -> KASM_OVERRIDE;
        default -> throw new IllegalArgumentException("Unknown mod patch kind: " + name);
      };
    }
  }

  /** One declared patch file targeting a project-root-relative path. */
  public record PatchEntry(PatchKind kind, String target, String file) {
    public PatchEntry {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(target, "target");
      Objects.requireNonNull(file, "file");
      if (target.isEmpty() || file.isEmpty()) {
        throw new IllegalArgumentException("PatchEntry target and file must be non-empty");
      }
    }
  }

  /** Hard dependency on another mod ID with an optional minimum semantic version floor. */
  public record ModRequirement(String id, String minVersion) {
    public ModRequirement {
      requireNonEmpty(id, "requirement id");
      if (id.trim().isEmpty()) {
        throw new IllegalArgumentException("Empty mod requirement id");
      }
      if (minVersion != null) {
        if (minVersion.trim().isEmpty()) {
          throw new IllegalArgumentException(
              "Empty min_version for required mod \"" + id + "\"");
        }
        ModResolver.parseSemVer(minVersion);
      }
    }

    /** Requires {@code id} at any version. */
    public ModRequirement(String id) {
      this(id, null);
    }
  }

  /** Backward-compatible 10-argument constructor for mods without {@code add_atoms} or {@code requires}. */
  public ModManifest(
      String schema,
      String id,
      String version,
      String namespace,
      String baseRomSha256,
      List<String> targets,
      List<String> extensionsRequired,
      List<String> loadAfter,
      List<PatchEntry> patches,
      JsonObject userFields) {
    this(
        schema,
        id,
        version,
        namespace,
        baseRomSha256,
        targets,
        extensionsRequired,
        loadAfter,
        patches,
        userFields,
        Collections.emptyList(),
        Collections.emptyList());
  }

  /** Backward-compatible 11-argument constructor for mods without {@code requires}. */
  public ModManifest(
      String schema,
      String id,
      String version,
      String namespace,
      String baseRomSha256,
      List<String> targets,
      List<String> extensionsRequired,
      List<String> loadAfter,
      List<PatchEntry> patches,
      JsonObject userFields,
      List<AddedAtom> addAtoms) {
    this(
        schema,
        id,
        version,
        namespace,
        baseRomSha256,
        targets,
        extensionsRequired,
        loadAfter,
        patches,
        userFields,
        addAtoms,
        Collections.emptyList());
  }

  /** One symbol anchored within an {@link AddedAtom} declared by a mod. */
  public record AddedSymbol(String id, int localOffset, boolean exported) {
    public AddedSymbol {
      requireNonEmpty(id, "symbol id");
      if (localOffset < 0) {
        throw new IllegalArgumentException("Negative add_atoms symbol local_offset: " + localOffset);
      }
    }

    /** Convenience constructor for an exported symbol at offset 0. */
    public static AddedSymbol exportedAtZero(String id) {
      return new AddedSymbol(id, 0, true);
    }
  }

  /** One brand-new atom declared in {@code mod.json#add_atoms} (no prior ROM slot). */
  public record AddedAtom(
      String id,
      String kind,
      String codec,
      BusView busView,
      List<String> pools,
      String contentRef,
      String file,
      JsonObject codecParams,
      List<AddedSymbol> symbols,
      List<Relocation> relocations,
      int alignment,
      CrossingPolicy crossing) {
    public AddedAtom {
      requireNonEmpty(id, "add_atoms id");
      requireNonEmpty(kind, "add_atoms kind");
      requireNonEmpty(codec, "add_atoms codec");
      Objects.requireNonNull(busView, "busView");
      pools = copyStrings(pools);
      if (pools.isEmpty()) {
        throw new IllegalArgumentException("add_atoms pools must be non-empty for atom " + id);
      }
      for (String p : pools) {
        if (p.isEmpty()) {
          throw new IllegalArgumentException("add_atoms pool name must be non-empty for atom " + id);
        }
      }
      if (file != null && file.isEmpty()) {
        throw new IllegalArgumentException("add_atoms file must be non-empty when set for atom " + id);
      }
      if (contentRef == null) {
        contentRef = file;
      }
      if (contentRef == null || contentRef.isEmpty()) {
        throw new IllegalArgumentException(
            "add_atoms requires non-empty content_ref or file for atom " + id);
      }
      codecParams = codecParams == null ? JsonObject.empty() : codecParams;
      List<AddedSymbol> symCopy = new ArrayList<>();
      Set<String> seenSyms = new HashSet<>();
      if (symbols != null) {
        for (AddedSymbol s : symbols) {
          Objects.requireNonNull(s, "symbol");
          if (!seenSyms.add(s.id())) {
            throw new IllegalArgumentException(
                "Duplicate symbol '" + s.id() + "' in add_atoms entry " + id);
          }
          symCopy.add(s);
        }
      }
      symbols = Collections.unmodifiableList(symCopy);
      List<Relocation> relCopy = new ArrayList<>();
      if (relocations != null) {
        for (Relocation r : relocations) {
          Objects.requireNonNull(r, "relocation");
          if (!id.equals(r.atomId())) {
            throw new IllegalArgumentException(
                "Relocation atom_id '"
                    + r.atomId()
                    + "' does not match enclosing add_atoms entry '"
                    + id
                    + "'");
          }
          relCopy.add(r);
        }
      }
      relocations = Collections.unmodifiableList(relCopy);
      if (alignment < 1) {
        throw new IllegalArgumentException(
            "add_atoms alignment must be >= 1 for atom " + id + ": " + alignment);
      }
      crossing = crossing == null ? CrossingPolicy.NO_HALF_BANK : crossing;
    }

    /** Returns declared symbols, or an auto-exported {@code <id>@0} symbol when omitted. */
    public List<Symbol> effectiveSymbols() {
      if (symbols.isEmpty()) {
        return Collections.singletonList(Symbol.ofAtom(id, id));
      }
      List<Symbol> out = new ArrayList<>(symbols.size());
      for (AddedSymbol s : symbols) {
        out.add(new Symbol(s.id(), id, s.localOffset(), s.exported()));
      }
      return Collections.unmodifiableList(out);
    }

    public static Builder builder(
        String id, String kind, String codec, BusView busView, List<String> pools) {
      return new Builder(id, kind, codec, busView, pools);
    }

    public static final class Builder {
      private final String id;
      private final String kind;
      private final String codec;
      private final BusView busView;
      private final List<String> pools;
      private String contentRef;
      private String file;
      private JsonObject codecParams = JsonObject.empty();
      private List<AddedSymbol> symbols = Collections.emptyList();
      private List<Relocation> relocations = Collections.emptyList();
      private int alignment = 1;
      private CrossingPolicy crossing = CrossingPolicy.NO_HALF_BANK;

      private Builder(
          String id, String kind, String codec, BusView busView, List<String> pools) {
        this.id = id;
        this.kind = kind;
        this.codec = codec;
        this.busView = busView;
        this.pools = pools;
      }

      public Builder contentRef(String contentRef) {
        this.contentRef = contentRef;
        return this;
      }

      public Builder file(String file) {
        this.file = file;
        return this;
      }

      public Builder codecParams(JsonObject codecParams) {
        this.codecParams = codecParams == null ? JsonObject.empty() : codecParams;
        return this;
      }

      public Builder symbols(List<AddedSymbol> symbols) {
        this.symbols = symbols == null ? Collections.emptyList() : symbols;
        return this;
      }

      public Builder relocations(List<Relocation> relocations) {
        this.relocations = relocations == null ? Collections.emptyList() : relocations;
        return this;
      }

      public Builder alignment(int alignment) {
        this.alignment = alignment;
        return this;
      }

      public Builder crossing(CrossingPolicy crossing) {
        this.crossing = crossing == null ? CrossingPolicy.NO_HALF_BANK : crossing;
        return this;
      }

      public AddedAtom build() {
        return new AddedAtom(
            id,
            kind,
            codec,
            busView,
            pools,
            contentRef,
            file,
            codecParams,
            symbols,
            relocations,
            alignment,
            crossing);
      }
    }
  }

  public ModManifest {
    if (!SCHEMA_V0.equals(schema)) {
      throw new IllegalArgumentException("Unsupported mod schema: " + schema);
    }
    requireNonEmpty(id, "id");
    requireNonEmpty(version, "version");
    requireNonEmpty(namespace, "namespace");
    if (!Hashes.isSha256Hex(baseRomSha256)) {
      throw new IllegalArgumentException("Invalid base_rom_sha256: " + baseRomSha256);
    }
    targets = copyStrings(targets);
    if (targets.isEmpty()) {
      throw new IllegalArgumentException("Mod targets must be non-empty");
    }
    for (String t : targets) {
      if (!TARGET_ANDROID.equals(t) && !TARGET_ROM.equals(t)) {
        throw new IllegalArgumentException("Unknown mod target: " + t);
      }
    }
    extensionsRequired = copyStrings(extensionsRequired);
    loadAfter = copyStrings(loadAfter);
    List<PatchEntry> patchCopy = new ArrayList<>();
    if (patches != null) {
      for (PatchEntry p : patches) {
        patchCopy.add(Objects.requireNonNull(p, "patch"));
      }
    }
    patches = Collections.unmodifiableList(patchCopy);
    userFields = userFields == null ? JsonObject.empty() : userFields;
    List<AddedAtom> addedCopy = new ArrayList<>();
    Set<String> seenAtomIds = new HashSet<>();
    Set<String> seenSymbolIds = new HashSet<>();
    if (addAtoms != null) {
      for (AddedAtom a : addAtoms) {
        Objects.requireNonNull(a, "addedAtom");
        if (!seenAtomIds.add(a.id())) {
          throw new IllegalArgumentException(
              "Duplicate add_atoms id in mod " + id + ": " + a.id());
        }
        for (Symbol sym : a.effectiveSymbols()) {
          if (!seenSymbolIds.add(sym.id())) {
            throw new IllegalArgumentException(
                "Duplicate add_atoms symbol in mod " + id + ": " + sym.id());
          }
        }
        addedCopy.add(a);
      }
    }
    addAtoms = Collections.unmodifiableList(addedCopy);
    List<ModRequirement> reqCopy = new ArrayList<>();
    Set<String> seenReqIds = new HashSet<>();
    if (requires != null) {
      for (ModRequirement r : requires) {
        Objects.requireNonNull(r, "requirement");
        if (id.equals(r.id())) {
          throw new IllegalArgumentException("Mod cannot require itself: " + id);
        }
        if (!seenReqIds.add(r.id())) {
          throw new IllegalArgumentException(
              "Duplicate requires id in mod " + id + ": " + r.id());
        }
        reqCopy.add(r);
      }
    }
    requires = Collections.unmodifiableList(reqCopy);
  }

  public boolean supportsTarget(String target) {
    return targets.contains(target);
  }

  private static void requireNonEmpty(String s, String name) {
    Objects.requireNonNull(s, name);
    if (s.isEmpty()) {
      throw new IllegalArgumentException("Empty mod " + name);
    }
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
}
