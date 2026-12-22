package sozo.kintsugi.codec.png;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import org.junit.Test;

public final class IndexedPngTest {

  @Test
  public void roundTripsBitDepths2_4_8AndOddWidthsDeterministically() {
    Random rng = new Random(42L);
    int[][] cases = {{1, 1, 2}, {5, 3, 2}, {7, 4, 4}, {16, 8, 4}, {13, 9, 8}};
    for (int[] c : cases) {
      int w = c[0];
      int h = c[1];
      int bpp = c[2];
      int max = (1 << bpp) - 1;
      byte[] idx = new byte[w * h];
      for (int i = 0; i < idx.length; i++) {
        idx[i] = (byte) rng.nextInt(max + 1);
      }
      byte[] png1 = IndexedPng.encode(w, h, bpp, idx, null);
      byte[] png2 = IndexedPng.encode(w, h, bpp, idx, null);
      assertArrayEquals("Non-deterministic PNG bytes", png1, png2);

      IndexedPng.Image decoded = IndexedPng.decode(png1);
      assertEquals(w, decoded.width());
      assertEquals(h, decoded.height());
      assertEquals(bpp, decoded.bitDepth());
      assertArrayEquals(idx, decoded.indices());
      assertEquals(1 << bpp, decoded.colorCount());
    }
  }

  @Test
  public void handlesMultiBlockStoredIdatOver64KiB() {
    int w = 512;
    int h = 256; // 131,072 + 256 = 131,328 raw bytes -> 3 RFC 1951 stored blocks
    byte[] idx = new byte[w * h];
    for (int i = 0; i < idx.length; i++) {
      idx[i] = (byte) ((i * 37) & 0xFF);
    }
    byte[] png = IndexedPng.encode(w, h, 8, idx, null);
    IndexedPng.Image dec = IndexedPng.decode(png);
    assertArrayEquals(idx, dec.indices());
  }

