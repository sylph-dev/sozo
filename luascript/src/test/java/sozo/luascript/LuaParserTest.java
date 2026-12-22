package sozo.luascript;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.Test;
import sozo.luascript.compile.LuaSourceAst.BlockKind;
import sozo.luascript.compile.LuaLexer;
import sozo.luascript.compile.LuaLexer.Token;
import sozo.luascript.compile.LuaLexer.TokenKind;
import sozo.luascript.compile.LuaParseException;
import sozo.luascript.compile.LuaParser;
import sozo.luascript.compile.LuaSourceAst.AssignStmt;
import sozo.luascript.compile.LuaSourceAst.BinOpExpr;
import sozo.luascript.compile.LuaSourceAst.BlockHeader;
import sozo.luascript.compile.LuaSourceAst.BlockStmt;
import sozo.luascript.compile.LuaSourceAst.BoolLit;
import sozo.luascript.compile.LuaSourceAst.BreakStmt;
import sozo.luascript.compile.LuaSourceAst.CallExpr;
import sozo.luascript.compile.LuaSourceAst.CallStmt;
import sozo.luascript.compile.LuaSourceAst.DirectiveStmt;
import sozo.luascript.compile.LuaSourceAst.Expr;
import sozo.luascript.compile.LuaSourceAst.FieldExpr;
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
import sozo.luascript.compile.LuaSourceAst.Stmt;
import sozo.luascript.compile.LuaSourceAst.StrLit;
import sozo.luascript.compile.LuaSourceAst.TableLitExpr;
import sozo.luascript.compile.LuaSourceAst.UnOpExpr;
import sozo.luascript.compile.LuaSourceAst.VarExpr;
import sozo.luascript.compile.LuaSourceAst.WhileStmt;

public class LuaParserTest {

  private static String sexpr(Expr e) {
    if (e instanceof IntLit il) {
      return il.hex() ? "0x" + Long.toHexString(il.value()) : Long.toString(il.value());
    }
    if (e instanceof StrLit sl) {
      return "\"" + sl.value() + "\"";
    }
    if (e instanceof BoolLit bl) {
      return Boolean.toString(bl.value());
    }
    if (e instanceof NilLit) {
      return "nil";
    }
    if (e instanceof VarExpr ve) {
      return ve.name();
    }
    if (e instanceof FieldExpr fe) {
      return "(." + fe.field() + " " + sexpr(fe.receiver()) + ")";
    }
    if (e instanceof IndexExpr ie) {
      return "([] " + sexpr(ie.receiver()) + " " + sexpr(ie.index()) + ")";
    }
    if (e instanceof UnOpExpr ue) {
      return "(" + ue.op() + " " + sexpr(ue.operand()) + ")";
    }
    if (e instanceof BinOpExpr be) {
      return "(" + be.op() + " " + sexpr(be.left()) + " " + sexpr(be.right()) + ")";
    }
    if (e instanceof CallExpr ce) {
      StringBuilder sb = new StringBuilder("(call ").append(sexpr(ce.callee()));
      for (Expr a : ce.args()) {
        sb.append(' ').append(sexpr(a));
      }
      return sb.append(')').toString();
    }
    if (e instanceof FuncLitExpr) {
      return "(fn)";
    }
    if (e instanceof TableLitExpr te) {
      return "(tbl:" + te.entries().size() + ")";
    }
    throw new AssertionError("unexpected expr: " + e);
  }

  private static Expr parseSingleExpr(String exprLua) {
    ParsedModule mod = LuaParser.parse("return " + exprLua);
    assertEquals(1, mod.statements().size());
    ReturnStmt ret = (ReturnStmt) mod.statements().get(0);
    assertEquals(1, ret.values().size());
    return ret.values().get(0);
  }

