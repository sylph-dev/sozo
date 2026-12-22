package sozo.kintsugi.profile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;

/**
 * Data-driven structural description of a SNES ROM revision (zero copyrighted ROM bytes or
 * free-text game content).
 */
public final class GameProfile {
  public static final String FORMAT_V0 = "kintsugi-profile/0";
  public static final int SCHEMA_VERSION_V0 = 0;
  public static final int UNSPECIFIED_COUNTRY_CODE = -1;
  public static final String TV_NTSC = "NTSC";
  public static final String TV_PAL = "PAL";

  private final String format;
  private final int schemaVersion;
  private final String namespace;
  private final String profileVersion;
  private final int expectedRomSize;
  private final String expectedSha256;
  private final MapMode mapMode;
  private final boolean fastRom;
  private final int headerOffset;
  private final int defaultFill;
  private final List<MemoryPool> pools;
  private final List<ExpansionTier> expansionTiers;
  private final List<RegionDef> regions;
  private final List<SharedBytes> sharedBytes;
  private final List<Group> groups;
  private final String region;
  private final String tvStandard;
  private final int countryCode;
  private final Map<String, String> roles;
  private final List<String> directRefAtomIds;
  private final Map<String, RegionDef> regionsById;
  private final String schemaSig;

  public GameProfile(
      String format,
      int schemaVersion,
      String namespace,
      String profileVersion,
      int expectedRomSize,
      String expectedSha256,
      MapMode mapMode,
      boolean fastRom,
      int headerOffset,
      int defaultFill,
      List<MemoryPool> pools,
      List<ExpansionTier> expansionTiers,
      List<RegionDef> regions,
      List<SharedBytes> sharedBytes,
      List<Group> groups) {
    this(
        format,
        schemaVersion,
        namespace,
        profileVersion,
        expectedRomSize,
        expectedSha256,
        mapMode,
        fastRom,
        headerOffset,
        defaultFill,
        pools,
        expansionTiers,
        regions,
        sharedBytes,
        groups,
        null,
        null,
        UNSPECIFIED_COUNTRY_CODE,
        Collections.emptyMap(),
        Collections.emptyList());
  }

  public GameProfile(
      String format,
      int schemaVersion,
      String namespace,
      String profileVersion,
      int expectedRomSize,
      String expectedSha256,
      MapMode mapMode,
      boolean fastRom,
      int headerOffset,
      int defaultFill,
      List<MemoryPool> pools,
      List<ExpansionTier> expansionTiers,
      List<RegionDef> regions,
      List<SharedBytes> sharedBytes,
      List<Group> groups,
      String region,
      String tvStandard,
      int countryCode,
      Map<String, String> roles,
      List<String> directRefAtomIds) {
    this.format = Objects.requireNonNull(format, "format");
    this.schemaVersion = schemaVersion;
    this.namespace = Objects.requireNonNull(namespace, "namespace");
    if (namespace.isEmpty()) {
      throw new IllegalArgumentException("Empty namespace");
    }
    this.profileVersion = Objects.requireNonNull(profileVersion, "profileVersion");
    if (expectedRomSize < RomImage.MIN_ROM_BYTES) {
      throw new IllegalArgumentException("expectedRomSize too small: " + expectedRomSize);
    }
    this.expectedRomSize = expectedRomSize;
    if (expectedSha256 != null && !Hashes.isSha256Hex(expectedSha256)) {
      throw new IllegalArgumentException("Invalid expectedSha256: " + expectedSha256);
    }
    this.expectedSha256 = expectedSha256;
    this.mapMode = Objects.requireNonNull(mapMode, "mapMode");
    this.fastRom = fastRom;
    if (headerOffset < 0 || headerOffset + 0x40 > expectedRomSize) {
      throw new IllegalArgumentException("headerOffset out of range: " + headerOffset);
    }
    this.headerOffset = headerOffset;
    if (defaultFill < 0 || defaultFill > 0xFF) {
      throw new IllegalArgumentException("defaultFill out of range: " + defaultFill);
    }
    this.defaultFill = defaultFill;
    this.pools = copyList(pools);
    this.expansionTiers = copyList(expansionTiers);
    this.regions = copyList(regions);
    this.sharedBytes = copyList(sharedBytes);
    this.groups = copyList(groups);
    if (region != null && region.isEmpty()) {
      throw new IllegalArgumentException("Empty region");
    }
    this.region = region;
    if (tvStandard != null && !TV_NTSC.equals(tvStandard) && !TV_PAL.equals(tvStandard)) {
      throw new IllegalArgumentException(
          "tvStandard must be NTSC or PAL (or null), got: " + tvStandard);
    }
    this.tvStandard = tvStandard;
    if (countryCode != UNSPECIFIED_COUNTRY_CODE && (countryCode < 0 || countryCode > 0xFF)) {
      throw new IllegalArgumentException("countryCode out of range: " + countryCode);
    }
    this.countryCode = countryCode;
    this.roles = copyRoles(roles);
    this.directRefAtomIds = copyList(directRefAtomIds);
    Map<String, RegionDef> byId = new HashMap<>(this.regions.size() * 2 + 1);
    for (RegionDef r : this.regions) {
      byId.putIfAbsent(r.id(), r);
    }
    this.regionsById = Collections.unmodifiableMap(byId);
    this.schemaSig = computeSchemaSig();
  }

