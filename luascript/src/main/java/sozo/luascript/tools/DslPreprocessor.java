package sozo.luascript.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import sozo.luascript.compile.LuaLexer;
import sozo.luascript.compile.LuaLexer.Token;
import sozo.luascript.compile.LuaLexer.TokenKind;
import sozo.luascript.compile.LuaParser;
import sozo.luascript.compile.LuaSourceAst.BlockStmt;
import sozo.luascript.compile.LuaSourceAst.BreakStmt;
import sozo.luascript.compile.LuaSourceAst.CallExpr;
import sozo.luascript.compile.LuaSourceAst.CallStmt;
import sozo.luascript.compile.LuaSourceAst.DirectiveStmt;
import sozo.luascript.compile.LuaSourceAst.ElseIfClause;
import sozo.luascript.compile.LuaSourceAst.Expr;
import sozo.luascript.compile.LuaSourceAst.FieldExpr;
import sozo.luascript.compile.LuaSourceAst.ForNumStmt;
import sozo.luascript.compile.LuaSourceAst.FuncLitExpr;
import sozo.luascript.compile.LuaSourceAst.IfStmt;
import sozo.luascript.compile.LuaSourceAst.IndexExpr;
import sozo.luascript.compile.LuaSourceAst.IntLit;
import sozo.luascript.compile.LuaSourceAst.LocalDeclStmt;
import sozo.luascript.compile.LuaSourceAst.LocalFuncStmt;
import sozo.luascript.compile.LuaSourceAst.ParsedModule;
import sozo.luascript.compile.LuaSourceAst.RepeatStmt;
import sozo.luascript.compile.LuaSourceAst.ReturnStmt;
import sozo.luascript.compile.LuaSourceAst.SourcePos;
import sozo.luascript.compile.LuaSourceAst.Stmt;
import sozo.luascript.compile.LuaSourceAst.TableEntry;
import sozo.luascript.compile.LuaSourceAst.TableLitExpr;
import sozo.luascript.compile.LuaSourceAst.UnOpExpr;
import sozo.luascript.compile.LuaSourceAst.VarExpr;
import sozo.luascript.compile.LuaSourceAst.WhileStmt;
import sozo.luascript.compile.LuaSourceAst.BinOpExpr;

/**
 * Source-level macro desugarer for DSL v2 scripts executed via {@code LuaIrBridge} or {@code
 * DslWramRuntime}.
 *
 * <p>Rewrites {@code wait_until(<cond>)} calls to {@code wait_until(function() return (<cond>)
 * end)} and, for {@code DslWramRuntime}, rewrites top-level {@code resume_here(); <tail>} block
 * bodies so returning from {@code <tail>} re-enters right after {@code resume_here()} just like
 * a subroutine invocation and return.
 */
public final class DslPreprocessor {

  private DslPreprocessor() {}

  private record Insertion(int offset, String text) {}

