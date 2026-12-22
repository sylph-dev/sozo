package sozo.sozomap.patch;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.sozomap.ir.Metatile;
import sozo.kintsugi.json.JsonCanonical;
import sozo.sozomap.ir.MapPatchIr.CameraPanDelta;
import sozo.sozomap.ir.MapPatchIr.CellPatch;
import sozo.sozomap.ir.MapPatchIr.ChestDelta;
import sozo.sozomap.ir.MapPatchIr.EntityDelta;
import sozo.sozomap.ir.MapPatchIr.LayoutOp;
import sozo.sozomap.ir.MapPatchIr.MapPatch;
import sozo.sozomap.ir.MapPatchIr.MarkerDelta;
import sozo.sozomap.ir.MapPatchIr.MetatileCollisionPatch;
import sozo.sozomap.ir.MapPatchIr.RectFillPatch;
import sozo.sozomap.ir.MapPatchIr.TileSwapDelta;
import sozo.sozomap.ir.MapPatchIr.WarpDelta;
import sozo.sozomap.ir.MapPatchJson;
import sozo.sozomap.ir.MapSceneIr;
import sozo.sozomap.ir.MapSceneIr.CameraPanObject;
import sozo.sozomap.ir.MapSceneIr.ChestObject;
import sozo.sozomap.ir.MapSceneIr.EntitySpawnObject;
import sozo.sozomap.ir.MapSceneIr.MarkerObject;
import sozo.sozomap.ir.MapSceneIr.RoomMap;
import sozo.sozomap.ir.MapSceneIr.TileLayerData;
import sozo.sozomap.ir.MapSceneIr.TileSwapObject;
import sozo.sozomap.ir.MapSceneIr.TilesetAsset;
import sozo.sozomap.ir.MapSceneIr.WarpObject;
import sozo.sozomap.ir.MapSymbolIndex;

/**
 * Validates lifted/edited {@link RoomMap} scenes and clean-room {@link MapPatch} deltas against
 * SNES wire constraints, symbolic references, 2 MiB target extension rules, and clean-room patch
 * size sanity bounds.
 */
public final class SozoMapValidator {

  private static final Set<String> SUPPORTED_SNES_2MIB_EXTENSIONS = Set.of();
  private static final int LARGE_PATCH_JSON_BYTES_WARN = 32_768;
  private static final int LARGE_PATCH_UNCOALESCED_CELLS_WARN = 256;
  private static final int LARGE_PATCH_TOTAL_CELLS_NO_BASE_WARN = 512;

  private SozoMapValidator() {}

  public enum Severity {
    ERROR,
    WARNING
  }

  public record ValidationIssue(Severity severity, String code, String path, String message) {
    public ValidationIssue {
      Objects.requireNonNull(severity, "severity");
      Objects.requireNonNull(code, "code");
      Objects.requireNonNull(path, "path");
      Objects.requireNonNull(message, "message");
    }

    @Override
    public String toString() {
      return "[" + severity + "] " + code + " (" + path + "): " + message;
    }
  }

  public record ValidationReport(List<ValidationIssue> issues) {
    public ValidationReport {
      issues =
          issues == null
              ? List.of()
              : Collections.unmodifiableList(new ArrayList<>(issues));
    }

    public boolean isValid() {
      for (ValidationIssue i : issues) {
        if (i.severity() == Severity.ERROR) {
          return false;
        }
      }
      return true;
    }

    public List<ValidationIssue> errors() {
      return filter(Severity.ERROR);
    }

    public List<ValidationIssue> warnings() {
      return filter(Severity.WARNING);
    }

    public List<String> errorMessages() {
      List<String> out = new ArrayList<>();
      for (ValidationIssue i : issues) {
        if (i.severity() == Severity.ERROR) {
          out.add(i.toString());
        }
      }
      return Collections.unmodifiableList(out);
    }

    public List<String> warningMessages() {
      List<String> out = new ArrayList<>();
      for (ValidationIssue i : issues) {
        if (i.severity() == Severity.WARNING) {
          out.add(i.toString());
        }
      }
      return Collections.unmodifiableList(out);
    }

    public String formatSummary() {
      List<ValidationIssue> errs = errors();
      List<ValidationIssue> warns = warnings();
      StringBuilder sb = new StringBuilder();
      sb.append(errs.isEmpty() ? "VALID" : "INVALID")
          .append(" (errors=")
          .append(errs.size())
          .append(", warnings=")
          .append(warns.size())
          .append(')');
      for (ValidationIssue i : issues) {
        sb.append('\n').append("  ").append(i);
      }
      return sb.toString();
    }

    private List<ValidationIssue> filter(Severity sev) {
      List<ValidationIssue> out = new ArrayList<>();
      for (ValidationIssue i : issues) {
        if (i.severity() == sev) {
          out.add(i);
        }
      }
      return Collections.unmodifiableList(out);
    }
  }

  /** Validates a {@link RoomMap} without external tileset assets. */
  public static ValidationReport validateRoom(RoomMap room, MapSymbolIndex symbols) {
    return validateRoom(room, null, null, symbols);
  }

