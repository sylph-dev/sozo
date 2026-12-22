package sozo.sozomap.ir;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonValue;
import sozo.sozomap.ir.MapPatchIr.AutoBg2Rule;
import sozo.sozomap.ir.MapPatchIr.CameraPanDelta;
import sozo.sozomap.ir.MapPatchIr.CellPatch;
import sozo.sozomap.ir.MapPatchIr.ChestDelta;
import sozo.sozomap.ir.MapPatchIr.EntityDelta;
import sozo.sozomap.ir.MapPatchIr.LayoutOp;
import sozo.sozomap.ir.MapPatchIr.MapPatch;
import sozo.sozomap.ir.MapPatchIr.MarkerDelta;
import sozo.sozomap.ir.MapPatchIr.MetatileCollisionPatch;
import sozo.sozomap.ir.MapPatchIr.RectFillPatch;
import sozo.sozomap.ir.MapPatchIr.SceneMetaPatch;
import sozo.sozomap.ir.MapPatchIr.TileSwapDelta;
import sozo.sozomap.ir.MapPatchIr.WarpDelta;

/** Canonical RFC 8259 JSON encoder/decoder for {@link MapPatchIr.MapPatch}. */
public final class MapPatchJson {
  private static final Set<String> ROOT_KEYS =
      new HashSet<>(
          Arrays.asList(
              "bg1_cells",
              "bg1_rects",
              "bg2_cells",
              "bg2_rects",
              "camera_pans",
              "chests",
              "entities",
              "extensions_required",
              "extensions_used",
              "format",
              "layout_ops",
              "markers",
              "metatile_collisions",
              "note",
              "scene_meta",
              "scope",
              "target_map",
              "tile_swaps",
              "warps"));

  private MapPatchJson() {}

