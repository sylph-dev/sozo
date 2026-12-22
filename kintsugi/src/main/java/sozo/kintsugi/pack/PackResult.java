package sozo.kintsugi.pack;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import sozo.kintsugi.pack.link.LinkCoverage;

/** Outcome metadata returned by {@link ProjectPacker}. */
public record PackResult(
    Path outputRom,
    int sizeBytes,
    String sha256,
    int checksum,
    boolean checksumValid,
    boolean allClean,
    boolean identityMatch,
    boolean expanded,
    Path symFile,
    Path mapFile,
    String activeModsHash,
    List<String> warnings,
    LinkCoverage coverage) {
  public PackResult {
    warnings =
        warnings == null || warnings.isEmpty()
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(warnings));
  }

  /** Backward-compatible 12-argument constructor (no coverage report). */
  public PackResult(
      Path outputRom,
      int sizeBytes,
      String sha256,
      int checksum,
      boolean checksumValid,
      boolean allClean,
      boolean identityMatch,
      boolean expanded,
      Path symFile,
      Path mapFile,
      String activeModsHash,
      List<String> warnings) {
    this(
        outputRom,
        sizeBytes,
        sha256,
        checksum,
        checksumValid,
        allClean,
        identityMatch,
        expanded,
        symFile,
        mapFile,
        activeModsHash,
        warnings,
        null);
  }

  /** Backward-compatible 7-argument constructor (no expansion, sidecars, mods, or warnings). */
  public PackResult(
      Path outputRom,
      int sizeBytes,
      String sha256,
      int checksum,
      boolean checksumValid,
      boolean allClean,
      boolean identityMatch) {
    this(
        outputRom,
        sizeBytes,
        sha256,
        checksum,
        checksumValid,
        allClean,
        identityMatch,
        false,
        null,
        null,
        null,
        Collections.emptyList());
  }
}
