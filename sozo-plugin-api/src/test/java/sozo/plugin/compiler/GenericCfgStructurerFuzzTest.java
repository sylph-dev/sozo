package sozo.plugin.compiler;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.Test;
import sozo.plugin.compiler.GenericCfg.BasicBlock;
import sozo.plugin.compiler.GenericCfg.Terminator;
import sozo.plugin.compiler.GenericCfgStructurer.StructuredCfgResult;

/**
 * Seeded CFG fuzzing with a full behavioral equivalence oracle: executes both the raw {@link
 * GenericCfg} and the structured {@link StructuredStmt} AST over identical branch-decision
 * bitstreams and asserts bit-for-bit identical basic-block execution traces.
 */
public class GenericCfgStructurerFuzzTest {

  private static final int MAX_STEPS = 80;

  @Test
  public void behavioralEquivalenceOracleAcross300SeededRandomCfgs() {
    runEquivalenceFuzz(0xCF6_08AC_1EL, 300, false);
  }

  @Test
  public void behavioralEquivalenceOracleAcross300SeededRandomCfgsWithSwitches() {
    runEquivalenceFuzz(0x5717_C400_5EEDL, 300, true);
  }

  private static void runEquivalenceFuzz(long seed, int trials, boolean includeSwitches) {
    Random rng = new Random(seed);

    for (int trial = 0; trial < trials; trial++) {
      GenericCfg cfg = generateRandomCfg(rng, trial, includeSwitches);
      StructuredCfgResult structured = GenericCfgStructurer.structure(cfg);

      // Run 8 distinct decision streams per CFG (2,400 total execution traces)
      for (int run = 0; run < 8; run++) {
        int[] decisions = new int[MAX_STEPS * 4];
        for (int i = 0; i < decisions.length; i++) {
          decisions[i] = rng.nextInt(12);
        }
        List<Integer> rawTrace = executeRawCfg(cfg, decisions, MAX_STEPS);
        List<Integer> astTrace = executeStructuredAst(structured.body(), decisions, MAX_STEPS);
        assertEquals(
            "Trace mismatch on trial="
                + trial
                + " run="
                + run
                + "\nStructured:\n"
                + structured.prettyPrint(),
            rawTrace,
            astTrace);
      }
    }
  }

  private static GenericCfg generateRandomCfg(Random rng, int trial, boolean includeSwitches) {
    int n = 4 + rng.nextInt(9); // 4..12 basic blocks
    int exitId = n - 1;
    List<BasicBlock> blocks = new ArrayList<>(n);

    for (int i = 0; i < n; i++) {
      List<String> stmts =
          (i == 0 || rng.nextDouble() < 0.85) ? List.of("VISIT:" + i) : List.of();
      Terminator term;
      if (i == exitId) {
        term = Terminator.Return.VOID;
      } else {
        int roll = rng.nextInt(10);
        if (roll < 1 && i > 0) {
          term = Terminator.Return.VOID; // early return
        } else if (roll < 3) {
          // Unconditional jump (biased forward, occasional back-edge for loops)
          int tgt =
              (rng.nextDouble() < 0.75)
                  ? (i + 1 + rng.nextInt(n - 1 - i))
                  : rng.nextInt(n);
          term = new Terminator.Jump(tgt);
        } else if (includeSwitches && roll < 6) {
          // Multi-way switch (2..5 cases + default)
          int caseCount = 2 + rng.nextInt(4);
          List<Terminator.SwitchCase> cases = new ArrayList<>(caseCount);
          for (int c = 0; c < caseCount; c++) {
            int tgt =
                (rng.nextDouble() < 0.75)
                    ? (i + 1 + rng.nextInt(n - 1 - i))
                    : rng.nextInt(n);
            cases.add(new Terminator.SwitchCase(Integer.toString(c), tgt));
          }
          int defTgt =
              (rng.nextDouble() < 0.75)
                  ? (i + 1 + rng.nextInt(n - 1 - i))
                  : rng.nextInt(n);
          term = new Terminator.Switch("sw_" + i, cases, defTgt);
        } else {
          // Conditional branch
          int t =
              (rng.nextDouble() < 0.7)
                  ? (i + 1 + rng.nextInt(n - 1 - i))
                  : rng.nextInt(n);
          int f =
              (rng.nextDouble() < 0.7)
                  ? (i + 1 + rng.nextInt(n - 1 - i))
                  : rng.nextInt(n);
          term = new Terminator.Branch("c_" + i, t, f);
        }
      }
      blocks.add(new BasicBlock(i, "L_" + i, stmts, term));
    }
    return new GenericCfg("fuzz_cfg_" + trial, 0, blocks);
  }

