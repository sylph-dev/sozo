package sozo.luascript.compile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import sozo.luascript.compile.LuaSourceAst.BlockKind;
import sozo.luascript.compile.LuaLexer.Token;
import sozo.luascript.compile.LuaLexer.TokenKind;
import sozo.luascript.compile.LuaSourceAst.AssignStmt;
import sozo.luascript.compile.LuaSourceAst.BinOpExpr;
import sozo.luascript.compile.LuaSourceAst.BlockHeader;
import sozo.luascript.compile.LuaSourceAst.BlockStmt;
import sozo.luascript.compile.LuaSourceAst.BoolLit;
import sozo.luascript.compile.LuaSourceAst.BreakStmt;
import sozo.luascript.compile.LuaSourceAst.CallExpr;
import sozo.luascript.compile.LuaSourceAst.CallStmt;
import sozo.luascript.compile.LuaSourceAst.DirectiveStmt;
import sozo.luascript.compile.LuaSourceAst.ElseIfClause;
import sozo.luascript.compile.LuaSourceAst.Expr;
import sozo.luascript.compile.LuaSourceAst.FieldExpr;
import sozo.luascript.compile.LuaSourceAst.FloatLit;
import sozo.luascript.compile.LuaSourceAst.ForNumStmt;
import sozo.luascript.compile.LuaSourceAst.FuncLitExpr;
import sozo.luascript.compile.LuaSourceAst.GotoStmt;
import sozo.luascript.compile.LuaSourceAst.IfStmt;
import sozo.luascript.compile.LuaSourceAst.IndexExpr;
import sozo.luascript.compile.LuaSourceAst.IntLit;
import sozo.luascript.compile.LuaSourceAst.LabelStmt;
import sozo.luascript.compile.LuaSourceAst.LocalDeclStmt;
import sozo.luascript.compile.LuaSourceAst.LocalFuncStmt;
import sozo.luascript.compile.LuaSourceAst.NilLit;
import sozo.luascript.compile.LuaSourceAst.ParsedModule;
import sozo.luascript.compile.LuaSourceAst.RepeatStmt;
import sozo.luascript.compile.LuaSourceAst.ReturnStmt;
import sozo.luascript.compile.LuaSourceAst.SourcePos;
import sozo.luascript.compile.LuaSourceAst.Stmt;
import sozo.luascript.compile.LuaSourceAst.StrLit;
import sozo.luascript.compile.LuaSourceAst.TableEntry;
import sozo.luascript.compile.LuaSourceAst.TableLitExpr;
import sozo.luascript.compile.LuaSourceAst.UnOpExpr;
import sozo.luascript.compile.LuaSourceAst.VarExpr;
import sozo.luascript.compile.LuaSourceAst.WhileStmt;

/**
 * Zero-dependency recursive-descent parser for the Lua 5.3 actor script subset.
 *
 * <p>Preserves inline {@code -- @block ...} directives as {@link DirectiveStmt} nodes and extracts
 * top-level {@link BlockHeader} metadata from both {@code -- @block entity|aux|proc|data|raw ...}
 * directives and legacy emitted block header comments.
 */
public final class LuaParser {

  private static final int UNARY_PREC = 11;

  private record BinOpInfo(String symbol, int leftPrec, int rightPrec) {}

  private record PrimaryResult(Expr expr, boolean parenthesized) {}

  private final String sourceName;
  private final List<Token> tokens;
  private final List<BlockHeader> blockHeaders = new ArrayList<BlockHeader>();
  private int pos;

  private LuaParser(String sourceName, List<Token> tokens) {
    this.sourceName = Objects.requireNonNull(sourceName, "sourceName");
    this.tokens = Objects.requireNonNull(tokens, "tokens");
  }

  /** Parses a Lua 5.3 actor module with an explicit source name for diagnostics. */
  public static ParsedModule parse(String sourceName, String luaSource) {
    Objects.requireNonNull(sourceName, "sourceName");
    Objects.requireNonNull(luaSource, "luaSource");
    List<Token> toks = LuaLexer.tokenize(sourceName, luaSource);
    LuaParser parser = new LuaParser(sourceName, toks);
    List<Stmt> stmts = parser.parseBlock(true);
    if (parser.peek().kind() != TokenKind.EOF) {
      Token unexpected = parser.peek();
      throw parser.error(unexpected.pos(), "unexpected token '" + describeToken(unexpected) + "'");
    }
    return new ParsedModule(sourceName, stmts, parser.blockHeaders);
  }

