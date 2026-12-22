package sozo.kintsugi.ir;

import java.util.Objects;

/** Stable hierarchical symbolic label anchored at {@code (atomId, localOffset)}. */
public record Symbol(String id, String atomId, int localOffset, boolean exported) {
  public Symbol {
    Objects.requireNonNull(id, "id");
    if (id.isEmpty()) {
      throw new IllegalArgumentException("Empty symbol id");
    }
    Objects.requireNonNull(atomId, "atomId");
    if (atomId.isEmpty()) {
      throw new IllegalArgumentException("Empty symbol atomId");
    }
    if (localOffset < 0) {
      throw new IllegalArgumentException("Negative localOffset: " + localOffset);
    }
  }

  /** Creates an exported symbol at offset 0 of {@code atomId}. */
  public static Symbol ofAtom(String id, String atomId) {
    return new Symbol(id, atomId, 0, true);
  }
}
