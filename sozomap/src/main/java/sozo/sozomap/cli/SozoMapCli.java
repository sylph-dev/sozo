package sozo.sozomap.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.sozomap.ir.MapPatchIr.MapPatch;
import sozo.sozomap.ir.MapPatchJson;
import sozo.sozomap.ir.MapSceneIr.RoomMap;
import sozo.sozomap.ir.MapSceneIr.TileLayerData;
import sozo.sozomap.ir.MapSceneIr.TilesetAsset;
import sozo.sozomap.ir.MapSymbolIndex;
import sozo.sozomap.pack.TiledParser;
import sozo.sozomap.patch.SozoMapDiffer;
import sozo.sozomap.patch.SozoMapPatchApplier;
import sozo.sozomap.patch.SozoMapPatchApplier.ApplyResult;
import sozo.sozomap.patch.SozoMapPatchApplier.ConflictMode;
import sozo.sozomap.patch.SozoMapPatchApplier.PatchConflict;
import sozo.sozomap.patch.SozoMapValidator;
import sozo.sozomap.patch.SozoMapValidator.ValidationIssue;
import sozo.sozomap.patch.SozoMapValidator.ValidationReport;
import sozo.sozomap.render.MapRenderer;
import sozo.sozomap.render.MapRenderer.RenderOptions;

/** Command-line entry point for SozoMap. */
public final class SozoMapCli {
  public static final String VERSION = "0.1.0-SNAPSHOT";

  private SozoMapCli() {}

  public static void main(String[] args) {
    int code = run(args, System.out, System.err);
    if (code != 0) {
      System.exit(code);
    }
  }

  /** Runs a CLI invocation and returns the process exit code (0=ok, 1=error, 2=usage). */
  public static int run(String[] args, PrintStream out, PrintStream err) {
    if (args == null || args.length == 0) {
      printUsage(err);
      return 2;
    }
    String command = args[0];
    try {
      return switch (command) {
        case "diff" -> runDiff(args, out, err);
        case "check" -> runCheck(args, out, err);
        case "render" -> runRender(args, out, err);
        case "help", "-h", "--help" -> {
          printUsage(out);
          yield 0;
        }
        case "version", "-v", "--version" -> {
          out.println("sozomap " + VERSION);
          yield 0;
        }
        default -> {
          err.println("Unknown command: " + command);
          printUsage(err);
          yield 2;
        }
      };
    } catch (UsageException e) {
      err.println("Error: " + e.getMessage());
      if (e.usage != null) {
        err.println(e.usage);
      }
      return 2;
    } catch (IOException | IllegalArgumentException | IllegalStateException e) {
      err.println("Error: " + e.getMessage());
      return 1;
    }
  }


