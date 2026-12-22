package sozo.sozosprite;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonParser;
import sozo.sozosprite.aseprite.AsepriteCodec;
import sozo.sozosprite.cli.SozoSpriteCli;
import sozo.sozosprite.compile.LuaSpriteStubExporter;
import sozo.sozosprite.compile.OamTiler;
import sozo.sozosprite.compile.SpriteBudgetAnalyzer;
import sozo.sozosprite.compile.VramAtlasPacker;
import sozo.sozosprite.ir.SpriteBudgetReport;
import sozo.sozosprite.ir.SpriteGeometry.Anchor;
import sozo.sozosprite.ir.SpriteGeometry.Footprint;
import sozo.sozosprite.ir.SpriteGeometry.Hurtbox;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.sozosprite.ir.SpriteIr;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.AnimStepRef;
import sozo.sozosprite.ir.SpriteIr.SpriteAnimation;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.ir.SpriteIr.SpritePackManifest;
import sozo.sozosprite.ir.SpritePatchIr.SpritePatch;
import sozo.sozosprite.ir.SpritePatchJson;
import sozo.sozosprite.lift.SpriteActorJson;
import sozo.sozosprite.lift.SpriteFrameRenderer;
import sozo.sozosprite.lift.SpriteWorkspaceIo;
import sozo.sozosprite.patch.SozoSpriteDiffer;
import sozo.sozosprite.patch.SozoSpritePatchApplier;
import sozo.sozosprite.patch.SozoSpriteValidator;

