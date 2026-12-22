package sozo.plugin.compiler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import sozo.plugin.compiler.GenericCfg.BasicBlock;
import sozo.plugin.compiler.GenericCfg.Terminator;

/**
 * Game-agnostic CFG structurer: computes Reverse Post-Order (RPO), Cooper-Harvey-Kennedy immediate
 * dominators ({@code idom}), immediate post-dominators ({@code ipdom}), and natural loops, then
 * structures the CFG into a {@link StructuredStmt} tree ({@code Seq}, {@code If}, {@code While},
 * {@code Return}, {@code LeafBlock}, with {@code Goto}/{@code Label} fallback only for irreducible
 * multi-entry graphs or abnormal exits).
 */
public final class GenericCfgStructurer {

  private static final int VIRTUAL_EXIT = -1;

  /** Detected natural loop metadata. */
  public record NaturalLoop(
      int headerId, Set<Integer> bodyIds, Set<Integer> backEdgeTails, List<Integer> exitTargets) {
    public NaturalLoop {
      bodyIds = Collections.unmodifiableSet(new LinkedHashSet<>(bodyIds));
      backEdgeTails = Collections.unmodifiableSet(new LinkedHashSet<>(backEdgeTails));
      exitTargets = Collections.unmodifiableList(new ArrayList<>(exitTargets));
    }
  }

  /** Complete structuring output including CFG analysis artifacts and AST metrics. */
  public record StructuredCfgResult(
      String functionName,
      StructuredStmt body,
      List<Integer> rpoOrder,
      Map<Integer, Integer> idom,
      Map<Integer, Integer> ipdom,
      Map<Integer, NaturalLoop> naturalLoops,
      int structuredIfs,
      int structuredLoops,
      int remainingGotos) {
    public StructuredCfgResult {
      Objects.requireNonNull(functionName, "functionName");
      Objects.requireNonNull(body, "body");
      rpoOrder = Collections.unmodifiableList(new ArrayList<>(rpoOrder));
      idom = Collections.unmodifiableMap(new LinkedHashMap<>(idom));
      ipdom = Collections.unmodifiableMap(new LinkedHashMap<>(ipdom));
      naturalLoops = Collections.unmodifiableMap(new LinkedHashMap<>(naturalLoops));
    }

    /** Renders the structured IR as readable Lua-like pseudocode for inspection or debugging. */
    public String prettyPrint() {
      StringBuilder sb = new StringBuilder();
      sb.append("function ").append(functionName).append("()\n");
      appendPretty(body, 1, sb);
      sb.append("end\n");
      return sb.toString();
    }
  }

  private record LoopContext(int headerId, Set<Integer> bodyIds, int exitTargetId) {}

  private GenericCfgStructurer() {}

  /** Structures {@code cfg} into a {@link StructuredCfgResult}. */
  public static StructuredCfgResult structure(GenericCfg cfg) {
    Objects.requireNonNull(cfg, "cfg");

    Map<Integer, List<Integer>> succs = new LinkedHashMap<>();
    Map<Integer, List<Integer>> preds = new LinkedHashMap<>();
    for (int id : cfg.blocks().keySet()) {
      succs.put(id, new ArrayList<>());
      preds.put(id, new ArrayList<>());
    }
    for (BasicBlock bb : cfg.blocks().values()) {
      for (int s : bb.terminator().successorIds()) {
        if (!cfg.blocks().containsKey(s)) {
          throw new IllegalArgumentException(
              "Block " + bb.id() + " references unknown successor block " + s);
        }
        if (!succs.get(bb.id()).contains(s)) {
          succs.get(bb.id()).add(s);
          preds.get(s).add(bb.id());
        }
      }
    }

    List<Integer> rpo = computeRpo(cfg.entryBlockId(), succs);
    Map<Integer, Integer> idom = computeDominators(cfg.entryBlockId(), rpo, preds);
    Map<Integer, Integer> ipdom = computePostDominators(rpo, succs, preds);
    Map<Integer, NaturalLoop> naturalLoops = detectNaturalLoops(rpo, succs, preds, idom);

    List<StructuredStmt> rawStmts = new ArrayList<>();
    Set<Integer> emitted = new HashSet<>();
    StructurerState state =
        new StructurerState(cfg, succs, idom, ipdom, naturalLoops, emitted);

    state.structureFrom(cfg.entryBlockId(), -1, null, rawStmts);
    for (int id : rpo) {
      if (!emitted.contains(id)) {
        state.structureFrom(id, -1, null, rawStmts);
      }
    }

    Set<String> usedLabels = new HashSet<>();
    collectGotoTargets(rawStmts, usedLabels);
    List<StructuredStmt> pruned = pruneUnusedLabels(rawStmts, usedLabels);
    StructuredStmt root = wrapSeq(pruned);

    int[] metrics = new int[3]; // [0]=ifs, [1]=loops, [2]=gotos
    collectMetrics(root, metrics);

    return new StructuredCfgResult(
        cfg.functionName(),
        root,
        rpo,
        idom,
        ipdom,
        naturalLoops,
        metrics[0],
        metrics[1],
        metrics[2]);
  }

