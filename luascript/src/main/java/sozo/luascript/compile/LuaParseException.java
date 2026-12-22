package sozo.luascript.compile;

import java.util.Objects;

/** Thrown when {@link LuaLexer} or {@link LuaParser} encounters invalid Lua 5.3 subset syntax. */
public final class LuaParseException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final String sourceName;
  private final LuaSourceAst.SourcePos pos;

  public LuaParseException(String sourceName, LuaSourceAst.SourcePos pos, String message) {
    super(formatMessage(sourceName, pos, message));
    this.sourceName = Objects.requireNonNull(sourceName, "sourceName");
    this.pos = Objects.requireNonNull(pos, "pos");
  }

  public LuaParseException(
      String sourceName, LuaSourceAst.SourcePos pos, String message, Throwable cause) {
    super(formatMessage(sourceName, pos, message), cause);
    this.sourceName = Objects.requireNonNull(sourceName, "sourceName");
    this.pos = Objects.requireNonNull(pos, "pos");
  }

  public String sourceName() {
    return sourceName;
  }

  public LuaSourceAst.SourcePos pos() {
    return pos;
  }

  private static String formatMessage(
      String sourceName, LuaSourceAst.SourcePos pos, String message) {
    Objects.requireNonNull(sourceName, "sourceName");
    Objects.requireNonNull(pos, "pos");
    Objects.requireNonNull(message, "message");
    if (sourceName.isEmpty()) {
      return pos + ": " + message;
    }
    return sourceName + ":" + pos + ": " + message;
  }
}
