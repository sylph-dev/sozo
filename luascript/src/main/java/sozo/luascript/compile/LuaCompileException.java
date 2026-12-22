package sozo.luascript.compile;

import java.util.Objects;
import sozo.luascript.compile.LuaSourceAst.SourcePos;

/** Unchecked exception thrown when compiling a Lua 5.3 actor module into {@code .kasm} fails. */
public final class LuaCompileException extends RuntimeException {
  private static final long serialVersionUID = 1L;
  private final String sourceName;
  private final SourcePos pos;

  public LuaCompileException(String message) {
    this("<unknown>", SourcePos.UNKNOWN, message, null);
  }

  public LuaCompileException(String sourceName, SourcePos pos, String message) {
    this(sourceName, pos, message, null);
  }

  public LuaCompileException(String sourceName, SourcePos pos, String message, Throwable cause) {
    super(formatMessage(sourceName, pos, message), cause);
    this.sourceName = sourceName != null ? sourceName : "<unknown>";
    this.pos = pos != null ? pos : SourcePos.UNKNOWN;
  }

  public String sourceName() {
    return sourceName;
  }

  public SourcePos pos() {
    return pos;
  }

  private static String formatMessage(String sourceName, SourcePos pos, String message) {
    String src = sourceName != null ? sourceName : "<unknown>";
    SourcePos p = pos != null ? pos : SourcePos.UNKNOWN;
    String msg = Objects.requireNonNullElse(message, "Compilation error");
    if (p.line() > 0) {
      return src + ":" + p.line() + ":" + p.column() + ": " + msg;
    }
    return src + ": " + msg;
  }
}
