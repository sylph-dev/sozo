package sozo.luascript;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import sozo.luascript.runtime.CopHandler;
import sozo.luascript.runtime.CopOutcome;
import sozo.luascript.runtime.CpuSnapshot;
import sozo.luascript.runtime.FlatMemoryBus;
import sozo.luascript.runtime.MiniCpu65816;

public class MiniCpu65816Test {

  @Test
  public void executesNative16BitArithmeticMemoryAndStackOps() {
    FlatMemoryBus bus = new FlatMemoryBus();
    // REP #$30; LDA #$1234; ADC #$0010; STA $0010; PHX; PLY; RTL
    byte[] code =
        new byte[] {
          (byte) 0xC2, 0x30, // REP #$30 (16-bit A, X/Y)
          0x18, // CLC
          (byte) 0xA9, 0x34, 0x12, // LDA #$1234
          0x69, 0x10, 0x00, // ADC #$0010 -> $1244
          (byte) 0x8D, 0x10, 0x00, // STA $0010
          (byte) 0xDA, // PHX
          0x7A, // PLY
          0x6B // RTL
        };
    bus.loadCode(0x80, 0x8000, code);
    // Push sentinel return address ($80:FFFF - 1 = $80:FFFE) onto stack at $01FD..$01FF
    bus.write8(0x0001FD, 0xFE);
    bus.write8(0x0001FE, 0xFF);
    bus.write8(0x0001FF, 0x80);

    MiniCpu65816 cpu = new MiniCpu65816(CopHandler.yieldAll());
    CpuSnapshot entry = CpuSnapshot.of(0x80, 0x8000, 0x01FC, 0x0000, 0x00AA, 0x0000, 0, 0x7E, 0x30, false);
    MiniCpu65816.RunResult res = cpu.execute(bus, entry, 100, 0x80FFFF, false, null);

    assertEquals(MiniCpu65816.StopReason.RETURNED, res.reason());
    assertEquals(0x1244, res.finalState().a());
    assertEquals(0x00AA, res.finalState().y());
    assertEquals(0x44, bus.read8(0x7E0010));
    assertEquals(0x12, bus.read8(0x7E0011));
  }

  @Test
  public void dispatchesCopInstructionToPluggableCopHandler() {
    FlatMemoryBus bus = new FlatMemoryBus();
    // COP #$2A; LDA #$0055; RTL
    byte[] code =
        new byte[] {
          0x02, 0x2A, // COP #$2A
          (byte) 0xC2, 0x20, // REP #$20
          (byte) 0xA9, 0x55, 0x00, // LDA #$0055
          0x6B // RTL
        };
    bus.loadCode(0x80, 0x9000, code);
    bus.write8(0x0001FD, 0xFE);
    bus.write8(0x0001FE, 0xFF);
    bus.write8(0x0001FF, 0x80);

    int[] seenSig = {-1};
    CopHandler handler =
        (b, sig, before) -> {
          seenSig[0] = sig;
          return CopOutcome.of(
              CopOutcome.Kind.CONTINUE,
              CpuSnapshot.of(
                  before.k(),
                  (before.pc() + 2) & 0xFFFF,
                  before.s0(),
                  before.dp(),
                  0x0077,
                  before.y(),
                  before.a(),
                  before.db(),
                  before.p(),
                  before.e()));
        };

    MiniCpu65816 cpu = new MiniCpu65816(handler);
    CpuSnapshot entry = CpuSnapshot.of(0x80, 0x9000, 0x01FC, 0x0000, 0, 0, 0, 0x7E, 0x30, false);
    MiniCpu65816.RunResult res = cpu.execute(bus, entry, 100, 0x80FFFF, false, null);

    assertEquals(MiniCpu65816.StopReason.RETURNED, res.reason());
    assertEquals(0x2A, seenSig[0]);
    assertEquals(1, res.copCalls());
    assertEquals(0x0077, res.finalState().x());
    assertEquals(0x0055, res.finalState().a());
  }
}
