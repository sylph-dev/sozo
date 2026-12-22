package sozo.kintsugi.mod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonValue;

/** Strict canonical RFC 8259 JSON serializer/parser for {@link ModManifest}. */
public final class ModManifestJson {
  private static final Set<String> ROOT_KEYS =
      keySet(
          "add_atoms",
          "base_rom_sha256",
          "extensions_required",
          "id",
          "load_after",
          "namespace",
          "patches",
          "requires",
          "schema",
          "targets",
          "version");

  private static final Set<String> REQUIREMENT_KEYS = keySet("id", "min_version");

  private static final Set<String> PATCH_KEYS = keySet("file", "kind", "target");

  private static final Set<String> ADDED_ATOM_KEYS =
      keySet(
          "alignment",
          "bus_view",
          "codec",
          "codec_params",
          "content_ref",
          "crossing",
          "file",
          "id",
          "kind",
          "pools",
          "relocations",
          "symbols");

  private static final Set<String> ADDED_SYMBOL_KEYS = keySet("export", "id", "local_offset");

  private static final Set<String> ADDED_RELOC_KEYS =
      keySet(
          "addend",
          "atom_id",
          "bus_view",
          "encoding_variant",
          "expected_bank",
          "kind",
          "sentinel",
          "site_offset",
          "target_symbol");

  private ModManifestJson() {}

  public static JsonObject toJson(ModManifest m) {
    Objects.requireNonNull(m, "manifest");
    JsonArray.Builder patches = JsonArray.builder();
    for (ModManifest.PatchEntry p : m.patches()) {
      patches.add(
          JsonObject.builder()
              .singleLine()
              .put("file", p.file())
              .put("kind", p.kind().wireName())
              .put("target", p.target())
              .build());
    }
    JsonObject.Builder b =
        JsonObject.builder()
            .put("base_rom_sha256", m.baseRomSha256())
            .put(
                "extensions_required",
                JsonArray.ofStrings(m.extensionsRequired()).withSingleLine(true))
            .put("id", m.id())
            .put("load_after", JsonArray.ofStrings(m.loadAfter()).withSingleLine(true))
            .put("namespace", m.namespace())
            .put("patches", patches.build())
            .put("schema", m.schema())
            .put("targets", JsonArray.ofStrings(m.targets()).withSingleLine(true))
            .put("version", m.version());
    if (!m.addAtoms().isEmpty()) {
      JsonArray.Builder added = JsonArray.builder();
      for (ModManifest.AddedAtom a : m.addAtoms()) {
        added.add(addedAtomToJson(a));
      }
      b.put("add_atoms", added.build());
    }
    if (!m.requires().isEmpty()) {
      JsonArray.Builder reqs = JsonArray.builder();
      for (ModManifest.ModRequirement r : m.requires()) {
        JsonObject.Builder rb = JsonObject.builder().singleLine().put("id", r.id());
        if (r.minVersion() != null) {
          rb.put("min_version", r.minVersion());
        }
        reqs.add(rb.build());
      }
      b.put("requires", reqs.build());
    }
    m.userFields().copyUserFieldsTo(b);
    return b.build();
  }

  private static JsonObject addedAtomToJson(ModManifest.AddedAtom a) {
    JsonObject.Builder ab =
        JsonObject.builder()
            .put("bus_view", a.busView().wireName())
            .put("codec", a.codec())
            .put("content_ref", a.contentRef())
            .put("id", a.id())
            .put("kind", a.kind())
            .put("pools", JsonArray.ofStrings(a.pools()).withSingleLine(true));
    if (a.file() != null) {
      ab.put("file", a.file());
    }
    if (!a.codecParams().isEmpty()) {
      ab.put("codec_params", a.codecParams().withSingleLine(a.codecParams().isFlat()));
    }
    if (!a.symbols().isEmpty()) {
      JsonArray.Builder syms = JsonArray.builder();
      for (ModManifest.AddedSymbol s : a.symbols()) {
        syms.add(
            JsonObject.builder()
                .singleLine()
                .put("export", s.exported())
                .put("id", s.id())
                .put("local_offset", s.localOffset())
                .build());
      }
      ab.put("symbols", syms.build());
    }
    if (!a.relocations().isEmpty()) {
      JsonArray.Builder rels = JsonArray.builder();
      for (Relocation r : a.relocations()) {
        JsonObject.Builder rb =
            JsonObject.builder()
                .singleLine()
                .put("bus_view", r.busView().wireName())
                .put("kind", r.kind().wireName())
                .put("site_offset", r.siteOffset());
        if (r.targetSymbol() != null) {
          rb.put("target_symbol", r.targetSymbol());
        }
        if (r.addend() != 0) {
          rb.put("addend", r.addend());
        }
        if (r.expectedBank() != null) {
          rb.put("expected_bank", HexUtil.formatU8(r.expectedBank()));
        }
        if (r.sentinel() != null) {
          rb.put("sentinel", HexUtil.formatU16(r.sentinel()));
        }
        if (r.encodingVariant() != null) {
          rb.put("encoding_variant", r.encodingVariant());
        }
        rels.add(rb.build());
      }
      ab.put("relocations", rels.build());
    }
    if (a.alignment() != 1) {
      ab.put("alignment", a.alignment());
    }
    if (a.crossing() != CrossingPolicy.NO_HALF_BANK) {
      ab.put("crossing", a.crossing().wireName());
    }
    return ab.build();
  }

