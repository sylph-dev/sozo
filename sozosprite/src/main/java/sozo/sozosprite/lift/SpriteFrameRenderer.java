package sozo.sozosprite.lift;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.codec.palette.PaletteCodec;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.sozosprite.ir.SpriteGeometry.Frame;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.json.JsonParser;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.AnimStepRef;
import sozo.sozosprite.ir.SpriteIr.PaletteSliceRef;
import sozo.sozosprite.ir.SpriteIr.SpriteAnimation;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.ir.SpriteIr.SpritePackManifest;
import sozo.sozosprite.ir.SpritePatchIr.PaletteColorOverride;

/**
 * Renders SNES metasprite frames into origin-aligned 8-bit indexed canvases.
 *
 * <p>Canvas index convention (shared with the OAM tiler / packer): {@code index = paletteRow * 16 +
 * color} for opaque pixels ({@code color 1..15}, {@code paletteRow 0..7}), {@code 0} for
 * transparent. Pixel {@code (originX, originY)} of the canvas is the entity position; a piece at
 * signed offset {@code (x, y)} is drawn at {@code (originX + x, originY + y)}. Lower OAM indices
 * win on overlap (SNES OBJ priority among same-priority sprites).
 *
 * <p>16x16 pieces cover a 2x2 tile block. In {@link #MODE_STATIC} (VRAM-resident OBJ sheets) the
 * block follows SNES name-table wrap: {@code name | ((row + r) & 15) << 4 | ((col + c) & 15)}. In
 * {@link #MODE_DYNAMIC} (hero forms DMA'd from a 16-tile-wide ROM sheet) it is linear: {@code tile +
 * c + 16 * r}.
 */
public final class SpriteFrameRenderer {
  public static final int OBJ_TILES = 512;
  public static final int MODE_STATIC = 0;
  public static final int MODE_DYNAMIC = 1;
  public static final int OBJ_VRAM_BASE_WORD = 0x4000;
  public static final int PREVIEW_COLORS = 128;
  public static final int PALETTE_XOR_COUNT = 8;
  public static final int DEFAULT_MAX_PREVIEW_FRAMES = 12;
  public static final int DEFAULT_CONTACT_SHEET_SCALE = 2;

  private static final int SHEET_IDX_BG = 128;
  private static final int SHEET_IDX_GUTTER = 129;
  private static final int SHEET_IDX_CHECK_A = 130;
  private static final int SHEET_IDX_CHECK_B = 131;
  private static final int SHEET_IDX_BORDER = 132;
  private static final int SHEET_IDX_TEXT = 133;
  private static final int SHEET_IDX_SUBTEXT = 134;
  private static final int SHEET_IDX_ACCENT = 135;
  private static final int SHEET_PLTE_COLORS = 136;
  private static final int FONT_W = 5;
  private static final int FONT_H = 7;

  private static final byte[] CANVAS_DOMAIN = "sozo_sprite_canvas\0".getBytes(StandardCharsets.UTF_8);

  private SpriteFrameRenderer() {}

  /** 512-tile OBJ pixel model ({@code 0..15} color per pixel; tracks which tiles were loaded). */
  public static final class ObjVram {
    private final byte[] pixels = new byte[OBJ_TILES * 64];
    private final boolean[] loaded = new boolean[OBJ_TILES];
    private final int mode;

    public ObjVram(int mode) {
      if (mode != MODE_STATIC && mode != MODE_DYNAMIC) {
        throw new IllegalArgumentException("mode must be MODE_STATIC or MODE_DYNAMIC: " + mode);
      }
      this.mode = mode;
    }

    public int mode() {
      return mode;
    }

    /**
     * Copies sheet tiles {@code [srcStartTile, srcEndTile)} of a 16-tile-wide 4bpp sheet image to
     * OBJ tiles starting at {@code dstTile} (tiles past 511 are dropped).
     */
    public ObjVram loadSheet(IndexedPng.Image sheet, int srcStartTile, int srcEndTile, int dstTile) {
      Objects.requireNonNull(sheet, "sheet");
      int widthTiles = sheet.width() / 8;
      if (widthTiles < 1) {
        throw new IllegalArgumentException("sheet narrower than one tile");
      }
      int sheetTiles = widthTiles * (sheet.height() / 8);
      int end = Math.min(srcEndTile, sheetTiles);
      for (int s = Math.max(0, srcStartTile); s < end; s++) {
        int d = dstTile + (s - srcStartTile);
        if (d < 0 || d >= OBJ_TILES) {
          continue;
        }
        int sx = (s % widthTiles) * 8;
        int sy = (s / widthTiles) * 8;
        for (int py = 0; py < 8; py++) {
          for (int px = 0; px < 8; px++) {
            pixels[d * 64 + py * 8 + px] =
                (byte) (sheet.indices()[(sy + py) * sheet.width() + sx + px] & 0x0F);
          }
        }
        loaded[d] = true;
      }
      return this;
    }

    /** Copies an entire sheet starting at OBJ tile {@code dstTile}. */
    public ObjVram loadSheet(IndexedPng.Image sheet, int dstTile) {
      return loadSheet(sheet, 0, Integer.MAX_VALUE, dstTile);
    }

