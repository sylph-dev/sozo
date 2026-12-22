package sozo.sozosprite.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import sozo.kintsugi.codec.palette.PaletteCodec;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonParser;
import sozo.sozosprite.compile.LuaSpriteStubExporter;
import sozo.sozosprite.compile.SpriteBudgetAnalyzer;
import sozo.sozosprite.compile.SpriteWorkspace;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.ir.SpriteIr.SpritePackManifest;
import sozo.sozosprite.ir.SpritePatchIr.AnimationPatch;
import sozo.sozosprite.ir.SpritePatchIr.FramePatch;
import sozo.sozosprite.ir.SpritePatchIr.PaletteColorOverride;
import sozo.sozosprite.ir.SpritePatchIr.SpritePatch;
import sozo.sozosprite.ir.SpritePatchJson;
import sozo.sozosprite.lift.SpriteWorkspaceIo;
import sozo.sozosprite.lift.SpriteFrameRenderer;
import sozo.sozosprite.lift.SpriteFrameRenderer.Canvas;
import sozo.sozosprite.patch.SozoSpriteDiffer;
import sozo.sozosprite.patch.SozoSpritePatchApplier;
import sozo.sozosprite.patch.SozoSpriteValidator;

/** CLI for the same authoring workspace and compiler used by Sozo Studio. */
public final class SozoSpriteCli {
  private static final String USAGE =
      """
      Usage: sozosprite <command> [options]
        diff --base DIR --edited DIR --actor SLUG --out PATCH
             [--palette ID --base-palette JSON --edited-palette JSON]
        check|budget --sprites DIR --actor SLUG [--json]
        preview --sprites DIR --actor SLUG [--patch PATCH ...]
                [--palette-dir DIR | --cgram JSON] [--palette-xor 0..7|all]
                [--frames f1,f2,...] [--scale 1..8] --out PNG
        export-ase --sprites DIR --actor SLUG --out ASE
        import-ase --sprites DIR --actor SLUG --in ASE
        export-lua-stubs --sprites DIR --out LUA
      """;

  private SozoSpriteCli() {}

  public static void main(String[] args) {
    int code = run(args, System.out, System.err);
    if (code != 0) System.exit(code);
  }

  public static int run(String[] args, PrintStream out, PrintStream err) {
    if (args == null || args.length == 0) {
      err.print(USAGE);
      return 2;
    }
    try {
      Options opts = new Options(args);
      switch (args[0]) {
        case "help", "--help", "-h" -> out.print(USAGE);
        case "diff" -> diff(opts, out);
        case "check", "budget" -> {
          opts.allow("--sprites", "--actor", "--json");
          var report = SpriteBudgetAnalyzer.analyze(SpriteWorkspaceIo.loadActor(opts.actor("--sprites")));
          if (opts.has("--json")) {
            out.print(JsonCanonical.format(report.toJson()));
          } else {
            out.print(report.toHumanSummary());
          }
        }
        case "preview" -> preview(opts, out);
        case "export-ase" -> {
          opts.allow("--sprites", "--actor", "--out");
          SpriteWorkspaceIo.exportAseprite(opts.actor("--sprites"), opts.path("--out"));
        }
        case "import-ase" -> {
          opts.allow("--sprites", "--actor", "--in");
          SpriteWorkspaceIo.importAseprite(opts.path("--in"), opts.actor("--sprites"));
        }
        case "export-lua-stubs" -> {
          opts.allow("--sprites", "--out");
          LuaSpriteStubExporter.export(opts.path("--sprites"), opts.path("--out"));
        }
        default -> throw new Usage("Unknown command: " + args[0]);
      }
      return 0;
    } catch (Usage e) {
      err.println(e.getMessage());
      err.print(USAGE);
      return 2;
    } catch (IOException | IllegalArgumentException | IllegalStateException e) {
      err.println("Error: " + e.getMessage());
      return 1;
    }
  }


