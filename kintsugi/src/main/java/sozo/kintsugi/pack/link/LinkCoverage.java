package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.HexUtil;

/**
 * Deterministic relocation-coverage breakdown and exact piecewise-linear {@code [spans]} byte
 * mapping emitted into the {@code .map} sidecar by {@link RomLinker}.
 *
 * <p>Contract (backward-compatible additions to {@code .map}):
 *
 * <ul>
 *   <li>{@code [spans]}: sorted ascending by {@code (new_off, old_off, atom_id)}, one line per
 *       contiguous mapped slice of every non-empty live atom: {@code 0x<new_off> 0x<old_off> <len>
 *       <bus_view> <kind> <atom_id>}. Slices with no original base-ROM byte (new mod atoms or grown
 *       tails) emit literal {@code none} for {@code old_off} (represented as {@code -1}).
 *   <li>{@code [coverage]}: totals for {@code moved}, {@code unmoved_movable}, {@code pinned},
 *       {@code padding}, and {@code total} (atoms and bytes, plus {@code shared_overlap_bytes},
 *       {@code base_rom_bytes}, {@code target_rom_bytes}, and optional {@code gap_bytes}), followed
 *       by per-{@code (kind, codec, pin_reason)} rows sorted ascending.
 * </ul>
 */
public final class LinkCoverage {
  /** Atom count and byte total for a single coverage bucket. */
  public record CountBytes(int atoms, long bytes) {
    public CountBytes {
      if (atoms < 0 || bytes < 0) {
        throw new IllegalArgumentException(
            "Negative CountBytes: atoms=" + atoms + " bytes=" + bytes);
      }
    }

    public static final CountBytes ZERO = new CountBytes(0, 0L);
  }

  /**
   * Single contiguous byte-mapping slice from placed physical ROM offset {@code newOff} back to
   * original base-ROM offset {@code oldOff} ({@code -1} when newly added with no prior byte).
   */
  public record SpanMapping(
      int newOff, int oldOff, int length, BusView busView, String kind, String atomId)
      implements Comparable<SpanMapping> {
    public SpanMapping {
      if (newOff < 0) {
        throw new IllegalArgumentException("Negative newOff: " + newOff);
      }
      if (oldOff < -1) {
        throw new IllegalArgumentException("Invalid oldOff: " + oldOff);
      }
      if (length <= 0) {
        throw new IllegalArgumentException("SpanMapping length must be > 0: " + length);
      }
      Objects.requireNonNull(busView, "busView");
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(atomId, "atomId");
    }

    public int newEndExclusive() {
      return newOff + length;
    }

    public boolean hasOldOffset() {
      return oldOff >= 0;
    }

    public String formatLine() {
      return HexUtil.formatOffset(newOff)
          + " "
          + (oldOff >= 0 ? HexUtil.formatOffset(oldOff) : "none")
          + " "
          + length
          + " "
          + busView.name()
          + " "
          + kind
          + " "
          + atomId;
    }

    @Override
    public int compareTo(SpanMapping other) {
      int c = Integer.compare(this.newOff, other.newOff);
      if (c != 0) {
        return c;
      }
      c = Integer.compare(this.oldOff, other.oldOff);
      if (c != 0) {
        return c;
      }
      return Hashes.compareUtf8Unsigned(this.atomId, other.atomId);
    }
  }

  /** Per-{@code (kind, codec, pinReason)} breakdown row in {@code [coverage]}. */
  public record BreakdownRow(
      String kind,
      String codec,
      String pinReason,
      CountBytes moved,
      CountBytes unmovedMovable,
      CountBytes pinned,
      CountBytes padding)
      implements Comparable<BreakdownRow> {
    public BreakdownRow {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(codec, "codec");
      Objects.requireNonNull(pinReason, "pinReason");
      Objects.requireNonNull(moved, "moved");
      Objects.requireNonNull(unmovedMovable, "unmovedMovable");
      Objects.requireNonNull(pinned, "pinned");
      Objects.requireNonNull(padding, "padding");
    }

    public int totalAtoms() {
      return moved.atoms() + unmovedMovable.atoms() + pinned.atoms() + padding.atoms();
    }

    public long totalBytes() {
      return moved.bytes() + unmovedMovable.bytes() + pinned.bytes() + padding.bytes();
    }

    @Override
    public int compareTo(BreakdownRow other) {
      int c = Hashes.compareUtf8Unsigned(this.kind, other.kind);
      if (c != 0) {
        return c;
      }
      c = Hashes.compareUtf8Unsigned(this.codec, other.codec);
      if (c != 0) {
        return c;
      }
      return Hashes.compareUtf8Unsigned(this.pinReason, other.pinReason);
    }
  }

  private final int baseRomSize;
  private final int targetRomSize;
  private final long sharedOverlapBytes;
  private final Long shuffleSeed;
  private final int padMin;
  private final int padMax;
  private final int shuffleAttempt;
  private final String shuffleStrategy;
  private final long gapBytesInserted;
  private final int atomsWithReducedGap;
  private final CountBytes moved;
  private final CountBytes unmovedMovable;
  private final CountBytes pinned;
  private final CountBytes padding;
  private final CountBytes total;
  private final List<SpanMapping> spans;
  private final List<BreakdownRow> breakdown;
  private final Map<String, CountBytes> byPinReason;
  private final Map<String, CountBytes> byKind;