  public static JsonObject encode(MapPatch p) {
    JsonObject.Builder b =
        JsonObject.builder()
            .put("format", MapPatchIr.PATCH_FORMAT_V1)
            .put("scope", p.scope())
            .put("target_map", p.targetMap());
    if (!p.layoutOps().isEmpty()) {
      b.put("layout_ops", encodeLayoutOps(p.layoutOps()));
    }
    if (!p.bg1Cells().isEmpty()) {
      b.put("bg1_cells", encodeCells(p.bg1Cells()));
    }
    if (!p.bg1Rects().isEmpty()) {
      b.put("bg1_rects", encodeRects(p.bg1Rects()));
    }
    if (!p.bg2Cells().isEmpty()) {
      b.put("bg2_cells", encodeCells(p.bg2Cells()));
    }
    if (!p.bg2Rects().isEmpty()) {
      b.put("bg2_rects", encodeRects(p.bg2Rects()));
    }
    if (!p.metatileCollisions().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (MetatileCollisionPatch mc : p.metatileCollisions()) {
        arr.add(
            JsonObject.builder()
                .singleLine()
                .put("collision", mc.collision())
                .put("layer", mc.layer())
                .put("metatile", mc.metatile())
                .build());
      }
      b.put("metatile_collisions", arr.build());
    }
    if (!p.warps().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (WarpDelta w : p.warps()) {
        JsonObject.Builder wb = JsonObject.builder().singleLine().put("op", w.op());
        putOptInt(wb, "index", w.index());
        putOptInt(wb, "tile_x", w.tileX());
        putOptInt(wb, "tile_y", w.tileY());
        putOptInt(wb, "width", w.width());
        putOptInt(wb, "height", w.height());
        if (w.destMap() != null) wb.put("dest_map", w.destMap());
        putOptInt(wb, "dest_x", w.destX());
        putOptInt(wb, "dest_y", w.destY());
        putOptInt(wb, "facing", w.facing());
        if (w.camBounds() != null) wb.put("cam_bounds", TableBinary.hex16(w.camBounds()));
        arr.add(wb.build());
      }
      b.put("warps", arr.build());
    }
    if (!p.cameraPans().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (CameraPanDelta c : p.cameraPans()) {
        JsonObject.Builder cb = JsonObject.builder().singleLine().put("op", c.op());
        putOptInt(cb, "index", c.index());
        putOptInt(cb, "tile_x", c.tileX());
        putOptInt(cb, "tile_y", c.tileY());
        putOptInt(cb, "width", c.width());
        putOptInt(cb, "height", c.height());
        if (c.camBounds() != null) cb.put("cam_bounds", TableBinary.hex16(c.camBounds()));
        if (c.mode() != null) cb.put("mode", TableBinary.hex8(c.mode()));
        putOptInt(cb, "param_a", c.paramA());
        putOptInt(cb, "param_b", c.paramB());
        putOptInt(cb, "param_c", c.paramC());
        putOptInt(cb, "param_d", c.paramD());
        if (c.paramE() != null) cb.put("param_e", TableBinary.hex16(c.paramE()));
        arr.add(cb.build());
      }
      b.put("camera_pans", arr.build());
    }
    if (!p.entities().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (EntityDelta e : p.entities()) {
        JsonObject.Builder eb = JsonObject.builder().singleLine().put("op", e.op());
        putOptInt(eb, "index", e.index());
        putOptInt(eb, "tile_x", e.tileX());
        putOptInt(eb, "tile_y", e.tileY());
        if (e.oamCfg() != null) eb.put("oam_cfg", TableBinary.hex8(e.oamCfg()));
        if (e.actor() != null) eb.put("actor", e.actor());
        if (e.entityType() != null) eb.put("entity_type", TableBinary.hex8(e.entityType()));
        if (e.rewardFlag() != null) eb.put("reward_flag", TableBinary.hex8(e.rewardFlag()));
        if (e.enemyParam() != null) eb.put("enemy_param", TableBinary.hex8(e.enemyParam()));
        arr.add(eb.build());
      }
      b.put("entities", arr.build());
    }
    if (!p.chests().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (ChestDelta c : p.chests()) {
        JsonObject.Builder cb = JsonObject.builder().singleLine().put("op", c.op());
        putOptInt(cb, "index", c.index());
        putOptInt(cb, "tile_x", c.tileX());
        putOptInt(cb, "tile_y", c.tileY());
        if (c.flag() != null) cb.put("flag", c.flag());
        if (c.item() != null) cb.put("item", c.item());
        arr.add(cb.build());
      }
      b.put("chests", arr.build());
    }
    if (!p.tileSwaps().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (TileSwapDelta ts : p.tileSwaps()) {
        JsonObject.Builder tb = JsonObject.builder().singleLine().put("op", ts.op());
        if (ts.id() != null) tb.put("id", ts.id());
        putOptInt(tb, "layer", ts.layer());
        putOptInt(tb, "src_tile_x", ts.srcTileX());
        putOptInt(tb, "src_tile_y", ts.srcTileY());
        putOptInt(tb, "dst_tile_x", ts.dstTileX());
        putOptInt(tb, "dst_tile_y", ts.dstTileY());
        putOptInt(tb, "width", ts.width());
        putOptInt(tb, "height", ts.height());
        arr.add(tb.build());
      }
      b.put("tile_swaps", arr.build());
    }
    if (!p.markers().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (MarkerDelta m : p.markers()) {
        JsonObject.Builder mb = JsonObject.builder().singleLine().put("op", m.op());
        if (m.anchor() != null) mb.put("anchor", m.anchor());
        if (m.id() != null) mb.put("id", m.id());
        if (m.kind() != null) mb.put("kind", m.kind());
        putOptInt(mb, "x", m.x());
        putOptInt(mb, "y", m.y());
        putOptInt(mb, "width", m.width());
        putOptInt(mb, "height", m.height());
        arr.add(mb.build());
      }
      b.put("markers", arr.build());
    }
    if (p.sceneMeta() != null && !p.sceneMeta().isEmpty()) {
      JsonObject.Builder sb = JsonObject.builder().singleLine();
      putOptInt(sb, "clear_reward", p.sceneMeta().clearReward());
      if (p.sceneMeta().override()) sb.put("override", true);
      putOptInt(sb, "playable_height_tiles", p.sceneMeta().playableHeightTiles());
      putOptInt(sb, "playable_width_tiles", p.sceneMeta().playableWidthTiles());
      putOptInt(sb, "ppu_preset", p.sceneMeta().ppuPreset());
      b.put("scene_meta", sb.build());
    }
    if (!p.extensionsUsed().isEmpty()) {
      b.put("extensions_used", strArray(p.extensionsUsed()));
    }
    if (!p.extensionsRequired().isEmpty()) {
      b.put("extensions_required", strArray(p.extensionsRequired()));
    }
    return b.build();
  }