  private static void preview(Options opts, PrintStream out) throws IOException {
    opts.allow(
        "--sprites",
        "--actor",
        "--kintsugi",
        "--patch",
        "--palette-dir",
        "--cgram",
        "--palette-xor",
        "--frames",
        "--scale",
        "--out");
    if (opts.has("--palette-dir") && opts.has("--cgram")) {
      throw new Usage("Use either --palette-dir or --cgram, not both");
    }
    Path spritesDir = opts.path("--sprites");
    Path actorDir = opts.actor("--sprites");
    Path outPng = opts.path("--out");
    ActorSprite actor = SpriteWorkspaceIo.loadActor(actorDir);

    SpritePackManifest pack = null;
    Path packFile =
        spritesDir.resolve(SpriteWorkspaceIo.PACKS_DIR).resolve(actor.packId() + ".pack.json");
    if (Files.isRegularFile(packFile)) {
      pack = SpriteWorkspaceIo.loadPack(packFile);
    }

    List<PaletteColorOverride> paletteOverrides = new ArrayList<>();
    Map<String, Path> patchImages = new HashMap<>();
    Set<String> forcedRows = new HashSet<>();
    for (Path patchPath : opts.patches) {
      SpritePatch patch = SpritePatchJson.decode(JsonParser.parseObject(patchPath));
      SozoSpriteValidator.validate(patch);
      paletteOverrides.addAll(patch.paletteOverrides());
      if (!actor.spriteSetId().equals(patch.targetSpriteSet())) {
        continue;
      }
      if (patch.targetActor() != null && !patch.targetActor().equals(actor.slug())) {
        continue;
      }
      Path patchDir = patchPath.toAbsolutePath().getParent();
      List<FramePatch> matchingFrames = new ArrayList<>();
      for (FramePatch f : patch.framePatches()) {
        boolean applies =
            "add".equals(f.op())
                ? (patch.targetActor() == null || actor.slug().equals(patch.targetActor()))
                : actor.frames().containsKey(f.frameId());
        if (applies) {
          matchingFrames.add(f);
          if (f.imagePath() != null) {
            patchImages.put(f.frameId(), SpriteWorkspace.input(patchDir, f.imagePath()));
          }
          if (f.paletteRowOverride() != null) {
            forcedRows.add(f.frameId());
          }
        }
      }
      List<AnimationPatch> matchingAnims = new ArrayList<>();
      for (AnimationPatch a : patch.animationPatches()) {
        boolean applies =
            "add".equals(a.op())
                ? (patch.targetActor() == null || actor.slug().equals(patch.targetActor()))
                : actor.animations().stream().anyMatch(anim -> anim.index() == a.animIndex());
        if (applies) {
          matchingAnims.add(a);
        }
      }
      if (!matchingFrames.isEmpty() || !matchingAnims.isEmpty()) {
        SpritePatch subset =
            new SpritePatch(
                patch.targetSpriteSet(),
                actor.slug(),
                patch.scope(),
                null,
                matchingFrames,
                matchingAnims,
                null,
                null);
        actor = SozoSpritePatchApplier.apply(actor, subset);
      }
    }

    Path kintsugiDir =
        opts.has("--kintsugi")
            ? opts.path("--kintsugi")
            : spritesDir.toAbsolutePath().resolveSibling("kintsugi");
    if (!Files.isDirectory(kintsugiDir)) {
      if (opts.has("--kintsugi")) {
        throw new IOException("Kintsugi directory not found: " + kintsugiDir);
      }
      kintsugiDir = null;
    }

    byte[] objPaletteRgb;
    if (opts.has("--cgram")) {
      objPaletteRgb = SpriteFrameRenderer.loadCgramObjPaletteRgb(opts.path("--cgram"));
    } else {
      Path paletteDir =
          opts.has("--palette-dir")
              ? opts.path("--palette-dir")
              : (kintsugiDir != null ? kintsugiDir.resolve("palettes") : null);
      byte[] fallback = SpriteFrameRenderer.readActorFallbackPaletteRgb(actor, actorDir);
      objPaletteRgb =
          SpriteFrameRenderer.loadObjPaletteRgb(paletteDir, pack, paletteOverrides, fallback);
    }

    List<String> requestedFrames = null;
    if (opts.has("--frames")) {
      requestedFrames = new ArrayList<>();
      for (String part : opts.get("--frames").split(",")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          requestedFrames.add(trimmed);
        }
      }
      if (requestedFrames.isEmpty()) {
        throw new Usage("--frames requires at least one frame ID");
      }
    }
    List<String> frameIds = SpriteFrameRenderer.selectPreviewFrames(actor, requestedFrames);

    int[] xorValues = parsePaletteXor(opts.has("--palette-xor") ? opts.get("--palette-xor") : "all");
    int scale =
        opts.has("--scale")
            ? parseIntOption("--scale", opts.get("--scale"), 1, 8)
            : SpriteFrameRenderer.DEFAULT_CONTACT_SHEET_SCALE;

    List<Canvas> baseCanvases = new ArrayList<>(frameIds.size());
    for (String frameId : frameIds) {
      SpriteFrame f = actor.frames().get(frameId);
      Path pngPath = patchImages.get(frameId);
      if (pngPath == null && f.imagePath() != null) {
        pngPath = SpriteWorkspace.input(actorDir, f.imagePath());
      }
      if (pngPath != null) {
        IndexedPng.Image img = IndexedPng.decode(Files.readAllBytes(pngPath));
        Canvas c =
            new Canvas(img.width(), img.height(), actor.originX(), actor.originY(), img.indices());
        if (forcedRows.contains(frameId) || img.bitDepth() <= 4) {
          c = SpriteFrameRenderer.remapPaletteRow(c, f.defaultPaletteRow());
        }
        baseCanvases.add(c);
      } else {
        throw new IOException("No frame PNG available for frame: " + frameId);
      }
    }