  private static List<Integer> computeRpo(int entryId, Map<Integer, List<Integer>> succs) {
    Set<Integer> visited = new HashSet<>();
    List<Integer> postOrder = new ArrayList<>();
    dfsPostOrder(entryId, succs, visited, postOrder);
    Collections.reverse(postOrder);
    return postOrder;
  }

  private static void dfsPostOrder(
      int node, Map<Integer, List<Integer>> succs, Set<Integer> visited, List<Integer> postOrder) {
    if (!visited.add(node)) {
      return;
    }
    List<Integer> out = succs.getOrDefault(node, Collections.emptyList());
    for (int s : out) {
      dfsPostOrder(s, succs, visited, postOrder);
    }
    postOrder.add(node);
  }

  /** Cooper-Harvey-Kennedy iterative dominator algorithm. */
  private static Map<Integer, Integer> computeDominators(
      int entryId, List<Integer> rpo, Map<Integer, List<Integer>> preds) {
    Map<Integer, Integer> rpoIndex = new HashMap<>(rpo.size() * 2 + 1);
    for (int i = 0; i < rpo.size(); i++) {
      rpoIndex.put(rpo.get(i), i);
    }

    Map<Integer, Integer> idom = new LinkedHashMap<>();
    idom.put(entryId, entryId);

    boolean changed = true;
    while (changed) {
      changed = false;
      for (int node : rpo) {
        if (node == entryId) {
          continue;
        }
        Integer newIdom = null;
        for (int p : preds.getOrDefault(node, Collections.emptyList())) {
          if (!idom.containsKey(p)) {
            continue;
          }
          if (newIdom == null) {
            newIdom = p;
          } else {
            newIdom = intersect(p, newIdom, idom, rpoIndex);
          }
        }
        if (newIdom != null && !newIdom.equals(idom.get(node))) {
          idom.put(node, newIdom);
          changed = true;
        }
      }
    }
    return idom;
  }

  private static int intersect(
      int b1, int b2, Map<Integer, Integer> idom, Map<Integer, Integer> rpoIndex) {
    int f1 = b1;
    int f2 = b2;
    while (f1 != f2) {
      while (rpoIndex.get(f1) > rpoIndex.get(f2)) {
        f1 = idom.get(f1);
      }
      while (rpoIndex.get(f2) > rpoIndex.get(f1)) {
        f2 = idom.get(f2);
      }
    }
    return f1;
  }

  private static boolean dominates(int a, int b, Map<Integer, Integer> idom) {
    Integer cur = b;
    while (cur != null) {
      if (cur == a) {
        return true;
      }
      Integer parent = idom.get(cur);
      if (parent == null || parent.equals(cur)) {
        break;
      }
      cur = parent;
    }
    return false;
  }

