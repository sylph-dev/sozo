package sozo.luascript.viewport;

import java.util.Locale;
import java.util.Objects;

/**
 * Aspect-ratio-independent viewport and camera model for lifted SNES actor scripts.
 *
 * <p>Supports classic 4:3 ({@code 256x224}), pixel-art 16:9 ({@code 400x224}), exact 16:9 ({@code
 * 426x224}), ultrawide 21:9 ({@code 512x224}), and arbitrary custom dimensions, with automatic
 * narrow-room pillarboxing whenever {@code mapWidthPx <= 256} (for widescreen targets) or {@code
 * mapWidthPx < targetViewWidth}.
 *
 * <p>Offscreen visibility polarity matches the hardware OAM culler ({@code $83:C610..$83:C698}) and
 * {@code wait_offscreen}: bit 14 ({@code 0x4000}) on entity {@code DP+$10} is
 * {@code 1} when the entity is <em>offscreen</em> and {@code 0} when the entity is
 * <em>onscreen</em>.
 */
public final class ViewportContext {
  public static final int CLASSIC_WIDTH_PX = 256;
  public static final int CLASSIC_HEIGHT_PX = 224;
  public static final int OFFSCREEN_FLAG_BIT14 = 0x4000;

  /** Standard aspect-ratio viewport presets. */
  public enum Preset {
    /** Exact classic SNES 4:3 geometry ({@code 256 x 224}). */
    STANDARD_4_3(256, 224),
    /** Pixel-art friendly 16:9 geometry ({@code 400 x 224}). */
    WIDESCREEN_16_9_400(400, 224),
    /** Exact 16:9 geometry ({@code 426 x 224}). */
    WIDESCREEN_16_9_426(426, 224),
    /** Ultrawide 21:9 geometry ({@code 512 x 224}). */
    ULTRAWIDE_21_9(512, 224);

    private final int widthPx;
    private final int heightPx;

    Preset(int widthPx, int heightPx) {
      this.widthPx = widthPx;
      this.heightPx = heightPx;
    }

    public int widthPx() {
      return widthPx;
    }

    public int heightPx() {
      return heightPx;
    }
  }

  /** Cardinal direction for offscreen spawns and exits. */
  public enum Direction {
    UP(0, -1),
    DOWN(0, 1),
    LEFT(-1, 0),
    RIGHT(1, 0);

    private final int dx;
    private final int dy;

    Direction(int dx, int dy) {
      this.dx = dx;
      this.dy = dy;
    }

    public int dx() {
      return dx;
    }

    public int dy() {
      return dy;
    }

    public static Direction fromName(String raw) {
      Objects.requireNonNull(raw, "dir");
      String norm = raw.trim().toUpperCase(Locale.ROOT);
      if ("UP".equals(norm) || "N".equals(norm) || "NORTH".equals(norm)) {
        return UP;
      }
      if ("DOWN".equals(norm) || "S".equals(norm) || "SOUTH".equals(norm)) {
        return DOWN;
      }
      if ("LEFT".equals(norm) || "W".equals(norm) || "WEST".equals(norm)) {
        return LEFT;
      }
      if ("RIGHT".equals(norm) || "E".equals(norm) || "EAST".equals(norm)) {
        return RIGHT;
      }
      throw new IllegalArgumentException("Unknown direction: " + raw);
    }
  }

  private final int targetViewWidth;
  private final int targetViewHeight;
  private final int mapWidthPx;
  private final int mapHeightPx;
  private final int viewWidth;
  private final int viewHeight;
  private final boolean pillarboxed;
  private final int pillarboxLeftPx;
  private final int pillarboxRightPx;
  private final int letterboxTopPx;
  private final int letterboxBottomPx;

  private int camX;
  private int camY;