    IndexedPng.Image sheet =
        SpriteFrameRenderer.renderPaletteXorContactSheet(
            baseCanvases, frameIds, objPaletteRgb, xorValues, scale);
    Path parent = outPng.toAbsolutePath().normalize().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.write(outPng, IndexedPng.encode(sheet));
    out.println(
        "Wrote "
            + outPng
            + " ("
            + actor.slug()
            + ", "
            + frameIds.size()
            + " frame(s) x "
            + xorValues.length
            + " palette-xor row(s), "
            + sheet.width()
            + "x"
            + sheet.height()
            + " px)");
  }

  private static int[] parsePaletteXor(String raw) {
    String trimmed = raw.trim().toLowerCase(Locale.ROOT);
    if ("all".equals(trimmed)) {
      return new int[] {0, 1, 2, 3, 4, 5, 6, 7};
    }
    int n = parseIntOption("--palette-xor", trimmed, 0, 7);
    return new int[] {n};
  }

  private static int parseIntOption(String flag, String raw, int min, int max) {
    try {
      int value = Integer.parseInt(raw.trim());
      if (value < min || value > max) {
        throw new Usage(flag + " must be in " + min + ".." + max + ", got: " + raw);
      }
      return value;
    } catch (NumberFormatException e) {
      throw new Usage("Invalid integer for " + flag + ": " + raw);
    }
  }

  private static void diff(Options opts, PrintStream out) throws IOException {
    opts.allow(
        "--base",
        "--edited",
        "--actor",
        "--out",
        "--palette",
        "--base-palette",
        "--edited-palette");
    Path baseDir = opts.actor("--base"),
        editedDir = opts.actor("--edited"),
        patchPath = opts.path("--out");
    var base = SpriteWorkspaceIo.loadActor(baseDir);
    var edited = SpriteWorkspaceIo.loadActor(editedDir);
    Set<String> changed = new HashSet<>();
    for (var f : edited.frames().values()) {
      var old = base.frames().get(f.id());
      if (old == null || old.imagePath() == null || f.imagePath() == null) continue;
      byte[] before = Files.readAllBytes(SpriteWorkspace.input(baseDir, old.imagePath()));
      byte[] after = Files.readAllBytes(SpriteWorkspace.input(editedDir, f.imagePath()));
      if (!Arrays.equals(before, after)
          && !Arrays.equals(
              IndexedPng.decode(before).indices(), IndexedPng.decode(after).indices())) {
        changed.add(f.id());
      }
    }
    Map<String, int[]> before = Collections.emptyMap(), after = Collections.emptyMap();
    if (opts.has("--palette") || opts.has("--base-palette") || opts.has("--edited-palette")) {
      String atom = opts.get("--palette");
      before =
          Collections.singletonMap(
              atom, PaletteCodec.fromJson(JsonParser.parseObject(opts.path("--base-palette"))));
      after =
          Collections.singletonMap(
              atom, PaletteCodec.fromJson(JsonParser.parseObject(opts.path("--edited-palette"))));
    }
    var patch = SozoSpriteDiffer.diff(base, edited, changed, before, after);
    Files.createDirectories(patchPath.toAbsolutePath().getParent());
    JsonCanonical.write(patchPath, SpritePatchJson.encode(patch));
    for (var f : patch.framePatches()) {
      if (f.imagePath() != null)
        out.println("Supply your own changed PNG beside the patch at: " + f.imagePath());
    }
    out.println("Wrote " + patchPath);
  }

  private static final class Usage extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    Usage(String message) {
      super(message);
    }
  }

  private static final class Options {
    final Map<String, String> values = new HashMap<>();
    final List<Path> patches = new ArrayList<>();

    Options(String[] args) {
      for (int i = 1; i < args.length; i++) {
        String flag = args[i];
        if (!flag.startsWith("--")) throw new Usage("Expected option: " + flag);
        String value = "true";
        if (!flag.equals("--json")
            && !flag.equals("--aseprite")
            && !flag.equals("--emit-aseprite")) {
          if (++i >= args.length || args[i].startsWith("--"))
            throw new Usage("Missing value for " + flag);
          value = args[i];
        }
        if (flag.equals("--patch")) patches.add(Paths.get(value));
        if (values.put(flag, value) != null && !flag.equals("--patch"))
          throw new Usage("Repeated " + flag);
      }
    }

    void allow(String... flags) {
      for (String flag : values.keySet())
        if (!Arrays.asList(flags).contains(flag)) throw new Usage("Unknown option " + flag);
    }

    boolean has(String flag) {
      return values.containsKey(flag);
    }

    String get(String flag) {
      if (!has(flag)) throw new Usage("Missing " + flag);
      return values.get(flag);
    }

    Path path(String flag) {
      return Paths.get(get(flag));
    }

    Path optional(String flag) {
      return has(flag) ? path(flag) : null;
    }

    Path actor(String flag) throws IOException {
      return SpriteWorkspace.input(path(flag).resolve("actors"), get("--actor"));
    }
  }
}