  /** Computes immediate post-dominators using a reversed CFG rooted at {@link #VIRTUAL_EXIT}. */
  private static Map<Integer, Integer> computePostDominators(
      List<Integer> rpo,
      Map<Integer, List<Integer>> succs,
      Map<Integer, List<Integer>> preds) {
    Set<Integer> reachable = new LinkedHashSet<>(rpo);
    Map<Integer, List<Integer>> revSuccs = new LinkedHashMap<>();
    Map<Integer, List<Integer>> revPreds = new LinkedHashMap<>();
    revSuccs.put(VIRTUAL_EXIT, new ArrayList<>());
    revPreds.put(VIRTUAL_EXIT, new ArrayList<>());
    for (int id : reachable) {
      revSuccs.put(id, new ArrayList<>());
      revPreds.put(id, new ArrayList<>());
    }
    for (int id : reachable) {
      List<Integer> out = succs.getOrDefault(id, Collections.emptyList());
      boolean hasReachableSucc = false;
      for (int s : out) {
        if (reachable.contains(s)) {
          hasReachableSucc = true;
          revSuccs.get(s).add(id);
          revPreds.get(id).add(s);
        }
      }
      if (!hasReachableSucc) {
        revSuccs.get(VIRTUAL_EXIT).add(id);
        revPreds.get(id).add(VIRTUAL_EXIT);
      }
    }

    // If any reachable node cannot reach VIRTUAL_EXIT (e.g. an infinite loop), attach its tail
    // nodes to VIRTUAL_EXIT so post-dominators stay well-defined.
    List<Integer> revRpo = computeRpo(VIRTUAL_EXIT, revSuccs);
    if (revRpo.size() < reachable.size() + 1) {
      Set<Integer> seen = new HashSet<>(revRpo);
      for (int i = rpo.size() - 1; i >= 0; i--) {
        int id = rpo.get(i);
        if (!seen.contains(id)) {
          revSuccs.get(VIRTUAL_EXIT).add(id);
          revPreds.get(id).add(VIRTUAL_EXIT);
          revRpo = computeRpo(VIRTUAL_EXIT, revSuccs);
          seen = new HashSet<>(revRpo);
        }
      }
    }

    Map<Integer, Integer> rawIpdom = computeDominators(VIRTUAL_EXIT, revRpo, revPreds);
    Map<Integer, Integer> out = new LinkedHashMap<>();
    for (int id : rpo) {
      Integer pd = rawIpdom.get(id);
      if (pd != null && pd != VIRTUAL_EXIT) {
        out.put(id, pd);
      }
    }
    return out;
  }

  /** Detects natural loops from back-edges {@code u -> h} where {@code h} dominates {@code u}. */
  private static Map<Integer, NaturalLoop> detectNaturalLoops(
      List<Integer> rpo,
      Map<Integer, List<Integer>> succs,
      Map<Integer, List<Integer>> preds,
      Map<Integer, Integer> idom) {
    Map<Integer, Set<Integer>> bodiesByHeader = new LinkedHashMap<>();
    Map<Integer, Set<Integer>> tailsByHeader = new LinkedHashMap<>();

    for (int u : rpo) {
      for (int h : succs.getOrDefault(u, Collections.emptyList())) {
        if (dominates(h, u, idom)) {
          Set<Integer> body =
              bodiesByHeader.computeIfAbsent(h, k -> new LinkedHashSet<>());
          Set<Integer> tails =
              tailsByHeader.computeIfAbsent(h, k -> new LinkedHashSet<>());
          tails.add(u);
          body.add(h);
          if (body.add(u)) {
            Deque<Integer> worklist = new ArrayDeque<>();
            worklist.push(u);
            while (!worklist.isEmpty()) {
              int cur = worklist.pop();
              for (int p : preds.getOrDefault(cur, Collections.emptyList())) {
                if (body.add(p)) {
                  worklist.push(p);
                }
              }
            }
          }
        }
      }
    }

    Map<Integer, NaturalLoop> out = new LinkedHashMap<>();
    for (Map.Entry<Integer, Set<Integer>> e : bodiesByHeader.entrySet()) {
      int header = e.getKey();
      Set<Integer> body = e.getValue();
      List<Integer> exits = new ArrayList<>();
      for (int member : body) {
        for (int s : succs.getOrDefault(member, Collections.emptyList())) {
          if (!body.contains(s) && !exits.contains(s)) {
            exits.add(s);
          }
        }
      }
      out.put(header, new NaturalLoop(header, body, tailsByHeader.get(header), exits));
    }
    return out;
  }

  private static final class StructurerState {
    final GenericCfg cfg;
    final Map<Integer, List<Integer>> succs;
    final Map<Integer, Integer> idom;
    final Map<Integer, Integer> ipdom;
    final Map<Integer, NaturalLoop> loopsByHeader;
    final Set<Integer> emitted;