    /** Sets one tile's 64 pixels directly ({@code 0..15}); used by tests and tooling. */
    public ObjVram setTile(int tile, byte[] tilePixels64) {
      if (tile < 0 || tile >= OBJ_TILES || tilePixels64.length != 64) {
        throw new IllegalArgumentException("bad tile/pixels");
      }
      for (int i = 0; i < 64; i++) {
        pixels[tile * 64 + i] = (byte) (tilePixels64[i] & 0x0F);
      }
      loaded[tile] = true;
      return this;
    }

    public boolean isLoaded(int tile) {
      return tile >= 0 && tile < OBJ_TILES && loaded[tile];
    }

    public int pixel(int tile, int x, int y) {
      return pixels[(tile & 0x1FF) * 64 + (y & 7) * 8 + (x & 7)];
    }

    /** OBJ tile for sub-tile {@code (c, r)} of a large piece starting at {@code tile}. */
    public int subTile(int tile, int c, int r) {
      if (mode == MODE_DYNAMIC) {
        return (tile + c + 16 * r) & 0x1FF;
      }
      int name = tile & 0x100;
      int row = ((tile >>> 4) + r) & 0x0F;
      int col = (tile + c) & 0x0F;
      return name | (row << 4) | col;
    }
  }

  /** Half-open bounds {@code [minX, maxX) x [minY, maxY)} in entity-relative pixels. */
  public record Bounds(int minX, int minY, int maxX, int maxY) {
    public int width() {
      return maxX - minX;
    }

    public int height() {
      return maxY - minY;
    }

    public boolean isEmpty() {
      return maxX <= minX || maxY <= minY;
    }

    public Bounds union(Bounds o) {
      if (o == null || o.isEmpty()) {
        return this;
      }
      if (isEmpty()) {
        return o;
      }
      return new Bounds(
          Math.min(minX, o.minX), Math.min(minY, o.minY),
          Math.max(maxX, o.maxX), Math.max(maxY, o.maxY));
    }

    public static Bounds empty() {
      return new Bounds(0, 0, 0, 0);
    }
  }

  /** Origin-aligned indexed canvas. */
  public record Canvas(int width, int height, int originX, int originY, byte[] indices) {
    public Canvas {
      if (width < 1 || height < 1) {
        throw new IllegalArgumentException("canvas must be >= 1x1: " + width + "x" + height);
      }
      Objects.requireNonNull(indices, "indices");
      if (indices.length != width * height) {
        throw new IllegalArgumentException("indices length != width*height");
      }
    }

    public int at(int x, int y) {
      return indices[y * width + x] & 0xFF;
    }

    public String sha256() {
      return canvasSha256(width, height, indices);
    }

    public boolean isBlank() {
      for (byte b : indices) {
        if (b != 0) {
          return false;
        }
      }
      return true;
    }
  }

  /** Union of all pieces' unflipped rectangles, or empty bounds for a piece-less frame. */
  public static Bounds bounds(List<Piece> pieces) {
    Bounds b = Bounds.empty();
    for (Piece p : pieces) {
      b = b.union(new Bounds(p.x(), p.y(), p.x() + p.sizePx(), p.y() + p.sizePx()));
    }
    return b;
  }

  public static Bounds bounds(Frame frame) {
    return bounds(frame.pieces());
  }

  /** Renders {@code frame}'s pieces (normal orientation) into a new canvas. */
  public static Canvas render(Frame frame, ObjVram vram, int width, int height, int originX, int originY) {
    return render(frame.pieces(), vram, width, height, originX, originY, 0);
  }

  /**
   * Renders {@code frame}'s pieces with an explicit runtime CGRAM {@code paletteXor} ({@code
   * 0..7}), where {@code effectiveRow = piece.palette() ^ paletteXor}.
   */
  public static Canvas render(
      Frame frame, ObjVram vram, int width, int height, int originX, int originY, int paletteXor) {
    return render(frame.pieces(), vram, width, height, originX, originY, paletteXor);
  }

  /** Renders pieces (normal orientation) into a new canvas; out-of-canvas pixels are clipped. */
  public static Canvas render(
      List<Piece> pieces, ObjVram vram, int width, int height, int originX, int originY) {
    return render(pieces, vram, width, height, originX, originY, 0);
  }

  /**
   * Renders pieces (normal orientation) into a new canvas, XORing {@code paletteXor} ({@code 0..7})
   * into each piece's OAM palette row ({@code effectiveRow = piece.palette() ^ paletteXor}).
   */
  public static Canvas render(
      List<Piece> pieces,
      ObjVram vram,
      int width,
      int height,
      int originX,
      int originY,
      int paletteXor) {
    Objects.requireNonNull(pieces, "pieces");
    Objects.requireNonNull(vram, "vram");
    checkPaletteRow("paletteXor", paletteXor);
    byte[] out = new byte[width * height];
    for (Piece p : pieces) {
      int size = p.sizePx();
      int baseX = originX + p.x();
      int baseY = originY + p.y();
      int effectiveRow = (p.palette() ^ paletteXor) & 7;
      for (int py = 0; py < size; py++) {
        int cy = baseY + py;
        if (cy < 0 || cy >= height) {
          continue;
        }
        int sy = p.vFlip() ? size - 1 - py : py;
        for (int px = 0; px < size; px++) {
          int cx = baseX + px;
          if (cx < 0 || cx >= width) {
            continue;
          }
          int di = cy * width + cx;
          if (out[di] != 0) {
            continue; // earlier OAM entry already drew an opaque pixel here
          }
          int sx = p.hFlip() ? size - 1 - px : px;
          int tile = size == 16 ? vram.subTile(p.tile(), sx >>> 3, sy >>> 3) : (p.tile() & 0x1FF);
          int color = vram.pixel(tile, sx & 7, sy & 7);
          if (color != 0) {
            out[di] = (byte) ((effectiveRow << 4) | color);
          }
        }
      }
    }
    return new Canvas(width, height, originX, originY, out);
  }

