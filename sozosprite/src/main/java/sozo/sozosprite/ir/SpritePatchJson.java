package sozo.sozosprite.ir;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import sozo.kintsugi.codec.palette.Bgr555;
import sozo.sozosprite.ir.SpriteGeometry.Anchor;
import sozo.sozosprite.ir.SpriteGeometry.Footprint;
import sozo.sozosprite.ir.SpriteGeometry.Hurtbox;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonValue;
import sozo.sozosprite.ir.SpriteIr.AnimStepRef;
import sozo.sozosprite.ir.SpritePatchIr.AnimationPatch;
import sozo.sozosprite.ir.SpritePatchIr.FramePatch;
import sozo.sozosprite.ir.SpritePatchIr.PaletteColorOverride;
import sozo.sozosprite.ir.SpritePatchIr.SpritePatch;

/** Canonical RFC 8259 JSON encoder/decoder for {@link SpritePatchIr.SpritePatch}. */
public final class SpritePatchJson {
  private static final Set<String> ROOT_KEYS =
      new HashSet<>(
          Arrays.asList(
              "animation_patches",
              "extensions_required",
              "extensions_used",
              "format",
              "frame_patches",
              "note",
              "palette_overrides",
              "scope",
              "target_actor",
              "target_sprite_set"));

  private SpritePatchJson() {}

  public static JsonObject encode(SpritePatch p) {
    JsonObject.Builder b =
        JsonObject.builder()
            .put("format", SpritePatchIr.PATCH_FORMAT_V1)
            .put("scope", p.scope())
            .put("target_sprite_set", p.targetSpriteSet());
    if (p.targetActor() != null && !p.targetActor().isEmpty()) {
      b.put("target_actor", p.targetActor());
    }
    if (!p.paletteOverrides().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (PaletteColorOverride po : p.paletteOverrides()) {
        arr.add(
            JsonObject.builder()
                .singleLine()
                .put("bgr555", Bgr555.toHex16(po.bgr555()))
                .put("col", po.col())
                .put("palette", po.paletteAtomId())
                .put("row", po.row())
                .build());
      }
      b.put("palette_overrides", arr.build());
    }
    if (!p.framePatches().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (FramePatch fp : p.framePatches()) {
        JsonObject.Builder fb =
            JsonObject.builder().put("frame_id", fp.frameId()).put("op", fp.op());
        if (fp.imagePath() != null) fb.put("image", fp.imagePath());
        if (fp.paletteRowOverride() != null) fb.put("palette_row", fp.paletteRowOverride().intValue());
        if (fp.priorityOverride() != null) fb.put("priority", fp.priorityOverride().intValue());
        if (fp.anchor() != null) {
          fb.put(
              "anchor",
              JsonObject.builder()
                  .singleLine()
                  .put("x", fp.anchor().x())
                  .put("x_hflip", fp.anchor().xHFlip())
                  .put("y", fp.anchor().y())
                  .put("y_vflip", fp.anchor().yVFlip())
                  .build());
        }
        if (fp.footprint() != null) {
          fb.put(
              "footprint",
              JsonObject.builder()
                  .singleLine()
                  .put("dx", fp.footprint().dx())
                  .put("dy", fp.footprint().dy())
                  .put("h", fp.footprint().height())
                  .put("w", fp.footprint().width())
                  .build());
        }
        if (fp.hurtbox() != null) {
          fb.put(
              "hurtbox",
              JsonObject.builder()
                  .singleLine()
                  .put("dx", fp.hurtbox().dx())
                  .put("dy", fp.hurtbox().dy())
                  .put("h", fp.hurtbox().height())
                  .put("w", fp.hurtbox().width())
                  .build());
        }
        arr.add(fb.build());
      }
      b.put("frame_patches", arr.build());
    }
    if (!p.animationPatches().isEmpty()) {
      JsonArray.Builder arr = JsonArray.builder();
      for (AnimationPatch ap : p.animationPatches()) {
        JsonArray.Builder sb = JsonArray.builder();
        for (AnimStepRef s : ap.steps()) {
          sb.add(
              JsonObject.builder()
                  .singleLine()
                  .put("frame", s.frameId())
                  .put("ticks", s.ticks())
                  .build());
        }
        JsonObject.Builder ab =
            JsonObject.builder()
                .put("anim_index", ap.animIndex())
                .put("op", ap.op())
                .put("steps", sb.build());
        if (ap.name() != null) ab.put("name", ap.name());
        arr.add(ab.build());
      }
      b.put("animation_patches", arr.build());
    }
    if (!p.extensionsUsed().isEmpty()) b.put("extensions_used", strArr(p.extensionsUsed()));
    if (!p.extensionsRequired().isEmpty()) b.put("extensions_required", strArr(p.extensionsRequired()));
    return b.build();
  }

