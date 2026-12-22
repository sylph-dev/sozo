package sozo.luascript.runtime;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;

/**
 * Clean-room, deterministic 65C816 CPU interpreter running over a {@link MemoryBus} with pluggable {@link CopHandler}
 * {@code COP #$xx} trapping.
 *
 * <p>Implements all 256 65C816 opcodes including native and emulation modes, dynamic M/X widths,
 * 8/16-bit binary and BCD {@code ADC}/{@code SBC}, stack-relative and indirect-long addressing,
 * {@code MVN}/{@code MVP}, {@code PEA}/{@code PEI}/{@code PER}, {@code JSR (abs,X)}, {@code JSL},
 * {@code JML}, and {@code XBA}. Pure Java 17 / Android API 28+ with zero external dependencies.
 */
public final class MiniCpu65816 {

  /** Reason why {@link #execute} stopped executing. */
  public enum StopReason {
    RETURNED,
    YIELD,
    BLOCKED,
    STEP_LIMIT,
    TRAP_BRK,
    TRAP_STP,
    TRAP_WAI,
    TRAP_WDM,
    UNHANDLED_HOOK
  }

  /** Optional interceptor invoked before executing {@code JSL}/{@code JML} targets. */
  @FunctionalInterface
  public interface JumpHook {
    /**
     * Optionally intercepts a {@code JSL} or {@code JML} to {@code targetAddr24}. Return {@code
     * null} to let the CPU execute the instructions at {@code targetAddr24} normally.
     */
    HookResult intercept(boolean isJsl, int targetAddr24, MemoryBus host, CpuSnapshot entry);
  }

  /** Return value from {@link JumpHook#intercept}. */
  public record HookResult(boolean yielded, CpuSnapshot exitState) {}

  /** Outcome of a single {@link #execute} call. */
  public record RunResult(
      StopReason reason,
      CpuSnapshot finalState,
      int steps,
      int minSp,
      int copCalls,
      int jslCalls,
      int lastCopOpcode,
      int lastCopPc24) {
    public RunResult {
      Objects.requireNonNull(reason, "reason");
      Objects.requireNonNull(finalState, "finalState");
    }
  }

  private static final int FLAG_N = 0x80;
  private static final int FLAG_V = 0x40;
  private static final int FLAG_M = 0x20;
  private static final int FLAG_X = 0x10;
  private static final int FLAG_D = 0x08;
  private static final int FLAG_I = 0x04;
  private static final int FLAG_Z = 0x02;
  private static final int FLAG_C = 0x01;

  private final CopHandler copHandler;

  private int a;
  private int x;
  private int y;
  private int sp;
  private int dp;
  private int db;
  private int pb;
  private int pc;
  private int p;
  private boolean e;
  private int minSp;
  private Map<Integer, Integer> crossBankAbsTargets;
  private Deque<Long> virtualReturns;

  public MiniCpu65816(CopHandler copHandler) {
    this.copHandler = Objects.requireNonNull(copHandler, "copHandler");
  }

  /**
   * Configures optional scratch-region {@code JSR abs}/{@code JMP abs} opcode-PC24 -> target-PC24
   * overrides so code assembled into a scratch bank can call {@code RTS} helpers in other banks
   * with zero {@code SP} drift. Pass {@code null} to clear.
   */
  public void setCrossBankAbsTargets(Map<Integer, Integer> targets) {
    this.crossBankAbsTargets = targets;
  }

