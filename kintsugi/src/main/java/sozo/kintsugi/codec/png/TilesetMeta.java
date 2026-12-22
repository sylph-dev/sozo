package sozo.kintsugi.codec.png;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.json.JsonObject;

/**
 * Canonical JSON sidecar metadata ({@code gfx/<name>.meta.json}) describing how an indexed PNG
 * sheet maps back to raw SNES tile bytes.
 */
public record TilesetMeta(
    TileFormat format,
    int tileCount,
    int widthTiles,
    String compression,
    String previewPalette,
    String note,
    JsonObject userFields) {

  public static final String COMPRESSION_NONE = "none";
  public static final String COMPRESSION_LZSS = "lzss";
  public static final String COMPRESSION_RAW = "raw";

  private static final Set<String> ALLOWED_KEYS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(
                  "compression", "format", "note", "preview_palette", "tile_count", "width_tiles")));

  public TilesetMeta {
    Objects.requireNonNull(format, "format");
    if (tileCount <= 0) {
      throw new IllegalArgumentException("tileCount must be >= 1");
    }
    if (widthTiles <= 0) {
      throw new IllegalArgumentException("widthTiles must be >= 1");
    }
    if (compression == null || compression.isEmpty()) {
      throw new IllegalArgumentException("Unsupported compression: " + compression);
    }
    userFields = userFields == null ? JsonObject.empty() : userFields;
  }

  public TilesetMeta(
      TileFormat format, int tileCount, int widthTiles, String compression, String previewPalette) {
    this(format, tileCount, widthTiles, compression, previewPalette, null, JsonObject.empty());
  }

  public JsonObject toJson() {
    JsonObject.Builder b =
        JsonObject.builder()
            .put("compression", compression)
            .put("format", format.tag())
            .put("preview_palette", previewPalette)
            .put("tile_count", tileCount)
            .put("width_tiles", widthTiles);
    if (note != null) {
      b.put("note", note);
    }
    userFields.copyUserFieldsTo(b);
    return b.build();
  }

  public static TilesetMeta fromJson(JsonObject obj) {
    Objects.requireNonNull(obj, "obj");
    obj.rejectUnknownKeys(ALLOWED_KEYS, true);
    return new TilesetMeta(
        TileFormat.fromTag(obj.getString("format")),
        obj.getInt("tile_count"),
        obj.getInt("width_tiles"),
        obj.getString("compression"),
        obj.getOptionalString("preview_palette"),
        obj.getOptionalString("note"),
        obj.userFields());
  }
}
