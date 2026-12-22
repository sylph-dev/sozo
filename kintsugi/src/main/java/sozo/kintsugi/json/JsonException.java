package sozo.kintsugi.json;

/**
 * Unchecked exception thrown for JSON syntax violations, unsupported JSON constructs (such as
 * floats, BOMs, lone surrogates, or duplicate keys), canonical-encoding violations, or typed access
 * mismatches.
 */
public final class JsonException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final int line;
  private final int column;
  private final long offset;

  /** Creates a JSON exception without a source location. */
  public JsonException(String message) {
    this(message, -1, -1, -1L, null);
  }

  /** Creates a JSON exception without a source location and with an underlying cause. */
  public JsonException(String message, Throwable cause) {
    this(message, -1, -1, -1L, cause);
  }

  /** Creates a JSON exception at the given 1-based {@code line}/{@code column} and 0-based char offset. */
  public JsonException(String message, int line, int column, long offset) {
    this(message, line, column, offset, null);
  }

  /** Creates a JSON exception with location metadata and an underlying cause. */
  public JsonException(String message, int line, int column, long offset, Throwable cause) {
    super(formatMessage(message, line, column), cause);
    this.line = line;
    this.column = column;
    this.offset = offset;
  }

  /** 1-based line number, or {@code -1} if unavailable. */
  public int line() {
    return line;
  }

  /** 1-based column number, or {@code -1} if unavailable. */
  public int column() {
    return column;
  }

  /** 0-based UTF-16 character offset, or {@code -1} if unavailable. */
  public long offset() {
    return offset;
  }

  private static String formatMessage(String message, int line, int column) {
    if (line >= 1 && column >= 1) {
      return message + " (at line " + line + ", column " + column + ")";
    }
    return message;
  }
}