  private static List<Integer> executeRawCfg(GenericCfg cfg, int[] decisions, int maxVisits) {
    List<Integer> trace = new ArrayList<>();
    int cur = cfg.entryBlockId();
    int decIdx = 0;
    int guard = 0;
    while (trace.size() < maxVisits && guard < maxVisits * 10) {
      guard++;
      BasicBlock bb = cfg.block(cur);
      for (String s : bb.statements()) {
        if (s.startsWith("VISIT:")) {
          trace.add(Integer.parseInt(s.substring(6)));
        }
      }
      Terminator term = bb.terminator();
      if (term instanceof Terminator.Return) {
        break;
      } else if (term instanceof Terminator.Jump jmp) {
        cur = jmp.targetBlockId();
      } else if (term instanceof Terminator.Branch br) {
        boolean take = (decisions[decIdx++ % decisions.length] & 1) != 0;
        cur = take ? br.trueTargetId() : br.falseTargetId();
      } else if (term instanceof Terminator.Switch sw) {
        int val = decisions[decIdx++ % decisions.length] % (sw.cases().size() + 1);
        if (val < sw.cases().size()) {
          cur = sw.cases().get(val).targetBlockId();
        } else if (sw.defaultTargetId() >= 0) {
          cur = sw.defaultTargetId();
        } else {
          break;
        }
      }
    }
    return trace;
  }

  /**
   * Flattens {@link StructuredStmt} into a linear bytecode with exact {@code If}/{@code Switch}/
   * {@code While}/{@code Goto}/{@code Label}/{@code Return} semantics so arbitrary {@code Goto}
   * jumps (even into or out of structured regions) execute faithfully.
   */
  private static List<Integer> executeStructuredAst(
      StructuredStmt root, int[] decisions, int maxSteps) {
    List<Instr> code = new ArrayList<>();
    Map<String, Integer> labels = new HashMap<>();
    lower(root, code, labels);

    List<Integer> trace = new ArrayList<>();
    int pc = 0;
    int decIdx = 0;
    int visits = 0;
    int guard = 0;
    while (pc >= 0 && pc < code.size() && visits < maxSteps && guard < maxSteps * 10) {
      guard++;
      Instr ins = code.get(pc);
      if (ins instanceof Instr.Visit v) {
        trace.add(v.blockId);
        visits++;
        pc++;
      } else if (ins instanceof Instr.Halt) {
        break;
      } else if (ins instanceof Instr.JumpTarget jt) {
        pc = jt.targetPc;
      } else if (ins instanceof Instr.GotoLabel gl) {
        pc = labels.get(gl.label);
      } else if (ins instanceof Instr.BranchIfFalse bif) {
        boolean condVal = evalCondition(bif.condExpr, decisions, decIdx);
        if (!"true".equals(bif.condExpr)) {
          decIdx++;
        }
        if (condVal) {
          pc++;
        } else {
          pc = bif.falsePc;
        }
      } else if (ins instanceof Instr.SwitchDispatch sw) {
        int val = decisions[decIdx++ % decisions.length] % (sw.casePcs.length + 1);
        if (val < sw.casePcs.length) {
          pc = sw.casePcs[val];
        } else {
          pc = sw.defaultPc;
        }
      }
    }
    return trace;
  }

