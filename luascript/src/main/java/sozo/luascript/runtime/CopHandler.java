package sozo.luascript.runtime;

/** Pluggable handler invoked when {@link MiniCpu65816} executes a 65C816 {@code COP #$xx} opcode. */
@FunctionalInterface
public interface CopHandler {
  CopOutcome exec(MemoryBus bus, int signatureByte, CpuSnapshot before);

  /** Default no-op handler that yields immediately on any {@code COP} instruction. */
  static CopHandler yieldAll() {
    return (bus, sig, before) ->
        CopOutcome.of(
            CopOutcome.Kind.YIELD,
            CpuSnapshot.of(
                before.k(),
                (before.pc() + 2) & 0xFFFF,
                before.s0(),
                before.dp(),
                before.x(),
                before.y(),
                before.a(),
                before.db(),
                before.p(),
                before.e()));
  }
}
