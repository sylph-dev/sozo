package sozo.sozomap;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.kintsugi.json.JsonObject;
import sozo.sozomap.cli.SozoMapCli;
import sozo.sozomap.ir.CollisionType;
import sozo.sozomap.ir.MapPatchIr;
import sozo.sozomap.ir.MapPatchJson;
import sozo.sozomap.ir.MapSceneIr.RoomMap;
import sozo.sozomap.ir.MapSceneIr.SceneMetadata;
import sozo.sozomap.ir.MapSceneIr.TileLayerData;
import sozo.sozomap.ir.MapSceneIr.TilesetAsset;
import sozo.sozomap.ir.MapSymbolIndex;
import sozo.sozomap.ir.Metatile;
import sozo.sozomap.lift.MetatileAtlasRenderer;
import sozo.sozomap.lift.TiledEmitter;
import sozo.sozomap.pack.TiledParser;
import sozo.sozomap.patch.SozoMapDiffer;
import sozo.sozomap.patch.SozoMapPatchApplier;
import sozo.sozomap.patch.SozoMapValidator;
import sozo.sozomap.render.MapRenderer;

public class SozoMapCoreTest {

  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void tiledRoundTripPatchDiffApplyValidateAndRenderPng() throws Exception {
    Path mapsDir = temp.newFolder("maps").toPath();
    List<Metatile> metatiles =
        List.of(
            new Metatile(0x0000, 0x0000, 0x0000, 0x0000, 0), // walkable floor
            new Metatile(0x0001, 0x0001, 0x0001, 0x0001, 1)); // solid wall
    TilesetAsset ts =
        new TilesetAsset("ts_00", "meta.00", "pal.00", List.of("gfx.00"), metatiles);

    MetatileAtlasRenderer.Vram vram = new MetatileAtlasRenderer.Vram();
    byte[] solidPx = new byte[64];
    Arrays.fill(solidPx, (byte) 1);
    vram.setTile(1, solidPx);
    int[] cgram = MetatileAtlasRenderer.emptyCgram();
    cgram[1] = 0x7FFF;
    byte[] atlasPng = MetatileAtlasRenderer.renderPng(metatiles, vram, cgram);
    IndexedPng.Image decodedAtlas = IndexedPng.decode(atlasPng);
    assertEquals(256, decodedAtlas.width());
    assertEquals(256, decodedAtlas.height());

    int[] bg1Cells = new int[16 * 16];
    for (int x = 0; x < 16; x++) {
      bg1Cells[x] = 1;
      bg1Cells[15 * 16 + x] = 1;
    }
    SceneMetadata sceneMeta =
        new SceneMetadata(
            1, 0, "MAP.SAMPLE_ROOM", 0, 0, null, 0, 0, null, null, null, 0, null, List.of(), List.of(), List.of());
    RoomMap baseRoom =
        new RoomMap(
            1,
            "MAP.SAMPLE_ROOM",
            "01_sample_room",
            16,
            16,
            new TileLayerData("BG1", "lay.bg1", "ts_00", 16, 16, bg1Cells),
            null,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            sceneMeta);

    TiledEmitter.writeCollisionTileset(mapsDir);
    TiledEmitter.writeTileset(mapsDir, ts, atlasPng, null);
    Path tmjPath = TiledEmitter.writeRoom(mapsDir, baseRoom, Map.of("ts_00", ts));
    TiledEmitter.writeProjectAndWorld(mapsDir, List.of(baseRoom));

    RoomMap parsed = TiledParser.parseRoom(tmjPath, MapSymbolIndex.empty());
    assertEquals(baseRoom.mapId(), parsed.mapId());
    assertEquals(baseRoom.slug(), parsed.slug());
    assertArrayEquals(bg1Cells, parsed.bg1().cells());

    // Edit one tile -> diff -> JSON round-trip -> apply -> validate -> render PNG
    int[] editedCells = bg1Cells.clone();
    editedCells[5 * 16 + 5] = 1;
    RoomMap editedRoom =
        new RoomMap(
            baseRoom.mapId(),
            baseRoom.symbol(),
            baseRoom.slug(),
            baseRoom.widthTiles(),
            baseRoom.heightTiles(),
            new TileLayerData("BG1", "lay.bg1", "ts_00", 16, 16, editedCells),
            null,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            sceneMeta);

    MapPatchIr.MapPatch patch = SozoMapDiffer.diff(baseRoom, editedRoom);
    JsonObject encoded = MapPatchJson.encode(patch);
    MapPatchIr.MapPatch roundTripped = MapPatchJson.decode(encoded);
    SozoMapPatchApplier.ApplyResult applied =
        SozoMapPatchApplier.apply(baseRoom, roundTripped, MapSymbolIndex.empty());
    assertArrayEquals(editedCells, applied.room().bg1().cells());

    SozoMapValidator.ValidationReport report =
        SozoMapValidator.validateRoom(applied.room(), MapSymbolIndex.empty());
    assertTrue(report.formatSummary(), report.isValid());

    MapRenderer.RenderedImage rendered =
        MapRenderer.renderRoom(
            applied.room(), decodedAtlas, null, ts, MapRenderer.RenderOptions.defaults());
    assertEquals(256, rendered.width());
    assertEquals(256, rendered.height());
    assertTrue(rendered.toPngBytes().length > 64);
    assertEquals("code_01", CollisionType.fromCode(1).id());
  }

  @Test
  public void cliHelpAndVersionExitZero() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    assertEquals(
        0,
        SozoMapCli.run(
            new String[] {"--help"},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)));
    assertTrue(out.toString(StandardCharsets.UTF_8).contains("render"));
    assertEquals(
        0,
        SozoMapCli.run(
            new String[] {"--version"},
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8)));
  }
}
