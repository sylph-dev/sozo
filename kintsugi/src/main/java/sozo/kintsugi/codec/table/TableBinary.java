package sozo.kintsugi.codec.table;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;

/**
 * Shared little-endian binary, hex formatting, and SNES address helpers (zero dependencies beyond
 * {@code sozo.kintsugi.json}).
 */
public final class TableBinary {
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private TableBinary() {}

  /** Separated pointer table and data payload produced when encoding pointer-indexed tables. */
  public static final class EncodedTable {
    private final byte[] pointerTable;
    private final byte[] dataBlock;

    public EncodedTable(byte[] pointerTable, byte[] dataBlock) {
      this.pointerTable = Objects.requireNonNull(pointerTable, "pointerTable");
      this.dataBlock = Objects.requireNonNull(dataBlock, "dataBlock");
    }

    public byte[] pointerTable() {
      return pointerTable;
    }

    public byte[] dataBlock() {
      return dataBlock;
    }

    /** Concatenates {@link #pointerTable()} immediately followed by {@link #dataBlock()}. */
    public byte[] combined() {
      byte[] out = new byte[pointerTable.length + dataBlock.length];
      System.arraycopy(pointerTable, 0, out, 0, pointerTable.length);
      System.arraycopy(dataBlock, 0, out, pointerTable.length, dataBlock.length);
      return out;
    }
  }

  /**
   * Unreferenced raw byte gap preserved between decoded lists so a pointer-indexed region
   * round-trips byte-for-byte.
   */
  public static final class RawGap {
    private final int insertBeforeIndex;
    private final byte[] bytes;

    public RawGap(int insertBeforeIndex, byte[] bytes) {
      if (insertBeforeIndex < 0) {
        throw new IllegalArgumentException("insertBeforeIndex < 0: " + insertBeforeIndex);
      }
      this.insertBeforeIndex = insertBeforeIndex;
      this.bytes = Objects.requireNonNull(bytes, "bytes").clone();
    }

    public int insertBeforeIndex() {
      return insertBeforeIndex;
    }

    public byte[] bytes() {
      return bytes.clone();
    }

    public int length() {
      return bytes.length;
    }

    public JsonObject toJson() {
      return JsonObject.builder()
          .singleLine()
          .put("insert_before_index", insertBeforeIndex)
          .put("raw_hex", encodeHex(bytes))
          .build();
    }