  /**
   * Applies a runtime CGRAM palette-row XOR ({@code 0..7}) to an existing 8-bit indexed sprite
   * canvas ({@code effectiveRow = ((idx >>> 4) & 7) ^ paletteXor}). Transparent pixels ({@code
   * color == 0}) remain {@code 0}.
   */
  public static Canvas applyPaletteXor(Canvas canvas, int paletteXor) {
    Objects.requireNonNull(canvas, "canvas");
    checkPaletteRow("paletteXor", paletteXor);
    byte[] src = canvas.indices();
    byte[] out = new byte[src.length];
    for (int i = 0; i < src.length; i++) {
      int idx = src[i] & 0xFF;
      int color = idx & 0x0F;
      if (color != 0) {
        int row = (idx >>> 4) & 7;
        out[i] = (byte) (((row ^ paletteXor) << 4) | color);
      }
    }
    return new Canvas(canvas.width(), canvas.height(), canvas.originX(), canvas.originY(), out);
  }

  /**
   * Remaps every opaque pixel in {@code canvas} onto {@code paletteRow} ({@code 0..7}), preserving
   * each pixel's 4-bit color index ({@code 1..15}). Transparent pixels remain {@code 0}.
   */
  public static Canvas remapPaletteRow(Canvas canvas, int paletteRow) {
    Objects.requireNonNull(canvas, "canvas");
    checkPaletteRow("paletteRow", paletteRow);
    byte[] src = canvas.indices();
    byte[] out = new byte[src.length];
    int rowBits = paletteRow << 4;
    for (int i = 0; i < src.length; i++) {
      int color = src[i] & 0x0F;
      if (color != 0) {
        out[i] = (byte) (rowBits | color);
      }
    }
    return new Canvas(canvas.width(), canvas.height(), canvas.originX(), canvas.originY(), out);
  }

  /**
   * Selects frame IDs to display in a preview or contact sheet. When {@code requestedFrames} is
   * non-empty, validates every ID against {@code actor} and preserves the requested order;
   * otherwise picks one representative frame per animation (deduplicated, capped at {@link
   * #DEFAULT_MAX_PREVIEW_FRAMES}), falling back to declared frames if no animations have steps.
   */
  public static List<String> selectPreviewFrames(ActorSprite actor, List<String> requestedFrames) {
    Objects.requireNonNull(actor, "actor");
    if (requestedFrames != null && !requestedFrames.isEmpty()) {
      List<String> out = new ArrayList<>(requestedFrames.size());
      for (String raw : requestedFrames) {
        String id = raw == null ? "" : raw.trim();
        if (id.isEmpty()) {
          continue;
        }
        if (!actor.frames().containsKey(id)) {
          throw new IllegalArgumentException(
              "Unknown frame '" + id + "' for actor '" + actor.slug() + "'");
        }
        out.add(id);
      }
      if (!out.isEmpty()) {
        return Collections.unmodifiableList(out);
      }
    }
    Set<String> picked = new LinkedHashSet<>();
    for (SpriteAnimation anim : actor.animations()) {
      for (AnimStepRef step : anim.steps()) {
        if (actor.frames().containsKey(step.frameId())) {
          picked.add(step.frameId());
          break;
        }
      }
      if (picked.size() >= DEFAULT_MAX_PREVIEW_FRAMES) {
        break;
      }
    }
    if (picked.isEmpty()) {
      for (String id : actor.frames().keySet()) {
        picked.add(id);
        if (picked.size() >= DEFAULT_MAX_PREVIEW_FRAMES) {
          break;
        }
      }
    }
    if (picked.isEmpty()) {
      throw new IllegalArgumentException("Actor '" + actor.slug() + "' has no frames to preview");
    }
    return Collections.unmodifiableList(new ArrayList<>(picked));
  }

