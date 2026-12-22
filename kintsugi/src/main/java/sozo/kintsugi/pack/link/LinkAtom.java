package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.Relocation;

/**
 * Encoded atom passed from pack stage 2 (dirty-check & encode) into {@link RomLinker} (stage 3+).
 */
public final class LinkAtom {
  private final Atom atom;
  private final byte[] encodedBytes;
  private final boolean clean;
  private final boolean reclaimablePadding;
  private final List<Relocation> relocations;

  public LinkAtom(
      Atom atom,
      byte[] encodedBytes,
      boolean clean,
      boolean reclaimablePadding,
      List<Relocation> relocations) {
    this.atom = Objects.requireNonNull(atom, "atom");
    this.encodedBytes = Objects.requireNonNull(encodedBytes, "encodedBytes").clone();
    this.clean = clean;
    this.reclaimablePadding = reclaimablePadding;
    if (relocations == null || relocations.isEmpty()) {
      this.relocations = Collections.emptyList();
    } else {
      List<Relocation> copy = new ArrayList<>(relocations.size());
      for (Relocation r : relocations) {
        copy.add(Objects.requireNonNull(r, "relocation"));
      }
      this.relocations = Collections.unmodifiableList(copy);
    }
  }

  public Atom atom() {
    return atom;
  }

  public String id() {
    return atom.id();
  }

  /** Returns a defensive copy of the encoded bytes. */
  public byte[] encodedBytes() {
    return encodedBytes.clone();
  }

  byte[] rawBytesUnsafe() {
    return encodedBytes;
  }

  public int length() {
    return encodedBytes.length;
  }

  public boolean clean() {
    return clean;
  }

  public boolean reclaimablePadding() {
    return reclaimablePadding;
  }

  public List<Relocation> relocations() {
    return relocations;
  }
}
