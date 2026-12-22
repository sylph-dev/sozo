package sozo.plugin.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Optional capability adapter that lifts game-specific sprite/OAM/palette data into Sozo's
 * canonical sprite IR and lowers edited sprite sheets back into ROM-ready bytes.
 */
public interface SpriteLiftAdapter {

  /** One hardware OAM piece inside a metasprite frame. */
  record OamPiece(
      int dx, int dy, int tileIndex, int paletteIndex, boolean hFlip, boolean vFlip, boolean large) {}

  /** Game-agnostic canonical sprite/OAM/palette IR. */
  record SpriteSheetIr(
      String spriteSetId,
      int bpp,
      int tileCount,
      List<OamPiece> oamPieces,
      int[] paletteRgb555,
      Map<String, String> metadata) {
    public SpriteSheetIr {
      Objects.requireNonNull(spriteSetId, "spriteSetId");
      if (bpp != 2 && bpp != 4 && bpp != 8) {
        throw new IllegalArgumentException("SNES sprite bpp must be 2, 4, or 8: " + bpp);
      }
      if (tileCount < 0) {
        throw new IllegalArgumentException("tileCount must be >= 0: " + tileCount);
      }
      oamPieces =
          oamPieces == null
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(oamPieces));
      paletteRgb555 = paletteRgb555 == null ? new int[0] : paletteRgb555.clone();
      metadata =
          metadata == null
              ? Collections.emptyMap()
              : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
  }

  /** Lists addressable sprite set IDs in the given headerless ROM. */
  List<String> listSpriteSetIds(byte[] headerlessRom);

  /** Lifts a single sprite set into canonical {@link SpriteSheetIr}. */
  SpriteSheetIr liftSpriteSet(byte[] headerlessRom, String spriteSetId);

  /** Lowers a canonical {@link SpriteSheetIr} back into game-specific binary bytes. */
  byte[] lowerSpriteSet(SpriteSheetIr spriteSheet);
}
