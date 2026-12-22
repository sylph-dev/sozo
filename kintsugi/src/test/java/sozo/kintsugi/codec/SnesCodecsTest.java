package sozo.kintsugi.codec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;
import sozo.kintsugi.codec.audio.BrrCodec;
import sozo.kintsugi.codec.palette.Bgr555;
import sozo.kintsugi.codec.palette.PaletteCodec;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.kintsugi.script.Cpu65816;

public class SnesCodecsTest {

  @Test
  public void bgr555AndPaletteCodecRoundTrip() {
    int[] words = {0x0000, 0x001F, 0x03E0, 0x7C00, 0x7FFF, 0x1234};
    byte[] raw = PaletteCodec.encode(words);
    assertArrayEquals(words, PaletteCodec.decode(raw, 0, raw.length));
    assertEquals("#ffffff", Bgr555.toPreviewRgb(0x7FFF));
    assertEquals(0x7FFF, Bgr555.parseHex16("0x7fff"));
  }

  @Test
  public void brrCodecRoundTripsHalfBankChain() {
    byte[] sample0 = new byte[18];
    sample0[9] = 0x01; // end bit
    byte[] sample1 = new byte[27];
    sample1[18] = 0x03; // end + loop bits
    assertTrue(BrrCodec.hasEndBit(sample0));
    assertTrue(BrrCodec.isLooped(sample1));

    BrrCodec.BrrChain chain =
        new BrrCodec.BrrChain(
            0xC0,
            0x0000,
            List.of(
                new BrrCodec.BrrSample(0, "brr_00", sample0, false, true, List.of()),
                new BrrCodec.BrrSample(1, "brr_01", sample1, true, true, List.of())));
    byte[] rom = new byte[0x10000];
    List<BrrCodec.HalfBankSlice> slices = BrrCodec.encodeHalfBanks(chain);
    assertEquals(1, slices.size());
    System.arraycopy(slices.get(0).bytes(), 0, rom, 0, slices.get(0).bytes().length);

    BrrCodec.BrrChain decoded = BrrCodec.decodeFromRom(rom, 0xC0, 0x0000, 2);
    assertEquals(2, decoded.samples().size());
    assertArrayEquals(sample0, decoded.samples().get(0).data());
    assertArrayEquals(sample1, decoded.samples().get(1).data());
  }

  @Test
  public void tableBinaryAndCpu65816TablesWork() {
    byte[] buf = new byte[8];
    TableBinary.putU16le(buf, 0, 0xBEEF);
    TableBinary.putU24le(buf, 2, 0x123456);
    assertEquals(0xBEEF, TableBinary.u16le(buf, 0));
    assertEquals(0x123456, TableBinary.u24le(buf, 2));
    assertEquals("0x123456", TableBinary.hex24(0x123456));
    assertEquals(0x123456, TableBinary.parseHex("$12:3456", 0xFFFFFF, "addr"));

    Cpu65816.Opcode ldaImm = Cpu65816.byCode(0xA9);
    assertEquals("lda", ldaImm.mnemonic());
    assertEquals(2, ldaImm.length(true, true));
    assertEquals(3, ldaImm.length(false, true));
  }
}
