package sozo.plugin.compiler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.List;
import org.junit.Test;
import sozo.plugin.compiler.GenericCfg.BasicBlock;
import sozo.plugin.compiler.GenericCfg.Terminator;
import sozo.plugin.compiler.GenericCfgStructurer.StructuredCfgResult;

public class GenericCfgStructurerTest {

  @Test
  public void structuresDiamondIfElseWithZeroGotos() {
    GenericCfg cfg =
        new GenericCfg(
            "diamond_fn",
            0,
            List.of(
                new BasicBlock(0, "L_entry", List.of("local x = read_state()"), new Terminator.Branch("x > 0", 1, 2)),
                new BasicBlock(1, "L_then", List.of("do_positive()"), new Terminator.Jump(3)),
                new BasicBlock(2, "L_else", List.of("do_non_positive()"), new Terminator.Jump(3)),
                new BasicBlock(3, "L_merge", List.of("finish()"), Terminator.Return.VOID)));

    StructuredCfgResult res = GenericCfgStructurer.structure(cfg);
    assertEquals(1, res.structuredIfs());
    assertEquals(0, res.structuredLoops());
    assertEquals(0, res.remainingGotos());
    assertEquals(Integer.valueOf(3), res.ipdom().get(0));
    assertEquals(Integer.valueOf(0), res.idom().get(3));

    String code = res.prettyPrint();
    assertTrue(code.contains("if x > 0 then"));
    assertTrue(code.contains("else"));
    assertTrue(code.contains("finish()"));
  }

  @Test
  public void structuresNaturalWhileLoopWithNestedIf() {
    GenericCfg cfg =
        new GenericCfg(
            "loop_with_if",
            0,
            List.of(
                new BasicBlock(0, "L_init", List.of("local i = 0"), new Terminator.Jump(1)),
                new BasicBlock(1, "L_hdr", Collections.emptyList(), new Terminator.Branch("i < 10", 2, 5)),
                new BasicBlock(2, "L_check", Collections.emptyList(), new Terminator.Branch("i % 2 == 0", 3, 4)),
                new BasicBlock(3, "L_even", List.of("emit_even(i)"), new Terminator.Jump(4)),
                new BasicBlock(4, "L_step", List.of("i = i + 1"), new Terminator.Jump(1)),
                new BasicBlock(5, "L_done", List.of("return_ok()"), Terminator.Return.VOID)));

    StructuredCfgResult res = GenericCfgStructurer.structure(cfg);
    assertEquals(1, res.structuredLoops());
    assertEquals(1, res.structuredIfs());
    assertEquals(0, res.remainingGotos());
    assertTrue(res.naturalLoops().containsKey(1));
    assertEquals(List.of(5), res.naturalLoops().get(1).exitTargets());

    String code = res.prettyPrint();
    assertTrue(code.contains("while i < 10 do"));
    assertTrue(code.contains("if i % 2 == 0 then"));
    assertTrue(code.contains("i = i + 1"));
  }

  @Test
  public void fallsBackToGotoOnlyForIrreducibleMultiEntryLoop() {
    // Classic irreducible two-entry loop: 0 -> {1, 2}, 1 <-> 2, 2 -> 3 (exit).
    GenericCfg cfg =
        new GenericCfg(
            "irreducible_fn",
            0,
            List.of(
                new BasicBlock(0, "L_entry", Collections.emptyList(), new Terminator.Branch("flag", 1, 2)),
                new BasicBlock(1, "L_left", List.of("step_left()"), new Terminator.Jump(2)),
                new BasicBlock(2, "L_right", List.of("step_right()"), new Terminator.Branch("again", 1, 3)),
                new BasicBlock(3, "L_exit", List.of("done()"), Terminator.Return.VOID)));

    StructuredCfgResult res = GenericCfgStructurer.structure(cfg);
    assertTrue("Irreducible loop should emit at least one goto", res.remainingGotos() >= 1);
    String code = res.prettyPrint();
    assertTrue(code.contains("step_left()"));
    assertTrue(code.contains("step_right()"));
    assertTrue(code.contains("goto "));
  }
}
