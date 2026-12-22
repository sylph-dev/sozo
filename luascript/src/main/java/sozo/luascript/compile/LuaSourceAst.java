package sozo.luascript.compile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Immutable source-level AST parsed from Lua 5.3 actor scripts (both auto-decompiled {@code
 * READABLE} modules and hand-authored/LLM-adapted widescreen scripts).
 */
public final class LuaSourceAst {
  private LuaSourceAst() {}

  /** Top-level script block kind parsed from block header metadata comments. */
  public enum BlockKind {
    ENTITY,
    AUX,
    PROC,
    DATA,
    RAW
  }

  /** 1-based line and column source position for diagnostics. */
  public record SourcePos(int line, int column) {
    public static final SourcePos UNKNOWN = new SourcePos(0, 0);

    @Override
    public String toString() {
      return line + ":" + column;
    }
  }

  /**
   * Parsed script block header metadata extracted from comments preceding a block function
   * or data table (e.g. {@code -- entity sc.bank84.e8e84 @ $84:8E84 (anim=0x13, flags=0x1000)} or
   * {@code -- @block entity sc.bank84.e8e84 anim=0x13 flags=0x1000}).
   */
  public record BlockHeader(
      BlockKind kind,
      String symbol,
      int headerArg0,
      int headerArg1,
      SourcePos pos) {
    public BlockHeader {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(symbol, "symbol");
      Objects.requireNonNull(pos, "pos");
    }
  }

  /** Complete parsed Lua module. */
  public record ParsedModule(
      String sourceName,
      List<Stmt> statements,
      List<BlockHeader> blockHeaders) {
    public ParsedModule {
      Objects.requireNonNull(sourceName, "sourceName");
      Objects.requireNonNull(statements, "statements");
      Objects.requireNonNull(blockHeaders, "blockHeaders");
      statements = Collections.unmodifiableList(new ArrayList<>(statements));
      blockHeaders = Collections.unmodifiableList(new ArrayList<>(blockHeaders));
    }
  }

  /** Parsed Lua statement. */
  public sealed interface Stmt
      permits BlockStmt,
          IfStmt,
          WhileStmt,
          RepeatStmt,
          ForNumStmt,
          AssignStmt,
          LocalDeclStmt,
          LocalFuncStmt,
          CallStmt,
          ReturnStmt,
          BreakStmt,
          LabelStmt,
          GotoStmt,
          DirectiveStmt {
    SourcePos pos();
  }

  public record BlockStmt(List<Stmt> body, SourcePos pos) implements Stmt {
    public BlockStmt {
      Objects.requireNonNull(body, "body");
      Objects.requireNonNull(pos, "pos");
      body = Collections.unmodifiableList(new ArrayList<>(body));
    }
  }

  public record ElseIfClause(Expr condition, List<Stmt> body, SourcePos pos) {
    public ElseIfClause {
      Objects.requireNonNull(condition, "condition");
      Objects.requireNonNull(body, "body");
      Objects.requireNonNull(pos, "pos");
      body = Collections.unmodifiableList(new ArrayList<>(body));
    }
  }

  public record IfStmt(
      Expr condition,
      List<Stmt> thenBody,
      List<ElseIfClause> elseIfs,
      List<Stmt> elseBody,
      SourcePos pos)
      implements Stmt {
    public IfStmt {
      Objects.requireNonNull(condition, "condition");
      Objects.requireNonNull(thenBody, "thenBody");
      Objects.requireNonNull(elseIfs, "elseIfs");
      Objects.requireNonNull(elseBody, "elseBody");
      Objects.requireNonNull(pos, "pos");
      thenBody = Collections.unmodifiableList(new ArrayList<>(thenBody));
      elseIfs = Collections.unmodifiableList(new ArrayList<>(elseIfs));
      elseBody = Collections.unmodifiableList(new ArrayList<>(elseBody));
    }
  }

  public record WhileStmt(Expr condition, List<Stmt> body, SourcePos pos) implements Stmt {
    public WhileStmt {
      Objects.requireNonNull(condition, "condition");
      Objects.requireNonNull(body, "body");
      Objects.requireNonNull(pos, "pos");
      body = Collections.unmodifiableList(new ArrayList<>(body));
    }
  }

  public record RepeatStmt(List<Stmt> body, Expr untilCondition, SourcePos pos) implements Stmt {
    public RepeatStmt {
      Objects.requireNonNull(body, "body");
      Objects.requireNonNull(untilCondition, "untilCondition");
      Objects.requireNonNull(pos, "pos");
      body = Collections.unmodifiableList(new ArrayList<>(body));
    }
  }

  public record ForNumStmt(
      String varName, Expr start, Expr limit, Expr step, List<Stmt> body, SourcePos pos)
      implements Stmt {
    public ForNumStmt {
      Objects.requireNonNull(varName, "varName");
      Objects.requireNonNull(start, "start");
      Objects.requireNonNull(limit, "limit");
      Objects.requireNonNull(body, "body");
      Objects.requireNonNull(pos, "pos");
      body = Collections.unmodifiableList(new ArrayList<>(body));
    }
  }

  public record AssignStmt(List<Expr> targets, List<Expr> values, SourcePos pos) implements Stmt {
    public AssignStmt {
      Objects.requireNonNull(targets, "targets");
      Objects.requireNonNull(values, "values");
      Objects.requireNonNull(pos, "pos");
      targets = Collections.unmodifiableList(new ArrayList<>(targets));
      values = Collections.unmodifiableList(new ArrayList<>(values));
    }
  }

