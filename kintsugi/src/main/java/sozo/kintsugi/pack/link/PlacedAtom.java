package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.ir.Span;

/** Final linked ROM placement of a single {@link LinkAtom}. */
public record PlacedAtom(
    String atomId,
    String kind,
    List<Span> spans,
    int length,
    boolean moved,
    boolean clean,
    boolean pinned,
    boolean hasRatsTag,
    int origOffset) {
  public PlacedAtom {
    Objects.requireNonNull(atomId, "atomId");
    Objects.requireNonNull(kind, "kind");
    spans = Collections.unmodifiableList(new ArrayList<>(Objects.requireNonNull(spans, "spans")));
  }

  public int firstOffset() {
    return spans.get(0).offset();
  }

  /** Maps a local byte offset inside this atom's payload to its placed physical ROM offset. */
  public int localToFileOffset(int localOffset) {
    if (localOffset < 0 || localOffset > length) {
      throw new LinkException(
          "Local offset " + localOffset + " out of bounds for atom " + atomId + " (len=" + length + ")");
    }
    int rem = localOffset;
    for (Span s : spans) {
      if (rem < s.length()) {
        return s.offset() + rem;
      }
      rem -= s.length();
    }
    // Allow exact end-of-atom label offset.
    Span last = spans.get(spans.size() - 1);
    return last.offset() + last.length();
  }
}
