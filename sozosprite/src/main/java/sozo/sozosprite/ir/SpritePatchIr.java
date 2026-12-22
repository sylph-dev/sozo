package sozo.sozosprite.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.sozosprite.ir.SpriteGeometry.Anchor;
import sozo.sozosprite.ir.SpriteGeometry.Footprint;
import sozo.sozosprite.ir.SpriteGeometry.Hurtbox;
import sozo.sozosprite.ir.SpriteIr.AnimStepRef;

/**
 * Clean-room sparse sprite patch IR ({@code mods/sprites/*.sprite.patch.json}). Contains ZERO
 * untouched vanilla pixel sheets or OAM tables—only palette accent overrides, modified/added
 * animations, hitbox/anchor tweaks, or references to original clean-room frame PNGs.
 */
public final class SpritePatchIr {
  public static final String PATCH_FORMAT_V1 = "sozo-sprite-patch/1";

  private SpritePatchIr() {}

  public record SpritePatch(
      String targetSpriteSet,
      String targetActor,
      String scope,
      List<PaletteColorOverride> paletteOverrides,
      List<FramePatch> framePatches,
      List<AnimationPatch> animationPatches,
      List<String> extensionsUsed,
      List<String> extensionsRequired) {
    public SpritePatch {
      Objects.requireNonNull(targetSpriteSet, "targetSpriteSet");
      scope = (scope == null || scope.isEmpty()) ? "shared" : scope;
      paletteOverrides = copyList(paletteOverrides);
      framePatches = copyList(framePatches);
      animationPatches = copyList(animationPatches);
      extensionsUsed = copyList(extensionsUsed);
      extensionsRequired = copyList(extensionsRequired);
    }

    public boolean isEmpty() {
      return paletteOverrides.isEmpty()
          && framePatches.isEmpty()
          && animationPatches.isEmpty();
    }
  }

  /** Overrides one BGR555 color entry inside an OBJ palette file ({@code row 0..7, col 1..15}). */
  public record PaletteColorOverride(
      String paletteAtomId, int row, int col, int bgr555) {
    public PaletteColorOverride {
      Objects.requireNonNull(paletteAtomId, "paletteAtomId");
      if (row < 0 || row > 15 || col < 0 || col > 15 || (bgr555 & ~0xFFFF) != 0) {
        throw new IllegalArgumentException(
            "Invalid palette override: row=" + row + " col=" + col + " bgr555=" + bgr555);
      }
    }
  }

  /**
   * Patches or adds a single frame: can replace pixel art via {@code imagePath} (triggers OAM
   * Tiler + VRAM Atlas Packer!), shift palette row/priority of all pieces, or tweak boxes.
   */
  public record FramePatch(
      String op,
      String frameId,
      String imagePath,
      Integer paletteRowOverride,
      Integer priorityOverride,
      Anchor anchor,
      Footprint footprint,
      Hurtbox hurtbox) {
    public FramePatch {
      if (!"add".equals(op) && !"replace".equals(op)) {
        throw new IllegalArgumentException("FramePatch op must be add|replace, got: " + op);
      }
      Objects.requireNonNull(frameId, "frameId");
    }
  }

  /** Adds or replaces an animation sequence (steps = frameId + ticks). */
  public record AnimationPatch(
      String op,
      int animIndex,
      String name,
      List<AnimStepRef> steps) {
    public AnimationPatch {
      if (!"add".equals(op) && !"replace".equals(op)) {
        throw new IllegalArgumentException("AnimationPatch op must be add|replace, got: " + op);
      }
      if (animIndex < 0) {
        throw new IllegalArgumentException("animIndex must be >= 0: " + animIndex);
      }
      steps = copyList(steps);
    }
  }

  private static <T> List<T> copyList(List<T> in) {
    return in == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(in));
  }
}
