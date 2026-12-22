package sozo.sozosprite.aseprite;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Clean-room, pure-Java bidirectional codec for the publicly documented Aseprite binary file format
 * ({@code .aseprite} / {@code .ase}).
 *
 * <p>Supported on write: 128-byte header ({@code 0xA5E0}), frame headers ({@code 0xF1FA}), new
 * palette chunk ({@code 0x2019}), layer chunks ({@code 0x2004}), cel chunks ({@code 0x2005}: raw,
 * linked, and zlib-compressed image cels), tags chunk ({@code 0x2018}), slice chunks ({@code
 * 0x2022}) and user data chunks ({@code 0x2020}, text only) attached to layers, cels, tags and
 * slices.
 *
 * <p>Supported on read: all of the above plus the legacy palette chunks ({@code 0x0004} / {@code
 * 0x0011}); unknown chunks (color profile, external files, tilesets, ...) are skipped. Uses only
 * {@link java.util.zip.Deflater}/{@link java.util.zip.Inflater} (Android API 28+ safe; no AWT /
 * ImageIO).
 */
public final class AsepriteCodec {
  public static final int HEADER_MAGIC = 0xA5E0;
  public static final int FRAME_MAGIC = 0xF1FA;
  public static final int CHUNK_OLD_PALETTE_4 = 0x0004;
  public static final int CHUNK_OLD_PALETTE_11 = 0x0011;
  public static final int CHUNK_LAYER = 0x2004;
  public static final int CHUNK_CEL = 0x2005;
  public static final int CHUNK_CEL_EXTRA = 0x2006;
  public static final int CHUNK_COLOR_PROFILE = 0x2007;
  public static final int CHUNK_TAGS = 0x2018;
  public static final int CHUNK_PALETTE = 0x2019;
  public static final int CHUNK_USER_DATA = 0x2020;
  public static final int CHUNK_SLICE = 0x2022;

  public static final int DEPTH_INDEXED = 8;
  public static final int DEPTH_GRAYSCALE = 16;
  public static final int DEPTH_RGBA = 32;

  public static final int CEL_RAW = 0;
  public static final int CEL_LINKED = 1;
  public static final int CEL_COMPRESSED = 2;
  public static final int CEL_COMPRESSED_TILEMAP = 3;

  public static final int LAYER_FLAG_VISIBLE = 1;
  public static final int LAYER_FLAG_EDITABLE = 2;

  public static final int SLICE_FLAG_NINE_PATCH = 1;
  public static final int SLICE_FLAG_PIVOT = 2;

  private static final int HEADER_BYTES = 128;
  private static final int FRAME_HEADER_BYTES = 16;
  private static final int HEADER_FLAG_LAYER_OPACITY_VALID = 1;
  private static final int HEADER_FLAG_LAYER_UUID = 4;

  private AsepriteCodec() {}

  /** One Aseprite layer (only normal image layers are emitted by {@link #encode}). */
  public record Layer(
      String name,
      int flags,
      int type,
      int childLevel,
      int blendMode,
      int opacity,
      String userData) {
    public Layer {
      Objects.requireNonNull(name, "layer.name");
      checkU16(flags, "layer.flags");
      checkU16(type, "layer.type");
      checkU16(childLevel, "layer.childLevel");
      checkU16(blendMode, "layer.blendMode");
      checkU8(opacity, "layer.opacity");
    }

    /** Visible + editable normal image layer at full opacity. */
    public static Layer normal(String name) {
      return new Layer(name, LAYER_FLAG_VISIBLE | LAYER_FLAG_EDITABLE, 0, 0, 0, 255, null);
    }

    public Layer withUserData(String text) {
      return new Layer(name, flags, type, childLevel, blendMode, opacity, text);
    }
  }