  @Test
  public void lexerTokensAndEscapes() {
    String src =
        "local s = \"a\\nb\\r\\t\\\"\\'\\\\\\x41\\065\\007\\z\n   end\"\n"
            + "local raw_s = [=[hello\n[[world]]]=]\n"
            + "--[[ ignored\n"
            + "-- @block ignored_in_long_comment ]]\n"
            + "--[=[ nested [[ ]] comment ]=]\n"
            + "local h = 0x1A2B + 0XFF + 42\n"
            + "local ops = a // b .. c << 1 >> 2 & 3 ~ 4 | 5 ^ 6 ~= 7 == 8 <= 9 >= 10\n"
            + "::lbl::\n"
            + "return #s";

    List<Token> toks = LuaLexer.tokenize("esc.lua", src);
    assertEquals(TokenKind.LOCAL, toks.get(0).kind());
    assertEquals("a\nb\r\t\"'\\AA\u0007end", toks.get(3).text());
    assertEquals("hello\n[[world]]", toks.get(7).text());

    List<Token> ints = new ArrayList<Token>();
    for (Token t : toks) {
      if (t.kind() == TokenKind.INT) {
        ints.add(t);
      }
      assertFalse(
          "long comment should not emit directive",
          t.kind() == TokenKind.DIRECTIVE && t.text().contains("ignored_in_long_comment"));
    }
    assertEquals(0x1A2BL, ints.get(0).intValue());
    assertTrue(ints.get(0).hex());
    assertEquals(0xFFL, ints.get(1).intValue());
    assertTrue(ints.get(1).hex());
    assertEquals(42L, ints.get(2).intValue());
    assertFalse(ints.get(2).hex());

    ParsedModule mod = LuaParser.parse("esc.lua", src);
    assertTrue(mod.statements().size() >= 5);
  }

  @Test
  public void operatorPrecedenceAndAssociativity() {
    assertEquals("(or a (and b (== c d)))", sexpr(parseSingleExpr("a or b and c == d")));
    assertEquals("(| a (~ b (& c (<< d 1))))", sexpr(parseSingleExpr("a | b ~ c & d << 1")));
    assertEquals("(>> a 2)", sexpr(parseSingleExpr("a >> 2")));
    assertEquals("(< a (| b c))", sexpr(parseSingleExpr("a < b | c")));
    assertEquals("(.. a (.. b c))", sexpr(parseSingleExpr("a .. b .. c")));
    assertEquals("(<< a (.. 1 b))", sexpr(parseSingleExpr("a << 1 .. b")));
    assertEquals("(.. (<< a 1) b)", sexpr(parseSingleExpr("(a << 1) .. b")));
    assertEquals("(.. a (+ b c))", sexpr(parseSingleExpr("a .. b + c")));
    assertEquals("(- (- a b) c)", sexpr(parseSingleExpr("a - b - c")));
    assertEquals("(+ a (* b c))", sexpr(parseSingleExpr("a + b * c")));
    assertEquals("(% (// (* a b) c) d)", sexpr(parseSingleExpr("a * b // c % d")));
    assertEquals("(- (^ 2 3))", sexpr(parseSingleExpr("-2 ^ 3")));
    assertEquals("(^ 2 (- 3))", sexpr(parseSingleExpr("2 ^ -3")));
    assertEquals("(^ 2 (^ 3 2))", sexpr(parseSingleExpr("2 ^ 3 ^ 2")));
    assertEquals("(* (^ 2 (- 3)) 4)", sexpr(parseSingleExpr("2 ^ -3 * 4")));
    assertEquals("(== (not a) b)", sexpr(parseSingleExpr("not a == b")));
    assertEquals("(and (not a) (not b))", sexpr(parseSingleExpr("not a and not b")));
    assertEquals("(+ (# t) 1)", sexpr(parseSingleExpr("#t + 1")));
    assertEquals("(~ (~ x))", sexpr(parseSingleExpr("~ ~x")));
    assertEquals("(- (- 1))", sexpr(parseSingleExpr("-(-1)")));
    assertEquals("(^ a (+ b 1))", sexpr(parseSingleExpr("a ^ (b + 1)")));
  }

