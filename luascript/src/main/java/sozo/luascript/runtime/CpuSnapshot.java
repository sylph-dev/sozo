package sozo.luascript.runtime;

/** Immutable 65C816 CPU register snapshot. */
public record CpuSnapshot(
    int k, int pc, int s0, int dp, int x, int y, int a, int db, int p, boolean e) {

  public static CpuSnapshot of(
      int k, int pc, int sp, int dp, int x, int y, int a, int db, int p, boolean e) {
    return new CpuSnapshot(
        k & 0xFF,
        pc & 0xFFFF,
        sp & 0xFFFF,
        dp & 0xFFFF,
        x & 0xFFFF,
        y & 0xFFFF,
        a & 0xFFFF,
        db & 0xFF,
        p & 0xFF,
        e);
  }
}