  public static MapPatch decode(JsonObject o) {
    o.rejectUnknownKeys(ROOT_KEYS, true);
    String fmt = o.getString("format");
    if (!MapPatchIr.PATCH_FORMAT_V1.equals(fmt)) {
      throw new IllegalArgumentException("Unsupported map patch format: " + fmt);
    }
    String targetMap = o.getString("target_map");
    String rawScope = o.getOptionalString("scope");
    String scope = rawScope != null ? rawScope : "local";
    List<LayoutOp> layoutOps = decodeLayoutOps(o.getOptionalArray("layout_ops"));
    List<CellPatch> bg1Cells = decodeCells(o.getOptionalArray("bg1_cells"));
    List<RectFillPatch> bg1Rects = decodeRects(o.getOptionalArray("bg1_rects"));
    List<CellPatch> bg2Cells = decodeCells(o.getOptionalArray("bg2_cells"));
    List<RectFillPatch> bg2Rects = decodeRects(o.getOptionalArray("bg2_rects"));

    List<MetatileCollisionPatch> mtCols = new ArrayList<>();
    JsonArray mcArr = o.getOptionalArray("metatile_collisions");
    if (mcArr != null) {
      for (JsonValue v : mcArr) {
        JsonObject m = v.asObject();
        mtCols.add(
            new MetatileCollisionPatch(
                m.getString("layer"), m.getInt("metatile"), m.getInt("collision")));
      }
    }

    List<WarpDelta> warps = new ArrayList<>();
    JsonArray wArr = o.getOptionalArray("warps");
    if (wArr != null) {
      for (JsonValue v : wArr) {
        JsonObject w = v.asObject();
        warps.add(
            new WarpDelta(
                w.getString("op"),
                optInt(w, "index"),
                optInt(w, "tile_x"),
                optInt(w, "tile_y"),
                optInt(w, "width"),
                optInt(w, "height"),
                w.getOptionalString("dest_map"),
                optInt(w, "dest_x"),
                optInt(w, "dest_y"),
                optInt(w, "facing"),
                optHex(w, "cam_bounds", 0xFFFF)));
      }
    }

    List<CameraPanDelta> pans = new ArrayList<>();
    JsonArray pArr = o.getOptionalArray("camera_pans");
    if (pArr != null) {
      for (JsonValue v : pArr) {
        JsonObject c = v.asObject();
        pans.add(
            new CameraPanDelta(
                c.getString("op"),
                optInt(c, "index"),
                optInt(c, "tile_x"),
                optInt(c, "tile_y"),
                optInt(c, "width"),
                optInt(c, "height"),
                optHex(c, "cam_bounds", 0xFFFF),
                optHex(c, "mode", 0xFF),
                optInt(c, "param_a"),
                optInt(c, "param_b"),
                optInt(c, "param_c"),
                optInt(c, "param_d"),
                optHex(c, "param_e", 0xFFFF)));
      }
    }

    List<EntityDelta> entities = new ArrayList<>();
    JsonArray eArr = o.getOptionalArray("entities");
    if (eArr != null) {
      for (JsonValue v : eArr) {
        JsonObject e = v.asObject();
        entities.add(
            new EntityDelta(
                e.getString("op"),
                optInt(e, "index"),
                optInt(e, "tile_x"),
                optInt(e, "tile_y"),
                optHex(e, "oam_cfg", 0xFF),
                e.getOptionalString("actor"),
                optHex(e, "entity_type", 0xFF),
                optHex(e, "reward_flag", 0xFF),
                optHex(e, "enemy_param", 0xFF)));
      }
    }

    List<ChestDelta> chests = new ArrayList<>();
    JsonArray cArr = o.getOptionalArray("chests");
    if (cArr != null) {
      for (JsonValue v : cArr) {
        JsonObject c = v.asObject();
        chests.add(
            new ChestDelta(
                c.getString("op"),
                optInt(c, "index"),
                optInt(c, "tile_x"),
                optInt(c, "tile_y"),
                c.getOptionalString("flag"),
                c.getOptionalString("item")));
      }
    }

    List<TileSwapDelta> swaps = new ArrayList<>();
    JsonArray sArr = o.getOptionalArray("tile_swaps");
    if (sArr != null) {
      for (JsonValue v : sArr) {
        JsonObject ts = v.asObject();
        swaps.add(
            new TileSwapDelta(
                ts.getString("op"),
                ts.getOptionalString("id"),
                optInt(ts, "layer"),
                optInt(ts, "src_tile_x"),
                optInt(ts, "src_tile_y"),
                optInt(ts, "dst_tile_x"),
                optInt(ts, "dst_tile_y"),
                optInt(ts, "width"),
                optInt(ts, "height")));
      }
    }

    List<MarkerDelta> markers = new ArrayList<>();
    JsonArray mArr = o.getOptionalArray("markers");
    if (mArr != null) {
      for (JsonValue v : mArr) {
        JsonObject m = v.asObject();
        String kind = m.getOptionalString("kind");
        String anchor = m.getOptionalString("anchor");
        Integer w = optInt(m, "width");
        if (w == null && m.containsKey("width_tiles")) {
          w = Integer.valueOf(m.getInt("width_tiles") * 16);
        }
        Integer h = optInt(m, "height");
        if (h == null && m.containsKey("height_tiles")) {
          h = Integer.valueOf(m.getInt("height_tiles") * 16);
        }
        boolean isZone =
            "zone".equalsIgnoreCase(kind)
                || (w != null && w.intValue() > 0)
                || (h != null && h.intValue() > 0);
        boolean isFeet = "feet".equalsIgnoreCase(anchor);
        Integer x = optInt(m, "x");
        if (x == null && m.containsKey("tile_x")) {
          x = Integer.valueOf(m.getInt("tile_x") * 16 + (isZone ? 0 : 8));
        }
        Integer y = optInt(m, "y");
        if (y == null && m.containsKey("tile_y")) {
          y = Integer.valueOf(m.getInt("tile_y") * 16 + (!isZone && isFeet ? 16 : 0));
        }
        markers.add(
            new MarkerDelta(
                m.getString("op"),
                m.getOptionalString("id"),
                x,
                y,
                w,
                h,
                kind,
                anchor));
      }
    }

    SceneMetaPatch sm = null;
    JsonObject smObj = o.getOptionalObject("scene_meta");
    if (smObj != null) {
      sm =
          new SceneMetaPatch(
              optInt(smObj, "ppu_preset"),
              optInt(smObj, "clear_reward"),
              optInt(smObj, "playable_width_tiles"),
              optInt(smObj, "playable_height_tiles"),
              smObj.getOptionalBool("override", false));
    }

    JsonArray eu = o.getOptionalArray("extensions_used");
    JsonArray er = o.getOptionalArray("extensions_required");
    return new MapPatch(
        targetMap,
        scope,
        layoutOps,
        bg1Cells,
        bg1Rects,
        bg2Cells,
        bg2Rects,
        mtCols,
        warps,
        pans,
        entities,
        chests,
        swaps,
        markers,
        sm,
        eu != null ? eu.asStringList() : Collections.emptyList(),
        er != null ? er.asStringList() : Collections.emptyList());
  }