  public LinkCoverage(
      int baseRomSize,
      int targetRomSize,
      long sharedOverlapBytes,
      Long shuffleSeed,
      int padMin,
      int padMax,
      int shuffleAttempt,
      String shuffleStrategy,
      long gapBytesInserted,
      int atomsWithReducedGap,
      CountBytes moved,
      CountBytes unmovedMovable,
      CountBytes pinned,
      CountBytes padding,
      List<SpanMapping> spans,
      List<BreakdownRow> breakdown) {
    this.baseRomSize = baseRomSize;
    this.targetRomSize = targetRomSize;
    this.sharedOverlapBytes = sharedOverlapBytes;
    this.shuffleSeed = shuffleSeed;
    this.padMin = padMin;
    this.padMax = padMax;
    this.shuffleAttempt = shuffleAttempt;
    this.shuffleStrategy = shuffleStrategy;
    this.gapBytesInserted = gapBytesInserted;
    this.atomsWithReducedGap = atomsWithReducedGap;
    this.moved = Objects.requireNonNull(moved, "moved");
    this.unmovedMovable = Objects.requireNonNull(unmovedMovable, "unmovedMovable");
    this.pinned = Objects.requireNonNull(pinned, "pinned");
    this.padding = Objects.requireNonNull(padding, "padding");
    this.total =
        new CountBytes(
            moved.atoms() + unmovedMovable.atoms() + pinned.atoms() + padding.atoms(),
            moved.bytes() + unmovedMovable.bytes() + pinned.bytes() + padding.bytes());

    List<SpanMapping> sortedSpans =
        spans == null ? Collections.emptyList() : new ArrayList<>(spans);
    if (!sortedSpans.isEmpty()) {
      Collections.sort(sortedSpans);
    }
    this.spans = Collections.unmodifiableList(sortedSpans);

    List<BreakdownRow> sortedRows =
        breakdown == null ? Collections.emptyList() : new ArrayList<>(breakdown);
    if (!sortedRows.isEmpty()) {
      Collections.sort(sortedRows);
    }
    this.breakdown = Collections.unmodifiableList(sortedRows);

    Map<String, long[]> reasonAcc = new LinkedHashMap<>();
    Map<String, long[]> kindAcc = new LinkedHashMap<>();
    for (BreakdownRow row : sortedRows) {
      long[] r = reasonAcc.computeIfAbsent(row.pinReason(), k -> new long[2]);
      r[0] += row.totalAtoms();
      r[1] += row.totalBytes();
      long[] k = kindAcc.computeIfAbsent(row.kind(), key -> new long[2]);
      k[0] += row.totalAtoms();
      k[1] += row.totalBytes();
    }
    this.byPinReason = freezeSortedMap(reasonAcc);
    this.byKind = freezeSortedMap(kindAcc);
  }

  private static Map<String, CountBytes> freezeSortedMap(Map<String, long[]> acc) {
    if (acc.isEmpty()) {
      return Collections.emptyMap();
    }
    List<String> keys = new ArrayList<>(acc.keySet());
    keys.sort(
        new Comparator<String>() {
          @Override
          public int compare(String a, String b) {
            return Hashes.compareUtf8Unsigned(a, b);
          }
        });
    Map<String, CountBytes> out = new LinkedHashMap<>(keys.size() * 2 + 1);
    for (String k : keys) {
      long[] v = acc.get(k);
      out.put(k, new CountBytes((int) v[0], v[1]));
    }
    return Collections.unmodifiableMap(out);
  }

  public int baseRomSize() {
    return baseRomSize;
  }

  public int targetRomSize() {
    return targetRomSize;
  }

  public long sharedOverlapBytes() {
    return sharedOverlapBytes;
  }

  public Long shuffleSeed() {
    return shuffleSeed;
  }

  public boolean isShuffled() {
    return shuffleSeed != null;
  }

  public int padMin() {
    return padMin;
  }

  public int padMax() {
    return padMax;
  }

  public int shuffleAttempt() {
    return shuffleAttempt;
  }

  public String shuffleStrategy() {
    return shuffleStrategy;
  }

  public long gapBytesInserted() {
    return gapBytesInserted;
  }

  public int atomsWithReducedGap() {
    return atomsWithReducedGap;
  }

  public CountBytes moved() {
    return moved;
  }

  public CountBytes unmovedMovable() {
    return unmovedMovable;
  }

  public CountBytes pinned() {
    return pinned;
  }

  public CountBytes padding() {
    return padding;
  }

  public CountBytes total() {
    return total;
  }

  public List<SpanMapping> spans() {
    return spans;
  }

  public List<BreakdownRow> breakdown() {
    return breakdown;
  }