  private static boolean evalCondition(String expr, int[] decisions, int decIdx) {
    if ("true".equals(expr)) {
      return true;
    }
    boolean negated = false;
    String cur = expr;
    while (cur.startsWith("not (") && cur.endsWith(")")) {
      negated = !negated;
      cur = cur.substring(5, cur.length() - 1);
    }
    boolean raw = (decisions[decIdx % decisions.length] & 1) != 0;
    return negated ? !raw : raw;
  }

  private sealed interface Instr
      permits Instr.Visit,
          Instr.Halt,
          Instr.JumpTarget,
          Instr.GotoLabel,
          Instr.BranchIfFalse,
          Instr.SwitchDispatch {
    record Visit(int blockId) implements Instr {}
    record Halt() implements Instr {}
    final class JumpTarget implements Instr {
      int targetPc;
      JumpTarget(int targetPc) {
        this.targetPc = targetPc;
      }
    }
    record GotoLabel(String label) implements Instr {}
    final class BranchIfFalse implements Instr {
      final String condExpr;
      int falsePc;
      BranchIfFalse(String condExpr, int falsePc) {
        this.condExpr = condExpr;
        this.falsePc = falsePc;
      }
    }
    final class SwitchDispatch implements Instr {
      final int[] casePcs;
      int defaultPc;
      SwitchDispatch(int caseCount) {
        this.casePcs = new int[caseCount];
      }
    }
  }

  private static void lower(StructuredStmt stmt, List<Instr> code, Map<String, Integer> labels) {
    if (stmt == null) {
      return;
    }
    if (stmt instanceof StructuredStmt.Seq seq) {
      for (StructuredStmt child : seq.statements()) {
        lower(child, code, labels);
      }
    } else if (stmt instanceof StructuredStmt.LeafBlock leaf) {
      for (String s : leaf.statements()) {
        if (s.startsWith("VISIT:")) {
          code.add(new Instr.Visit(Integer.parseInt(s.substring(6))));
        }
      }
    } else if (stmt instanceof StructuredStmt.Label l) {
      labels.put(l.name(), code.size());
    } else if (stmt instanceof StructuredStmt.Goto g) {
      code.add(new Instr.GotoLabel(g.targetLabel()));
    } else if (stmt instanceof StructuredStmt.Return) {
      code.add(new Instr.Halt());
    } else if (stmt instanceof StructuredStmt.If ifStmt) {
      Instr.BranchIfFalse br = new Instr.BranchIfFalse(ifStmt.conditionExpr(), -1);
      code.add(br);
      lower(ifStmt.thenBranch(), code, labels);
      if (ifStmt.elseBranch() != null) {
        Instr.JumpTarget skipElse = new Instr.JumpTarget(-1);
        code.add(skipElse);
        br.falsePc = code.size();
        lower(ifStmt.elseBranch(), code, labels);
        skipElse.targetPc = code.size();
      } else {
        br.falsePc = code.size();
      }
    } else if (stmt instanceof StructuredStmt.Switch swStmt) {
      Instr.SwitchDispatch disp = new Instr.SwitchDispatch(swStmt.cases().size());
      code.add(disp);
      List<Instr.JumpTarget> breaks = new ArrayList<>();
      for (int i = 0; i < swStmt.cases().size(); i++) {
        disp.casePcs[i] = code.size();
        lower(swStmt.cases().get(i).body(), code, labels);
        Instr.JumpTarget brk = new Instr.JumpTarget(-1);
        code.add(brk);
        breaks.add(brk);
      }
      disp.defaultPc = code.size();
      if (swStmt.defaultBranch() != null) {
        lower(swStmt.defaultBranch(), code, labels);
      }
      int endPc = code.size();
      for (Instr.JumpTarget brk : breaks) {
        brk.targetPc = endPc;
      }
    } else if (stmt instanceof StructuredStmt.While whileStmt) {
      int loopStart = code.size();
      Instr.BranchIfFalse br = new Instr.BranchIfFalse(whileStmt.conditionExpr(), -1);
      code.add(br);
      lower(whileStmt.body(), code, labels);
      code.add(new Instr.JumpTarget(loopStart));
      br.falsePc = code.size();
    }
  }
}