  private ViewportContext(
      int targetViewWidth,
      int targetViewHeight,
      int mapWidthPx,
      int mapHeightPx,
      int initialCamX,
      int initialCamY) {
    if (targetViewWidth <= 0) {
      throw new IllegalArgumentException("targetViewWidth must be > 0: " + targetViewWidth);
    }
    if (targetViewHeight <= 0) {
      throw new IllegalArgumentException("targetViewHeight must be > 0: " + targetViewHeight);
    }
    if (mapWidthPx <= 0) {
      throw new IllegalArgumentException("mapWidthPx must be > 0: " + mapWidthPx);
    }
    if (mapHeightPx <= 0) {
      throw new IllegalArgumentException("mapHeightPx must be > 0: " + mapHeightPx);
    }

    this.targetViewWidth = targetViewWidth;
    this.targetViewHeight = targetViewHeight;
    this.mapWidthPx = mapWidthPx;
    this.mapHeightPx = mapHeightPx;

    boolean narrowRoom = mapWidthPx < targetViewWidth || mapWidthPx <= CLASSIC_WIDTH_PX;
    if (narrowRoom && mapWidthPx <= targetViewWidth) {
      this.viewWidth = mapWidthPx;
      int padX = targetViewWidth - this.viewWidth;
      this.pillarboxLeftPx = padX / 2;
      this.pillarboxRightPx = padX - this.pillarboxLeftPx;
      this.pillarboxed = (padX > 0) || (mapWidthPx <= CLASSIC_WIDTH_PX && targetViewWidth > CLASSIC_WIDTH_PX);
    } else {
      this.viewWidth = Math.min(targetViewWidth, mapWidthPx);
      int padX = Math.max(0, targetViewWidth - this.viewWidth);
      this.pillarboxLeftPx = padX / 2;
      this.pillarboxRightPx = padX - this.pillarboxLeftPx;
      this.pillarboxed = padX > 0;
    }

    this.viewHeight = Math.min(targetViewHeight, mapHeightPx);
    int padY = Math.max(0, targetViewHeight - this.viewHeight);
    this.letterboxTopPx = padY / 2;
    this.letterboxBottomPx = padY - this.letterboxTopPx;

    setCamera(initialCamX, initialCamY);
  }

  public static ViewportContext of(Preset preset, int mapWidthPx, int mapHeightPx) {
    Objects.requireNonNull(preset, "preset");
    return new ViewportContext(preset.widthPx(), preset.heightPx(), mapWidthPx, mapHeightPx, 0, 0);
  }

  public static ViewportContext standard4x3(int mapWidthPx, int mapHeightPx) {
    return of(Preset.STANDARD_4_3, mapWidthPx, mapHeightPx);
  }

  public static ViewportContext widescreen16x9_400(int mapWidthPx, int mapHeightPx) {
    return of(Preset.WIDESCREEN_16_9_400, mapWidthPx, mapHeightPx);
  }

  public static ViewportContext widescreen16x9_426(int mapWidthPx, int mapHeightPx) {
    return of(Preset.WIDESCREEN_16_9_426, mapWidthPx, mapHeightPx);
  }

  public static ViewportContext ultrawide21x9(int mapWidthPx, int mapHeightPx) {
    return of(Preset.ULTRAWIDE_21_9, mapWidthPx, mapHeightPx);
  }

  public static ViewportContext custom(
      int targetWidth, int targetHeight, int mapWidthPx, int mapHeightPx) {
    return new ViewportContext(targetWidth, targetHeight, mapWidthPx, mapHeightPx, 0, 0);
  }

  /** Returns a copy of this viewport clamped to the new camera origin. */
  public ViewportContext withCamera(int newCamX, int newCamY) {
    return new ViewportContext(
        targetViewWidth, targetViewHeight, mapWidthPx, mapHeightPx, newCamX, newCamY);
  }

  /** Returns a copy of this viewport centered on the given world focus coordinate. */
  public ViewportContext withCenteredOn(int focusX, int focusY) {
    return new ViewportContext(
        targetViewWidth,
        targetViewHeight,
        mapWidthPx,
        mapHeightPx,
        focusX - (viewWidth / 2),
        focusY - (viewHeight / 2));
  }

  /** Returns a copy of this viewport switched to another preset, preserving camera center. */
  public ViewportContext withPreset(Preset preset) {
    Objects.requireNonNull(preset, "preset");
    ViewportContext next =
        new ViewportContext(
            preset.widthPx(), preset.heightPx(), mapWidthPx, mapHeightPx, 0, 0);
    next.centerOn(centerX(), centerY());
    return next;
  }

  /** Updates camera origin in-place, clamped to {@code [0, maxCameraX] x [0, maxCameraY]}. */
  public ViewportContext setCamera(int newCamX, int newCamY) {
    this.camX = clamp(newCamX, 0, maxCameraX());
    this.camY = clamp(newCamY, 0, maxCameraY());
    return this;
  }

