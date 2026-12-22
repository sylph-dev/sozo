package sozo.kintsugi.ir;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonBool;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;
import sozo.kintsugi.rom.MapMode;

/** Canonical RFC 8259 JSON serialization for Lifted Format v0 IR files. */
public final class IrJson {
  private static final Set<String> MANIFEST_KEYS =
      keySet(
          "base_rom_sha256",
          "base_rom_size",
          "copier_header_stripped",
          "emit_rats_tags",
          "extensions_required",
          "extensions_used",
          "fast_rom",
          "file_inventory_sha256",
          "format",
          "header_overrides",
          "kintsugi_version",
          "map_mode",
          "namespace",
          "profile_version",
          "raw_cache",
          "schema_sig",
          "schema_version");

  private static final Set<String> PROVENANCE_KEYS = keySet("atoms", "groups", "shared_bytes");

  private static final Set<String> ATOM_KEYS =
      keySet(
          "alignment",
          "allowed_pools",
          "codec",
          "codec_params",
          "content_ref",
          "crossing",
          "exclude_halfbank_offsets",
          "id",
          "kind",
          "orig_decoded_sha256",
          "orig_raw_sha256",
          "pinned",
          "raw_blob_ref",
          "relocatable",
          "spans",
          "sram_referenced");

  private static final Set<String> SPAN_KEYS = keySet("bus_addr", "length", "offset");

  private static final Set<String> GROUP_KEYS =
      keySet("alignment", "allowed_pools", "id", "layout", "members", "relocatable");

  private static final Set<String> SHARED_KEYS =
      keySet("detach_on_edit", "file_offset", "length", "owners");

  private static final Set<String> OWNER_KEYS = keySet("atom_id", "local_offset");

  private static final Set<String> SYMBOL_KEYS = keySet("atom_id", "export", "id", "local_offset");

  private static final Set<String> RELOC_KEYS =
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

  private IrJson() {}

  public static JsonObject toJson(Manifest m) {
    Objects.requireNonNull(m, "manifest");
    JsonObject.Builder b =
        JsonObject.builder()
            .put("base_rom_sha256", m.baseRomSha256())
            .put("base_rom_size", m.baseRomSize())
            .put("copier_header_stripped", m.copierHeaderStripped())
            .put("emit_rats_tags", m.emitRatsTags())
            .put("extensions_required", JsonArray.ofStrings(m.extensionsRequired()).withSingleLine(true))
            .put("extensions_used", JsonArray.ofStrings(m.extensionsUsed()).withSingleLine(true))
            .put("fast_rom", m.fastRom())
            .put("file_inventory_sha256", m.fileInventorySha256())
            .put("format", m.format())
            .put("header_overrides", m.headerOverrides())
            .put("kintsugi_version", m.kintsugiVersion())
            .put("map_mode", m.mapMode().name())
            .put("namespace", m.namespace())
            .put("profile_version", m.profileVersion())
            .put("raw_cache", m.rawCache())
            .put("schema_sig", m.schemaSig())
            .put("schema_version", m.schemaVersion());
    m.userFields().copyUserFieldsTo(b);
    return b.build();
  }

