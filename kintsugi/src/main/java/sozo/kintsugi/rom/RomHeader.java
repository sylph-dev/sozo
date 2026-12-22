package sozo.kintsugi.rom;

import java.util.Locale;

/** Parsed SNES internal ROM header ({@code $FFC0..$FFFF} plus optional {@code $FFB0..$FFBF}). */
public record RomHeader(
    int headerOffset,
    String rawTitle,
    String title,
    int mapModeByte,
    MapMode mapMode,
    boolean fastRom,
    int cartridgeType,
    int romSizeCode,
    int declaredRomSizeBytes,
    int sramSizeCode,
    int declaredSramSizeBytes,
    int countryCode,
    int licenseeCode,
    String makerCode,
    String gameCode,
    int version,
    int checksumComplement,
    int checksum,
    int nativeCopVector,
    int nativeNmiVector,
    int nativeIrqVector,
    int emulationResetVector) {

  /** Returns {@code true} when the extended header ({@code $FFB0..$FFBF}) is present. */
  public boolean hasExtendedHeader() {
    return licenseeCode == 0x33;
  }

  /** Human-readable mapping label such as {@code "Fast HiROM (0x31)"}. */
  public String formattedMapMode() {
    String speed = fastRom ? "Fast" : "Slow";
    return String.format(
        Locale.ROOT, "%s %s (0x%02X)", speed, mapMode.displayName(), mapModeByte & 0xFF);
  }
}