/** Standalone end-to-end verification for the game-agnostic SozoSprite core toolchain. */
public final class SozoSpriteCoreTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static ActorSprite sampleActor(String slug, int paletteRow) {
    Anchor anchor = new Anchor(16, 16, 16, 16);
    Footprint footprint = new Footprint(-8, -16, 16, 16);
    Hurtbox hurtbox = new Hurtbox(-8, -16, 16, 16);
    Piece p0 = new Piece(16, 0, -8, -8, -16, -16, 0, paletteRow, 2, false, false);
    Piece p1 = new Piece(16, 0, -8, -8, -16, -16, 2, paletteRow, 2, false, false);
    SpriteFrame f0 =
        new SpriteFrame(
            "f000",
            "frames/f000.png",
            null,
            anchor,
            footprint,
            hurtbox,
            false,
            "manual",
            paletteRow,
            2,
            List.of(p0));
    SpriteFrame f1 =
        new SpriteFrame(
            "f001",
            "frames/f001.png",
            null,
            anchor,
            footprint,
            hurtbox,
            false,
            "manual",
            paletteRow,
            2,
            List.of(p1));
    Map<String, SpriteFrame> frames = new LinkedHashMap<>();
    frames.put("f000", f0);
    frames.put("f001", f1);
    List<SpriteAnimation> anims =
        List.of(
            new SpriteAnimation("idle_down", 0, List.of(new AnimStepRef("f000", 8))),
            new SpriteAnimation(
                "walk_down", 1, List.of(new AnimStepRef("f000", 6), new AnimStepRef("f001", 6))));
    return new ActorSprite(
        slug,
        "SPR_HERO",
        "pack_00",
        "sprite.000000",
        SpriteIr.VRAM_STATIC_PACK,
        32,
        32,
        16,
        24,
        Map.of("default", paletteRow),
        anims,
        frames,
        List.of(),
        List.of());
  }

  private static byte[] sampleCanvasPixels(int row, byte colorOffset) {
    byte[] px = new byte[32 * 32];
    for (int y = 8; y < 24; y++) {
      for (int x = 8; x < 24; x++) {
        int c = 1 + ((x + y + colorOffset) % 14);
        px[y * 32 + x] = (byte) (row * 16 + c);
      }
    }
    return px;
  }

  private static Path writeSampleWorkspace(Path root, ActorSprite actor, byte colorOffset)
      throws Exception {
    Path actorDir = root.resolve(SpriteWorkspaceIo.ACTORS_DIR).resolve(actor.slug());
    Path framesDir = actorDir.resolve(SpriteWorkspaceIo.FRAMES_DIR);
    Files.createDirectories(framesDir);
    byte[] plte = SpriteFrameRenderer.greyPreviewPalette();
    for (SpriteFrame f : actor.frames().values()) {
      byte[] px =
          sampleCanvasPixels(
              f.defaultPaletteRow(),
              (byte) (colorOffset + ("f001".equals(f.id()) ? 3 : 0)));
      byte[] png = IndexedPng.encode(actor.canvasWidth(), actor.canvasHeight(), 8, px, plte);
      Files.write(actorDir.resolve(f.imagePath()), png);
    }
    SpriteActorJson.writeActor(actorDir.resolve(SpriteWorkspaceIo.ACTOR_FILE), actor);
    SpritePackManifest pack =
        new SpritePackManifest(
            actor.packId(),
            actor.spriteSetId(),
            "sprite_atom_00",
            actor.vramMode(),
            0x8000,
            "none",
            List.of("obj_sheet_00"),
            List.of(),
            List.of(actor.slug()));
    SpriteActorJson.writePack(
        root.resolve(SpriteWorkspaceIo.PACKS_DIR).resolve(actor.packId() + ".pack.json"), pack);
    return actorDir;
  }

  @Test
  public void oamTilerAndVramAtlasPackerRoundTrip() {
    byte[] px = sampleCanvasPixels(0, (byte) 0);
    byte[] rowZero = new byte[px.length];
    for (int i = 0; i < px.length; i++) {
      rowZero[i] = (byte) (px[i] & 0x0F);
    }
    Anchor anchor = new Anchor(16, 16, 16, 16);
    List<OamTiler.Tile> tiles = OamTiler.tile(32, 32, 16, 24, rowZero, 2, 2, anchor);
    assertFalse(tiles.isEmpty());

    Map<String, List<OamTiler.Tile>> frameTiles = new LinkedHashMap<>();
    frameTiles.put("f000", tiles);
    frameTiles.put("f001", tiles);
    VramAtlasPacker.Atlas atlas = VramAtlasPacker.packStatic(frameTiles);
    assertEquals(2, atlas.frames().size());
    assertTrue(atlas.tilesUsed() > 0 && atlas.tilesUsed() <= SpriteIr.STATIC_OBJ_TILE_BUDGET);
    assertEquals(atlas.frames().get("f000"), atlas.frames().get("f001"));
  }

  @Test
  public void asepriteExportImportAndCodecRoundTrip() throws Exception {
    Path tempDir = tmp.newFolder("ase").toPath();
    ActorSprite actor = sampleActor("hero", 2);
    Path actorDir = writeSampleWorkspace(tempDir, actor, (byte) 0);
    Path asePath = tempDir.resolve("hero.aseprite");

    SpriteWorkspaceIo.exportAseprite(actorDir, asePath);
    assertTrue(Files.size(asePath) > 128);

    AsepriteCodec.AsepriteDocument doc = AsepriteCodec.decode(Files.readAllBytes(asePath));
    assertEquals(32, doc.width());
    assertEquals(32, doc.height());
    assertEquals(2, doc.tags().size());
    byte[] reencoded = AsepriteCodec.encode(doc);
    assertArrayEquals(Files.readAllBytes(asePath), reencoded);

    ActorSprite reimported = SpriteWorkspaceIo.importAseprite(asePath, actorDir);
    assertEquals(actor.slug(), reimported.slug());
    assertEquals(actor.frames().size(), reimported.frames().size());
    assertEquals(actor.animations().size(), reimported.animations().size());
  }

  @Test
  public void diffApplyValidateBudgetAndCliWorkflow() throws Exception {
    Path tempDir = tmp.newFolder("cli").toPath();
    Path baseRoot = tempDir.resolve("base");
    Path editedRoot = tempDir.resolve("edited");

    ActorSprite base = sampleActor("hero", 2);
    writeSampleWorkspace(baseRoot, base, (byte) 0);

    ActorSprite edited = sampleActor("hero", 4);
    writeSampleWorkspace(editedRoot, edited, (byte) 2);

    SpritePatch patch =
        SozoSpriteDiffer.diff(base, edited, Set.of("f000"), Map.of(), Map.of());
    SozoSpriteValidator.validate(patch);
    String json = JsonCanonical.format(SpritePatchJson.encode(patch));
    SpritePatch decoded = SpritePatchJson.decode(JsonParser.parseObject(json));
    assertEquals(patch, decoded);

    ActorSprite applied = SozoSpritePatchApplier.apply(base, decoded);
    assertEquals(4, applied.frames().get("f000").defaultPaletteRow());

    SpriteBudgetReport budget = SpriteBudgetAnalyzer.analyze(base);
    assertTrue(budget.fitsHardware());
    assertEquals(1, budget.maxOamPiecesPerFrame());

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    assertEquals(
        0, SozoSpriteCli.run(new String[] {"help"}, new PrintStream(out), new PrintStream(err)));
    assertTrue(out.toString(StandardCharsets.UTF_8).contains("sozosprite"));

    out.reset();
    assertEquals(
        0,
        SozoSpriteCli.run(
            new String[] {"budget", "--sprites", baseRoot.toString(), "--actor", "hero", "--json"},
            new PrintStream(out),
            new PrintStream(err)));
    assertTrue(out.toString(StandardCharsets.UTF_8).contains("\"fits_hardware\""));

    Path patchPath = tempDir.resolve("hero.sprite.patch.json");
    assertEquals(
        0,
        SozoSpriteCli.run(
            new String[] {
              "diff",
              "--base",
              baseRoot.toString(),
              "--edited",
              editedRoot.toString(),
              "--actor",
              "hero",
              "--out",
              patchPath.toString()
            },
            new PrintStream(out),
            new PrintStream(err)));
    assertTrue(Files.isRegularFile(patchPath));

    Path previewPng = tempDir.resolve("preview.png");
    assertEquals(
        0,
        SozoSpriteCli.run(
            new String[] {
              "preview",
              "--sprites",
              baseRoot.toString(),
              "--actor",
              "hero",
              "--palette-xor",
              "all",
              "--out",
              previewPng.toString()
            },
            new PrintStream(out),
            new PrintStream(err)));
    assertTrue(Files.size(previewPng) > 100);

    Path luaStubs = tempDir.resolve("sprites.lua");
    LuaSpriteStubExporter.export(baseRoot, luaStubs);
    assertTrue(Files.readString(luaStubs).contains("SPR_HERO"));
  }
}