  public Map<String, CountBytes> byPinReason() {
    return byPinReason;
  }

  public Map<String, CountBytes> byKind() {
    return byKind;
  }

  /** Formats the {@code [coverage]} section (including header line, LF terminated). */
  public String formatCoverageSection() {
    StringBuilder sb = new StringBuilder(512 + breakdown.size() * 72);
    appendCoverageSection(sb);
    return sb.toString();
  }

  void appendSpansSection(StringBuilder sb) {
    sb.append("[spans]\n");
    for (SpanMapping sm : spans) {
      sb.append(sm.formatLine()).append('\n');
    }
  }

  void appendCoverageSection(StringBuilder sb) {
    double denom = Math.max(1.0, baseRomSize);
    sb.append("[coverage]\n");
    appendTotalLine(sb, "moved", moved, denom);
    appendTotalLine(sb, "unmoved_movable", unmovedMovable, denom);
    appendTotalLine(sb, "pinned", pinned, denom);
    appendTotalLine(sb, "padding", padding, denom);
    sb.append(
        String.format(
            Locale.ROOT,
            "total atoms=%d bytes=%d shared_overlap_bytes=%d base_rom_bytes=%d target_rom_bytes=%d\n",
            total.atoms(),
            total.bytes(),
            sharedOverlapBytes,
            baseRomSize,
            targetRomSize));
    if (shuffleSeed != null) {
      sb.append(
          String.format(
              Locale.ROOT,
              "shuffle seed=%d pad=%d-%d strategy=%s attempt=%d gap_bytes=%d reduced_gap_atoms=%d\n",
              shuffleSeed.longValue(),
              padMin,
              padMax,
              shuffleStrategy != null ? shuffleStrategy : "NONE",
              shuffleAttempt,
              gapBytesInserted,
              atomsWithReducedGap));
    }
    sb.append(
        "; breakdown kind codec pin_reason moved_atoms moved_bytes unmoved_atoms unmoved_bytes "
            + "pinned_atoms pinned_bytes padding_atoms padding_bytes\n");
    for (BreakdownRow row : breakdown) {
      sb.append(
          String.format(
              Locale.ROOT,
              "row %s %s %s %d %d %d %d %d %d %d %d\n",
              row.kind(),
              row.codec(),
              row.pinReason(),
              row.moved().atoms(),
              row.moved().bytes(),
              row.unmovedMovable().atoms(),
              row.unmovedMovable().bytes(),
              row.pinned().atoms(),
              row.pinned().bytes(),
              row.padding().atoms(),
              row.padding().bytes()));
    }
  }

  private static void appendTotalLine(StringBuilder sb, String label, CountBytes cb, double denom) {
    sb.append(
        String.format(
            Locale.ROOT,
            "%s atoms=%d bytes=%d pct=%.2f%%\n",
            label,
            cb.atoms(),
            cb.bytes(),
            (100.0 * cb.bytes()) / denom));
  }

  /**
   * Parses the {@code [spans]} section out of a formatted {@code .map} document.
   *
   * <p>Accepts both {@code none} and {@code 0x-1} as the sentinel for newly added slices with no
   * original base-ROM offset.
   */
  public static List<SpanMapping> parseSpans(String mapText) {
    Objects.requireNonNull(mapText, "mapText");
    List<SpanMapping> out = new ArrayList<>();
    boolean inSpans = false;
    int len = mapText.length();
    int lineStart = 0;
    while (lineStart <= len) {
      int nl = mapText.indexOf('\n', lineStart);
      int lineEnd = nl < 0 ? len : nl;
      if (lineEnd > lineStart && mapText.charAt(lineEnd - 1) == '\r') {
        lineEnd--;
      }
      String line = mapText.substring(lineStart, lineEnd).trim();
      if (!line.isEmpty() && line.charAt(0) != ';') {
        if (line.charAt(0) == '[' && line.charAt(line.length() - 1) == ']') {
          inSpans = "[spans]".equals(line);
        } else if (inSpans) {
          out.add(parseSpanLine(line));
        }
      }
      if (nl < 0) {
        break;
      }
      lineStart = nl + 1;
    }
    return Collections.unmodifiableList(out);
  }

  private static SpanMapping parseSpanLine(String line) {
    String[] parts = line.split("\\s+");
    if (parts.length != 6) {
      throw new IllegalArgumentException("Malformed [spans] line (expected 6 fields): " + line);
    }
    int newOff = HexUtil.parseHexInt(parts[0]);
    int oldOff;
    if ("none".equals(parts[1]) || "0x-1".equalsIgnoreCase(parts[1])) {
      oldOff = -1;
    } else {
      oldOff = HexUtil.parseHexInt(parts[1]);
    }
    int length;
    try {
      length = Integer.parseInt(parts[2]);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid span length in [spans] line: " + line, e);
    }
    BusView bv;
    try {
      bv = BusView.valueOf(parts[3]);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid bus_view in [spans] line: " + line, e);
    }
    return new SpanMapping(newOff, oldOff, length, bv, parts[4], parts[5]);
  }
}