  /** Parses a Lua 5.3 actor module using {@code "<input>"} as the source name. */
  public static ParsedModule parse(String luaSource) {
    return parse("<input>", luaSource);
  }

  private List<Stmt> parseBlock(boolean topLevel) {
    List<Stmt> stmts = new ArrayList<Stmt>();
    while (true) {
      Token t = peek();
      if (t.kind() == TokenKind.SEMI) {
        advance();
        continue;
      }
      if (t.kind() == TokenKind.DIRECTIVE) {
        advance();
        if (topLevel) {
          BlockHeader header = tryParseBlockHeader(t.text(), t.pos(), true);
          if (header != null) {
            blockHeaders.add(header);
          }
        }
        stmts.add(new DirectiveStmt(t.text(), t.pos()));
        continue;
      }
      if (t.kind() == TokenKind.BLOCK_HEADER_COMMENT) {
        advance();
        if (topLevel) {
          BlockHeader header = tryParseBlockHeader(t.text(), t.pos(), false);
          if (header != null) {
            blockHeaders.add(header);
          }
        }
        continue;
      }
      if (isBlockTerminator(t.kind())) {
        break;
      }
      stmts.add(parseStmt());
    }
    return stmts;
  }

  private Stmt parseStmt() {
    Token t = peek();
    switch (t.kind()) {
      case DO:
        return parseDoStmt();
      case IF:
        return parseIfStmt();
      case WHILE:
        return parseWhileStmt();
      case REPEAT:
        return parseRepeatStmt();
      case FOR:
        return parseForStmt();
      case LOCAL:
        return parseLocalStmt();
      case FUNCTION:
        return parseFuncStmt();
      case RETURN:
        return parseReturnStmt();
      case BREAK:
        advance();
        return new BreakStmt(t.pos());
      case DCOLON:
        return parseLabelStmt();
      case GOTO:
        return parseGotoStmt();
      default:
        return parseAssignOrCallStmt();
    }
  }

  private BlockStmt parseDoStmt() {
    Token start = expect(TokenKind.DO, "'do'");
    List<Stmt> body = parseBlock(false);
    expect(TokenKind.END, "'end' to close 'do'");
    return new BlockStmt(body, start.pos());
  }

  private IfStmt parseIfStmt() {
    Token start = expect(TokenKind.IF, "'if'");
    Expr cond = parseExpr(1);
    expect(TokenKind.THEN, "'then'");
    List<Stmt> thenBody = parseBlock(false);

    List<ElseIfClause> elseIfs = new ArrayList<ElseIfClause>();
    while (match(TokenKind.ELSEIF) != null) {
      SourcePos eiPos = previous().pos();
      Expr eiCond = parseExpr(1);
      expect(TokenKind.THEN, "'then'");
      List<Stmt> eiBody = parseBlock(false);
      elseIfs.add(new ElseIfClause(eiCond, eiBody, eiPos));
    }

    List<Stmt> elseBody = Collections.emptyList();
    if (match(TokenKind.ELSE) != null) {
      elseBody = parseBlock(false);
    }

    expect(TokenKind.END, "'end' to close 'if'");
    return new IfStmt(cond, thenBody, elseIfs, elseBody, start.pos());
  }

  private WhileStmt parseWhileStmt() {
    Token start = expect(TokenKind.WHILE, "'while'");
    Expr cond = parseExpr(1);
    expect(TokenKind.DO, "'do'");
    List<Stmt> body = parseBlock(false);
    expect(TokenKind.END, "'end' to close 'while'");
    return new WhileStmt(cond, body, start.pos());
  }

  private RepeatStmt parseRepeatStmt() {
    Token start = expect(TokenKind.REPEAT, "'repeat'");
    List<Stmt> body = parseBlock(false);
    expect(TokenKind.UNTIL, "'until'");
    Expr cond = parseExpr(1);
    return new RepeatStmt(body, cond, start.pos());
  }

