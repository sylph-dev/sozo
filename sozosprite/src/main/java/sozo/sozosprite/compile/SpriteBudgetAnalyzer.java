package sozo.sozosprite.compile;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import sozo.sozosprite.ir.SpriteBudgetReport;
import sozo.sozosprite.ir.SpriteGeometry;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.sozosprite.ir.SpriteIr;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.patch.SozoSpriteValidator;

/** Pure SNES OAM hardware budget and VRAM tile usage analyzer for canonical {@link ActorSprite}s. */
public final class SpriteBudgetAnalyzer {
  private SpriteBudgetAnalyzer() {}

  public static SpriteBudgetReport analyze(ActorSprite actor) {
    Objects.requireNonNull(actor, "actor");
    boolean dynamic = SpriteIr.VRAM_DYNAMIC_PER_FRAME.equals(actor.vramMode());
    if (!dynamic && !SpriteIr.VRAM_STATIC_PACK.equals(actor.vramMode())) {
      throw new IllegalArgumentException("Unknown VRAM mode: " + actor.vramMode());
    }
    int peak = 0;
    int maxPieces = 0;
    BitSet tiles = new BitSet();
    for (SpriteFrame frame : actor.frames().values()) {
      maxPieces = Math.max(maxPieces, frame.oamPieces().size());
      int[] normal = new int[256];
      int[] flipped = new int[256];
      for (Piece p : frame.oamPieces()) {
        if (!dynamic) {
          VramAtlasPacker.reserve(tiles, p);
        }
        for (int dy = 0; dy < p.sizePx(); dy++) {
          peak = Math.max(peak, ++normal[(p.y() + dy) & 255]);
          peak = Math.max(peak, ++flipped[(p.yVFlip() + dy) & 255]);
        }
      }
    }
    List<String> warnings = new ArrayList<>();
    int used = dynamic ? maxPieces : tiles.cardinality();
    int capacity =
        dynamic ? SpriteIr.DYNAMIC_HERO_SLOTS_PER_FRAME : SpriteIr.STATIC_OBJ_TILE_BUDGET;
    if (used > capacity) {
      warnings.add(
          dynamic ? "More than 16 dynamic DMA slots/frame" : "More than 256 static OBJ tiles");
    }
    if (maxPieces > SpriteGeometry.MAX_HARDWARE_OAM_SLOTS) {
      warnings.add("More than 128 OAM pieces/frame");
    }
    if (peak > SpriteIr.MAX_OAM_PER_SCANLINE) {
      warnings.add("More than 32 OAM pieces/scanline");
    }
    boolean fits = warnings.isEmpty();
    if (peak > 24 && peak <= 32) {
      warnings.add("Little scanline headroom for other actors");
    }
    warnings.addAll(SozoSpriteValidator.checkPaletteConsistency(actor));
    return new SpriteBudgetReport(
        actor.spriteSetId(),
        actor.vramMode(),
        fits,
        used,
        capacity,
        maxPieces,
        peak,
        0,
        0,
        0,
        warnings);
  }
}
