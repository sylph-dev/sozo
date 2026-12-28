package sozo.kintsugi.text;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic translation-table linter verifying glossary consistency, forbidden terms, and
 * preservation of inline placeholder/control-code tags between source and target strings.
 */
public final class GlossaryChecker {
  private final Config config;

  public GlossaryChecker(Config config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public record TranslationEntry(String id, String source, String target) {
    public TranslationEntry {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(source, "source");
      Objects.requireNonNull(target, "target");
    }
  }

  public record GlossaryRule(
      String sourceTerm, List<String> preferredTargets, boolean caseSensitive, boolean wholeWord) {
    public GlossaryRule {
      Objects.requireNonNull(sourceTerm, "sourceTerm");
      Objects.requireNonNull(preferredTargets, "preferredTargets");
      if (sourceTerm.isEmpty()) {
        throw new IllegalArgumentException("sourceTerm must not be empty");
      }
      if (preferredTargets.isEmpty()) {
        throw new IllegalArgumentException("preferredTargets must not be empty");
      }
      List<String> copy = new ArrayList<>(preferredTargets.size());
      for (String t : preferredTargets) {
        Objects.requireNonNull(t, "preferredTarget");
        if (t.isEmpty()) {
          throw new IllegalArgumentException("preferredTarget must not be empty");
        }
        copy.add(t);
      }
      preferredTargets = Collections.unmodifiableList(copy);
    }

    public static GlossaryRule of(String sourceTerm, String... preferredTargets) {
      return new GlossaryRule(sourceTerm, List.of(preferredTargets), false, false);
    }
  }

  public record ForbiddenTerm(
      String term, boolean caseSensitive, boolean wholeWord, String reason) {
    public ForbiddenTerm {
      Objects.requireNonNull(term, "term");
      if (term.isEmpty()) {
        throw new IllegalArgumentException("Forbidden term must not be empty");
      }
      reason = reason == null ? "" : reason;
    }

    public static ForbiddenTerm of(String term, String reason) {
      return new ForbiddenTerm(term, false, false, reason);
    }
  }

  public enum IssueKind {
    FORBIDDEN_TERM,
    MISSING_GLOSSARY_TERM,
    MISSING_TAG,
    EXTRA_TAG,
    TAG_ORDER_MISMATCH
  }

  public record Issue(String entryId, IssueKind kind, String detail) {
    public Issue {
      Objects.requireNonNull(entryId, "entryId");
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(detail, "detail");
    }
  }

  public static final class Config {
    private final List<GlossaryRule> glossary;
    private final List<ForbiddenTerm> forbidden;
    private final List<TagDelimiter> delimiters;
    private final Set<String> ignoredTags;
    private final boolean checkTags;
    private final boolean checkTagCounts;
    private final boolean checkTagOrder;

    private Config(Builder b) {
      this.glossary = Collections.unmodifiableList(new ArrayList<>(b.glossary));
      this.forbidden = Collections.unmodifiableList(new ArrayList<>(b.forbidden));
      this.delimiters = Collections.unmodifiableList(new ArrayList<>(b.delimiters));
      this.ignoredTags = Collections.unmodifiableSet(new LinkedHashSet<>(b.ignoredTags));
      this.checkTags = b.checkTags;
      this.checkTagCounts = b.checkTagCounts;
      this.checkTagOrder = b.checkTagOrder;
    }

    public static Builder builder() {
      return new Builder();
    }

    public static final class Builder {
      private final List<GlossaryRule> glossary = new ArrayList<>();
      private final List<ForbiddenTerm> forbidden = new ArrayList<>();
      private List<TagDelimiter> delimiters = TagDelimiter.DEFAULT;
      private Set<String> ignoredTags = Collections.emptySet();
      private boolean checkTags = true;
      private boolean checkTagCounts = true;
      private boolean checkTagOrder;

      private Builder() {}

      public Builder addGlossary(GlossaryRule rule) {
        this.glossary.add(Objects.requireNonNull(rule, "rule"));
        return this;
      }

      public Builder glossary(List<GlossaryRule> rules) {
        this.glossary.clear();
        for (GlossaryRule r : Objects.requireNonNull(rules, "rules")) {
          addGlossary(r);
        }
        return this;
      }

      public Builder addForbidden(ForbiddenTerm term) {
        this.forbidden.add(Objects.requireNonNull(term, "term"));
        return this;
      }

      public Builder forbidden(List<ForbiddenTerm> terms) {
        this.forbidden.clear();
        for (ForbiddenTerm t : Objects.requireNonNull(terms, "terms")) {
          addForbidden(t);
        }
        return this;
      }

      public Builder delimiters(List<TagDelimiter> delimiters) {
        this.delimiters = new ArrayList<>(Objects.requireNonNull(delimiters, "delimiters"));
        return this;
      }

      /** Layout-only tags (such as {@code [NL]} or {@code [PAGE]}) excluded from tag parity checks. */
      public Builder ignoredTags(Set<String> tags) {
        this.ignoredTags = new LinkedHashSet<>(Objects.requireNonNull(tags, "ignoredTags"));
        return this;
      }

      public Builder checkTags(boolean checkTags) {
        this.checkTags = checkTags;
        return this;
      }

      public Builder checkTagCounts(boolean checkTagCounts) {
        this.checkTagCounts = checkTagCounts;
        return this;
      }

      public Builder checkTagOrder(boolean checkTagOrder) {
        this.checkTagOrder = checkTagOrder;
        return this;
      }

      public Config build() {
        return new Config(this);
      }
    }
  }

  /** Checks a single translation entry and returns any issues in deterministic order. */
  public List<Issue> check(TranslationEntry entry) {
    Objects.requireNonNull(entry, "entry");
    List<Issue> issues = new ArrayList<>();
    String srcPlain = stripTags(entry.source());
    String dstPlain = stripTags(entry.target());

    for (ForbiddenTerm f : config.forbidden) {
      if (containsTerm(dstPlain, f.term(), f.caseSensitive(), f.wholeWord())) {
        String detail =
            f.reason().isEmpty()
                ? "Target contains forbidden term \"" + f.term() + "\""
                : "Target contains forbidden term \"" + f.term() + "\" (" + f.reason() + ")";
        issues.add(new Issue(entry.id(), IssueKind.FORBIDDEN_TERM, detail));
      }
    }

    for (GlossaryRule rule : config.glossary) {
      if (!containsTerm(srcPlain, rule.sourceTerm(), rule.caseSensitive(), rule.wholeWord())) {
        continue;
      }
      boolean matched = false;
      for (String pref : rule.preferredTargets()) {
        if (containsTerm(dstPlain, pref, rule.caseSensitive(), rule.wholeWord())) {
          matched = true;
          break;
        }
      }
      if (!matched) {
        issues.add(
            new Issue(
                entry.id(),
                IssueKind.MISSING_GLOSSARY_TERM,
                "Source contains \""
                    + rule.sourceTerm()
                    + "\" but target omits preferred translation "
                    + rule.preferredTargets()));
      }
    }

    if (config.checkTags) {
      checkTags(entry, issues);
    }
    return Collections.unmodifiableList(issues);
  }

  /** Checks every entry in order and returns the combined immutable issue list. */
  public List<Issue> checkAll(List<TranslationEntry> entries) {
    Objects.requireNonNull(entries, "entries");
    List<Issue> out = new ArrayList<>();
    for (TranslationEntry e : entries) {
      out.addAll(check(e));
    }
    return Collections.unmodifiableList(out);
  }

  private void checkTags(TranslationEntry entry, List<Issue> issues) {
    List<String> srcTags = filterTags(ControlTagScanner.extractTags(entry.source(), config.delimiters));
    List<String> dstTags = filterTags(ControlTagScanner.extractTags(entry.target(), config.delimiters));

    Map<String, Integer> srcCounts = countTags(srcTags);
    Map<String, Integer> dstCounts = countTags(dstTags);

    boolean parityBroken = false;
    for (Map.Entry<String, Integer> e : srcCounts.entrySet()) {
      String tag = e.getKey();
      int expected = e.getValue();
      int actual = dstCounts.getOrDefault(tag, 0);
      if (config.checkTagCounts ? actual < expected : actual == 0) {
        parityBroken = true;
        issues.add(
            new Issue(
                entry.id(),
                IssueKind.MISSING_TAG,
                "Missing control tag " + tag + " (expected " + expected + ", found " + actual + ")"));
      }
    }
    for (Map.Entry<String, Integer> e : dstCounts.entrySet()) {
      String tag = e.getKey();
      int actual = e.getValue();
      int expected = srcCounts.getOrDefault(tag, 0);
      if (config.checkTagCounts ? actual > expected : expected == 0) {
        parityBroken = true;
        issues.add(
            new Issue(
                entry.id(),
                IssueKind.EXTRA_TAG,
                "Unexpected control tag " + tag + " (expected " + expected + ", found " + actual + ")"));
      }
    }

    if (config.checkTagOrder && !parityBroken && !srcTags.equals(dstTags)) {
      issues.add(
          new Issue(
              entry.id(),
              IssueKind.TAG_ORDER_MISMATCH,
              "Control tag order differs: expected " + srcTags + ", found " + dstTags));
    }
  }

  private List<String> filterTags(List<String> tags) {
    if (config.ignoredTags.isEmpty()) {
      return tags;
    }
    List<String> out = new ArrayList<>(tags.size());
    for (String t : tags) {
      if (!config.ignoredTags.contains(t)) {
        out.add(t);
      }
    }
    return out;
  }

  private static Map<String, Integer> countTags(List<String> tags) {
    Map<String, Integer> counts = new LinkedHashMap<>();
    for (String t : tags) {
      counts.merge(t, 1, Integer::sum);
    }
    return counts;
  }

  private String stripTags(String input) {
    List<ControlTagScanner.Segment> segs = ControlTagScanner.scan(input, config.delimiters);
    StringBuilder sb = new StringBuilder(input.length());
    for (ControlTagScanner.Segment seg : segs) {
      if (!seg.isTag()) {
        sb.append(seg.text());
      } else {
        // Insert a separator so removing an inline tag does not glue adjacent words together.
        sb.append(' ');
      }
    }
    return sb.toString();
  }

  private static boolean containsTerm(
      String haystack, String needle, boolean caseSensitive, boolean wholeWord) {
    String h = caseSensitive ? haystack : haystack.toLowerCase(Locale.ROOT);
    String n = caseSensitive ? needle : needle.toLowerCase(Locale.ROOT);
    int from = 0;
    while (true) {
      int idx = h.indexOf(n, from);
      if (idx < 0) {
        return false;
      }
      if (!wholeWord || isWholeWord(h, idx, idx + n.length())) {
        return true;
      }
      from = idx + 1;
    }
  }

  private static boolean isWholeWord(String s, int start, int end) {
    boolean leftOk = start == 0 || !isWordChar(s.codePointBefore(start));
    boolean rightOk = end == s.length() || !isWordChar(s.codePointAt(end));
    return leftOk && rightOk;
  }

  private static boolean isWordChar(int cp) {
    return Character.isLetterOrDigit(cp) || cp == '_';
  }
}