  /**
   * Renders one frame of {@code actor} with an explicit CGRAM {@code paletteXor} ({@code 0..7}).
   * Uses {@code vram} + {@code oamPieces} when {@code vram != null} and pieces are present,
   * otherwise loads the frame PNG from {@code actorDir} (mapping 4bpp canvases onto {@code
   * defaultPaletteRow}).
   */
  public static Canvas renderActorFrame(
      ActorSprite actor, String frameId, Path actorDir, ObjVram vram, int paletteXor)
      throws IOException {
    Objects.requireNonNull(actor, "actor");
    Objects.requireNonNull(frameId, "frameId");
    checkPaletteRow("paletteXor", paletteXor);
    SpriteFrame frame = actor.frames().get(frameId);
    if (frame == null) {
      throw new IllegalArgumentException(
          "Unknown frame '" + frameId + "' for actor '" + actor.slug() + "'");
    }
    if (vram != null && !frame.oamPieces().isEmpty()) {
      return render(
          frame.oamPieces(),
          vram,
          actor.canvasWidth(),
          actor.canvasHeight(),
          actor.originX(),
          actor.originY(),
          paletteXor);
    }
    if (actorDir == null || frame.imagePath() == null) {
      throw new IOException(
          "Cannot render frame '" + frameId + "' without ObjVram or frame image path");
    }
    IndexedPng.Image img = IndexedPng.decode(Files.readAllBytes(actorDir.resolve(frame.imagePath())));
    Canvas base =
        new Canvas(img.width(), img.height(), actor.originX(), actor.originY(), img.indices());
    if (img.bitDepth() <= 4) {
      base = remapPaletteRow(base, frame.defaultPaletteRow());
    }
    return applyPaletteXor(base, paletteXor);
  }

  /**
   * Loads an 8-row OBJ RGB palette ({@code 128 * 3} bytes) from a single palette/CGRAM JSON file.
   * When the file contains {@code >= 256} colors, the SNES OBJ half ({@code 128..255}) is used;
   * otherwise indices {@code 0..min(len, 128)} are mapped directly into OBJ rows {@code 0..7}.
   */
  public static byte[] loadCgramObjPaletteRgb(Path cgramJson) throws IOException {
    Objects.requireNonNull(cgramJson, "cgramJson");
    int[] words = PaletteCodec.fromJson(JsonParser.parseObject(cgramJson));
    int[] obj = new int[PREVIEW_COLORS];
    int offset = words.length >= 256 ? 128 : 0;
    int count = Math.min(PREVIEW_COLORS, Math.max(0, words.length - offset));
    System.arraycopy(words, offset, obj, 0, count);
    return previewPaletteFromBgr555(obj);
  }

  /**
   * Builds an 8-row OBJ RGB palette ({@code 128 * 3} bytes) from a palette directory (e.g. {@code
   * kintsugi/palettes}) and optional {@link SpritePackManifest} slice definitions plus sparse
   * {@link PaletteColorOverride}s. Pre-seeds resident OBJ rows 0..1 from {@code pal_198000.json}
   * when present, overlays all pack slices, and fills any remaining rows from {@code
   * fallbackPaletteRgb} or {@link #greyPreviewPalette()}.
   */
  public static byte[] loadObjPaletteRgb(
      Path paletteDir,
      SpritePackManifest pack,
      List<PaletteColorOverride> overrides,
      byte[] fallbackPaletteRgb)
      throws IOException {
    int[] obj = new int[PREVIEW_COLORS];
    boolean[] rowFilled = new boolean[PALETTE_XOR_COUNT];
    Map<String, int[]> loaded = new HashMap<>();

    if (paletteDir != null && Files.isDirectory(paletteDir)) {
      Path resident = paletteDir.resolve("pal_198000.json");
      if (Files.isRegularFile(resident)) {
        int[] words = loadPaletteWithOverrides(paletteDir, "pal.198000", overrides, loaded);
        int n = Math.min(32, words.length);
        for (int i = 0; i < n; i++) {
          obj[i] = words[i];
          rowFilled[i >>> 4] = true;
        }
      }
      if (pack != null) {
        for (PaletteSliceRef slice : pack.objPalettes()) {
          Path palFile = paletteDir.resolve(slice.paletteAtomId().replace('.', '_') + ".json");
          if (!Files.isRegularFile(palFile)) {
            continue;
          }
          int[] words =
              loadPaletteWithOverrides(paletteDir, slice.paletteAtomId(), overrides, loaded);
          for (int c = slice.srcStartCol(); c < slice.srcEndCol() && c < words.length; c++) {
            int d = slice.dstCgramCol() - 128 + (c - slice.srcStartCol());
            if (d >= 0 && d < PREVIEW_COLORS) {
              obj[d] = words[c];
              rowFilled[d >>> 4] = true;
            }
          }
        }
      }
    }

    byte[] rgb = previewPaletteFromBgr555(obj);
    byte[] fallback = greyPreviewPalette();
    for (int r = 0; r < PALETTE_XOR_COUNT; r++) {
      if (rowFilled[r]) {
        continue;
      }
      byte[] src = hasNonBlackRow(fallbackPaletteRgb, r) ? fallbackPaletteRgb : fallback;
      System.arraycopy(src, r * 16 * 3, rgb, r * 16 * 3, 16 * 3);
    }
    return rgb;
  }

  /** Reads the preview {@code PLTE} from an actor's first readable lifted frame PNG. */
  public static byte[] readActorFallbackPaletteRgb(ActorSprite actor, Path actorDir)
      throws IOException {
    Objects.requireNonNull(actor, "actor");
    byte[] fallback = greyPreviewPalette();
    if (actorDir == null) {
      return fallback;
    }
    for (SpriteFrame f : actor.frames().values()) {
      if (f.imagePath() == null) {
        continue;
      }
      Path p = actorDir.resolve(f.imagePath());
      if (!Files.isRegularFile(p)) {
        continue;
      }
      IndexedPng.Image img = IndexedPng.decode(Files.readAllBytes(p));
      byte[] out = fallback.clone();
      int copy = Math.min(out.length, img.paletteRgb().length);
      System.arraycopy(img.paletteRgb(), 0, out, 0, copy);
      return out;
    }
    return fallback;
  }