  @Test
  public void allControlFlowStatementsAndFunctions() {
    String src =
        "local function helper(a, b)\n"
            + "  local x, y = a + b, nil;\n"
            + "  if x == 0 then\n"
            + "    return 1\n"
            + "  elseif x == 1 then\n"
            + "    y = true\n"
            + "  else\n"
            + "    y = false\n"
            + "  end\n"
            + "  while y do\n"
            + "    break\n"
            + "  end\n"
            + "  repeat\n"
            + "    x = x - 1\n"
            + "  until x <= 0\n"
            + "  for i = 1, 10, 2 do\n"
            + "    do goto done end\n"
            + "  end\n"
            + "  ::done::\n"
            + "  return x, y\n"
            + "end\n"
            + "function M.sub(p)\n"
            + "  return p\n"
            + "end\n"
            + "function M:meth(p)\n"
            + "  return self, p\n"
            + "end\n"
            + "M[\"sc.bank84.e8000\"] = function(self, cop)\n"
            + "  cop.on_talk(function()\n"
            + "    cop.dialogue_inline \"str.bank84.s0001\"\n"
            + "    cop.raw { 0xEA, 0x6B }\n"
            + "    cop:yield()\n"
            + "    do return end\n"
            + "  end)\n"
            + "  a, b = b, a;\n"
            + "  (cop).yield();\n"
            + "  (self).x = 12\n"
            + "end\n";

    ParsedModule mod = LuaParser.parse("cf.lua", src);
    assertEquals(4, mod.statements().size());

    LocalFuncStmt helper = (LocalFuncStmt) mod.statements().get(0);
    assertEquals("helper", helper.name());
    assertEquals(2, helper.params().size());
    assertTrue(helper.body().get(0) instanceof LocalDeclStmt);
    IfStmt ifStmt = (IfStmt) helper.body().get(1);
    assertEquals(1, ifStmt.elseIfs().size());
    assertEquals(1, ifStmt.elseBody().size());
    WhileStmt whileStmt = (WhileStmt) helper.body().get(2);
    assertTrue(whileStmt.body().get(0) instanceof BreakStmt);
    RepeatStmt repStmt = (RepeatStmt) helper.body().get(3);
    assertEquals(1, repStmt.body().size());
    ForNumStmt forStmt = (ForNumStmt) helper.body().get(4);
    assertEquals("i", forStmt.varName());
    assertNotNull(forStmt.step());
    BlockStmt doStmt = (BlockStmt) forStmt.body().get(0);
    assertEquals("done", ((GotoStmt) doStmt.body().get(0)).target());
    assertEquals("done", ((LabelStmt) helper.body().get(5)).name());
    assertEquals(2, ((ReturnStmt) helper.body().get(6)).values().size());

    // function M.sub(p)
    AssignStmt mSub = (AssignStmt) mod.statements().get(1);
    assertEquals("(.sub M)", sexpr(mSub.targets().get(0)));
    assertEquals(1, ((FuncLitExpr) mSub.values().get(0)).params().size());

    // function M:meth(p)
    AssignStmt mMeth = (AssignStmt) mod.statements().get(2);
    assertEquals("(.meth M)", sexpr(mMeth.targets().get(0)));
    List<String> methParams = ((FuncLitExpr) mMeth.values().get(0)).params();
    assertEquals(2, methParams.size());
    assertEquals("self", methParams.get(0));
    assertEquals("p", methParams.get(1));

    // M["sc.bank84.e8000"] = function(...)
    AssignStmt blk = (AssignStmt) mod.statements().get(3);
    assertEquals("([] M \"sc.bank84.e8000\")", sexpr(blk.targets().get(0)));
    FuncLitExpr blkFn = (FuncLitExpr) blk.values().get(0);
    CallStmt onTalk = (CallStmt) blkFn.body().get(0);
    FuncLitExpr cb = (FuncLitExpr) onTalk.call().args().get(0);
    assertEquals(4, cb.body().size());
    CallStmt strCall = (CallStmt) cb.body().get(0);
    assertEquals("str.bank84.s0001", ((StrLit) strCall.call().args().get(0)).value());
    CallStmt tblCall = (CallStmt) cb.body().get(1);
    assertEquals(2, ((TableLitExpr) tblCall.call().args().get(0)).entries().size());
    CallStmt colonCall = (CallStmt) cb.body().get(2);
    assertEquals("(.yield cop)", sexpr(colonCall.call().callee()));
    assertEquals(1, colonCall.call().args().size());
    assertEquals("cop", sexpr(colonCall.call().args().get(0)));

    AssignStmt swap = (AssignStmt) blkFn.body().get(1);
    assertEquals(2, swap.targets().size());
    assertEquals(2, swap.values().size());
  }

