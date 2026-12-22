package sozo.sozosprite.lift;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import sozo.sozosprite.ir.SpriteGeometry.Anchor;
import sozo.sozosprite.ir.SpriteGeometry.Footprint;
import sozo.sozosprite.ir.SpriteGeometry.Hurtbox;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;
import sozo.sozosprite.ir.SpriteIr;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.AnimStepRef;
import sozo.sozosprite.ir.SpriteIr.PaletteSliceRef;
import sozo.sozosprite.ir.SpriteIr.SpriteAnimation;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.ir.SpriteIr.SpritePackManifest;

/**
 * Canonical JSON codec for {@code packs/<id>.pack.json} ({@code sozo-sprite-pack/1}) and {@code
 * actors/<slug>/actor.sprite.json} ({@code sozo-sprite/1}). Output uses Kintsugi canonical
 * formatting (UTF-16 sorted keys, 2-space indent, LF) with single-line leaf structs.
 */
public final class SpriteActorJson {
  private static final Set<String> PACK_KEYS =
      keys("format", "id", "sprite_set_id", "atom_id", "vram_mode", "base_addr", "compression",
          "obj_sheets", "obj_palettes", "members");
  private static final Set<String> SLICE_KEYS =
      keys("palette", "dst_cgram_col", "src_start_col", "src_end_col");
  private static final Set<String> ACTOR_KEYS =
      keys("format", "slug", "symbol", "pack_id", "sprite_set_id", "vram_mode", "canvas",
          "palette_rows", "animations", "frames", "extensions_used", "extensions_required");
  private static final Set<String> CANVAS_KEYS = keys("width", "height", "origin_x", "origin_y");
  private static final Set<String> ANIM_KEYS = keys("name", "index", "steps");
  private static final Set<String> STEP_KEYS = keys("frame", "ticks");
  private static final Set<String> FRAME_KEYS =
      keys("id", "image", "orig_canvas_sha256", "anchor", "footprint", "hurtbox", "orphan",
          "oam_mode", "default_palette_row", "default_priority", "oam_pieces");
  private static final Set<String> ANCHOR_KEYS = keys("x", "x_hflip", "y", "y_vflip");
  private static final Set<String> BOX_KEYS = keys("dx", "dy", "w", "h");
  private static final Set<String> PIECE_KEYS =
      keys("size", "extra_flags", "x", "x_hflip", "y", "y_vflip", "tile", "palette", "priority",
          "h_flip", "v_flip");

  private SpriteActorJson() {}

  // ------------------------------------------------------------------ pack

  public static JsonObject packToJson(SpritePackManifest p) {
    JsonArray.Builder pals = JsonArray.builder();
    for (PaletteSliceRef s : p.objPalettes()) {
      pals.add(
          JsonObject.builder()
              .singleLine()
              .put("dst_cgram_col", s.dstCgramCol())
              .put("palette", s.paletteAtomId())
              .put("src_end_col", s.srcEndCol())
              .put("src_start_col", s.srcStartCol())
              .build());
    }
    return JsonObject.builder()
        .put("atom_id", p.atomId())
        .put("base_addr", String.format(Locale.ROOT, "0x%04x", p.baseAddr16()))
        .put("compression", p.compression())
        .put("format", SpriteIr.PACK_FORMAT_V1)
        .put("id", p.id())
        .put("members", JsonArray.ofStrings(p.memberActorSlugs()))
        .put("obj_palettes", pals.build())
        .put("obj_sheets", JsonArray.ofStrings(p.objSheetIds()))
        .put("sprite_set_id", p.spriteSetId())
        .put("vram_mode", p.vramMode())
        .build();
  }

  public static String encodePack(SpritePackManifest p) {
    return JsonCanonical.format(packToJson(p));
  }

  public static SpritePackManifest packFromJson(JsonObject o) {
    o.rejectUnknownKeys(PACK_KEYS, true);
    requireFormat(o, SpriteIr.PACK_FORMAT_V1);
    List<PaletteSliceRef> pals = new ArrayList<>();
    JsonArray pa = o.getOptionalArray("obj_palettes");
    if (pa != null) {
      for (JsonValue v : pa) {
        JsonObject so = v.asObject();
        so.rejectUnknownKeys(SLICE_KEYS, true);
        pals.add(
            new PaletteSliceRef(
                so.getString("palette"),
                so.getInt("dst_cgram_col"),
                so.getInt("src_start_col"),
                so.getInt("src_end_col")));
      }
    }
    return new SpritePackManifest(
        o.getString("id"),
        o.getString("sprite_set_id"),
        o.getString("atom_id"),
        o.getOptionalString("vram_mode"),
        parseHex(o.getString("base_addr")),
        o.getOptionalString("compression"),
        strings(o.getOptionalArray("obj_sheets")),
        pals,
        strings(o.getOptionalArray("members")));
  }

  public static SpritePackManifest decodePack(String json) {
    return packFromJson(JsonParser.parseObject(json));
  }

  public static void writePack(Path path, SpritePackManifest p) throws IOException {
    writeText(path, encodePack(p));
  }