  private static JsonArray encodeLayoutOps(List<LayoutOp> list) {
    JsonArray.Builder arr = JsonArray.builder();
    for (LayoutOp lo : list) {
      boolean hasRules = lo.rules() != null && !lo.rules().isEmpty();
      JsonObject.Builder lb = JsonObject.builder();
      if (!hasRules) {
        lb.singleLine();
      }
      lb.put("layer", lo.layer()).put("op", lo.op());
      putOptInt(lb, "width_screens", lo.widthScreens());
      putOptInt(lb, "height_screens", lo.heightScreens());
      putOptInt(lb, "fill", lo.fillMetatile());
      putOptInt(lb, "src_x", lo.srcX());
      putOptInt(lb, "src_y", lo.srcY());
      putOptInt(lb, "width", lo.width());
      putOptInt(lb, "height", lo.height());
      if ("auto_bg2".equals(lo.op())) {
        putOptInt(lb, "x", lo.dstX());
        putOptInt(lb, "y", lo.dstY());
      } else {
        putOptInt(lb, "dst_x", lo.dstX());
        putOptInt(lb, "dst_y", lo.dstY());
      }
      putOptInt(lb, "at", lo.at());
      putOptInt(lb, "count", lo.count());
      putOptInt(lb, "copy_from", lo.copyFrom());
      putOptInt(lb, "copy_width", lo.copyWidth());
      putOptInt(lb, "y_start", lo.yStart());
      putOptInt(lb, "y_end", lo.yEnd());
      if (lo.pattern() != null) {
        JsonArray.Builder rows = JsonArray.builder();
        for (List<Integer> r : lo.pattern()) {
          JsonArray.Builder rb = JsonArray.builder();
          for (Integer cell : r) rb.add(cell.intValue());
          rows.add(rb.build());
        }
        lb.put("pattern", rows.build());
      }
      putOptInt(lb, "anchor_x", lo.anchorX());
      putOptInt(lb, "anchor_y", lo.anchorY());
      putOptInt(lb, "min_x", lo.minX());
      putOptInt(lb, "max_x", lo.maxX());
      putOptInt(lb, "min_y", lo.minY());
      putOptInt(lb, "max_y", lo.maxY());
      putOptInt(lb, "dx", lo.dx());
      putOptInt(lb, "dy", lo.dy());
      putOptInt(lb, "stretch_zones_at_x", lo.stretchZonesAtX());
      if (lo.clearBg2()) lb.put("clear_bg2", true);
      putOptInt(lb, "shut_doors", lo.shutDoors());
      if (hasRules) {
        JsonArray.Builder rArr = JsonArray.builder();
        for (AutoBg2Rule rule : lo.rules()) {
          JsonObject.Builder rb = JsonObject.builder().singleLine();
          rb.put("bg1_any", intArray(rule.bg1Any()));
          if (!rule.belowBg1Any().isEmpty()) {
            rb.put("below_bg1_any", intArray(rule.belowBg1Any()));
          }
          if (!rule.aboveBg1Any().isEmpty()) {
            rb.put("above_bg1_any", intArray(rule.aboveBg1Any()));
          }
          JsonArray.Builder patRows = JsonArray.builder();
          for (int[] row : rule.bg2Pattern()) {
            JsonArray.Builder pr = JsonArray.builder();
            for (int cell : row) pr.add(cell);
            patRows.add(pr.build());
          }
          rb.put("bg2_pattern", patRows.build());
          if (rule.onlyIfBg2Zero()) {
            rb.put("only_if_bg2_zero", true);
          }
          rArr.add(rb.build());
        }
        lb.put("rules", rArr.build());
      }
      arr.add(lb.build());
    }
    return arr.build();
  }