  @Test
  public void tableConstructors() {
    ParsedModule mod =
        LuaParser.parse(
            "local t = { 10, 20, k = 30, [\"x\"] = 40, [0] = 0xFF; }\n"
                + "local empty = {}\n"
                + "local trailing = { 1, 2, }\n");
    LocalDeclStmt tDecl = (LocalDeclStmt) mod.statements().get(0);
    TableLitExpr tbl = (TableLitExpr) tDecl.initializers().get(0);
    assertEquals(5, tbl.entries().size());
    assertNull(tbl.entries().get(0).key());
    assertEquals(10L, ((IntLit) tbl.entries().get(0).value()).value());
    assertEquals("k", ((StrLit) tbl.entries().get(2).key()).value());
    assertEquals("x", ((StrLit) tbl.entries().get(3).key()).value());
    assertEquals(0L, ((IntLit) tbl.entries().get(4).key()).value());
    assertEquals(0xFFL, ((IntLit) tbl.entries().get(4).value()).value());
    assertEquals(0, ((TableLitExpr) ((LocalDeclStmt) mod.statements().get(1)).initializers().get(0)).entries().size());
    assertEquals(2, ((TableLitExpr) ((LocalDeclStmt) mod.statements().get(2)).initializers().get(0)).entries().size());
  }

  @Test
  public void directivesAndBlockHeadersPreserved() {
    String src =
        "-- @block entity sc.bank84.e8e84 anim=0x13 flags=0x1000\n"
            + "M[\"sc.bank84.e8e84\"] = function(self, cop, cpu, wram, engine)\n"
            + "  -- @block cpu m8, x16\n"
            + "  -- @block args_anchor str.bank84.s8f19\n"
            + "  cop.dialogue_inline(\"str.bank84.s8f19\")\n"
            + "  -- @block raw { 0xEA, 0x6B }\n"
            + "  -- @block table u16 { 0x0001, 0x0002 }\n"
            + "  -- @block entity not_a_header_inside_fn anim=0x01 flags=0x02\n"
            + "  do return\n"
            + "  -- @block after_bare_return\n"
            + "  end\n"
            + "end\n"
            + "-- aux sc.bank84.a8000 @ $84:8000 (ext0e=0x1234)\n"
            + "M[\"sc.bank84.a8000\"] = function(self, cop) end\n"
            + "-- proc sc.bank84.p9000 @ $84:9000\n"
            + "M[\"sc.bank84.p9000\"] = function(self, cop) end\n"
            + "-- data sc.bank84.d9100 @ $84:9100\n"
            + "M[\"sc.bank84.d9100\"] = { 1, 2, 3 }\n"
            + "-- @block raw sc.bank84.r9200\n"
            + "M[\"sc.bank84.r9200\"] = { 0xAA, 0xBB }\n"
            + "-- raw 01 02 03\n"
            + "-- data notes for human reader only\n"
            + "-- @block raw { 0x01, 0x02 }\n"
            + "-- @block raw A9 00 8D\n";

    ParsedModule mod = LuaParser.parse("headers.lua", src);
    assertEquals(5, mod.blockHeaders().size());

    BlockHeader h0 = mod.blockHeaders().get(0);
    assertEquals(BlockKind.ENTITY, h0.kind());
    assertEquals("sc.bank84.e8e84", h0.symbol());
    assertEquals(0x13, h0.headerArg0());
    assertEquals(0x1000, h0.headerArg1());
    assertEquals(1, h0.pos().line());

    BlockHeader h1 = mod.blockHeaders().get(1);
    assertEquals(BlockKind.AUX, h1.kind());
    assertEquals("sc.bank84.a8000", h1.symbol());
    assertEquals(0x1234, h1.headerArg0());
    assertEquals(0, h1.headerArg1());

    BlockHeader h2 = mod.blockHeaders().get(2);
    assertEquals(BlockKind.PROC, h2.kind());
    assertEquals("sc.bank84.p9000", h2.symbol());

    BlockHeader h3 = mod.blockHeaders().get(3);
    assertEquals(BlockKind.DATA, h3.kind());
    assertEquals("sc.bank84.d9100", h3.symbol());

    BlockHeader h4 = mod.blockHeaders().get(4);
    assertEquals(BlockKind.RAW, h4.kind());
    assertEquals("sc.bank84.r9200", h4.symbol());

    // First statement is the top-level @block entity directive.
    assertTrue(mod.statements().get(0) instanceof DirectiveStmt);
    assertEquals(
        "entity sc.bank84.e8e84 anim=0x13 flags=0x1000",
        ((DirectiveStmt) mod.statements().get(0)).directiveText());

    AssignStmt firstBlock = (AssignStmt) mod.statements().get(1);
    FuncLitExpr fn = (FuncLitExpr) firstBlock.values().get(0);
    assertEquals("cpu m8, x16", ((DirectiveStmt) fn.body().get(0)).directiveText());
    assertEquals(
        "args_anchor str.bank84.s8f19", ((DirectiveStmt) fn.body().get(1)).directiveText());
    assertEquals("raw { 0xEA, 0x6B }", ((DirectiveStmt) fn.body().get(3)).directiveText());
    assertEquals(
        "table u16 { 0x0001, 0x0002 }", ((DirectiveStmt) fn.body().get(4)).directiveText());
    assertEquals(
        "entity not_a_header_inside_fn anim=0x01 flags=0x02",
        ((DirectiveStmt) fn.body().get(5)).directiveText());
    BlockStmt doRet = (BlockStmt) fn.body().get(6);
    assertTrue(doRet.body().get(0) instanceof ReturnStmt);
    assertEquals("after_bare_return", ((DirectiveStmt) doRet.body().get(1)).directiveText());
  }

