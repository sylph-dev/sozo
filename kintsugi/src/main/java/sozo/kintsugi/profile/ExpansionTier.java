package sozo.kintsugi.profile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.rom.MapMode;

/** Declarative opt-in ROM expansion tier (e.g., {@code 4M} Fast HiROM {@code 0x31}). */
public record ExpansionTier(
    String id,
    int targetSizeBytes,
    MapMode mapMode,
    int mapModeByte,
    int romSizeCode,
    List<MemoryPool> extraPools) {
  public ExpansionTier {
    Objects.requireNonNull(id, "id");
    if (id.isEmpty()) {
      throw new IllegalArgumentException("Empty expansion tier id");
    }
    if (targetSizeBytes <= 0) {
      throw new IllegalArgumentException("Invalid targetSizeBytes: " + targetSizeBytes);
    }
    Objects.requireNonNull(mapMode, "mapMode");
    if (mapModeByte < 0 || mapModeByte > 0xFF) {
      throw new IllegalArgumentException("mapModeByte out of range: " + mapModeByte);
    }
    if (romSizeCode < 0 || romSizeCode > 0xFF) {
      throw new IllegalArgumentException("romSizeCode out of range: " + romSizeCode);
    }
    List<MemoryPool> copy = new ArrayList<>();
    if (extraPools != null) {
      for (MemoryPool p : extraPools) {
        copy.add(Objects.requireNonNull(p, "extraPool"));
      }
    }
    extraPools = Collections.unmodifiableList(copy);
  }
}
