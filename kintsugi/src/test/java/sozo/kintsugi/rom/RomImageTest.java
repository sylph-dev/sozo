package sozo.kintsugi.rom;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;

public final class RomImageTest {


  @Test
  public void parsesSyntheticHiRomAndStripsCopierHeader() {
    byte[] raw = buildSyntheticRom(0x10000, RomImage.HIROM_HEADER_OFFSET, "SYNTH HIROM", 0x31);
    RomImage headerless = RomImage.fromBytes(raw);

    assertFalse(headerless.hadCopierHeader());
    assertEquals(0x10000, headerless.sizeBytes());
    assertEquals("SYNTH HIROM", headerless.header().title());
    assertEquals(MapMode.HIROM, headerless.header().mapMode());
    assertTrue(headerless.header().fastRom());
    assertTrue(headerless.isChecksumValid());
    assertEquals("ZZ", headerless.header().makerCode());
    assertEquals("TEST", headerless.header().gameCode());

    byte[] withCopier = new byte[RomImage.COPIER_HEADER_BYTES + raw.length];
    Arrays.fill(withCopier, 0, RomImage.COPIER_HEADER_BYTES, (byte) 0x5A);
    System.arraycopy(raw, 0, withCopier, RomImage.COPIER_HEADER_BYTES, raw.length);

    RomImage stripped = RomImage.fromBytes(withCopier);
    assertTrue(stripped.hadCopierHeader());
    assertEquals(headerless.sizeBytes(), stripped.sizeBytes());
    assertEquals(headerless.header(), stripped.header());
    assertEquals(headerless.sha256(), stripped.sha256());
    assertArrayEquals(raw, stripped.copyBytes());
  }

  @Test
  public void parsesSyntheticLoRom() {
    byte[] raw = buildSyntheticRom(0x8000, RomImage.LOROM_HEADER_OFFSET, "SYNTH LOROM", 0x20);
    RomImage rom = RomImage.fromBytes(raw);

    assertEquals(RomImage.LOROM_HEADER_OFFSET, rom.header().headerOffset());
    assertEquals("SYNTH LOROM", rom.header().title());
    assertEquals(MapMode.LOROM, rom.header().mapMode());
    assertFalse(rom.header().fastRom());
    assertTrue(rom.isChecksumValid());
  }

  @Test
  public void detectsCorruptedChecksum() {
    byte[] raw = buildSyntheticRom(0x10000, RomImage.HIROM_HEADER_OFFSET, "BAD SUM", 0x31);
    raw[0x0100] ^= 0x01;
    RomImage rom = RomImage.fromBytes(raw);

    assertEquals(RomImage.HIROM_HEADER_OFFSET, rom.header().headerOffset());
    assertFalse(rom.isChecksumValid());
  }

  @Test
  public void mirrorsNonPowerOfTwoChecksum() {
    // 96 KiB = 64 KiB + 32 KiB; the trailing 32 KiB mirrors twice to reach 128 KiB.
    byte[] raw = new byte[0x18000];
    raw[0] = 0x05;
    raw[0x10000] = 0x07;
    assertEquals(0x05 + 0x07 * 2, RomImage.computeChecksum(raw));
  }

  @Test
  public void rejectsTooSmallInputAndPreservesImmutability() {
    assertThrows(IllegalArgumentException.class, () -> RomImage.fromBytes(new byte[512]));
    assertThrows(IllegalArgumentException.class, () -> RomImage.fromBytes(new byte[0x7FFF]));

    byte[] raw = buildSyntheticRom(0x8000, RomImage.LOROM_HEADER_OFFSET, "IMMUTABLE", 0x20);
    RomImage rom = RomImage.fromBytes(raw);
    raw[0] ^= (byte) 0xFF;
    assertEquals(0x78, rom.byteAt(0));
  }

  static byte[] buildSyntheticRom(int size, int headerOffset, String title, int mapModeByte) {
    byte[] rom = new byte[size];
    int resetOffset = headerOffset == RomImage.LOROM_HEADER_OFFSET ? 0x0000 : 0x8000;
    rom[resetOffset] = (byte) 0x78; // SEI

    // Extended header (maker + game code)
    writeAscii(rom, headerOffset - 0x10, "ZZ");
    writeAscii(rom, headerOffset - 0x0E, "TEST");

    Arrays.fill(rom, headerOffset, headerOffset + 21, (byte) ' ');
    writeAscii(rom, headerOffset, title);
    rom[headerOffset + 0x15] = (byte) mapModeByte;
    rom[headerOffset + 0x16] = 0x02;
    rom[headerOffset + 0x17] = (byte) (Integer.numberOfTrailingZeros(size / 1024));
    rom[headerOffset + 0x18] = 0x03;
    rom[headerOffset + 0x19] = 0x01;
    rom[headerOffset + 0x1A] = 0x33;
    rom[headerOffset + 0x1B] = 0x00;

    // Reset vector -> $8000
    writeU16Le(rom, headerOffset + 0x3C, 0x8000);
    // Neutral complement/checksum pair before summing
    writeU16Le(rom, headerOffset + 0x1C, 0xFFFF);
    writeU16Le(rom, headerOffset + 0x1E, 0x0000);
    int checksum = RomImage.computeChecksum(rom);
    writeU16Le(rom, headerOffset + 0x1C, checksum ^ 0xFFFF);
    writeU16Le(rom, headerOffset + 0x1E, checksum);
    return rom;
  }

  private static void writeAscii(byte[] dst, int offset, String value) {
    byte[] encoded = value.getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(encoded, 0, dst, offset, encoded.length);
  }

  private static void writeU16Le(byte[] dst, int offset, int value) {
    dst[offset] = (byte) (value & 0xFF);
    dst[offset + 1] = (byte) ((value >>> 8) & 0xFF);
  }
}