  /** Centers the viewport on {@code (focusX, focusY)}, clamped to valid map bounds. */
  public ViewportContext centerOn(int focusX, int focusY) {
    return setCamera(focusX - (viewWidth / 2), focusY - (viewHeight / 2));
  }

  public int targetViewWidth() {
    return targetViewWidth;
  }

  public int targetViewHeight() {
    return targetViewHeight;
  }

  public int viewLeft() {
    return camX;
  }

  public int viewRight() {
    return camX + viewWidth;
  }

  public int viewTop() {
    return camY;
  }

  public int viewBottom() {
    return camY + viewHeight;
  }

  public int viewWidth() {
    return viewWidth;
  }

  public int viewHeight() {
    return viewHeight;
  }

  public int mapWidthPx() {
    return mapWidthPx;
  }

  public int mapHeightPx() {
    return mapHeightPx;
  }

  public int maxCameraX() {
    return Math.max(0, mapWidthPx - viewWidth);
  }

  public int maxCameraY() {
    return Math.max(0, mapHeightPx - viewHeight);
  }

  public int centerX() {
    return camX + (viewWidth / 2);
  }

  public int centerY() {
    return camY + (viewHeight / 2);
  }

  /**
   * Returns {@code true} when this room is pillarboxed (narrow room where {@code mapWidthPx <
   * targetViewWidth} or {@code mapWidthPx <= 256} under a wider target).
   */
  public boolean isPillarboxed() {
    return pillarboxed;
  }

  /** Left pillarbox bar width in pixels ({@code 0} when not pillarboxed). */
  public int pillarboxLeftPx() {
    return pillarboxLeftPx;
  }

  /** Right pillarbox bar width in pixels ({@code 0} when not pillarboxed). */
  public int pillarboxRightPx() {
    return pillarboxRightPx;
  }

  /** Top letterbox bar height in pixels ({@code 0} when {@code mapHeightPx >= targetViewHeight}). */
  public int letterboxTopPx() {
    return letterboxTopPx;
  }

  /** Bottom letterbox bar height in pixels ({@code 0} when {@code mapHeightPx >= targetViewHeight}). */
  public int letterboxBottomPx() {
    return letterboxBottomPx;
  }

  /** Left X edge of the centered classic 256px band inside the current viewport. */
  public int classicBandLeft() {
    if (viewWidth <= CLASSIC_WIDTH_PX) {
      return viewLeft();
    }
    return centerX() - (CLASSIC_WIDTH_PX / 2);
  }

  /** Exclusive right X edge of the centered classic 256px band inside the current viewport. */
  public int classicBandRight() {
    if (viewWidth <= CLASSIC_WIDTH_PX) {
      return viewRight();
    }
    return classicBandLeft() + CLASSIC_WIDTH_PX;
  }

  /**
   * Returns {@code true} if {@code (x, y)} lies inside the current viewport expanded by {@code
   * marginPx} on every side.
   */
  public boolean isOnscreen(int x, int y, int marginPx) {
    return x >= viewLeft() - marginPx
        && x < viewRight() + marginPx
        && y >= viewTop() - marginPx
        && y < viewBottom() + marginPx;
  }

  /**
   * Returns {@code true} if the axis-aligned rectangle centered at {@code (x, y)} with half-extents
   * {@code (halfW, halfH)} overlaps the visible viewport {@code [viewLeft, viewRight) x [viewTop,
   * viewBottom)}.
   */
  public boolean isOnscreenRect(int x, int y, int halfW, int halfH) {
    int hw = Math.max(0, halfW);
    int hh = Math.max(0, halfH);
    return (x + hw) >= viewLeft()
        && (x - hw) < viewRight()
        && (y + hh) >= viewTop()
        && (y - hh) < viewBottom();
  }

  /**
   * Returns {@code true} when {@code (x, y)} is visible inside the current widescreen viewport
   * ({@link #isOnscreen(int, int, int) isOnscreen(x, y, 0)}) <em>but</em> outside the centered
   * classic 256px inner band {@code [centerX - 128, centerX + 128)}.
   *
   * <p>Always returns {@code false} in 4:3 ({@code viewWidth <= 256}) or pillarboxed rooms. Enables
   * 16:9 / 21:9 idle-vs-aggro hysteresis so actors newly visible in the widescreen periphery do not
   * prematurely aggro before entering the classic 4:3 engagement band.
   */
  public boolean isInExtendedMargin(int x, int y) {
    if (pillarboxed || viewWidth <= CLASSIC_WIDTH_PX) {
      return false;
    }
    if (!isOnscreen(x, y, 0)) {
      return false;
    }
    int innerLeft = classicBandLeft();
    int innerRight = classicBandRight();
    return x < innerLeft || x >= innerRight;
  }