  @Test
  public void syntaxErrorsReportSourceLineAndColumn() {
    assertParseError("bad1.lua", "local x = 1\nif x == 1 then\n  x = 2\n", 4, 1, "end");
    assertParseError("bad2.lua", "local s = \"unterminated\n", 1, 11, "unterminated");
    assertParseError("bad3.lua", "local n = 0x\n", 1, 11, "hexadecimal");
    assertParseError("bad4.lua", "local f = 1e5\n", 1, 11, "malformed numeric literal");
    assertParseError("bad4b.lua", "local f = 1.2.3\n", 1, 11, "malformed floating-point");
    assertParseError("bad5.lua", "(a) = 1\n", 1, 2, "not assignable");
    assertParseError("bad6.lua", "for k, v in pairs(t) do end\n", 1, 6, "generic");
    assertParseError("bad7.lua", "local s = \"bad \\q\"\n", 1, 16, "escape");
    assertParseError("bad8.lua", "local s = \"\\300\"\n", 1, 12, "range");
    assertParseError("bad9.lua", "local v = ...\n", 1, 11, "vararg");
    assertParseError("bad10.lua", "a = b\n(c).x = 1\n", 2, 7, "expected expression");
    assertParseError("bad11.lua", "local x = 1\nx\n", 2, 1, "expected assignment or function call");
  }

  private static void assertParseError(
      String name, String src, int expectedLine, int expectedCol, String msgPart) {
    try {
      LuaParser.parse(name, src);
      fail("Expected LuaParseException for: " + src);
    } catch (LuaParseException e) {
      assertEquals("sourceName", name, e.sourceName());
      assertEquals("line for " + e.getMessage(), expectedLine, e.pos().line());
      assertEquals("col for " + e.getMessage(), expectedCol, e.pos().column());
      assertTrue(
          "Expected message to contain '" + msgPart + "', got: " + e.getMessage(),
          e.getMessage().toLowerCase().contains(msgPart.toLowerCase()));
    }
  }