  public String format() {
    return format;
  }

  public int schemaVersion() {
    return schemaVersion;
  }

  public String namespace() {
    return namespace;
  }

  public String profileVersion() {
    return profileVersion;
  }

  public int expectedRomSize() {
    return expectedRomSize;
  }

  /** Optional expected headerless SHA-256 hex digest (may be {@code null} for synthetic profiles). */
  public String expectedSha256() {
    return expectedSha256;
  }

  public MapMode mapMode() {
    return mapMode;
  }

  public boolean fastRom() {
    return fastRom;
  }

  public int headerOffset() {
    return headerOffset;
  }

  public int defaultFill() {
    return defaultFill;
  }

  public List<MemoryPool> pools() {
    return pools;
  }

  public List<ExpansionTier> expansionTiers() {
    return expansionTiers;
  }

  public List<RegionDef> regions() {
    return regions;
  }

  public List<SharedBytes> sharedBytes() {
    return sharedBytes;
  }

  public List<Group> groups() {
    return groups;
  }

  /** Optional release region code (e.g. {@code "US"}, {@code "EU"}, {@code "JP"}), or {@code null}. */
  public String region() {
    return region;
  }

  /** Optional TV timing standard ({@code "NTSC"} or {@code "PAL"}), or {@code null}. */
  public String tvStandard() {
    return tvStandard;
  }

  /**
   * Optional expected SNES header country code ({@code $FFD9}, {@code 0..0xFF}), or {@link
   * #UNSPECIFIED_COUNTRY_CODE} ({@code -1}) when omitted.
   */
  public int countryCode() {
    return countryCode;
  }

  /**
   * Optional logical role-to-region-ID mapping (not included in {@link #schemaSig()}), allowing
   * contributors to look up shifted regions without hardcoding hex offsets.
   */
  public Map<String, String> roles() {
    return roles;
  }

  /** Returns the region ID assigned to {@code role}, or {@code null} if unassigned. */
  public String findRole(String role) {
    Objects.requireNonNull(role, "role");
    return roles.get(role);
  }

  /** Returns the region ID assigned to {@code role}, throwing if unassigned. */
  public String requireRole(String role) {
    String id = findRole(role);
    if (id == null) {
      throw new IllegalStateException(
          "Profile " + namespace + " is missing required role: " + role);
    }
    return id;
  }

  /** Finds a region definition by ID, or returns {@code null}. */
  public RegionDef findRegion(String id) {
    Objects.requireNonNull(id, "id");
    return regionsById.get(id);
  }

  /** Finds the region definition assigned to {@code role}, or returns {@code null}. */
  public RegionDef findRegionByRole(String role) {
    String id = findRole(role);
    return id != null ? regionsById.get(id) : null;
  }