  /**
   * Computes a spawn X coordinate just outside the current viewport edge in direction {@code dir}
   * with {@code marginPx} extra clearance, clamped cleanly to {@code [0, mapWidthPx - 1]}.
   */
  public int offscreenSpawnX(Direction dir, int marginPx) {
    Objects.requireNonNull(dir, "dir");
    int m = Math.max(0, marginPx);
    int raw;
    switch (dir) {
      case LEFT:
        raw = viewLeft() - Math.max(1, m);
        break;
      case RIGHT:
        raw = viewRight() + m;
        break;
      case UP:
      case DOWN:
        raw = centerX();
        break;
      default:
        raw = centerX();
        break;
    }
    return clamp(raw, 0, Math.max(0, mapWidthPx - 1));
  }

  /**
   * Computes a spawn Y coordinate just outside the current viewport edge in direction {@code dir}
   * with {@code marginPx} extra clearance, clamped cleanly to {@code [0, mapHeightPx - 1]}.
   */
  public int offscreenSpawnY(Direction dir, int marginPx) {
    Objects.requireNonNull(dir, "dir");
    int m = Math.max(0, marginPx);
    int raw;
    switch (dir) {
      case UP:
        raw = viewTop() - Math.max(1, m);
        break;
      case DOWN:
        raw = viewBottom() + m;
        break;
      case LEFT:
      case RIGHT:
        raw = centerY();
        break;
      default:
        raw = centerY();
        break;
    }
    return clamp(raw, 0, Math.max(0, mapHeightPx - 1));
  }

  /**
   * Returns the exact bit-14 ({@code 0x4000}) offscreen culling flag polarity for entity {@code
   * DP+$10} checked by {@code wait_offscreen} and maintained by the OAM culler
   * ({@code $83:C610..$83:C698}).
   *
   * <ul>
   *   <li>{@code true} ({@code DP+$10 |= 0x4000}): entity is <b>offscreen</b> ({@code COP #$27}
   *       yields and retries after its tick operand).
   *   <li>{@code false} ({@code DP+$10 &= ~0x4000}): entity is <b>onscreen</b> ({@code COP #$27}
   *       continues immediately).
   * </ul>
   */
  public boolean isOffscreenFlagBit14(int entityX, int entityY, int marginX, int marginY) {
    return !isOnscreenRect(entityX, entityY, marginX, marginY);
  }

  /**
   * Asymmetric-margin overload matching the four entity OAM extent fields ({@code DP+$18} left,
   * {@code DP+$1A} top, {@code DP+$1C} right, {@code DP+$1E} bottom) checked by {@code $83:C610}.
   */
  public boolean isOffscreenFlagBit14(
      int entityX, int entityY, int marginLeft, int marginTop, int marginRight, int marginBottom) {
    int ml = Math.max(0, marginLeft);
    int mt = Math.max(0, marginTop);
    int mr = Math.max(0, marginRight);
    int mb = Math.max(0, marginBottom);
    boolean onscreen =
        (entityX + mr) >= viewLeft()
            && (entityX - ml) < viewRight()
            && (entityY + mb) >= viewTop()
            && (entityY - mt) < viewBottom();
    return !onscreen;
  }

  private static int clamp(int value, int min, int max) {
    if (value < min) {
      return min;
    }
    if (value > max) {
      return max;
    }
    return value;
  }

  @Override
  public String toString() {
    return String.format(
        Locale.ROOT,
        "ViewportContext[view=%dx%d (target=%dx%d), cam=(%d,%d), map=%dx%d, pillarbox=%b (%d/%d)]",
        viewWidth,
        viewHeight,
        targetViewWidth,
        targetViewHeight,
        camX,
        camY,
        mapWidthPx,
        mapHeightPx,
        pillarboxed,
        pillarboxLeftPx,
        pillarboxRightPx);
  }
}
