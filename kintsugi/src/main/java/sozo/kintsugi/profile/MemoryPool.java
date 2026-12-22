package sozo.kintsugi.profile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.ir.BusView;

/** Declarative physical ROM memory pool (bank or half-bank) defined by a {@link GameProfile}. */
public record MemoryPool(
    String id,
    int fileStart,
    int fileEnd,
    List<BusView> busViews,
    boolean reclaimable,
    int defaultFill,
    String speed,
    String tier,
    int spilloverPriority) {
  public MemoryPool {
    Objects.requireNonNull(id, "id");
    if (id.isEmpty()) {
      throw new IllegalArgumentException("Empty pool id");
    }
    if (fileStart < 0 || fileEnd < fileStart) {
      throw new IllegalArgumentException("Invalid pool range: " + fileStart + ".." + fileEnd);
    }
    Objects.requireNonNull(busViews, "busViews");
    List<BusView> copy = new ArrayList<>(busViews.size());
    for (BusView bv : busViews) {
      copy.add(Objects.requireNonNull(bv, "busView"));
    }
    busViews = Collections.unmodifiableList(copy);
    if (defaultFill < 0 || defaultFill > 0xFF) {
      throw new IllegalArgumentException("defaultFill out of range: " + defaultFill);
    }
    Objects.requireNonNull(speed, "speed");
    Objects.requireNonNull(tier, "tier");
    if (spilloverPriority < 0) {
      throw new IllegalArgumentException(
          "spilloverPriority must be non-negative: " + spilloverPriority);
    }
  }

  /** Backward-compatible constructor defaulting {@code spilloverPriority} to {@code 0}. */
  public MemoryPool(
      String id,
      int fileStart,
      int fileEnd,
      List<BusView> busViews,
      boolean reclaimable,
      int defaultFill,
      String speed,
      String tier) {
    this(id, fileStart, fileEnd, busViews, reclaimable, defaultFill, speed, tier, 0);
  }

  public int size() {
    return fileEnd - fileStart;
  }

  public boolean contains(int offset, int length) {
    return offset >= fileStart && (long) offset + length <= fileEnd;
  }
}