  /** Returns the region definition assigned to {@code role}, throwing if missing. */
  public RegionDef requireRegionByRole(String role) {
    String id = requireRole(role);
    RegionDef r = regionsById.get(id);
    if (r == null) {
      throw new IllegalStateException(
          "Profile " + namespace + " role " + role + " references unknown region: " + id);
    }
    return r;
  }

  /**
   * Optional list of lifted atom IDs kept pinned because code or scripts reference their raw 24-bit
   * ROM address directly without a static relocation entry (not included in {@link #schemaSig()}).
   */
  public List<String> directRefAtomIds() {
    return directRefAtomIds;
  }

  /** SHA-256 of the sorted canonical schema/region metadata list (analogous to {@code kAssets_Sig}). */
  public String schemaSig() {
    return schemaSig;
  }

  /** Finds an expansion tier by ID (e.g. {@code "4M"}), or returns {@code null}. */
  public ExpansionTier findExpansionTier(String id) {
    for (ExpansionTier tier : expansionTiers) {
      if (tier.id().equals(id)) {
        return tier;
      }
    }
    return null;
  }

  /** Returns {@code true} if {@code rom} matches this profile's size, map mode, and SHA-256. */
  public boolean matches(RomImage rom) {
    Objects.requireNonNull(rom, "rom");
    if (rom.sizeBytes() != expectedRomSize) {
      return false;
    }
    if (rom.header().mapMode() != mapMode) {
      return false;
    }
    if (rom.header().fastRom() != fastRom) {
      return false;
    }
    if (countryCode != UNSPECIFIED_COUNTRY_CODE && rom.header().countryCode() != countryCode) {
      return false;
    }
    return expectedSha256 == null || expectedSha256.equals(rom.sha256());
  }

  /**
   * Validates that {@link #regions()} form a complete, gapless cover of {@code [0,
   * expectedRomSize)}, that region IDs are unique, and that every overlapping byte is declared in
   * {@link #sharedBytes()} with matching owner atom IDs and local offsets.
   */
  public void validate() {
    if (!FORMAT_V0.equals(format) || schemaVersion != SCHEMA_VERSION_V0) {
      throw new IllegalStateException(
          "Unsupported profile format: " + format + " v" + schemaVersion);
    }
    Set<String> seenIds = new HashSet<>();
    Map<String, RegionDef> byId = new HashMap<>();
    int[] owner = new int[expectedRomSize];
    Arrays.fill(owner, -1);

    Map<Integer, List<SharedBytes>> sharedByOffset = new HashMap<>();
    for (SharedBytes sb : sharedBytes) {
      if (sb.endExclusive() > expectedRomSize) {
        throw new IllegalStateException("shared_bytes out of ROM bounds: " + sb);
      }
      for (int off = sb.fileOffset(); off < sb.endExclusive(); off++) {
        sharedByOffset.computeIfAbsent(off, k -> new ArrayList<>()).add(sb);
      }
    }

    for (int i = 0; i < regions.size(); i++) {
      RegionDef r = regions.get(i);
      if (!seenIds.add(r.id())) {
        throw new IllegalStateException("Duplicate region id: " + r.id());
      }
      byId.put(r.id(), r);
      if ((long) r.offset() + r.length() > expectedRomSize) {
        throw new IllegalStateException("Region out of ROM bounds: " + r.id());
      }
      for (int local = 0; local < r.length(); local++) {
        int off = r.offset() + local;
        int prev = owner[off];
        if (prev < 0) {
          owner[off] = i;
        } else {
          String prevId = regions.get(prev).id();
          int prevLocal = off - regions.get(prev).offset();
          if (!isDeclaredShared(sharedByOffset.get(off), off, prevId, prevLocal, r.id(), local)) {
            throw new IllegalStateException(
                "Undeclared region overlap at "
                    + HexUtil.formatOffset(off)
                    + " between "
                    + prevId
                    + " and "
                    + r.id());
          }
        }
      }
    }

    for (SharedBytes sb : sharedBytes) {
      for (SharedBytes.Owner o : sb.owners()) {
        RegionDef r = byId.get(o.atomId());
        if (r == null) {
          throw new IllegalStateException("shared_bytes references unknown region: " + o.atomId());
        }
        if (r.offset() + o.localOffset() != sb.fileOffset()
            || o.localOffset() + sb.length() > r.length()) {
          throw new IllegalStateException(
              "shared_bytes owner offset mismatch for " + o.atomId() + " at " + sb);
        }
      }
    }

    for (int off = 0; off < expectedRomSize; off++) {
      if (owner[off] < 0) {
        int gapEnd = off;
        while (gapEnd < expectedRomSize && owner[gapEnd] < 0) {
          gapEnd++;
        }
        throw new IllegalStateException(
            "Uncovered ROM gap "
                + HexUtil.formatOffset(off)
                + ".."
                + HexUtil.formatOffset(gapEnd - 1));
      }
    }

    for (Map.Entry<String, String> entry : roles.entrySet()) {
      String role = entry.getKey();
      String targetId = entry.getValue();
      if (role.isEmpty()) {
        throw new IllegalStateException("Empty role key in profile " + namespace);
      }
      if (!byId.containsKey(targetId)) {
        throw new IllegalStateException(
            "Role \"" + role + "\" references unknown region: " + targetId);
      }
    }

    Set<String> seenDirectRefs = new HashSet<>(directRefAtomIds.size() * 2 + 1);
    for (String atomId : directRefAtomIds) {
      if (atomId.isEmpty()) {
        throw new IllegalStateException("Empty entry in direct_ref_atom_ids");
      }
      if (!seenDirectRefs.add(atomId)) {
        throw new IllegalStateException("Duplicate entry in direct_ref_atom_ids: " + atomId);
      }
    }
  }

