package sozo.luascript.emit;

import java.util.List;
import java.util.Objects;
import sozo.plugin.compiler.GenericCfg;
import sozo.plugin.compiler.GenericCfgStructurer;
import sozo.plugin.compiler.StructuredStmt;

/**
 * Game-agnostic Lua 5.3 emitter that renders {@link GenericCfgStructurer} {@link StructuredStmt}
 * trees into clean, indented, syntactically valid Lua 5.3 functions.
 */
public final class StructuredLuaEmitter {

  @FunctionalInterface
  public interface LeafRenderer {
    /** Formats the statements of a leaf basic block into zero or more Lua lines (unindented). */
    List<String> renderLeaf(StructuredStmt.LeafBlock leaf);

    static LeafRenderer passthrough() {
      return StructuredStmt.LeafBlock::statements;
    }
  }

  private StructuredLuaEmitter() {}

  /** Structures {@code cfg} via {@link GenericCfgStructurer} and emits a Lua 5.3 function. */
  public static String emitFunction(String functionName, List<String> params, GenericCfg cfg) {
    return emitFunction(functionName, params, cfg, LeafRenderer.passthrough());
  }

  /** Structures {@code cfg} via {@link GenericCfgStructurer} and emits a Lua 5.3 function. */
  public static String emitFunction(
      String functionName, List<String> params, GenericCfg cfg, LeafRenderer leafRenderer) {
    Objects.requireNonNull(functionName, "functionName");
    Objects.requireNonNull(cfg, "cfg");
    Objects.requireNonNull(leafRenderer, "leafRenderer");

    GenericCfgStructurer.StructuredCfgResult structured = GenericCfgStructurer.structure(cfg);
    StringBuilder sb = new StringBuilder();
    sb.append("function ").append(functionName).append("(");
    if (params != null && !params.isEmpty()) {
      sb.append(String.join(", ", params));
    }
    sb.append(")\n");
    emitStmt(structured.body(), leafRenderer, 1, sb);
    sb.append("end\n");
    return sb.toString();
  }

  private static void emitStmt(
      StructuredStmt stmt, LeafRenderer renderer, int indent, StringBuilder sb) {
    if (stmt instanceof StructuredStmt.Seq seq) {
      for (StructuredStmt child : seq.statements()) {
        emitStmt(child, renderer, indent, sb);
      }
    } else if (stmt instanceof StructuredStmt.LeafBlock leaf) {
      for (String line : renderer.renderLeaf(leaf)) {
        appendIndent(sb, indent);
        sb.append(line).append('\n');
      }
    } else if (stmt instanceof StructuredStmt.If ifStmt) {
      appendIndent(sb, indent);
      sb.append("if ").append(ifStmt.conditionExpr()).append(" then\n");
      emitStmt(ifStmt.thenBranch(), renderer, indent + 1, sb);
      if (ifStmt.elseBranch() != null && !isEmptySeq(ifStmt.elseBranch())) {
        appendIndent(sb, indent);
        sb.append("else\n");
        emitStmt(ifStmt.elseBranch(), renderer, indent + 1, sb);
      }
      appendIndent(sb, indent);
      sb.append("end\n");
    } else if (stmt instanceof StructuredStmt.While whileStmt) {
      appendIndent(sb, indent);
      sb.append("while ").append(whileStmt.conditionExpr()).append(" do\n");
      emitStmt(whileStmt.body(), renderer, indent + 1, sb);
      appendIndent(sb, indent);
      sb.append("end\n");
    } else if (stmt instanceof StructuredStmt.Switch sw) {
      boolean first = true;
      for (StructuredStmt.SwitchCaseStmt arm : sw.cases()) {
        appendIndent(sb, indent);
        sb.append(first ? "if " : "elseif ")
            .append(sw.selectorExpr())
            .append(" == ")
            .append(arm.caseLabel())
            .append(" then\n");
        first = false;
        emitStmt(arm.body(), renderer, indent + 1, sb);
      }
      if (sw.defaultBranch() != null && !isEmptySeq(sw.defaultBranch())) {
        if (first) {
          emitStmt(sw.defaultBranch(), renderer, indent, sb);
        } else {
          appendIndent(sb, indent);
          sb.append("else\n");
          emitStmt(sw.defaultBranch(), renderer, indent + 1, sb);
          appendIndent(sb, indent);
          sb.append("end\n");
        }
      } else if (!first) {
        appendIndent(sb, indent);
        sb.append("end\n");
      }
    } else if (stmt instanceof StructuredStmt.Return ret) {
      appendIndent(sb, indent);
      if (ret.valueExpr() == null || ret.valueExpr().isEmpty()) {
        sb.append("return\n");
      } else {
        sb.append("return ").append(ret.valueExpr()).append('\n');
      }
    } else if (stmt instanceof StructuredStmt.Label lbl) {
      appendIndent(sb, indent);
      sb.append("::").append(lbl.name()).append("::\n");
    } else if (stmt instanceof StructuredStmt.Goto gt) {
      appendIndent(sb, indent);
      sb.append("goto ").append(gt.targetLabel()).append('\n');
    }
  }

  private static boolean isEmptySeq(StructuredStmt stmt) {
    return stmt instanceof StructuredStmt.Seq seq && seq.statements().isEmpty();
  }

  private static void appendIndent(StringBuilder sb, int level) {
    for (int i = 0; i < level; i++) {
      sb.append("  ");
    }
  }
}