  /**
   * Rewrites top-level {@code resume_here(); <tail>} inside DSL block bodies so returning from
   * {@code <tail>} yields and re-enters right after {@code resume_here()} without re-executing
   * {@code resume_here()}.
   */
  public static String desugarResumeHere(String sourceName, String dslSource) {
    Objects.requireNonNull(sourceName, "sourceName");
    Objects.requireNonNull(dslSource, "dslSource");

    ParsedModule mod = LuaParser.parse(sourceName, dslSource);
    List<Token> tokens = LuaLexer.tokenize(sourceName, dslSource);
    int[] lineStarts = computeLineStarts(dslSource);
    List<Insertion> insertions = new ArrayList<Insertion>();

    for (Stmt stmt : mod.statements()) {
      if (!(stmt instanceof CallStmt cs)) {
        continue;
      }
      CallExpr call = cs.call();
      if (!(call.callee() instanceof VarExpr ve) || !isBlockConstructor(ve.name())) {
        continue;
      }
      List<Expr> args = call.args();
      if (args.isEmpty()) {
        continue;
      }
      Expr last = args.get(args.size() - 1);
      if (!(last instanceof FuncLitExpr bodyFn)) {
        continue;
      }
      List<Stmt> body = bodyFn.body();
      int resumeIdx = -1;
      CallExpr resumeCall = null;
      for (int i = 0; i < body.size(); i++) {
        if (body.get(i) instanceof CallStmt inner
            && inner.call().callee() instanceof VarExpr ive
            && "resume_here".equals(ive.name())
            && inner.call().args().isEmpty()) {
          resumeIdx = i;
          resumeCall = inner.call();
        }
      }
      if (resumeIdx < 0 || resumeIdx >= body.size() - 1) {
        continue;
      }
      if (resumeIdx == body.size() - 2
          && body.get(resumeIdx + 1) instanceof CallStmt nextCs
          && nextCs.call().callee() instanceof VarExpr nve
          && "idle".equals(nve.name())) {
        continue;
      }

      int resumeOpenIdx = findTokenAtPos(tokens, resumeCall.callee().pos());
      if (resumeOpenIdx < 0) {
        continue;
      }
      int lParenIdx =
          tokens.get(resumeOpenIdx).kind() == TokenKind.LPAREN
              ? resumeOpenIdx
              : nextCodeTokenIndex(tokens, resumeOpenIdx + 1);
      if (lParenIdx < 0 || tokens.get(lParenIdx).kind() != TokenKind.LPAREN) {
        continue;
      }
      int rParenIdx = findMatchingCloseParen(tokens, lParenIdx);
      if (rParenIdx < 0) {
        continue;
      }
      int fnTokIdx = findTokenAtPos(tokens, bodyFn.pos());
      if (fnTokIdx < 0) {
        continue;
      }
      int fnEndIdx = findMatchingBlockEnd(tokens, fnTokIdx);
      if (fnEndIdx < 0) {
        continue;
      }
      if (containsGotoToken(tokens, fnTokIdx, fnEndIdx)) {
        continue;
      }

      int afterResume = offsetOf(lineStarts, tokens.get(rParenIdx).pos()) + 1;
      int beforeEnd = offsetOf(lineStarts, tokens.get(fnEndIdx).pos());
      if (afterResume >= beforeEnd) {
        continue;
      }
      insertions.add(new Insertion(afterResume, "; while true do local function __sozo_resume_tail() "));
      insertions.add(
          new Insertion(
              beforeEnd,
              " end; local __rj1, __rj2 = __sozo_resume_tail(); "
                  + "if __rj1 == \"JUMP\" and __rj2 ~= nil then return __rj1, __rj2 end; "
                  + "__sozo_return_resume(); end "));
    }

    if (insertions.isEmpty()) {
      return dslSource;
    }
    Collections.sort(insertions, Comparator.comparingInt(Insertion::offset).reversed());
    StringBuilder out = new StringBuilder(dslSource);
    for (Insertion ins : insertions) {
      out.insert(ins.offset(), ins.text());
    }
    String rewritten = out.toString();
    LuaParser.parse(sourceName, rewritten);
    return rewritten;
  }

  /**
   * Rewrites numeric {@code for v = 1, N do ... end} loops matching {@code LuaToKasmCompiler}'s
   * {@code cop.loop_begin N .. cop.loop_end} lowering so {@code DslWramRuntime} executes the exact
   * COP loop counter and per-iteration yields.
   */
  public static String desugarCopForLoops(String sourceName, String dslSource) {
    Objects.requireNonNull(sourceName, "sourceName");
    Objects.requireNonNull(dslSource, "dslSource");

    ParsedModule mod = LuaParser.parse(sourceName, dslSource);
    List<Token> tokens = LuaLexer.tokenize(sourceName, dslSource);
    int[] lineStarts = computeLineStarts(dslSource);
    List<Insertion> insertions = new ArrayList<Insertion>();

    for (Stmt stmt : mod.statements()) {
      if (!(stmt instanceof CallStmt cs)) {
        continue;
      }
      CallExpr call = cs.call();
      if (!(call.callee() instanceof VarExpr ve) || !isBlockConstructor(ve.name())) {
        continue;
      }
      List<Expr> args = call.args();
      if (args.isEmpty() || !(args.get(args.size() - 1) instanceof FuncLitExpr bodyFn)) {
        continue;
      }
      int fnTokIdx = findTokenAtPos(tokens, bodyFn.pos());
      int fnEndIdx = fnTokIdx >= 0 ? findMatchingBlockEnd(tokens, fnTokIdx) : -1;
      if (fnTokIdx < 0 || fnEndIdx < 0 || containsGotoToken(tokens, fnTokIdx, fnEndIdx)) {
        continue;
      }
      collectCopForLoopInsertions(bodyFn.body(), tokens, lineStarts, insertions);
    }

    if (insertions.isEmpty()) {
      return dslSource;
    }
    Collections.sort(insertions, Comparator.comparingInt(Insertion::offset).reversed());
    StringBuilder out = new StringBuilder(dslSource);
    for (Insertion ins : insertions) {
      out.insert(ins.offset(), ins.text());
    }
    String rewritten = out.toString();
    LuaParser.parse(sourceName, rewritten);
    return rewritten;
  }