  /**
   * Renders an 8-row CGRAM palette-XOR contact sheet ({@code N=0..7}) for {@code baseFrames} using
   * {@link #DEFAULT_CONTACT_SHEET_SCALE}.
   */
  public static byte[] renderPaletteXorContactSheetPng(
      List<Canvas> baseFrames, byte[] objPaletteRgb128) {
    return renderPaletteXorContactSheetPng(
        baseFrames, null, objPaletteRgb128, new int[] {0, 1, 2, 3, 4, 5, 6, 7},
        DEFAULT_CONTACT_SHEET_SCALE);
  }

  /**
   * Renders a CGRAM palette-XOR contact sheet for the requested {@code xorValues} (e.g. {@code
   * {0..7}} or a single {@code {N}}) and returns an encoded 8-bit indexed PNG.
   */
  public static byte[] renderPaletteXorContactSheetPng(
      List<Canvas> baseFrames,
      List<String> frameLabels,
      byte[] objPaletteRgb128,
      int[] xorValues,
      int scale) {
    return IndexedPng.encode(
        renderPaletteXorContactSheet(baseFrames, frameLabels, objPaletteRgb128, xorValues, scale));
  }

  /**
   * Renders a CGRAM palette-XOR contact sheet as an 8-bit {@link IndexedPng.Image} whose {@code
   * PLTE} holds all 8 OBJ palette rows at indices {@code 0..127} plus crisp UI chrome/label colors
   * at {@code 128..135}.
   */
  public static IndexedPng.Image renderPaletteXorContactSheet(
      List<Canvas> baseFrames,
      List<String> frameLabels,
      byte[] objPaletteRgb128,
      int[] xorValues,
      int scale) {
    Objects.requireNonNull(baseFrames, "baseFrames");
    Objects.requireNonNull(xorValues, "xorValues");
    if (baseFrames.isEmpty()) {
      throw new IllegalArgumentException("Contact sheet requires at least one frame");
    }
    if (xorValues.length == 0) {
      throw new IllegalArgumentException("Contact sheet requires at least one paletteXor value");
    }
    if (scale < 1 || scale > 8) {
      throw new IllegalArgumentException("scale must be in 1..8: " + scale);
    }
    for (int xor : xorValues) {
      checkPaletteRow("paletteXor", xor);
    }

    int maxW = 1;
    int maxH = 1;
    for (Canvas c : baseFrames) {
      Objects.requireNonNull(c, "frame canvas");
      maxW = Math.max(maxW, c.width());
      maxH = Math.max(maxH, c.height());
    }

    boolean hasHeader = frameLabels != null && !frameLabels.isEmpty();
    int labelScale = scale >= 2 ? 2 : 1;
    int headerScale = 1;
    int outerPad = 6;
    int cellPad = 6;
    int cellGap = 4;
    int rowGap = 4;

    int labelW = Math.max(36, (3 * (FONT_W + 1) - 1) * labelScale + 12);
    int minCellW = 36;
    if (hasHeader) {
      for (int i = 0; i < baseFrames.size(); i++) {
        String lbl = i < frameLabels.size() && frameLabels.get(i) != null ? frameLabels.get(i) : "";
        int textW = lbl.isEmpty() ? 0 : (lbl.length() * (FONT_W + 1) - 1) * headerScale + 8;
        minCellW = Math.max(minCellW, textW);
      }
    }
    int cellW = Math.max(minCellW, maxW * scale + 2 * cellPad);
    int cellH = Math.max(FONT_H * labelScale + 10, maxH * scale + 2 * cellPad);
    int headerH = hasHeader ? (FONT_H * headerScale + 10) : 0;

    int cols = baseFrames.size();
    int rows = xorValues.length;
    int sheetW = outerPad * 2 + labelW + cellGap + cols * cellW + (cols - 1) * cellGap;
    int sheetH =
        outerPad * 2
            + (hasHeader ? headerH + rowGap : 0)
            + rows * cellH
            + (rows - 1) * rowGap;

    byte[] px = new byte[sheetW * sheetH];
    Arrays.fill(px, (byte) SHEET_IDX_BG);

    int gridX0 = outerPad + labelW + cellGap;
    int contentY0 = outerPad + (hasHeader ? headerH + rowGap : 0);

    if (hasHeader) {
      fillRect(px, sheetW, sheetH, outerPad, outerPad, labelW, headerH, SHEET_IDX_GUTTER);
      drawRectBorder(px, sheetW, sheetH, outerPad, outerPad, labelW, headerH, SHEET_IDX_BORDER);
      drawTextCentered(
          px, sheetW, sheetH, "XOR", outerPad, outerPad, labelW, headerH, headerScale, SHEET_IDX_SUBTEXT);
      for (int col = 0; col < cols; col++) {
        int cx = gridX0 + col * (cellW + cellGap);
        fillRect(px, sheetW, sheetH, cx, outerPad, cellW, headerH, SHEET_IDX_GUTTER);
        drawRectBorder(px, sheetW, sheetH, cx, outerPad, cellW, headerH, SHEET_IDX_BORDER);
        String lbl =
            col < frameLabels.size() && frameLabels.get(col) != null
                ? frameLabels.get(col)
                : ("F" + col);
        drawTextCentered(
            px, sheetW, sheetH, lbl, cx, outerPad, cellW, headerH, headerScale, SHEET_IDX_SUBTEXT);
      }
    }

    int checkerTile = Math.max(4, 4 * scale);
    for (int row = 0; row < rows; row++) {
      int xor = xorValues[row];
      int ry = contentY0 + row * (cellH + rowGap);

      // Left row gutter label: N=0 .. N=7
      fillRect(px, sheetW, sheetH, outerPad, ry, labelW, cellH, SHEET_IDX_GUTTER);
      drawRectBorder(px, sheetW, sheetH, outerPad, ry, labelW, cellH, SHEET_IDX_BORDER);
      int textColor = xor == 0 ? SHEET_IDX_ACCENT : SHEET_IDX_TEXT;
      drawTextCentered(
          px, sheetW, sheetH, "N=" + xor, outerPad, ry, labelW, cellH, labelScale, textColor);

      for (int col = 0; col < cols; col++) {
        Canvas frame = baseFrames.get(col);
        int cx = gridX0 + col * (cellW + cellGap);
        fillChecker(px, sheetW, sheetH, cx, ry, cellW, cellH, checkerTile);
        drawRectBorder(px, sheetW, sheetH, cx, ry, cellW, cellH, SHEET_IDX_BORDER);

        int drawW = frame.width() * scale;
        int drawH = frame.height() * scale;
        int ox = cx + (cellW - drawW) / 2;
        int oy = ry + (cellH - drawH) / 2;
        for (int fy = 0; fy < frame.height(); fy++) {
          for (int fx = 0; fx < frame.width(); fx++) {
            int idx = frame.at(fx, fy);
            int color = idx & 0x0F;
            if (color == 0) {
              continue;
            }
            int effRow = ((idx >>> 4) & 7) ^ xor;
            byte outIdx = (byte) ((effRow << 4) | color);
            for (int sy = 0; sy < scale; sy++) {
              int dy = oy + fy * scale + sy;
              if (dy < 0 || dy >= sheetH) {
                continue;
              }
              int rowOff = dy * sheetW;
              for (int sx = 0; sx < scale; sx++) {
                int dx = ox + fx * scale + sx;
                if (dx >= 0 && dx < sheetW) {
                  px[rowOff + dx] = outIdx;
                }
              }
            }
          }
        }
      }
    }

    byte[] plte = buildContactSheetPalette(objPaletteRgb128);
    return new IndexedPng.Image(sheetW, sheetH, 8, px, plte);
  }

