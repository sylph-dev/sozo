package sozo.kintsugi.codec.palette;

import java.util.Objects;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;

/**
 * Lossless codec for standalone little-endian 16-bit {@code BGR555} palette regions. Colors are
 * grouped in rows of 16 for compact CGRAM-aligned diffs.
 */
public final class PaletteCodec {
  public static final int DEFAULT_ROW_WIDTH = 16;

  private PaletteCodec() {}

  public static int[] decode(byte[] rom, int offset, int length) {
    TableBinary.checkRange(rom, offset, length, "palette");
    if ((length & 1) != 0) {
      throw new IllegalArgumentException("Palette byte length must be even: " + length);
    }
    int count = length / 2;
    int[] words = new int[count];
    for (int i = 0; i < count; i++) {
      words[i] = TableBinary.u16le(rom, offset + i * 2);
    }
    return words;
  }

  public static byte[] encode(int[] words) {
    Objects.requireNonNull(words, "words");
    byte[] out = new byte[words.length * 2];
    for (int i = 0; i < words.length; i++) {
      TableBinary.checkU16(words[i], "color[" + i + "]");
      TableBinary.putU16le(out, i * 2, words[i]);
    }
    return out;
  }

  public static JsonObject toJson(int[] words) {
    return toJson(words, false);
  }

  public static JsonObject toJson(int[] words, boolean includePreviewRgb) {
    Objects.requireNonNull(words, "words");
    JsonArray.Builder rows = JsonArray.builder();
    for (int i = 0; i < words.length; i += DEFAULT_ROW_WIDTH) {
      int end = Math.min(words.length, i + DEFAULT_ROW_WIDTH);
      JsonArray.Builder row = JsonArray.builder().singleLine();
      for (int j = i; j < end; j++) {
        row.add(Bgr555.toHex16(words[j]));
      }
      rows.add(row.build());
    }
    JsonObject.Builder obj =
        JsonObject.builder()
            .put("color_count", words.length)
            .put("colors", rows.build())
            .put("encoding", "bgr555");
    if (includePreviewRgb) {
      JsonArray.Builder pRows = JsonArray.builder();
      for (int i = 0; i < words.length; i += DEFAULT_ROW_WIDTH) {
        int end = Math.min(words.length, i + DEFAULT_ROW_WIDTH);
        JsonArray.Builder row = JsonArray.builder().singleLine();
        for (int j = i; j < end; j++) {
          row.add(Bgr555.toPreviewRgb(words[j]));
        }
        pRows.add(row.build());
      }
      obj.put("preview_rgb", pRows.build());
    }
    return obj.build();
  }

  /**
   * Parses authoritative BGR555 words from canonical palette JSON (ignoring any read-only {@code
   * preview_rgb} field).
   */
  public static int[] fromJson(JsonObject obj) {
    String enc = obj.getString("encoding");
    if (!"bgr555".equals(enc)) {
      throw new IllegalArgumentException("Unsupported palette encoding: " + enc);
    }
    int count = obj.getInt("color_count");
    JsonArray rows = obj.getArray("colors");
    int[] words = new int[count];
    int pos = 0;
    for (int i = 0; i < rows.size(); i++) {
      JsonArray row = rows.get(i).asArray();
      for (int j = 0; j < row.size(); j++) {
        if (pos >= count) {
          throw new IllegalArgumentException("More colors than declared color_count " + count);
        }
        words[pos++] = Bgr555.parseHex16(row.get(j).asString());
      }
    }
    if (pos != count) {
      throw new IllegalArgumentException("Expected " + count + " colors, found " + pos);
    }
    return words;
  }
}