  private ForNumStmt parseForStmt() {
    Token start = expect(TokenKind.FOR, "'for'");
    Token varTok = expect(TokenKind.IDENT, "loop variable name");
    if (peek().kind() == TokenKind.COMMA || peek().kind() == TokenKind.IN) {
      throw error(peek().pos(), "generic 'for ... in' loops are not supported in actor subset");
    }
    expect(TokenKind.EQ, "'=' in numeric 'for' loop");
    Expr startExpr = parseExpr(1);
    expect(TokenKind.COMMA, "',' in numeric 'for' loop");
    Expr limitExpr = parseExpr(1);
    Expr stepExpr = null;
    if (match(TokenKind.COMMA) != null) {
      stepExpr = parseExpr(1);
    }
    expect(TokenKind.DO, "'do'");
    List<Stmt> body = parseBlock(false);
    expect(TokenKind.END, "'end' to close 'for'");
    return new ForNumStmt(varTok.text(), startExpr, limitExpr, stepExpr, body, start.pos());
  }

  private Stmt parseLocalStmt() {
    Token start = expect(TokenKind.LOCAL, "'local'");
    if (match(TokenKind.FUNCTION) != null) {
      Token nameTok = expect(TokenKind.IDENT, "function name");
      List<String> params = parseParamList();
      List<Stmt> body = parseBlock(false);
      expect(TokenKind.END, "'end' to close local function '" + nameTok.text() + "'");
      return new LocalFuncStmt(nameTok.text(), params, body, start.pos());
    }

    List<String> names = new ArrayList<String>();
    names.add(expect(TokenKind.IDENT, "local variable name").text());
    while (match(TokenKind.COMMA) != null) {
      names.add(expect(TokenKind.IDENT, "local variable name").text());
    }

    List<Expr> initializers = Collections.emptyList();
    if (match(TokenKind.EQ) != null) {
      initializers = parseExprList();
    }
    return new LocalDeclStmt(names, initializers, start.pos());
  }

  private AssignStmt parseFuncStmt() {
    Token start = expect(TokenKind.FUNCTION, "'function'");
    Token base = expect(TokenKind.IDENT, "function name");
    Expr target = new VarExpr(base.text(), base.pos());
    while (match(TokenKind.DOT) != null) {
      Token field = expect(TokenKind.IDENT, "field name");
      target = new FieldExpr(target, field.text(), field.pos());
    }
    boolean isMethod = false;
    if (match(TokenKind.COLON) != null) {
      Token method = expect(TokenKind.IDENT, "method name");
      target = new FieldExpr(target, method.text(), method.pos());
      isMethod = true;
    }

    List<String> rawParams = parseParamList();
    List<String> params;
    if (isMethod) {
      params = new ArrayList<String>(rawParams.size() + 1);
      params.add("self");
      params.addAll(rawParams);
    } else {
      params = rawParams;
    }

    List<Stmt> body = parseBlock(false);
    expect(TokenKind.END, "'end' to close function");
    FuncLitExpr func = new FuncLitExpr(params, body, start.pos());
    return new AssignStmt(
        Collections.singletonList(target), Collections.singletonList(func), start.pos());
  }

  private ReturnStmt parseReturnStmt() {
    Token start = expect(TokenKind.RETURN, "'return'");
    List<Expr> values = Collections.emptyList();
    Token next = peekSkippingNonStmtComments();
    if (!isBlockTerminator(next.kind())
        && next.kind() != TokenKind.SEMI
        && next.kind() != TokenKind.DIRECTIVE) {
      values = parseExprList();
    }
    match(TokenKind.SEMI);
    return new ReturnStmt(values, start.pos());
  }

  private LabelStmt parseLabelStmt() {
    Token start = expect(TokenKind.DCOLON, "'::'");
    Token name = expect(TokenKind.IDENT, "label name");
    expect(TokenKind.DCOLON, "'::'");
    return new LabelStmt(name.text(), start.pos());
  }

  private GotoStmt parseGotoStmt() {
    Token start = expect(TokenKind.GOTO, "'goto'");
    Token target = expect(TokenKind.IDENT, "target label name");
    return new GotoStmt(target.text(), start.pos());
  }

  private Stmt parseAssignOrCallStmt() {
    PrimaryResult first = parseSuffixedExpr();
    Token next = peek();
    if (next.kind() == TokenKind.COMMA || next.kind() == TokenKind.EQ) {
      if (!isAssignable(first)) {
        throw error(first.expr.pos(), "expression is not assignable");
      }
      List<Expr> targets = new ArrayList<Expr>();
      targets.add(first.expr);
      while (match(TokenKind.COMMA) != null) {
        PrimaryResult nextTarget = parseSuffixedExpr();
        if (!isAssignable(nextTarget)) {
          throw error(nextTarget.expr.pos(), "expression is not assignable");
        }
        targets.add(nextTarget.expr);
      }
      expect(TokenKind.EQ, "'=' in assignment");
      List<Expr> values = parseExprList();
      return new AssignStmt(targets, values, first.expr.pos());
    }

    if (first.expr instanceof CallExpr call) {
      return new CallStmt(call, first.expr.pos());
    }

    throw error(
        first.expr.pos(),
        "expected assignment or function call, found '" + describeToken(peek()) + "'");
  }

