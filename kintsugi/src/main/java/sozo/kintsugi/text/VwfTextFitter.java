package sozo.kintsugi.text;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntUnaryOperator;

/**
 * Deterministic pixel-width variable-width-font (VWF) word wrapper and box/page fitter.
 *
 * <p>Control tags (such as {@code [VAR:00]} or {@code {color:1}}) default to zero pixel width
 * unless overridden via {@link Config.Builder#tagWidthsPx(Map)}. Explicit newlines ({@code \n}) and
 * configured line-break / page-break tags split lines and pages deterministically. Over-wide
 * individual words are kept intact on their own line and reported as {@link OverflowKind#LINE_WIDTH}
 * diagnostics rather than silently truncated.
 */
public final class VwfTextFitter {
  private final Config config;

  public VwfTextFitter(Config config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public enum OverflowKind {
    LINE_WIDTH,
    PAGE_COUNT
  }

  public record Line(int index, String text, int widthPx, boolean overflows) {}

  public record Page(int index, List<Line> lines) {
    public Page {
      lines = Collections.unmodifiableList(new ArrayList<>(lines));
    }
  }

  public record Overflow(
      OverflowKind kind,
      int pageIndex,
      int lineIndex,
      int actual,
      int limit,
      String snippet,
      String message) {}

  public record FitResult(
      List<Page> pages, List<Overflow> overflows, int widestLinePx, int maxLinesUsed) {
    public FitResult {
      pages = Collections.unmodifiableList(new ArrayList<>(pages));
      overflows = Collections.unmodifiableList(new ArrayList<>(overflows));
    }

    /** Returns {@code true} when every line and page count fits within configured limits. */
    public boolean fits() {
      return overflows.isEmpty();
    }
  }

  /** Thrown by {@link #fitOrThrow(String)} when {@link FitResult#fits()} is {@code false}. */
  public static final class OverflowException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient FitResult result;

    public OverflowException(FitResult result) {
      super(formatMessage(result));
      this.result = result;
    }

    public FitResult result() {
      return result;
    }

    private static String formatMessage(FitResult result) {
      if (result.overflows().isEmpty()) {
        return "VWF text overflow";
      }
      return result.overflows().get(0).message()
          + (result.overflows().size() > 1
              ? " (+" + (result.overflows().size() - 1) + " more)"
              : "");
    }
  }

  public static final class Config {
    private final IntUnaryOperator glyphWidth;
    private final int maxLineWidthPx;
    private final int maxLinesPerPage;
    private final int maxPages;
    private final List<TagDelimiter> delimiters;
    private final Set<String> lineBreakTags;
    private final Set<String> pageBreakTags;
    private final Map<String, Integer> tagWidthsPx;

    private Config(Builder b) {
      this.glyphWidth = Objects.requireNonNull(b.glyphWidth, "glyphWidth");
      if (b.maxLineWidthPx <= 0) {
        throw new IllegalArgumentException("maxLineWidthPx must be > 0: " + b.maxLineWidthPx);
      }
      if (b.maxLinesPerPage <= 0) {
        throw new IllegalArgumentException("maxLinesPerPage must be > 0: " + b.maxLinesPerPage);
      }
      if (b.maxPages < 0) {
        throw new IllegalArgumentException("maxPages must be >= 0: " + b.maxPages);
      }
      this.maxLineWidthPx = b.maxLineWidthPx;
      this.maxLinesPerPage = b.maxLinesPerPage;
      this.maxPages = b.maxPages;
      this.delimiters = Collections.unmodifiableList(new ArrayList<>(b.delimiters));
      this.lineBreakTags = Collections.unmodifiableSet(new LinkedHashSet<>(b.lineBreakTags));
      this.pageBreakTags = Collections.unmodifiableSet(new LinkedHashSet<>(b.pageBreakTags));
      this.tagWidthsPx = Collections.unmodifiableMap(new HashMap<>(b.tagWidthsPx));
    }

    public static Builder builder() {
      return new Builder();
    }

    public IntUnaryOperator glyphWidth() {
      return glyphWidth;
    }

    public int maxLineWidthPx() {
      return maxLineWidthPx;
    }

