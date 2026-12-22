package sozo.luascript;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.luascript.names.NamesMap;
import sozo.luascript.names.NamesMap.Section;

/** Unit tests for {@link NamesMap} using synthetic JSON fixtures only. */
public final class NamesMapTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void emptyMapReturnsNulls() {
    NamesMap map = NamesMap.empty();
    assertTrue(map.isEmpty());
    for (Section section : Section.values()) {
      assertEquals(0, map.size(section));
      assertNull(map.name(section, "missing"));
      assertNull(map.key(section, "missing"));
    }
    assertNull(map.blockName("sc.bank00.e0001"));
    assertNull(map.blockSymbol("AlphaNpc"));
    assertNull(map.flagName(0x10));
    assertNull(map.flagId("EVENT_ALPHA"));
    assertNull(map.flags10BitName(0x1000));
    assertNull(map.flags10BitMask("FLAG_A"));
    assertNull(map.velName(0x01));
    assertNull(map.velIndex("+1"));
  }

  @Test
  public void loadsAllSectionsBidirectionally() throws IOException {
    String json =
        "{\n"
            + "  \"schema_version\": 2,\n"
            + "  \"game\": \"synthetic\",\n"
            + "  \"flags\": { \"0x0A\": \"EVENT_ALPHA\", \"0x105\": \"EVENT_BETA\" },\n"
            + "  \"flags10_bits\": { \"0x1000\": \"BIT_ALPHA\", \"0x0002\": \"BIT_BETA\" },\n"
            + "  \"entities\": { \"sc.bank01.e1000\": \"RoomA_ActorOne\" },\n"
            + "  \"procs\": { \"sc.bank01.p2000\": \"RoomA_HelperProc\" },\n"
            + "  \"aux\": { \"sc.bank01.a3000\": \"RoomA_AuxEffect\" },\n"
            + "  \"functions\": { \"sc.bank01.p2000::@l2010\": \"helper_fn\" },\n"
            + "  \"maps\": { \"0x01\": \"MAP_ONE\" },\n"
            + "  \"items\": { \"0x02\": \"ITEM_ONE\" },\n"
            + "  \"sfx\": { \"0x03\": \"SFX_ONE\" },\n"
            + "  \"bgm\": { \"0x04\": \"BGM_ONE\" },\n"
            + "  \"sprites\": { \"0x850000\": \"SPRITE_ONE\" },\n"
            + "  \"bosses\": { \"0x00\": \"BOSS_ONE\" },\n"
            + "  \"vel\": { \"0x00\": \"0\", \"0x01\": \"+1\", \"0x15\": \"ARC_UP\" }\n"
            + "}\n";
    NamesMap map = NamesMap.load(writeJson("full.json", json));
    assertFalse(map.isEmpty());

    assertEquals("EVENT_ALPHA", map.name(Section.FLAGS, "0x0A"));
    assertEquals("0x0A", map.key(Section.FLAGS, "EVENT_ALPHA"));
    assertEquals("EVENT_ALPHA", map.flagName(0x0A));
    assertEquals(Integer.valueOf(0x0A), map.flagId("EVENT_ALPHA"));
    assertEquals("EVENT_BETA", map.flagName(0x105));
    assertEquals(Integer.valueOf(0x105), map.flagId("EVENT_BETA"));

    assertEquals("BIT_ALPHA", map.flags10BitName(0x1000));
    assertEquals(Integer.valueOf(0x1000), map.flags10BitMask("BIT_ALPHA"));
    assertEquals("BIT_BETA", map.flags10BitName(0x0002));
    assertEquals(Integer.valueOf(0x0002), map.flags10BitMask("BIT_BETA"));

    assertEquals("RoomA_ActorOne", map.blockName("sc.bank01.e1000"));
    assertEquals("sc.bank01.e1000", map.blockSymbol("RoomA_ActorOne"));
    assertEquals("RoomA_HelperProc", map.blockName("sc.bank01.p2000"));
    assertEquals("sc.bank01.p2000", map.blockSymbol("RoomA_HelperProc"));
    assertEquals("RoomA_AuxEffect", map.blockName("sc.bank01.a3000"));
    assertEquals("sc.bank01.a3000", map.blockSymbol("RoomA_AuxEffect"));

    assertEquals("helper_fn", map.name(Section.FUNCTIONS, "sc.bank01.p2000::@l2010"));
    assertEquals("MAP_ONE", map.name(Section.MAPS, "0x01"));
    assertEquals("ITEM_ONE", map.name(Section.ITEMS, "0x02"));
    assertEquals("SFX_ONE", map.name(Section.SFX, "0x03"));
    assertEquals("BGM_ONE", map.name(Section.BGM, "0x04"));
    assertEquals("SPRITE_ONE", map.name(Section.SPRITES, "0x850000"));
    assertEquals("BOSS_ONE", map.name(Section.BOSSES, "0x00"));

    assertEquals("0", map.velName(0x00));
    assertEquals(Integer.valueOf(0x00), map.velIndex("0"));
    assertEquals("+1", map.velName(0x01));
    assertEquals(Integer.valueOf(0x01), map.velIndex("+1"));
    assertEquals("ARC_UP", map.velName(0x15));
    assertEquals(Integer.valueOf(0x15), map.velIndex("ARC_UP"));

    assertEquals(1, map.entries(Section.MAPS).size());
    assertNull(map.name(Section.MAPS, "0x99"));
    assertNull(map.key(Section.MAPS, "MAP_MISSING"));
  }

  @Test
  public void toleratesMissingAndNullSections() throws IOException {
    String json = "{ \"flags\": { \"0x01\": \"ONLY_FLAG\" }, \"maps\": null }";
    NamesMap map = NamesMap.load(writeJson("partial.json", json));
    assertEquals("ONLY_FLAG", map.flagName(1));
    assertEquals(0, map.size(Section.MAPS));
    assertEquals(0, map.size(Section.ENTITIES));
    assertEquals(0, map.size(Section.VEL));
    assertNull(map.blockName("sc.bank01.e0001"));
  }

  @Test
  public void rejectsDuplicateNamesWithinSection() throws IOException {
    String json = "{ \"items\": { \"0x01\": \"DUP_NAME\", \"0x02\": \"DUP_NAME\" } }";
    Path file = writeJson("dup.json", json);
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> NamesMap.load(file));
    assertTrue(ex.getMessage().contains("DUP_NAME"));
    assertTrue(ex.getMessage().contains("items"));
  }

  @Test
  public void allowsSameNameAcrossDifferentSections() throws IOException {
    String json =
        "{ \"maps\": { \"0x01\": \"SHARED\" }, \"bgm\": { \"0x02\": \"SHARED\" } }";
    NamesMap map = NamesMap.load(writeJson("cross.json", json));
    assertEquals("0x01", map.key(Section.MAPS, "SHARED"));
    assertEquals("0x02", map.key(Section.BGM, "SHARED"));
  }

  @Test
  public void rejectsDuplicateNumericKeysInFlags() throws IOException {
    String json = "{ \"flags\": { \"0x0a\": \"FLAG_A\", \"0x0A\": \"FLAG_B\" } }";
    Path file = writeJson("dupnum.json", json);
    assertThrows(IllegalArgumentException.class, () -> NamesMap.load(file));
  }

  @Test
  public void rejectsInvalidSectionAndValueTypes() throws IOException {
    Path badSection = writeJson("bad_section.json", "{ \"flags\": [\"a\"] }");
    assertThrows(IllegalArgumentException.class, () -> NamesMap.load(badSection));

    Path badValue = writeJson("bad_value.json", "{ \"flags\": { \"0x01\": 123 } }");
    assertThrows(IllegalArgumentException.class, () -> NamesMap.load(badValue));

    Path emptyValue = writeJson("empty_value.json", "{ \"flags\": { \"0x01\": \"\" } }");
    assertThrows(IllegalArgumentException.class, () -> NamesMap.load(emptyValue));
  }

  @Test
  public void loadsAndValidatesRoleOverrides() throws IOException {
    String json =
        """
        {
          "role_overrides": {
            "sc.bank89.pf68d": {
              "role": "library",
              "module": "fx.ending",
              "refactor_note": "rts helper clearing HDMA buffer"
            },
            "sc.bank8b.ee237": {
              "role": "engine_task",
              "as": "controller",
              "native": "menu_diary_run",
              "touches": ["ui.hud", "ppu.vram"]
            }
          }
        }
        """;
    NamesMap map = NamesMap.load(writeJson("overrides.json", json));
    assertFalse(map.isEmpty());
    assertEquals(2, map.roleOverrides().size());

    NamesMap.RoleOverride libOv = map.roleOverride("sc.bank89.pf68d");
    assertNotNull(libOv);
    assertEquals("library", libOv.role());
    assertEquals("fx.ending", libOv.module());
    assertNull(libOv.as());
    assertTrue(libOv.touches().isEmpty());

    NamesMap.RoleOverride taskOv = map.roleOverride("sc.bank8b.ee237");
    assertNotNull(taskOv);
    assertEquals("engine_task", taskOv.role());
    assertEquals("controller", taskOv.as());
    assertEquals("menu_diary_run", taskOv.nativeHook());
    assertEquals(java.util.List.of("ui.hud", "ppu.vram"), taskOv.touches());

    assertNull(map.roleOverride("sc.bank84.e0001"));

    Path missingRole =
        writeJson("bad_ov_role.json", "{ \"role_overrides\": { \"sc.bank84.e0001\": {} } }");
    assertThrows(IllegalArgumentException.class, () -> NamesMap.load(missingRole));

    Path badTouches =
        writeJson(
            "bad_ov_touches.json",
            "{ \"role_overrides\": { \"sc.bank84.e0001\": { \"role\": \"library\", \"touches\": [1] } } }");
    assertThrows(IllegalArgumentException.class, () -> NamesMap.load(badTouches));
  }

  private Path writeJson(String name, String content) throws IOException {
    Path file = temp.newFile(name).toPath();
    Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    return file;
  }
}