  private static List<LayoutOp> decodeLayoutOps(JsonArray arr) {
    if (arr == null) return Collections.emptyList();
    List<LayoutOp> out = new ArrayList<>(arr.size());
    for (JsonValue v : arr) {
      JsonObject o = v.asObject();
      List<List<Integer>> pattern = null;
      JsonArray patArr = o.getOptionalArray("pattern");
      if (patArr != null) {
        pattern = new ArrayList<>(patArr.size());
        for (JsonValue rv : patArr) {
          JsonArray rowArr = rv.asArray();
          List<Integer> row = new ArrayList<>(rowArr.size());
          for (JsonValue cv : rowArr) row.add(Integer.valueOf(parseMetatileValue(cv, "pattern")));
          pattern.add(row);
        }
      }
      Integer dstX = optInt(o, "dst_x");
      if (dstX == null) dstX = optInt(o, "x");
      Integer dstY = optInt(o, "dst_y");
      if (dstY == null) dstY = optInt(o, "y");
      Integer fill = optInt(o, "fill");
      if (fill == null) fill = optInt(o, "fill_metatile");
      boolean clearBg2 = o.getOptionalBool("clear_bg2", false);
      Integer shutDoors = optHex(o, "shut_doors", 0xFF);
      List<AutoBg2Rule> rules = decodeAutoBg2Rules(o.getOptionalArray("rules"));
      out.add(
          new LayoutOp(
              o.getString("op"),
              o.getOptionalString("layer"),
              optInt(o, "width_screens"),
              optInt(o, "height_screens"),
              fill,
              optInt(o, "src_x"),
              optInt(o, "src_y"),
              optInt(o, "width"),
              optInt(o, "height"),
              dstX,
              dstY,
              optInt(o, "at"),
              optInt(o, "count"),
              optInt(o, "copy_from"),
              optInt(o, "copy_width"),
              optInt(o, "y_start"),
              optInt(o, "y_end"),
              pattern,
              optInt(o, "anchor_x"),
              optInt(o, "anchor_y"),
              optInt(o, "min_x"),
              optInt(o, "max_x"),
              optInt(o, "min_y"),
              optInt(o, "max_y"),
              optInt(o, "dx"),
              optInt(o, "dy"),
              optInt(o, "stretch_zones_at_x"),
              clearBg2,
              shutDoors,
              rules));
    }
    return out;
  }

