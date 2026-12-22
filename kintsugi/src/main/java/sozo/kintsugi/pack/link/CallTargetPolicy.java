package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Per-target placement and call-rewriting policy for {@link RomLinker} cross-bank library calls.
 */
public record CallTargetPolicy(String atomId, Mode mode, List<String> companionAtomIds) {

  /** Placement/call strategy applied when a caller resides in a different bank than {@code atomId}. */
  public enum Mode {
    /** Standard linker behavior: requires caller and callee in the same bank for 16-bit calls. */
    DEFAULT,
    /**
     * Places one deduplicated copy ({@code <atomId>.__bank_<bb>}) plus its {@code companionAtomIds}
     * (and transitive {@code CLONE_PER_BANK} callees) inside each calling canonical bank.
     */
    CLONE_PER_BANK,
    /**
     * Materializes a 4-byte {@code jsr <sym>; rtl} shim in {@code atomId}'s bank and rewrites
     * cross-bank {@code jsr.abs <sym>} callers to {@code jsl <sym>.__shim} (and {@code jmp.abs}
     * to {@code jml} / {@code jsl; rts} when valid).
     */
    LONG_CALL_SHIM
  }

  public CallTargetPolicy {
    Objects.requireNonNull(atomId, "atomId");
    if (atomId.isEmpty()) {
      throw new IllegalArgumentException("Empty atomId in CallTargetPolicy");
    }
    Objects.requireNonNull(mode, "mode");
    if (companionAtomIds == null || companionAtomIds.isEmpty()) {
      companionAtomIds = Collections.emptyList();
    } else {
      List<String> copy = new ArrayList<>(companionAtomIds.size());
      for (String c : companionAtomIds) {
        copy.add(Objects.requireNonNull(c, "companionAtomId"));
      }
      companionAtomIds = Collections.unmodifiableList(copy);
    }
  }

  /** Creates a {@link Mode#CLONE_PER_BANK} policy with no external companion atoms. */
  public static CallTargetPolicy clonePerBank(String atomId) {
    return new CallTargetPolicy(atomId, Mode.CLONE_PER_BANK, Collections.emptyList());
  }

  /** Creates a {@link Mode#CLONE_PER_BANK} policy including bank-local companion data/tables. */
  public static CallTargetPolicy clonePerBank(String atomId, List<String> companionAtomIds) {
    return new CallTargetPolicy(atomId, Mode.CLONE_PER_BANK, companionAtomIds);
  }

  /** Creates a {@link Mode#LONG_CALL_SHIM} policy for cross-bank {@code jsl shim} calls. */
  public static CallTargetPolicy longCallShim(String atomId) {
    return new CallTargetPolicy(atomId, Mode.LONG_CALL_SHIM, Collections.emptyList());
  }
}