  public record LocalDeclStmt(List<String> names, List<Expr> initializers, SourcePos pos)
      implements Stmt {
    public LocalDeclStmt {
      Objects.requireNonNull(names, "names");
      Objects.requireNonNull(initializers, "initializers");
      Objects.requireNonNull(pos, "pos");
      names = Collections.unmodifiableList(new ArrayList<>(names));
      initializers = Collections.unmodifiableList(new ArrayList<>(initializers));
    }
  }

  public record LocalFuncStmt(
      String name, List<String> params, List<Stmt> body, SourcePos pos)
      implements Stmt {
    public LocalFuncStmt {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(params, "params");
      Objects.requireNonNull(body, "body");
      Objects.requireNonNull(pos, "pos");
      params = Collections.unmodifiableList(new ArrayList<>(params));
      body = Collections.unmodifiableList(new ArrayList<>(body));
    }
  }

  public record CallStmt(CallExpr call, SourcePos pos) implements Stmt {
    public CallStmt {
      Objects.requireNonNull(call, "call");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record ReturnStmt(List<Expr> values, SourcePos pos) implements Stmt {
    public ReturnStmt {
      Objects.requireNonNull(values, "values");
      Objects.requireNonNull(pos, "pos");
      values = Collections.unmodifiableList(new ArrayList<>(values));
    }
  }

  public record BreakStmt(SourcePos pos) implements Stmt {
    public BreakStmt {
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record LabelStmt(String name, SourcePos pos) implements Stmt {
    public LabelStmt {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record GotoStmt(String target, SourcePos pos) implements Stmt {
    public GotoStmt {
      Objects.requireNonNull(target, "target");
      Objects.requireNonNull(pos, "pos");
    }
  }

  /** Structured metadata comment ({@code -- @kasm ...}) preserved inline at statement boundaries. */
  public record DirectiveStmt(String directiveText, SourcePos pos) implements Stmt {
    public DirectiveStmt {
      Objects.requireNonNull(directiveText, "directiveText");
      Objects.requireNonNull(pos, "pos");
    }
  }

  /** Parsed Lua expression. */
  public sealed interface Expr
      permits IntLit,
          FloatLit,
          StrLit,
          BoolLit,
          NilLit,
          VarExpr,
          FieldExpr,
          IndexExpr,
          BinOpExpr,
          UnOpExpr,
          CallExpr,
          FuncLitExpr,
          TableLitExpr {
    SourcePos pos();
  }

  public record IntLit(long value, boolean hex, SourcePos pos) implements Expr {
    public IntLit {
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record FloatLit(double value, SourcePos pos) implements Expr {
    public FloatLit {
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record StrLit(String value, SourcePos pos) implements Expr {
    public StrLit {
      Objects.requireNonNull(value, "value");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record BoolLit(boolean value, SourcePos pos) implements Expr {
    public BoolLit {
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record NilLit(SourcePos pos) implements Expr {
    public NilLit {
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record VarExpr(String name, SourcePos pos) implements Expr {
    public VarExpr {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record FieldExpr(Expr receiver, String field, SourcePos pos) implements Expr {
    public FieldExpr {
      Objects.requireNonNull(receiver, "receiver");
      Objects.requireNonNull(field, "field");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record IndexExpr(Expr receiver, Expr index, SourcePos pos) implements Expr {
    public IndexExpr {
      Objects.requireNonNull(receiver, "receiver");
      Objects.requireNonNull(index, "index");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record BinOpExpr(String op, Expr left, Expr right, SourcePos pos) implements Expr {
    public BinOpExpr {
      Objects.requireNonNull(op, "op");
      Objects.requireNonNull(left, "left");
      Objects.requireNonNull(right, "right");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record UnOpExpr(String op, Expr operand, SourcePos pos) implements Expr {
    public UnOpExpr {
      Objects.requireNonNull(op, "op");
      Objects.requireNonNull(operand, "operand");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record CallExpr(Expr callee, List<Expr> args, SourcePos pos) implements Expr {
    public CallExpr {
      Objects.requireNonNull(callee, "callee");
      Objects.requireNonNull(args, "args");
      Objects.requireNonNull(pos, "pos");
      args = Collections.unmodifiableList(new ArrayList<>(args));
    }
  }

  public record FuncLitExpr(List<String> params, List<Stmt> body, SourcePos pos) implements Expr {
    public FuncLitExpr {
      Objects.requireNonNull(params, "params");
      Objects.requireNonNull(body, "body");
      Objects.requireNonNull(pos, "pos");
      params = Collections.unmodifiableList(new ArrayList<>(params));
      body = Collections.unmodifiableList(new ArrayList<>(body));
    }
  }

  /** Table entry: {@code key} is {@code null} for positional list elements. */
  public record TableEntry(Expr key, Expr value, SourcePos pos) {
    public TableEntry {
      Objects.requireNonNull(value, "value");
      Objects.requireNonNull(pos, "pos");
    }
  }

  public record TableLitExpr(List<TableEntry> entries, SourcePos pos) implements Expr {
    public TableLitExpr {
      Objects.requireNonNull(entries, "entries");
      Objects.requireNonNull(pos, "pos");
      entries = Collections.unmodifiableList(new ArrayList<>(entries));
    }
  }
}
