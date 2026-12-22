package sozo.sozosprite.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import sozo.sozosprite.ir.SpriteGeometry.Anchor;
import sozo.sozosprite.ir.SpriteGeometry.Footprint;
import sozo.sozosprite.ir.SpriteGeometry.Hurtbox;
import sozo.sozosprite.ir.SpriteGeometry.Piece;

/**
 * Canonical high-level Sprite Authoring IR ({@code sozo-sprite/1}) shared across {@code lift},
 * {@code compile/pack}, {@code patch}, {@code cli}, and {@code sozostudio}.
 */
public final class SpriteIr {
  public static final String ACTOR_FORMAT_V1 = "sozo-sprite/1";
  public static final String PACK_FORMAT_V1 = "sozo-sprite-pack/1";
  public static final String VRAM_STATIC_PACK = "static_pack";
  public static final String VRAM_DYNAMIC_PER_FRAME = "dynamic_per_frame";
  public static final int STATIC_OBJ_TILE_BUDGET = 256;
  public static final int DYNAMIC_HERO_SLOTS_PER_FRAME = 16;
  public static final int MAX_OAM_PER_SCANLINE = 32;

  private SpriteIr() {}

  /** Pack manifest grouping actors sharing one Kintsugi {@code sprite_*.json} and OBJ tile sheet. */
  public record SpritePackManifest(
      String id,
      String spriteSetId,
      String atomId,
      String vramMode,
      int baseAddr16,
      String compression,
      List<String> objSheetIds,
      List<PaletteSliceRef> objPalettes,
      List<String> memberActorSlugs) {
    public SpritePackManifest {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(spriteSetId, "spriteSetId");
      Objects.requireNonNull(atomId, "atomId");
      vramMode = (vramMode == null || vramMode.isEmpty()) ? VRAM_STATIC_PACK : vramMode;
      compression = (compression == null || compression.isEmpty()) ? "none" : compression;
      objSheetIds = copyList(objSheetIds);
      objPalettes = copyList(objPalettes);
      memberActorSlugs = copyList(memberActorSlugs);
    }
  }

  public record PaletteSliceRef(String paletteAtomId, int dstCgramCol, int srcStartCol, int srcEndCol) {}

  /** One logical actor's lifted or authored sprite sheet + animations + hitbox/OAM metadata. */
  public record ActorSprite(
      String slug,
      String symbol,
      String packId,
      String spriteSetId,
      String vramMode,
      int canvasWidth,
      int canvasHeight,
      int originX,
      int originY,
      Map<String, Integer> paletteRows,
      List<SpriteAnimation> animations,
      Map<String, SpriteFrame> frames,
      List<String> extensionsUsed,
      List<String> extensionsRequired) {
    public ActorSprite {
      Objects.requireNonNull(slug, "slug");
      Objects.requireNonNull(symbol, "symbol");
      Objects.requireNonNull(packId, "packId");
      Objects.requireNonNull(spriteSetId, "spriteSetId");
      vramMode = (vramMode == null || vramMode.isEmpty()) ? VRAM_STATIC_PACK : vramMode;
      paletteRows = paletteRows == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(paletteRows));
      animations = copyList(animations);
      frames = frames == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(frames));
      extensionsUsed = copyList(extensionsUsed);
      extensionsRequired = copyList(extensionsRequired);
    }
  }

  public record SpriteAnimation(String name, int index, List<AnimStepRef> steps) {
    public SpriteAnimation {
      Objects.requireNonNull(name, "name");
      steps = copyList(steps);
    }
  }

  public record AnimStepRef(String frameId, int ticks) {
    public AnimStepRef {
      Objects.requireNonNull(frameId, "frameId");
      if (ticks < 1) {
        throw new IllegalArgumentException("ticks must be >= 1: " + ticks);
      }
    }
  }

  /**
   * One origin-aligned frame. {@code oamMode} is {@code "passthrough"} (unedited vanilla frame),
   * {@code "auto"} (run OAM Tiler on painted PNG), or {@code "manual"} (use explicit {@code
   * oamPieces}).
   */
  public record SpriteFrame(
      String id,
      String imagePath,
      String origCanvasSha256,
      Anchor anchor,
      Footprint footprint,
      Hurtbox hurtbox,
      boolean orphan,
      String oamMode,
      int defaultPaletteRow,
      int defaultPriority,
      List<Piece> oamPieces) {
    public SpriteFrame {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(anchor, "anchor");
      Objects.requireNonNull(footprint, "footprint");
      Objects.requireNonNull(hurtbox, "hurtbox");
      oamMode = (oamMode == null || oamMode.isEmpty()) ? "passthrough" : oamMode;
      oamPieces = copyList(oamPieces);
    }
  }

  private static <T> List<T> copyList(List<T> in) {
    return in == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(in));
  }
}