  public static SpritePackManifest readPack(Path path) throws IOException {
    return packFromJson(JsonParser.parseObject(path));
  }

  // ------------------------------------------------------------------ actor

  public static JsonObject actorToJson(ActorSprite a) {
    JsonObject.Builder rows = JsonObject.builder().singleLine();
    for (Map.Entry<String, Integer> e : a.paletteRows().entrySet()) {
      rows.put(e.getKey(), e.getValue());
    }
    JsonArray.Builder anims = JsonArray.builder();
    for (SpriteAnimation an : a.animations()) {
      JsonArray.Builder steps = JsonArray.builder();
      for (AnimStepRef s : an.steps()) {
        steps.add(JsonObject.builder().singleLine().put("frame", s.frameId()).put("ticks", s.ticks()).build());
      }
      anims.add(
          JsonObject.builder()
              .put("index", an.index())
              .put("name", an.name())
              .put("steps", steps.build())
              .build());
    }
    JsonArray.Builder frames = JsonArray.builder();
    for (SpriteFrame f : a.frames().values()) {
      frames.add(frameToJson(f));
    }
    return JsonObject.builder()
        .put("animations", anims.build())
        .put(
            "canvas",
            JsonObject.builder()
                .singleLine()
                .put("height", a.canvasHeight())
                .put("origin_x", a.originX())
                .put("origin_y", a.originY())
                .put("width", a.canvasWidth())
                .build())
        .put("extensions_required", JsonArray.ofStrings(a.extensionsRequired()))
        .put("extensions_used", JsonArray.ofStrings(a.extensionsUsed()))
        .put("format", SpriteIr.ACTOR_FORMAT_V1)
        .put("frames", frames.build())
        .put("pack_id", a.packId())
        .put("palette_rows", rows.build())
        .put("slug", a.slug())
        .put("sprite_set_id", a.spriteSetId())
        .put("symbol", a.symbol())
        .put("vram_mode", a.vramMode())
        .build();
  }

  private static JsonObject frameToJson(SpriteFrame f) {
    Anchor an = f.anchor();
    Footprint fp = f.footprint();
    Hurtbox hb = f.hurtbox();
    JsonArray.Builder pcs = JsonArray.builder();
    for (Piece p : f.oamPieces()) {
      pcs.add(pieceToJson(p));
    }
    JsonObject.Builder b =
        JsonObject.builder()
            .put(
                "anchor",
                JsonObject.builder()
                    .singleLine()
                    .put("x", an.x())
                    .put("x_hflip", an.xHFlip())
                    .put("y", an.y())
                    .put("y_vflip", an.yVFlip())
                    .build())
            .put("default_palette_row", f.defaultPaletteRow())
            .put("default_priority", f.defaultPriority())
            .put("footprint", box(fp.dx(), fp.dy(), fp.width(), fp.height()))
            .put("hurtbox", box(hb.dx(), hb.dy(), hb.width(), hb.height()))
            .put("id", f.id())
            .put("oam_mode", f.oamMode())
            .put("oam_pieces", pcs.build());
    if (f.imagePath() != null) {
      b.put("image", f.imagePath());
    }
    if (f.origCanvasSha256() != null) {
      b.put("orig_canvas_sha256", f.origCanvasSha256());
    }
    if (f.orphan()) {
      b.put("orphan", true);
    }
    return b.build();
  }

  /** Kintsugi-compatible piece JSON ({@code sprite-set/0} key names). */
  public static JsonObject pieceToJson(Piece p) {
    JsonObject.Builder pb =
        JsonObject.builder()
            .singleLine()
            .put("h_flip", p.hFlip())
            .put("palette", p.palette())
            .put("priority", p.priority())
            .put("size", p.sizePx())
            .put("tile", p.tile())
            .put("v_flip", p.vFlip())
            .put("x", p.x())
            .put("x_hflip", p.xHFlip())
            .put("y", p.y())
            .put("y_vflip", p.yVFlip());
    if (p.extraFlags() != 0) {
      pb.put("extra_flags", p.extraFlags());
    }
    return pb.build();
  }

  public static Piece pieceFromJson(JsonObject po) {
    po.rejectUnknownKeys(PIECE_KEYS, true);
    return new Piece(
        po.getInt("size"),
        po.getOptionalInt("extra_flags", 0),
        po.getInt("x"),
        po.getInt("x_hflip"),
        po.getInt("y"),
        po.getInt("y_vflip"),
        po.getInt("tile"),
        po.getInt("palette"),
        po.getInt("priority"),
        po.getBool("h_flip"),
        po.getBool("v_flip"));
  }

  public static String encodeActor(ActorSprite a) {
    return JsonCanonical.format(actorToJson(a));
  }