  public static SpritePatch decode(JsonObject o) {
    o.rejectUnknownKeys(ROOT_KEYS, true);
    String fmt = o.getString("format");
    if (!SpritePatchIr.PATCH_FORMAT_V1.equals(fmt)) {
      throw new IllegalArgumentException("Unsupported sprite patch format: " + fmt);
    }
    String targetSet = o.getString("target_sprite_set");
    String targetActor = o.getOptionalString("target_actor");
    String rawScope = o.getOptionalString("scope");
    String scope = rawScope != null ? rawScope : "shared";

    List<PaletteColorOverride> pals = new ArrayList<>();
    JsonArray pArr = o.getOptionalArray("palette_overrides");
    if (pArr != null) {
      for (JsonValue v : pArr) {
        JsonObject po = v.asObject();
        pals.add(
            new PaletteColorOverride(
                po.getString("palette"),
                po.getInt("row"),
                po.getInt("col"),
                Bgr555.parseHex16(po.getString("bgr555"))));
      }
    }

    List<FramePatch> frames = new ArrayList<>();
    JsonArray fArr = o.getOptionalArray("frame_patches");
    if (fArr != null) {
      for (JsonValue v : fArr) {
        JsonObject fo = v.asObject();
        Anchor anc = null;
        JsonObject ao = fo.getOptionalObject("anchor");
        if (ao != null) {
          anc = new Anchor(ao.getInt("x"), ao.getInt("x_hflip"), ao.getInt("y"), ao.getInt("y_vflip"));
        }
        Footprint fp = null;
        JsonObject fpo = fo.getOptionalObject("footprint");
        if (fpo != null) {
          fp = new Footprint(fpo.getInt("dx"), fpo.getInt("dy"), fpo.getInt("w"), fpo.getInt("h"));
        }
        Hurtbox hb = null;
        JsonObject hbo = fo.getOptionalObject("hurtbox");
        if (hbo != null) {
          hb = new Hurtbox(hbo.getInt("dx"), hbo.getInt("dy"), hbo.getInt("w"), hbo.getInt("h"));
        }
        frames.add(
            new FramePatch(
                fo.getString("op"),
                fo.getString("frame_id"),
                fo.getOptionalString("image"),
                optInt(fo, "palette_row"),
                optInt(fo, "priority"),
                anc,
                fp,
                hb));
      }
    }

    List<AnimationPatch> anims = new ArrayList<>();
    JsonArray aArr = o.getOptionalArray("animation_patches");
    if (aArr != null) {
      for (JsonValue v : aArr) {
        JsonObject ao = v.asObject();
        List<AnimStepRef> steps = new ArrayList<>();
        for (JsonValue sv : ao.getArray("steps")) {
          JsonObject so = sv.asObject();
          steps.add(new AnimStepRef(so.getString("frame"), so.getInt("ticks")));
        }
        anims.add(
            new AnimationPatch(
                ao.getString("op"),
                ao.getInt("anim_index"),
                ao.getOptionalString("name"),
                steps));
      }
    }

    JsonArray eu = o.getOptionalArray("extensions_used");
    JsonArray er = o.getOptionalArray("extensions_required");
    return new SpritePatch(
        targetSet,
        targetActor,
        scope,
        pals,
        frames,
        anims,
        eu != null ? eu.asStringList() : Collections.emptyList(),
        er != null ? er.asStringList() : Collections.emptyList());
  }

  private static Integer optInt(JsonObject o, String k) {
    JsonValue v = o.get(k);
    return v == null || v.isNull() ? null : Integer.valueOf(v.asInt());
  }

  private static JsonArray strArr(List<String> list) {
    JsonArray.Builder b = JsonArray.builder();
    for (String s : list) b.add(s);
    return b.build();
  }
}
