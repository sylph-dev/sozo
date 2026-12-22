package sozo.kintsugi.cli;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.rom.RomImage;

public final class KintsugiCliTest {
  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void infoPrintsHeaderAndSha256() throws IOException {
    byte[] raw = new byte[0x8000];
    raw[0] = (byte) 0x78; // SEI
    byte[] title = "CLI TEST ROM         ".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(title, 0, raw, RomImage.LOROM_HEADER_OFFSET, title.length);
    raw[RomImage.LOROM_HEADER_OFFSET + 0x15] = 0x20;
    raw[RomImage.LOROM_HEADER_OFFSET + 0x17] = 0x05;
    raw[RomImage.LOROM_HEADER_OFFSET + 0x3D] = (byte) 0x80; // reset = $8000
    raw[RomImage.LOROM_HEADER_OFFSET + 0x1C] = (byte) 0xFF;
    raw[RomImage.LOROM_HEADER_OFFSET + 0x1D] = (byte) 0xFF;
    int sum = RomImage.computeChecksum(raw);
    raw[RomImage.LOROM_HEADER_OFFSET + 0x1C] = (byte) ((sum ^ 0xFFFF) & 0xFF);
    raw[RomImage.LOROM_HEADER_OFFSET + 0x1D] = (byte) (((sum ^ 0xFFFF) >>> 8) & 0xFF);
    raw[RomImage.LOROM_HEADER_OFFSET + 0x1E] = (byte) (sum & 0xFF);
    raw[RomImage.LOROM_HEADER_OFFSET + 0x1F] = (byte) ((sum >>> 8) & 0xFF);

    Path romFile = temp.newFile("sample.sfc").toPath();
    Files.write(romFile, raw);

    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    int code =
        KintsugiCli.run(
            new String[] {"info", romFile.toString()},
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8));

    String stdout = outBuf.toString(StandardCharsets.UTF_8);
    assertEquals(0, code);
    assertTrue(stdout.contains("title: CLI TEST ROM"));
    assertTrue(stdout.contains("map_mode: Slow LoROM (0x20)"));
    assertTrue(stdout.contains("valid)"));
    assertTrue(stdout.contains("sha256: "));
    assertEquals("", errBuf.toString(StandardCharsets.UTF_8));
  }

  @Test
  public void rejectsMissingArgsUnknownCommandAndMissingFile() throws IOException {
    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
    PrintStream err = new PrintStream(errBuf, true, StandardCharsets.UTF_8);

    assertEquals(2, KintsugiCli.run(new String[0], out, err));
    assertEquals(2, KintsugiCli.run(new String[] {"bogus"}, out, err));
    assertEquals(2, KintsugiCli.run(new String[] {"lift"}, out, err));
    assertEquals(2, KintsugiCli.run(new String[] {"pack"}, out, err));
    assertEquals(2, KintsugiCli.run(new String[] {"mod"}, out, err));
    assertEquals(
        1,
        KintsugiCli.run(
            new String[] {"info", temp.getRoot().toPath().resolve("nope.sfc").toString()},
            out,
            err));
    outBuf.reset();
    assertEquals(0, KintsugiCli.run(new String[] {"--help"}, out, err));
    String help = outBuf.toString(StandardCharsets.UTF_8);
    assertTrue(help.contains("  lift "));
    assertTrue(help.contains("  pack "));
    assertTrue(help.contains("  mod "));
    assertTrue(help.contains("  export-bps "));
    assertEquals(0, KintsugiCli.run(new String[] {"mod", "--help"}, out, err));
    assertEquals(0, KintsugiCli.run(new String[] {"--version"}, out, err));
  }

}
