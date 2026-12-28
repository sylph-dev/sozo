package sozo.kintsugi.text;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Lossless, deterministic scanner splitting script strings into plain-text runs and delimited
 * control tags (such as {@code [PAGE]} or {@code {color:0}}).
 *
 * <p>An opening delimiter with no matching closing delimiter before the end of the string is
 * preserved verbatim as plain text so input characters are never dropped or rejected.
 */
public final class ControlTagScanner {
  private ControlTagScanner() {}

  /** Contiguous slice of an input string. */
  public record Segment(boolean isTag, int start, int end, String text) {
    public Segment {
      Objects.requireNonNull(text, "text");
    }
  }

  /** Splits {@code input} into alternating plain-text and control-tag segments. */
  public static List<Segment> scan(String input, List<TagDelimiter> delimiters) {
    Objects.requireNonNull(input, "input");
    Objects.requireNonNull(delimiters, "delimiters");
    if (input.isEmpty()) {
      return Collections.emptyList();
    }
    if (delimiters.isEmpty()) {
      return List.of(new Segment(false, 0, input.length(), input));
    }

    List<Segment> out = new ArrayList<>();
    int len = input.length();
    int literalStart = -1;
    int i = 0;

    while (i < len) {
      char ch = input.charAt(i);
      TagDelimiter matched = findOpen(ch, delimiters);
      if (matched != null) {
        int closeIdx = findClose(input, i + 1, matched);
        if (closeIdx > i) {
          if (literalStart >= 0) {
            out.add(new Segment(false, literalStart, i, input.substring(literalStart, i)));
            literalStart = -1;
          }
          int end = closeIdx + 1;
          out.add(new Segment(true, i, end, input.substring(i, end)));
          i = end;
          continue;
        }
      }
      if (literalStart < 0) {
        literalStart = i;
      }
      i++;
    }

    if (literalStart >= 0) {
      out.add(new Segment(false, literalStart, len, input.substring(literalStart, len)));
    }
    return Collections.unmodifiableList(out);
  }

  /** Returns all control-tag strings in {@code input} in order of appearance. */
  public static List<String> extractTags(String input, List<TagDelimiter> delimiters) {
    List<Segment> segments = scan(input, delimiters);
    List<String> tags = new ArrayList<>();
    for (Segment seg : segments) {
      if (seg.isTag()) {
        tags.add(seg.text());
      }
    }
    return Collections.unmodifiableList(tags);
  }

  private static TagDelimiter findOpen(char ch, List<TagDelimiter> delimiters) {
    for (TagDelimiter d : delimiters) {
      if (d != null && d.open() == ch) {
        return d;
      }
    }
    return null;
  }

  private static int findClose(String input, int from, TagDelimiter delimiter) {
    int depth = 1;
    char open = delimiter.open();
    char close = delimiter.close();
    for (int i = from; i < input.length(); i++) {
      char c = input.charAt(i);
      if (c == open) {
        depth++;
      } else if (c == close) {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }
}
