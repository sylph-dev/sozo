package sozo.plugin.compiler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Game-agnostic structured control-flow IR emitted by {@link GenericCfgStructurer}.
 *
 * <p>Backends (such as Lua 5.3 DSL emitters or high-level script pretty-printers) can traverse
 * this sealed hierarchy without re-implementing dominator trees or loop structuring.
 */
public sealed interface StructuredStmt
    permits StructuredStmt.Seq,
        StructuredStmt.If,
        StructuredStmt.Switch,
        StructuredStmt.While,
        StructuredStmt.Goto,
        StructuredStmt.Label,
        StructuredStmt.Return,
        StructuredStmt.LeafBlock {

  /** Ordered sequence of structured statements. */
  record Seq(List<StructuredStmt> statements) implements StructuredStmt {
    public static final Seq EMPTY = new Seq(Collections.emptyList());

    public Seq {
      statements =
          statements == null || statements.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(statements));
    }
  }

  /** Structured conditional branch ({@code elseBranch} may be {@code null} or empty {@link Seq}). */
  record If(String conditionExpr, StructuredStmt thenBranch, StructuredStmt elseBranch)
      implements StructuredStmt {
    public If {
      Objects.requireNonNull(conditionExpr, "conditionExpr");
      Objects.requireNonNull(thenBranch, "thenBranch");
    }
  }

  /** One structured case arm inside a {@link Switch} statement. */
  record SwitchCaseStmt(String caseLabel, StructuredStmt body) {
    public SwitchCaseStmt {
      Objects.requireNonNull(caseLabel, "caseLabel");
      Objects.requireNonNull(body, "body");
    }
  }

  /** Structured multi-way dispatch ({@code defaultBranch} may be {@code null}). */
  record Switch(
      String selectorExpr, List<SwitchCaseStmt> cases, StructuredStmt defaultBranch)
      implements StructuredStmt {
    public Switch {
      Objects.requireNonNull(selectorExpr, "selectorExpr");
      cases =
          cases == null || cases.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(cases));
    }
  }

  /** Structured pre-tested loop ({@code while conditionExpr do body end}). */
  record While(String conditionExpr, StructuredStmt body) implements StructuredStmt {
    public While {
      Objects.requireNonNull(conditionExpr, "conditionExpr");
      Objects.requireNonNull(body, "body");
    }
  }

  /** Unconditional transfer fallback (used only for irreducible multi-entry regions or loop breaks). */
  record Goto(String targetLabel) implements StructuredStmt {
    public Goto {
      Objects.requireNonNull(targetLabel, "targetLabel");
    }
  }

  /** Label anchor targeted by one or more {@link Goto} statements. */
  record Label(String name) implements StructuredStmt {
    public Label {
      Objects.requireNonNull(name, "name");
    }
  }

  /** Structured return statement ({@code valueExpr} may be {@code null} for void return). */
  record Return(String valueExpr) implements StructuredStmt {
    public static final Return VOID = new Return(null);
  }

  /** Straight-line statements from a single CFG basic block. */
  record LeafBlock(int blockId, String label, List<String> statements) implements StructuredStmt {
    public LeafBlock {
      Objects.requireNonNull(label, "label");
      statements =
          statements == null || statements.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(statements));
    }
  }
}