    public int maxLinesPerPage() {
      return maxLinesPerPage;
    }

    public int maxPages() {
      return maxPages;
    }

    public List<TagDelimiter> delimiters() {
      return delimiters;
    }

    public Set<String> lineBreakTags() {
      return lineBreakTags;
    }

    public Set<String> pageBreakTags() {
      return pageBreakTags;
    }

    public Map<String, Integer> tagWidthsPx() {
      return tagWidthsPx;
    }

    public static final class Builder {
      private IntUnaryOperator glyphWidth = cp -> 8;
      private int maxLineWidthPx = 208;
      private int maxLinesPerPage = 3;
      private int maxPages;
      private List<TagDelimiter> delimiters = TagDelimiter.DEFAULT;
      private Set<String> lineBreakTags = Set.of("[NL]", "[BR]");
      private Set<String> pageBreakTags = Set.of("[PAGE]");
      private Map<String, Integer> tagWidthsPx = Collections.emptyMap();

      private Builder() {}

      public Builder glyphWidth(IntUnaryOperator glyphWidth) {
        this.glyphWidth = Objects.requireNonNull(glyphWidth, "glyphWidth");
        return this;
      }

      /** Configures glyph widths from a code-point map with a fallback {@code defaultWidthPx}. */
      public Builder glyphWidths(Map<Integer, Integer> widths, int defaultWidthPx) {
        Objects.requireNonNull(widths, "widths");
        if (defaultWidthPx < 0) {
          throw new IllegalArgumentException("defaultWidthPx must be >= 0: " + defaultWidthPx);
        }
        Map<Integer, Integer> copy = new HashMap<>(widths.size() * 2);
        for (Map.Entry<Integer, Integer> e : widths.entrySet()) {
          int w = Objects.requireNonNull(e.getValue(), "glyph width");
          if (w < 0) {
            throw new IllegalArgumentException("Glyph width must be >= 0 for code point " + e.getKey());
          }
          copy.put(Objects.requireNonNull(e.getKey(), "code point"), w);
        }
        this.glyphWidth = cp -> copy.getOrDefault(cp, defaultWidthPx);
        return this;
      }

      public Builder maxLineWidthPx(int maxLineWidthPx) {
        this.maxLineWidthPx = maxLineWidthPx;
        return this;
      }

      public Builder maxLinesPerPage(int maxLinesPerPage) {
        this.maxLinesPerPage = maxLinesPerPage;
        return this;
      }

      /** Optional maximum number of pages ({@code 0} means unbounded). */
      public Builder maxPages(int maxPages) {
        this.maxPages = maxPages;
        return this;
      }

      public Builder delimiters(List<TagDelimiter> delimiters) {
        this.delimiters = new ArrayList<>(Objects.requireNonNull(delimiters, "delimiters"));
        return this;
      }

      public Builder lineBreakTags(Set<String> tags) {
        this.lineBreakTags = new LinkedHashSet<>(Objects.requireNonNull(tags, "lineBreakTags"));
        return this;
      }

      public Builder pageBreakTags(Set<String> tags) {
        this.pageBreakTags = new LinkedHashSet<>(Objects.requireNonNull(tags, "pageBreakTags"));
        return this;
      }

      public Builder tagWidthsPx(Map<String, Integer> widths) {
        Objects.requireNonNull(widths, "tagWidthsPx");
        Map<String, Integer> copy = new HashMap<>(widths.size() * 2);
        for (Map.Entry<String, Integer> e : widths.entrySet()) {
          int w = Objects.requireNonNull(e.getValue(), "tag width");
          if (w < 0) {
            throw new IllegalArgumentException("Tag width must be >= 0 for tag " + e.getKey());
          }
          copy.put(Objects.requireNonNull(e.getKey(), "tag"), w);
        }
        this.tagWidthsPx = copy;
        return this;
      }

      public Config build() {
        return new Config(this);
      }
    }
  }

  private enum AtomKind {
    WORD,
    SPACE,
    LINE_BREAK,
    PAGE_BREAK
  }

  private record Atom(AtomKind kind, String text, int widthPx) {}