  /** Validates a {@link RoomMap} and optional BG1/BG2 {@link TilesetAsset}s. */
  public static ValidationReport validateRoom(
      RoomMap room,
      TilesetAsset bg1TsOrNull,
      TilesetAsset bg2TsOrNull,
      MapSymbolIndex symbols) {
    Objects.requireNonNull(room, "room");
    MapSymbolIndex sym = symbols == null ? MapSymbolIndex.empty() : symbols;
    List<ValidationIssue> issues = new ArrayList<>();

    validateLayer("bg1", room.bg1(), issues);
    validateLayer("bg2", room.bg2(), issues);
    if (room.bg1() == null) {
      if (room.bg2() != null) {
        addError(issues, "BG2_WITHOUT_BG1", "bg2", "Room has BG2 layer without BG1 layer");
      }
      if (room.widthTiles() != 0 || room.heightTiles() != 0) {
        addError(
            issues,
            "MISSING_BG1",
            "bg1",
            "Room declares "
                + room.widthTiles()
                + "x"
                + room.heightTiles()
                + " tiles but bg1 is null");
      }
    } else {
      if (room.widthTiles() != room.bg1().width() || room.heightTiles() != room.bg1().height()) {
        addWarning(
            issues,
            "ROOM_DIMENSION_MISMATCH",
            "room",
            "Room dimensions "
                + room.widthTiles()
                + "x"
                + room.heightTiles()
                + " differ from BG1 "
                + room.bg1().width()
                + "x"
                + room.bg1().height());
      }
      if (room.bg2() != null
          && (room.bg1().width() != room.bg2().width()
              || room.bg1().height() != room.bg2().height())) {
        addWarning(
            issues,
            "BG1_BG2_DIMENSION_MISMATCH",
            "bg2",
            "BG2 dimensions "
                + room.bg2().width()
                + "x"
                + room.bg2().height()
                + " differ from BG1 "
                + room.bg1().width()
                + "x"
                + room.bg1().height());
      }
    }

    validateTileset("bg1_tileset", bg1TsOrNull, issues);
    validateTileset("bg2_tileset", bg2TsOrNull, issues);

    int boundW = room.bg1() != null ? room.bg1().width() : room.widthTiles();
    int boundH = room.bg1() != null ? room.bg1().height() : room.heightTiles();

    for (int i = 0; i < room.warps().size(); i++) {
      WarpObject w = room.warps().get(i);
      String p = "warps[" + i + "]";
      checkU7WireX(w.tileX(), "WARP_TILE_X_TERMINATOR", p + ".tile_x", "Warp", issues);
      checkRange(w.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "Warp tileY", issues);
      checkRange(w.width(), 0, 0xFF, "INVALID_U8", p + ".width", "Warp width", issues);
      checkRange(w.height(), 0, 0xFF, "INVALID_U8", p + ".height", "Warp height", issues);
      checkRange(w.destMapId(), 0, 0xFF, "INVALID_U8", p + ".dest_map_id", "Warp destMapId", issues);
      checkRange(w.destX(), 0, 0xFFFF, "INVALID_U16", p + ".dest_x", "Warp destX", issues);
      checkRange(w.destY(), 0, 0xFFFF, "INVALID_U16", p + ".dest_y", "Warp destY", issues);
      checkRange(w.facing(), 0, 0xFF, "INVALID_U8", p + ".facing", "Warp facing", issues);
      checkRange(w.camBounds(), 0, 0xFFFF, "INVALID_U16", p + ".cam_bounds", "Warp camBounds", issues);
      if (PatchSymbols.nonEmpty(w.destMapSymbol()) != null) {
        validateMapSymbol(w.destMapSymbol(), sym, p + ".dest_map", issues);
      }
      warnIfOutOfRoomBounds(w.tileX(), w.tileY(), boundW, boundH, p, "Warp", issues);
    }

    for (int i = 0; i < room.cameraPans().size(); i++) {
      CameraPanObject c = room.cameraPans().get(i);
      String p = "camera_pans[" + i + "]";
      checkU7WireX(c.tileX(), "PAN_TILE_X_TERMINATOR", p + ".tile_x", "CameraPan", issues);
      checkRange(c.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "CameraPan tileY", issues);
      checkRange(c.width(), 0, 0xFF, "INVALID_U8", p + ".width", "CameraPan width", issues);
      checkRange(c.height(), 0, 0xFF, "INVALID_U8", p + ".height", "CameraPan height", issues);
      checkRange(c.camBounds(), 0, 0xFFFF, "INVALID_U16", p + ".cam_bounds", "CameraPan camBounds", issues);
      checkRange(c.mode(), 0, 0xFF, "INVALID_U8", p + ".mode", "CameraPan mode", issues);
      checkRange(c.paramA(), 0, 0xFF, "INVALID_U8", p + ".param_a", "CameraPan paramA", issues);
      checkRange(c.paramB(), 0, 0xFF, "INVALID_U8", p + ".param_b", "CameraPan paramB", issues);
      checkRange(c.paramC(), 0, 0xFF, "INVALID_U8", p + ".param_c", "CameraPan paramC", issues);
      checkRange(c.paramD(), 0, 0xFF, "INVALID_U8", p + ".param_d", "CameraPan paramD", issues);
      checkRange(c.paramE(), 0, 0xFFFF, "INVALID_U16", p + ".param_e", "CameraPan paramE", issues);
      warnIfOutOfRoomBounds(c.tileX(), c.tileY(), boundW, boundH, p, "CameraPan", issues);
    }

    for (int i = 0; i < room.entities().size(); i++) {
      EntitySpawnObject e = room.entities().get(i);
      String p = "entities[" + i + "]";
      checkEntityTileX(e.tileX(), p + ".tile_x", issues);
      checkRange(e.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "Entity tileY", issues);
      checkRange(e.oamCfg(), 0, 0xFF, "INVALID_U8", p + ".oam_cfg", "Entity oamCfg", issues);
      checkRange(
          e.scriptSnes24(),
          0,
          0xFFFFFF,
          "INVALID_U24",
          p + ".script_snes24",
          "Entity scriptSnes24",
          issues);
      checkRange(e.entityType(), 0, 0xFF, "INVALID_U8", p + ".entity_type", "Entity entityType", issues);
      checkRange(e.rewardFlag(), 0, 0xFF, "INVALID_U8", p + ".reward_flag", "Entity rewardFlag", issues);
      checkRange(e.enemyParam(), 0, 0xFF, "INVALID_U8", p + ".enemy_param", "Entity enemyParam", issues);
      if (e.entityType() == 0 && (e.rewardFlag() != 0 || e.enemyParam() != 0)) {
        addError(
            issues,
            "NON_ENEMY_ENEMY_FIELDS",
            p,
            "Non-enemy spawn (entityType=0) cannot carry rewardFlag/enemyParam");
      }
      if (PatchSymbols.nonEmpty(e.actorName()) != null) {
        validateActorSymbol(e.actorName(), sym, p + ".actor_name", issues);
      }
      if (PatchSymbols.nonEmpty(e.actorSymbol()) != null) {
        validateActorSymbol(e.actorSymbol(), sym, p + ".actor_symbol", issues);
      }
      warnIfOutOfRoomBounds(e.tileX(), e.tileY(), boundW, boundH, p, "Entity", issues);
    }

    for (int i = 0; i < room.chests().size(); i++) {
      ChestObject c = room.chests().get(i);
      String p = "chests[" + i + "]";
      checkU7WireX(c.tileX(), "CHEST_TILE_X_TERMINATOR", p + ".tile_x", "Chest", issues);
      checkRange(c.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "Chest tileY", issues);
      checkRange(c.flagByte(), 0, 0xFF, "INVALID_U8", p + ".flag_byte", "Chest flagByte", issues);
      checkRange(c.itemId(), 0, 0xFF, "INVALID_U8", p + ".item_id", "Chest itemId", issues);
      if (PatchSymbols.nonEmpty(c.flagName()) != null) {
        validateFlagSymbol(c.flagName(), sym, p + ".flag", issues);
      }
      if (PatchSymbols.nonEmpty(c.itemName()) != null) {
        validateItemSymbol(c.itemName(), sym, p + ".item", issues);
      }
      warnIfOutOfRoomBounds(c.tileX(), c.tileY(), boundW, boundH, p, "Chest", issues);
    }

    for (int i = 0; i < room.tileSwaps().size(); i++) {
      TileSwapObject ts = room.tileSwaps().get(i);
      String p = "tile_swaps[" + i + "]";
      if (PatchSymbols.nonEmpty(ts.id()) == null) {
        addError(issues, "MISSING_TILE_SWAP_ID", p + ".id", "TileSwap id must be non-empty");
      }
      checkRange(ts.layer(), 0, 0xFF, "INVALID_U8", p + ".layer", "TileSwap layer", issues);
      if (ts.layer() > 1) {
        addWarning(
            issues,
            "UNUSUAL_TILE_SWAP_LAYER",
            p + ".layer",
            "TileSwap layer " + ts.layer() + " is outside standard BG1(0)/BG2(1)");
      }
      checkRange(ts.srcTileX(), 0, 0xFF, "INVALID_U8", p + ".src_tile_x", "TileSwap srcTileX", issues);
      checkRange(ts.srcTileY(), 0, 0xFF, "INVALID_U8", p + ".src_tile_y", "TileSwap srcTileY", issues);
      checkRange(ts.dstTileX(), 0, 0xFF, "INVALID_U8", p + ".dst_tile_x", "TileSwap dstTileX", issues);
      checkRange(ts.dstTileY(), 0, 0xFF, "INVALID_U8", p + ".dst_tile_y", "TileSwap dstTileY", issues);
      checkRange(ts.width(), 0, 0xFF, "INVALID_U8", p + ".width", "TileSwap width", issues);
      checkRange(ts.height(), 0, 0xFF, "INVALID_U8", p + ".height", "TileSwap height", issues);
    }

    MapSceneIr.SceneMetadata sm = room.scene();
    checkRange(sm.ppuPreset(), 0, 0xFF, "INVALID_U8", "scene.ppu_preset", "PPU preset", issues);
    checkRange(sm.clearReward(), 0, 0xFF, "INVALID_U8", "scene.clear_reward", "Clear reward", issues);
    checkRange(sm.reserved(), 0, 0xFF, "INVALID_U8", "scene.reserved", "Scene reserved", issues);
    if (PatchSymbols.nonEmpty(sm.warpListId()) != null) {
      checkTerminatorBit7(sm.warpTerminator(), "scene.warp_terminator", issues);
      checkTerminatorBit7(sm.panTerminator(), "scene.pan_terminator", issues);
    }
    if (PatchSymbols.nonEmpty(sm.chestListId()) != null) {
      checkTerminatorBit7(sm.chestTerminator(), "scene.chest_terminator", issues);
    }

    return new ValidationReport(issues);
  }