  private static boolean isAssignable(PrimaryResult r) {
    if (r.parenthesized) {
      return false;
    }
    return r.expr instanceof VarExpr || r.expr instanceof FieldExpr || r.expr instanceof IndexExpr;
  }

  private List<String> parseParamList() {
    expect(TokenKind.LPAREN, "'(' to start parameter list");
    List<String> params = new ArrayList<String>();
    if (peek().kind() != TokenKind.RPAREN) {
      params.add(expect(TokenKind.IDENT, "parameter name").text());
      while (match(TokenKind.COMMA) != null) {
        params.add(expect(TokenKind.IDENT, "parameter name").text());
      }
    }
    expect(TokenKind.RPAREN, "')' to close parameter list");
    return params;
  }

  private List<Expr> parseExprList() {
    List<Expr> exprs = new ArrayList<Expr>();
    exprs.add(parseExpr(1));
    while (match(TokenKind.COMMA) != null) {
      exprs.add(parseExpr(1));
    }
    return exprs;
  }

  private Expr parseExpr(int minPrec) {
    skipNonStmtComments();
    Expr lhs = parseUnaryOrSimpleExpr();
    while (true) {
      int nextIdx = nextIndexSkippingNonStmtComments(pos);
      Token nextTok = tokenAt(nextIdx);
      BinOpInfo op = peekBinOp(nextTok.kind());
      if (op == null || op.leftPrec < minPrec) {
        break;
      }
      pos = nextIdx + 1;
      Expr rhs = parseExpr(op.rightPrec);
      lhs = new BinOpExpr(op.symbol, lhs, rhs, nextTok.pos());
    }
    return lhs;
  }

  private Expr parseUnaryOrSimpleExpr() {
    Token t = peek();
    switch (t.kind()) {
      case NOT:
      case HASH:
      case MINUS:
      case TILDE:
        advance();
        Expr operand = parseExpr(UNARY_PREC);
        return new UnOpExpr(t.text(), operand, t.pos());
      case INT:
        advance();
        return new IntLit(t.intValue(), t.hex(), t.pos());
      case FLOAT:
        advance();
        return new FloatLit(t.floatValue(), t.pos());
      case STRING:
        advance();
        return new StrLit(t.text(), t.pos());
      case TRUE:
        advance();
        return new BoolLit(true, t.pos());
      case FALSE:
        advance();
        return new BoolLit(false, t.pos());
      case NIL:
        advance();
        return new NilLit(t.pos());
      case LBRACE:
        return parseTableLit();
      case FUNCTION:
        return parseFuncLit();
      default:
        return parseSuffixedExpr().expr;
    }
  }

  private PrimaryResult parseSuffixedExpr() {
    skipNonStmtComments();
    PrimaryResult primary = parsePrimaryExpr();
    Expr expr = primary.expr;
    boolean parenthesized = primary.parenthesized;

    while (true) {
      Token t = peek();
      if (t.kind() == TokenKind.DOT) {
        advance();
        Token field = expect(TokenKind.IDENT, "field name after '.'");
        expr = new FieldExpr(expr, field.text(), t.pos());
        parenthesized = false;
      } else if (t.kind() == TokenKind.LBRACKET) {
        advance();
        Expr idx = parseExpr(1);
        expect(TokenKind.RBRACKET, "']'");
        expr = new IndexExpr(expr, idx, t.pos());
        parenthesized = false;
      } else if (t.kind() == TokenKind.COLON) {
        advance();
        Token method = expect(TokenKind.IDENT, "method name after ':'");
        Expr callee = new FieldExpr(expr, method.text(), t.pos());
        List<Expr> args = parseCallArgs(true, expr);
        expr = new CallExpr(callee, args, t.pos());
        parenthesized = false;
      } else if (t.kind() == TokenKind.LPAREN
          || t.kind() == TokenKind.STRING
          || t.kind() == TokenKind.LBRACE) {
        List<Expr> args = parseCallArgs(false, null);
        expr = new CallExpr(expr, args, t.pos());
        parenthesized = false;
      } else {
        break;
      }
    }
    return new PrimaryResult(expr, parenthesized);
  }