  /**
   * Domain-separated SHA-256 of canvas indices: {@code SHA-256("sozo_sprite_canvas\0" || u16le w ||
   * u16le h || indices)}.
   */
  public static String canvasSha256(int width, int height, byte[] indices) {
    MessageDigest md = Hashes.newSha256();
    md.update(CANVAS_DOMAIN);
    md.update((byte) width);
    md.update((byte) (width >>> 8));
    md.update((byte) height);
    md.update((byte) (height >>> 8));
    md.update(indices);
    return Hashes.toHexLower(md.digest());
  }

  /**
   * Encodes the canvas as an 8-bit indexed PNG. {@code previewPaletteRgb} supplies up to 256 RGB
   * triples (normally {@link #PREVIEW_COLORS} OBJ colors); it is extended with black if any index
   * exceeds it.
   */
  public static byte[] encodePng(Canvas canvas, byte[] previewPaletteRgb) {
    int maxIndex = 0;
    for (byte b : canvas.indices()) {
      maxIndex = Math.max(maxIndex, b & 0xFF);
    }
    byte[] plte = previewPaletteRgb == null ? greyPreviewPalette() : previewPaletteRgb;
    int colors = Math.max(plte.length / 3, maxIndex + 1);
    if (colors * 3 != plte.length) {
      byte[] ext = new byte[colors * 3];
      System.arraycopy(plte, 0, ext, 0, Math.min(plte.length, ext.length));
      plte = ext;
    }
    return IndexedPng.encode(canvas.width(), canvas.height(), 8, canvas.indices(), plte);
  }

  /** Decodes an indexed PNG into a canvas with the given origin. */
  public static Canvas decodePng(byte[] png, int originX, int originY) {
    IndexedPng.Image img = IndexedPng.decode(png);
    return new Canvas(img.width(), img.height(), originX, originY, img.indices());
  }

  public static Canvas readPng(Path png, int originX, int originY) throws IOException {
    return decodePng(Files.readAllBytes(png), originX, originY);
  }

  /** Reads a sheet PNG (16-tile-wide, 4bpp indices). */
  public static IndexedPng.Image readSheet(Path png) throws IOException {
    return IndexedPng.decode(Files.readAllBytes(png));
  }

