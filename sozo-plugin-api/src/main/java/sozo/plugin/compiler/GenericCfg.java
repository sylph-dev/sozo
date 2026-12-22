package sozo.plugin.compiler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Game-agnostic Control Flow Graph (CFG) representation for bytecode/ASM script lifters.
 *
 * <p>Any {@code ScriptLiftAdapter} (e.g. bytecode VMs, 65C816 event scripts, etc.) can lift
 * game-specific instructions into a {@link GenericCfg} and pass it directly to {@link
 * GenericCfgStructurer} to obtain structured control flow ({@code if/else}, {@code while}, and
 * minimal {@code goto} fallback only for irreducible multi-entry regions).
 */
public final class GenericCfg {

  /** Sealed terminator at the end of a {@link BasicBlock}. */
  public sealed interface Terminator
      permits Terminator.Return, Terminator.Jump, Terminator.Branch, Terminator.Switch {

    /** Returns successor block IDs in deterministic order. */
    List<Integer> successorIds();

    /** Function return / halt terminator. */
    record Return(String valueExpr) implements Terminator {
      public static final Return VOID = new Return(null);

      @Override
      public List<Integer> successorIds() {
        return Collections.emptyList();
      }
    }

    /** Unconditional transfer to {@code targetBlockId}. */
    record Jump(int targetBlockId) implements Terminator {
      @Override
      public List<Integer> successorIds() {
        return Collections.singletonList(targetBlockId);
      }
    }

    /** Conditional branch: when {@code conditionExpr} is true jump to {@code trueTargetId}, else {@code falseTargetId}. */
    record Branch(String conditionExpr, int trueTargetId, int falseTargetId) implements Terminator {
      public Branch {
        Objects.requireNonNull(conditionExpr, "conditionExpr");
      }

      @Override
      public List<Integer> successorIds() {
        if (trueTargetId == falseTargetId) {
          return Collections.singletonList(trueTargetId);
        }
        return List.of(trueTargetId, falseTargetId);
      }
    }

    /** One labeled branch target inside a {@link Switch} terminator. */
    record SwitchCase(String caseLabel, int targetBlockId) {
      public SwitchCase {
        Objects.requireNonNull(caseLabel, "caseLabel");
      }
    }

    /**
     * Multi-way indexed or value-keyed dispatch (e.g. jump tables, dialogue choice menus, or
     * party-member dispatchers). {@code defaultTargetId} may be {@code -1} when the switch is
     * exhaustive and has no fallthrough/default edge.
     */
    record Switch(String selectorExpr, List<SwitchCase> cases, int defaultTargetId)
        implements Terminator {
      public Switch {
        Objects.requireNonNull(selectorExpr, "selectorExpr");
        cases =
            cases == null || cases.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(cases));
      }

      @Override
      public List<Integer> successorIds() {
        List<Integer> out = new ArrayList<>(cases.size() + 1);
        for (SwitchCase c : cases) {
          if (!out.contains(c.targetBlockId())) {
            out.add(c.targetBlockId());
          }
        }
        if (defaultTargetId >= 0 && !out.contains(defaultTargetId)) {
          out.add(defaultTargetId);
        }
        return Collections.unmodifiableList(out);
      }
    }
  }

  /** One basic block containing straight-line lifted statements and a single {@link Terminator}. */
  public record BasicBlock(
      int id, String label, List<String> statements, Terminator terminator) {
    public BasicBlock {
      Objects.requireNonNull(label, "label");
      Objects.requireNonNull(terminator, "terminator");
      statements =
          statements == null || statements.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(statements));
    }
  }

  private final String functionName;
  private final int entryBlockId;
  private final Map<Integer, BasicBlock> blocks;

  public GenericCfg(String functionName, int entryBlockId, List<BasicBlock> blockList) {
    this.functionName = Objects.requireNonNull(functionName, "functionName");
    Objects.requireNonNull(blockList, "blockList");
    Map<Integer, BasicBlock> map = new LinkedHashMap<>(blockList.size() * 2 + 1);
    for (BasicBlock bb : blockList) {
      Objects.requireNonNull(bb, "block");
      if (map.put(bb.id(), bb) != null) {
        throw new IllegalArgumentException("Duplicate basic block id: " + bb.id());
      }
    }
    if (!map.containsKey(entryBlockId)) {
      throw new IllegalArgumentException("Entry block id not found in CFG: " + entryBlockId);
    }
    this.entryBlockId = entryBlockId;
    this.blocks = Collections.unmodifiableMap(map);
  }

  public String functionName() {
    return functionName;
  }

  public int entryBlockId() {
    return entryBlockId;
  }

  public Map<Integer, BasicBlock> blocks() {
    return blocks;
  }

  public BasicBlock block(int id) {
    BasicBlock bb = blocks.get(id);
    if (bb == null) {
      throw new IllegalArgumentException("Unknown basic block id: " + id);
    }
    return bb;
  }
}
