package sozo.luascript.runtime;

import java.util.Objects;

/** Result returned by a {@link CopHandler} after handling a 65C816 {@code COP #$xx} instruction. */
public record CopOutcome(
    Kind kind,
    int resumeBank,
    int resumePc,
    int sp,
    int dp,
    int x,
    int y,
    int a,
    int db,
    int p) {

  public enum Kind {
    CONTINUE,
    YIELD,
    BLOCKED
  }

  public CopOutcome {
    Objects.requireNonNull(kind, "kind");
  }

  public static CopOutcome of(Kind kind, CpuSnapshot next) {
    return new CopOutcome(
        kind, next.k(), next.pc(), next.s0(), next.dp(), next.x(), next.y(), next.a(), next.db(), next.p());
  }
}