  /**
   * Validates a clean-room {@link MapPatch} against optional {@code baseOrNull}, symbol table, and
   * target constraints (fail-closed on unsupported {@code extensions_required} when {@code
   * snes2MiBTarget} is {@code true}).
   */
  public static ValidationReport validatePatch(
      MapPatch patch, RoomMap baseOrNull, MapSymbolIndex symbols, boolean snes2MiBTarget) {
    Objects.requireNonNull(patch, "patch");
    MapSymbolIndex sym = symbols == null ? MapSymbolIndex.empty() : symbols;
    List<ValidationIssue> issues = new ArrayList<>();

    validateMapSymbol(patch.targetMap(), sym, "target_map", issues);
    if (baseOrNull != null && !PatchSymbols.matchesTargetMap(patch.targetMap(), baseOrNull, sym)) {
      addError(
          issues,
          "TARGET_MAP_MISMATCH",
          "target_map",
          "Patch target_map '"
              + patch.targetMap()
              + "' does not match baseline room "
              + baseOrNull.symbol());
    }

    for (int i = 0; i < patch.extensionsRequired().size(); i++) {
      String ext = patch.extensionsRequired().get(i);
      if (snes2MiBTarget) {
        if (!SUPPORTED_SNES_2MIB_EXTENSIONS.contains(ext)) {
          addError(
              issues,
              "UNSUPPORTED_EXTENSION_REQUIRED",
              "extensions_required[" + i + "]",
              "Extension '" + ext + "' is not supported on SNES 2 MiB target");
        }
      } else {
        addWarning(
            issues,
            "EXTENSION_REQUIRED_NON_2MIB",
            "extensions_required[" + i + "]",
            "Patch requires extension '" + ext + "'");
      }
    }

    if (patch.isEmpty()) {
      addWarning(issues, "EMPTY_PATCH", "patch", "Patch contains no tile, object, or metadata edits");
    }

    int bg1EffW = baseOrNull != null && baseOrNull.bg1() != null ? baseOrNull.bg1().width() : -1;
    int bg1EffH = baseOrNull != null && baseOrNull.bg1() != null ? baseOrNull.bg1().height() : -1;
    int bg2EffW = baseOrNull != null && baseOrNull.bg2() != null ? baseOrNull.bg2().width() : -1;
    int bg2EffH = baseOrNull != null && baseOrNull.bg2() != null ? baseOrNull.bg2().height() : -1;
    boolean hasLayoutOps = !patch.layoutOps().isEmpty();
    for (int i = 0; i < patch.layoutOps().size(); i++) {
      LayoutOp lo = patch.layoutOps().get(i);
      String p = "layout_ops[" + i + "]";
      boolean applyBg1 = "bg1".equals(lo.layer()) || "both".equals(lo.layer());
      boolean applyBg2 = "bg2".equals(lo.layer()) || "both".equals(lo.layer());
      if ("resize".equals(lo.op())) {
        requireNonNullField(lo.widthScreens(), p + ".width_screens", "LayoutOp resize", issues);
        requireNonNullField(lo.heightScreens(), p + ".height_screens", "LayoutOp resize", issues);
        if (lo.fillMetatile() != null) {
          checkRange(
              lo.fillMetatile().intValue(),
              0,
              0xFF,
              "METATILE_OUT_OF_RANGE",
              p + ".fill",
              "Resize fill metatile",
              issues);
        }
        if (lo.widthScreens() != null && lo.heightScreens() != null) {
          int ws = lo.widthScreens().intValue();
          int hs = lo.heightScreens().intValue();
          if (ws <= 0 || hs <= 0 || ws > 0xFF || hs > 0xFF) {
            addError(
                issues,
                "INVALID_LAYER_DIMENSIONS",
                p,
                "Resize dimensions must be in 1..255 screens, got " + ws + "x" + hs);
          } else {
            if (snes2MiBTarget && ws * hs > 32) {
              addWarning(
                  issues,
                  "LARGE_LAYOUT_WRAM",
                  p,
                  "Layout " + ws + "x" + hs + " (" + (ws * hs) + " screens) exceeds vanilla max 32 screens");
            }
            if (applyBg1) {
              if (baseOrNull != null && bg1EffW < 0) {
                addError(issues, "MISSING_TARGET_LAYER", p, "Resize targets bg1, but room has no bg1");
              } else if (bg1EffW >= 0) {
                bg1EffW = ws * Metatile.SCREEN_DIM_METATILES;
                bg1EffH = hs * Metatile.SCREEN_DIM_METATILES;
              }
            }
            if (applyBg2) {
              if (baseOrNull != null && bg2EffW < 0 && "bg2".equals(lo.layer())) {
                addError(issues, "MISSING_TARGET_LAYER", p, "Resize targets bg2, but room has no bg2");
              } else if (bg2EffW >= 0) {
                bg2EffW = ws * Metatile.SCREEN_DIM_METATILES;
                bg2EffH = hs * Metatile.SCREEN_DIM_METATILES;
              }
            }
          }
        }
      } else if ("copy_rect".equals(lo.op())) {
        requireNonNullField(lo.srcX(), p + ".src_x", "LayoutOp copy_rect", issues);
        requireNonNullField(lo.srcY(), p + ".src_y", "LayoutOp copy_rect", issues);
        requireNonNullField(lo.width(), p + ".width", "LayoutOp copy_rect", issues);
        requireNonNullField(lo.height(), p + ".height", "LayoutOp copy_rect", issues);
        requireNonNullField(lo.dstX(), p + ".dst_x", "LayoutOp copy_rect", issues);
        requireNonNullField(lo.dstY(), p + ".dst_y", "LayoutOp copy_rect", issues);
        if (lo.srcX() != null
            && lo.srcY() != null
            && lo.width() != null
            && lo.height() != null
            && lo.dstX() != null
            && lo.dstY() != null) {
          int sx = lo.srcX().intValue();
          int sy = lo.srcY().intValue();
          int cw = lo.width().intValue();
          int ch = lo.height().intValue();
          int dx = lo.dstX().intValue();
          int dy = lo.dstY().intValue();
          if (cw <= 0 || ch <= 0) {
            addError(issues, "INVALID_COPY_RECT", p, "copy_rect width/height must be positive");
          } else {
            if (applyBg1 && bg1EffW >= 0) {
              validateCopyRectBounds("bg1", p, sx, sy, cw, ch, dx, dy, bg1EffW, bg1EffH, issues);
            }
            if (applyBg2 && bg2EffW >= 0) {
              validateCopyRectBounds("bg2", p, sx, sy, cw, ch, dx, dy, bg2EffW, bg2EffH, issues);
            }
          }
        }
      } else if ("splice_columns".equals(lo.op())) {
        requireNonNullField(lo.at(), p + ".at", "LayoutOp splice_columns", issues);
        requireNonNullField(lo.count(), p + ".count", "LayoutOp splice_columns", issues);
        if (lo.at() != null && lo.count() != null) {
          int at = lo.at().intValue();
          int count = lo.count().intValue();
          if (count <= 0) {
            addError(issues, "INVALID_SPLICE", p + ".count", "splice_columns count must be > 0");
          } else {
            if (applyBg1 && bg1EffW >= 0 && (at < 0 || at + count > bg1EffW)) {
              addError(
                  issues,
                  "SPLICE_OUT_OF_BOUNDS",
                  p,
                  "splice_columns at=" + at + " count=" + count + " exceeds bg1 width " + bg1EffW);
            }
            if (applyBg2 && bg2EffW >= 0 && (at < 0 || at + count > bg2EffW)) {
              addError(
                  issues,
                  "SPLICE_OUT_OF_BOUNDS",
                  p,
                  "splice_columns at=" + at + " count=" + count + " exceeds bg2 width " + bg2EffW);
            }
          }
        }
      } else if ("tile_pattern".equals(lo.op())) {
        requireNonNullField(lo.dstX(), p + ".x", "LayoutOp tile_pattern", issues);
        requireNonNullField(lo.dstY(), p + ".y", "LayoutOp tile_pattern", issues);
        requireNonNullField(lo.width(), p + ".width", "LayoutOp tile_pattern", issues);
        requireNonNullField(lo.height(), p + ".height", "LayoutOp tile_pattern", issues);
        if (lo.pattern() == null || lo.pattern().isEmpty() || lo.pattern().get(0).isEmpty()) {
          addError(issues, "INVALID_TILE_PATTERN", p + ".pattern", "tile_pattern requires non-empty 2D pattern");
        }
      } else if ("stamp".equals(lo.op())) {
        requireNonNullField(lo.srcX(), p + ".src_x", "LayoutOp stamp", issues);
        requireNonNullField(lo.srcY(), p + ".src_y", "LayoutOp stamp", issues);
        requireNonNullField(lo.width(), p + ".width", "LayoutOp stamp", issues);
        requireNonNullField(lo.height(), p + ".height", "LayoutOp stamp", issues);
        requireNonNullField(lo.dstX(), p + ".dst_x", "LayoutOp stamp", issues);
        requireNonNullField(lo.dstY(), p + ".dst_y", "LayoutOp stamp", issues);
        if (lo.shutDoors() != null) {
          checkRange(
              lo.shutDoors().intValue(),
              0,
              0xFF,
              "METATILE_OUT_OF_RANGE",
              p + ".shut_doors",
              "Stamp shut_doors metatile",
              issues);
        }
        if (baseOrNull != null && bg1EffW < 0) {
          addError(issues, "MISSING_TARGET_LAYER", p, "stamp targets bg1, but room has no bg1");
        }
        if (lo.srcX() != null
            && lo.srcY() != null
            && lo.width() != null
            && lo.height() != null
            && lo.dstX() != null
            && lo.dstY() != null) {
          int sx = lo.srcX().intValue();
          int sy = lo.srcY().intValue();
          int cw = lo.width().intValue();
          int ch = lo.height().intValue();
          int dx = lo.dstX().intValue();
          int dy = lo.dstY().intValue();
          if (cw <= 0 || ch <= 0) {
            addError(issues, "INVALID_STAMP", p, "stamp width/height must be positive");
          } else {
            if (bg1EffW >= 0) {
              validateCopyRectBounds("bg1", p, sx, sy, cw, ch, dx, dy, bg1EffW, bg1EffH, issues);
            }
            if (bg2EffW >= 0) {
              if (lo.clearBg2()) {
                if (dx < 0 || dy < 0 || dx + cw > bg2EffW || dy + ch > bg2EffH) {
                  addError(
                      issues,
                      "COPY_RECT_OUT_OF_BOUNDS",
                      p,
                      "stamp clear_bg2 destination ("
                          + dx
                          + ","
                          + dy
                          + ","
                          + cw
                          + "x"
                          + ch
                          + ") exceeds bg2 bounds "
                          + bg2EffW
                          + "x"
                          + bg2EffH);
                }
              } else {
                validateCopyRectBounds("bg2", p, sx, sy, cw, ch, dx, dy, bg2EffW, bg2EffH, issues);
              }
            }
          }
        }
      } else if ("auto_bg2".equals(lo.op())) {
        requireNonNullField(lo.dstX(), p + ".x", "LayoutOp auto_bg2", issues);
        requireNonNullField(lo.dstY(), p + ".y", "LayoutOp auto_bg2", issues);
        requireNonNullField(lo.width(), p + ".width", "LayoutOp auto_bg2", issues);
        requireNonNullField(lo.height(), p + ".height", "LayoutOp auto_bg2", issues);
        if (lo.rules() == null || lo.rules().isEmpty()) {
          addError(issues, "INVALID_AUTO_BG2", p + ".rules", "auto_bg2 requires non-empty rules");
        }
        if (baseOrNull != null && bg1EffW < 0) {
          addError(issues, "MISSING_TARGET_LAYER", p, "auto_bg2 requires bg1, but room has no bg1");
        }
        if (baseOrNull != null && bg2EffW < 0) {
          addError(issues, "MISSING_TARGET_LAYER", p, "auto_bg2 requires bg2, but room has no bg2");
        }
        if (lo.dstX() != null && lo.dstY() != null && lo.width() != null && lo.height() != null) {
          int rx = lo.dstX().intValue();
          int ry = lo.dstY().intValue();
          int rw = lo.width().intValue();
          int rh = lo.height().intValue();
          if (rw <= 0 || rh <= 0) {
            addError(issues, "INVALID_AUTO_BG2", p, "auto_bg2 width/height must be positive");
          } else {
            if (bg1EffW >= 0 && (rx < 0 || ry < 0 || rx + rw > bg1EffW || ry + rh > bg1EffH)) {
              addError(
                  issues,
                  "RECT_OUT_OF_BOUNDS",
                  p,
                  "auto_bg2 rect ("
                      + rx
                      + ","
                      + ry
                      + ","
                      + rw
                      + "x"
                      + rh
                      + ") exceeds bg1 bounds "
                      + bg1EffW
                      + "x"
                      + bg1EffH);
            }
            if (bg2EffW >= 0 && (rx < 0 || ry < 0 || rx + rw > bg2EffW || ry + rh > bg2EffH)) {
              addError(
                  issues,
                  "RECT_OUT_OF_BOUNDS",
                  p,
                  "auto_bg2 rect ("
                      + rx
                      + ","
                      + ry
                      + ","
                      + rw
                      + "x"
                      + rh
                      + ") exceeds bg2 bounds "
                      + bg2EffW
                      + "x"
                      + bg2EffH);
            }
          }
        }
      }
    }

    int bg1EditedCount =
        validatePatchLayer(
            "bg1",
            patch.bg1Cells(),
            patch.bg1Rects(),
            baseOrNull != null ? baseOrNull.bg1() : null,
            bg1EffW,
            bg1EffH,
            hasLayoutOps,
            baseOrNull != null,
            issues);
    int bg2EditedCount =
        validatePatchLayer(
            "bg2",
            patch.bg2Cells(),
            patch.bg2Rects(),
            baseOrNull != null ? baseOrNull.bg2() : null,
            bg2EffW,
            bg2EffH,
            hasLayoutOps,
            baseOrNull != null,
            issues);

    for (int i = 0; i < patch.metatileCollisions().size(); i++) {
      MetatileCollisionPatch mc = patch.metatileCollisions().get(i);
      String p = "metatile_collisions[" + i + "]";
      String layer = PatchSymbols.normalizeLayerName(mc.layer());
      if (!"bg1".equals(layer) && !"bg2".equals(layer)) {
        addError(
            issues,
            "INVALID_COLLISION_LAYER",
            p + ".layer",
            "Layer must be 'bg1' or 'bg2', got: " + mc.layer());
      }
      checkRange(mc.metatile(), 0, 0xFF, "METATILE_OUT_OF_RANGE", p + ".metatile", "Metatile", issues);
      checkRange(mc.collision(), 0, 0x0F, "COLLISION_OUT_OF_RANGE", p + ".collision", "Collision", issues);
    }

    validateWarpDeltas(patch.warps(), baseOrNull, sym, issues);
    validateCameraPanDeltas(patch.cameraPans(), baseOrNull, issues);
    validateEntityDeltas(patch.entities(), baseOrNull, sym, issues);
    validateChestDeltas(patch.chests(), baseOrNull, sym, issues);
    validateTileSwapDeltas(patch.tileSwaps(), baseOrNull, issues);
    for (int i = 0; i < patch.markers().size(); i++) {
      MarkerDelta m = patch.markers().get(i);
      String p = "markers[" + i + "]";
      if (m.id() == null || m.id().isBlank()) {
        addError(issues, "MISSING_MARKER_ID", p + ".id", "Marker delta requires non-blank id");
      }
      if ("add".equals(m.op())) {
        requireNonNullField(m.x(), p + ".x", "Marker add", issues);
        requireNonNullField(m.y(), p + ".y", "Marker add", issues);
      }
    }

    if (patch.sceneMeta() != null) {
      if (patch.sceneMeta().ppuPreset() != null) {
        checkRange(
            patch.sceneMeta().ppuPreset().intValue(),
            0,
            0xFF,
            "INVALID_U8",
            "scene_meta.ppu_preset",
            "PPU preset",
            issues);
      }
      if (patch.sceneMeta().clearReward() != null) {
        checkRange(
            patch.sceneMeta().clearReward().intValue(),
            0,
            0xFF,
            "INVALID_U8",
            "scene_meta.clear_reward",
            "Clear reward",
            issues);
      }
      if (patch.sceneMeta().playableWidthTiles() != null) {
        checkRange(
            patch.sceneMeta().playableWidthTiles().intValue(),
            1,
            255,
            "INVALID_PLAYABLE_BOUNDS",
            "scene_meta.playable_width_tiles",
            "Playable width tiles",
            issues);
      }
      if (patch.sceneMeta().playableHeightTiles() != null) {
        checkRange(
            patch.sceneMeta().playableHeightTiles().intValue(),
            1,
            255,
            "INVALID_PLAYABLE_BOUNDS",
            "scene_meta.playable_height_tiles",
            "Playable height tiles",
            issues);
      }
    }

    // Clean-room patch size sanity warnings.
    checkCleanRoomSizeWarnings(patch, baseOrNull, bg1EditedCount, bg2EditedCount, issues);

    return new ValidationReport(issues);
  }

