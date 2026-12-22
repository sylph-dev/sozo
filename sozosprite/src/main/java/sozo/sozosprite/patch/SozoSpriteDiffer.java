package sozo.sozosprite.patch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.SpriteAnimation;
import sozo.sozosprite.ir.SpritePatchIr.AnimationPatch;
import sozo.sozosprite.ir.SpritePatchIr.FramePatch;
import sozo.sozosprite.ir.SpritePatchIr.PaletteColorOverride;
import sozo.sozosprite.ir.SpritePatchIr.SpritePatch;

/** A patch never serializes original OAM pieces, palette rows, or frame bytes. */
public final class SozoSpriteDiffer {
  private SozoSpriteDiffer() {}

  public static SpritePatch diff(ActorSprite base, ActorSprite edited) {
    return diff(
        base, edited, Collections.emptySet(), Collections.emptyMap(), Collections.emptyMap());
  }

  /** painted contains IDs whose PNG indices changed in-place, independently of IR metadata. */
  public static SpritePatch diff(
      ActorSprite base,
      ActorSprite edited,
      Set<String> painted,
      Map<String, int[]> basePalettes,
      Map<String, int[]> editedPalettes) {
    if (!base.slug().equals(edited.slug())
        || !base.spriteSetId().equals(edited.spriteSetId())
        || base.canvasWidth() != edited.canvasWidth()
        || base.canvasHeight() != edited.canvasHeight()
        || base.originX() != edited.originX()
        || base.originY() != edited.originY()) {
      throw new IllegalArgumentException("Cannot diff different actors or canvas geometry");
    }
    if (!edited.frames().keySet().containsAll(base.frames().keySet())
        || edited.animations().size() < base.animations().size()) {
      throw new IllegalArgumentException("Sparse patches cannot delete frames or animations");
    }
    List<PaletteColorOverride> colors = new ArrayList<>();
    for (var entry : editedPalettes.entrySet()) {
      int[] before = basePalettes.get(entry.getKey()), after = entry.getValue();
      if (before == null || before.length != after.length) {
        throw new IllegalArgumentException("Palette layout changed: " + entry.getKey());
      }
      for (int i = 0; i < before.length; i++) {
        if (before[i] != after[i])
          colors.add(new PaletteColorOverride(entry.getKey(), i / 16, i % 16, after[i]));
      }
    }
    List<FramePatch> frames = new ArrayList<>();
    for (var frame : edited.frames().values()) {
      var old = base.frames().get(frame.id());
      boolean add = old == null;
      boolean paint =
          add
              || painted.contains(frame.id())
              || !Objects.equals(frame.imagePath(), old.imagePath())
              || !Objects.equals(frame.origCanvasSha256(), old.origCanvasSha256());
      if (paint && frame.imagePath() == null)
        throw new IllegalArgumentException("Missing PNG: " + frame.id());
      var row =
          add || frame.defaultPaletteRow() != old.defaultPaletteRow()
              ? frame.defaultPaletteRow()
              : null;
      var priority =
          add || frame.defaultPriority() != old.defaultPriority() ? frame.defaultPriority() : null;
      if (!paint
          && !old.oamPieces().equals(frame.oamPieces())
          && !SozoSpritePatchApplier.attributes(old.oamPieces(), row, priority)
              .equals(frame.oamPieces())) {
        throw new IllegalArgumentException(
            "Manual OAM cannot be distributed in a sparse patch: " + frame.id());
      }
      var anchor = add || !frame.anchor().equals(old.anchor()) ? frame.anchor() : null;
      var fp = add || !frame.footprint().equals(old.footprint()) ? frame.footprint() : null;
      var hb = add || !frame.hurtbox().equals(old.hurtbox()) ? frame.hurtbox() : null;
      if (paint || row != null || priority != null || anchor != null || fp != null || hb != null) {
        frames.add(
            new FramePatch(
                add ? "add" : "replace",
                frame.id(),
                paint ? frame.imagePath() : null,
                row,
                priority,
                anchor,
                fp,
                hb));
      }
    }
    List<AnimationPatch> animations = new ArrayList<>();
    Map<Integer, SpriteAnimation> before = new HashMap<>();
    for (var anim : base.animations()) before.put(anim.index(), anim);
    for (var anim : edited.animations()) {
      var previous = before.remove(anim.index());
      boolean add = previous == null;
      if (!anim.equals(previous)) {
        animations.add(
            new AnimationPatch(add ? "add" : "replace", anim.index(), anim.name(), anim.steps()));
      }
    }
    if (!before.isEmpty())
      throw new IllegalArgumentException("Sparse patches cannot delete animations");
    return new SpritePatch(
        base.spriteSetId(),
        base.slug(),
        "shared",
        colors,
        frames,
        animations,
        edited.extensionsUsed(),
        edited.extensionsRequired());
  }
}
