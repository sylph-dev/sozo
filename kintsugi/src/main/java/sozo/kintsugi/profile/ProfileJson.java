package sozo.kintsugi.profile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;

/** Strict canonical RFC 8259 JSON parser for {@link GameProfile} descriptors. */
public final class ProfileJson {
  private static final Set<String> PROFILE_KEYS =
      keySet(
          "country_code",
          "default_fill",
          "direct_ref_atom_ids",
          "expansion_tiers",
          "expected_rom_size",
          "expected_sha256",
          "fast_rom",
          "format",
          "groups",
          "header_offset",
          "map_mode",
          "namespace",
          "pools",
          "profile_version",
          "region",
          "regions",
          "roles",
          "schema_version",
          "shared_bytes",
          "tv_standard");

  private static final Set<String> POOL_KEYS =
      keySet(
          "bus_views",
          "default_fill",
          "file_end",
          "file_start",
          "id",
          "reclaimable",
          "speed",
          "spillover_priority",
          "tier");

  private static final Set<String> TIER_KEYS =
      keySet(
          "extra_pools", "id", "map_mode", "map_mode_byte", "rom_size_code", "target_size_bytes");

  private static final Set<String> REGION_KEYS =
      keySet(
          "bus_view",
          "codec",
          "id",
          "kind",
          "length",
          "offset",
          "pinned",
          "pools",
          "reclaimable",
          "sram_referenced");

  private ProfileJson() {}

  public static GameProfile load(Path path) throws IOException {
    return fromJson(JsonParser.parseObject(path));
  }

  public static GameProfile load(InputStream in) throws IOException {
    Objects.requireNonNull(in, "in");
    return fromJson(JsonParser.parseObject(ProjectPaths.readStream(in)));
  }

  public static GameProfile fromJson(JsonObject obj) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(PROFILE_KEYS, true);

    List<MemoryPool> pools = parsePools(obj.getArray("pools"));
    List<ExpansionTier> tiers = new ArrayList<>();
    for (JsonValue v : obj.getArray("expansion_tiers")) {
      JsonObject to = v.asObject();
      to.rejectUnknownKeys(TIER_KEYS, false);
      tiers.add(
          new ExpansionTier(
              to.getString("id"),
              to.getInt("target_size_bytes"),
              IrJson.parseMapMode(to.getString("map_mode")),
              HexUtil.parseHexInt(to.getString("map_mode_byte")),
              HexUtil.parseHexInt(to.getString("rom_size_code")),
              parsePools(to.getArray("extra_pools"))));
    }

    List<RegionDef> regions = new ArrayList<>();
    for (JsonValue v : obj.getArray("regions")) {
      JsonObject ro = v.asObject();
      ro.rejectUnknownKeys(REGION_KEYS, true);
      regions.add(
          new RegionDef(
              ro.getString("id"),
              HexUtil.parseHexInt(ro.getString("offset")),
              ro.getInt("length"),
              ro.getString("kind"),
              ro.getBool("reclaimable"),
              BusView.fromWireName(ro.getString("bus_view")),
              ro.getString("codec"),
              ro.getArray("pools").asStringList(),
              ro.getBool("pinned"),
              ro.getBool("sram_referenced")));
    }

    List<SharedBytes> shared = new ArrayList<>();
    for (JsonValue v : obj.getArray("shared_bytes")) {
      shared.add(IrJson.sharedBytesFromJson(v.asObject()));
    }

    List<Group> groups = new ArrayList<>();
    for (JsonValue v : obj.getArray("groups")) {
      groups.add(IrJson.groupFromJson(v.asObject()));
    }

    String region = obj.getOptionalString("region");
    String tvStandard = obj.getOptionalString("tv_standard");
    String countryCodeHex = obj.getOptionalString("country_code");
    int countryCode =
        countryCodeHex != null
            ? HexUtil.parseHexInt(countryCodeHex)
            : GameProfile.UNSPECIFIED_COUNTRY_CODE;

    Map<String, String> roles = Collections.emptyMap();
    JsonObject rolesObj = obj.getOptionalObject("roles");
    if (rolesObj != null && !rolesObj.isEmpty()) {
      TreeMap<String, String> roleMap = new TreeMap<>();
      for (String k : rolesObj.keys()) {
        roleMap.put(k, rolesObj.getString(k));
      }
      roles = roleMap;
    }

    JsonArray directRefArr = obj.getOptionalArray("direct_ref_atom_ids");
    List<String> directRefAtomIds =
        directRefArr != null ? directRefArr.asStringList() : Collections.emptyList();

    GameProfile profile =
        new GameProfile(
            obj.getString("format"),
            obj.getInt("schema_version"),
            obj.getString("namespace"),
            obj.getString("profile_version"),
            obj.getInt("expected_rom_size"),
            obj.getOptionalString("expected_sha256"),
            IrJson.parseMapMode(obj.getString("map_mode")),
            obj.getBool("fast_rom"),
            HexUtil.parseHexInt(obj.getString("header_offset")),
            HexUtil.parseHexInt(obj.getString("default_fill")),
            pools,
            tiers,
            regions,
            shared,
            groups,
            region,
            tvStandard,
            countryCode,
            roles,
            directRefAtomIds);
    profile.validate();
    return profile;
  }

  private static List<MemoryPool> parsePools(JsonArray arr) {
    List<MemoryPool> out = new ArrayList<>(arr.size());
    for (JsonValue v : arr) {
      JsonObject po = v.asObject();
      po.rejectUnknownKeys(POOL_KEYS, false);
      List<BusView> views = new ArrayList<>();
      for (String s : po.getArray("bus_views").asStringList()) {
        views.add(BusView.fromWireName(s));
      }
      out.add(
          new MemoryPool(
              po.getString("id"),
              HexUtil.parseHexInt(po.getString("file_start")),
              HexUtil.parseHexInt(po.getString("file_end")),
              views,
              po.getBool("reclaimable"),
              HexUtil.parseHexInt(po.getString("default_fill")),
              po.getString("speed"),
              po.getString("tier"),
              po.getOptionalInt("spillover_priority", 0)));
    }
    return out;
  }

  private static Set<String> keySet(String... keys) {
    return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(keys)));
  }
}