  private PrimaryResult parsePrimaryExpr() {
    Token t = peek();
    if (t.kind() == TokenKind.IDENT) {
      advance();
      return new PrimaryResult(new VarExpr(t.text(), t.pos()), false);
    }
    if (t.kind() == TokenKind.LPAREN) {
      advance();
      Expr inner = parseExpr(1);
      expect(TokenKind.RPAREN, "')'");
      return new PrimaryResult(inner, true);
    }
    throw error(t.pos(), "expected expression, found '" + describeToken(t) + "'");
  }

  private List<Expr> parseCallArgs(boolean includeSelf, Expr selfExpr) {
    List<Expr> args = new ArrayList<Expr>();
    if (includeSelf) {
      args.add(selfExpr);
    }
    Token t = peek();
    if (t.kind() == TokenKind.LPAREN) {
      advance();
      skipNonStmtComments();
      if (peek().kind() != TokenKind.RPAREN) {
        args.add(parseExpr(1));
        while (match(TokenKind.COMMA) != null) {
          args.add(parseExpr(1));
        }
      }
      expect(TokenKind.RPAREN, "')' to close argument list");
      return args;
    }
    if (t.kind() == TokenKind.STRING) {
      advance();
      args.add(new StrLit(t.text(), t.pos()));
      return args;
    }
    if (t.kind() == TokenKind.LBRACE) {
      args.add(parseTableLit());
      return args;
    }
    throw error(t.pos(), "expected function arguments, found '" + describeToken(t) + "'");
  }

  private FuncLitExpr parseFuncLit() {
    Token start = expect(TokenKind.FUNCTION, "'function'");
    List<String> params = parseParamList();
    List<Stmt> body = parseBlock(false);
    expect(TokenKind.END, "'end' to close function literal");
    return new FuncLitExpr(params, body, start.pos());
  }

  private TableLitExpr parseTableLit() {
    Token start = expect(TokenKind.LBRACE, "'{'");
    List<TableEntry> entries = new ArrayList<TableEntry>();
    skipNonStmtComments();
    while (peek().kind() != TokenKind.RBRACE) {
      SourcePos entryPos = peek().pos();
      if (match(TokenKind.LBRACKET) != null) {
        Expr key = parseExpr(1);
        expect(TokenKind.RBRACKET, "']' in table key");
        expect(TokenKind.EQ, "'=' after table key");
        Expr val = parseExpr(1);
        entries.add(new TableEntry(key, val, entryPos));
      } else if (peek().kind() == TokenKind.IDENT && peek(1).kind() == TokenKind.EQ) {
        Token keyTok = advance();
        advance(); // '='
        Expr val = parseExpr(1);
        entries.add(new TableEntry(new StrLit(keyTok.text(), keyTok.pos()), val, entryPos));
      } else {
        Expr val = parseExpr(1);
        entries.add(new TableEntry(null, val, entryPos));
      }

      skipNonStmtComments();
      if (match(TokenKind.COMMA) != null || match(TokenKind.SEMI) != null) {
        skipNonStmtComments();
      } else {
        break;
      }
    }
    expect(TokenKind.RBRACE, "'}' to close table constructor");
    return new TableLitExpr(entries, start.pos());
  }