  private static List<AutoBg2Rule> decodeAutoBg2Rules(JsonArray arr) {
    if (arr == null) return null;
    List<AutoBg2Rule> out = new ArrayList<>(arr.size());
    for (JsonValue v : arr) {
      JsonObject r = v.asObject();
      List<Integer> bg1Any = decodeMetatileList(r.getArray("bg1_any"), "bg1_any");
      List<Integer> below = decodeMetatileList(r.getOptionalArray("below_bg1_any"), "below_bg1_any");
      List<Integer> above = decodeMetatileList(r.getOptionalArray("above_bg1_any"), "above_bg1_any");
      JsonArray patArr = r.getArray("bg2_pattern");
      int[][] pat = new int[patArr.size()][];
      for (int rowIdx = 0; rowIdx < patArr.size(); rowIdx++) {
        JsonArray rowArr = patArr.get(rowIdx).asArray();
        int[] row = new int[rowArr.size()];
        for (int colIdx = 0; colIdx < rowArr.size(); colIdx++) {
          row[colIdx] = parseMetatileValue(rowArr.get(colIdx), "bg2_pattern");
        }
        pat[rowIdx] = row;
      }
      boolean onlyIfBg2Zero = r.getOptionalBool("only_if_bg2_zero", false);
      out.add(new AutoBg2Rule(bg1Any, below, above, pat, onlyIfBg2Zero));
    }
    return out;
  }

  private static List<Integer> decodeMetatileList(JsonArray arr, String field) {
    if (arr == null) return Collections.emptyList();
    List<Integer> out = new ArrayList<>(arr.size());
    for (JsonValue v : arr) {
      out.add(Integer.valueOf(parseMetatileValue(v, field)));
    }
    return out;
  }

  private static int parseMetatileValue(JsonValue v, String field) {
    if (v.isInt()) return v.asInt();
    return TableBinary.parseHex(v.asString(), 0xFF, field);
  }

  private static JsonArray intArray(List<Integer> list) {
    JsonArray.Builder b = JsonArray.builder();
    for (Integer i : list) b.add(i.intValue());
    return b.build();
  }

  private static JsonArray encodeCells(List<CellPatch> list) {
    JsonArray.Builder arr = JsonArray.builder();
    for (CellPatch c : list) {
      arr.add(
          JsonObject.builder()
              .singleLine()
              .put("metatile", c.metatile())
              .put("x", c.x())
              .put("y", c.y())
              .build());
    }
    return arr.build();
  }

  private static List<CellPatch> decodeCells(JsonArray arr) {
    if (arr == null) return Collections.emptyList();
    List<CellPatch> out = new ArrayList<>(arr.size());
    for (JsonValue v : arr) {
      JsonObject o = v.asObject();
      out.add(new CellPatch(o.getInt("x"), o.getInt("y"), o.getInt("metatile")));
    }
    return out;
  }

  private static JsonArray encodeRects(List<RectFillPatch> list) {
    JsonArray.Builder arr = JsonArray.builder();
    for (RectFillPatch r : list) {
      arr.add(
          JsonObject.builder()
              .singleLine()
              .put("height", r.height())
              .put("metatile", r.metatile())
              .put("width", r.width())
              .put("x", r.x())
              .put("y", r.y())
              .build());
    }
    return arr.build();
  }

  private static List<RectFillPatch> decodeRects(JsonArray arr) {
    if (arr == null) return Collections.emptyList();
    List<RectFillPatch> out = new ArrayList<>(arr.size());
    for (JsonValue v : arr) {
      JsonObject o = v.asObject();
      out.add(
          new RectFillPatch(
              o.getInt("x"),
              o.getInt("y"),
              o.getInt("width"),
              o.getInt("height"),
              o.getInt("metatile")));
    }
    return out;
  }

  private static JsonArray strArray(List<String> list) {
    JsonArray.Builder b = JsonArray.builder();
    for (String s : list) b.add(s);
    return b.build();
  }

  private static void putOptInt(JsonObject.Builder b, String k, Integer v) {
    if (v != null) b.put(k, v.intValue());
  }

  private static Integer optInt(JsonObject o, String k) {
    JsonValue v = o.get(k);
    return v == null || v.isNull() ? null : Integer.valueOf(v.asInt());
  }

  private static Integer optHex(JsonObject o, String k, int max) {
    JsonValue v = o.get(k);
    if (v == null || v.isNull()) return null;
    if (v.isInt()) return Integer.valueOf(v.asInt());
    return Integer.valueOf(TableBinary.parseHex(v.asString(), max, k));
  }
}