  private static int runDiff(String[] args, PrintStream out, PrintStream err)
      throws IOException, UsageException {
    String usage =
        "Usage: sozomap diff --base <base_maps_dir> --edited <edited_maps_dir>"
            + " --map <id_or_name> --out <patch.json>"
            + " [--names <script_names.json>] [--lua-index <symbol_index.tsv>]"
            + " [--scope local|shared]";
    Path baseDir = null;
    Path editedDir = null;
    String mapToken = null;
    Path outPatch = null;
    Path namesPath = null;
    Path luaIndexPath = null;
    String scope = "local";
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--base" -> baseDir = Paths.get(nextArg(args, ++i, a, usage));
        case "--edited" -> editedDir = Paths.get(nextArg(args, ++i, a, usage));
        case "--map" -> mapToken = nextArg(args, ++i, a, usage);
        case "--out" -> outPatch = Paths.get(nextArg(args, ++i, a, usage));
        case "--names" -> namesPath = Paths.get(nextArg(args, ++i, a, usage));
        case "--lua-index" -> luaIndexPath = Paths.get(nextArg(args, ++i, a, usage));
        case "--scope" -> scope = nextArg(args, ++i, a, usage).trim().toLowerCase(Locale.ROOT);
        case "-h", "--help" -> {
          out.println(usage);
          return 0;
        }
        default -> throw new UsageException("Unknown option: " + a, usage);
      }
    }
    if (baseDir == null || editedDir == null || mapToken == null || outPatch == null) {
      throw new UsageException(
          "Missing required --base, --edited, --map, or --out option.", usage);
    }
    if (!"local".equals(scope) && !"shared".equals(scope)) {
      throw new UsageException("--scope must be 'local' or 'shared', got: " + scope, usage);
    }

    MapSymbolIndex symbols = MapSymbolIndex.load(namesPath, null, luaIndexPath);
    int mapId = symbols.resolveMapId(mapToken);
    Path baseRoomDir = findRoomDir(baseDir, mapId, symbols);
    Path editedRoomDir = findRoomDir(editedDir, mapId, symbols);
    if (baseRoomDir == null) {
      err.printf(Locale.ROOT, "Error: map 0x%02X not found under %s%n", mapId, baseDir);
      return 1;
    }
    if (editedRoomDir == null) {
      err.printf(Locale.ROOT, "Error: map 0x%02X not found under %s%n", mapId, editedDir);
      return 1;
    }

    RoomMap baseRoom = TiledParser.parseRoom(baseRoomDir, symbols);
    RoomMap editedRoom = TiledParser.parseRoom(editedRoomDir, symbols);
    TilesetAsset baseBg1 = loadLayerTileset(baseDir, baseRoom.bg1(), null);
    TilesetAsset editedBg1 = loadLayerTileset(editedDir, editedRoom.bg1(), null);
    TilesetAsset baseBg2 = loadLayerTileset(baseDir, baseRoom.bg2(), null);
    TilesetAsset editedBg2 = loadLayerTileset(editedDir, editedRoom.bg2(), null);

    MapPatch patch =
        SozoMapDiffer.diff(baseRoom, editedRoom, baseBg1, editedBg1, baseBg2, editedBg2, scope);
    JsonCanonical.write(outPatch, MapPatchJson.encode(patch));

    out.printf(
        Locale.ROOT,
        "Diffed map 0x%02X (%s, scope=%s): bg1=%d cells/%d rects, bg2=%d cells/%d rects,"
            + " collisions=%d, warps=%d, pans=%d, entities=%d, chests=%d, swaps=%d%s -> %s%n",
        mapId,
        patch.targetMap(),
        patch.scope(),
        patch.bg1Cells().size(),
        patch.bg1Rects().size(),
        patch.bg2Cells().size(),
        patch.bg2Rects().size(),
        patch.metatileCollisions().size(),
        patch.warps().size(),
        patch.cameraPans().size(),
        patch.entities().size(),
        patch.chests().size(),
        patch.tileSwaps().size(),
        patch.isEmpty() ? " (empty)" : "",
        outPatch);
    return 0;
  }

  private static int runCheck(String[] args, PrintStream out, PrintStream err)
      throws IOException, UsageException {
    String usage =
        "Usage: sozomap check --maps <maps_dir> [--patch <patch.json>...] [--patches <dir>...]"
            + " [--names <script_names.json>] [--lua-index <symbol_index.tsv>]"
            + " [--kintsugi <dir>] [--target snes2m|snes4m|kgb]"
            + " [--reachability] [--room <slug|hex_id|symbol|all>]";
    Path mapsDir = null;
    Path namesPath = null;
    Path luaIndexPath = null;
    Path kintsugiDir = null;
    String target = "snes2m";
    boolean reachability = false;
    String roomFilter = null;
    List<Path> patchPaths = new ArrayList<>();
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--maps", "--ir" -> mapsDir = Paths.get(nextArg(args, ++i, a, usage));
        case "--patch" -> patchPaths.add(Paths.get(nextArg(args, ++i, a, usage)));
        case "--patches" -> collectPatchPaths(Paths.get(nextArg(args, ++i, a, usage)), patchPaths);
        case "--names" -> namesPath = Paths.get(nextArg(args, ++i, a, usage));
        case "--lua-index" -> luaIndexPath = Paths.get(nextArg(args, ++i, a, usage));
        case "--kintsugi" -> kintsugiDir = Paths.get(nextArg(args, ++i, a, usage));
        case "--target" -> target = nextArg(args, ++i, a, usage).trim().toLowerCase(Locale.ROOT);
        case "--reachability" -> reachability = true;
        case "--room" -> roomFilter = nextArg(args, ++i, a, usage).trim();
        case "-h", "--help" -> {
          out.println(usage);
          return 0;
        }
        default -> throw new UsageException("Unknown option: " + a, usage);
      }
    }
    if (mapsDir == null) {
      throw new UsageException("Missing required --maps option.", usage);
    }
    if (!"snes2m".equals(target) && !"snes4m".equals(target) && !"kgb".equals(target)) {
      throw new UsageException("--target must be snes2m|snes4m|kgb, got: " + target, usage);
    }
    boolean snes2MiB = "snes2m".equals(target);

    MapSymbolIndex symbols = MapSymbolIndex.load(namesPath, kintsugiDir, luaIndexPath);
    Map<String, TilesetAsset> tilesetCache = new HashMap<>();
    Map<Integer, RoomMap> roomsById = new TreeMap<>();
    Map<Integer, TilesetAsset> bg1TsById = new HashMap<>();

    int totalErrors = 0;
    int totalWarnings = 0;

    Path roomsRoot = mapsDir.resolve("rooms");
    if (!Files.isDirectory(roomsRoot)) {
      err.println("Error: rooms directory not found: " + roomsRoot);
      return 1;
    }
    List<Path> roomDirs = listSubdirsSorted(roomsRoot);
    for (Path roomDir : roomDirs) {
      if (!Files.isRegularFile(roomDir.resolve("map.tmj"))
          || !Files.isRegularFile(roomDir.resolve("scene.sozo.json"))) {
        continue;
      }
      RoomMap room = TiledParser.parseRoom(roomDir, symbols);
      roomsById.put(Integer.valueOf(room.mapId()), room);
      TilesetAsset bg1Ts = loadLayerTileset(mapsDir, room.bg1(), tilesetCache);
      TilesetAsset bg2Ts = loadLayerTileset(mapsDir, room.bg2(), tilesetCache);
      if (bg1Ts != null) {
        bg1TsById.put(Integer.valueOf(room.mapId()), bg1Ts);
      }
      ValidationReport report = SozoMapValidator.validateRoom(room, bg1Ts, bg2Ts, symbols);
      if (!report.issues().isEmpty()) {
        printIssues(room.slug(), report, out, err);
        totalErrors += report.errors().size();
        totalWarnings += report.warnings().size();
      }
    }

    Map<Integer, List<NamedPatch>> validPatchesByMap = new LinkedHashMap<>();
    Map<Integer, RoomMap> runningRoomsById = new HashMap<>(roomsById);
    for (Path patchPath : patchPaths) {
      String label = patchPath.toString();
      MapPatch patch;
      try {
        patch = MapPatchJson.decode(JsonParser.parseObject(patchPath));
      } catch (IOException | IllegalArgumentException e) {
        err.println(label + ": [ERROR] PARSE: " + e.getMessage());
        totalErrors++;
        continue;
      }
      Integer resolvedMapId = resolveRoomId(patch.targetMap(), roomsById, symbols);
      RoomMap baseRoom = resolvedMapId != null ? runningRoomsById.get(resolvedMapId) : null;
      ValidationReport report =
          SozoMapValidator.validatePatch(patch, baseRoom, symbols, snes2MiB);
      if (!report.issues().isEmpty()) {
        printIssues(label, report, out, err);
        totalErrors += report.errors().size();
        totalWarnings += report.warnings().size();
      }
      if (report.isValid() && resolvedMapId != null && baseRoom != null) {
        validPatchesByMap
            .computeIfAbsent(resolvedMapId, k -> new ArrayList<>())
            .add(new NamedPatch(label, patch));
        if (!patch.layoutOps().isEmpty() || !patch.markers().isEmpty()) {
          runningRoomsById.put(
              resolvedMapId, SozoMapPatchApplier.apply(baseRoom, patch, symbols).room());
        }
      }
    }

    Map<Integer, RoomMap> effectiveRoomsById = new TreeMap<>(roomsById);
    Map<Integer, TilesetAsset> effectiveBg1TsById = new HashMap<>(bg1TsById);
    Set<Integer> patchedMapIds = new HashSet<>();

    for (Map.Entry<Integer, List<NamedPatch>> entry : validPatchesByMap.entrySet()) {
      RoomMap baseRoom = roomsById.get(entry.getKey());
      List<NamedPatch> named = entry.getValue();
      List<MapPatch> patches = new ArrayList<>(named.size());
      for (NamedPatch np : named) {
        patches.add(np.patch());
      }
      try {
        ApplyResult applied =
            SozoMapPatchApplier.apply(baseRoom, patches, symbols, ConflictMode.LAST_WINS);
        for (PatchConflict c : applied.conflicts()) {
          String a = named.get(c.patchIndexA()).label();
          String b = named.get(c.patchIndexB()).label();
          err.printf(
              Locale.ROOT,
              "%s: [ERROR] PATCH_CONFLICT (%s vs %s): %s%n",
              baseRoom.slug(),
              a,
              b,
              c.message());
          totalErrors++;
        }
        TilesetAsset bg1Ts = loadLayerTileset(mapsDir, applied.room().bg1(), tilesetCache);
        TilesetAsset bg2Ts = loadLayerTileset(mapsDir, applied.room().bg2(), tilesetCache);
        if (bg1Ts != null) {
          bg1Ts =
              SozoMapPatchApplier.applyMetatileCollisions(bg1Ts, "BG1", applied.metatileCollisions());
        }
        if (bg2Ts != null) {
          bg2Ts =
              SozoMapPatchApplier.applyMetatileCollisions(bg2Ts, "BG2", applied.metatileCollisions());
        }
        effectiveRoomsById.put(entry.getKey(), applied.room());
        if (bg1Ts != null) {
          effectiveBg1TsById.put(entry.getKey(), bg1Ts);
        }
        patchedMapIds.add(entry.getKey());
        ValidationReport post =
            SozoMapValidator.validateRoom(applied.room(), bg1Ts, bg2Ts, symbols);
        if (!post.issues().isEmpty()) {
          printIssues(baseRoom.slug() + " (patched)", post, out, err);
          totalErrors += post.errors().size();
          totalWarnings += post.warnings().size();
        }
      } catch (IllegalArgumentException | IllegalStateException e) {
        err.printf(
            Locale.ROOT, "%s: [ERROR] PATCH_APPLY: %s%n", baseRoom.slug(), e.getMessage());
        totalErrors++;
      }
    }

    if (reachability) {
      List<Integer> reachTargets = new ArrayList<>();
      if (roomFilter != null) {
        if ("all".equalsIgnoreCase(roomFilter) || "*".equals(roomFilter)) {
          reachTargets.addAll(effectiveRoomsById.keySet());
        } else {
          Integer targetId = resolveRoomId(roomFilter, effectiveRoomsById, symbols);
          if (targetId == null || !effectiveRoomsById.containsKey(targetId)) {
            err.println("Error: room '" + roomFilter + "' not found under " + mapsDir);
            return 1;
          }
          reachTargets.add(targetId);
        }
      } else {
        for (Map.Entry<Integer, RoomMap> e : effectiveRoomsById.entrySet()) {
          if (!e.getValue().markers().isEmpty() || patchedMapIds.contains(e.getKey())) {
            reachTargets.add(e.getKey());
          }
        }
      }
      for (Integer mapId : reachTargets) {
        RoomMap room = effectiveRoomsById.get(mapId);
        TilesetAsset bg1Ts = effectiveBg1TsById.get(mapId);
        List<ValidationIssue> reachIssues = SozoMapValidator.checkReachability(room, bg1Ts);
        if (!reachIssues.isEmpty()) {
          ValidationReport reachReport = new ValidationReport(reachIssues);
          printIssues(room.slug() + " (reachability)", reachReport, out, err);
          totalErrors += reachReport.errors().size();
          totalWarnings += reachReport.warnings().size();
        }
      }
    }

    out.printf(
        Locale.ROOT,
        "Check %s (target=%s): rooms=%d, patches=%d, errors=%d, warnings=%d%n",
        totalErrors == 0 ? "PASSED" : "FAILED",
        target,
        roomsById.size(),
        patchPaths.size(),
        totalErrors,
        totalWarnings);
    return totalErrors == 0 ? 0 : 1;
  }



  private static int runRender(String[] args, PrintStream out, PrintStream err)
      throws IOException, UsageException {
    String usage =
        "Usage: sozomap render --ir <maps_dir> --room <slug|hex_id|symbol>"
            + " [--patches <dir_or_file>...] [--markers] [--collision] [--grid]"
            + " [--scale <1..4>] [--names <script_names.json>] [--lua-index <symbol_index.tsv>]"
            + " --out <png>";
    Path mapsDir = null;
    String roomToken = null;
    Path outPng = null;
    Path namesPath = null;
    Path luaIndexPath = null;
    boolean markers = false;
    boolean collision = false;
    boolean grid = false;
    int scale = 1;
    List<Path> patchPaths = new ArrayList<>();
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--ir", "--maps" -> mapsDir = Paths.get(nextArg(args, ++i, a, usage));
        case "--room" -> roomToken = nextArg(args, ++i, a, usage).trim();
        case "--patches" -> collectPatchPaths(Paths.get(nextArg(args, ++i, a, usage)), patchPaths);
        case "--patch" -> patchPaths.add(Paths.get(nextArg(args, ++i, a, usage)));
        case "--markers" -> markers = true;
        case "--collision" -> collision = true;
        case "--grid" -> grid = true;
        case "--scale" -> {
          String raw = nextArg(args, ++i, a, usage).trim();
          try {
            scale = Integer.parseInt(raw);
          } catch (NumberFormatException e) {
            throw new UsageException("--scale must be an integer 1..4, got: " + raw, usage);
          }
          if (scale < 1 || scale > 4) {
            throw new UsageException("--scale must be in [1..4], got: " + scale, usage);
          }
        }
        case "--names" -> namesPath = Paths.get(nextArg(args, ++i, a, usage));
        case "--lua-index" -> luaIndexPath = Paths.get(nextArg(args, ++i, a, usage));
        case "--out" -> outPng = Paths.get(nextArg(args, ++i, a, usage));
        case "-h", "--help" -> {
          out.println(usage);
          return 0;
        }
        default -> throw new UsageException("Unknown option: " + a, usage);
      }
    }
    if (mapsDir == null || roomToken == null || outPng == null) {
      throw new UsageException("Missing required --ir, --room, or --out option.", usage);
    }

    MapSymbolIndex symbols = MapSymbolIndex.load(namesPath, null, luaIndexPath);
    Path roomDir = findRoomDirByToken(mapsDir, roomToken, symbols);
    if (roomDir == null) {
      err.println("Error: room '" + roomToken + "' not found under " + mapsDir);
      return 1;
    }

    RoomMap room = TiledParser.parseRoom(roomDir, symbols);
    List<MapPatch> matchingPatches = new ArrayList<>();
    for (Path patchPath : patchPaths) {
      MapPatch patch = MapPatchJson.decode(JsonParser.parseObject(patchPath));
      if (matchesRoom(patch.targetMap(), room, symbols)) {
        matchingPatches.add(patch);
      }
    }

    TilesetAsset bg1Ts = loadLayerTileset(mapsDir, room.bg1(), null);
    RoomMap effectiveRoom = room;
    if (!matchingPatches.isEmpty()) {
      ApplyResult applied =
          SozoMapPatchApplier.apply(room, matchingPatches, symbols, ConflictMode.LAST_WINS);
      effectiveRoom = applied.room();
      if (bg1Ts != null && !applied.metatileCollisions().isEmpty()) {
        bg1Ts =
            SozoMapPatchApplier.applyMetatileCollisions(bg1Ts, "BG1", applied.metatileCollisions());
      }
    }

    RenderOptions opts = new RenderOptions(markers, collision, grid, scale);
    MapRenderer.RenderedImage rendered =
        MapRenderer.renderImageFromWorkspace(mapsDir, effectiveRoom, bg1Ts, opts);
    if (outPng.getParent() != null) {
      Files.createDirectories(outPng.getParent());
    }
    Files.write(outPng, rendered.toPngBytes());

    out.printf(
        Locale.ROOT,
        "Rendered %s (%dx%d, scale=%d, patches=%d) -> %s%n",
        effectiveRoom.slug(),
        rendered.width(),
        rendered.height(),
        scale,
        matchingPatches.size(),
        outPng);
    return 0;
  }


  private static Path findRoomDir(Path mapsDir, int mapId, MapSymbolIndex symbols)
      throws IOException {
    Path roomsRoot = mapsDir.resolve("rooms");
    if (!Files.isDirectory(roomsRoot)) {
      return null;
    }
    Path direct = roomsRoot.resolve(symbols.mapSlug(mapId));
    if (Files.isRegularFile(direct.resolve("scene.sozo.json"))
        && Files.isRegularFile(direct.resolve("map.tmj"))) {
      return direct;
    }
    for (Path dir : listSubdirsSorted(roomsRoot)) {
      Path sceneFile = dir.resolve("scene.sozo.json");
      if (Files.isRegularFile(sceneFile) && Files.isRegularFile(dir.resolve("map.tmj"))) {
        JsonObject scene = JsonParser.parseObject(sceneFile);
        if (scene.getInt("map_id") == mapId) {
          return dir;
        }
      }
    }
    return null;
  }

  private static TilesetAsset loadLayerTileset(
      Path mapsDir, TileLayerData layer, Map<String, TilesetAsset> cache) throws IOException {
    if (layer == null || layer.tilesetId() == null || layer.tilesetId().isEmpty()) {
      return null;
    }
    String id = layer.tilesetId();
    if (cache != null && cache.containsKey(id)) {
      return cache.get(id);
    }
    Path tsj = mapsDir.resolve("tilesets").resolve(id + ".tsj");
    if (!Files.isRegularFile(tsj)) {
      return null;
    }
    TilesetAsset ts = TiledParser.parseTileset(tsj);
    if (cache != null) {
      cache.put(id, ts);
    }
    return ts;
  }

  private static List<Path> listSubdirsSorted(Path root) throws IOException {
    List<Path> dirs = new ArrayList<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
      for (Path p : stream) {
        if (Files.isDirectory(p)) {
          dirs.add(p);
        }
      }
    }
    dirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
    return dirs;
  }

  private static void collectPatchPaths(Path path, List<Path> out) throws IOException {
    if (Files.isDirectory(path)) {
      List<Path> found = new ArrayList<>();
      try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
        for (Path p : stream) {
          if (Files.isRegularFile(p)) {
            String name = p.getFileName().toString();
            if (!name.startsWith(".") && name.endsWith(".json")) {
              found.add(p);
            }
          }
        }
      }
      found.sort(Comparator.comparing(p -> p.getFileName().toString()));
      out.addAll(found);
    } else {
      out.add(path);
    }
  }

  private static Path findRoomDirByToken(Path mapsDir, String token, MapSymbolIndex symbols)
      throws IOException {
    Path roomsRoot = mapsDir.resolve("rooms");
    if (!Files.isDirectory(roomsRoot)) {
      return null;
    }
    String t = token.trim();
    String stripped =
        t.toUpperCase(Locale.ROOT).startsWith("MAPS.") ? t.substring("MAPS.".length()) : t;
    Path direct = roomsRoot.resolve(t);
    if (Files.isRegularFile(direct.resolve("scene.sozo.json"))
        && Files.isRegularFile(direct.resolve("map.tmj"))) {
      return direct;
    }
    for (Path dir : listSubdirsSorted(roomsRoot)) {
      Path sceneFile = dir.resolve("scene.sozo.json");
      if (Files.isRegularFile(sceneFile) && Files.isRegularFile(dir.resolve("map.tmj"))) {
        JsonObject scene = JsonParser.parseObject(sceneFile);
        String slug = scene.getOptionalString("slug");
        String sym = scene.getOptionalString("symbol");
        if (dir.getFileName().toString().equalsIgnoreCase(t)
            || (slug != null && slug.equalsIgnoreCase(t))
            || (sym != null && (sym.equalsIgnoreCase(t) || sym.equalsIgnoreCase(stripped)))) {
          return dir;
        }
      }
    }
    Integer mapId = tryResolveMapId(t, symbols);
    return mapId != null ? findRoomDir(mapsDir, mapId.intValue(), symbols) : null;
  }

  private static Integer resolveRoomId(
      String token, Map<Integer, RoomMap> roomsById, MapSymbolIndex symbols) {
    if (token == null || token.isBlank()) {
      return null;
    }
    String t = token.trim();
    String stripped =
        t.toUpperCase(Locale.ROOT).startsWith("MAPS.") ? t.substring("MAPS.".length()) : t;
    for (RoomMap r : roomsById.values()) {
      if (r.slug().equalsIgnoreCase(t)
          || r.symbol().equalsIgnoreCase(t)
          || r.symbol().equalsIgnoreCase(stripped)) {
        return Integer.valueOf(r.mapId());
      }
    }
    return tryResolveMapId(t, symbols);
  }

  private static boolean matchesRoom(String targetMap, RoomMap room, MapSymbolIndex symbols) {
    if (targetMap == null || targetMap.isBlank()) {
      return false;
    }
    String t = targetMap.trim();
    String stripped =
        t.toUpperCase(Locale.ROOT).startsWith("MAPS.") ? t.substring("MAPS.".length()) : t;
    if (t.equalsIgnoreCase(room.slug())
        || t.equalsIgnoreCase(room.symbol())
        || stripped.equalsIgnoreCase(room.symbol())) {
      return true;
    }
    Integer resolved = tryResolveMapId(t, symbols);
    return resolved != null && resolved.intValue() == room.mapId();
  }

  private static Integer tryResolveMapId(String token, MapSymbolIndex symbols) {
    try {
      return Integer.valueOf(symbols.resolveMapId(token));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static void printIssues(
      String label, ValidationReport report, PrintStream out, PrintStream err) {
    for (ValidationIssue issue : report.issues()) {
      PrintStream target = issue.severity() == SozoMapValidator.Severity.ERROR ? err : out;
      target.println(label + ": " + issue);
    }
  }

  private static String nextArg(String[] args, int index, String flag, String usage)
      throws UsageException {
    if (index >= args.length) {
      throw new UsageException("Missing value for " + flag, usage);
    }
    return args[index];
  }

  private static void printUsage(PrintStream out) {
    out.println("sozomap " + VERSION + " - Game-agnostic Tiled map diff/check/render CLI");
    out.println();
    out.println("Commands:");
    out.println(
        "  diff    --base <base_maps_dir> --edited <edited_maps_dir> --map <id_or_name>"
            + " --out <patch.json> [--names ...] [--lua-index ...] [--scope local|shared]");
    out.println(
        "  check   --maps <maps_dir> [--patch <patch.json>...] [--patches <dir>...]"
            + " [--names ...] [--lua-index ...] [--target snes2m|snes4m|kgb]"
            + " [--reachability] [--room <slug|hex_id|symbol|all>]");
    out.println(
        "  render  --ir <maps_dir> --room <slug|hex_id|symbol> [--patches <dir>...]"
            + " [--markers] [--collision] [--grid] [--scale <1..4>] --out <png>");
    out.println("  version");
    out.println("  help");
  }

  private record NamedPatch(String label, MapPatch patch) {}

  private static final class UsageException extends Exception {
    private static final long serialVersionUID = 1L;
    private final String usage;

    UsageException(String message, String usage) {
      super(message);
      this.usage = usage;
    }
  }
}