  private static void collectCopForLoopInsertions(
      List<Stmt> stmts, List<Token> tokens, int[] lineStarts, List<Insertion> out) {
    boolean prevStackLoop = false;
    for (Stmt s : stmts) {
      if (s instanceof DirectiveStmt ds) {
        String txt = ds.directiveText().trim();
        prevStackLoop = "stack_loop".equals(txt) || txt.startsWith("stack_loop ");
        continue;
      }
      boolean isStackLoop = prevStackLoop;
      prevStackLoop = false;
      if (s instanceof ForNumStmt fs) {
        if (!isStackLoop && isCopLoopBeginCandidate(fs)) {
          int forIdx = findTokenAtPos(tokens, fs.pos());
          int endIdx = forIdx >= 0 ? findForEndToken(tokens, forIdx) : -1;
          if (forIdx >= 0 && endIdx >= 0) {
            int limit = (int) ((IntLit) fs.limit()).value();
            int beforeFor = offsetOf(lineStarts, tokens.get(forIdx).pos());
            int beforeEnd = offsetOf(lineStarts, tokens.get(endIdx).pos());
            out.add(new Insertion(beforeFor, "cop.loop_begin(" + limit + "); "));
            out.add(new Insertion(beforeEnd, " cop.loop_end(); "));
            continue;
          }
        }
        collectCopForLoopInsertions(fs.body(), tokens, lineStarts, out);
      } else if (s instanceof BlockStmt bs) {
        collectCopForLoopInsertions(bs.body(), tokens, lineStarts, out);
      } else if (s instanceof IfStmt ifs) {
        collectCopForLoopInsertions(ifs.thenBody(), tokens, lineStarts, out);
        for (ElseIfClause ei : ifs.elseIfs()) {
          collectCopForLoopInsertions(ei.body(), tokens, lineStarts, out);
        }
        collectCopForLoopInsertions(ifs.elseBody(), tokens, lineStarts, out);
      } else if (s instanceof WhileStmt ws) {
        collectCopForLoopInsertions(ws.body(), tokens, lineStarts, out);
      } else if (s instanceof RepeatStmt rs) {
        collectCopForLoopInsertions(rs.body(), tokens, lineStarts, out);
      } else if (s instanceof LocalFuncStmt lfs) {
        collectCopForLoopInsertions(lfs.body(), tokens, lineStarts, out);
      }
    }
  }

  private static boolean isCopLoopBeginCandidate(ForNumStmt fs) {
    if (!(fs.start() instanceof IntLit sLit) || sLit.value() != 1L) {
      return false;
    }
    if (!(fs.limit() instanceof IntLit lLit) || lLit.value() < 1L || lLit.value() > 255L) {
      return false;
    }
    if (fs.step() != null && (!(fs.step() instanceof IntLit stLit) || stLit.value() != 1L)) {
      return false;
    }
    if (!"_".equals(fs.varName()) && readsVarInStmts(fs.body(), fs.varName())) {
      return false;
    }
    return !containsBreakStmt(fs.body()) && !containsNestedCopLoopOrFor(fs.body());
  }

