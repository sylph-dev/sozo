package sozo.kintsugi.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.json.JsonObject;

/**
 * Single provenance-tracked ROM region/asset unit matching {@code provenance.json} in Lifted Format
 * v0 ({@code docs/research/00-format-recommendation.md} §3.3).
 */
public record Atom(
    String id,
    String kind,
    String contentRef,
    String codec,
    JsonObject codecParams,
    List<Span> spans,
    String origRawSha256,
    String origDecodedSha256,
    String rawBlobRef,
    boolean pinned,
    Relocatability relocatable,
    List<String> allowedPools,
    int alignment,
    CrossingPolicy crossing,
    List<Integer> excludeHalfbankOffsets,
    boolean sramReferenced) {
  public Atom {
    Objects.requireNonNull(id, "id");
    if (id.isEmpty()) {
      throw new IllegalArgumentException("Empty atom id");
    }
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(codec, "codec");
    codecParams = codecParams == null ? JsonObject.empty() : codecParams;
    Objects.requireNonNull(spans, "spans");
    if (spans.isEmpty()) {
      throw new IllegalArgumentException("Atom requires at least one span: " + id);
    }
    List<Span> spanCopy = new ArrayList<>(spans.size());
    for (Span s : spans) {
      spanCopy.add(Objects.requireNonNull(s, "span"));
    }
    spans = Collections.unmodifiableList(spanCopy);

    if (!Hashes.isSha256Hex(origRawSha256)) {
      throw new IllegalArgumentException("Invalid origRawSha256 for atom " + id);
    }
    if (!Hashes.isSha256Hex(origDecodedSha256)) {
      throw new IllegalArgumentException("Invalid origDecodedSha256 for atom " + id);
    }
    Objects.requireNonNull(relocatable, "relocatable");

    List<String> poolCopy = new ArrayList<>();
    if (allowedPools != null) {
      for (String p : allowedPools) {
        poolCopy.add(Objects.requireNonNull(p, "pool"));
      }
    }
    allowedPools = Collections.unmodifiableList(poolCopy);

    if (alignment < 1) {
      throw new IllegalArgumentException("Atom alignment must be >= 1: " + alignment);
    }
    Objects.requireNonNull(crossing, "crossing");

    List<Integer> exclCopy = new ArrayList<>();
    if (excludeHalfbankOffsets != null) {
      for (Integer off : excludeHalfbankOffsets) {
        int v = Objects.requireNonNull(off, "excludeHalfbankOffset");
        if (v < 0 || v > 0x7FFF) {
          throw new IllegalArgumentException("excludeHalfbankOffset out of 0..0x7FFF: " + v);
        }
        exclCopy.add(v);
      }
    }
    excludeHalfbankOffsets = Collections.unmodifiableList(exclCopy);
  }

  public Span firstSpan() {
    return spans.get(0);
  }

  /** Total original raw byte count summed across all {@link #spans()}. */
  public int totalOrigLength() {
    int total = 0;
    for (Span s : spans) {
      total += s.length();
    }
    return total;
  }

  public static Builder builder(String id, String kind) {
    return new Builder(id, kind);
  }

  public static final class Builder {
    private final String id;
    private final String kind;
    private String contentRef;
    private String codec = "opaque";
    private JsonObject codecParams = JsonObject.empty();
    private List<Span> spans = Collections.emptyList();
    private String origRawSha256;
    private String origDecodedSha256;
    private String rawBlobRef;
    private boolean pinned = true;
    private Relocatability relocatable = Relocatability.FALSE;
    private List<String> allowedPools = Collections.emptyList();
    private int alignment = 1;
    private CrossingPolicy crossing = CrossingPolicy.NO_HALF_BANK;
    private List<Integer> excludeHalfbankOffsets = Collections.emptyList();
    private boolean sramReferenced;

    private Builder(String id, String kind) {
      this.id = Objects.requireNonNull(id, "id");
      this.kind = Objects.requireNonNull(kind, "kind");
    }

    public Builder contentRef(String contentRef) {
      this.contentRef = contentRef;
      return this;
    }

    public Builder codec(String codec) {
      this.codec = codec;
      return this;
    }

    public Builder codecParams(JsonObject codecParams) {
      this.codecParams = codecParams == null ? JsonObject.empty() : codecParams;
      return this;
    }

    public Builder spans(List<Span> spans) {
      this.spans = spans;
      return this;
    }

    public Builder singleSpan(Span span) {
      this.spans = Collections.singletonList(Objects.requireNonNull(span, "span"));
      return this;
    }

    public Builder origRawSha256(String sha256) {
      this.origRawSha256 = sha256;
      return this;
    }

    public Builder origDecodedSha256(String sha256) {
      this.origDecodedSha256 = sha256;
      return this;
    }

    public Builder rawBlobRef(String ref) {
      this.rawBlobRef = ref;
      return this;
    }

    public Builder pinned(boolean pinned) {
      this.pinned = pinned;
      return this;
    }

    public Builder relocatable(Relocatability relocatable) {
      this.relocatable = relocatable;
      return this;
    }

    public Builder allowedPools(List<String> allowedPools) {
      this.allowedPools = allowedPools;
      return this;
    }

    public Builder alignment(int alignment) {
      this.alignment = alignment;
      return this;
    }

    public Builder crossing(CrossingPolicy crossing) {
      this.crossing = crossing;
      return this;
    }

    public Builder excludeHalfbankOffsets(List<Integer> offsets) {
      this.excludeHalfbankOffsets = offsets;
      return this;
    }

    public Builder sramReferenced(boolean sramReferenced) {
      this.sramReferenced = sramReferenced;
      return this;
    }

    public Atom build() {
      return new Atom(
          id,
          kind,
          contentRef,
          codec,
          codecParams,
          spans,
          origRawSha256,
          origDecodedSha256,
          rawBlobRef,
          pinned,
          relocatable,
          allowedPools,
          alignment,
          crossing,
          excludeHalfbankOffsets,
          sramReferenced);
    }
  }
}