  @Test
  public void parsesFloatLiterals() {
    ParsedModule mod =
        LuaParser.parse(
            "floats.lua",
            "local a = 0.5\nlocal b = -0.25\nlocal c = .75\nlocal d = 1..2\n");
    assertEquals(4, mod.statements().size());
    LocalDeclStmt s0 = (LocalDeclStmt) mod.statements().get(0);
    assertEquals(0.5, ((sozo.luascript.compile.LuaSourceAst.FloatLit) s0.initializers().get(0)).value(), 1e-9);
    LocalDeclStmt s1 = (LocalDeclStmt) mod.statements().get(1);
    UnOpExpr neg = (UnOpExpr) s1.initializers().get(0);
    assertEquals(0.25, ((sozo.luascript.compile.LuaSourceAst.FloatLit) neg.operand()).value(), 1e-9);
    LocalDeclStmt s2 = (LocalDeclStmt) mod.statements().get(2);
    assertEquals(0.75, ((sozo.luascript.compile.LuaSourceAst.FloatLit) s2.initializers().get(0)).value(), 1e-9);
    LocalDeclStmt s3 = (LocalDeclStmt) mod.statements().get(3);
    BinOpExpr concat = (BinOpExpr) s3.initializers().get(0);
    assertEquals("..", concat.op());
    assertEquals(1L, ((IntLit) concat.left()).value());
    assertEquals(2L, ((IntLit) concat.right()).value());
  }

  @Test
  public void syntheticMultiBlockDecompiledModuleRoundTrip() {
    String src =
        "-- Auto-decompiled from bank_84/synthetic.asm (readable Lua 5.3)\n"
            + "-- metrics: blocks=2 cop=10 cpu=4 (folded=2) ifs=2 loops=2 for=1 gotos=1\n"
            + "local M = {}\n\n"
            + "-- entity sc.bank84.e8000 @ $84:8000 (anim=0x23, flags=0x1800)\n"
            + "M[\"sc.bank84.e8000\"] = function(self, cop, cpu, wram, engine)\n"
            + "  self.state12 = self.state12 | 0x0200\n"
            + "  cop.ysort_front_on()\n"
            + "  while true do\n"
            + "    cop.prng_next()\n"
            + "    cpu.and_imm(0x01)\n"
            + "    if not cpu.Z then\n"
            + "      goto L_l802e\n"
            + "    end\n"
            + "    for _ = 1, 3 do\n"
            + "      cop.play_anim_loop_vxy(0x23, 0x20, 0x03, 0x01)\n"
            + "    end\n"
            + "    ::L_l802e::\n"
            + "    self.x = 0x0320\n"
            + "    cop.yield()\n"
            + "  end\n"
            + "end\n\n"
            + "-- @block entity sc.bank84.e80a8 anim=0x35 flags=0x1000\n"
            + "local function on_talk_80f0(self, cop, cpu, wram, engine)\n"
            + "  cop.dialogue_inline(\"str.bank84.s80ff\")\n"
            + "  do return end  -- rtl\n"
            + "end\n\n"
            + "M[\"sc.bank84.e80a8\"] = function(self, cop, cpu, wram, engine)\n"
            + "  cop.on_talk(function()\n"
            + "    if world.is_in_extended_margin(self.x, self.y) then\n"
            + "      cop.walk_offscreen(\"RIGHT\", 2, 16)\n"
            + "    end\n"
            + "    cop.set_talk_callback(on_talk_80f0)\n"
            + "  end)\n"
            + "  return\n"
            + "end\n\n"
            + "return M\n";

    ParsedModule mod = LuaParser.parse("bank_84/synthetic.lua", src);
    assertEquals(2, mod.blockHeaders().size());
    assertEquals("sc.bank84.e8000", mod.blockHeaders().get(0).symbol());
    assertEquals("sc.bank84.e80a8", mod.blockHeaders().get(1).symbol());
    assertEquals(6, mod.statements().size());
    assertTrue(mod.statements().get(5) instanceof ReturnStmt);
  }

  @Test
  public void parsesExistingReadableCorpusIfPresent() throws IOException {
    Path dir = Paths.get("/tmp/luascript-verify/out-readable");
    if (!Files.isDirectory(dir)) {
      return;
    }
    int parsed = 0;
    try (Stream<Path> walk = Files.walk(dir)) {
      List<Path> files = new ArrayList<Path>();
      walk.forEach(
          p -> {
            if (Files.isRegularFile(p) && p.toString().endsWith(".lua")) {
              files.add(p);
            }
          });
      for (Path f : files) {
        String text = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        ParsedModule mod = LuaParser.parse(dir.relativize(f).toString(), text);
        assertFalse("empty module: " + f, mod.statements().isEmpty());
        parsed++;
      }
    }
    assertTrue("expected readable lua files when directory exists", parsed > 0);
  }
}
