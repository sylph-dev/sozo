package sozo.sozosprite.compile;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sozo.sozosprite.ir.SpriteGeometry;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.sozosprite.compile.OamTiler.Pattern;
import sozo.sozosprite.compile.OamTiler.Tile;
import sozo.sozosprite.ir.SpriteIr;

/** Pass three. Tile numbers are 8x8 addresses, not 16x16 block numbers. */
public final class VramAtlasPacker {
  private static final int STRIDE = 128;
  private static final int[] LARGE = {0, 1, 16, 17};
  private static final int[] SMALL = {0};

  private VramAtlasPacker() {}

  public record Atlas(Map<String, List<Piece>> frames, byte[] indices, int tilesUsed) {}

  private record Location(int tile, int flips) {}

  /** Each static OBJ window lies within a single page. The source is a 128px-wide sheet. */
  public static Atlas packStatic(
      Map<String, List<Tile>> frames, byte[] source, BitSet pinned, int base) {
    if (base < 0 || base >= 512 || base % 16 != 0 || (base & 255) + source.length / 64 > 256)
      throw new IllegalArgumentException("Invalid OBJ base " + base);
    return pack(frames, source, pinned, base, SpriteIr.STATIC_OBJ_TILE_BUDGET);
  }

  public static Atlas packStatic(Map<String, List<Tile>> frames) {
    return packStatic(frames, new byte[STRIDE * STRIDE], new BitSet(), 0);
  }

  /** Dynamic source addresses are 9-bit. The runtime uploads one 16x16 slot per piece. */
  public static Atlas packDynamic(Map<String, List<Tile>> frames, byte[] source, BitSet pinned) {
    for (var entry : frames.entrySet()) {
      if (entry.getValue().size() > SpriteGeometry.MAX_DYNAMIC_SLOTS) {
        throw new IllegalArgumentException(entry.getKey() + ": exceeds 16 dynamic slots per frame");
      }
    }
    return pack(frames, source, pinned, 0, 512);
  }

  /** Reserve all subtiles used by a passthrough piece (including OBJ row/page wrap). */
  public static void reserve(BitSet used, Piece piece) {
    reserve(used, piece, false);
  }

  static void reserve(BitSet used, Piece piece, boolean dynamic) {
    for (int d : offsets(piece.sizePx())) {
      int t = piece.tile();
      used.set(dynamic ? (t + d) & 511 : (t & 256) | ((t + (d & 16)) & 240) | ((t + d) & 15));
    }
  }

  private static int[] offsets(int size) {
    return size == 16 ? LARGE : SMALL;
  }

  private static Atlas pack(
      Map<String, List<Tile>> frames, byte[] source, BitSet pinned, int base, int limit) {
    int capacity = source.length / 64;
    if (source.length % (STRIDE * 8) != 0 || capacity > limit || pinned.length() > capacity) {
      throw new IllegalArgumentException("Invalid OBJ sheet size or reserved tile");
    }
    byte[] pixels = source.clone();
    BitSet used = (BitSet) pinned.clone();
    Map<String, List<Piece>> result = new LinkedHashMap<>();
    for (var entry : frames.entrySet()) {
      result.put(
          entry.getKey(), new ArrayList<>(Collections.nCopies(entry.getValue().size(), null)));
    }
    // Finish all 2x2 placements before indexing 8x8 subtiles, including those just placed.
    for (int size = 16; size >= 8; size -= 8) {
      Map<String, Location> index = new HashMap<>();
      for (int slot = 0; slot < capacity; slot++) {
        if (!fits(slot, size, capacity) || !occupied(used, slot, size)) continue;
        Pattern pattern = OamTiler.canonical(read(pixels, slot, size));
        index.putIfAbsent(pattern.key(), new Location(slot, pattern.flips()));
      }
      for (var entry : frames.entrySet()) {
        int i = -1;
        for (Tile tile : entry.getValue()) {
          i++;
          Piece p = tile.piece();
          if (p.sizePx() != size) continue;
          byte[] data = tile.pixels();
          Pattern pattern = OamTiler.canonical(data);
          Location loc = index.get(pattern.key());
          if (loc == null) {
            int slot = allocate(used, capacity, size);
            for (int y = 0; y < size; y++) {
              System.arraycopy(data, y * size, pixels, start(slot) + y * STRIDE, size);
            }
            loc = new Location(slot, pattern.flips());
            index.put(pattern.key(), loc);
          }
          int flags = pattern.flips() ^ loc.flips();
          result
              .get(entry.getKey())
              .set(
                  i,
                  new Piece(
                      size,
                      p.extraFlags(),
                      p.x(),
                      p.xHFlip(),
                      p.y(),
                      p.yVFlip(),
                      loc.tile() + base,
                      p.palette(),
                      p.priority(),
                      p.hFlip() ^ ((flags & 1) != 0),
                      p.vFlip() ^ ((flags & 2) != 0)));
        }
      }
    }
    return new Atlas(result, pixels, used.cardinality());
  }

  private static boolean fits(int t, int size, int capacity) {
    return size == 8 || (t % 16 != 15 && (t & 255) < 240 && t + 17 < capacity);
  }

  private static boolean occupied(BitSet used, int slot, int size) {
    for (int d : offsets(size)) if (!used.get(slot + d)) return false;
    return true;
  }

  private static int allocate(BitSet used, int capacity, int size) {
    outer:
    for (int t = 0; t < capacity; t++) {
      if (!fits(t, size, capacity)) continue;
      for (int d : offsets(size)) if (used.get(t + d)) continue outer;
      for (int d : offsets(size)) used.set(t + d);
      return t;
    }
    throw new IllegalArgumentException(
        "No room for " + size + "px piece in " + capacity + " OBJ tiles");
  }

  private static int start(int slot) {
    return (slot / 16) * 8 * STRIDE + slot % 16 * 8;
  }

  private static byte[] read(byte[] sheet, int slot, int size) {
    byte[] result = new byte[size * size];
    for (int y = 0; y < size; y++) {
      System.arraycopy(sheet, start(slot) + y * STRIDE, result, y * size, size);
    }
    return result;
  }
}
