package sozo.sozomap.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;

/** Structured 2 MiB ROM budget telemetry emitted by {@code sozomap budget} and {@code pack}. */
public record BudgetReport(
    int romSizeBytes,
    boolean fits2MiB,
    int mapStreamUsedBytes,
    int mapStreamCapacityBytes,
    int mapStreamLabelsUsed,
    int mapStreamSavedByCompaction,
    int entitySpawnsBankFreeBytes,
    int warpsBankFreeBytes,
    int totalFreePoolBytes,
    int largestContiguousPoolBytes,
    String largestContiguousPoolName,
    List<String> notes) {
  public BudgetReport {
    Objects.requireNonNull(largestContiguousPoolName, "largestContiguousPoolName");
    notes = notes == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(notes));
  }

  public JsonObject toJson() {
    JsonArray.Builder nb = JsonArray.builder();
    for (String n : notes) nb.add(n);
    return JsonObject.builder()
        .put("entity_spawns_bank_free_bytes", entitySpawnsBankFreeBytes)
        .put("fits_2mib", fits2MiB)
        .put("largest_contiguous_pool_bytes", largestContiguousPoolBytes)
        .put("largest_contiguous_pool_name", largestContiguousPoolName)
        .put("map_stream_capacity_bytes", mapStreamCapacityBytes)
        .put("map_stream_labels_used", mapStreamLabelsUsed)
        .put("map_stream_saved_by_compaction", mapStreamSavedByCompaction)
        .put("map_stream_used_bytes", mapStreamUsedBytes)
        .put("notes", nb.build())
        .put("rom_size_bytes", romSizeBytes)
        .put("total_free_pool_bytes", totalFreePoolBytes)
        .put("warps_bank_free_bytes", warpsBankFreeBytes)
        .build();
  }

  public String toHumanSummary() {
    StringBuilder sb = new StringBuilder();
    sb.append(
        String.format(
            Locale.ROOT,
            "2 MiB ROM Budget (%s, rom=%d bytes):\n",
            fits2MiB ? "FITS" : "OVERFLOW",
            romSizeBytes));
    sb.append(
        String.format(
            Locale.ROOT,
            "  Map stream ($8D:8000): %d / %d B (labels=%d/256, saved=%d B)\n",
            mapStreamUsedBytes,
            mapStreamCapacityBytes,
            mapStreamLabelsUsed,
            mapStreamSavedByCompaction));
    sb.append(
        String.format(
            Locale.ROOT,
            "  Entity spawns ($8C:HI): %d B free\n",
            entitySpawnsBankFreeBytes));
    sb.append(
        String.format(
            Locale.ROOT,
            "  Warps/chests ($81:HI):  %d B free\n",
            warpsBankFreeBytes));
    sb.append(
        String.format(
            Locale.ROOT,
            "  Global free pools:      %d B total (largest: %s = %d B)\n",
            totalFreePoolBytes,
            largestContiguousPoolName,
            largestContiguousPoolBytes));
    for (String n : notes) {
      sb.append("  Note: ").append(n).append('\n');
    }
    return sb.toString();
  }
}