  /**
   * Returns {@code true} if a BG1 4-bit metatile collision code is player-walkable:
   * {@code 0} ({@code open}), {@code 1} (stairs), {@code 6} ({@code slope_ne}), and {@code 9}
   * ({@code slope_nw}).
   */
  public static boolean isWalkableCollision(int code) {
    return code == 0 || code == 1 || code == 6 || code == 9;
  }

  /**
   * Runs BFS reachability analysis over BG1 collision seeded from room warps (falling back to
   * entities if a room has no warps):
   * <ul>
   *   <li>{@code UNREACHABLE_MARKER} (ERROR): point marker tile AND all 4 cardinal neighbors are
   *       unreachable from the room's warps.
   *   <li>{@code MARKER_CHOKEPOINT} (WARNING): point marker sits on a reachable walkable tile whose
   *       removal (e.g. a {@code self.solid = true} NPC) disconnects reachable walkable tiles.
   *   <li>{@code WALKABLE_VOID_NO_WARP} (WARNING): reachable walkable {@code 0x00} BG1 door-void
   *       tile not covered by any warp rectangle.
   * </ul>
   */
  public static List<ValidationIssue> checkReachability(RoomMap room, TilesetAsset bg1Tileset) {
    if (room == null || room.bg1() == null || bg1Tileset == null) {
      return List.of();
    }
    TileLayerData bg1 = room.bg1();
    int w = bg1.width();
    int h = bg1.height();
    if (w <= 0 || h <= 0) {
      return List.of();
    }
    int effW = room.effectivePlayableWidthTiles() > 0 ? Math.min(w, room.effectivePlayableWidthTiles()) : w;
    int effH = room.effectivePlayableHeightTiles() > 0 ? Math.min(h, room.effectivePlayableHeightTiles()) : h;
    List<Metatile> mts = bg1Tileset.metatiles();

    boolean[] walkable = new boolean[w * h];
    for (int y = 0; y < effH; y++) {
      for (int x = 0; x < effW; x++) {
        int mt = bg1.cell(x, y);
        int col = mt < mts.size() ? mts.get(mt).collision() : 0;
        walkable[y * w + x] = isWalkableCollision(col);
      }
    }

    boolean[] warpCovered = new boolean[w * h];
    boolean[] reachable = new boolean[w * h];
    ArrayDeque<Integer> queue = new ArrayDeque<>();
    int[] dxs = {-1, 1, 0, 0};
    int[] dys = {0, 0, -1, 1};

    // 1. Seed from warps (prefer walkable tiles inside warp rect; if none, seed walkable neighbors).
    for (WarpObject warp : room.warps()) {
      int tw = Math.max(1, warp.width());
      int th = Math.max(1, warp.height());
      List<Integer> inWarpWalkable = new ArrayList<>();
      for (int dy = 0; dy < th; dy++) {
        for (int dx = 0; dx < tw; dx++) {
          int cx = warp.tileX() + dx;
          int cy = warp.tileY() + dy;
          if (cx >= 0 && cy >= 0 && cx < w && cy < h) {
            int idx = cy * w + cx;
            warpCovered[idx] = true;
            if (cx < effW && cy < effH && walkable[idx]) {
              inWarpWalkable.add(Integer.valueOf(idx));
            }
          }
        }
      }
      if (!inWarpWalkable.isEmpty()) {
        for (Integer idx : inWarpWalkable) {
          if (!reachable[idx.intValue()]) {
            reachable[idx.intValue()] = true;
            queue.add(idx);
          }
        }
      } else {
        for (int dy = 0; dy < th; dy++) {
          for (int dx = 0; dx < tw; dx++) {
            int cx = warp.tileX() + dx;
            int cy = warp.tileY() + dy;
            for (int d = 0; d < 4; d++) {
              int nx = cx + dxs[d];
              int ny = cy + dys[d];
              if (nx >= 0 && ny >= 0 && nx < effW && ny < effH) {
                int nIdx = ny * w + nx;
                if (walkable[nIdx] && !reachable[nIdx]) {
                  reachable[nIdx] = true;
                  queue.add(Integer.valueOf(nIdx));
                }
              }
            }
          }
        }
      }
    }

    // 2. Fallback seed from entities if a room has no warps.
    if (queue.isEmpty()) {
      for (EntitySpawnObject e : room.entities()) {
        int ex = e.tileX();
        int ey = e.tileY();
        if (ex >= 0 && ey >= 0 && ex < effW && ey < effH && walkable[ey * w + ex]) {
          int idx = ey * w + ex;
          if (!reachable[idx]) {
            reachable[idx] = true;
            queue.add(Integer.valueOf(idx));
          }
        } else {
          for (int d = 0; d < 4; d++) {
            int nx = ex + dxs[d];
            int ny = ey + dys[d];
            if (nx >= 0 && ny >= 0 && nx < effW && ny < effH) {
              int nIdx = ny * w + nx;
              if (walkable[nIdx] && !reachable[nIdx]) {
                reachable[nIdx] = true;
                queue.add(Integer.valueOf(nIdx));
              }
            }
          }
        }
      }
    }

    if (queue.isEmpty()) {
      return List.of();
    }

    // 3. BFS flood fill over walkable tiles.
    while (!queue.isEmpty()) {
      int cur = queue.poll().intValue();
      int cx = cur % w;
      int cy = cur / w;
      for (int d = 0; d < 4; d++) {
        int nx = cx + dxs[d];
        int ny = cy + dys[d];
        if (nx >= 0 && ny >= 0 && nx < effW && ny < effH) {
          int nIdx = ny * w + nx;
          if (walkable[nIdx] && !reachable[nIdx]) {
            reachable[nIdx] = true;
            queue.add(Integer.valueOf(nIdx));
          }
        }
      }
    }

    List<ValidationIssue> issues = new ArrayList<>();

    // 4. Check point markers for UNREACHABLE_MARKER (ERROR) and MARKER_CHOKEPOINT (WARNING).
    for (MarkerObject m : room.markers()) {
      if (m.isZone()) {
        continue;
      }
      int tx = m.isFeetAnchored() ? (m.x() - 8) / 16 : m.x() / 16;
      int ty = m.isFeetAnchored() ? (m.y() - 16) / 16 : m.y() / 16;
      boolean tileReachable = tx >= 0 && ty >= 0 && tx < effW && ty < effH && reachable[ty * w + tx];
      boolean anyNeighborReachable = false;
      for (int d = 0; d < 4; d++) {
        int nx = tx + dxs[d];
        int ny = ty + dys[d];
        if (nx >= 0 && ny >= 0 && nx < effW && ny < effH && reachable[ny * w + nx]) {
          anyNeighborReachable = true;
          break;
        }
      }
      if (!tileReachable && !anyNeighborReachable) {
        addError(
            issues,
            "UNREACHABLE_MARKER",
            "markers[" + m.id() + "]",
            "Point marker '"
                + m.id()
                + "' at tile ("
                + tx
                + ","
                + ty
                + ") and all 4 cardinal neighbors are unreachable from room warps");
      } else if (tileReachable && isReachableArticulationPoint(tx, ty, w, effW, effH, reachable)) {
        addWarning(
            issues,
            "MARKER_CHOKEPOINT",
            "markers[" + m.id() + "]",
            "Point marker '"
                + m.id()
                + "' at tile ("
                + tx
                + ","
                + ty
                + ") sits on a chokepoint; blocking it disconnects reachable walkable tiles");
      }
    }

    // 5. Check reachable walkable 0x00 BG1 door voids not covered by any warp rectangle.
    for (int y = 0; y < effH; y++) {
      for (int x = 0; x < effW; x++) {
        int idx = y * w + x;
        if (bg1.cell(x, y) != 0 || !walkable[idx] || warpCovered[idx]) {
          continue;
        }
        boolean nearReachable = reachable[idx];
        if (!nearReachable) {
          for (int d = 0; d < 4; d++) {
            int nx = x + dxs[d];
            int ny = y + dys[d];
            if (nx >= 0 && ny >= 0 && nx < effW && ny < effH && reachable[ny * w + nx]) {
              nearReachable = true;
              break;
            }
          }
        }
        if (nearReachable) {
          addWarning(
              issues,
              "WALKABLE_VOID_NO_WARP",
              "bg1(" + x + "," + y + ")",
              "Walkable 0x00 BG1 door-void tile at ("
                  + x
                  + ","
                  + y
                  + ") is reachable and not covered by any warp rectangle");
        }
      }
    }

    return Collections.unmodifiableList(issues);
  }