  private BlockHeader tryParseBlockHeader(String text, SourcePos headerPos, boolean fromDirective) {
    List<String> parts = splitHeaderTokens(text);
    if (parts.size() < 2) {
      return null;
    }
    BlockKind kind = parseBlockKind(parts.get(0));
    if (kind == null) {
      return null;
    }
    String symbol = parts.get(1);
    if (!isValidBlockSymbol(symbol)) {
      return null;
    }

    int arg0 = 0;
    int arg1 = 0;
    boolean sawAtAddr = false;
    boolean sawHeaderKv = false;
    for (int i = 2; i < parts.size(); i++) {
      String tok = parts.get(i);
      if ("@".equals(tok)) {
        if (i + 1 < parts.size()) {
          String addrTok = parts.get(i + 1);
          if (addrTok.startsWith("$") || addrTok.startsWith("0x") || addrTok.startsWith("0X")) {
            sawAtAddr = true;
            i++;
          }
        }
        continue;
      }
      int eq = tok.indexOf('=');
      if (eq > 0 && eq < tok.length() - 1) {
        String key = tok.substring(0, eq).toLowerCase(Locale.ROOT);
        String valStr = tok.substring(eq + 1);
        Integer parsed = tryParseHeaderInt(valStr);
        if (parsed != null) {
          if ("anim".equals(key) || "ext0e".equals(key) || "arg0".equals(key)) {
            arg0 = parsed.intValue();
            sawHeaderKv = true;
          } else if ("flags".equals(key) || "arg1".equals(key)) {
            arg1 = parsed.intValue();
            sawHeaderKv = true;
          }
        }
      }
    }

    if (!fromDirective) {
      boolean hasStrongLegacyShape =
          sawAtAddr
              || sawHeaderKv
              || symbol.indexOf('.') >= 0
              || nextBlockAssignsSymbol(symbol);
      if (!hasStrongLegacyShape) {
        return null;
      }
    } else if (parts.size() > 2 && parts.get(2).startsWith("{")) {
      return null;
    } else if (kind == BlockKind.RAW && parts.size() > 2 && !sawAtAddr && !sawHeaderKv
        && isBareHexByte(symbol) && isBareHexByte(parts.get(2))) {
      return null;
    }

    return new BlockHeader(kind, symbol, arg0, arg1, headerPos);
  }

  private static boolean isBareHexByte(String s) {
    if (s.length() != 2) {
      return false;
    }
    return isHexDigitChar(s.charAt(0)) && isHexDigitChar(s.charAt(1));
  }

  private static boolean isHexDigitChar(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }

  private boolean nextBlockAssignsSymbol(String symbol) {
    int p = pos;
    while (p < tokens.size()
        && (tokens.get(p).kind() == TokenKind.BLOCK_HEADER_COMMENT
            || tokens.get(p).kind() == TokenKind.DIRECTIVE)) {
      p++;
    }
    if (p + 4 < tokens.size()
        && tokens.get(p).kind() == TokenKind.IDENT
        && "M".equals(tokens.get(p).text())
        && tokens.get(p + 1).kind() == TokenKind.LBRACKET
        && tokens.get(p + 2).kind() == TokenKind.STRING
        && symbol.equals(tokens.get(p + 2).text())
        && tokens.get(p + 3).kind() == TokenKind.RBRACKET
        && tokens.get(p + 4).kind() == TokenKind.EQ) {
      return true;
    }
    if (p + 3 < tokens.size()
        && tokens.get(p).kind() == TokenKind.IDENT
        && "M".equals(tokens.get(p).text())
        && tokens.get(p + 1).kind() == TokenKind.DOT
        && tokens.get(p + 2).kind() == TokenKind.IDENT
        && symbol.equals(tokens.get(p + 2).text())
        && tokens.get(p + 3).kind() == TokenKind.EQ) {
      return true;
    }
    return false;
  }

  private static List<String> splitHeaderTokens(String text) {
    List<String> out = new ArrayList<String>();
    int n = text.length();
    int i = 0;
    while (i < n) {
      char c = text.charAt(i);
      if (c == ' ' || c == '\t' || c == ',' || c == '(' || c == ')') {
        i++;
        continue;
      }
      if (c == '{') {
        out.add("{");
        i++;
        continue;
      }
      int start = i;
      while (i < n) {
        char ch = text.charAt(i);
        if (ch == ' ' || ch == '\t' || ch == ',' || ch == '(' || ch == ')') {
          break;
        }
        i++;
      }
      if (i > start) {
        out.add(text.substring(start, i));
      }
    }
    return out;
  }

  private static BlockKind parseBlockKind(String word) {
    String lower = word.toLowerCase(Locale.ROOT);
    if ("entity".equals(lower)) {
      return BlockKind.ENTITY;
    }
    if ("aux".equals(lower)) {
      return BlockKind.AUX;
    }
    if ("proc".equals(lower)) {
      return BlockKind.PROC;
    }
    if ("data".equals(lower)) {
      return BlockKind.DATA;
    }
    if ("raw".equals(lower)) {
      return BlockKind.RAW;
    }
    return null;
  }