  /** Measures the rendered pixel width of a single line, ignoring zero-width control tags. */
  public int measurePx(String text) {
    Objects.requireNonNull(text, "text");
    int width = 0;
    for (ControlTagScanner.Segment seg : ControlTagScanner.scan(text, config.delimiters())) {
      if (seg.isTag()) {
        width = Math.addExact(width, config.tagWidthsPx().getOrDefault(seg.text(), 0));
      } else {
        width = Math.addExact(width, measurePlain(seg.text()));
      }
    }
    return width;
  }

  /** Wraps and paginates {@code text} according to this fitter's configuration. */
  public FitResult fit(String text) {
    Objects.requireNonNull(text, "text");
    List<Atom> atoms = tokenize(text);

    List<Page> pages = new ArrayList<>();
    List<Line> currentPage = new ArrayList<>();
    List<Overflow> overflows = new ArrayList<>();

    StringBuilder lineBuf = new StringBuilder();
    int lineWidth = 0;
    boolean lineStarted = false;
    StringBuilder pendingSpace = new StringBuilder();
    int pendingSpaceWidth = 0;
    int widest = 0;

    for (Atom atom : atoms) {
      switch (atom.kind()) {
        case SPACE -> {
          if (lineStarted) {
            pendingSpace.append(atom.text());
            pendingSpaceWidth += atom.widthPx();
          }
        }
        case LINE_BREAK -> {
          widest = Math.max(widest, lineWidth);
          flushLine(currentPage, pages, overflows, lineBuf.toString(), lineWidth);
          lineBuf.setLength(0);
          lineWidth = 0;
          lineStarted = false;
          pendingSpace.setLength(0);
          pendingSpaceWidth = 0;
        }
        case PAGE_BREAK -> {
          if (lineStarted) {
            widest = Math.max(widest, lineWidth);
            flushLine(currentPage, pages, overflows, lineBuf.toString(), lineWidth);
          }
          if (!currentPage.isEmpty()) {
            pages.add(new Page(pages.size(), currentPage));
            currentPage.clear();
          }
          lineBuf.setLength(0);
          lineWidth = 0;
          lineStarted = false;
          pendingSpace.setLength(0);
          pendingSpaceWidth = 0;
        }
        case WORD -> {
          int needed = lineStarted ? lineWidth + pendingSpaceWidth + atom.widthPx() : atom.widthPx();
          if (lineStarted && needed > config.maxLineWidthPx()) {
            widest = Math.max(widest, lineWidth);
            flushLine(currentPage, pages, overflows, lineBuf.toString(), lineWidth);
            lineBuf.setLength(0);
            lineWidth = 0;
            pendingSpace.setLength(0);
            pendingSpaceWidth = 0;
            lineStarted = false;
          }
          if (lineStarted && pendingSpace.length() > 0) {
            lineBuf.append(pendingSpace);
            lineWidth += pendingSpaceWidth;
            pendingSpace.setLength(0);
            pendingSpaceWidth = 0;
          }
          lineBuf.append(atom.text());
          lineWidth += atom.widthPx();
          lineStarted = true;
        }
      }
    }

    if (lineStarted || (currentPage.isEmpty() && pages.isEmpty())) {
      widest = Math.max(widest, lineWidth);
      flushLine(currentPage, pages, overflows, lineBuf.toString(), lineWidth);
    }
    if (!currentPage.isEmpty()) {
      pages.add(new Page(pages.size(), currentPage));
    }

    int maxLinesUsed = 0;
    for (Page p : pages) {
      if (p.lines().size() > maxLinesUsed) {
        maxLinesUsed = p.lines().size();
      }
    }
    if (config.maxPages() > 0 && pages.size() > config.maxPages()) {
      overflows.add(
          new Overflow(
              OverflowKind.PAGE_COUNT,
              pages.size() - 1,
              -1,
              pages.size(),
              config.maxPages(),
              "",
              "Text requires " + pages.size() + " pages, exceeding limit of " + config.maxPages()));
    }
    return new FitResult(pages, overflows, widest, maxLinesUsed);
  }