  private static boolean isReachableArticulationPoint(
      int tx, int ty, int w, int effW, int effH, boolean[] reachable) {
    int[] dxs = {-1, 1, 0, 0};
    int[] dys = {0, 0, -1, 1};
    int[] nbrs = new int[4];
    int nbrCount = 0;
    for (int d = 0; d < 4; d++) {
      int nx = tx + dxs[d];
      int ny = ty + dys[d];
      if (nx >= 0 && ny >= 0 && nx < effW && ny < effH && reachable[ny * w + nx]) {
        nbrs[nbrCount++] = ny * w + nx;
      }
    }
    if (nbrCount < 2) {
      return false;
    }
    int blocked = ty * w + tx;
    boolean[] seen = new boolean[reachable.length];
    ArrayDeque<Integer> q = new ArrayDeque<>();
    seen[blocked] = true;
    seen[nbrs[0]] = true;
    q.add(Integer.valueOf(nbrs[0]));
    int remaining = nbrCount - 1;
    while (!q.isEmpty() && remaining > 0) {
      int cur = q.poll().intValue();
      int cx = cur % w;
      int cy = cur / w;
      for (int d = 0; d < 4; d++) {
        int nx = cx + dxs[d];
        int ny = cy + dys[d];
        if (nx >= 0 && ny >= 0 && nx < effW && ny < effH) {
          int nIdx = ny * w + nx;
          if (reachable[nIdx] && !seen[nIdx]) {
            seen[nIdx] = true;
            for (int k = 1; k < nbrCount; k++) {
              if (nbrs[k] == nIdx) {
                remaining--;
                break;
              }
            }
            if (remaining == 0) {
              return false;
            }
            q.add(Integer.valueOf(nIdx));
          }
        }
      }
    }
    return remaining > 0;
  }

  private static void validateLayer(
      String name, TileLayerData layer, List<ValidationIssue> issues) {
    if (layer == null) {
      return;
    }
    int w = layer.width();
    int h = layer.height();
    if (w <= 0 || h <= 0 || (w % Metatile.SCREEN_DIM_METATILES) != 0
        || (h % Metatile.SCREEN_DIM_METATILES) != 0) {
      addError(
          issues,
          "INVALID_LAYER_DIMENSIONS",
          name,
          name.toUpperCase(java.util.Locale.ROOT)
              + " dimensions must be positive multiples of 16, got "
              + w
              + "x"
              + h);
    } else if (w / Metatile.SCREEN_DIM_METATILES > 0xFF
        || h / Metatile.SCREEN_DIM_METATILES > 0xFF) {
      addError(
          issues,
          "LAYER_DIMENSIONS_OVERFLOW",
          name,
          "Layer screen dimensions exceed 255x255 screens: " + w + "x" + h);
    }
    int[] raw = layer.copyCells();
    for (int i = 0; i < raw.length; i++) {
      if (raw[i] < 0 || raw[i] > 0xFF) {
        addError(
            issues,
            "METATILE_OUT_OF_RANGE",
            name + "[" + i + "]",
            "Metatile value out of range [0..255]: " + raw[i]);
        break;
      }
    }
  }