  public static Manifest manifestFromJson(JsonObject obj) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(MANIFEST_KEYS, true);
    return new Manifest(
        obj.getString("format"),
        obj.getInt("schema_version"),
        obj.getString("kintsugi_version"),
        obj.getString("namespace"),
        obj.getString("profile_version"),
        obj.getString("base_rom_sha256"),
        obj.getInt("base_rom_size"),
        parseMapMode(obj.getString("map_mode")),
        obj.getBool("fast_rom"),
        obj.getBool("copier_header_stripped"),
        obj.getBool("emit_rats_tags"),
        obj.getArray("extensions_required").asStringList(),
        obj.getArray("extensions_used").asStringList(),
        obj.getObject("header_overrides"),
        obj.getNullableString("raw_cache"),
        obj.getString("file_inventory_sha256"),
        obj.getString("schema_sig"),
        obj.userFields());
  }

  public static JsonObject toJson(Provenance p) {
    Objects.requireNonNull(p, "provenance");
    JsonArray.Builder atoms = JsonArray.builder();
    for (Atom a : p.atoms()) {
      atoms.add(toJson(a));
    }
    JsonArray.Builder groups = JsonArray.builder();
    for (Group g : p.groups()) {
      groups.add(toJson(g));
    }
    JsonArray.Builder shared = JsonArray.builder();
    for (SharedBytes sb : p.sharedBytes()) {
      shared.add(toJson(sb));
    }
    return JsonObject.builder()
        .put("atoms", atoms.build())
        .put("groups", groups.build())
        .put("shared_bytes", shared.build())
        .build();
  }

  public static Provenance provenanceFromJson(JsonObject obj) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(PROVENANCE_KEYS, true);
    List<Atom> atoms = new ArrayList<>();
    for (JsonValue v : obj.getArray("atoms")) {
      atoms.add(atomFromJson(v.asObject()));
    }
    List<Group> groups = new ArrayList<>();
    for (JsonValue v : obj.getArray("groups")) {
      groups.add(groupFromJson(v.asObject()));
    }
    List<SharedBytes> shared = new ArrayList<>();
    for (JsonValue v : obj.getArray("shared_bytes")) {
      shared.add(sharedBytesFromJson(v.asObject()));
    }
    return new Provenance(atoms, groups, shared);
  }

  public static JsonObject toJson(Atom a) {
    JsonArray.Builder spans = JsonArray.builder();
    for (Span s : a.spans()) {
      spans.add(
          JsonObject.builder()
              .singleLine()
              .put("bus_addr", s.busAddr())
              .put("length", s.length())
              .put("offset", HexUtil.formatOffset(s.offset()))
              .build());
    }
    JsonArray.Builder excl = JsonArray.builder().singleLine();
    for (Integer off : a.excludeHalfbankOffsets()) {
      excl.add(HexUtil.formatU16(off));
    }
    JsonValue relocVal =
        switch (a.relocatable()) {
          case TRUE -> JsonBool.of(true);
          case FALSE -> JsonBool.of(false);
          case VIA_GROUP -> new JsonString(Relocatability.WIRE_VIA_GROUP);
        };
    return JsonObject.builder()
        .put("alignment", a.alignment())
        .put("allowed_pools", JsonArray.ofStrings(a.allowedPools()).withSingleLine(true))
        .put("codec", a.codec())
        .put("codec_params", a.codecParams().withSingleLine(a.codecParams().isFlat()))
        .put("content_ref", a.contentRef())
        .put("crossing", a.crossing().wireName())
        .put("exclude_halfbank_offsets", excl.build())
        .put("id", a.id())
        .put("kind", a.kind())
        .put("orig_decoded_sha256", a.origDecodedSha256())
        .put("orig_raw_sha256", a.origRawSha256())
        .put("pinned", a.pinned())
        .put("raw_blob_ref", a.rawBlobRef())
        .put("relocatable", relocVal)
        .put("spans", spans.build())
        .put("sram_referenced", a.sramReferenced())
        .build();
  }

  public static Atom atomFromJson(JsonObject obj) {
    obj.rejectUnknownKeys(ATOM_KEYS, true);
    List<Span> spans = new ArrayList<>();
    for (JsonValue v : obj.getArray("spans")) {
      JsonObject so = v.asObject();
      so.rejectUnknownKeys(SPAN_KEYS, false);
      spans.add(
          new Span(
              HexUtil.parseHexInt(so.getString("offset")),
              so.getInt("length"),
              so.getString("bus_addr")));
    }
    List<Integer> excl = new ArrayList<>();
    for (JsonValue v : obj.getArray("exclude_halfbank_offsets")) {
      excl.add(HexUtil.parseHexInt(v.asString()));
    }
    JsonValue relocVal = obj.require("relocatable");
    Relocatability reloc;
    if (relocVal instanceof JsonBool b) {
      reloc = b.value() ? Relocatability.TRUE : Relocatability.FALSE;
    } else if (relocVal instanceof JsonString s
        && Relocatability.WIRE_VIA_GROUP.equals(s.value())) {
      reloc = Relocatability.VIA_GROUP;
    } else {
      throw new JsonException("Invalid atom relocatable value: " + relocVal);
    }
    return new Atom(
        obj.getString("id"),
        obj.getString("kind"),
        obj.getNullableString("content_ref"),
        obj.getString("codec"),
        obj.getObject("codec_params"),
        spans,
        obj.getString("orig_raw_sha256"),
        obj.getString("orig_decoded_sha256"),
        obj.getNullableString("raw_blob_ref"),
        obj.getBool("pinned"),
        reloc,
        obj.getArray("allowed_pools").asStringList(),
        obj.getInt("alignment"),
        CrossingPolicy.fromWireName(obj.getString("crossing")),
        excl,
        obj.getBool("sram_referenced"));
  }

  public static JsonObject toJson(Group g) {
    return JsonObject.builder()
        .put("alignment", g.alignment())
        .put("allowed_pools", JsonArray.ofStrings(g.allowedPools()).withSingleLine(true))
        .put("id", g.id())
        .put("layout", g.layout().wireName())
        .put("members", JsonArray.ofStrings(g.members()).withSingleLine(true))
        .put("relocatable", g.relocatable())
        .build();
  }

  public static Group groupFromJson(JsonObject obj) {
    obj.rejectUnknownKeys(GROUP_KEYS, true);
    return new Group(
        obj.getString("id"),
        GroupLayout.fromWireName(obj.getString("layout")),
        obj.getArray("members").asStringList(),
        obj.getBool("relocatable"),
        obj.getArray("allowed_pools").asStringList(),
        obj.getInt("alignment"));
  }

  public static JsonObject toJson(SharedBytes sb) {
    JsonArray.Builder owners = JsonArray.builder();
    for (SharedBytes.Owner o : sb.owners()) {
      owners.add(
          JsonObject.builder()
              .singleLine()
              .put("atom_id", o.atomId())
              .put("local_offset", o.localOffset())
              .build());
    }
    return JsonObject.builder()
        .put("detach_on_edit", sb.detachOnEdit())
        .put("file_offset", HexUtil.formatOffset(sb.fileOffset()))
        .put("length", sb.length())
        .put("owners", owners.build())
        .build();
  }

  public static SharedBytes sharedBytesFromJson(JsonObject obj) {
    obj.rejectUnknownKeys(SHARED_KEYS, false);
    List<SharedBytes.Owner> owners = new ArrayList<>();
    for (JsonValue v : obj.getArray("owners")) {
      JsonObject oo = v.asObject();
      oo.rejectUnknownKeys(OWNER_KEYS, false);
      owners.add(new SharedBytes.Owner(oo.getString("atom_id"), oo.getInt("local_offset")));
    }
    return new SharedBytes(
        HexUtil.parseHexInt(obj.getString("file_offset")),
        obj.getInt("length"),
        owners,
        obj.getBool("detach_on_edit"));
  }

  public static JsonObject symbolsToJson(List<Symbol> symbols) {
    JsonArray.Builder arr = JsonArray.builder();
    for (Symbol s : symbols) {
      arr.add(
          JsonObject.builder()
              .singleLine()
              .put("atom_id", s.atomId())
              .put("export", s.exported())
              .put("id", s.id())
              .put("local_offset", s.localOffset())
              .build());
    }
    return JsonObject.builder().put("symbols", arr.build()).build();
  }

  public static List<Symbol> symbolsFromJson(JsonObject obj) {
    obj.rejectUnknownKeys(keySet("symbols"), true);
    List<Symbol> out = new ArrayList<>();
    for (JsonValue v : obj.getArray("symbols")) {
      JsonObject so = v.asObject();
      so.rejectUnknownKeys(SYMBOL_KEYS, true);
      out.add(
          new Symbol(
              so.getString("id"),
              so.getString("atom_id"),
              so.getInt("local_offset"),
              so.getBool("export")));
    }
    return Collections.unmodifiableList(out);
  }

  public static JsonObject relocationsToJson(List<Relocation> relocs) {
    JsonArray.Builder arr = JsonArray.builder();
    for (Relocation r : relocs) {
      JsonObject.Builder b =
          JsonObject.builder()
              .put("addend", r.addend())
              .put("atom_id", r.atomId())
              .put("bus_view", r.busView().wireName())
              .put("encoding_variant", r.encodingVariant())
              .put(
                  "expected_bank",
                  r.expectedBank() == null ? null : HexUtil.formatU8(r.expectedBank()))
              .put("kind", r.kind().wireName())
              .put("sentinel", r.sentinel() == null ? null : HexUtil.formatU16(r.sentinel()))
              .put("site_offset", r.siteOffset())
              .put("target_symbol", r.targetSymbol());
      arr.add(b.build());
    }
    return JsonObject.builder().put("relocations", arr.build()).build();
  }

  public static List<Relocation> relocationsFromJson(JsonObject obj) {
    obj.rejectUnknownKeys(keySet("relocations"), true);
    List<Relocation> out = new ArrayList<>();
    for (JsonValue v : obj.getArray("relocations")) {
      JsonObject ro = v.asObject();
      ro.rejectUnknownKeys(RELOC_KEYS, true);
      String bankStr = ro.getNullableString("expected_bank");
      String sentStr = ro.getNullableString("sentinel");
      out.add(
          new Relocation(
              ro.getString("atom_id"),
              ro.getInt("site_offset"),
              RelocKind.fromWireName(ro.getString("kind")),
              ro.getNullableString("target_symbol"),
              ro.getInt("addend"),
              BusView.fromWireName(ro.getString("bus_view")),
              bankStr == null ? null : HexUtil.parseHexInt(bankStr),
              sentStr == null ? null : HexUtil.parseHexInt(sentStr),
              ro.getNullableString("encoding_variant")));
    }
    return Collections.unmodifiableList(out);
  }

  public static MapMode parseMapMode(String name) {
    Objects.requireNonNull(name, "name");
    return switch (name) {
      case "LOROM" -> MapMode.LOROM;
      case "HIROM" -> MapMode.HIROM;
      case "EXLOROM" -> MapMode.EXLOROM;
      case "EXHIROM" -> MapMode.EXHIROM;
      case "SA1" -> MapMode.SA1;
      case "SPC7110" -> MapMode.SPC7110;
      case "UNKNOWN" -> MapMode.UNKNOWN;
      default -> throw new JsonException("Unknown map_mode: " + name);
    };
  }

  private static Set<String> keySet(String... keys) {
    return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(keys)));
  }
}