  private static int findForEndToken(List<Token> tokens, int forIdx) {
    int depth = 0;
    for (int i = forIdx + 1; i < tokens.size(); i++) {
      TokenKind k = tokens.get(i).kind();
      if (k == TokenKind.FUNCTION || k == TokenKind.IF || k == TokenKind.DO || k == TokenKind.REPEAT) {
        depth++;
      } else if (k == TokenKind.UNTIL) {
        depth--;
      } else if (k == TokenKind.END) {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  private static boolean containsBreakStmt(List<Stmt> stmts) {
    for (Stmt s : stmts) {
      if (s instanceof BreakStmt) {
        return true;
      }
      if (s instanceof BlockStmt bs && containsBreakStmt(bs.body())) {
        return true;
      }
      if (s instanceof IfStmt ifs) {
        if (containsBreakStmt(ifs.thenBody()) || containsBreakStmt(ifs.elseBody())) {
          return true;
        }
        for (ElseIfClause ei : ifs.elseIfs()) {
          if (containsBreakStmt(ei.body())) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean containsNestedCopLoopOrFor(List<Stmt> stmts) {
    for (Stmt s : stmts) {
      if (s instanceof ForNumStmt) {
        return true;
      }
      if (s instanceof CallStmt cs) {
        CallExpr ce = cs.call();
        if (ce.callee() instanceof VarExpr ve && "loop_begin".equals(ve.name())) {
          return true;
        }
        if (ce.callee() instanceof FieldExpr fe
            && fe.receiver() instanceof VarExpr ve
            && "cop".equals(ve.name())
            && "loop_begin".equals(fe.field())) {
          return true;
        }
      }
      if (s instanceof BlockStmt bs && containsNestedCopLoopOrFor(bs.body())) {
        return true;
      }
      if (s instanceof IfStmt ifs) {
        if (containsNestedCopLoopOrFor(ifs.thenBody())
            || containsNestedCopLoopOrFor(ifs.elseBody())) {
          return true;
        }
        for (ElseIfClause ei : ifs.elseIfs()) {
          if (containsNestedCopLoopOrFor(ei.body())) {
            return true;
          }
        }
      }
      if (s instanceof WhileStmt ws && containsNestedCopLoopOrFor(ws.body())) {
        return true;
      }
      if (s instanceof RepeatStmt rs && containsNestedCopLoopOrFor(rs.body())) {
        return true;
      }
    }
    return false;
  }

  private static boolean readsVarInStmts(List<Stmt> stmts, String varName) {
    for (Stmt s : stmts) {
      if (s instanceof BlockStmt bs && readsVarInStmts(bs.body(), varName)) {
        return true;
      }
      if (s instanceof IfStmt ifs) {
        if (readsVarInExpr(ifs.condition(), varName)
            || readsVarInStmts(ifs.thenBody(), varName)
            || readsVarInStmts(ifs.elseBody(), varName)) {
          return true;
        }
        for (ElseIfClause ei : ifs.elseIfs()) {
          if (readsVarInExpr(ei.condition(), varName) || readsVarInStmts(ei.body(), varName)) {
            return true;
          }
        }
      }
      if (s instanceof WhileStmt ws
          && (readsVarInExpr(ws.condition(), varName) || readsVarInStmts(ws.body(), varName))) {
        return true;
      }
      if (s instanceof RepeatStmt rs
          && (readsVarInStmts(rs.body(), varName)
              || readsVarInExpr(rs.untilCondition(), varName))) {
        return true;
      }
      if (s instanceof ForNumStmt fs
          && (readsVarInExpr(fs.start(), varName)
              || readsVarInExpr(fs.limit(), varName)
              || (fs.step() != null && readsVarInExpr(fs.step(), varName))
              || (!varName.equals(fs.varName()) && readsVarInStmts(fs.body(), varName)))) {
        return true;
      }
      if (s instanceof sozo.luascript.compile.LuaSourceAst.AssignStmt as) {
        for (Expr t : as.targets()) {
          if (!(t instanceof VarExpr) && readsVarInExpr(t, varName)) {
            return true;
          }
        }
        for (Expr v : as.values()) {
          if (readsVarInExpr(v, varName)) {
            return true;
          }
        }
      }
      if (s instanceof LocalDeclStmt lds) {
        for (Expr v : lds.initializers()) {
          if (readsVarInExpr(v, varName)) {
            return true;
          }
        }
      }
      if (s instanceof CallStmt cs && readsVarInExpr(cs.call(), varName)) {
        return true;
      }
      if (s instanceof ReturnStmt rs) {
        for (Expr v : rs.values()) {
          if (readsVarInExpr(v, varName)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean readsVarInExpr(Expr e, String varName) {
    if (e instanceof VarExpr ve) {
      return varName.equals(ve.name());
    }
    if (e instanceof FieldExpr fe) {
      return readsVarInExpr(fe.receiver(), varName);
    }
    if (e instanceof IndexExpr ie) {
      return readsVarInExpr(ie.receiver(), varName) || readsVarInExpr(ie.index(), varName);
    }
    if (e instanceof BinOpExpr be) {
      return readsVarInExpr(be.left(), varName) || readsVarInExpr(be.right(), varName);
    }
    if (e instanceof UnOpExpr ue) {
      return readsVarInExpr(ue.operand(), varName);
    }
    if (e instanceof CallExpr ce) {
      if (readsVarInExpr(ce.callee(), varName)) {
        return true;
      }
      for (Expr a : ce.args()) {
        if (readsVarInExpr(a, varName)) {
          return true;
        }
      }
    }
    if (e instanceof TableLitExpr te) {
      for (TableEntry ent : te.entries()) {
        if ((ent.key() != null && readsVarInExpr(ent.key(), varName))
            || readsVarInExpr(ent.value(), varName)) {
          return true;
        }
      }
    }
    if (e instanceof FuncLitExpr fl) {
      return !fl.params().contains(varName) && readsVarInStmts(fl.body(), varName);
    }
    return false;
  }

  private static boolean containsGotoToken(List<Token> tokens, int startIdx, int endIdx) {
    for (int i = startIdx; i <= endIdx && i < tokens.size(); i++) {
      if (tokens.get(i).kind() == TokenKind.GOTO) {
        return true;
      }
    }
    return false;
  }

  private static boolean isBlockConstructor(String name) {
    return "npc".equals(name)
        || "controller".equals(name)
        || "enemy".equals(name)
        || "entity".equals(name)
        || "proc".equals(name)
        || "aux".equals(name);
  }

  private static int findTokenAtPos(List<Token> tokens, SourcePos target) {
    for (int i = 0; i < tokens.size(); i++) {
      SourcePos p = tokens.get(i).pos();
      if (p.line() == target.line() && p.column() == target.column()) {
        return i;
      }
    }
    return -1;
  }

  private static int findMatchingBlockEnd(List<Token> tokens, int openIdx) {
    int depth = 0;
    for (int i = openIdx; i < tokens.size(); i++) {
      TokenKind k = tokens.get(i).kind();
      if (k == TokenKind.FUNCTION || k == TokenKind.IF || k == TokenKind.DO) {
        depth++;
      } else if (k == TokenKind.WHILE || k == TokenKind.FOR) {
        // Their header uses DO; count on DO (already counted above), not on WHILE/FOR.
      } else if (k == TokenKind.REPEAT) {
        depth++;
      } else if (k == TokenKind.UNTIL) {
        depth--;
      } else if (k == TokenKind.END) {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  /**
   * Validates syntax with {@link LuaParser} and rewrites every bare {@code wait_until(<expr>)} call
   * into {@code wait_until(function() return (<expr>) end)}.
   */
  public static String desugarWaitUntil(String sourceName, String dslSource) {
    Objects.requireNonNull(sourceName, "sourceName");
    Objects.requireNonNull(dslSource, "dslSource");

    // Validate input syntax with LuaParser first.
    LuaParser.parse(sourceName, dslSource);

    List<Token> tokens = LuaLexer.tokenize(sourceName, dslSource);
    int[] lineStarts = computeLineStarts(dslSource);
    List<Insertion> insertions = new ArrayList<Insertion>();

    for (int i = 0; i < tokens.size(); i++) {
      Token tok = tokens.get(i);
      if (tok.kind() != TokenKind.IDENT || !"wait_until".equals(tok.text())) {
        continue;
      }
      Token prev = prevCodeToken(tokens, i);
      if (prev != null
          && (prev.kind() == TokenKind.DOT
              || prev.kind() == TokenKind.COLON
              || prev.kind() == TokenKind.FUNCTION)) {
        continue;
      }
      int openIdx = nextCodeTokenIndex(tokens, i + 1);
      if (openIdx < 0 || tokens.get(openIdx).kind() != TokenKind.LPAREN) {
        continue;
      }
      int closeIdx = findMatchingCloseParen(tokens, openIdx);
      if (closeIdx < 0) {
        continue;
      }
      int firstArgIdx = nextCodeTokenIndex(tokens, openIdx + 1);
      if (firstArgIdx < 0 || firstArgIdx >= closeIdx) {
        continue;
      }
      // Do not double-wrap an already-desugared function() closure.
      if (tokens.get(firstArgIdx).kind() == TokenKind.FUNCTION) {
        continue;
      }
      int openOffset = offsetOf(lineStarts, tokens.get(openIdx).pos()) + 1;
      int closeOffset = offsetOf(lineStarts, tokens.get(closeIdx).pos());
      insertions.add(new Insertion(openOffset, "function() return ("));
      insertions.add(new Insertion(closeOffset, ") end"));
    }

    if (insertions.isEmpty()) {
      return dslSource;
    }

    // Apply from highest offset to lowest so earlier offsets stay valid (also handles nested calls).
    Collections.sort(insertions, Comparator.comparingInt(Insertion::offset).reversed());
    StringBuilder out = new StringBuilder(dslSource);
    for (Insertion ins : insertions) {
      out.insert(ins.offset(), ins.text());
    }
    String rewritten = out.toString();
    LuaParser.parse(sourceName, rewritten);
    return rewritten;
  }

  private static boolean isCodeToken(TokenKind kind) {
    return kind != TokenKind.DIRECTIVE
        && kind != TokenKind.BLOCK_HEADER_COMMENT
        && kind != TokenKind.EOF;
  }

  private static Token prevCodeToken(List<Token> tokens, int idx) {
    for (int p = idx - 1; p >= 0; p--) {
      Token t = tokens.get(p);
      if (isCodeToken(t.kind())) {
        return t;
      }
    }
    return null;
  }

  private static int nextCodeTokenIndex(List<Token> tokens, int start) {
    for (int p = start; p < tokens.size(); p++) {
      if (isCodeToken(tokens.get(p).kind())) {
        return p;
      }
    }
    return -1;
  }

  private static int findMatchingCloseParen(List<Token> tokens, int openIdx) {
    int parenDepth = 0;
    int braceDepth = 0;
    int bracketDepth = 0;
    for (int p = openIdx; p < tokens.size(); p++) {
      TokenKind k = tokens.get(p).kind();
      if (k == TokenKind.LPAREN) {
        parenDepth++;
      } else if (k == TokenKind.RPAREN) {
        parenDepth--;
        if (parenDepth == 0 && braceDepth == 0 && bracketDepth == 0) {
          return p;
        }
      } else if (k == TokenKind.LBRACE) {
        braceDepth++;
      } else if (k == TokenKind.RBRACE) {
        braceDepth--;
      } else if (k == TokenKind.LBRACKET) {
        bracketDepth++;
      } else if (k == TokenKind.RBRACKET) {
        bracketDepth--;
      } else if (k == TokenKind.EOF) {
        return -1;
      }
    }
    return -1;
  }

  private static int[] computeLineStarts(String source) {
    List<Integer> starts = new ArrayList<Integer>();
    int n = source.length();
    int i = 0;
    if (n > 0 && source.charAt(0) == '\uFEFF') {
      i = 1;
    }
    starts.add(Integer.valueOf(i));
    while (i < n) {
      char c = source.charAt(i);
      if (c == '\r') {
        i++;
        if (i < n && source.charAt(i) == '\n') {
          i++;
        }
        starts.add(Integer.valueOf(i));
      } else if (c == '\n') {
        i++;
        starts.add(Integer.valueOf(i));
      } else {
        i++;
      }
    }
    int[] arr = new int[starts.size()];
    for (int j = 0; j < starts.size(); j++) {
      arr[j] = starts.get(j).intValue();
    }
    return arr;
  }

  private static int offsetOf(int[] lineStarts, SourcePos pos) {
    int lineIdx = Math.max(0, Math.min(lineStarts.length - 1, pos.line() - 1));
    return lineStarts[lineIdx] + Math.max(0, pos.column() - 1);
  }
}