  /**
   * Builds an RGB preview palette ({@code 128 * 3} bytes) from 128 OBJ CGRAM BGR555 words
   * (CGRAM {@code 128..255}).
   */
  public static byte[] previewPaletteFromBgr555(int[] objWords128) {
    byte[] rgb = new byte[PREVIEW_COLORS * 3];
    for (int i = 0; i < PREVIEW_COLORS; i++) {
      int w = i < objWords128.length ? objWords128[i] : 0;
      int r5 = w & 0x1F;
      int g5 = (w >>> 5) & 0x1F;
      int b5 = (w >>> 10) & 0x1F;
      rgb[i * 3] = (byte) ((r5 << 3) | (r5 >>> 2));
      rgb[i * 3 + 1] = (byte) ((g5 << 3) | (g5 >>> 2));
      rgb[i * 3 + 2] = (byte) ((b5 << 3) | (b5 >>> 2));
    }
    return rgb;
  }

  /** Deterministic fallback preview palette: per row a hue ramp so rows stay distinguishable. */
  public static byte[] greyPreviewPalette() {
    byte[] rgb = new byte[PREVIEW_COLORS * 3];
    for (int i = 0; i < PREVIEW_COLORS; i++) {
      int row = i >>> 4;
      int c = i & 15;
      int v = c * 17;
      rgb[i * 3] = (byte) ((row & 1) != 0 ? v : (v * 3) / 4);
      rgb[i * 3 + 1] = (byte) ((row & 2) != 0 ? v : (v * 3) / 4);
      rgb[i * 3 + 2] = (byte) ((row & 4) != 0 ? v : (v * 3) / 4);
    }
    return rgb;
  }

  private static void checkPaletteRow(String name, int value) {
    if (value < 0 || value >= PALETTE_XOR_COUNT) {
      throw new IllegalArgumentException(name + " must be in 0..7, got: " + value);
    }
  }

  private static int[] loadPaletteWithOverrides(
      Path paletteDir,
      String atomId,
      List<PaletteColorOverride> overrides,
      Map<String, int[]> cache)
      throws IOException {
    int[] existing = cache.get(atomId);
    if (existing != null) {
      return existing;
    }
    Path file = paletteDir.resolve(atomId.replace('.', '_') + ".json");
    int[] words = PaletteCodec.fromJson(JsonParser.parseObject(file)).clone();
    if (overrides != null) {
      for (PaletteColorOverride ov : overrides) {
        if (atomId.equals(ov.paletteAtomId())) {
          int idx = ov.row() * 16 + ov.col();
          if (idx >= 0 && idx < words.length) {
            words[idx] = ov.bgr555();
          }
        }
      }
    }
    cache.put(atomId, words);
    return words;
  }

  private static boolean hasNonBlackRow(byte[] rgb, int row) {
    if (rgb == null || rgb.length < (row + 1) * 16 * 3) {
      return false;
    }
    int base = row * 16 * 3;
    for (int c = 1; c < 16; c++) {
      int o = base + c * 3;
      if (rgb[o] != 0 || rgb[o + 1] != 0 || rgb[o + 2] != 0) {
        return true;
      }
    }
    return false;
  }

  private static byte[] buildContactSheetPalette(byte[] objPaletteRgb128) {
    byte[] base = objPaletteRgb128 == null ? greyPreviewPalette() : objPaletteRgb128;
    byte[] plte = new byte[SHEET_PLTE_COLORS * 3];
    byte[] fallback = greyPreviewPalette();
    System.arraycopy(fallback, 0, plte, 0, PREVIEW_COLORS * 3);
    System.arraycopy(base, 0, plte, 0, Math.min(PREVIEW_COLORS * 3, base.length));
    setRgb(plte, SHEET_IDX_BG, 24, 26, 32);
    setRgb(plte, SHEET_IDX_GUTTER, 32, 36, 46);
    setRgb(plte, SHEET_IDX_CHECK_A, 42, 47, 59);
    setRgb(plte, SHEET_IDX_CHECK_B, 35, 39, 50);
    setRgb(plte, SHEET_IDX_BORDER, 66, 74, 92);
    setRgb(plte, SHEET_IDX_TEXT, 240, 244, 248);
    setRgb(plte, SHEET_IDX_SUBTEXT, 176, 188, 208);
    setRgb(plte, SHEET_IDX_ACCENT, 255, 209, 102);
    return plte;
  }

  private static void setRgb(byte[] plte, int idx, int r, int g, int b) {
    plte[idx * 3] = (byte) r;
    plte[idx * 3 + 1] = (byte) g;
    plte[idx * 3 + 2] = (byte) b;
  }

  private static void fillRect(
      byte[] px, int w, int h, int x0, int y0, int rw, int rh, int colorIdx) {
    byte c = (byte) colorIdx;
    int x1 = Math.min(w, x0 + rw);
    int y1 = Math.min(h, y0 + rh);
    for (int y = Math.max(0, y0); y < y1; y++) {
      int row = y * w;
      for (int x = Math.max(0, x0); x < x1; x++) {
        px[row + x] = c;
      }
    }
  }

  private static void fillChecker(
      byte[] px, int w, int h, int x0, int y0, int rw, int rh, int tile) {
    int x1 = Math.min(w, x0 + rw);
    int y1 = Math.min(h, y0 + rh);
    for (int y = Math.max(0, y0); y < y1; y++) {
      int ty = (y - y0) / tile;
      int row = y * w;
      for (int x = Math.max(0, x0); x < x1; x++) {
        int tx = (x - x0) / tile;
        px[row + x] = (byte) (((tx + ty) & 1) == 0 ? SHEET_IDX_CHECK_A : SHEET_IDX_CHECK_B);
      }
    }
  }