  private static boolean isValidBlockSymbol(String s) {
    if (s.isEmpty()) {
      return false;
    }
    char c0 = s.charAt(0);
    if (!((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z') || c0 == '_')) {
      return false;
    }
    for (int i = 1; i < s.length(); i++) {
      char c = s.charAt(i);
      if (!((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '_'
          || c == '.')) {
        return false;
      }
    }
    return true;
  }

  private static Integer tryParseHeaderInt(String s) {
    try {
      if (s.startsWith("0x") || s.startsWith("0X")) {
        return Integer.valueOf((int) Long.parseUnsignedLong(s.substring(2), 16));
      }
      if (s.startsWith("$")) {
        return Integer.valueOf((int) Long.parseUnsignedLong(s.substring(1), 16));
      }
      return Integer.valueOf(Integer.parseInt(s, 10));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static BinOpInfo peekBinOp(TokenKind kind) {
    switch (kind) {
      case OR:
        return new BinOpInfo("or", 1, 2);
      case AND:
        return new BinOpInfo("and", 2, 3);
      case LT:
        return new BinOpInfo("<", 3, 4);
      case GT:
        return new BinOpInfo(">", 3, 4);
      case LE:
        return new BinOpInfo("<=", 3, 4);
      case GE:
        return new BinOpInfo(">=", 3, 4);
      case NE:
        return new BinOpInfo("~=", 3, 4);
      case EQEQ:
        return new BinOpInfo("==", 3, 4);
      case PIPE:
        return new BinOpInfo("|", 4, 5);
      case TILDE:
        return new BinOpInfo("~", 5, 6);
      case AMP:
        return new BinOpInfo("&", 6, 7);
      case SHL:
        return new BinOpInfo("<<", 7, 8);
      case SHR:
        return new BinOpInfo(">>", 7, 8);
      case CONCAT:
        return new BinOpInfo("..", 8, 8);
      case PLUS:
        return new BinOpInfo("+", 9, 10);
      case MINUS:
        return new BinOpInfo("-", 9, 10);
      case STAR:
        return new BinOpInfo("*", 10, 11);
      case SLASH:
        return new BinOpInfo("/", 10, 11);
      case IDIV:
        return new BinOpInfo("//", 10, 11);
      case PERCENT:
        return new BinOpInfo("%", 10, 11);
      case CARET:
        return new BinOpInfo("^", 12, 11);
      default:
        return null;
    }
  }

  private static boolean isBlockTerminator(TokenKind kind) {
    return kind == TokenKind.EOF
        || kind == TokenKind.END
        || kind == TokenKind.ELSE
        || kind == TokenKind.ELSEIF
        || kind == TokenKind.UNTIL;
  }

  private void skipNonStmtComments() {
    pos = nextIndexSkippingNonStmtComments(pos);
  }

  private int nextIndexSkippingNonStmtComments(int startIdx) {
    int p = startIdx;
    while (p < tokens.size()) {
      TokenKind k = tokens.get(p).kind();
      if (k == TokenKind.BLOCK_HEADER_COMMENT) {
        p++;
      } else {
        break;
      }
    }
    return p;
  }

  private Token peekSkippingNonStmtComments() {
    return tokenAt(nextIndexSkippingNonStmtComments(pos));
  }

  private Token tokenAt(int idx) {
    if (idx >= tokens.size()) {
      return tokens.get(tokens.size() - 1);
    }
    return tokens.get(idx);
  }

  private Token peek() {
    return peek(0);
  }

  private Token peek(int offset) {
    int idx = pos + offset;
    if (idx >= tokens.size()) {
      return tokens.get(tokens.size() - 1);
    }
    return tokens.get(idx);
  }

  private Token previous() {
    return tokens.get(pos - 1);
  }

  private Token advance() {
    Token t = peek();
    if (pos < tokens.size() - 1) {
      pos++;
    }
    return t;
  }

  private Token match(TokenKind kind) {
    if (peek().kind() == kind) {
      return advance();
    }
    return null;
  }

  private Token expect(TokenKind kind, String expectedDesc) {
    Token t = peek();
    if (t.kind() == kind) {
      return advance();
    }
    throw error(t.pos(), "expected " + expectedDesc + ", found '" + describeToken(t) + "'");
  }

  private LuaParseException error(SourcePos errPos, String message) {
    return new LuaParseException(sourceName, errPos, message);
  }

  private static String describeToken(Token t) {
    if (t.kind() == TokenKind.EOF) {
      return "<eof>";
    }
    if (t.kind() == TokenKind.DIRECTIVE) {
      return "-- @block " + t.text();
    }
    if (t.kind() == TokenKind.BLOCK_HEADER_COMMENT) {
      return "-- " + t.text();
    }
    return t.text();
  }
}