  public static ActorSprite actorFromJson(JsonObject o) {
    o.rejectUnknownKeys(ACTOR_KEYS, true);
    requireFormat(o, SpriteIr.ACTOR_FORMAT_V1);
    JsonObject cv = o.getObject("canvas");
    cv.rejectUnknownKeys(CANVAS_KEYS, false);
    Map<String, Integer> rows = new LinkedHashMap<>();
    JsonObject ro = o.getOptionalObject("palette_rows");
    if (ro != null) {
      for (Map.Entry<String, JsonValue> e : ro.entries()) {
        rows.put(e.getKey(), e.getValue().asInt());
      }
    }
    List<SpriteAnimation> anims = new ArrayList<>();
    JsonArray aa = o.getOptionalArray("animations");
    if (aa != null) {
      for (JsonValue v : aa) {
        JsonObject ao = v.asObject();
        ao.rejectUnknownKeys(ANIM_KEYS, true);
        List<AnimStepRef> steps = new ArrayList<>();
        for (JsonValue sv : ao.getArray("steps")) {
          JsonObject so = sv.asObject();
          so.rejectUnknownKeys(STEP_KEYS, true);
          steps.add(new AnimStepRef(so.getString("frame"), so.getInt("ticks")));
        }
        anims.add(new SpriteAnimation(ao.getString("name"), ao.getInt("index"), steps));
      }
    }
    Map<String, SpriteFrame> frames = new LinkedHashMap<>();
    JsonArray fa = o.getOptionalArray("frames");
    if (fa != null) {
      for (JsonValue v : fa) {
        SpriteFrame f = frameFromJson(v.asObject());
        if (frames.put(f.id(), f) != null) {
          throw new IllegalArgumentException("duplicate frame id " + f.id());
        }
      }
    }
    return new ActorSprite(
        o.getString("slug"),
        o.getString("symbol"),
        o.getString("pack_id"),
        o.getString("sprite_set_id"),
        o.getOptionalString("vram_mode"),
        cv.getInt("width"),
        cv.getInt("height"),
        cv.getInt("origin_x"),
        cv.getInt("origin_y"),
        rows,
        anims,
        frames,
        strings(o.getOptionalArray("extensions_used")),
        strings(o.getOptionalArray("extensions_required")));
  }

  private static SpriteFrame frameFromJson(JsonObject fo) {
    fo.rejectUnknownKeys(FRAME_KEYS, true);
    JsonObject ano = fo.getObject("anchor");
    ano.rejectUnknownKeys(ANCHOR_KEYS, false);
    JsonObject fpo = fo.getObject("footprint");
    fpo.rejectUnknownKeys(BOX_KEYS, false);
    JsonObject hbo = fo.getObject("hurtbox");
    hbo.rejectUnknownKeys(BOX_KEYS, false);
    List<Piece> pieces = new ArrayList<>();
    JsonArray pa = fo.getOptionalArray("oam_pieces");
    if (pa != null) {
      for (JsonValue v : pa) {
        pieces.add(pieceFromJson(v.asObject()));
      }
    }
    return new SpriteFrame(
        fo.getString("id"),
        fo.getOptionalString("image"),
        fo.getOptionalString("orig_canvas_sha256"),
        new Anchor(ano.getInt("x"), ano.getInt("x_hflip"), ano.getInt("y"), ano.getInt("y_vflip")),
        new Footprint(fpo.getInt("dx"), fpo.getInt("dy"), fpo.getInt("w"), fpo.getInt("h")),
        new Hurtbox(hbo.getInt("dx"), hbo.getInt("dy"), hbo.getInt("w"), hbo.getInt("h")),
        fo.getOptionalBool("orphan", false),
        fo.getOptionalString("oam_mode"),
        fo.getOptionalInt("default_palette_row", 0),
        fo.getOptionalInt("default_priority", 0),
        pieces);
  }

  public static ActorSprite decodeActor(String json) {
    return actorFromJson(JsonParser.parseObject(json));
  }

  public static void writeActor(Path path, ActorSprite a) throws IOException {
    writeText(path, encodeActor(a));
  }

  public static ActorSprite readActor(Path path) throws IOException {
    return actorFromJson(JsonParser.parseObject(path));
  }

  // ------------------------------------------------------------------ helpers

  private static JsonObject box(int dx, int dy, int w, int h) {
    return JsonObject.builder().singleLine().put("dx", dx).put("dy", dy).put("h", h).put("w", w).build();
  }

  private static void requireFormat(JsonObject o, String expected) {
    String f = o.getString("format");
    if (!expected.equals(f)) {
      throw new IllegalArgumentException("Unsupported format: expected " + expected + ", got " + f);
    }
  }

  static int parseHex(String s) {
    String t = s.trim().toLowerCase(Locale.ROOT);
    if (t.startsWith("0x")) {
      t = t.substring(2);
    } else if (t.startsWith("$")) {
      t = t.substring(1);
    }
    return Integer.parseInt(t, 16);
  }

  private static List<String> strings(JsonArray a) {
    return a == null ? Collections.emptyList() : a.asStringList();
  }

  static void writeText(Path path, String text) throws IOException {
    Path parent = path.toAbsolutePath().normalize().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.write(path, text.getBytes(StandardCharsets.UTF_8));
  }

  private static Set<String> keys(String... k) {
    return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(k)));
  }
}