  private static void validateTileset(
      String path, TilesetAsset ts, List<ValidationIssue> issues) {
    if (ts == null) {
      return;
    }
    List<Metatile> mts = ts.metatiles();
    if (mts.size() > 256) {
      addError(
          issues,
          "TOO_MANY_METATILES",
          path,
          "Tileset " + ts.id() + " has " + mts.size() + " metatiles (max 256)");
    }
    for (int i = 0; i < mts.size(); i++) {
      int col = mts.get(i).collision();
      if (col < 0 || col > 15) {
        addError(
            issues,
            "COLLISION_OUT_OF_RANGE",
            path + "[" + i + "]",
            "Collision code out of range [0..15]: " + col);
      }
    }
  }

  private static void validateCopyRectBounds(
      String layerName,
      String path,
      int sx,
      int sy,
      int cw,
      int ch,
      int dx,
      int dy,
      int w,
      int h,
      List<ValidationIssue> issues) {
    if (sx < 0 || sy < 0 || sx + cw > w || sy + ch > h) {
      addError(
          issues,
          "COPY_RECT_OUT_OF_BOUNDS",
          path,
          "copy_rect source ("
              + sx
              + ","
              + sy
              + ","
              + cw
              + "x"
              + ch
              + ") exceeds "
              + layerName
              + " bounds "
              + w
              + "x"
              + h);
    }
    if (dx < 0 || dy < 0 || dx + cw > w || dy + ch > h) {
      addError(
          issues,
          "COPY_RECT_OUT_OF_BOUNDS",
          path,
          "copy_rect destination ("
              + dx
              + ","
              + dy
              + ","
              + cw
              + "x"
              + ch
              + ") exceeds "
              + layerName
              + " bounds "
              + w
              + "x"
              + h);
    }
  }

  private static int validatePatchLayer(
      String layerName,
      List<CellPatch> cells,
      List<RectFillPatch> rects,
      TileLayerData baseLayer,
      int effW,
      int effH,
      boolean hasLayoutOps,
      boolean hasBaseRoom,
      List<ValidationIssue> issues) {
    if (cells.isEmpty() && rects.isEmpty()) {
      return 0;
    }
    if (hasBaseRoom && baseLayer == null) {
      addError(
          issues,
          "MISSING_TARGET_LAYER",
          layerName,
          "Patch edits " + layerName + ", but baseline room has no " + layerName + " layer");
      return 0;
    }

    int totalEdited = 0;
    boolean warnedRedundant = false;
    int boundW = effW >= 0 ? effW : (baseLayer != null ? baseLayer.width() : -1);
    int boundH = effH >= 0 ? effH : (baseLayer != null ? baseLayer.height() : -1);
    for (int i = 0; i < rects.size(); i++) {
      RectFillPatch r = rects.get(i);
      String p = layerName + "_rects[" + i + "]";
      checkRange(r.metatile(), 0, 0xFF, "METATILE_OUT_OF_RANGE", p + ".metatile", "Metatile", issues);
      if (boundW >= 0 && boundH >= 0) {
        if (r.x() < 0 || r.y() < 0 || r.x() + r.width() > boundW
            || r.y() + r.height() > boundH) {
          addError(
              issues,
              "RECT_OUT_OF_BOUNDS",
              p,
              "RectFillPatch "
                  + r
                  + " exceeds "
                  + layerName
                  + " bounds "
                  + boundW
                  + "x"
                  + boundH);
        } else if (!warnedRedundant && !hasLayoutOps && baseLayer != null) {
          for (int dy = 0; dy < r.height() && !warnedRedundant; dy++) {
            for (int dx = 0; dx < r.width(); dx++) {
              if (baseLayer.cell(r.x() + dx, r.y() + dy) == r.metatile()) {
                addWarning(
                    issues,
                    "REDUNDANT_NOOP_TILE_EDIT",
                    p,
                    "RectFillPatch includes untouched baseline cell(s) on " + layerName);
                warnedRedundant = true;
                break;
              }
            }
          }
        }
      }
      totalEdited += r.width() * r.height();
    }

    for (int i = 0; i < cells.size(); i++) {
      CellPatch c = cells.get(i);
      String p = layerName + "_cells[" + i + "]";
      checkRange(c.metatile(), 0, 0xFF, "METATILE_OUT_OF_RANGE", p + ".metatile", "Metatile", issues);
      if (boundW >= 0 && boundH >= 0) {
        if (c.x() < 0 || c.y() < 0 || c.x() >= boundW || c.y() >= boundH) {
          addError(
              issues,
              "CELL_OUT_OF_BOUNDS",
              p,
              "CellPatch "
                  + c
                  + " exceeds "
                  + layerName
                  + " bounds "
                  + boundW
                  + "x"
                  + boundH);
        } else if (!warnedRedundant && !hasLayoutOps && baseLayer != null
            && baseLayer.cell(c.x(), c.y()) == c.metatile()) {
          addWarning(
              issues,
              "REDUNDANT_NOOP_TILE_EDIT",
              p,
              "CellPatch writes unchanged baseline metatile on " + layerName);
          warnedRedundant = true;
        }
      }
      totalEdited++;
    }
    return totalEdited;
  }

  private static void validateWarpDeltas(
      List<WarpDelta> warps,
      RoomMap baseOrNull,
      MapSymbolIndex sym,
      List<ValidationIssue> issues) {
    Set<Integer> baseIndices = new HashSet<>();
    if (baseOrNull != null) {
      for (WarpObject w : baseOrNull.warps()) {
        baseIndices.add(Integer.valueOf(w.index()));
      }
    }
    for (int i = 0; i < warps.size(); i++) {
      WarpDelta w = warps.get(i);
      String p = "warps[" + i + "]";
      validateDeltaIndex(w.op(), w.index(), baseOrNull != null ? baseIndices : null, p, "Warp", issues);
      if ("remove".equals(w.op())) {
        continue;
      }
      if ("add".equals(w.op())) {
        requireNonNullField(w.tileX(), p + ".tile_x", "Warp add", issues);
        requireNonNullField(w.tileY(), p + ".tile_y", "Warp add", issues);
        requireNonNullField(w.width(), p + ".width", "Warp add", issues);
        requireNonNullField(w.height(), p + ".height", "Warp add", issues);
        requireNonNullField(w.destMap(), p + ".dest_map", "Warp add", issues);
        requireNonNullField(w.destX(), p + ".dest_x", "Warp add", issues);
        requireNonNullField(w.destY(), p + ".dest_y", "Warp add", issues);
        requireNonNullField(w.facing(), p + ".facing", "Warp add", issues);
        requireNonNullField(w.camBounds(), p + ".cam_bounds", "Warp add", issues);
      }
      if (w.tileX() != null) {
        checkU7WireX(w.tileX().intValue(), "WARP_TILE_X_TERMINATOR", p + ".tile_x", "Warp", issues);
      }
      checkOptRange(w.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "Warp tileY", issues);
      checkOptRange(w.width(), 0, 0xFF, "INVALID_U8", p + ".width", "Warp width", issues);
      checkOptRange(w.height(), 0, 0xFF, "INVALID_U8", p + ".height", "Warp height", issues);
      if (w.destMap() != null) {
        validateMapSymbol(w.destMap(), sym, p + ".dest_map", issues);
      }
      checkOptRange(w.destX(), 0, 0xFFFF, "INVALID_U16", p + ".dest_x", "Warp destX", issues);
      checkOptRange(w.destY(), 0, 0xFFFF, "INVALID_U16", p + ".dest_y", "Warp destY", issues);
      checkOptRange(w.facing(), 0, 0xFF, "INVALID_U8", p + ".facing", "Warp facing", issues);
      checkOptRange(w.camBounds(), 0, 0xFFFF, "INVALID_U16", p + ".cam_bounds", "Warp camBounds", issues);
    }
  }

