package sozo.kintsugi.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Coupled placement group of {@link Atom} IDs (e.g., adjacent spawn+banner or BRR chain). */
public record Group(
    String id,
    GroupLayout layout,
    List<String> members,
    boolean relocatable,
    List<String> allowedPools,
    int alignment) {
  public Group {
    Objects.requireNonNull(id, "id");
    if (id.isEmpty()) {
      throw new IllegalArgumentException("Empty group id");
    }
    Objects.requireNonNull(layout, "layout");
    Objects.requireNonNull(members, "members");
    List<String> memberCopy = new ArrayList<>(members.size());
    for (String m : members) {
      memberCopy.add(Objects.requireNonNull(m, "member"));
    }
    members = Collections.unmodifiableList(memberCopy);

    List<String> poolCopy = new ArrayList<>();
    if (allowedPools != null) {
      for (String p : allowedPools) {
        poolCopy.add(Objects.requireNonNull(p, "pool"));
      }
    }
    allowedPools = Collections.unmodifiableList(poolCopy);

    if (alignment < 1) {
      throw new IllegalArgumentException("Group alignment must be >= 1: " + alignment);
    }
  }

  /** Convenience factory for a non-relocatable/same-bank group with default alignment 1. */
  public static Group simple(String id, GroupLayout layout, List<String> members) {
    return new Group(id, layout, members, false, Collections.emptyList(), 1);
  }
}