  private static void drawRectBorder(
      byte[] px, int w, int h, int x0, int y0, int rw, int rh, int colorIdx) {
    if (rw <= 0 || rh <= 0) {
      return;
    }
    byte c = (byte) colorIdx;
    int x1 = x0 + rw - 1;
    int y1 = y0 + rh - 1;
    for (int x = Math.max(0, x0); x <= Math.min(w - 1, x1); x++) {
      if (y0 >= 0 && y0 < h) px[y0 * w + x] = c;
      if (y1 >= 0 && y1 < h) px[y1 * w + x] = c;
    }
    for (int y = Math.max(0, y0); y <= Math.min(h - 1, y1); y++) {
      if (x0 >= 0 && x0 < w) px[y * w + x0] = c;
      if (x1 >= 0 && x1 < w) px[y * w + x1] = c;
    }
  }

  private static void drawTextCentered(
      byte[] px,
      int w,
      int h,
      String rawText,
      int boxX,
      int boxY,
      int boxW,
      int boxH,
      int scale,
      int colorIdx) {
    if (rawText == null || rawText.isEmpty()) {
      return;
    }
    String text = rawText.toUpperCase(Locale.ROOT);
    int maxChars = Math.max(1, (boxW - 4) / ((FONT_W + 1) * scale));
    if (text.length() > maxChars) {
      text = text.substring(0, maxChars);
    }
    int textW = (text.length() * (FONT_W + 1) - 1) * scale;
    int textH = FONT_H * scale;
    int startX = boxX + (boxW - textW) / 2;
    int startY = boxY + (boxH - textH) / 2;
    byte c = (byte) colorIdx;
    for (int i = 0; i < text.length(); i++) {
      int[] glyph = glyph5x7(text.charAt(i));
      int gx = startX + i * (FONT_W + 1) * scale;
      for (int row = 0; row < FONT_H; row++) {
        int bits = glyph[row];
        for (int col = 0; col < FONT_W; col++) {
          if ((bits & (1 << (FONT_W - 1 - col))) == 0) {
            continue;
          }
          for (int sy = 0; sy < scale; sy++) {
            int dy = startY + row * scale + sy;
            if (dy < 0 || dy >= h) continue;
            int rowOff = dy * w;
            for (int sx = 0; sx < scale; sx++) {
              int dx = gx + col * scale + sx;
              if (dx >= 0 && dx < w) {
                px[rowOff + dx] = c;
              }
            }
          }
        }
      }
    }
  }

  private static int[] glyph5x7(char ch) {
    return switch (ch) {
      case '0' -> new int[] {0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E};
      case '1' -> new int[] {0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E};
      case '2' -> new int[] {0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F};
      case '3' -> new int[] {0x1E, 0x01, 0x01, 0x0E, 0x01, 0x01, 0x1E};
      case '4' -> new int[] {0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02};
      case '5' -> new int[] {0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E};
      case '6' -> new int[] {0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E};
      case '7' -> new int[] {0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08};
      case '8' -> new int[] {0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E};
      case '9' -> new int[] {0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C};
      case 'A' -> new int[] {0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11};
      case 'B' -> new int[] {0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E};
      case 'C' -> new int[] {0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E};
      case 'D' -> new int[] {0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C};
      case 'E' -> new int[] {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F};
      case 'F' -> new int[] {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10};
      case 'G' -> new int[] {0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F};
      case 'H' -> new int[] {0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11};
      case 'I' -> new int[] {0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E};
      case 'J' -> new int[] {0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C};
      case 'K' -> new int[] {0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11};
      case 'L' -> new int[] {0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F};
      case 'M' -> new int[] {0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11};
      case 'N' -> new int[] {0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11};
      case 'O' -> new int[] {0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E};
      case 'P' -> new int[] {0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10};
      case 'Q' -> new int[] {0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D};
      case 'R' -> new int[] {0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11};
      case 'S' -> new int[] {0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E};
      case 'T' -> new int[] {0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04};
      case 'U' -> new int[] {0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E};
      case 'V' -> new int[] {0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04};
      case 'W' -> new int[] {0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11};
      case 'X' -> new int[] {0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11};
      case 'Y' -> new int[] {0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04};
      case 'Z' -> new int[] {0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F};
      case '=' -> new int[] {0x00, 0x00, 0x1F, 0x00, 0x1F, 0x00, 0x00};
      case '_' -> new int[] {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F};
      case '-' -> new int[] {0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00};
      case '.' -> new int[] {0x00, 0x00, 0x00, 0x00, 0x00, 0x0C, 0x0C};
      case ':' -> new int[] {0x00, 0x0C, 0x0C, 0x00, 0x0C, 0x0C, 0x00};
      case '+' -> new int[] {0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00};
      case '/' -> new int[] {0x01, 0x02, 0x02, 0x04, 0x08, 0x08, 0x10};
      case ' ' -> new int[] {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
      default -> new int[] {0x0E, 0x11, 0x02, 0x04, 0x04, 0x00, 0x04};
    };
  }
}
