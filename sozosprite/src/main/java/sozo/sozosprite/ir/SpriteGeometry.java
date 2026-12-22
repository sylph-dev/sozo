package sozo.sozosprite.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Canonical SNES OAM sprite geometry and metasprite frame records. */
public final class SpriteGeometry {
  public static final int MAX_HARDWARE_OAM_SLOTS = 128;
  public static final int MAX_DYNAMIC_SLOTS = 16;
  public static final int ATTR_HFLIP = 0x4000;
  public static final int ATTR_VFLIP = 0x8000;

  private SpriteGeometry() {}

  public static String formatAnimId(int index) {
    return String.format(Locale.ROOT, "anim_%02x", index);
  }

  public record Anchor(int x, int xHFlip, int y, int yVFlip) {
    public Anchor {
      checkS8(x, "anchor.x");
      checkS8(xHFlip, "anchor.xHFlip");
      checkU8(y, "anchor.y");
      checkU8(yVFlip, "anchor.yVFlip");
    }
  }

  public record Footprint(int dx, int dy, int width, int height) {
    public Footprint {
      if (dx < -256 || dx > -1) {
        throw new IllegalArgumentException("footprint.dx out of range [-256..-1]: " + dx);
      }
      if (dy < -256 || dy > -1) {
        throw new IllegalArgumentException("footprint.dy out of range [-256..-1]: " + dy);
      }
      checkU8(width, "footprint.width");
      checkU8(height, "footprint.height");
    }

    public int rawDxU8() {
      return dx & 0xFF;
    }

    public int rawDyU8() {
      return dy & 0xFF;
    }
  }

  public record Hurtbox(int dx, int dy, int width, int height) {
    public Hurtbox {
      checkS8(dx, "hurtbox.dx");
      checkS8(dy, "hurtbox.dy");
      checkU8(width, "hurtbox.width");
      checkU8(height, "hurtbox.height");
    }
  }

  public record Piece(
      int sizePx,
      int extraFlags,
      int x,
      int xHFlip,
      int y,
      int yVFlip,
      int tile,
      int palette,
      int priority,
      boolean hFlip,
      boolean vFlip) {
    public Piece {
      if (sizePx != 8 && sizePx != 16) {
        throw new IllegalArgumentException("piece.sizePx must be 8 or 16, got: " + sizePx);
      }
      if ((extraFlags & ~0xFE) != 0) {
        throw new IllegalArgumentException(
            "piece.extraFlags must have only bits 1..7 set, got: " + extraFlags);
      }
      if (tile < 0 || tile > 0x1FF) {
        throw new IllegalArgumentException("piece.tile out of range [0..511]: " + tile);
      }
      if (palette < 0 || palette > 7) {
        throw new IllegalArgumentException("piece.palette out of range [0..7]: " + palette);
      }
      if (priority < 0 || priority > 3) {
        throw new IllegalArgumentException("piece.priority out of range [0..3]: " + priority);
      }
    }

    public int rawFlagsByte() {
      return (extraFlags & 0xFE) | (sizePx == 16 ? 1 : 0);
    }

    public int tileAttrWord() {
      return (tile & 0x1FF)
          | ((palette & 0x07) << 9)
          | ((priority & 0x03) << 12)
          | (hFlip ? ATTR_HFLIP : 0)
          | (vFlip ? ATTR_VFLIP : 0);
    }

    public int rawDxNormal(Anchor anchor) {
      return checkWireCoord(x + anchor.x(), "piece.x + anchor.x");
    }

    public int rawDxHFlip(Anchor anchor) {
      return checkWireCoord(xHFlip + anchor.xHFlip(), "piece.xHFlip + anchor.xHFlip");
    }

    public int rawDyNormal(Anchor anchor) {
      return checkWireCoord(y + anchor.y(), "piece.y + anchor.y");
    }

    public int rawDyVFlip(Anchor anchor) {
      return checkWireCoord(yVFlip + anchor.yVFlip(), "piece.yVFlip + anchor.yVFlip");
    }

    public Piece withTile(int newTile) {
      return new Piece(
          sizePx, extraFlags, x, xHFlip, y, yVFlip, newTile, palette, priority, hFlip, vFlip);
    }
  }

  public record Frame(
      String id,
      Anchor anchor,
      Footprint footprint,
      Hurtbox hurtbox,
      boolean orphan,
      List<Piece> pieces) {
    public Frame {
      Objects.requireNonNull(id, "frame.id");
      if (id.isEmpty()) {
        throw new IllegalArgumentException("frame.id must not be empty");
      }
      Objects.requireNonNull(anchor, "frame.anchor");
      Objects.requireNonNull(footprint, "frame.footprint");
      Objects.requireNonNull(hurtbox, "frame.hurtbox");
      Objects.requireNonNull(pieces, "frame.pieces");
      if (pieces.size() > 255) {
        throw new IllegalArgumentException("frame.pieces exceeds 255: " + pieces.size());
      }
      pieces = Collections.unmodifiableList(new ArrayList<>(pieces));
    }
  }

  private static void checkS8(int v, String name) {
    if (v < -128 || v > 127) {
      throw new IllegalArgumentException(name + " out of s8 range [-128..127]: " + v);
    }
  }

  private static void checkU8(int v, String name) {
    if (v < 0 || v > 255) {
      throw new IllegalArgumentException(name + " out of u8 range [0..255]: " + v);
    }
  }

  private static int checkWireCoord(int v, String name) {
    if (v < 0 || v > 255) {
      throw new IllegalArgumentException(name + " out of u8 wire range [0..255]: " + v);
    }
    return v;
  }
}
