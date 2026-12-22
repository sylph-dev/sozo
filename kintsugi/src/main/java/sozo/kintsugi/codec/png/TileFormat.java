package sozo.kintsugi.codec.png;

/** Supported SNES 8x8 tile storage layouts with explicit stable serialization tags. */
public enum TileFormat {
  PLANAR_2BPP("planar_2bpp", 2, 16, false),
  PLANAR_4BPP("planar_4bpp", 4, 32, false),
  PLANAR_8BPP("planar_8bpp", 8, 64, false),
  CHUNKY_8BPP("chunky_8bpp", 8, 64, true);

  private final String tag;
  private final int bpp;
  private final int bytesPerTile;
  private final boolean chunky;

  TileFormat(String tag, int bpp, int bytesPerTile, boolean chunky) {
    this.tag = tag;
    this.bpp = bpp;
    this.bytesPerTile = bytesPerTile;
    this.chunky = chunky;
  }

  public String tag() {
    return tag;
  }

  public int bpp() {
    return bpp;
  }

  public int bytesPerTile() {
    return bytesPerTile;
  }

  public boolean isChunky() {
    return chunky;
  }

  public int paletteSize() {
    return 1 << bpp;
  }

  public int maxIndex() {
    return (1 << bpp) - 1;
  }

  /** Resolves a {@link TileFormat} from its canonical wire tag (never by enum ordinal). */
  public static TileFormat fromTag(String tag) {
    if (tag != null) {
      for (TileFormat f : values()) {
        if (f.tag.equals(tag)) {
          return f;
        }
      }
    }
    throw new IllegalArgumentException("Unknown TileFormat tag: " + tag);
  }
}