  private static boolean isDeclaredShared(
      List<SharedBytes> list,
      int off,
      String idA,
      int localA,
      String idB,
      int localB) {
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

  private String computeSchemaSig() {
    List<String> keys = new ArrayList<>(regions.size() + 4);
    keys.add("format:" + format + ":" + schemaVersion);
    keys.add("namespace:" + namespace + ":" + profileVersion);
    keys.add("rom:" + mapMode.name() + ":" + fastRom + ":" + expectedRomSize);
    for (RegionDef r : regions) {
      keys.add("r:" + r.id() + ":" + r.kind() + ":" + r.codec());
    }
    keys.sort(
        new Comparator<String>() {
          @Override
          public int compare(String a, String b) {
            return Hashes.compareUtf8Unsigned(a, b);
          }
        });
    MessageDigest md = Hashes.newSha256();
    for (String k : keys) {
      byte[] b = k.getBytes(StandardCharsets.UTF_8);
      md.update((byte) (b.length & 0xFF));
      md.update((byte) ((b.length >>> 8) & 0xFF));
      md.update((byte) ((b.length >>> 16) & 0xFF));
      md.update((byte) ((b.length >>> 24) & 0xFF));
      md.update(b);
    }
    return Hashes.toHexLower(md.digest());
  }

  private static <T> List<T> copyList(List<T> in) {
    if (in == null || in.isEmpty()) {
      return Collections.emptyList();
    }
    List<T> copy = new ArrayList<>(in.size());
    for (T item : in) {
      copy.add(Objects.requireNonNull(item, "list element"));
    }
    return Collections.unmodifiableList(copy);
  }

  private static Map<String, String> copyRoles(Map<String, String> in) {
    if (in == null || in.isEmpty()) {
      return Collections.emptyMap();
    }
    TreeMap<String, String> copy = new TreeMap<>();
    for (Map.Entry<String, String> e : in.entrySet()) {
      String k = Objects.requireNonNull(e.getKey(), "role key");
      String v = Objects.requireNonNull(e.getValue(), "role target");
      if (k.isEmpty()) {
        throw new IllegalArgumentException("Empty role key");
      }
      copy.put(k, v);
    }
    return Collections.unmodifiableMap(copy);
  }
}
