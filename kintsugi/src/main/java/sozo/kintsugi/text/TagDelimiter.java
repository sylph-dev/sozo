package sozo.kintsugi.text;

import java.util.List;

/**
 * Opening and closing delimiter pair identifying an inline script control tag (for example, {@code
 * [PAGE]}, {@code [VAR:00]}, or {@code {color:0}}).
 */
public record TagDelimiter(char open, char close) {
  /** Standard square-bracket and curly-brace control-tag delimiters. */
  public static final List<TagDelimiter> DEFAULT = List.of(new TagDelimiter('[', ']'), new TagDelimiter('{', '}'));

  public TagDelimiter {
    if (open == close) {
      throw new IllegalArgumentException("Tag open and close delimiters must differ: '" + open + "'");
    }
    if (Character.isSurrogate(open) || Character.isSurrogate(close)) {
      throw new IllegalArgumentException("Tag delimiters cannot be UTF-16 surrogates");
    }
  }

  public static TagDelimiter of(char open, char close) {
    return new TagDelimiter(open, close);
  }
}
