package sozo.luascript;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;
import sozo.luascript.compile.LuaParser;
import sozo.luascript.compile.LuaSourceAst;
import sozo.luascript.emit.StructuredLuaEmitter;
import sozo.luascript.names.SnesHardwareRegs;
import sozo.luascript.viewport.CollisionBoundsValidator;
import sozo.luascript.viewport.ViewportContext;
import sozo.plugin.compiler.GenericCfg;

public class StructuredLuaEmitterAndViewportTest {

  @Test
  public void structuresCfgEmitsValidLuaAndReparsesCleanly() {
    GenericCfg.BasicBlock b0 =
        new GenericCfg.BasicBlock(
            0,
            "entry",
            List.of("local x = get_state()"),
            new GenericCfg.Terminator.Switch(
                "x",
                List.of(
                    new GenericCfg.Terminator.SwitchCase("0", 1),
                    new GenericCfg.Terminator.SwitchCase("1", 2)),
                3));
    GenericCfg.BasicBlock b1 =
        new GenericCfg.BasicBlock(
            1, "case0", List.of("on_idle()"), new GenericCfg.Terminator.Jump(4));
    GenericCfg.BasicBlock b2 =
        new GenericCfg.BasicBlock(
            2, "case1", List.of("on_move()"), new GenericCfg.Terminator.Jump(4));
    GenericCfg.BasicBlock b3 =
        new GenericCfg.BasicBlock(
            3, "other", List.of("on_default()"), new GenericCfg.Terminator.Jump(4));
    GenericCfg.BasicBlock b4 =
        new GenericCfg.BasicBlock(
            4, "done", List.of("finish()"), new GenericCfg.Terminator.Return("x"));

    GenericCfg cfg = new GenericCfg("tick_actor", 0, List.of(b0, b1, b2, b3, b4));
    String lua = StructuredLuaEmitter.emitFunction("tick_actor", List.of("self"), cfg);

    assertTrue(lua.contains("function tick_actor(self)"));
    assertTrue(lua.contains("if x == 0 then"));
    assertTrue(lua.contains("elseif x == 1 then"));
    assertTrue(lua.contains("return x"));

    LuaSourceAst.ParsedModule parsed = LuaParser.parse("tick_actor.lua", lua);
    assertEquals(1, parsed.statements().size());
  }

  @Test
  public void viewportContextAndCollisionBoundsValidatorWork() {
    ViewportContext snes = ViewportContext.standard4x3(512, 512);
    assertEquals(256, snes.targetViewWidth());
    assertEquals(224, snes.targetViewHeight());

    ViewportContext wide = ViewportContext.widescreen16x9_400(512, 512);
    assertTrue(wide.targetViewWidth() > snes.targetViewWidth());

    int[] tiles = new int[4 * 4];
    tiles[1 * 4 + 2] = 0x0200; // solid tile at (2, 1)
    CollisionBoundsValidator val =
        CollisionBoundsValidator.fromMetatileLayer(64, 64, 16, tiles, 0x0200);
    assertTrue(val.validateSpawnPoint(8, 8, 4, 4).valid());
    assertFalse(val.validateSpawnPoint(36, 20, 4, 4).valid());
    assertNotNull(SnesHardwareRegs.byAddr(0x2100));
  }
}
