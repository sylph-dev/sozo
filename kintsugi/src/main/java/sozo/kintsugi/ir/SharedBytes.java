package sozo.kintsugi.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Declares an intentional overlapping ROM byte range shared by two or more {@link Atom}s (for
 * overlapping byte ranges).
 */
public record SharedBytes(int fileOffset, int length, List<Owner> owners, boolean detachOnEdit) {
  /** Identifies one atom's local offset into the shared byte range. */
  public record Owner(String atomId, int localOffset) {
    public Owner {
      Objects.requireNonNull(atomId, "atomId");
      if (atomId.isEmpty()) {
        throw new IllegalArgumentException("Empty shared-bytes owner atomId");
      }
      if (localOffset < 0) {
        throw new IllegalArgumentException("Negative localOffset: " + localOffset);
      }
    }
  }

  public SharedBytes {
    if (fileOffset < 0) {
      throw new IllegalArgumentException("Negative fileOffset: " + fileOffset);
    }
    if (length <= 0) {
      throw new IllegalArgumentException("SharedBytes length must be > 0: " + length);
    }
    Objects.requireNonNull(owners, "owners");
    if (owners.size() < 2) {
      throw new IllegalArgumentException("SharedBytes requires at least 2 owners");
    }
    List<Owner> copy = new ArrayList<>(owners.size());
    for (Owner owner : owners) {
      copy.add(Objects.requireNonNull(owner, "owner"));
    }
    owners = Collections.unmodifiableList(copy);
  }

  public int endExclusive() {
    return fileOffset + length;
  }

  public boolean containsOffset(int offset) {
    return offset >= fileOffset && offset < fileOffset + length;
  }

  public boolean hasOwner(String atomId) {
    for (Owner o : owners) {
      if (o.atomId().equals(atomId)) {
        return true;
      }
    }
    return false;
  }
}