  /** Like {@link #fit(String)}, throwing {@link OverflowException} if any overflow occurred. */
  public FitResult fitOrThrow(String text) {
    FitResult res = fit(text);
    if (!res.fits()) {
      throw new OverflowException(res);
    }
    return res;
  }

  private void flushLine(
      List<Line> currentPage, List<Page> pages, List<Overflow> overflows, String text, int widthPx) {
    int pageIdx = pages.size();
    int lineIdx = currentPage.size();
    boolean over = widthPx > config.maxLineWidthPx();
    currentPage.add(new Line(lineIdx, text, widthPx, over));
    if (over) {
      overflows.add(
          new Overflow(
              OverflowKind.LINE_WIDTH,
              pageIdx,
              lineIdx,
              widthPx,
              config.maxLineWidthPx(),
              text,
              "Page "
                  + (pageIdx + 1)
                  + " line "
                  + (lineIdx + 1)
                  + " is "
                  + widthPx
                  + "px, exceeding "
                  + config.maxLineWidthPx()
                  + "px: "
                  + text));
    }
    if (currentPage.size() >= config.maxLinesPerPage()) {
      pages.add(new Page(pageIdx, currentPage));
      currentPage.clear();
    }
  }

  private List<Atom> tokenize(String text) {
    List<Atom> atoms = new ArrayList<>();
    StringBuilder wordBuf = new StringBuilder();
    int wordWidth = 0;

    for (ControlTagScanner.Segment seg : ControlTagScanner.scan(text, config.delimiters())) {
      if (seg.isTag()) {
        String tag = seg.text();
        if (config.pageBreakTags().contains(tag)) {
          wordWidth = flushWord(atoms, wordBuf, wordWidth);
          atoms.add(new Atom(AtomKind.PAGE_BREAK, tag, 0));
        } else if (config.lineBreakTags().contains(tag)) {
          wordWidth = flushWord(atoms, wordBuf, wordWidth);
          atoms.add(new Atom(AtomKind.LINE_BREAK, tag, 0));
        } else {
          wordBuf.append(tag);
          wordWidth = Math.addExact(wordWidth, config.tagWidthsPx().getOrDefault(tag, 0));
        }
        continue;
      }

      String s = seg.text();
      int i = 0;
      while (i < s.length()) {
        int cp = s.codePointAt(i);
        int step = Character.charCount(cp);
        if (cp == '\r') {
          i += step;
          if (i < s.length() && s.charAt(i) == '\n') {
            i++;
          }
          wordWidth = flushWord(atoms, wordBuf, wordWidth);
          atoms.add(new Atom(AtomKind.LINE_BREAK, "\n", 0));
        } else if (cp == '\n') {
          i += step;
          wordWidth = flushWord(atoms, wordBuf, wordWidth);
          atoms.add(new Atom(AtomKind.LINE_BREAK, "\n", 0));
        } else if (cp == ' ' || cp == '\t') {
          wordWidth = flushWord(atoms, wordBuf, wordWidth);
          int spaceW = widthOf(cp);
          atoms.add(new Atom(AtomKind.SPACE, s.substring(i, i + step), spaceW));
          i += step;
        } else {
          wordBuf.appendCodePoint(cp);
          wordWidth = Math.addExact(wordWidth, widthOf(cp));
          i += step;
        }
      }
    }

    flushWord(atoms, wordBuf, wordWidth);
    return atoms;
  }

  private static int flushWord(List<Atom> atoms, StringBuilder wordBuf, int wordWidth) {
    if (wordBuf.length() > 0) {
      atoms.add(new Atom(AtomKind.WORD, wordBuf.toString(), wordWidth));
      wordBuf.setLength(0);
    }
    return 0;
  }

  private int measurePlain(String text) {
    int width = 0;
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      width = Math.addExact(width, widthOf(cp));
      i += Character.charCount(cp);
    }
    return width;
  }

  private int widthOf(int codePoint) {
    int w = config.glyphWidth().applyAsInt(codePoint);
    if (w < 0) {
      throw new IllegalArgumentException(
          "Negative glyph width " + w + " for code point U+" + Integer.toHexString(codePoint));
    }
    return w;
  }
}