    StructurerState(
        GenericCfg cfg,
        Map<Integer, List<Integer>> succs,
        Map<Integer, Integer> idom,
        Map<Integer, Integer> ipdom,
        Map<Integer, NaturalLoop> loopsByHeader,
        Set<Integer> emitted) {
      this.cfg = cfg;
      this.succs = succs;
      this.idom = idom;
      this.ipdom = ipdom;
      this.loopsByHeader = loopsByHeader;
      this.emitted = emitted;
    }

    String labelFor(int blockId) {
      return cfg.block(blockId).label();
    }

    void structureFrom(
        int blockId, int stopAt, LoopContext activeLoop, List<StructuredStmt> out) {
      if (blockId < 0 || blockId == stopAt) {
        return;
      }
      if (activeLoop != null && blockId == activeLoop.headerId()) {
        // Back-edge to the active while-loop header: only implicit when stopAt == headerId
        // (handled above); otherwise emit an explicit jump back to the loop header.
        out.add(new StructuredStmt.Goto(labelFor(blockId)));
        return;
      }
      if (activeLoop != null && !activeLoop.bodyIds().contains(blockId)) {
        // Abnormal exit out of loop body.
        out.add(new StructuredStmt.Goto(labelFor(blockId)));
        return;
      }
      if (emitted.contains(blockId)) {
        out.add(new StructuredStmt.Goto(labelFor(blockId)));
        return;
      }

      NaturalLoop loop = loopsByHeader.get(blockId);
      if (loop != null && (activeLoop == null || activeLoop.headerId() != blockId)) {
        structureLoop(loop, stopAt, activeLoop, out);
        return;
      }

      emitBlockAndContinue(blockId, stopAt, activeLoop, out);
    }

    private void structureLoop(
        NaturalLoop loop, int stopAt, LoopContext outerLoop, List<StructuredStmt> out) {
      int headerId = loop.headerId();
      BasicBlock header = cfg.block(headerId);
      emitted.add(headerId);
      out.add(new StructuredStmt.Label(header.label()));

      if (header.terminator() instanceof Terminator.Branch br) {
        boolean trueInLoop = loop.bodyIds().contains(br.trueTargetId());
        boolean falseInLoop = loop.bodyIds().contains(br.falseTargetId());

        if (trueInLoop && !falseInLoop) {
          emitPreTestedWhile(
              header, br.conditionExpr(), br.trueTargetId(), br.falseTargetId(), loop, stopAt, outerLoop, out);
          return;
        }
        if (falseInLoop && !trueInLoop) {
          emitPreTestedWhile(
              header, negate(br.conditionExpr()), br.falseTargetId(), br.trueTargetId(), loop, stopAt, outerLoop, out);
          return;
        }
      }

      // General / infinite loop fallback: while (true) { ... }
      int exitTarget = loop.exitTargets().size() == 1 ? loop.exitTargets().get(0) : -1;
      LoopContext innerCtx = new LoopContext(headerId, loop.bodyIds(), exitTarget);
      List<StructuredStmt> loopBody = new ArrayList<>();
      if (!header.statements().isEmpty()) {
        loopBody.add(new StructuredStmt.LeafBlock(header.id(), header.label(), header.statements()));
      }
      emitTerminator(header, headerId, innerCtx, loopBody);
      out.add(new StructuredStmt.While("true", wrapSeq(loopBody)));

      if (exitTarget >= 0
          && exitTarget != stopAt
          && !emitted.contains(exitTarget)
          && (outerLoop == null || outerLoop.bodyIds().contains(exitTarget))) {
        structureFrom(exitTarget, stopAt, outerLoop, out);
      }
    }

