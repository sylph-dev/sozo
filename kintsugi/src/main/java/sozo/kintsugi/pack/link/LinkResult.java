package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Complete output of {@link RomLinker#link(LinkInput)}. */
public final class LinkResult {
  private final byte[] romBytes;
  private final String sha256;
  private final int checksum;
  private final boolean checksumValid;
  private final boolean allClean;
  private final boolean expanded;
  private final boolean identityMatch;
  private final List<PlacedAtom> placedAtoms;
  private final Map<String, ResolvedSymbol> symbols;
  private final List<String> warnings;
  private final String symText;
  private final String mapText;
  private final LinkCoverage coverage;

  /** Backward-compatible 12-argument constructor without {@link LinkCoverage}. */
  public LinkResult(
      byte[] romBytes,
      String sha256,
      int checksum,
      boolean checksumValid,
      boolean allClean,
      boolean expanded,
      boolean identityMatch,
      List<PlacedAtom> placedAtoms,
      Map<String, ResolvedSymbol> symbols,
      List<String> warnings,
      String symText,
      String mapText) {
    this(
        romBytes,
        sha256,
        checksum,
        checksumValid,
        allClean,
        expanded,
        identityMatch,
        placedAtoms,
        symbols,
        warnings,
        symText,
        mapText,
        null);
  }

  public LinkResult(
      byte[] romBytes,
      String sha256,
      int checksum,
      boolean checksumValid,
      boolean allClean,
      boolean expanded,
      boolean identityMatch,
      List<PlacedAtom> placedAtoms,
      Map<String, ResolvedSymbol> symbols,
      List<String> warnings,
      String symText,
      String mapText,
      LinkCoverage coverage) {
    this.romBytes = Objects.requireNonNull(romBytes, "romBytes").clone();
    this.sha256 = Objects.requireNonNull(sha256, "sha256");
    this.checksum = checksum;
    this.checksumValid = checksumValid;
    this.allClean = allClean;
    this.expanded = expanded;
    this.identityMatch = identityMatch;
    this.placedAtoms = Collections.unmodifiableList(new ArrayList<>(placedAtoms));
    this.symbols = Collections.unmodifiableMap(new LinkedHashMap<>(symbols));
    this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
    this.symText = Objects.requireNonNull(symText, "symText");
    this.mapText = Objects.requireNonNull(mapText, "mapText");
    this.coverage = coverage;
  }

  public byte[] romBytes() {
    return romBytes.clone();
  }

  public int sizeBytes() {
    return romBytes.length;
  }

  public String sha256() {
    return sha256;
  }

  public int checksum() {
    return checksum;
  }

  public boolean checksumValid() {
    return checksumValid;
  }

  public boolean allClean() {
    return allClean;
  }

  public boolean expanded() {
    return expanded;
  }

  public boolean identityMatch() {
    return identityMatch;
  }

  public List<PlacedAtom> placedAtoms() {
    return placedAtoms;
  }

  public PlacedAtom findPlaced(String atomId) {
    for (PlacedAtom p : placedAtoms) {
      if (p.atomId().equals(atomId)) {
        return p;
      }
    }
    return null;
  }

  public Map<String, ResolvedSymbol> symbols() {
    return symbols;
  }

  public List<String> warnings() {
    return warnings;
  }

  /** WLA-DX / {@code rgblink}-style {@code .sym} symbol listing. */
  public String symText() {
    return symText;
  }

  /** Human-readable {@code .map} layout and pool-slack report. */
  public String mapText() {
    return mapText;
  }

  /** Relocation coverage totals, per-(kind, codec, pin_reason) breakdown, and {@code [spans]}. */
  public LinkCoverage coverage() {
    return coverage;
  }
}