  private static void validateCameraPanDeltas(
      List<CameraPanDelta> pans, RoomMap baseOrNull, List<ValidationIssue> issues) {
    Set<Integer> baseIndices = new HashSet<>();
    if (baseOrNull != null) {
      for (CameraPanObject c : baseOrNull.cameraPans()) {
        baseIndices.add(Integer.valueOf(c.index()));
      }
    }
    for (int i = 0; i < pans.size(); i++) {
      CameraPanDelta c = pans.get(i);
      String p = "camera_pans[" + i + "]";
      validateDeltaIndex(
          c.op(), c.index(), baseOrNull != null ? baseIndices : null, p, "CameraPan", issues);
      if ("remove".equals(c.op())) {
        continue;
      }
      if ("add".equals(c.op())) {
        requireNonNullField(c.tileX(), p + ".tile_x", "CameraPan add", issues);
        requireNonNullField(c.tileY(), p + ".tile_y", "CameraPan add", issues);
        requireNonNullField(c.width(), p + ".width", "CameraPan add", issues);
        requireNonNullField(c.height(), p + ".height", "CameraPan add", issues);
        requireNonNullField(c.camBounds(), p + ".cam_bounds", "CameraPan add", issues);
        requireNonNullField(c.mode(), p + ".mode", "CameraPan add", issues);
        requireNonNullField(c.paramA(), p + ".param_a", "CameraPan add", issues);
        requireNonNullField(c.paramB(), p + ".param_b", "CameraPan add", issues);
        requireNonNullField(c.paramC(), p + ".param_c", "CameraPan add", issues);
        requireNonNullField(c.paramD(), p + ".param_d", "CameraPan add", issues);
        requireNonNullField(c.paramE(), p + ".param_e", "CameraPan add", issues);
      }
      if (c.tileX() != null) {
        checkU7WireX(c.tileX().intValue(), "PAN_TILE_X_TERMINATOR", p + ".tile_x", "CameraPan", issues);
      }
      checkOptRange(c.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "CameraPan tileY", issues);
      checkOptRange(c.width(), 0, 0xFF, "INVALID_U8", p + ".width", "CameraPan width", issues);
      checkOptRange(c.height(), 0, 0xFF, "INVALID_U8", p + ".height", "CameraPan height", issues);
      checkOptRange(c.camBounds(), 0, 0xFFFF, "INVALID_U16", p + ".cam_bounds", "CameraPan camBounds", issues);
      checkOptRange(c.mode(), 0, 0xFF, "INVALID_U8", p + ".mode", "CameraPan mode", issues);
      checkOptRange(c.paramA(), 0, 0xFF, "INVALID_U8", p + ".param_a", "CameraPan paramA", issues);
      checkOptRange(c.paramB(), 0, 0xFF, "INVALID_U8", p + ".param_b", "CameraPan paramB", issues);
      checkOptRange(c.paramC(), 0, 0xFF, "INVALID_U8", p + ".param_c", "CameraPan paramC", issues);
      checkOptRange(c.paramD(), 0, 0xFF, "INVALID_U8", p + ".param_d", "CameraPan paramD", issues);
      checkOptRange(c.paramE(), 0, 0xFFFF, "INVALID_U16", p + ".param_e", "CameraPan paramE", issues);
    }
  }

  private static void validateEntityDeltas(
      List<EntityDelta> entities,
      RoomMap baseOrNull,
      MapSymbolIndex sym,
      List<ValidationIssue> issues) {
    Set<Integer> baseIndices = new HashSet<>();
    if (baseOrNull != null) {
      for (EntitySpawnObject e : baseOrNull.entities()) {
        baseIndices.add(Integer.valueOf(e.index()));
      }
    }
    for (int i = 0; i < entities.size(); i++) {
      EntityDelta e = entities.get(i);
      String p = "entities[" + i + "]";
      validateDeltaIndex(
          e.op(), e.index(), baseOrNull != null ? baseIndices : null, p, "Entity", issues);
      if ("remove".equals(e.op())) {
        continue;
      }
      if ("add".equals(e.op())) {
        requireNonNullField(e.tileX(), p + ".tile_x", "Entity add", issues);
        requireNonNullField(e.tileY(), p + ".tile_y", "Entity add", issues);
        requireNonNullField(e.oamCfg(), p + ".oam_cfg", "Entity add", issues);
        requireNonNullField(e.actor(), p + ".actor", "Entity add", issues);
        requireNonNullField(e.entityType(), p + ".entity_type", "Entity add", issues);
      }
      if (e.tileX() != null) {
        checkEntityTileX(e.tileX().intValue(), p + ".tile_x", issues);
      }
      checkOptRange(e.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "Entity tileY", issues);
      checkOptRange(e.oamCfg(), 0, 0xFF, "INVALID_U8", p + ".oam_cfg", "Entity oamCfg", issues);
      if (e.actor() != null) {
        validateActorSymbol(e.actor(), sym, p + ".actor", issues);
      }
      checkOptRange(e.entityType(), 0, 0xFF, "INVALID_U8", p + ".entity_type", "Entity entityType", issues);
      checkOptRange(e.rewardFlag(), 0, 0xFF, "INVALID_U8", p + ".reward_flag", "Entity rewardFlag", issues);
      checkOptRange(e.enemyParam(), 0, 0xFF, "INVALID_U8", p + ".enemy_param", "Entity enemyParam", issues);
      if (e.entityType() != null && e.entityType().intValue() == 0) {
        if ((e.rewardFlag() != null && e.rewardFlag().intValue() != 0)
            || (e.enemyParam() != null && e.enemyParam().intValue() != 0)) {
          addError(
              issues,
              "NON_ENEMY_ENEMY_FIELDS",
              p,
              "Non-enemy spawn (entityType=0) cannot carry rewardFlag/enemyParam");
        }
      }
    }
  }

  private static void validateChestDeltas(
      List<ChestDelta> chests,
      RoomMap baseOrNull,
      MapSymbolIndex sym,
      List<ValidationIssue> issues) {
    Set<Integer> baseIndices = new HashSet<>();
    if (baseOrNull != null) {
      for (ChestObject c : baseOrNull.chests()) {
        baseIndices.add(Integer.valueOf(c.index()));
      }
    }
    for (int i = 0; i < chests.size(); i++) {
      ChestDelta c = chests.get(i);
      String p = "chests[" + i + "]";
      validateDeltaIndex(
          c.op(), c.index(), baseOrNull != null ? baseIndices : null, p, "Chest", issues);
      if ("remove".equals(c.op())) {
        continue;
      }
      if ("add".equals(c.op())) {
        requireNonNullField(c.tileX(), p + ".tile_x", "Chest add", issues);
        requireNonNullField(c.tileY(), p + ".tile_y", "Chest add", issues);
        requireNonNullField(c.flag(), p + ".flag", "Chest add", issues);
        requireNonNullField(c.item(), p + ".item", "Chest add", issues);
      }
      if (c.tileX() != null) {
        checkU7WireX(c.tileX().intValue(), "CHEST_TILE_X_TERMINATOR", p + ".tile_x", "Chest", issues);
      }
      checkOptRange(c.tileY(), 0, 0xFF, "INVALID_U8", p + ".tile_y", "Chest tileY", issues);
      if (c.flag() != null) {
        validateFlagSymbol(c.flag(), sym, p + ".flag", issues);
      }
      if (c.item() != null) {
        validateItemSymbol(c.item(), sym, p + ".item", issues);
      }
    }
  }

  private static void validateTileSwapDeltas(
      List<TileSwapDelta> swaps, RoomMap baseOrNull, List<ValidationIssue> issues) {
    Set<String> baseIds = new HashSet<>();
    if (baseOrNull != null) {
      for (TileSwapObject ts : baseOrNull.tileSwaps()) {
        baseIds.add(ts.id());
      }
    }
    for (int i = 0; i < swaps.size(); i++) {
      TileSwapDelta ts = swaps.get(i);
      String p = "tile_swaps[" + i + "]";
      if (PatchSymbols.nonEmpty(ts.id()) == null) {
        addError(issues, "MISSING_TILE_SWAP_ID", p + ".id", "TileSwap delta requires non-empty id");
      } else if (baseOrNull != null) {
        if ("add".equals(ts.op()) && baseIds.contains(ts.id())) {
          addError(
              issues,
              "DUPLICATE_TILE_SWAP_ID",
              p + ".id",
              "TileSwap id '" + ts.id() + "' already exists in baseline");
        } else if (("replace".equals(ts.op()) || "remove".equals(ts.op()))
            && !baseIds.contains(ts.id())) {
          addError(
              issues,
              "MISSING_TARGET_TILE_SWAP",
              p + ".id",
              "TileSwap id '" + ts.id() + "' does not exist in baseline");
        }
      }
      if ("remove".equals(ts.op())) {
        continue;
      }
      if ("add".equals(ts.op())) {
        requireNonNullField(ts.layer(), p + ".layer", "TileSwap add", issues);
        requireNonNullField(ts.srcTileX(), p + ".src_tile_x", "TileSwap add", issues);
        requireNonNullField(ts.srcTileY(), p + ".src_tile_y", "TileSwap add", issues);
        requireNonNullField(ts.dstTileX(), p + ".dst_tile_x", "TileSwap add", issues);
        requireNonNullField(ts.dstTileY(), p + ".dst_tile_y", "TileSwap add", issues);
        requireNonNullField(ts.width(), p + ".width", "TileSwap add", issues);
        requireNonNullField(ts.height(), p + ".height", "TileSwap add", issues);
      }
      checkOptRange(ts.layer(), 0, 0xFF, "INVALID_U8", p + ".layer", "TileSwap layer", issues);
      if (ts.layer() != null && ts.layer().intValue() > 1) {
        addWarning(
            issues,
            "UNUSUAL_TILE_SWAP_LAYER",
            p + ".layer",
            "TileSwap layer " + ts.layer() + " is outside standard BG1(0)/BG2(1)");
      }
      checkOptRange(ts.srcTileX(), 0, 0xFF, "INVALID_U8", p + ".src_tile_x", "TileSwap srcTileX", issues);
      checkOptRange(ts.srcTileY(), 0, 0xFF, "INVALID_U8", p + ".src_tile_y", "TileSwap srcTileY", issues);
      checkOptRange(ts.dstTileX(), 0, 0xFF, "INVALID_U8", p + ".dst_tile_x", "TileSwap dstTileX", issues);
      checkOptRange(ts.dstTileY(), 0, 0xFF, "INVALID_U8", p + ".dst_tile_y", "TileSwap dstTileY", issues);
      checkOptRange(ts.width(), 0, 0xFF, "INVALID_U8", p + ".width", "TileSwap width", issues);
      checkOptRange(ts.height(), 0, 0xFF, "INVALID_U8", p + ".height", "TileSwap height", issues);
    }
  }