    private void emitPreTestedWhile(
        BasicBlock header,
        String whileCond,
        int bodyEntryId,
        int exitTargetId,
        NaturalLoop loop,
        int stopAt,
        LoopContext outerLoop,
        List<StructuredStmt> out) {
      if (!header.statements().isEmpty()) {
        out.add(new StructuredStmt.LeafBlock(header.id(), header.label(), header.statements()));
      }
      LoopContext innerCtx = new LoopContext(header.id(), loop.bodyIds(), exitTargetId);
      List<StructuredStmt> loopBody = new ArrayList<>();
      structureFrom(bodyEntryId, header.id(), innerCtx, loopBody);
      if (!header.statements().isEmpty()) {
        loopBody.add(new StructuredStmt.LeafBlock(header.id(), header.label(), header.statements()));
      }
      out.add(new StructuredStmt.While(whileCond, wrapSeq(loopBody)));

      if (exitTargetId != stopAt
          && !emitted.contains(exitTargetId)
          && (outerLoop == null || outerLoop.bodyIds().contains(exitTargetId))) {
        structureFrom(exitTargetId, stopAt, outerLoop, out);
      } else if (exitTargetId != stopAt) {
        out.add(new StructuredStmt.Goto(labelFor(exitTargetId)));
      }
    }

    private void emitBlockAndContinue(
        int blockId, int stopAt, LoopContext activeLoop, List<StructuredStmt> out) {
      BasicBlock bb = cfg.block(blockId);
      emitted.add(blockId);
      out.add(new StructuredStmt.Label(bb.label()));
      if (!bb.statements().isEmpty()) {
        out.add(new StructuredStmt.LeafBlock(bb.id(), bb.label(), bb.statements()));
      }
      emitTerminator(bb, stopAt, activeLoop, out);
    }

    private void emitTerminator(
        BasicBlock bb, int stopAt, LoopContext activeLoop, List<StructuredStmt> out) {
      Terminator term = bb.terminator();
      if (term instanceof Terminator.Return ret) {
        out.add(new StructuredStmt.Return(ret.valueExpr()));
      } else if (term instanceof Terminator.Jump jmp) {
        structureFrom(jmp.targetBlockId(), stopAt, activeLoop, out);
      } else if (term instanceof Terminator.Branch br) {
        int merge = ipdom.getOrDefault(bb.id(), -1);
        int innerStop = stopAt;
        if (merge >= 0 && merge != bb.id()) {
          if (activeLoop == null || activeLoop.bodyIds().contains(merge)) {
            innerStop = merge;
          }
        }

        List<StructuredStmt> thenOut = new ArrayList<>();
        List<StructuredStmt> elseOut = new ArrayList<>();
        if (br.trueTargetId() != innerStop) {
          structureFrom(br.trueTargetId(), innerStop, activeLoop, thenOut);
        }
        if (br.falseTargetId() != innerStop) {
          structureFrom(br.falseTargetId(), innerStop, activeLoop, elseOut);
        }

        if (thenOut.isEmpty() && !elseOut.isEmpty()) {
          out.add(new StructuredStmt.If(negate(br.conditionExpr()), wrapSeq(elseOut), null));
        } else {
          StructuredStmt elseStmt = elseOut.isEmpty() ? null : wrapSeq(elseOut);
          out.add(new StructuredStmt.If(br.conditionExpr(), wrapSeq(thenOut), elseStmt));
        }

        if (innerStop >= 0
            && innerStop != stopAt
            && (activeLoop == null || activeLoop.bodyIds().contains(innerStop))) {
          if (!emitted.contains(innerStop)) {
            structureFrom(innerStop, stopAt, activeLoop, out);
          } else {
            out.add(new StructuredStmt.Goto(labelFor(innerStop)));
          }
        }
      } else if (term instanceof Terminator.Switch sw) {
        int merge = ipdom.getOrDefault(bb.id(), -1);
        int innerStop = stopAt;
        if (merge >= 0 && merge != bb.id()) {
          if (activeLoop == null || activeLoop.bodyIds().contains(merge)) {
            innerStop = merge;
          }
        }

        List<StructuredStmt.SwitchCaseStmt> caseStmts = new ArrayList<>(sw.cases().size());
        for (Terminator.SwitchCase c : sw.cases()) {
          List<StructuredStmt> armOut = new ArrayList<>();
          if (c.targetBlockId() != innerStop) {
            structureFrom(c.targetBlockId(), innerStop, activeLoop, armOut);
          }
          caseStmts.add(new StructuredStmt.SwitchCaseStmt(c.caseLabel(), wrapSeq(armOut)));
        }

        StructuredStmt defaultStmt = null;
        if (sw.defaultTargetId() >= 0) {
          List<StructuredStmt> defOut = new ArrayList<>();
          if (sw.defaultTargetId() != innerStop) {
            structureFrom(sw.defaultTargetId(), innerStop, activeLoop, defOut);
          }
          defaultStmt = defOut.isEmpty() ? null : wrapSeq(defOut);
        }

        out.add(new StructuredStmt.Switch(sw.selectorExpr(), caseStmts, defaultStmt));

        if (innerStop >= 0
            && innerStop != stopAt
            && (activeLoop == null || activeLoop.bodyIds().contains(innerStop))) {
          if (!emitted.contains(innerStop)) {
            structureFrom(innerStop, stopAt, activeLoop, out);
          } else {
            out.add(new StructuredStmt.Goto(labelFor(innerStop)));
          }
        }
      }
    }
  }