  /**
   * One cel. For {@link #CEL_LINKED} cels {@code linkedFrame} is the source frame index and {@code
   * pixels} is {@code null}; otherwise {@code pixels} holds {@code width * height * bytesPerPixel}
   * bytes (1 byte/pixel for indexed documents).
   */
  public record Cel(
      int layerIndex,
      int x,
      int y,
      int opacity,
      int celType,
      int zIndex,
      int width,
      int height,
      byte[] pixels,
      int linkedFrame,
      String userData) {
    public Cel {
      checkU16(layerIndex, "cel.layerIndex");
      checkS16(x, "cel.x");
      checkS16(y, "cel.y");
      checkU8(opacity, "cel.opacity");
      checkS16(zIndex, "cel.zIndex");
      if (celType == CEL_LINKED) {
        checkU16(linkedFrame, "cel.linkedFrame");
      } else if (celType == CEL_RAW || celType == CEL_COMPRESSED) {
        checkU16(width, "cel.width");
        checkU16(height, "cel.height");
        Objects.requireNonNull(pixels, "cel.pixels");
      } else if (celType != CEL_COMPRESSED_TILEMAP) {
        throw new IllegalArgumentException("Unsupported cel type: " + celType);
      }
    }

    /** Full-opacity zlib-compressed image cel. */
    public static Cel image(int layerIndex, int x, int y, int width, int height, byte[] pixels) {
      return new Cel(layerIndex, x, y, 255, CEL_COMPRESSED, 0, width, height, pixels, 0, null);
    }

    /** Cel linked to the cel on the same layer in {@code linkedFrame}. */
    public static Cel linked(int layerIndex, int linkedFrame) {
      return new Cel(layerIndex, 0, 0, 255, CEL_LINKED, 0, 0, 0, null, linkedFrame, null);
    }

    public Cel withUserData(String text) {
      return new Cel(
          layerIndex, x, y, opacity, celType, zIndex, width, height, pixels, linkedFrame, text);
    }

    public boolean isLinked() {
      return celType == CEL_LINKED;
    }
  }

