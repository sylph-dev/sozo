package sozo.sozosprite.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;

/** Structured SNES OBJ VRAM, OAM/scanline, and WRAM pack budget report for {@code sozosprite}. */
public record SpriteBudgetReport(
    String spriteSetId,
    String vramMode,
    boolean fitsHardware,
    int objTilesUsed,
    int objTilesCapacity,
    int maxOamPiecesPerFrame,
    int maxOamPerScanline,
    int maxDynamicTilesPerFrame,
    int encodedTableBytes,
    int compressedBytes,
    List<String> warnings) {
  public SpriteBudgetReport {
    Objects.requireNonNull(spriteSetId, "spriteSetId");
    Objects.requireNonNull(vramMode, "vramMode");
    warnings = warnings == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(warnings));
  }

  /** Backward-compatible constructor without warnings (defaults to an empty list). */
  public SpriteBudgetReport(
      String spriteSetId,
      String vramMode,
      boolean fitsHardware,
      int objTilesUsed,
      int objTilesCapacity,
      int maxOamPiecesPerFrame,
      int maxOamPerScanline,
      int maxDynamicTilesPerFrame,
      int encodedTableBytes,
      int compressedBytes) {
    this(
        spriteSetId,
        vramMode,
        fitsHardware,
        objTilesUsed,
        objTilesCapacity,
        maxOamPiecesPerFrame,
        maxOamPerScanline,
        maxDynamicTilesPerFrame,
        encodedTableBytes,
        compressedBytes,
        Collections.emptyList());
  }

  /** Returns a copy of this report with {@code extraWarnings} appended (preserving {@code fitsHardware}). */
  public SpriteBudgetReport withAddedWarnings(List<String> extraWarnings) {
    if (extraWarnings == null || extraWarnings.isEmpty()) {
      return this;
    }
    List<String> merged = new ArrayList<>(warnings.size() + extraWarnings.size());
    merged.addAll(warnings);
    for (String w : extraWarnings) {
      if (w != null && !w.isEmpty() && !merged.contains(w)) {
        merged.add(w);
      }
    }
    return new SpriteBudgetReport(
        spriteSetId,
        vramMode,
        fitsHardware,
        objTilesUsed,
        objTilesCapacity,
        maxOamPiecesPerFrame,
        maxOamPerScanline,
        maxDynamicTilesPerFrame,
        encodedTableBytes,
        compressedBytes,
        merged);
  }

  public JsonObject toJson() {
    JsonArray.Builder wb = JsonArray.builder();
    for (String w : warnings) wb.add(w);
    return JsonObject.builder()
        .put("compressed_bytes", compressedBytes)
        .put("encoded_table_bytes", encodedTableBytes)
        .put("fits_hardware", fitsHardware)
        .put("max_dynamic_tiles_per_frame", maxDynamicTilesPerFrame)
        .put("max_oam_per_scanline", maxOamPerScanline)
        .put("max_oam_pieces_per_frame", maxOamPiecesPerFrame)
        .put("obj_tiles_capacity", objTilesCapacity)
        .put("obj_tiles_used", objTilesUsed)
        .put("sprite_set_id", spriteSetId)
        .put("vram_mode", vramMode)
        .put("warnings", wb.build())
        .build();
  }

  public String toHumanSummary() {
    StringBuilder sb = new StringBuilder();
    sb.append(
        String.format(
            Locale.ROOT,
            "Sprite Budget %s (%s, %s): OBJ tiles=%d/%d, maxOAM/frame=%d, peakScanline=%d/32, table=%d B (lzss=%d B)\n",
            spriteSetId,
            vramMode,
            fitsHardware ? "OK" : "OVERFLOW",
            objTilesUsed,
            objTilesCapacity,
            maxOamPiecesPerFrame,
            maxOamPerScanline,
            encodedTableBytes,
            compressedBytes));
    for (String w : warnings) {
      sb.append("  Warning: ").append(w).append('\n');
    }
    return sb.toString();
  }
}