    public static RawGap fromJson(JsonObject obj) {
      return new RawGap(obj.getInt("insert_before_index"), decodeHex(obj.getString("raw_hex")));
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof RawGap other)) {
        return false;
      }
      return insertBeforeIndex == other.insertBeforeIndex && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
      return 31 * insertBeforeIndex + Arrays.hashCode(bytes);
    }
  }

  public static int u8(byte[] buf, int off) {
    return buf[off] & 0xFF;
  }

  public static int s8(byte[] buf, int off) {
    return buf[off];
  }

  public static int u16le(byte[] buf, int off) {
    return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
  }

  public static int s16le(byte[] buf, int off) {
    return (short) u16le(buf, off);
  }

  public static int u24le(byte[] buf, int off) {
    return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8) | ((buf[off + 2] & 0xFF) << 16);
  }

  public static void putU16le(byte[] buf, int off, int value) {
    buf[off] = (byte) value;
    buf[off + 1] = (byte) (value >>> 8);
  }

  public static void putU24le(byte[] buf, int off, int value) {
    buf[off] = (byte) value;
    buf[off + 1] = (byte) (value >>> 8);
    buf[off + 2] = (byte) (value >>> 16);
  }

  public static void writeU16le(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
  }

  public static void writeU24le(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
    out.write((value >>> 16) & 0xFF);
  }

  public static int checkByte(int value, String name) {
    if (value < 0 || value > 0xFF) {
      throw new IllegalArgumentException(name + " out of u8 range: " + value);
    }
    return value;
  }

  public static int checkU16(int value, String name) {
    if (value < 0 || value > 0xFFFF) {
      throw new IllegalArgumentException(name + " out of u16 range: " + value);
    }
    return value;
  }

  public static int checkU24(int value, String name) {
    if (value < 0 || value > 0xFFFFFF) {
      throw new IllegalArgumentException(name + " out of u24 range: " + value);
    }
    return value;
  }

  public static void checkRange(byte[] buf, int offset, int length, String label) {
    Objects.requireNonNull(buf, label);
    if (offset < 0 || length < 0 || offset > buf.length - length) {
      throw new IndexOutOfBoundsException(
          label + " slice [" + offset + ", +" + length + ") out of bounds for " + buf.length);
    }
  }

  public static String hex8(int value) {
    int v = value & 0xFF;
    return "0x" + HEX[v >>> 4] + HEX[v & 0xF];
  }

  public static String hex16(int value) {
    return String.format(Locale.ROOT, "0x%04x", value & 0xFFFF);
  }

  public static String hex24(int value) {
    return String.format(Locale.ROOT, "0x%06x", value & 0xFFFFFF);
  }

  public static String busAddr(int bank, int addr16) {
    return String.format(Locale.ROOT, "$%02x:%04x", bank & 0xFF, addr16 & 0xFFFF);
  }

  /** Parses a hex string prefixed with {@code 0x} or {@code $} (optional {@code :} ignored). */
  public static int parseHex(String text, int maxValue, String name) {
    Objects.requireNonNull(text, name);
    String s = text;
    if (s.startsWith("0x") || s.startsWith("0X")) {
      s = s.substring(2);
    } else if (s.startsWith("$")) {
      s = s.substring(1);
    } else {
      throw new IllegalArgumentException(name + " must start with 0x or $: " + text);
    }
    long v = 0;
    int digits = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == ':' && text.startsWith("$")) {
        continue;
      }
      int d = Character.digit(c, 16);
      if (d < 0) {
        throw new IllegalArgumentException("Invalid hex digit in " + name + ": " + text);
      }
      v = (v << 4) | d;
      digits++;
      if (digits > 8 || v > maxValue) {
        throw new IllegalArgumentException(name + " out of range (max " + maxValue + "): " + text);
      }
    }
    if (digits == 0) {
      throw new IllegalArgumentException("Empty hex literal in " + name + ": " + text);
    }
    return (int) v;
  }

  /** Encodes raw bytes as lowercase hex without a {@code 0x} prefix. */
  public static String encodeHex(byte[] data) {
    Objects.requireNonNull(data, "data");
    char[] out = new char[data.length * 2];
    for (int i = 0; i < data.length; i++) {
      int v = data[i] & 0xFF;
      out[i * 2] = HEX[v >>> 4];
      out[i * 2 + 1] = HEX[v & 0xF];
    }
    return new String(out);
  }

  /** Decodes lowercase/uppercase even-length hex (without {@code 0x} prefix) into bytes. */
  public static byte[] decodeHex(String hex) {
    Objects.requireNonNull(hex, "hex");
    if ((hex.length() & 1) != 0) {
      throw new IllegalArgumentException("Hex byte string must have even length: " + hex.length());
    }
    byte[] out = new byte[hex.length() / 2];
    for (int i = 0; i < out.length; i++) {
      int hi = Character.digit(hex.charAt(i * 2), 16);
      int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
      if (hi < 0 || lo < 0) {
        throw new IllegalArgumentException("Invalid hex byte at index " + (i * 2));
      }
      out[i] = (byte) ((hi << 4) | lo);
    }
    return out;
  }

  /** Resolves a 24-bit Fast HiROM SNES address (up to 4 MiB) to a linear ROM offset, or {@code -1}. */
  public static int snes24ToHiRomOffset(int snes24) {
    int bank = (snes24 >>> 16) & 0xFF;
    int addr = snes24 & 0xFFFF;
    if (bank >= 0x80 && bank <= 0xBF && addr >= 0x8000) {
      return ((bank - 0x80) << 16) | addr;
    }
    if (bank >= 0xC0 && bank <= 0xFF) {
      return ((bank - 0xC0) << 16) | addr;
    }
    return -1;
  }

  public static JsonArray gapsToJson(List<RawGap> gaps) {
    JsonArray.Builder b = JsonArray.builder();
    for (int i = 0; i < gaps.size(); i++) {
      b.add(gaps.get(i).toJson());
    }
    return b.build();
  }

  public static List<RawGap> gapsFromJson(JsonArray arr) {
    if (arr == null || arr.isEmpty()) {
      return Collections.emptyList();
    }
    List<RawGap> out = new ArrayList<>(arr.size());
    for (int i = 0; i < arr.size(); i++) {
      out.add(RawGap.fromJson(arr.get(i).asObject()));
    }
    return Collections.unmodifiableList(out);
  }

  public static void emitGapsBefore(
      List<RawGap> gaps, int listIndex, ByteArrayOutputStream out) {
    for (int i = 0; i < gaps.size(); i++) {
      RawGap g = gaps.get(i);
      if (g.insertBeforeIndex() == listIndex) {
        byte[] b = g.bytes();
        out.write(b, 0, b.length);
      }
    }
  }
}
