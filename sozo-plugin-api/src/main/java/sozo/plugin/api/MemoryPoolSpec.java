package sozo.plugin.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.plugin.compiler.GenericBankPartitioner;

/** Declarative description of one ROM memory pool for linking and bank partitioning. */
public record MemoryPoolSpec(
    String poolId,
    int bankId,
    int fileStart,
    int fileEnd,
    int scarcityTier,
    List<Integer> freePockets) {

  public MemoryPoolSpec {
    Objects.requireNonNull(poolId, "poolId");
    if (fileStart < 0 || fileEnd < fileStart) {
      throw new IllegalArgumentException(
          "Invalid pool range: [" + fileStart + ", " + fileEnd + ")");
    }
    if (scarcityTier < 0) {
      throw new IllegalArgumentException("scarcityTier must be >= 0: " + scarcityTier);
    }
    List<Integer> copy = new ArrayList<>();
    if (freePockets != null) {
      for (Integer p : freePockets) {
        if (p != null && p > 0) {
          copy.add(p);
        }
      }
    }
    copy.sort(Collections.reverseOrder());
    freePockets = Collections.unmodifiableList(copy);
  }

  public int capacityBytes() {
    return fileEnd - fileStart;
  }

  /** Converts this pool spec into a {@link GenericBankPartitioner.BankSlot}. */
  public GenericBankPartitioner.BankSlot toBankSlot() {
    return new GenericBankPartitioner.BankSlot(poolId, bankId, scarcityTier, freePockets);
  }
}