  /**
   * Executes 65C816 code starting at {@code entry} until returning to {@code sentinelAddr24} (or
   * popping above {@code entry.s0()} when {@code stopOnReturnAboveSp} is {@code true}), trapping to
   * a yielding/blocking {@code COP}, hitting a trap opcode, or reaching {@code maxSteps}.
   */
  public RunResult execute(
      MemoryBus host,
      CpuSnapshot entry,
      int maxSteps,
      int sentinelAddr24,
      boolean stopOnReturnAboveSp,
      JumpHook jumpHook) {
    Objects.requireNonNull(host, "host");
    Objects.requireNonNull(entry, "entry");
    loadSnapshot(entry);
    if (this.virtualReturns != null) {
      this.virtualReturns.clear();
    }
    int entrySp = entry.s0() & 0xFFFF;
    this.minSp = this.sp;
    int sentinel = sentinelAddr24 & 0xFFFFFF;
    int steps = 0;
    int copCalls = 0;
    int jslCalls = 0;
    int lastCopOpcode = -1;
    int lastCopPc24 = -1;

    while (steps < maxSteps) {
      int cur24 = ((pb & 0xFF) << 16) | (pc & 0xFFFF);
      if (sentinelAddr24 >= 0 && cur24 == sentinel) {
        return new RunResult(
            StopReason.RETURNED,
            snapshot(),
            steps,
            minSp,
            copCalls,
            jslCalls,
            lastCopOpcode,
            lastCopPc24);
      }

      int op = fetch8(host);
      steps++;

      switch (op) {
        // ---- Traps / Misc ----
        case 0x00: // BRK
          return stop(
              StopReason.TRAP_BRK, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
        case 0x02: { // COP #$xx
          int copPc16 = (pc - 1) & 0xFFFF;
          int copPc24 = ((pb & 0xFF) << 16) | copPc16;
          int copOp = host.read8(((pb & 0xFF) << 16) | (pc & 0xFFFF)) & 0xFF;
          lastCopOpcode = copOp;
          lastCopPc24 = copPc24;
          copCalls++;
          CpuSnapshot before =
              CpuSnapshot.of(pb, copPc16, sp, dp, x, y, a, db, normalizedP(), e);
          CopOutcome res = copHandler.exec(host, copOp, before);
          a = res.a() & 0xFFFF;
          x = res.x() & 0xFFFF;
          y = res.y() & 0xFFFF;
          dp = res.dp() & 0xFFFF;
          db = res.db() & 0xFF;
          sp = res.sp() & 0xFFFF;
          if (e) {
            sp = 0x0100 | (sp & 0xFF);
          }
          p = res.p() & 0xFF;
          normalizeWidths();
          pb = res.resumeBank() & 0xFF;
          pc = res.resumePc() & 0xFFFF;
          trackMinSp();
          if (res.kind() == CopOutcome.Kind.YIELD) {
            return stop(
                StopReason.YIELD, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
          }
          if (res.kind() == CopOutcome.Kind.BLOCKED) {
            return stop(
                StopReason.BLOCKED, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
          }
          break;
        }
        case 0x42: // WDM
          fetch8(host);
          return stop(
              StopReason.TRAP_WDM, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
        case 0xCB: // WAI
          return stop(
              StopReason.TRAP_WAI, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
        case 0xDB: // STP
          return stop(
              StopReason.TRAP_STP, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
        case 0xEA: // NOP
          break;

        // ---- ORA ----
        case 0x01:
          doOra(host, addrDpIndX(host));
          break;
        case 0x03:
          doOra(host, addrSr(host));
          break;
        case 0x05:
          doOra(host, addrDp(host));
          break;
        case 0x07:
          doOra(host, addrDpIndLong(host));
          break;
        case 0x09:
          doOraVal(fetchM(host));
          break;
        case 0x0D:
          doOra(host, addrAbs(host));
          break;
        case 0x0F:
          doOra(host, addrLong(host));
          break;
        case 0x11:
          doOra(host, addrDpIndY(host));
          break;
        case 0x12:
          doOra(host, addrDpInd(host));
          break;
        case 0x13:
          doOra(host, addrSrIndY(host));
          break;
        case 0x15:
          doOra(host, addrDpX(host));
          break;
        case 0x17:
          doOra(host, addrDpIndLongY(host));
          break;
        case 0x19:
          doOra(host, addrAbsY(host));
          break;
        case 0x1D:
          doOra(host, addrAbsX(host));
          break;
        case 0x1F:
          doOra(host, addrLongX(host));
          break;

        // ---- AND ----
        case 0x21:
          doAnd(host, addrDpIndX(host));
          break;
        case 0x23:
          doAnd(host, addrSr(host));
          break;
        case 0x25:
          doAnd(host, addrDp(host));
          break;
        case 0x27:
          doAnd(host, addrDpIndLong(host));
          break;
        case 0x29:
          doAndVal(fetchM(host));
          break;
        case 0x2D:
          doAnd(host, addrAbs(host));
          break;
        case 0x2F:
          doAnd(host, addrLong(host));
          break;
        case 0x31:
          doAnd(host, addrDpIndY(host));
          break;
        case 0x32:
          doAnd(host, addrDpInd(host));
          break;
        case 0x33:
          doAnd(host, addrSrIndY(host));
          break;
        case 0x35:
          doAnd(host, addrDpX(host));
          break;
        case 0x37:
          doAnd(host, addrDpIndLongY(host));
          break;
        case 0x39:
          doAnd(host, addrAbsY(host));
          break;
        case 0x3D:
          doAnd(host, addrAbsX(host));
          break;
        case 0x3F:
          doAnd(host, addrLongX(host));
          break;

        // ---- EOR ----
        case 0x41:
          doEor(host, addrDpIndX(host));
          break;
        case 0x43:
          doEor(host, addrSr(host));
          break;
        case 0x45:
          doEor(host, addrDp(host));
          break;
        case 0x47:
          doEor(host, addrDpIndLong(host));
          break;
        case 0x49:
          doEorVal(fetchM(host));
          break;
        case 0x4D:
          doEor(host, addrAbs(host));
          break;
        case 0x4F:
          doEor(host, addrLong(host));
          break;
        case 0x51:
          doEor(host, addrDpIndY(host));
          break;
        case 0x52:
          doEor(host, addrDpInd(host));
          break;
        case 0x53:
          doEor(host, addrSrIndY(host));
          break;
        case 0x55:
          doEor(host, addrDpX(host));
          break;
        case 0x57:
          doEor(host, addrDpIndLongY(host));
          break;
        case 0x59:
          doEor(host, addrAbsY(host));
          break;
        case 0x5D:
          doEor(host, addrAbsX(host));
          break;
        case 0x5F:
          doEor(host, addrLongX(host));
          break;

        // ---- ADC ----
        case 0x61:
          doAdcVal(readM(host, addrDpIndX(host)));
          break;
        case 0x63:
          doAdcVal(readM(host, addrSr(host)));
          break;
        case 0x65:
          doAdcVal(readM(host, addrDp(host)));
          break;
        case 0x67:
          doAdcVal(readM(host, addrDpIndLong(host)));
          break;
        case 0x69:
          doAdcVal(fetchM(host));
          break;
        case 0x6D:
          doAdcVal(readM(host, addrAbs(host)));
          break;
        case 0x6F:
          doAdcVal(readM(host, addrLong(host)));
          break;
        case 0x71:
          doAdcVal(readM(host, addrDpIndY(host)));
          break;
        case 0x72:
          doAdcVal(readM(host, addrDpInd(host)));
          break;
        case 0x73:
          doAdcVal(readM(host, addrSrIndY(host)));
          break;
        case 0x75:
          doAdcVal(readM(host, addrDpX(host)));
          break;
        case 0x77:
          doAdcVal(readM(host, addrDpIndLongY(host)));
          break;
        case 0x79:
          doAdcVal(readM(host, addrAbsY(host)));
          break;
        case 0x7D:
          doAdcVal(readM(host, addrAbsX(host)));
          break;
        case 0x7F:
          doAdcVal(readM(host, addrLongX(host)));
          break;

        // ---- STA ----
        case 0x81:
          writeM(host, addrDpIndX(host), a);
          break;
        case 0x83:
          writeM(host, addrSr(host), a);
          break;
        case 0x85:
          writeM(host, addrDp(host), a);
          break;
        case 0x87:
          writeM(host, addrDpIndLong(host), a);
          break;
        case 0x8D:
          writeM(host, addrAbs(host), a);
          break;
        case 0x8F:
          writeM(host, addrLong(host), a);
          break;
        case 0x91:
          writeM(host, addrDpIndY(host), a);
          break;
        case 0x92:
          writeM(host, addrDpInd(host), a);
          break;
        case 0x93:
          writeM(host, addrSrIndY(host), a);
          break;
        case 0x95:
          writeM(host, addrDpX(host), a);
          break;
        case 0x97:
          writeM(host, addrDpIndLongY(host), a);
          break;
        case 0x99:
          writeM(host, addrAbsY(host), a);
          break;
        case 0x9D:
          writeM(host, addrAbsX(host), a);
          break;
        case 0x9F:
          writeM(host, addrLongX(host), a);
          break;

        // ---- LDA ----
        case 0xA1:
          setA(readM(host, addrDpIndX(host)));
          break;
        case 0xA3:
          setA(readM(host, addrSr(host)));
          break;
        case 0xA5:
          setA(readM(host, addrDp(host)));
          break;
        case 0xA7:
          setA(readM(host, addrDpIndLong(host)));
          break;
        case 0xA9:
          setA(fetchM(host));
          break;
        case 0xAD:
          setA(readM(host, addrAbs(host)));
          break;
        case 0xAF:
          setA(readM(host, addrLong(host)));
          break;
        case 0xB1:
          setA(readM(host, addrDpIndY(host)));
          break;
        case 0xB2:
          setA(readM(host, addrDpInd(host)));
          break;
        case 0xB3:
          setA(readM(host, addrSrIndY(host)));
          break;
        case 0xB5:
          setA(readM(host, addrDpX(host)));
          break;
        case 0xB7:
          setA(readM(host, addrDpIndLongY(host)));
          break;
        case 0xB9:
          setA(readM(host, addrAbsY(host)));
          break;
        case 0xBD:
          setA(readM(host, addrAbsX(host)));
          break;
        case 0xBF:
          setA(readM(host, addrLongX(host)));
          break;

        // ---- CMP ----
        case 0xC1:
          doCmp(readM(host, addrDpIndX(host)), curA(), isM8());
          break;
        case 0xC3:
          doCmp(readM(host, addrSr(host)), curA(), isM8());
          break;
        case 0xC5:
          doCmp(readM(host, addrDp(host)), curA(), isM8());
          break;
        case 0xC7:
          doCmp(readM(host, addrDpIndLong(host)), curA(), isM8());
          break;
        case 0xC9:
          doCmp(fetchM(host), curA(), isM8());
          break;
        case 0xCD:
          doCmp(readM(host, addrAbs(host)), curA(), isM8());
          break;
        case 0xCF:
          doCmp(readM(host, addrLong(host)), curA(), isM8());
          break;
        case 0xD1:
          doCmp(readM(host, addrDpIndY(host)), curA(), isM8());
          break;
        case 0xD2:
          doCmp(readM(host, addrDpInd(host)), curA(), isM8());
          break;
        case 0xD3:
          doCmp(readM(host, addrSrIndY(host)), curA(), isM8());
          break;
        case 0xD5:
          doCmp(readM(host, addrDpX(host)), curA(), isM8());
          break;
        case 0xD7:
          doCmp(readM(host, addrDpIndLongY(host)), curA(), isM8());
          break;
        case 0xD9:
          doCmp(readM(host, addrAbsY(host)), curA(), isM8());
          break;
        case 0xDD:
          doCmp(readM(host, addrAbsX(host)), curA(), isM8());
          break;
        case 0xDF:
          doCmp(readM(host, addrLongX(host)), curA(), isM8());
          break;

        // ---- SBC ----
        case 0xE1:
          doSbcVal(readM(host, addrDpIndX(host)));
          break;
        case 0xE3:
          doSbcVal(readM(host, addrSr(host)));
          break;
        case 0xE5:
          doSbcVal(readM(host, addrDp(host)));
          break;
        case 0xE7:
          doSbcVal(readM(host, addrDpIndLong(host)));
          break;
        case 0xE9:
          doSbcVal(fetchM(host));
          break;
        case 0xED:
          doSbcVal(readM(host, addrAbs(host)));
          break;
        case 0xEF:
          doSbcVal(readM(host, addrLong(host)));
          break;
        case 0xF1:
          doSbcVal(readM(host, addrDpIndY(host)));
          break;
        case 0xF2:
          doSbcVal(readM(host, addrDpInd(host)));
          break;
        case 0xF3:
          doSbcVal(readM(host, addrSrIndY(host)));
          break;
        case 0xF5:
          doSbcVal(readM(host, addrDpX(host)));
          break;
        case 0xF7:
          doSbcVal(readM(host, addrDpIndLongY(host)));
          break;
        case 0xF9:
          doSbcVal(readM(host, addrAbsY(host)));
          break;
        case 0xFD:
          doSbcVal(readM(host, addrAbsX(host)));
          break;
        case 0xFF:
          doSbcVal(readM(host, addrLongX(host)));
          break;

        // ---- ASL / ROL / LSR / ROR / INC / DEC ----
        case 0x06:
          doAslMem(host, addrDp(host));
          break;
        case 0x0A:
          setA(doAslVal(curA()));
          break;
        case 0x0E:
          doAslMem(host, addrAbs(host));
          break;
        case 0x16:
          doAslMem(host, addrDpX(host));
          break;
        case 0x1E:
          doAslMem(host, addrAbsX(host));
          break;

        case 0x26:
          doRolMem(host, addrDp(host));
          break;
        case 0x2A:
          setA(doRolVal(curA()));
          break;
        case 0x2E:
          doRolMem(host, addrAbs(host));
          break;
        case 0x36:
          doRolMem(host, addrDpX(host));
          break;
        case 0x3E:
          doRolMem(host, addrAbsX(host));
          break;

        case 0x46:
          doLsrMem(host, addrDp(host));
          break;
        case 0x4A:
          setA(doLsrVal(curA()));
          break;
        case 0x4E:
          doLsrMem(host, addrAbs(host));
          break;
        case 0x56:
          doLsrMem(host, addrDpX(host));
          break;
        case 0x5E:
          doLsrMem(host, addrAbsX(host));
          break;

        case 0x66:
          doRorMem(host, addrDp(host));
          break;
        case 0x6A:
          setA(doRorVal(curA()));
          break;
        case 0x6E:
          doRorMem(host, addrAbs(host));
          break;
        case 0x76:
          doRorMem(host, addrDpX(host));
          break;
        case 0x7E:
          doRorMem(host, addrAbsX(host));
          break;

        case 0x1A:
          setA((curA() + 1) & maskM());
          break;
        case 0x3A:
          setA((curA() - 1) & maskM());
          break;
        case 0xE6:
          doIncMem(host, addrDp(host));
          break;
        case 0xEE:
          doIncMem(host, addrAbs(host));
          break;
        case 0xF6:
          doIncMem(host, addrDpX(host));
          break;
        case 0xFE:
          doIncMem(host, addrAbsX(host));
          break;
        case 0xC6:
          doDecMem(host, addrDp(host));
          break;
        case 0xCE:
          doDecMem(host, addrAbs(host));
          break;
        case 0xD6:
          doDecMem(host, addrDpX(host));
          break;
        case 0xDE:
          doDecMem(host, addrAbsX(host));
          break;

        // ---- BIT / TSB / TRB / STZ ----
        case 0x24:
          doBit(readM(host, addrDp(host)));
          break;
        case 0x2C:
          doBit(readM(host, addrAbs(host)));
          break;
        case 0x34:
          doBit(readM(host, addrDpX(host)));
          break;
        case 0x3C:
          doBit(readM(host, addrAbsX(host)));
          break;
        case 0x89:
          setFlag(FLAG_Z, (curA() & fetchM(host)) == 0);
          break;
        case 0x04:
          doTsb(host, addrDp(host));
          break;
        case 0x0C:
          doTsb(host, addrAbs(host));
          break;
        case 0x14:
          doTrb(host, addrDp(host));
          break;
        case 0x1C:
          doTrb(host, addrAbs(host));
          break;
        case 0x64:
          writeM(host, addrDp(host), 0);
          break;
        case 0x74:
          writeM(host, addrDpX(host), 0);
          break;
        case 0x9C:
          writeM(host, addrAbs(host), 0);
          break;
        case 0x9E:
          writeM(host, addrAbsX(host), 0);
          break;

        // ---- LDX / LDY / STX / STY / CPX / CPY ----
        case 0xA2:
          setX(fetchX(host));
          break;
        case 0xA6:
          setX(readX(host, addrDp(host)));
          break;
        case 0xAE:
          setX(readX(host, addrAbs(host)));
          break;
        case 0xB6:
          setX(readX(host, addrDpY(host)));
          break;
        case 0xBE:
          setX(readX(host, addrAbsY(host)));
          break;

        case 0xA0:
          setY(fetchX(host));
          break;
        case 0xA4:
          setY(readX(host, addrDp(host)));
          break;
        case 0xAC:
          setY(readX(host, addrAbs(host)));
          break;
        case 0xB4:
          setY(readX(host, addrDpX(host)));
          break;
        case 0xBC:
          setY(readX(host, addrAbsX(host)));
          break;

        case 0x86:
          writeX(host, addrDp(host), x);
          break;
        case 0x8E:
          writeX(host, addrAbs(host), x);
          break;
        case 0x96:
          writeX(host, addrDpY(host), x);
          break;

        case 0x84:
          writeX(host, addrDp(host), y);
          break;
        case 0x8C:
          writeX(host, addrAbs(host), y);
          break;
        case 0x94:
          writeX(host, addrDpX(host), y);
          break;

        case 0xE0:
          doCmp(fetchX(host), x, isX8());
          break;
        case 0xE4:
          doCmp(readX(host, addrDp(host)), x, isX8());
          break;
        case 0xEC:
          doCmp(readX(host, addrAbs(host)), x, isX8());
          break;

        case 0xC0:
          doCmp(fetchX(host), y, isX8());
          break;
        case 0xC4:
          doCmp(readX(host, addrDp(host)), y, isX8());
          break;
        case 0xCC:
          doCmp(readX(host, addrAbs(host)), y, isX8());
          break;

        // ---- INX / INY / DEX / DEY ----
        case 0xE8:
          setX((x + 1) & maskX());
          break;
        case 0xC8:
          setY((y + 1) & maskX());
          break;
        case 0xCA:
          setX((x - 1) & maskX());
          break;
        case 0x88:
          setY((y - 1) & maskX());
          break;

        // ---- Transfers & XBA ----
        case 0xAA:
          setX(a & maskX());
          break;
        case 0xA8:
          setY(a & maskX());
          break;
        case 0x8A:
          setA(x & maskM());
          break;
        case 0x98:
          setA(y & maskM());
          break;
        case 0x9B:
          setY(x & maskX());
          break;
        case 0xBB:
          setX(y & maskX());
          break;
        case 0xBA:
          setX(sp & maskX());
          break;
        case 0x9A:
          sp = e ? (0x0100 | (x & 0xFF)) : (x & 0xFFFF);
          trackMinSp();
          break;
        case 0x5B:
          dp = a & 0xFFFF;
          setNz(dp, false);
          break;
        case 0x7B:
          a = dp & 0xFFFF;
          setNz(a, false);
          break;
        case 0x1B:
          sp = e ? (0x0100 | (a & 0xFF)) : (a & 0xFFFF);
          trackMinSp();
          break;
        case 0x3B:
          a = sp & 0xFFFF;
          setNz(a, false);
          break;
        case 0xEB: { // XBA
          int lo = a & 0xFF;
          int hi = (a >>> 8) & 0xFF;
          a = (lo << 8) | hi;
          setNz(hi, true);
          break;
        }

        // ---- Flags / Mode ----
        case 0x18:
          setFlag(FLAG_C, false);
          break;
        case 0x38:
          setFlag(FLAG_C, true);
          break;
        case 0x58:
          setFlag(FLAG_I, false);
          break;
        case 0x78:
          setFlag(FLAG_I, true);
          break;
        case 0xB8:
          setFlag(FLAG_V, false);
          break;
        case 0xD8:
          setFlag(FLAG_D, false);
          break;
        case 0xF8:
          setFlag(FLAG_D, true);
          break;
        case 0xC2: // REP
          p &= ~fetch8(host);
          normalizeWidths();
          break;
        case 0xE2: // SEP
          p |= fetch8(host);
          normalizeWidths();
          break;
        case 0xFB: { // XCE
          boolean oldC = (p & FLAG_C) != 0;
          setFlag(FLAG_C, e);
          e = oldC;
          normalizeWidths();
          if (e) {
            sp = 0x0100 | (sp & 0xFF);
          }
          break;
        }

        // ---- Branches ----
        case 0x10:
          branch8(host, (p & FLAG_N) == 0);
          break;
        case 0x30:
          branch8(host, (p & FLAG_N) != 0);
          break;
        case 0x50:
          branch8(host, (p & FLAG_V) == 0);
          break;
        case 0x70:
          branch8(host, (p & FLAG_V) != 0);
          break;
        case 0x80:
          branch8(host, true);
          break;
        case 0x90:
          branch8(host, (p & FLAG_C) == 0);
          break;
        case 0xB0:
          branch8(host, (p & FLAG_C) != 0);
          break;
        case 0xD0:
          branch8(host, (p & FLAG_Z) == 0);
          break;
        case 0xF0:
          branch8(host, (p & FLAG_Z) != 0);
          break;
        case 0x82: { // BRL
          int rel = (short) fetch16(host);
          pc = (pc + rel) & 0xFFFF;
          break;
        }

        // ---- Jumps / Calls / Returns ----
        case 0x4C: { // JMP abs
          int op24 = ((pb & 0xFF) << 16) | ((pc - 1) & 0xFFFF);
          int target = fetch16(host);
          Integer ov =
              crossBankAbsTargets != null ? crossBankAbsTargets.get(Integer.valueOf(op24)) : null;
          if (ov != null) {
            pb = (ov.intValue() >>> 16) & 0xFF;
            pc = ov.intValue() & 0xFFFF;
          } else {
            pc = target;
          }
          break;
        }
        case 0x6C: { // JMP (abs)
          int ptr = fetch16(host);
          pc = read16WrapBank0(host, ptr);
          break;
        }
        case 0x7C: { // JMP (abs,X)
          int ptr = (fetch16(host) + x) & 0xFFFF;
          pc = read16WrapBank(host, pb, ptr);
          break;
        }
        case 0x5C: { // JML long
          int target24 = fetch24(host);
          if (jumpHook != null) {
            HookResult hr = jumpHook.intercept(false, target24, host, snapshot());
            if (hr != null) {
              jslCalls++;
              loadSnapshot(hr.exitState());
              if (hr.yielded()) {
                return stop(
                    StopReason.YIELD, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
              }
              break;
            }
          }
          pb = (target24 >>> 16) & 0xFF;
          pc = target24 & 0xFFFF;
          break;
        }
        case 0xDC: { // JMP [abs]
          int ptr = fetch16(host);
          int target24 = read24WrapBank0(host, ptr);
          pb = (target24 >>> 16) & 0xFF;
          pc = target24 & 0xFFFF;
          break;
        }
        case 0x20: { // JSR abs
          int op24 = ((pb & 0xFF) << 16) | ((pc - 1) & 0xFFFF);
          int target = fetch16(host);
          Integer ov =
              crossBankAbsTargets != null ? crossBankAbsTargets.get(Integer.valueOf(op24)) : null;
          push16(host, (pc - 1) & 0xFFFF);
          if (ov != null) {
            if (virtualReturns == null) {
              virtualReturns = new ArrayDeque<Long>();
            }
            virtualReturns.push(Long.valueOf((((long) (sp & 0xFFFF)) << 8) | (pb & 0xFF)));
            pb = (ov.intValue() >>> 16) & 0xFF;
            pc = ov.intValue() & 0xFFFF;
          } else {
            pc = target;
          }
          break;
        }
        case 0xFC: { // JSR (abs,X)
          int ptr = (fetch16(host) + x) & 0xFFFF;
          int target = read16WrapBank(host, pb, ptr);
          push16(host, (pc - 1) & 0xFFFF);
          pc = target;
          break;
        }
        case 0x22: { // JSL long
          int target24 = fetch24(host);
          jslCalls++;
          if (jumpHook != null) {
            HookResult hr = jumpHook.intercept(true, target24, host, snapshot());
            if (hr != null) {
              loadSnapshot(hr.exitState());
              if (hr.yielded()) {
                return stop(
                    StopReason.YIELD, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
              }
              break;
            }
          }
          push8(host, pb);
          push16(host, (pc - 1) & 0xFFFF);
          pb = (target24 >>> 16) & 0xFF;
          pc = target24 & 0xFFFF;
          break;
        }
        case 0x60: { // RTS
          if (virtualReturns != null && !virtualReturns.isEmpty()) {
            long top = virtualReturns.peek().longValue();
            if (((int) (top >>> 8)) == (sp & 0xFFFF)) {
              virtualReturns.pop();
              pb = (int) (top & 0xFF);
            }
          }
          int ret = pull16(host);
          pc = (ret + 1) & 0xFFFF;
          if (stopOnReturnAboveSp && sp > entrySp) {
            return stop(
                StopReason.RETURNED, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
          }
          break;
        }
        case 0x6B: { // RTL
          int ret = pull16(host);
          pb = pull8(host);
          pc = (ret + 1) & 0xFFFF;
          if (stopOnReturnAboveSp && sp > entrySp) {
            return stop(
                StopReason.RETURNED, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
          }
          break;
        }
        case 0x40: { // RTI
          p = pull8(host);
          pc = pull16(host);
          if (!e) {
            pb = pull8(host);
          }
          normalizeWidths();
          break;
        }

        // ---- Stack ops ----
        case 0x48:
          pushM(host, a);
          break;
        case 0x68:
          setA(pullM(host));
          break;
        case 0xDA:
          pushX(host, x);
          break;
        case 0xFA:
          setX(pullX(host));
          break;
        case 0x5A:
          pushX(host, y);
          break;
        case 0x7A:
          setY(pullX(host));
          break;
        case 0x08:
          push8(host, normalizedP());
          break;
        case 0x28:
          p = pull8(host);
          normalizeWidths();
          break;
        case 0x8B:
          push8(host, db);
          break;
        case 0xAB:
          db = pull8(host);
          setNz(db, true);
          break;
        case 0x4B:
          push8(host, pb);
          break;
        case 0x0B:
          push16(host, dp);
          break;
        case 0x2B:
          dp = pull16(host);
          setNz(dp, false);
          break;
        case 0xF4: // PEA
          push16(host, fetch16(host));
          break;
        case 0xD4: // PEI
          push16(host, read16WrapBank0(host, addrDp(host)));
          break;
        case 0x62: { // PER
          int rel = (short) fetch16(host);
          push16(host, (pc + rel) & 0xFFFF);
          break;
        }

        // ---- Block move ----
        case 0x54: { // MVN dstBank, srcBank
          int dstBank = fetch8(host);
          int srcBank = fetch8(host);
          db = dstBank;
          int val = host.read8((srcBank << 16) | (x & 0xFFFF)) & 0xFF;
          host.write8((dstBank << 16) | (y & 0xFFFF), val);
          x = (x + 1) & maskX();
          y = (y + 1) & maskX();
          a = (a - 1) & 0xFFFF;
          if (a != 0xFFFF) {
            pc = (pc - 3) & 0xFFFF;
          }
          break;
        }
        case 0x44: { // MVP dstBank, srcBank
          int dstBank = fetch8(host);
          int srcBank = fetch8(host);
          db = dstBank;
          int val = host.read8((srcBank << 16) | (x & 0xFFFF)) & 0xFF;
          host.write8((dstBank << 16) | (y & 0xFFFF), val);
          x = (x - 1) & maskX();
          y = (y - 1) & maskX();
          a = (a - 1) & 0xFFFF;
          if (a != 0xFFFF) {
            pc = (pc - 3) & 0xFFFF;
          }
          break;
        }

        default:
          // Should be unreachable since all 256 opcodes are handled above.
          throw new AssertionError(String.format("Unhandled opcode 0x%02X", op));
      }
    }

    return stop(
        StopReason.STEP_LIMIT, steps, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
  }

  private RunResult stop(
      StopReason reason,
      int steps,
      int copCalls,
      int jslCalls,
      int lastCopOpcode,
      int lastCopPc24) {
    return new RunResult(
        reason, snapshot(), steps, minSp, copCalls, jslCalls, lastCopOpcode, lastCopPc24);
  }

  private void loadSnapshot(CpuSnapshot s) {
    this.pb = s.k() & 0xFF;
    this.pc = s.pc() & 0xFFFF;
    this.sp = s.s0() & 0xFFFF;
    this.dp = s.dp() & 0xFFFF;
    this.x = s.x() & 0xFFFF;
    this.y = s.y() & 0xFFFF;
    this.a = s.a() & 0xFFFF;
    this.db = s.db() & 0xFF;
    this.p = s.p() & 0xFF;
    this.e = s.e();
    if (this.e) {
      this.sp = 0x0100 | (this.sp & 0xFF);
    }
    normalizeWidths();
  }

  private CpuSnapshot snapshot() {
    return CpuSnapshot.of(pb, pc, sp, dp, x, y, a, db, normalizedP(), e);
  }

  private int normalizedP() {
    return e ? (p | FLAG_M | FLAG_X) : p;
  }

  private void normalizeWidths() {
    if (e) {
      p |= FLAG_M | FLAG_X;
      x &= 0xFF;
      y &= 0xFF;
    } else if ((p & FLAG_X) != 0) {
      x &= 0xFF;
      y &= 0xFF;
    }
  }

  private boolean isM8() {
    return e || (p & FLAG_M) != 0;
  }

  private boolean isX8() {
    return e || (p & FLAG_X) != 0;
  }

  private int maskM() {
    return isM8() ? 0xFF : 0xFFFF;
  }

  private int maskX() {
    return isX8() ? 0xFF : 0xFFFF;
  }

  private int curA() {
    return isM8() ? (a & 0xFF) : (a & 0xFFFF);
  }

  private void setA(int val) {
    if (isM8()) {
      a = (a & 0xFF00) | (val & 0xFF);
      setNz(a & 0xFF, true);
    } else {
      a = val & 0xFFFF;
      setNz(a, false);
    }
  }

  private void setX(int val) {
    x = val & maskX();
    setNz(x, isX8());
  }

  private void setY(int val) {
    y = val & maskX();
    setNz(y, isX8());
  }

  private void setFlag(int mask, boolean set) {
    if (set) {
      p |= mask;
    } else {
      p &= ~mask;
    }
  }

  private void setNz(int val, boolean is8) {
    int sign = is8 ? 0x80 : 0x8000;
    int masked = is8 ? (val & 0xFF) : (val & 0xFFFF);
    setFlag(FLAG_N, (masked & sign) != 0);
    setFlag(FLAG_Z, masked == 0);
  }

  private void trackMinSp() {
    if (sp < minSp) {
      minSp = sp;
    }
  }

  private int fetch8(MemoryBus host) {
    int v = host.read8(((pb & 0xFF) << 16) | (pc & 0xFFFF)) & 0xFF;
    pc = (pc + 1) & 0xFFFF;
    return v;
  }

  private int fetch16(MemoryBus host) {
    int lo = fetch8(host);
    int hi = fetch8(host);
    return (hi << 8) | lo;
  }

  private int fetch24(MemoryBus host) {
    int lo = fetch8(host);
    int mid = fetch8(host);
    int hi = fetch8(host);
    return (hi << 16) | (mid << 8) | lo;
  }

  private int fetchM(MemoryBus host) {
    return isM8() ? fetch8(host) : fetch16(host);
  }

  private int fetchX(MemoryBus host) {
    return isX8() ? fetch8(host) : fetch16(host);
  }

  private int readM(MemoryBus host, int addr24) {
    int lo = host.read8(addr24 & 0xFFFFFF) & 0xFF;
    if (isM8()) {
      return lo;
    }
    int hi = host.read8((addr24 + 1) & 0xFFFFFF) & 0xFF;
    return (hi << 8) | lo;
  }

  private int readX(MemoryBus host, int addr24) {
    int lo = host.read8(addr24 & 0xFFFFFF) & 0xFF;
    if (isX8()) {
      return lo;
    }
    int hi = host.read8((addr24 + 1) & 0xFFFFFF) & 0xFF;
    return (hi << 8) | lo;
  }

  private void writeM(MemoryBus host, int addr24, int val) {
    host.write8(addr24 & 0xFFFFFF, val & 0xFF);
    if (!isM8()) {
      host.write8((addr24 + 1) & 0xFFFFFF, (val >>> 8) & 0xFF);
    }
  }

  private void writeX(MemoryBus host, int addr24, int val) {
    host.write8(addr24 & 0xFFFFFF, val & 0xFF);
    if (!isX8()) {
      host.write8((addr24 + 1) & 0xFFFFFF, (val >>> 8) & 0xFF);
    }
  }

  private int read16WrapBank0(MemoryBus host, int addr16) {
    int lo = host.read8(addr16 & 0xFFFF) & 0xFF;
    int hi = host.read8((addr16 + 1) & 0xFFFF) & 0xFF;
    return (hi << 8) | lo;
  }

  private int read16WrapBank(MemoryBus host, int bank, int addr16) {
    int b = (bank & 0xFF) << 16;
    int lo = host.read8(b | (addr16 & 0xFFFF)) & 0xFF;
    int hi = host.read8(b | ((addr16 + 1) & 0xFFFF)) & 0xFF;
    return (hi << 8) | lo;
  }

  private int read24WrapBank0(MemoryBus host, int addr16) {
    int lo = host.read8(addr16 & 0xFFFF) & 0xFF;
    int mid = host.read8((addr16 + 1) & 0xFFFF) & 0xFF;
    int hi = host.read8((addr16 + 2) & 0xFFFF) & 0xFF;
    return (hi << 16) | (mid << 8) | lo;
  }

  private void push8(MemoryBus host, int val) {
    host.write8(sp & 0xFFFF, val & 0xFF);
    if (e) {
      sp = 0x0100 | ((sp - 1) & 0xFF);
    } else {
      sp = (sp - 1) & 0xFFFF;
    }
    trackMinSp();
  }

  private int pull8(MemoryBus host) {
    if (e) {
      sp = 0x0100 | ((sp + 1) & 0xFF);
    } else {
      sp = (sp + 1) & 0xFFFF;
    }
    return host.read8(sp & 0xFFFF) & 0xFF;
  }

  private void push16(MemoryBus host, int val) {
    push8(host, (val >>> 8) & 0xFF);
    push8(host, val & 0xFF);
  }

  private int pull16(MemoryBus host) {
    int lo = pull8(host);
    int hi = pull8(host);
    return (hi << 8) | lo;
  }

  private void pushM(MemoryBus host, int val) {
    if (!isM8()) {
      push8(host, (val >>> 8) & 0xFF);
    }
    push8(host, val & 0xFF);
  }

  private int pullM(MemoryBus host) {
    if (isM8()) {
      return pull8(host);
    }
    return pull16(host);
  }

  private void pushX(MemoryBus host, int val) {
    if (!isX8()) {
      push8(host, (val >>> 8) & 0xFF);
    }
    push8(host, val & 0xFF);
  }

  private int pullX(MemoryBus host) {
    if (isX8()) {
      return pull8(host);
    }
    return pull16(host);
  }

  // ---- Addressing modes ----

  private int addrDp(MemoryBus host) {
    return (dp + fetch8(host)) & 0xFFFF;
  }

  private int addrDpX(MemoryBus host) {
    int off = fetch8(host);
    if (e && (dp & 0xFF) == 0) {
      return (dp & 0xFF00) | ((off + x) & 0xFF);
    }
    return (dp + off + x) & 0xFFFF;
  }

  private int addrDpY(MemoryBus host) {
    int off = fetch8(host);
    if (e && (dp & 0xFF) == 0) {
      return (dp & 0xFF00) | ((off + y) & 0xFF);
    }
    return (dp + off + y) & 0xFFFF;
  }

  private int addrDpInd(MemoryBus host) {
    int ptr = addrDp(host);
    return ((db & 0xFF) << 16) | read16WrapBank0(host, ptr);
  }

  private int addrDpIndX(MemoryBus host) {
    int ptr = addrDpX(host);
    return ((db & 0xFF) << 16) | read16WrapBank0(host, ptr);
  }

  private int addrDpIndY(MemoryBus host) {
    int ptr = addrDp(host);
    int base = ((db & 0xFF) << 16) | read16WrapBank0(host, ptr);
    return (base + y) & 0xFFFFFF;
  }

  private int addrDpIndLong(MemoryBus host) {
    int ptr = addrDp(host);
    return read24WrapBank0(host, ptr);
  }

  private int addrDpIndLongY(MemoryBus host) {
    int ptr = addrDp(host);
    return (read24WrapBank0(host, ptr) + y) & 0xFFFFFF;
  }

  private int addrAbs(MemoryBus host) {
    return ((db & 0xFF) << 16) | fetch16(host);
  }

  private int addrAbsX(MemoryBus host) {
    int base = ((db & 0xFF) << 16) | fetch16(host);
    return (base + x) & 0xFFFFFF;
  }

  private int addrAbsY(MemoryBus host) {
    int base = ((db & 0xFF) << 16) | fetch16(host);
    return (base + y) & 0xFFFFFF;
  }

  private int addrLong(MemoryBus host) {
    return fetch24(host);
  }

  private int addrLongX(MemoryBus host) {
    return (fetch24(host) + x) & 0xFFFFFF;
  }

  private int addrSr(MemoryBus host) {
    return (sp + fetch8(host)) & 0xFFFF;
  }

  private int addrSrIndY(MemoryBus host) {
    int ptr = addrSr(host);
    int base = ((db & 0xFF) << 16) | read16WrapBank0(host, ptr);
    return (base + y) & 0xFFFFFF;
  }

  // ---- ALU & RMW helpers ----

  private void doOra(MemoryBus host, int addr24) {
    doOraVal(readM(host, addr24));
  }

  private void doOraVal(int val) {
    setA(curA() | val);
  }

  private void doAnd(MemoryBus host, int addr24) {
    doAndVal(readM(host, addr24));
  }

  private void doAndVal(int val) {
    setA(curA() & val);
  }

  private void doEor(MemoryBus host, int addr24) {
    doEorVal(readM(host, addr24));
  }

  private void doEorVal(int val) {
    setA(curA() ^ val);
  }

  private void doAdcVal(int rhs) {
    boolean m8 = isM8();
    int mask = m8 ? 0xFF : 0xFFFF;
    int sign = m8 ? 0x80 : 0x8000;
    int lhs = curA();
    int cIn = (p & FLAG_C) != 0 ? 1 : 0;
    if ((p & FLAG_D) == 0) {
      int sum = lhs + rhs + cIn;
      setFlag(FLAG_C, sum > mask);
      setFlag(FLAG_V, ((~(lhs ^ rhs) & (lhs ^ sum)) & sign) != 0);
      setA(sum & mask);
      return;
    }
    int nibbles = m8 ? 2 : 4;
    int acc = 0;
    int carry = cIn;
    boolean v = false;
    for (int nib = 0; nib < nibbles; nib++) {
      int shift = nib * 4;
      int s = ((lhs >>> shift) & 0xF) + ((rhs >>> shift) & 0xF) + carry;
      if (nib == nibbles - 1) {
        int partial = acc | (s << shift);
        v = ((~(lhs ^ rhs) & (lhs ^ partial)) & sign) != 0;
      }
      if (s > 9) {
        s += 6;
      }
      carry = s > 0xF ? 1 : 0;
      acc |= (s & 0xF) << shift;
    }
    setFlag(FLAG_C, carry != 0);
    setFlag(FLAG_V, v);
    setA(acc & mask);
  }

  private void doSbcVal(int rhs) {
    boolean m8 = isM8();
    int mask = m8 ? 0xFF : 0xFFFF;
    int sign = m8 ? 0x80 : 0x8000;
    int lhs = curA();
    int cIn = (p & FLAG_C) != 0 ? 1 : 0;
    int rhsInv = rhs ^ mask;
    int binDiff = lhs + rhsInv + cIn;
    boolean v = ((~(lhs ^ rhsInv) & (lhs ^ binDiff)) & sign) != 0;
    if ((p & FLAG_D) == 0) {
      setFlag(FLAG_C, binDiff > mask);
      setFlag(FLAG_V, v);
      setA(binDiff & mask);
      return;
    }
    int nibbles = m8 ? 2 : 4;
    int acc = 0;
    int borrow = cIn == 0 ? 1 : 0;
    for (int nib = 0; nib < nibbles; nib++) {
      int shift = nib * 4;
      int d = ((lhs >>> shift) & 0xF) - ((rhs >>> shift) & 0xF) - borrow;
      if (d < 0) {
        d -= 6;
        borrow = 1;
      } else {
        borrow = 0;
      }
      acc |= (d & 0xF) << shift;
    }
    setFlag(FLAG_C, borrow == 0);
    setFlag(FLAG_V, v);
    setA(acc & mask);
  }

  private void doCmp(int rhs, int reg, boolean is8) {
    int mask = is8 ? 0xFF : 0xFFFF;
    int diff = (reg & mask) - (rhs & mask);
    setFlag(FLAG_C, diff >= 0);
    setNz(diff & mask, is8);
  }

  private int doAslVal(int val) {
    boolean m8 = isM8();
    int sign = m8 ? 0x80 : 0x8000;
    setFlag(FLAG_C, (val & sign) != 0);
    return (val << 1) & maskM();
  }

  private void doAslMem(MemoryBus host, int addr24) {
    int res = doAslVal(readM(host, addr24));
    writeM(host, addr24, res);
    setNz(res, isM8());
  }

  private int doRolVal(int val) {
    boolean m8 = isM8();
    int sign = m8 ? 0x80 : 0x8000;
    int cIn = (p & FLAG_C) != 0 ? 1 : 0;
    setFlag(FLAG_C, (val & sign) != 0);
    return ((val << 1) | cIn) & maskM();
  }

  private void doRolMem(MemoryBus host, int addr24) {
    int res = doRolVal(readM(host, addr24));
    writeM(host, addr24, res);
    setNz(res, isM8());
  }

  private int doLsrVal(int val) {
    setFlag(FLAG_C, (val & 1) != 0);
    return (val & maskM()) >>> 1;
  }

  private void doLsrMem(MemoryBus host, int addr24) {
    int res = doLsrVal(readM(host, addr24));
    writeM(host, addr24, res);
    setNz(res, isM8());
  }

  private int doRorVal(int val) {
    boolean m8 = isM8();
    int sign = m8 ? 0x80 : 0x8000;
    int cIn = (p & FLAG_C) != 0 ? sign : 0;
    setFlag(FLAG_C, (val & 1) != 0);
    return ((val & maskM()) >>> 1) | cIn;
  }

  private void doRorMem(MemoryBus host, int addr24) {
    int res = doRorVal(readM(host, addr24));
    writeM(host, addr24, res);
    setNz(res, isM8());
  }

  private void doIncMem(MemoryBus host, int addr24) {
    int res = (readM(host, addr24) + 1) & maskM();
    writeM(host, addr24, res);
    setNz(res, isM8());
  }

  private void doDecMem(MemoryBus host, int addr24) {
    int res = (readM(host, addr24) - 1) & maskM();
    writeM(host, addr24, res);
    setNz(res, isM8());
  }

  private void doBit(int val) {
    boolean m8 = isM8();
    setFlag(FLAG_N, (val & (m8 ? 0x80 : 0x8000)) != 0);
    setFlag(FLAG_V, (val & (m8 ? 0x40 : 0x4000)) != 0);
    setFlag(FLAG_Z, (curA() & val) == 0);
  }

  private void doTsb(MemoryBus host, int addr24) {
    int mem = readM(host, addr24);
    int cur = curA();
    setFlag(FLAG_Z, (cur & mem) == 0);
    writeM(host, addr24, mem | cur);
  }

  private void doTrb(MemoryBus host, int addr24) {
    int mem = readM(host, addr24);
    int cur = curA();
    setFlag(FLAG_Z, (cur & mem) == 0);
    writeM(host, addr24, mem & ~cur);
  }

  private void branch8(MemoryBus host, boolean cond) {
    int rel = (byte) fetch8(host);
    if (cond) {
      pc = (pc + rel) & 0xFFFF;
    }
  }
}
