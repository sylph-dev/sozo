package sozo.sozosprite.patch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import sozo.sozosprite.ir.SpriteGeometry;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.SpriteAnimation;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.ir.SpritePatchIr.SpritePatch;

/** Pure actor edits. Palette atoms and patch-relative images are resolved by the staging pass. */
public final class SozoSpritePatchApplier {
  private SozoSpritePatchApplier() {}

  public static ActorSprite apply(ActorSprite actor, SpritePatch patch) {
    SozoSpriteValidator.validate(patch);
    if (!actor.spriteSetId().equals(patch.targetSpriteSet())
        || (patch.targetActor() != null && !patch.targetActor().equals(actor.slug()))) {
      throw new IllegalArgumentException("Patch target mismatch: " + actor.slug());
    }
    var frames = new LinkedHashMap<>(actor.frames());
    for (var edit : patch.framePatches()) {
      SpriteFrame old = frames.get(edit.frameId());
      if ("add".equals(edit.op()) != (old == null)) {
        throw new IllegalArgumentException("Cannot " + edit.op() + " frame " + edit.frameId());
      }
      if (old == null) {
        if (edit.imagePath() == null
            || edit.anchor() == null
            || edit.footprint() == null
            || edit.hurtbox() == null) {
          throw new IllegalArgumentException(
              "Added frames need an image, anchor, footprint and hurtbox");
        }
        old =
            new SpriteFrame(
                edit.frameId(),
                edit.imagePath(),
                null,
                edit.anchor(),
                edit.footprint(),
                edit.hurtbox(),
                true,
                "auto",
                0,
                0,
                null);
      }
      boolean paint = edit.imagePath() != null;
      Integer row = edit.paletteRowOverride(), priority = edit.priorityOverride();
      List<Piece> pieces = paint ? new ArrayList<>() : attributes(old.oamPieces(), row, priority);
      frames.put(
          old.id(),
          new SpriteFrame(
              old.id(),
              paint ? edit.imagePath() : old.imagePath(),
              paint ? null : old.origCanvasSha256(),
              edit.anchor() == null ? old.anchor() : edit.anchor(),
              edit.footprint() == null ? old.footprint() : edit.footprint(),
              edit.hurtbox() == null ? old.hurtbox() : edit.hurtbox(),
              old.orphan(),
              paint ? "auto" : old.oamMode(),
              row == null ? old.defaultPaletteRow() : row,
              priority == null ? old.defaultPriority() : priority,
              pieces));
    }
    var animations = new ArrayList<>(actor.animations());
    for (var edit : patch.animationPatches()) {
      int index = edit.animIndex();
      int slot = 0;
      while (slot < animations.size() && animations.get(slot).index() != index) slot++;
      boolean add = "add".equals(edit.op());
      if (add != (slot == animations.size())) {
        throw new IllegalArgumentException("Cannot " + edit.op() + " animation at index " + index);
      }
      String name =
          edit.name() != null
              ? edit.name()
              : add ? SpriteGeometry.formatAnimId(index) : animations.get(slot).name();
      SpriteAnimation animation = new SpriteAnimation(name, index, edit.steps());
      if (add) animations.add(animation);
      else animations.set(slot, animation);
    }
    return new ActorSprite(
        actor.slug(),
        actor.symbol(),
        actor.packId(),
        actor.spriteSetId(),
        actor.vramMode(),
        actor.canvasWidth(),
        actor.canvasHeight(),
        actor.originX(),
        actor.originY(),
        actor.paletteRows(),
        animations,
        frames,
        actor.extensionsUsed(),
        actor.extensionsRequired());
  }

  /** A null override preserves mixed per-piece values, including hidden pieces. */
  public static List<Piece> attributes(List<Piece> before, Integer row, Integer priority) {
    if (row == null && priority == null) return before;
    List<Piece> pieces = new ArrayList<>();
    for (Piece p : before) {
      pieces.add(
          new Piece(
              p.sizePx(),
              p.extraFlags(),
              p.x(),
              p.xHFlip(),
              p.y(),
              p.yVFlip(),
              p.tile(),
              row == null ? p.palette() : row,
              priority == null ? p.priority() : priority,
              p.hFlip(),
              p.vFlip()));
    }
    return pieces;
  }
}