  private static String negate(String cond) {
    if (cond.startsWith("not (") && cond.endsWith(")")) {
      return cond.substring(5, cond.length() - 1);
    }
    return "not (" + cond + ")";
  }

  private static StructuredStmt wrapSeq(List<StructuredStmt> stmts) {
    if (stmts.isEmpty()) {
      return StructuredStmt.Seq.EMPTY;
    }
    if (stmts.size() == 1) {
      return stmts.get(0);
    }
    return new StructuredStmt.Seq(stmts);
  }

  private static void collectGotoTargets(List<StructuredStmt> stmts, Set<String> out) {
    for (StructuredStmt s : stmts) {
      collectGotoTargets(s, out);
    }
  }

  private static void collectGotoTargets(StructuredStmt stmt, Set<String> out) {
    if (stmt == null) {
      return;
    }
    if (stmt instanceof StructuredStmt.Goto g) {
      out.add(g.targetLabel());
    } else if (stmt instanceof StructuredStmt.Seq seq) {
      collectGotoTargets(seq.statements(), out);
    } else if (stmt instanceof StructuredStmt.If ifStmt) {
      collectGotoTargets(ifStmt.thenBranch(), out);
      collectGotoTargets(ifStmt.elseBranch(), out);
    } else if (stmt instanceof StructuredStmt.Switch swStmt) {
      for (StructuredStmt.SwitchCaseStmt c : swStmt.cases()) {
        collectGotoTargets(c.body(), out);
      }
      collectGotoTargets(swStmt.defaultBranch(), out);
    } else if (stmt instanceof StructuredStmt.While whileStmt) {
      collectGotoTargets(whileStmt.body(), out);
    }
  }

  private static List<StructuredStmt> pruneUnusedLabels(
      List<StructuredStmt> stmts, Set<String> usedLabels) {
    List<StructuredStmt> out = new ArrayList<>(stmts.size());
    for (StructuredStmt s : stmts) {
      StructuredStmt cleaned = pruneUnusedLabels(s, usedLabels);
      if (cleaned != null) {
        out.add(cleaned);
      }
    }
    return out;
  }

  private static StructuredStmt pruneUnusedLabels(StructuredStmt stmt, Set<String> usedLabels) {
    if (stmt == null) {
      return null;
    }
    if (stmt instanceof StructuredStmt.Label l) {
      return usedLabels.contains(l.name()) ? l : null;
    }
    if (stmt instanceof StructuredStmt.Seq seq) {
      return wrapSeq(pruneUnusedLabels(seq.statements(), usedLabels));
    }
    if (stmt instanceof StructuredStmt.If ifStmt) {
      StructuredStmt t = pruneUnusedLabels(ifStmt.thenBranch(), usedLabels);
      StructuredStmt e = pruneUnusedLabels(ifStmt.elseBranch(), usedLabels);
      return new StructuredStmt.If(
          ifStmt.conditionExpr(), t != null ? t : StructuredStmt.Seq.EMPTY, e);
    }
    if (stmt instanceof StructuredStmt.Switch swStmt) {
      List<StructuredStmt.SwitchCaseStmt> cleanedCases = new ArrayList<>(swStmt.cases().size());
      for (StructuredStmt.SwitchCaseStmt c : swStmt.cases()) {
        StructuredStmt b = pruneUnusedLabels(c.body(), usedLabels);
        cleanedCases.add(
            new StructuredStmt.SwitchCaseStmt(
                c.caseLabel(), b != null ? b : StructuredStmt.Seq.EMPTY));
      }
      StructuredStmt d = pruneUnusedLabels(swStmt.defaultBranch(), usedLabels);
      return new StructuredStmt.Switch(swStmt.selectorExpr(), cleanedCases, d);
    }
    if (stmt instanceof StructuredStmt.While whileStmt) {
      StructuredStmt b = pruneUnusedLabels(whileStmt.body(), usedLabels);
      return new StructuredStmt.While(
          whileStmt.conditionExpr(), b != null ? b : StructuredStmt.Seq.EMPTY);
    }
    return stmt;
  }