  @Test
  public void decodesExternallyDeflatedPngWithAllFiveFiltersAndMultipleIdats() {
    int w = 12;
    int h = 10; // cycles filters 0, 1, 2, 3, 4 twice
    byte[] idx = new byte[w * h];
    for (int i = 0; i < idx.length; i++) {
      idx[i] = (byte) ((i * 19 + 7) & 0xFF);
    }
    byte[] raw = new byte[h * (1 + w)];
    int dst = 0;
    for (int y = 0; y < h; y++) {
      int f = y % 5;
      raw[dst++] = (byte) f;
      for (int x = 0; x < w; x++) {
        int cur = idx[y * w + x] & 0xFF;
        int a = x > 0 ? (idx[y * w + x - 1] & 0xFF) : 0;
        int b = y > 0 ? (idx[(y - 1) * w + x] & 0xFF) : 0;
        int c = (x > 0 && y > 0) ? (idx[(y - 1) * w + x - 1] & 0xFF) : 0;
        int pred = switch (f) {
          case 0 -> 0;
          case 1 -> a;
          case 2 -> b;
          case 3 -> (a + b) >>> 1;
          default -> paeth(a, b, c);
        };
        raw[dst++] = (byte) ((cur - pred) & 0xFF);
      }
    }
    byte[] deflated = deflate(raw);
    int split = deflated.length / 2;

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}, 0, 8);
    byte[] ihdr = new byte[13];
    ihdr[3] = (byte) w;
    ihdr[7] = (byte) h;
    ihdr[8] = 8;
    ihdr[9] = 3;
    writeChunk(out, "IHDR", ihdr);
    writeChunk(out, "tEXt", "Comment\0test".getBytes(StandardCharsets.US_ASCII));
    writeChunk(out, "PLTE", IndexedPng.canonicalGrayscalePalette(256));
    writeChunk(out, "IDAT", slice(deflated, 0, split));
    writeChunk(out, "IDAT", slice(deflated, split, deflated.length - split));
    writeChunk(out, "IEND", new byte[0]);

    IndexedPng.Image dec = IndexedPng.decode(out.toByteArray());
    assertArrayEquals(idx, dec.indices());
  }

  @Test
  public void rejectsCorruptCrcAndNonIndexedAndInterlacedPng() {
    byte[] valid = IndexedPng.encode(4, 4, 4, new byte[16], null);
    byte[] badCrc = valid.clone();
    badCrc[badCrc.length - 1] ^= 0x01;
    assertThrows(IllegalArgumentException.class, () -> IndexedPng.decode(badCrc));

    byte[] truncated = slice(valid, 0, 20);
    assertThrows(IllegalArgumentException.class, () -> IndexedPng.decode(truncated));

    // Flip colorType from 3 to 2 (RGB) and fix IHDR CRC.
    ByteArrayOutputStream rgb = new ByteArrayOutputStream();
    rgb.write(valid, 0, 8);
    byte[] ihdr = slice(valid, 16, 13);
    ihdr[9] = 2;
    writeChunk(rgb, "IHDR", ihdr);
    assertThrows(IllegalArgumentException.class, () -> IndexedPng.decode(rgb.toByteArray()));

    // Flip interlace from 0 to 1.
    ByteArrayOutputStream interlaced = new ByteArrayOutputStream();
    interlaced.write(valid, 0, 8);
    byte[] ihdr2 = slice(valid, 16, 13);
    ihdr2[12] = 1;
    writeChunk(interlaced, "IHDR", ihdr2);
    assertThrows(IllegalArgumentException.class, () -> IndexedPng.decode(interlaced.toByteArray()));

    // Oversized decompressed IDAT payload (zip-bomb defense).
    ByteArrayOutputStream bomb = new ByteArrayOutputStream();
    bomb.write(valid, 0, 8);
    writeChunk(bomb, "IHDR", slice(valid, 16, 13)); // 4x4 4bpp -> expects 12 bytes
    writeChunk(bomb, "PLTE", IndexedPng.canonicalGrayscalePalette(16));
    writeChunk(bomb, "IDAT", deflate(new byte[1024]));
    writeChunk(bomb, "IEND", new byte[0]);
    assertThrows(IllegalArgumentException.class, () -> IndexedPng.decode(bomb.toByteArray()));

    // 1-bit external indexed PNG (e.g., saved by an external editor).
    ByteArrayOutputStream oneBit = new ByteArrayOutputStream();
    oneBit.write(valid, 0, 8);
    byte[] ihdr1 = new byte[13];
    ihdr1[3] = 5;
    ihdr1[7] = 2;
    ihdr1[8] = 1;
    ihdr1[9] = 3;
    writeChunk(oneBit, "IHDR", ihdr1);
    writeChunk(oneBit, "PLTE", new byte[] {0, 0, 0, (byte) 255, (byte) 255, (byte) 255});
    // Row 0: 10101_000 = 0xA8; Row 1: 01010_000 = 0x50
    writeChunk(oneBit, "IDAT", deflate(new byte[] {0, (byte) 0xA8, 0, 0x50}));
    writeChunk(oneBit, "IEND", new byte[0]);
    IndexedPng.Image dec1 = IndexedPng.decode(oneBit.toByteArray());
    assertEquals(1, dec1.bitDepth());
    assertArrayEquals(new byte[] {1, 0, 1, 0, 1, 0, 1, 0, 1, 0}, dec1.indices());
  }

  @Test
  public void planarTileCodecIgnoresPlteRgbAndRoundTripsAllFormats() {
    // Hand-checked single 2bpp tile: row 0 bp0=0x80 (pixel 0 = 1), bp1=0x40 (pixel 1 = 2),
    // bp0|bp1 on bit 5 (pixel 2 = 3).
    byte[] tile2 = new byte[16];
    tile2[0] = (byte) 0xA0;
    tile2[1] = 0x60;
    byte[] px2 = PlanarTileCodec.decodeTiles(tile2, TileFormat.PLANAR_2BPP);
    assertEquals(1, px2[0] & 0xFF);
    assertEquals(2, px2[1] & 0xFF);
    assertEquals(3, px2[2] & 0xFF);
    assertEquals(0, px2[3] & 0xFF);
    assertArrayEquals(tile2, PlanarTileCodec.encodeTiles(px2, TileFormat.PLANAR_2BPP));

    // Partial trailing row: 36 tiles at 16 tiles/row -> 128x24 sheet (48 tile slots).
    Random rng = new Random(99L);
    for (TileFormat fmt : TileFormat.values()) {
      int tileCount = 36;
      byte[] raw = new byte[tileCount * fmt.bytesPerTile()];
      rng.nextBytes(raw);
      assertEquals(fmt, TileFormat.fromTag(fmt.tag()));

      byte[] palA = IndexedPng.canonicalGrayscalePalette(fmt.paletteSize());
      byte[] palB = new byte[palA.length];
      rng.nextBytes(palB);

      byte[] pngA = PlanarTileCodec.toPngBytes(raw, fmt, 16, palA);
      byte[] pngB = PlanarTileCodec.toPngBytes(raw, fmt, 16, palB);
      assertArrayEquals(raw, PlanarTileCodec.fromPngBytes(pngA, fmt, tileCount));
      assertArrayEquals(raw, PlanarTileCodec.fromPngBytes(pngB, fmt, tileCount));
    }

    // BGR555 preview helper: max white 0x7FFF -> (255,255,255), pure red 0x001F -> (255,0,0).
    byte[] bgr = {(byte) 0xFF, 0x7F, 0x1F, 0x00};
    byte[] rgb = IndexedPng.bgr555ToPreviewPalette(bgr, 0, 2);
    assertArrayEquals(new byte[] {(byte) 255, (byte) 255, (byte) 255, (byte) 255, 0, 0}, rgb);
  }


  private static int paeth(int a, int b, int c) {
    int p = a + b - c;
    int pa = Math.abs(p - a);
    int pb = Math.abs(p - b);
    int pc = Math.abs(p - c);
    return (pa <= pb && pa <= pc) ? a : (pb <= pc ? b : c);
  }

  private static byte[] deflate(byte[] raw) {
    Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION);
    def.setInput(raw);
    def.finish();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[1024];
    while (!def.finished()) {
      int n = def.deflate(buf);
      out.write(buf, 0, n);
    }
    def.end();
    return out.toByteArray();
  }

  private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) {
    byte[] tb = type.getBytes(StandardCharsets.US_ASCII);
    int len = data.length;
    out.write((len >>> 24) & 0xFF);
    out.write((len >>> 16) & 0xFF);
    out.write((len >>> 8) & 0xFF);
    out.write(len & 0xFF);
    out.write(tb, 0, 4);
    out.write(data, 0, len);
    CRC32 crc = new CRC32();
    crc.update(tb);
    crc.update(data);
    int c = (int) crc.getValue();
    out.write((c >>> 24) & 0xFF);
    out.write((c >>> 16) & 0xFF);
    out.write((c >>> 8) & 0xFF);
    out.write(c & 0xFF);
  }

  private static byte[] slice(byte[] src, int off, int len) {
    byte[] out = new byte[len];
    System.arraycopy(src, off, out, 0, len);
    return out;
  }
}
