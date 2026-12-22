package sozo.kintsugi.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.rom.MapMode;

/**
 * Root metadata record ({@code manifest.json}) conforming to Lifted Format v0 ({@code
 * docs/research/00-format-recommendation.md} §3.2).
 */
public record Manifest(
    String format,
    int schemaVersion,
    String kintsugiVersion,
    String namespace,
    String profileVersion,
    String baseRomSha256,
    int baseRomSize,
    MapMode mapMode,
    boolean fastRom,
    boolean copierHeaderStripped,
    boolean emitRatsTags,
    List<String> extensionsRequired,
    List<String> extensionsUsed,
    JsonObject headerOverrides,
    String rawCache,
    String fileInventorySha256,
    String schemaSig,
    JsonObject userFields) {
  public static final String FORMAT_V0 = "kintsugi-project/0";
  public static final int SCHEMA_VERSION_V0 = 0;

  public Manifest {
    Objects.requireNonNull(format, "format");
    if (schemaVersion < 0) {
      throw new IllegalArgumentException("Negative schemaVersion: " + schemaVersion);
    }
    Objects.requireNonNull(kintsugiVersion, "kintsugiVersion");
    Objects.requireNonNull(namespace, "namespace");
    if (namespace.isEmpty()) {
      throw new IllegalArgumentException("Empty namespace");
    }
    Objects.requireNonNull(profileVersion, "profileVersion");
    if (!Hashes.isSha256Hex(baseRomSha256)) {
      throw new IllegalArgumentException("Invalid baseRomSha256: " + baseRomSha256);
    }
    if (baseRomSize <= 0) {
      throw new IllegalArgumentException("Invalid baseRomSize: " + baseRomSize);
    }
    Objects.requireNonNull(mapMode, "mapMode");
    extensionsRequired = copyStrings(extensionsRequired);
    extensionsUsed = copyStrings(extensionsUsed);
    Set<String> usedSet = new HashSet<>(extensionsUsed);
    for (String req : extensionsRequired) {
      if (!usedSet.contains(req)) {
        throw new IllegalArgumentException(
            "Manifest extensions_required entry not present in extensions_used: " + req);
      }
    }
    headerOverrides = headerOverrides == null ? JsonObject.empty() : headerOverrides;
    if (!Hashes.isSha256Hex(fileInventorySha256)) {
      throw new IllegalArgumentException("Invalid fileInventorySha256: " + fileInventorySha256);
    }
    if (!Hashes.isSha256Hex(schemaSig)) {
      throw new IllegalArgumentException("Invalid schemaSig: " + schemaSig);
    }
    userFields = userFields == null ? JsonObject.empty() : userFields;
  }

  private static List<String> copyStrings(List<String> in) {
    if (in == null || in.isEmpty()) {
      return Collections.emptyList();
    }
    List<String> copy = new ArrayList<>(in.size());
    for (String s : in) {
      copy.add(Objects.requireNonNull(s, "extension"));
    }
    return Collections.unmodifiableList(copy);
  }
}