  private static void collectMetrics(StructuredStmt stmt, int[] metrics) {
    if (stmt == null) {
      return;
    }
    if (stmt instanceof StructuredStmt.If ifStmt) {
      metrics[0]++;
      collectMetrics(ifStmt.thenBranch(), metrics);
      collectMetrics(ifStmt.elseBranch(), metrics);
    } else if (stmt instanceof StructuredStmt.Switch swStmt) {
      metrics[0]++;
      for (StructuredStmt.SwitchCaseStmt c : swStmt.cases()) {
        collectMetrics(c.body(), metrics);
      }
      collectMetrics(swStmt.defaultBranch(), metrics);
    } else if (stmt instanceof StructuredStmt.While whileStmt) {
      metrics[1]++;
      collectMetrics(whileStmt.body(), metrics);
    } else if (stmt instanceof StructuredStmt.Goto) {
      metrics[2]++;
    } else if (stmt instanceof StructuredStmt.Seq seq) {
      for (StructuredStmt child : seq.statements()) {
        collectMetrics(child, metrics);
      }
    }
  }

  private static void appendPretty(StructuredStmt stmt, int indent, StringBuilder sb) {
    if (stmt == null) {
      return;
    }
    String pad = "  ".repeat(indent);
    if (stmt instanceof StructuredStmt.Seq seq) {
      for (StructuredStmt child : seq.statements()) {
        appendPretty(child, indent, sb);
      }
    } else if (stmt instanceof StructuredStmt.LeafBlock leaf) {
      for (String line : leaf.statements()) {
        sb.append(pad).append(line).append('\n');
      }
    } else if (stmt instanceof StructuredStmt.Label l) {
      sb.append(pad).append("::").append(l.name()).append("::\n");
    } else if (stmt instanceof StructuredStmt.Goto g) {
      sb.append(pad).append("goto ").append(g.targetLabel()).append('\n');
    } else if (stmt instanceof StructuredStmt.Return r) {
      sb.append(pad).append(r.valueExpr() == null ? "return" : "return " + r.valueExpr()).append('\n');
    } else if (stmt instanceof StructuredStmt.If ifStmt) {
      sb.append(pad).append("if ").append(ifStmt.conditionExpr()).append(" then\n");
      appendPretty(ifStmt.thenBranch(), indent + 1, sb);
      if (ifStmt.elseBranch() != null
          && !(ifStmt.elseBranch() instanceof StructuredStmt.Seq s && s.statements().isEmpty())) {
        sb.append(pad).append("else\n");
        appendPretty(ifStmt.elseBranch(), indent + 1, sb);
      }
      sb.append(pad).append("end\n");
    } else if (stmt instanceof StructuredStmt.Switch swStmt) {
      boolean first = true;
      for (StructuredStmt.SwitchCaseStmt c : swStmt.cases()) {
        sb.append(pad)
            .append(first ? "if " : "elseif ")
            .append(swStmt.selectorExpr())
            .append(" == ")
            .append(c.caseLabel())
            .append(" then\n");
        appendPretty(c.body(), indent + 1, sb);
        first = false;
      }
      if (swStmt.defaultBranch() != null
          && !(swStmt.defaultBranch() instanceof StructuredStmt.Seq s && s.statements().isEmpty())) {
        sb.append(pad).append(first ? "do\n" : "else\n");
        appendPretty(swStmt.defaultBranch(), indent + 1, sb);
      }
      if (!first || swStmt.defaultBranch() != null) {
        sb.append(pad).append("end\n");
      }
    } else if (stmt instanceof StructuredStmt.While whileStmt) {
      sb.append(pad).append("while ").append(whileStmt.conditionExpr()).append(" do\n");
      appendPretty(whileStmt.body(), indent + 1, sb);
      sb.append(pad).append("end\n");
    }
  }
}