  /** One frame: its duration in milliseconds and its cels. */
  public record AseFrame(int durationMs, List<Cel> cels) {
    public AseFrame {
      checkU16(durationMs, "frame.durationMs");
      cels = cels == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(cels));
    }
  }

  /** Animation tag spanning frames {@code fromFrame..toFrame} (inclusive). */
  public record Tag(
      String name, int fromFrame, int toFrame, int loopDirection, int repeat, String userData) {
    public Tag {
      Objects.requireNonNull(name, "tag.name");
      checkU16(fromFrame, "tag.fromFrame");
      checkU16(toFrame, "tag.toFrame");
      if (toFrame < fromFrame) {
        throw new IllegalArgumentException("tag " + name + " toFrame < fromFrame");
      }
      checkU8(loopDirection, "tag.loopDirection");
      checkU16(repeat, "tag.repeat");
    }

    public static Tag forward(String name, int fromFrame, int toFrame) {
      return new Tag(name, fromFrame, toFrame, 0, 0, null);
    }

    public Tag withUserData(String text) {
      return new Tag(name, fromFrame, toFrame, loopDirection, repeat, text);
    }
  }

  /** One slice key (bounds valid from {@code frame} onward). */
  public record SliceKey(
      int frame, int x, int y, int width, int height, boolean hasPivot, int pivotX, int pivotY) {
    public SliceKey {
      if (frame < 0 || width < 0 || height < 0) {
        throw new IllegalArgumentException("slice key frame/width/height must be >= 0");
      }
    }

    public static SliceKey rect(int frame, int x, int y, int width, int height) {
      return new SliceKey(frame, x, y, width, height, false, 0, 0);
    }

    public static SliceKey pivot(int frame, int x, int y, int width, int height, int px, int py) {
      return new SliceKey(frame, x, y, width, height, true, px, py);
    }
  }

  /** Named slice with per-frame keys (9-patch centers are read but not modeled). */
  public record Slice(String name, List<SliceKey> keys, String userData) {
    public Slice {
      Objects.requireNonNull(name, "slice.name");
      keys = keys == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(keys));
      if (keys.isEmpty()) {
        throw new IllegalArgumentException("slice " + name + " needs at least one key");
      }
      boolean pivot = keys.get(0).hasPivot();
      for (SliceKey k : keys) {
        if (k.hasPivot() != pivot) {
          throw new IllegalArgumentException("slice " + name + " mixes pivot/non-pivot keys");
        }
      }
    }

    public boolean hasPivot() {
      return keys.get(0).hasPivot();
    }

    /** Returns the key active at {@code frame} (last key whose frame &lt;= {@code frame}), or null. */
    public SliceKey keyAt(int frame) {
      SliceKey best = null;
      for (SliceKey k : keys) {
        if (k.frame() <= frame && (best == null || k.frame() >= best.frame())) {
          best = k;
        }
      }
      return best;
    }
  }

  /**
   * Complete Aseprite document.
   *
   * @param paletteRgba palette entries packed as {@code 0xRRGGBBAA}
   */
  public record AsepriteDocument(
      int width,
      int height,
      int colorDepth,
      int transparentIndex,
      int[] paletteRgba,
      List<Layer> layers,
      List<AseFrame> frames,
      List<Tag> tags,
      List<Slice> slices) {
    public AsepriteDocument {
      if (width < 1 || height < 1) {
        throw new IllegalArgumentException("Invalid canvas size " + width + "x" + height);
      }
      checkU16(width, "width");
      checkU16(height, "height");
      if (colorDepth != DEPTH_INDEXED && colorDepth != DEPTH_GRAYSCALE && colorDepth != DEPTH_RGBA) {
        throw new IllegalArgumentException("Unsupported color depth: " + colorDepth);
      }
      checkU8(transparentIndex, "transparentIndex");
      paletteRgba = paletteRgba == null ? new int[0] : paletteRgba.clone();
      if (paletteRgba.length > 65536) {
        throw new IllegalArgumentException("palette too large: " + paletteRgba.length);
      }
      layers = copy(layers);
      frames = copy(frames);
      tags = copy(tags);
      slices = copy(slices);
      if (frames.isEmpty()) {
        throw new IllegalArgumentException("document needs at least one frame");
      }
      if (frames.size() > 0xFFFF) {
        throw new IllegalArgumentException("too many frames: " + frames.size());
      }
      for (AseFrame f : frames) {
        for (Cel c : f.cels()) {
          if (c.layerIndex() >= layers.size()) {
            throw new IllegalArgumentException("cel references unknown layer " + c.layerIndex());
          }
          if (c.isLinked() && c.linkedFrame() >= frames.size()) {
            throw new IllegalArgumentException("cel links unknown frame " + c.linkedFrame());
          }
        }
      }
    }

    /** Convenience constructor for an indexed (8 bpp) document. */
    public static AsepriteDocument indexed(
        int width,
        int height,
        int transparentIndex,
        int[] paletteRgba,
        List<Layer> layers,
        List<AseFrame> frames,
        List<Tag> tags,
        List<Slice> slices) {
      return new AsepriteDocument(
          width, height, DEPTH_INDEXED, transparentIndex, paletteRgba, layers, frames, tags, slices);
    }

    @Override
    public int[] paletteRgba() {
      return paletteRgba.clone();
    }

    public int bytesPerPixel() {
      return colorDepth / 8;
    }

    /**
     * Resolves the pixel-bearing cel for {@code layerIndex} in {@code frameIndex}, following links;
     * returns {@code null} if the frame has no cel on that layer.
     */
    public Cel resolveCel(int frameIndex, int layerIndex) {
      int f = frameIndex;
      for (int guard = 0; guard <= frames.size(); guard++) {
        Cel found = null;
        for (Cel c : frames.get(f).cels()) {
          if (c.layerIndex() == layerIndex) {
            found = c;
            break;
          }
        }
        if (found == null) {
          return null;
        }
        if (!found.isLinked()) {
          return found;
        }
        f = found.linkedFrame();
      }
      throw new IllegalStateException("cyclic linked cels at frame " + frameIndex);
    }

    /** Returns the raw (unresolved) cel on {@code layerIndex} in {@code frameIndex}, or null. */
    public Cel celAt(int frameIndex, int layerIndex) {
      for (Cel c : frames.get(frameIndex).cels()) {
        if (c.layerIndex() == layerIndex) {
          return c;
        }
      }
      return null;
    }

    public Slice findSlice(String name) {
      for (Slice s : slices) {
        if (s.name().equals(name)) {
          return s;
        }
      }
      return null;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Encoding
  // ---------------------------------------------------------------------------------------------

  /** Encodes {@code doc} to a complete {@code .aseprite} file. */
  public static byte[] encode(AsepriteDocument doc) {
    Objects.requireNonNull(doc, "doc");
    int bpp = doc.bytesPerPixel();
    List<byte[]> frameBlobs = new ArrayList<>(doc.frames().size());
    for (int fi = 0; fi < doc.frames().size(); fi++) {
      AseFrame frame = doc.frames().get(fi);
      List<byte[]> chunks = new ArrayList<>();
      if (fi == 0) {
        if (doc.colorDepth() == DEPTH_INDEXED || doc.paletteRgba.length > 0) {
          chunks.add(chunk(CHUNK_PALETTE, paletteChunk(doc.paletteRgba)));
        }
        for (Layer l : doc.layers()) {
          chunks.add(chunk(CHUNK_LAYER, layerChunk(l)));
          if (l.userData() != null) {
            chunks.add(chunk(CHUNK_USER_DATA, userDataChunk(l.userData())));
          }
        }
        if (!doc.tags().isEmpty()) {
          chunks.add(chunk(CHUNK_TAGS, tagsChunk(doc.tags())));
          boolean anyUd = false;
          for (Tag t : doc.tags()) {
            anyUd |= t.userData() != null;
          }
          if (anyUd) {
            for (Tag t : doc.tags()) {
              chunks.add(chunk(CHUNK_USER_DATA, userDataChunk(t.userData())));
            }
          }
        }
        for (Slice s : doc.slices()) {
          chunks.add(chunk(CHUNK_SLICE, sliceChunk(s)));
          if (s.userData() != null) {
            chunks.add(chunk(CHUNK_USER_DATA, userDataChunk(s.userData())));
          }
        }
      }
      for (Cel c : frame.cels()) {
        chunks.add(chunk(CHUNK_CEL, celChunk(c, bpp)));
        if (c.userData() != null) {
          chunks.add(chunk(CHUNK_USER_DATA, userDataChunk(c.userData())));
        }
      }
      int size = FRAME_HEADER_BYTES;
      for (byte[] ch : chunks) {
        size += ch.length;
      }
      Buf fb = new Buf(size);
      fb.u32(size);
      fb.u16(FRAME_MAGIC);
      fb.u16(chunks.size() >= 0xFFFF ? 0xFFFF : chunks.size());
      fb.u16(frame.durationMs());
      fb.zeros(2);
      fb.u32(chunks.size());
      for (byte[] ch : chunks) {
        fb.bytes(ch);
      }
      frameBlobs.add(fb.toByteArray());
    }

    long total = HEADER_BYTES;
    for (byte[] b : frameBlobs) {
      total += b.length;
    }
    if (total > 0xFFFFFFFFL) {
      throw new IllegalArgumentException("Aseprite file too large");
    }
    Buf out = new Buf((int) total);
    out.u32(total);
    out.u16(HEADER_MAGIC);
    out.u16(doc.frames().size());
    out.u16(doc.width());
    out.u16(doc.height());
    out.u16(doc.colorDepth());
    out.u32(HEADER_FLAG_LAYER_OPACITY_VALID);
    out.u16(doc.frames().get(0).durationMs());
    out.u32(0);
    out.u32(0);
    out.u8(doc.colorDepth() == DEPTH_INDEXED ? doc.transparentIndex() : 0);
    out.zeros(3);
    int nColors = doc.paletteRgba.length;
    out.u16(Math.min(nColors, 0xFFFF));
    out.u8(1); // pixel width
    out.u8(1); // pixel height
    out.s16(0); // grid x
    out.s16(0); // grid y
    out.u16(16); // grid width
    out.u16(16); // grid height
    out.zeros(84);
    for (byte[] b : frameBlobs) {
      out.bytes(b);
    }
    return out.toByteArray();
  }

  private static byte[] chunk(int type, byte[] data) {
    Buf b = new Buf(6 + data.length);
    b.u32(6 + data.length);
    b.u16(type);
    b.bytes(data);
    return b.toByteArray();
  }

  private static byte[] paletteChunk(int[] rgba) {
    Buf b = new Buf(20 + rgba.length * 6);
    b.u32(rgba.length);
    b.u32(0);
    b.u32(Math.max(0, rgba.length - 1));
    b.zeros(8);
    for (int c : rgba) {
      b.u16(0);
      b.u8((c >>> 24) & 0xFF);
      b.u8((c >>> 16) & 0xFF);
      b.u8((c >>> 8) & 0xFF);
      b.u8(c & 0xFF);
    }
    return b.toByteArray();
  }

  private static byte[] layerChunk(Layer l) {
    Buf b = new Buf(32);
    b.u16(l.flags());
    b.u16(l.type());
    b.u16(l.childLevel());
    b.u16(0);
    b.u16(0);
    b.u16(l.blendMode());
    b.u8(l.opacity());
    b.zeros(3);
    b.string(l.name());
    if (l.type() == 2) {
      b.u32(0);
    }
    return b.toByteArray();
  }

  private static byte[] celChunk(Cel c, int bpp) {
    Buf b = new Buf(64);
    b.u16(c.layerIndex());
    b.s16(c.x());
    b.s16(c.y());
    b.u8(c.opacity());
    b.u16(c.celType());
    b.s16(c.zIndex());
    b.zeros(5);
    switch (c.celType()) {
      case CEL_LINKED:
        b.u16(c.linkedFrame());
        break;
      case CEL_RAW:
        checkPixels(c, bpp);
        b.u16(c.width());
        b.u16(c.height());
        b.bytes(c.pixels());
        break;
      case CEL_COMPRESSED:
        checkPixels(c, bpp);
        b.u16(c.width());
        b.u16(c.height());
        b.bytes(deflate(c.pixels()));
        break;
      default:
        throw new IllegalArgumentException("Cannot encode cel type " + c.celType());
    }
    return b.toByteArray();
  }

  private static void checkPixels(Cel c, int bpp) {
    long expected = (long) c.width() * c.height() * bpp;
    if (c.pixels().length != expected) {
      throw new IllegalArgumentException(
          "cel pixels length " + c.pixels().length + " != " + expected);
    }
  }

  private static byte[] tagsChunk(List<Tag> tags) {
    Buf b = new Buf(16 + tags.size() * 32);
    b.u16(tags.size());
    b.zeros(8);
    for (Tag t : tags) {
      b.u16(t.fromFrame());
      b.u16(t.toFrame());
      b.u8(t.loopDirection());
      b.u16(t.repeat());
      b.zeros(6);
      b.u8(0);
      b.u8(0);
      b.u8(0);
      b.u8(0);
      b.string(t.name());
    }
    return b.toByteArray();
  }

  private static byte[] sliceChunk(Slice s) {
    Buf b = new Buf(32 + s.keys().size() * 28);
    b.u32(s.keys().size());
    b.u32(s.hasPivot() ? SLICE_FLAG_PIVOT : 0);
    b.u32(0);
    b.string(s.name());
    for (SliceKey k : s.keys()) {
      b.u32(k.frame());
      b.s32(k.x());
      b.s32(k.y());
      b.u32(k.width());
      b.u32(k.height());
      if (s.hasPivot()) {
        b.s32(k.pivotX());
        b.s32(k.pivotY());
      }
    }
    return b.toByteArray();
  }

  private static byte[] userDataChunk(String text) {
    Buf b = new Buf(16);
    if (text == null) {
      b.u32(0);
    } else {
      b.u32(1);
      b.string(text);
    }
    return b.toByteArray();
  }

  private static byte[] deflate(byte[] raw) {
    Deflater d = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
    try {
      d.setInput(raw);
      d.finish();
      ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(64, raw.length / 4));
      byte[] tmp = new byte[8192];
      while (!d.finished()) {
        int n = d.deflate(tmp);
        bos.write(tmp, 0, n);
      }
      return bos.toByteArray();
    } finally {
      d.end();
    }
  }

  private static byte[] inflate(byte[] data, int off, int len, int expected) {
    Inflater inf = new Inflater(false);
    try {
      inf.setInput(data, off, len);
      byte[] out = new byte[expected];
      int pos = 0;
      while (pos < expected) {
        int n = inf.inflate(out, pos, expected - pos);
        if (n == 0) {
          if (inf.finished() || inf.needsInput() || inf.needsDictionary()) {
            break;
          }
        }
        pos += n;
      }
      if (pos != expected) {
        throw new IllegalArgumentException(
            "Compressed cel inflated to " + pos + " bytes, expected " + expected);
      }
      return out;
    } catch (DataFormatException e) {
      throw new IllegalArgumentException("Corrupt zlib cel data: " + e.getMessage(), e);
    } finally {
      inf.end();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Decoding
  // ---------------------------------------------------------------------------------------------

  /** Decodes a complete {@code .aseprite} file. */
  public static AsepriteDocument decode(byte[] file) {
    Objects.requireNonNull(file, "file");
    if (file.length < HEADER_BYTES) {
      throw new IllegalArgumentException("Aseprite file too short: " + file.length);
    }
    Rd h = new Rd(file, 0, HEADER_BYTES);
    long fileSize = h.u32();
    int magic = h.u16();
    if (magic != HEADER_MAGIC) {
      throw new IllegalArgumentException(String.format("Bad Aseprite magic 0x%04x", magic));
    }
    if (fileSize > file.length) {
      throw new IllegalArgumentException("Aseprite file truncated: header says " + fileSize);
    }
    int frameCount = h.u16();
    int width = h.u16();
    int height = h.u16();
    int depth = h.u16();
    long headerFlags = h.u32();
    h.u16(); // speed
    h.u32();
    h.u32();
    int transparent = h.u8();
    h.skip(3);
    int nColors = h.u16();
    if (depth != DEPTH_INDEXED && depth != DEPTH_GRAYSCALE && depth != DEPTH_RGBA) {
      throw new IllegalArgumentException("Unsupported color depth " + depth);
    }
    int bpp = depth / 8;
    boolean layerUuid = (headerFlags & HEADER_FLAG_LAYER_UUID) != 0;

    int[] palette = null;
    int[] oldPalette = null;
    List<Layer> layers = new ArrayList<>();
    List<AseFrame> frames = new ArrayList<>(frameCount);
    List<Tag> tags = new ArrayList<>();
    List<Slice> slices = new ArrayList<>();

    int pos = HEADER_BYTES;
    for (int fi = 0; fi < frameCount; fi++) {
      if (pos + FRAME_HEADER_BYTES > file.length) {
        throw new IllegalArgumentException("Truncated frame header " + fi);
      }
      Rd fr = new Rd(file, pos, FRAME_HEADER_BYTES);
      long frameBytes = fr.u32();
      int fmagic = fr.u16();
      if (fmagic != FRAME_MAGIC) {
        throw new IllegalArgumentException(String.format("Bad frame magic 0x%04x in frame %d", fmagic, fi));
      }
      int oldChunks = fr.u16();
      int duration = fr.u16();
      fr.skip(2);
      long newChunks = fr.u32();
      long chunkCount = newChunks != 0 ? newChunks : oldChunks;
      if (frameBytes < FRAME_HEADER_BYTES || pos + frameBytes > file.length) {
        throw new IllegalArgumentException("Bad frame size " + frameBytes + " in frame " + fi);
      }
      int frameEnd = (int) (pos + frameBytes);
      int cp = pos + FRAME_HEADER_BYTES;

      List<Cel> cels = new ArrayList<>();
      // user-data attachment target: 0 none, 1 layer, 2 cel, 3 tags, 4 slice
      int udTarget = 0;
      int tagUdIndex = 0;
      int tagChunkBase = 0;
      for (long ci = 0; ci < chunkCount && cp < frameEnd; ci++) {
        if (cp + 6 > frameEnd) {
          throw new IllegalArgumentException("Truncated chunk header in frame " + fi);
        }
        Rd chr = new Rd(file, cp, 6);
        long csize = chr.u32();
        int ctype = chr.u16();
        if (csize < 6 || cp + csize > frameEnd) {
          throw new IllegalArgumentException(
              String.format("Bad chunk size %d (type 0x%04x) in frame %d", csize, ctype, fi));
        }
        Rd c = new Rd(file, cp + 6, (int) csize - 6);
        switch (ctype) {
          case CHUNK_PALETTE:
            palette = readPalette(c, palette);
            udTarget = 0;
            break;
          case CHUNK_OLD_PALETTE_4:
          case CHUNK_OLD_PALETTE_11:
            oldPalette = readOldPalette(c, oldPalette, ctype == CHUNK_OLD_PALETTE_11);
            udTarget = 0;
            break;
          case CHUNK_LAYER:
            layers.add(readLayer(c, layerUuid));
            udTarget = 1;
            break;
          case CHUNK_CEL:
            cels.add(readCel(c, bpp));
            udTarget = 2;
            break;
          case CHUNK_TAGS:
            tagChunkBase = tags.size();
            tags.addAll(readTags(c));
            udTarget = 3;
            tagUdIndex = 0;
            break;
          case CHUNK_SLICE:
            slices.add(readSlice(c));
            udTarget = 4;
            break;
          case CHUNK_USER_DATA:
            {
              String text = readUserDataText(c);
              if (udTarget == 1 && !layers.isEmpty()) {
                int li = layers.size() - 1;
                layers.set(li, layers.get(li).withUserData(text));
                udTarget = 0;
              } else if (udTarget == 2 && !cels.isEmpty()) {
                int li = cels.size() - 1;
                cels.set(li, cels.get(li).withUserData(text));
                udTarget = 0;
              } else if (udTarget == 3) {
                int ti = tagChunkBase + tagUdIndex;
                if (ti < tags.size()) {
                  tags.set(ti, tags.get(ti).withUserData(text));
                }
                tagUdIndex++;
              } else if (udTarget == 4 && !slices.isEmpty()) {
                int li = slices.size() - 1;
                Slice s = slices.get(li);
                slices.set(li, new Slice(s.name(), s.keys(), text));
                udTarget = 0;
              }
              break;
            }
          default:
            udTarget = 0;
            break;
        }
        cp += (int) csize;
      }
      frames.add(new AseFrame(duration, cels));
      pos = frameEnd;
    }

    int[] pal = palette != null ? palette : (oldPalette != null ? oldPalette : new int[0]);
    if (palette == null && oldPalette != null && nColors > 0 && nColors < pal.length) {
      int[] trimmed = new int[nColors];
      System.arraycopy(pal, 0, trimmed, 0, nColors);
      pal = trimmed;
    }
    return new AsepriteDocument(width, height, depth, transparent, pal, layers, frames, tags, slices);
  }

  private static int[] readPalette(Rd c, int[] existing) {
    long newSize = c.u32();
    long first = c.u32();
    long last = c.u32();
    c.skip(8);
    if (newSize > 65536 || last < first || last >= newSize) {
      throw new IllegalArgumentException("Bad palette chunk range");
    }
    int[] pal = new int[(int) newSize];
    if (existing != null) {
      System.arraycopy(existing, 0, pal, 0, Math.min(existing.length, pal.length));
    }
    for (long i = first; i <= last; i++) {
      int flags = c.u16();
      int r = c.u8();
      int g = c.u8();
      int b = c.u8();
      int a = c.u8();
      if ((flags & 1) != 0) {
        c.string();
      }
      pal[(int) i] = (r << 24) | (g << 16) | (b << 8) | a;
    }
    return pal;
  }

  private static int[] readOldPalette(Rd c, int[] existing, boolean sixBit) {
    int[] pal = existing != null ? existing.clone() : new int[256];
    int packets = c.u16();
    int idx = 0;
    for (int p = 0; p < packets; p++) {
      idx += c.u8();
      int count = c.u8();
      if (count == 0) {
        count = 256;
      }
      for (int i = 0; i < count; i++) {
        int r = c.u8();
        int g = c.u8();
        int b = c.u8();
        if (sixBit) {
          r = (r << 2) | (r >>> 4);
          g = (g << 2) | (g >>> 4);
          b = (b << 2) | (b >>> 4);
        }
        if (idx < pal.length) {
          pal[idx] = (r << 24) | (g << 16) | (b << 8) | 0xFF;
        }
        idx++;
      }
    }
    return pal;
  }

  private static Layer readLayer(Rd c, boolean uuid) {
    int flags = c.u16();
    int type = c.u16();
    int child = c.u16();
    c.u16();
    c.u16();
    int blend = c.u16();
    int opacity = c.u8();
    c.skip(3);
    String name = c.string();
    if (type == 2 && c.remaining() >= 4) {
      c.u32();
    }
    if (uuid && c.remaining() >= 16) {
      c.skip(16);
    }
    return new Layer(name, flags, type, child, blend, opacity, null);
  }

  private static Cel readCel(Rd c, int bpp) {
    int layer = c.u16();
    int x = c.s16();
    int y = c.s16();
    int opacity = c.u8();
    int type = c.u16();
    int z = c.s16();
    c.skip(5);
    switch (type) {
      case CEL_LINKED:
        return new Cel(layer, x, y, opacity, type, z, 0, 0, null, c.u16(), null);
      case CEL_RAW:
        {
          int w = c.u16();
          int hh = c.u16();
          byte[] px = c.bytes(w * hh * bpp);
          return new Cel(layer, x, y, opacity, type, z, w, hh, px, 0, null);
        }
      case CEL_COMPRESSED:
        {
          int w = c.u16();
          int hh = c.u16();
          byte[] px = inflate(c.data, c.pos, c.remaining(), w * hh * bpp);
          c.skip(c.remaining());
          return new Cel(layer, x, y, opacity, type, z, w, hh, px, 0, null);
        }
      default:
        // Tilemap cels are preserved as opaque markers without pixels.
        c.skip(c.remaining());
        return new Cel(layer, x, y, opacity, CEL_COMPRESSED_TILEMAP, z, 0, 0, null, 0, null);
    }
  }

  private static List<Tag> readTags(Rd c) {
    int n = c.u16();
    c.skip(8);
    List<Tag> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      int from = c.u16();
      int to = c.u16();
      int dir = c.u8();
      int repeat = c.u16();
      c.skip(6);
      c.skip(3);
      c.u8();
      String name = c.string();
      out.add(new Tag(name, from, Math.max(from, to), dir, repeat, null));
    }
    return out;
  }

  private static Slice readSlice(Rd c) {
    long nKeys = c.u32();
    long flags = c.u32();
    c.u32();
    String name = c.string();
    boolean nine = (flags & SLICE_FLAG_NINE_PATCH) != 0;
    boolean pivot = (flags & SLICE_FLAG_PIVOT) != 0;
    List<SliceKey> keys = new ArrayList<>();
    for (long i = 0; i < nKeys; i++) {
      int frame = (int) c.u32();
      int x = c.s32();
      int y = c.s32();
      int w = (int) c.u32();
      int h = (int) c.u32();
      if (nine) {
        c.skip(16);
      }
      int px = 0;
      int py = 0;
      if (pivot) {
        px = c.s32();
        py = c.s32();
      }
      keys.add(new SliceKey(frame, x, y, w, h, pivot, px, py));
    }
    return new Slice(name, keys, null);
  }

  private static String readUserDataText(Rd c) {
    long flags = c.u32();
    if ((flags & 1) != 0) {
      return c.string();
    }
    return null;
  }

  // ---------------------------------------------------------------------------------------------
  // Little-endian helpers
  // ---------------------------------------------------------------------------------------------

  private static final class Buf {
    private byte[] buf;
    private int size;

    Buf(int capacity) {
      buf = new byte[Math.max(16, capacity)];
    }

    private void ensure(int extra) {
      if (size + extra > buf.length) {
        byte[] n = new byte[Math.max(buf.length * 2, size + extra)];
        System.arraycopy(buf, 0, n, 0, size);
        buf = n;
      }
    }

    void u8(int v) {
      ensure(1);
      buf[size++] = (byte) v;
    }

    void u16(int v) {
      ensure(2);
      buf[size++] = (byte) v;
      buf[size++] = (byte) (v >>> 8);
    }

    void s16(int v) {
      u16(v & 0xFFFF);
    }

    void u32(long v) {
      ensure(4);
      buf[size++] = (byte) v;
      buf[size++] = (byte) (v >>> 8);
      buf[size++] = (byte) (v >>> 16);
      buf[size++] = (byte) (v >>> 24);
    }

    void s32(int v) {
      u32(v & 0xFFFFFFFFL);
    }

    void zeros(int n) {
      ensure(n);
      size += n;
    }

    void bytes(byte[] b) {
      ensure(b.length);
      System.arraycopy(b, 0, buf, size, b.length);
      size += b.length;
    }

    void string(String s) {
      byte[] b = s.getBytes(StandardCharsets.UTF_8);
      checkU16(b.length, "string length");
      u16(b.length);
      bytes(b);
    }

    byte[] toByteArray() {
      byte[] out = new byte[size];
      System.arraycopy(buf, 0, out, 0, size);
      return out;
    }
  }

  private static final class Rd {
    final byte[] data;
    int pos;
    final int end;

    Rd(byte[] data, int off, int len) {
      if (off < 0 || len < 0 || off + len > data.length) {
        throw new IllegalArgumentException("Aseprite read out of bounds");
      }
      this.data = data;
      this.pos = off;
      this.end = off + len;
    }

    int remaining() {
      return end - pos;
    }

    private void need(int n) {
      if (n < 0 || pos + n > end) {
        throw new IllegalArgumentException("Truncated Aseprite chunk data");
      }
    }

    int u8() {
      need(1);
      return data[pos++] & 0xFF;
    }

    int u16() {
      need(2);
      int v = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
      pos += 2;
      return v;
    }

    int s16() {
      return (short) u16();
    }

    long u32() {
      need(4);
      long v =
          (data[pos] & 0xFFL)
              | ((data[pos + 1] & 0xFFL) << 8)
              | ((data[pos + 2] & 0xFFL) << 16)
              | ((data[pos + 3] & 0xFFL) << 24);
      pos += 4;
      return v;
    }

    int s32() {
      return (int) u32();
    }

    void skip(int n) {
      need(n);
      pos += n;
    }

    byte[] bytes(int n) {
      need(n);
      byte[] out = new byte[n];
      System.arraycopy(data, pos, out, 0, n);
      pos += n;
      return out;
    }

    String string() {
      int n = u16();
      need(n);
      String s = new String(data, pos, n, StandardCharsets.UTF_8);
      pos += n;
      return s;
    }
  }

  private static <T> List<T> copy(List<T> in) {
    return in == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(in));
  }

  private static void checkU8(int v, String name) {
    if (v < 0 || v > 0xFF) {
      throw new IllegalArgumentException(name + " out of range [0..255]: " + v);
    }
  }

  private static void checkU16(int v, String name) {
    if (v < 0 || v > 0xFFFF) {
      throw new IllegalArgumentException(name + " out of range [0..65535]: " + v);
    }
  }

  private static void checkS16(int v, String name) {
    if (v < -32768 || v > 32767) {
      throw new IllegalArgumentException(name + " out of range [-32768..32767]: " + v);
    }
  }
}
