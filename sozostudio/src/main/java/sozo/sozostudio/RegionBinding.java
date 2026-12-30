package sozo.sozostudio;

import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable local binding for a single ROM/region slot in a multi-region Studio workspace.
 *
 * <p>Region bindings hold local, machine-specific paths (BYOR ROM image and optional secondary
 * lifted project directory) plus optional per-region Sylph routing overrides. They are never
 * written to the tracked {@code localization.json} manifest, and {@link #toString()} intentionally
 * omits raw filesystem paths.
 *
 * @param id lowercase region slug matching {@code ^[a-z0-9][a-z0-9_-]{0,31}$}
 * @param romPath optional local headerless or SMC-headered ROM path
 * @param sylphUrl optional dedicated Sylph Web base URL (when {@code null}, shares primary Sylph)
 * @param sylphRegion region ID forwarded to a shared Sylph server (defaults to {@code id})
 * @param projectDir optional secondary lifted project directory for read-only resource inspection
 */
public record RegionBinding(
    String id, Path romPath, String sylphUrl, String sylphRegion, Path projectDir) {

  /** Default primary region identifier matching Sylph's wire contract. */
  public static final String DEFAULT_PRIMARY = "main";

  /** Allowed region slug pattern (lowercase ASCII, 1–32 characters). */
  public static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$");

  private static final Set<String> RESERVED_IDS = Set.of("imports", "all", "lockstep");
  private static final Set<String> RESERVED_SYLPH_REGIONS = Set.of("all", "lockstep");

  public RegionBinding {
    id = validateId(id);
    romPath = romPath != null ? romPath.toAbsolutePath().normalize() : null;
    sylphUrl = SozoStudioServer.Config.normalizeHttpUrl(sylphUrl, "region.sylphUrl");
    sylphRegion =
        (sylphRegion == null || sylphRegion.isBlank())
            ? id
            : validateSylphRegion(sylphRegion);
    projectDir = projectDir != null ? projectDir.toAbsolutePath().normalize() : null;
  }

  /** Returns {@code true} if {@code raw} is a valid, non-reserved region ID slug. */
  public static boolean isValidId(String raw) {
    return raw != null && ID_PATTERN.matcher(raw).matches() && !RESERVED_IDS.contains(raw);
  }

  /** Validates {@code raw} as a non-reserved lowercase region slug, or throws. */
  public static String validateId(String raw) {
    if (raw == null || raw.isEmpty()) {
      throw new IllegalArgumentException("Region ID must not be empty");
    }
    if (!ID_PATTERN.matcher(raw).matches()) {
      throw new IllegalArgumentException(
          "Invalid region ID '"
              + sanitizeForError(raw)
              + "' (expected lowercase ^[a-z0-9][a-z0-9_-]{0,31}$)");
    }
    if (RESERVED_IDS.contains(raw)) {
      throw new IllegalArgumentException("Reserved region ID: " + raw);
    }
    return raw;
  }

  /** Validates a target Sylph region slug (excluding broadcast keywords). */
  public static String validateSylphRegion(String raw) {
    if (raw == null || raw.isEmpty()) {
      throw new IllegalArgumentException("Sylph region ID must not be empty");
    }
    if (!ID_PATTERN.matcher(raw).matches()) {
      throw new IllegalArgumentException(
          "Invalid Sylph region ID '"
              + sanitizeForError(raw)
              + "' (expected lowercase ^[a-z0-9][a-z0-9_-]{0,31}$)");
    }
    if (RESERVED_SYLPH_REGIONS.contains(raw)) {
      throw new IllegalArgumentException("Reserved Sylph region ID: " + raw);
    }
    return raw;
  }

  private static String sanitizeForError(String raw) {
    StringBuilder sb = new StringBuilder(Math.min(raw.length(), 48));
    for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
      char c = raw.charAt(i);
      sb.append((c >= 0x20 && c < 0x7F) ? c : '?');
    }
    return sb.toString();
  }

  @Override
  public String toString() {
    return "RegionBinding[id="
        + id
        + ", rom="
        + (romPath != null)
        + ", sylph="
        + (sylphUrl != null ? "dedicated" : "inherited")
        + ", sylphRegion="
        + sylphRegion
        + ", project="
        + (projectDir != null)
        + "]";
  }
}