  public static ModManifest fromJson(JsonObject obj) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(ROOT_KEYS, true);
    List<ModManifest.PatchEntry> patches = new ArrayList<>();
    for (JsonValue v : obj.getArray("patches")) {
      JsonObject po = v.asObject();
      po.rejectUnknownKeys(PATCH_KEYS, false);
      patches.add(
          new ModManifest.PatchEntry(
              ModManifest.PatchKind.fromWireName(po.getString("kind")),
              po.getString("target"),
              po.getString("file")));
    }
    List<ModManifest.AddedAtom> addAtoms = new ArrayList<>();
    if (obj.containsKey("add_atoms")) {
      for (JsonValue v : obj.getArray("add_atoms")) {
        addAtoms.add(addedAtomFromJson(v.asObject()));
      }
    }
    List<ModManifest.ModRequirement> requires = new ArrayList<>();
    if (obj.containsKey("requires")) {
      for (JsonValue v : obj.getArray("requires")) {
        JsonObject ro = v.asObject();
        ro.rejectUnknownKeys(REQUIREMENT_KEYS, false);
        String reqId = ro.getString("id");
        String minVer = ro.containsKey("min_version") ? ro.getString("min_version") : null;
        requires.add(new ModManifest.ModRequirement(reqId, minVer));
      }
    }
    return new ModManifest(
        obj.getString("schema"),
        obj.getString("id"),
        obj.getString("version"),
        obj.getString("namespace"),
        obj.getString("base_rom_sha256"),
        obj.getArray("targets").asStringList(),
        obj.getArray("extensions_required").asStringList(),
        obj.getArray("load_after").asStringList(),
        patches,
        obj.userFields(),
        addAtoms,
        requires);
  }

  private static ModManifest.AddedAtom addedAtomFromJson(JsonObject ao) {
    ao.rejectUnknownKeys(ADDED_ATOM_KEYS, false);
    String id = ao.getString("id");
    String kind = ao.getString("kind");
    String codec = ao.getString("codec");
    BusView busView = BusView.fromWireName(ao.getString("bus_view"));
    List<String> pools = ao.getArray("pools").asStringList();
    String contentRef = ao.getOptionalString("content_ref");
    String file = ao.getOptionalString("file");
    JsonObject codecParams = ao.getOptionalObject("codec_params");
    List<ModManifest.AddedSymbol> symbols = new ArrayList<>();
    if (ao.containsKey("symbols")) {
      for (JsonValue sv : ao.getArray("symbols")) {
        JsonObject so = sv.asObject();
        so.rejectUnknownKeys(ADDED_SYMBOL_KEYS, false);
        symbols.add(
            new ModManifest.AddedSymbol(
                so.getString("id"),
                so.getOptionalInt("local_offset", 0),
                so.getOptionalBool("export", true)));
      }
    }
    List<Relocation> relocations = new ArrayList<>();
    if (ao.containsKey("relocations")) {
      for (JsonValue rv : ao.getArray("relocations")) {
        JsonObject ro = rv.asObject();
        ro.rejectUnknownKeys(ADDED_RELOC_KEYS, false);
        String relAtomId = ro.getOptionalString("atom_id");
        if (relAtomId == null) {
          relAtomId = id;
        }
        String relBvStr = ro.getOptionalString("bus_view");
        BusView relBv = relBvStr == null ? busView : BusView.fromWireName(relBvStr);
        String bankStr = ro.getOptionalString("expected_bank");
        String sentStr = ro.getOptionalString("sentinel");
        relocations.add(
            new Relocation(
                relAtomId,
                ro.getInt("site_offset"),
                RelocKind.fromWireName(ro.getString("kind")),
                ro.getOptionalString("target_symbol"),
                ro.getOptionalInt("addend", 0),
                relBv,
                bankStr == null ? null : HexUtil.parseHexInt(bankStr),
                sentStr == null ? null : HexUtil.parseHexInt(sentStr),
                ro.getOptionalString("encoding_variant")));
      }
    }
    int alignment = ao.getOptionalInt("alignment", 1);
    String crossingStr = ao.getOptionalString("crossing");
    CrossingPolicy crossing =
        crossingStr == null ? CrossingPolicy.NO_HALF_BANK : CrossingPolicy.fromWireName(crossingStr);
    return new ModManifest.AddedAtom(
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

  private static Set<String> keySet(String... keys) {
    return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(keys)));
  }
}