  private static void checkCleanRoomSizeWarnings(
      MapPatch patch,
      RoomMap baseOrNull,
      int bg1Edited,
      int bg2Edited,
      List<ValidationIssue> issues) {
    if (baseOrNull != null) {
      checkLayerCoverageWarn("bg1", bg1Edited, baseOrNull.bg1(), issues);
      checkLayerCoverageWarn("bg2", bg2Edited, baseOrNull.bg2(), issues);
    } else if (bg1Edited + bg2Edited >= LARGE_PATCH_TOTAL_CELLS_NO_BASE_WARN) {
      addWarning(
          issues,
          "CLEAN_ROOM_LARGE_LAYER_PATCH",
          "patch",
          "Patch modifies "
              + (bg1Edited + bg2Edited)
              + " tile cells; verify only changed cells (never full vanilla rooms) are included");
    }

    int uncoalesced = patch.bg1Cells().size() + patch.bg2Cells().size();
    if (uncoalesced > LARGE_PATCH_UNCOALESCED_CELLS_WARN) {
      addWarning(
          issues,
          "MANY_UNCOALESCED_CELLS",
          "patch",
          "Patch has "
              + uncoalesced
              + " individual CellPatch entries; consider coalescing contiguous runs into RectFillPatch");
    }

    int jsonBytes = JsonCanonical.formatCompact(MapPatchJson.encode(patch)).length();
    if (jsonBytes > LARGE_PATCH_JSON_BYTES_WARN) {
      addWarning(
          issues,
          "LARGE_PATCH_PAYLOAD",
          "patch",
          "Patch JSON payload is " + jsonBytes + " bytes (> " + LARGE_PATCH_JSON_BYTES_WARN + ")");
    }
  }

  private static void checkLayerCoverageWarn(
      String layerName, int editedCells, TileLayerData baseLayer, List<ValidationIssue> issues) {
    if (baseLayer == null || editedCells == 0) {
      return;
    }
    int total = baseLayer.width() * baseLayer.height();
    if (total >= 256 && editedCells * 4 >= total * 3) {
      addWarning(
          issues,
          "CLEAN_ROOM_LARGE_LAYER_PATCH",
          layerName,
          "Patch overwrites "
              + editedCells
              + "/"
              + total
              + " cells on "
              + layerName
              + " (>=75%); verify no untouched vanilla tiles were included");
    }
  }

  private static void validateDeltaIndex(
      String op,
      Integer index,
      Set<Integer> baseIndicesOrNull,
      String path,
      String label,
      List<ValidationIssue> issues) {
    if ("replace".equals(op) || "remove".equals(op)) {
      if (index == null) {
        addError(
            issues,
            "MISSING_INDEX",
            path + ".index",
            label + " op '" + op + "' requires an index");
        return;
      }
      if (index.intValue() < 0) {
        addError(
            issues,
            "NEGATIVE_INDEX",
            path + ".index",
            label + " index must be >= 0, got: " + index);
        return;
      }
      if (baseIndicesOrNull != null && !baseIndicesOrNull.contains(index)) {
        addError(
            issues,
            "MISSING_TARGET_INDEX",
            path + ".index",
            label + " index " + index + " does not exist in baseline");
      }
    } else if ("add".equals(op) && index != null) {
      if (index.intValue() < 0) {
        addError(
            issues,
            "NEGATIVE_INDEX",
            path + ".index",
            label + " index must be >= 0, got: " + index);
      } else if (baseIndicesOrNull != null && baseIndicesOrNull.contains(index)) {
        addError(
            issues,
            "DUPLICATE_INDEX",
            path + ".index",
            label + " index " + index + " already exists in baseline for add");
      }
    }
  }

  private static void checkU7WireX(
      int tileX, String code, String path, String label, List<ValidationIssue> issues) {
    if (tileX < 0 || tileX >= 0x80) {
      addError(
          issues,
          code,
          path,
          label
              + " tileX="
              + tileX
              + " must be in [0..127] (< 0x80, because bit 7 is the SNES wire terminator)");
    }
  }

  private static void checkEntityTileX(int tileX, String path, List<ValidationIssue> issues) {
    if (tileX < 0 || tileX > 0xFF) {
      addError(
          issues,
          "INVALID_U8",
          path,
          "Entity spawn tileX out of u8 range [0..255]: " + tileX);
    } else if (tileX == 0xFF) {
      addError(
          issues,
          "ENTITY_TILE_X_TERMINATOR",
          path,
          "Entity spawn tileX cannot be 0xFF (wire list terminator)");
    }
  }

  private static void checkTerminatorBit7(int term, String path, List<ValidationIssue> issues) {
    if (term < 0 || term > 0xFF || (term & 0x80) == 0) {
      addError(
          issues,
          "INVALID_LIST_TERMINATOR",
          path,
          "Wire list terminator must be u8 with bit 7 set (0x80..0xFF), got: " + term);
    }
  }

  private static void warnIfOutOfRoomBounds(
      int tileX, int tileY, int w, int h, String path, String label, List<ValidationIssue> issues) {
    if (w > 0 && h > 0 && (tileX < 0 || tileY < 0 || tileX >= w || tileY >= h)) {
      addWarning(
          issues,
          "OUT_OF_ROOM_BOUNDS",
          path,
          label + " (" + tileX + "," + tileY + ") is outside room bounds " + w + "x" + h);
    }
  }

  private static void validateMapSymbol(
      String token, MapSymbolIndex sym, String path, List<ValidationIssue> issues) {
    try {
      PatchSymbols.resolveMapId(token, sym);
    } catch (IllegalArgumentException e) {
      addError(issues, "INVALID_MAP_SYMBOL", path, "Invalid target map symbol '" + token + "': " + e.getMessage());
    }
  }

  private static void validateActorSymbol(
      String token, MapSymbolIndex sym, String path, List<ValidationIssue> issues) {
    try {
      sym.resolveActorSnes24(token);
    } catch (IllegalArgumentException e) {
      addError(issues, "INVALID_ACTOR_SYMBOL", path, "Invalid actor symbol '" + token + "': " + e.getMessage());
    }
  }

  private static void validateFlagSymbol(
      String token, MapSymbolIndex sym, String path, List<ValidationIssue> issues) {
    try {
      sym.resolveFlagId(token);
    } catch (IllegalArgumentException e) {
      addError(issues, "INVALID_FLAG_SYMBOL", path, "Invalid flag symbol '" + token + "': " + e.getMessage());
    }
  }

  private static void validateItemSymbol(
      String token, MapSymbolIndex sym, String path, List<ValidationIssue> issues) {
    try {
      sym.resolveItemId(token);
    } catch (IllegalArgumentException e) {
      addError(issues, "INVALID_ITEM_SYMBOL", path, "Invalid item symbol '" + token + "': " + e.getMessage());
    }
  }

  private static void requireNonNullField(
      Object val, String path, String opLabel, List<ValidationIssue> issues) {
    if (val == null) {
      addError(issues, "MISSING_REQUIRED_FIELD", path, opLabel + " requires field " + path);
    }
  }

  private static void checkOptRange(
      Integer v,
      int min,
      int max,
      String code,
      String path,
      String label,
      List<ValidationIssue> issues) {
    if (v != null) {
      checkRange(v.intValue(), min, max, code, path, label, issues);
    }
  }

  private static void checkRange(
      int v,
      int min,
      int max,
      String code,
      String path,
      String label,
      List<ValidationIssue> issues) {
    if (v < min || v > max) {
      addError(
          issues,
          code,
          path,
          label + " out of range [" + min + ".." + max + "]: " + v);
    }
  }

  private static void addError(
      List<ValidationIssue> issues, String code, String path, String msg) {
    issues.add(new ValidationIssue(Severity.ERROR, code, path, msg));
  }

  private static void addWarning(
      List<ValidationIssue> issues, String code, String path, String msg) {
    issues.add(new ValidationIssue(Severity.WARNING, code, path, msg));
  }
}
