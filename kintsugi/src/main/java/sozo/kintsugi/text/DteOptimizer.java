package sozo.kintsugi.text;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * Deterministic frequency-driven Dual-Tile Encoding (DTE) and tiered dictionary optimizer.
 *
 * <p>Preserves delimited control tags (such as {@code [PAGE]}, {@code [VAR:00]}, or {@code
 * {color:0}}) verbatim and never forms dictionary pairs inside or across tag boundaries or across
 * separate strings. Pair counts match exact left-to-right non-overlapping replacement (for example,
 * {@code "aaaa"} counts as two {@code "aa"} pairs, and {@code "aaa"} counts as one), so reported
 * savings match the compressed output precisely.
 *
 * <p>Every {@link #compress(List, Config)} call asserts strict lossless round-trip decompression on
 * all input strings before returning.
 */
public final class DteOptimizer {
  private DteOptimizer() {}

  /** Single element in a compressed token stream or dictionary entry side. */
  public sealed interface Token permits LiteralToken, SlotToken, TagToken {}

  /** Uncompressed Unicode code point. */
  public record LiteralToken(int codePoint) implements Token {
    public LiteralToken {
      if (!Character.isValidCodePoint(codePoint)) {
        throw new IllegalArgumentException("Invalid Unicode code point: " + codePoint);
      }
    }
  }

  /** Dictionary slot reference assigned by the optimizer. */
  public record SlotToken(int slotId) implements Token {}

  /** Verbatim control tag preserved without compression. */
  public record TagToken(String text) implements Token {
    public TagToken {
      Objects.requireNonNull(text, "text");
    }
  }

  /** One learned dictionary slot. */
  public record Entry(
      int slotId,
      Token left,
      Token right,
      String expansion,
      int occurrences,
      int grossSavings,
      int netSavings) {
    public Entry {
      Objects.requireNonNull(left, "left");
      Objects.requireNonNull(right, "right");
      Objects.requireNonNull(expansion, "expansion");
      if (left instanceof TagToken || right instanceof TagToken) {
        throw new IllegalArgumentException("Dictionary entry cannot reference a control tag");
      }
    }
  }

  /** Compressed representation of one input string. */
  public record CompressedString(
      List<Token> tokens, int originalCodePoints, int compressedUnits, int tagCount) {
    public CompressedString {
      Objects.requireNonNull(tokens, "tokens");
      tokens = Collections.unmodifiableList(new ArrayList<>(tokens));
    }

    /** Formats tokens into a display/export string using {@code slotFormatter} for slot IDs. */
    public String format(IntFunction<String> slotFormatter) {
      Objects.requireNonNull(slotFormatter, "slotFormatter");
      StringBuilder sb = new StringBuilder();
      for (Token tok : tokens) {
        if (tok instanceof LiteralToken lit) {
          sb.appendCodePoint(lit.codePoint());
        } else if (tok instanceof SlotToken slot) {
          sb.append(slotFormatter.apply(slot.slotId()));
        } else if (tok instanceof TagToken tag) {
          sb.append(tag.text());
        }
      }
      return sb.toString();
    }
  }

  /** Aggregate byte/unit savings report for one optimization run. */
  public record Report(
      int originalUnits,
      int compressedBodyUnits,
      int dictionaryOverheadUnits,
      int totalCompressedUnits,
      int grossBytesSaved,
      int netBytesSaved,
      int slotsUsed,
      int slotsAvailable,
      int tagCount) {}

  /** Output of {@link #compress(List, Config)}. */
  public record Result(List<Entry> dictionary, List<CompressedString> encoded, Report report) {
    public Result {
      dictionary = Collections.unmodifiableList(new ArrayList<>(dictionary));
      encoded = Collections.unmodifiableList(new ArrayList<>(encoded));
      Objects.requireNonNull(report, "report");
    }

    /** Returns an ordered map of {@code slotId -> fully expanded string}. */
    public Map<Integer, String> expansionMap() {
      Map<Integer, String> map = new LinkedHashMap<>(dictionary.size() * 2);
      for (Entry e : dictionary) {
        map.put(e.slotId(), e.expansion());
      }
      return Collections.unmodifiableMap(map);
    }
  }

  /** Optimizer configuration. */
  public static final class Config {
    private final List<Integer> slotIds;
    private final List<TagDelimiter> delimiters;
    private final boolean tiered;
    private final int dictionaryOverheadPerEntry;
    private final int minNetSavingsPerEntry;
    private final int literalUnitCost;
    private final int slotUnitCost;

    private Config(Builder b) {
      this.slotIds = Collections.unmodifiableList(new ArrayList<>(b.slotIds));
      this.delimiters = Collections.unmodifiableList(new ArrayList<>(b.delimiters));
      this.tiered = b.tiered;
      this.dictionaryOverheadPerEntry = b.dictionaryOverheadPerEntry;
      this.minNetSavingsPerEntry = b.minNetSavingsPerEntry;
      this.literalUnitCost = b.literalUnitCost;
      this.slotUnitCost = b.slotUnitCost;
    }

    public static Builder builder() {
      return new Builder();
    }

    public List<Integer> slotIds() {
      return slotIds;
    }

    public List<TagDelimiter> delimiters() {
      return delimiters;
    }

    public boolean tiered() {
      return tiered;
    }

    public int dictionaryOverheadPerEntry() {
      return dictionaryOverheadPerEntry;
    }

    public int minNetSavingsPerEntry() {
      return minNetSavingsPerEntry;
    }

    public int literalUnitCost() {
      return literalUnitCost;
    }

    public int slotUnitCost() {
      return slotUnitCost;
    }

    public static final class Builder {
      private List<Integer> slotIds = rangeSlots(0x80, 0x80);
      private List<TagDelimiter> delimiters = TagDelimiter.DEFAULT;
      private boolean tiered;
      private int dictionaryOverheadPerEntry = 2;
      private int minNetSavingsPerEntry = 1;
      private int literalUnitCost = 1;
      private int slotUnitCost = 1;

      private Builder() {}

      /** Assigns a contiguous range of {@code count} slot IDs starting at {@code firstSlotId}. */
      public Builder slotRange(int firstSlotId, int count) {
        this.slotIds = rangeSlots(firstSlotId, count);
        return this;
      }

      /** Assigns an explicit ordered list of unique slot IDs. */
      public Builder slotIds(List<Integer> ids) {
        Objects.requireNonNull(ids, "slotIds");
        Set<Integer> seen = new HashSet<>();
        List<Integer> copy = new ArrayList<>(ids.size());
        for (Integer id : ids) {
          Objects.requireNonNull(id, "slotId");
          if (!seen.add(id)) {
            throw new IllegalArgumentException("Duplicate DTE slot ID: " + id);
          }
          copy.add(id);
        }
        this.slotIds = copy;
        return this;
      }

      public Builder delimiters(List<TagDelimiter> delimiters) {
        Objects.requireNonNull(delimiters, "delimiters");
        for (TagDelimiter d : delimiters) {
          Objects.requireNonNull(d, "delimiter");
        }
        this.delimiters = new ArrayList<>(delimiters);
        return this;
      }

      /**
       * When {@code true}, previously assigned slots may participate in later pairs (tiered /
       * recursive DTE). When {@code false} (default), every entry is strictly two literal code
       * points.
       */
      public Builder tiered(boolean tiered) {
        this.tiered = tiered;
        return this;
      }

      /** Per-entry ROM table overhead in units/bytes (default {@code 2}). */
      public Builder dictionaryOverheadPerEntry(int overhead) {
        if (overhead < 0) {
          throw new IllegalArgumentException("dictionaryOverheadPerEntry must be >= 0: " + overhead);
        }
        this.dictionaryOverheadPerEntry = overhead;
        return this;
      }

      /** Minimum net savings required to allocate an additional slot (default {@code 1}). */
      public Builder minNetSavingsPerEntry(int minNetSavings) {
        this.minNetSavingsPerEntry = minNetSavings;
        return this;
      }

      /** Encoded unit cost per literal code point (default {@code 1}). */
      public Builder literalUnitCost(int cost) {
        if (cost <= 0) {
          throw new IllegalArgumentException("literalUnitCost must be > 0: " + cost);
        }
        this.literalUnitCost = cost;
        return this;
      }

      /** Encoded unit cost per dictionary slot token (default {@code 1}). */
      public Builder slotUnitCost(int cost) {
        if (cost <= 0) {
          throw new IllegalArgumentException("slotUnitCost must be > 0: " + cost);
        }
        this.slotUnitCost = cost;
        return this;
      }

      public Config build() {
        return new Config(this);
      }

      private static List<Integer> rangeSlots(int first, int count) {
        if (count < 0) {
          throw new IllegalArgumentException("Slot count must be >= 0: " + count);
        }
        List<Integer> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
          list.add(first + i);
        }
        return list;
      }
    }
  }

  // Internal symbol encoding:
  //   symbol >= 0  -> Unicode code point
  //   symbol < 0   -> learned dictionary slot at index (-1 - symbol)
  private static int slotSymbol(int dictIndex) {
    return -1 - dictIndex;
  }

  private static boolean isSlotSymbol(int sym) {
    return sym < 0;
  }

  private static int dictIndex(int sym) {
    return -1 - sym;
  }

  private static long packPair(int left, int right) {
    return (((long) left) << 32) | (right & 0xFFFFFFFFL);
  }

  private static int compareSymbols(int a, int b) {
    boolean aSlot = isSlotSymbol(a);
    boolean bSlot = isSlotSymbol(b);
    if (aSlot != bSlot) {
      return aSlot ? 1 : -1;
    }
    if (!aSlot) {
      return Integer.compare(a, b);
    }
    return Integer.compare(dictIndex(a), dictIndex(b));
  }

  private static int comparePairs(int al, int ar, int bl, int br) {
    int cmp = compareSymbols(al, bl);
    return cmp != 0 ? cmp : compareSymbols(ar, br);
  }

  private static final class ParsedString {
    final List<String> tags = new ArrayList<>();
    final List<int[]> runs = new ArrayList<>();
    // Positive i -> runs.get(i - 1); negative -i -> tags.get(i - 1).
    final int[] order;
    final int originalCodePoints;

    ParsedString(String input, List<TagDelimiter> delimiters) {
      List<ControlTagScanner.Segment> segs = ControlTagScanner.scan(input, delimiters);
      this.order = new int[segs.size()];
      int cpCount = 0;
      for (int i = 0; i < segs.size(); i++) {
        ControlTagScanner.Segment seg = segs.get(i);
        if (seg.isTag()) {
          tags.add(seg.text());
          order[i] = -tags.size();
        } else {
          int[] cps = seg.text().codePoints().toArray();
          runs.add(cps);
          order[i] = runs.size();
          cpCount += cps.length;
        }
      }
      this.originalCodePoints = cpCount;
    }
  }

  /**
   * Trains a deterministic DTE/tiered dictionary over {@code inputs}, encodes all strings, and
   * verifies lossless round-trip decompression.
   */
  public static Result compress(List<String> inputs, Config config) {
    Objects.requireNonNull(inputs, "inputs");
    Objects.requireNonNull(config, "config");

    List<ParsedString> parsed = new ArrayList<>(inputs.size());
    int totalOriginalCp = 0;
    int totalTags = 0;
    for (String s : inputs) {
      Objects.requireNonNull(s, "input string");
      ParsedString ps = new ParsedString(s, config.delimiters());
      parsed.add(ps);
      totalOriginalCp += ps.originalCodePoints;
      totalTags += ps.tags.size();
    }

    List<Entry> dictionary = new ArrayList<>();
    List<String> expansions = new ArrayList<>();
    int litCost = config.literalUnitCost();
    int slotCost = config.slotUnitCost();
    int overhead = config.dictionaryOverheadPerEntry();
    int minNet = config.minNetSavingsPerEntry();
    boolean tiered = config.tiered();

    Map<Long, Integer> counts = new HashMap<>();
    for (int slotId : config.slotIds()) {
      counts.clear();
      // Count non-overlapping left-to-right occurrences per pair inside every literal run.
      for (ParsedString ps : parsed) {
        for (int[] run : ps.runs) {
          if (run.length < 2) {
            continue;
          }
          long lastIdenticalKey = Long.MIN_VALUE;
          int lastIdenticalPos = -2;
          for (int i = 0; i < run.length - 1; i++) {
            int a = run[i];
            int b = run[i + 1];
            if (!tiered && (isSlotSymbol(a) || isSlotSymbol(b))) {
              continue;
            }
            long key = packPair(a, b);
            if (a == b && key == lastIdenticalKey && i == lastIdenticalPos + 1) {
              continue;
            }
            counts.merge(key, 1, Integer::sum);
            if (a == b) {
              lastIdenticalKey = key;
              lastIdenticalPos = i;
            }
          }
        }
      }

      if (counts.isEmpty()) {
        break;
      }

      boolean found = false;
      int bestLeft = 0;
      int bestRight = 0;
      int bestOcc = 0;
      int bestGross = 0;
      int bestNet = 0;

      for (Map.Entry<Long, Integer> e : counts.entrySet()) {
        long key = e.getKey();
        int left = (int) (key >>> 32);
        int right = (int) key;
        int occ = e.getValue();
        int perOccSavings =
            (isSlotSymbol(left) ? slotCost : litCost)
                + (isSlotSymbol(right) ? slotCost : litCost)
                - slotCost;
        if (perOccSavings <= 0) {
          continue;
        }
        int gross = Math.multiplyExact(occ, perOccSavings);
        int net = gross - overhead;
        if (net < minNet) {
          continue;
        }
        if (!found
            || net > bestNet
            || (net == bestNet && comparePairs(left, right, bestLeft, bestRight) < 0)) {
          found = true;
          bestLeft = left;
          bestRight = right;
          bestOcc = occ;
          bestGross = gross;
          bestNet = net;
        }
      }

      if (!found) {
        break;
      }

      int newIndex = dictionary.size();
      int newSym = slotSymbol(newIndex);
      int replaced = 0;
      for (ParsedString ps : parsed) {
        for (int r = 0; r < ps.runs.size(); r++) {
          int[] run = ps.runs.get(r);
          if (run.length < 2) {
            continue;
          }
          int hits = countAndCheck(run, bestLeft, bestRight);
          if (hits == 0) {
            continue;
          }
          ps.runs.set(r, replacePair(run, bestLeft, bestRight, newSym, hits));
          replaced += hits;
        }
      }
      if (replaced != bestOcc) {
        throw new IllegalStateException(
            "Internal DTE count mismatch: expected " + bestOcc + ", replaced " + replaced);
      }

      Token leftTok = toToken(bestLeft, dictionary);
      Token rightTok = toToken(bestRight, dictionary);
      String expansion = symbolText(bestLeft, expansions) + symbolText(bestRight, expansions);
      expansions.add(expansion);
      dictionary.add(new Entry(slotId, leftTok, rightTok, expansion, bestOcc, bestGross, bestNet));
    }

    int originalUnits = Math.multiplyExact(totalOriginalCp, litCost);
    int compressedBodyUnits = 0;
    List<CompressedString> encoded = new ArrayList<>(parsed.size());
    for (ParsedString ps : parsed) {
      List<Token> tokens = new ArrayList<>();
      int units = 0;
      for (int ref : ps.order) {
        if (ref < 0) {
          tokens.add(new TagToken(ps.tags.get(-ref - 1)));
        } else {
          int[] run = ps.runs.get(ref - 1);
          for (int sym : run) {
            tokens.add(toToken(sym, dictionary));
            units += isSlotSymbol(sym) ? slotCost : litCost;
          }
        }
      }
      compressedBodyUnits += units;
      encoded.add(new CompressedString(tokens, ps.originalCodePoints, units, ps.tags.size()));
    }

    int dictOverhead = Math.multiplyExact(dictionary.size(), overhead);
    int totalCompressed = compressedBodyUnits + dictOverhead;
    int grossSaved = originalUnits - compressedBodyUnits;
    int netSaved = originalUnits - totalCompressed;
    Report report =
        new Report(
            originalUnits,
            compressedBodyUnits,
            dictOverhead,
            totalCompressed,
            grossSaved,
            netSaved,
            dictionary.size(),
            config.slotIds().size(),
            totalTags);
    Result result = new Result(dictionary, encoded, report);

    // Strict lossless round-trip assertion.
    Map<Integer, String> map = result.expansionMap();
    for (int i = 0; i < inputs.size(); i++) {
      String restored = decompress(encoded.get(i), map);
      if (!inputs.get(i).equals(restored)) {
        throw new IllegalStateException(
            String.format(
                Locale.ROOT,
                "DTE lossless round-trip failed at index %d (expected len %d, got len %d)",
                i,
                inputs.get(i).length(),
                restored.length()));
      }
    }
    return result;
  }

  /** Encodes a single string using an existing dictionary in entry order (matching training). */
  public static CompressedString compress(
      String input, List<Entry> dictionary, List<TagDelimiter> delimiters) {
    Objects.requireNonNull(input, "input");
    Objects.requireNonNull(dictionary, "dictionary");
    Objects.requireNonNull(delimiters, "delimiters");

    Map<Integer, Integer> slotToIndex = new HashMap<>(dictionary.size() * 2);
    for (int i = 0; i < dictionary.size(); i++) {
      Entry e = Objects.requireNonNull(dictionary.get(i), "dictionary entry");
      if (slotToIndex.put(e.slotId(), i) != null) {
        throw new IllegalArgumentException("Duplicate slot ID in dictionary: " + e.slotId());
      }
    }

    ParsedString ps = new ParsedString(input, delimiters);
    for (int i = 0; i < dictionary.size(); i++) {
      Entry e = dictionary.get(i);
      int leftSym = fromToken(e.left(), slotToIndex);
      int rightSym = fromToken(e.right(), slotToIndex);
      int newSym = slotSymbol(i);
      for (int r = 0; r < ps.runs.size(); r++) {
        int[] run = ps.runs.get(r);
        int hits = countAndCheck(run, leftSym, rightSym);
        if (hits > 0) {
          ps.runs.set(r, replacePair(run, leftSym, rightSym, newSym, hits));
        }
      }
    }

    List<Token> tokens = new ArrayList<>();
    int units = 0;
    for (int ref : ps.order) {
      if (ref < 0) {
        tokens.add(new TagToken(ps.tags.get(-ref - 1)));
      } else {
        for (int sym : ps.runs.get(ref - 1)) {
          tokens.add(toToken(sym, dictionary));
          units++;
        }
      }
    }
    return new CompressedString(tokens, ps.originalCodePoints, units, ps.tags.size());
  }

  /** Decompresses a {@link CompressedString} using the trained {@link Entry} list. */
  public static String decompress(CompressedString encoded, List<Entry> dictionary) {
    Objects.requireNonNull(dictionary, "dictionary");
    Map<Integer, String> map = new HashMap<>(dictionary.size() * 2);
    for (Entry e : dictionary) {
      Objects.requireNonNull(e, "dictionary entry");
      if (map.put(e.slotId(), e.expansion()) != null) {
        throw new IllegalArgumentException("Duplicate slot ID in dictionary: " + e.slotId());
      }
    }
    return decompress(encoded, map);
  }

  /** Decompresses a {@link CompressedString} using an explicit {@code slotId -> expansion} map. */
  public static String decompress(CompressedString encoded, Map<Integer, String> expansions) {
    Objects.requireNonNull(encoded, "encoded");
    Objects.requireNonNull(expansions, "expansions");
    StringBuilder sb = new StringBuilder();
    for (Token tok : encoded.tokens()) {
      if (tok instanceof LiteralToken lit) {
        sb.appendCodePoint(lit.codePoint());
      } else if (tok instanceof SlotToken slot) {
        String exp = expansions.get(slot.slotId());
        if (exp == null) {
          throw new IllegalArgumentException("Unknown DTE slot ID: " + slot.slotId());
        }
        sb.append(exp);
      } else if (tok instanceof TagToken tag) {
        sb.append(tag.text());
      }
    }
    return sb.toString();
  }

  private static int countAndCheck(int[] run, int left, int right) {
    int hits = 0;
    for (int i = 0; i < run.length - 1; ) {
      if (run[i] == left && run[i + 1] == right) {
        hits++;
        i += 2;
      } else {
        i++;
      }
    }
    return hits;
  }

  private static int[] replacePair(int[] run, int left, int right, int replacement, int hits) {
    int[] next = new int[run.length - hits];
    int out = 0;
    for (int i = 0; i < run.length; ) {
      if (i + 1 < run.length && run[i] == left && run[i + 1] == right) {
        next[out++] = replacement;
        i += 2;
      } else {
        next[out++] = run[i++];
      }
    }
    return next;
  }

  private static Token toToken(int sym, List<Entry> dictionary) {
    if (isSlotSymbol(sym)) {
      return new SlotToken(dictionary.get(dictIndex(sym)).slotId());
    }
    return new LiteralToken(sym);
  }

  private static int fromToken(Token token, Map<Integer, Integer> slotToIndex) {
    if (token instanceof LiteralToken lit) {
      return lit.codePoint();
    }
    if (token instanceof SlotToken slot) {
      Integer idx = slotToIndex.get(slot.slotId());
      if (idx == null) {
        throw new IllegalArgumentException("Dictionary references unknown slot ID: " + slot.slotId());
      }
      return slotSymbol(idx);
    }
    throw new IllegalArgumentException("Dictionary entry cannot contain a control tag");
  }

  private static String symbolText(int sym, List<String> expansions) {
    if (isSlotSymbol(sym)) {
      return expansions.get(dictIndex(sym));
    }
    return new String(Character.toChars(sym));
  }
}
