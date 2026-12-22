package sozo.sozomap.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;

/**
 * Canonical 16x16 SNES metatile composed of four 16-bit tilemap words ({@code tl, tr, bl, br}) and
 * a 4-bit collision / attribute nibble ({@code 0..15}).
 */
public record Metatile(int tl, int tr, int bl, int br, int collision) {
  /** Bit 9 in each 16-bit tilemap word, reserved when embedding a 4-bit collision nibble. */
  public static final int COLLISION_BIT_MASK = 0x0200;

  /** Number of 16x16 metatiles per 256x256 SNES screen dimension. */
  public static final int SCREEN_DIM_METATILES = 16;

  public Metatile {
    checkSubTile(tl, "tl");
    checkSubTile(tr, "tr");
    checkSubTile(bl, "bl");
    checkSubTile(br, "br");
    if (collision < 0 || collision > 0x0F) {
      throw new IllegalArgumentException("collision out of range 0..15: " + collision);
    }
  }

  private static void checkSubTile(int w, String name) {
    if (w < 0 || w > 0xFFFF || (w & COLLISION_BIT_MASK) != 0) {
      throw new IllegalArgumentException(
          String.format(Locale.ROOT, "%s must be u16 with bit 9 clear: 0x%04X", name, w));
    }
  }

  /** Decodes a canonical metatiles JSON object ({@code {"metatiles": [{"tl": ..., ...}]}}). */
  public static List<Metatile> decodeMetatilesJson(JsonObject root) {
    Objects.requireNonNull(root, "root");
    JsonArray arr = root.getArray("metatiles");
    List<Metatile> out = new ArrayList<>(arr.size());
    for (int i = 0; i < arr.size(); i++) {
      JsonObject o = arr.get(i).asObject();
      int tl = TableBinary.parseHex(o.getString("tl"), 0xFFFF, "tl");
      int tr = TableBinary.parseHex(o.getString("tr"), 0xFFFF, "tr");
      int bl = TableBinary.parseHex(o.getString("bl"), 0xFFFF, "bl");
      int br = TableBinary.parseHex(o.getString("br"), 0xFFFF, "br");
      int col = o.getInt("collision");
      out.add(new Metatile(tl, tr, bl, br, col));
    }
    return Collections.unmodifiableList(out);
  }
}
