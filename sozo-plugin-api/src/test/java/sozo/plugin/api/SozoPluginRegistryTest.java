package sozo.plugin.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SozoPluginRegistryTest {

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void detectsHeaderlessAndSmcHeaderedRomsWithInMemoryPlugins() {
    SozoGamePlugin pluginA =
        syntheticFastHiRomPlugin("sample_a", "Sample A", "SAMPLE GAME A        ", 0x200000);
    SozoGamePlugin pluginB =
        syntheticFastHiRomPlugin("sample_b", "Sample B", "SAMPLE GAME B        ", 0x280000);
    SozoPluginRegistry registry = SozoPluginRegistry.of(List.of(pluginA, pluginB));

    assertEquals(2, registry.allPlugins().size());
    assertEquals("Sample A", registry.findById("sample_a").orElseThrow().displayName());
    assertFalse(pluginA.mapAdapter().isPresent());

    byte[] romA = buildSyntheticFastHiRom(0x200000, "SAMPLE GAME A        ", 0x1234, 0xEDCB);
    assertEquals("sample_a", registry.detect(romA).orElseThrow().id());

    byte[] smcA = prependSmcHeader(romA);
    assertTrue(RomHeaderUtils.hasSmcHeader(smcA));
    assertEquals("sample_a", registry.detect(smcA).orElseThrow().id());

    byte[] romB = buildSyntheticFastHiRom(0x280000, "SAMPLE GAME B        ", 0x5678, 0xA987);
    assertEquals("sample_b", registry.detect(romB).orElseThrow().id());
    assertEquals("sample_b", registry.detect(prependSmcHeader(romB)).orElseThrow().id());

    byte[] unknownRom = new byte[0x80000];
    assertEquals(Optional.empty(), registry.detect(unknownRom));
  }

  @Test
  public void loadsExternalPluginFromJarDirectoryViaUrlClassLoader() throws Exception {
    Path workDir = tempFolder.newFolder("ext-plugin-src").toPath();
    Path classesDir = tempFolder.newFolder("ext-plugin-classes").toPath();
    Path pluginsDir = tempFolder.newFolder("ext-plugins").toPath();

    String pluginSource =
        "package sozo.plugin.testext;\n"
            + "import java.util.Collections;\n"
            + "import java.util.List;\n"
            + "import java.util.Map;\n"
            + "import sozo.plugin.api.CompressionCodec;\n"
            + "import sozo.plugin.api.MemoryPoolSpec;\n"
            + "import sozo.plugin.api.RomHeaderUtils;\n"
            + "import sozo.plugin.api.RomMapper;\n"
            + "import sozo.plugin.api.RomProfileAdapter;\n"
            + "import sozo.plugin.api.SozoGamePlugin;\n"
            + "public final class ExternalDummyPlugin implements SozoGamePlugin {\n"
            + "  @Override public String id() { return \"external_dummy\"; }\n"
            + "  @Override public String displayName() { return \"External Dummy\"; }\n"
            + "  @Override public List<String> supportedRevisions() { return List.of(\"dummy-1.0\"); }\n"
            + "  @Override public boolean matchesRom(byte[] romBytes) {\n"
            + "    byte[] h = RomHeaderUtils.stripSmcHeader(romBytes);\n"
            + "    return h.length == 0x80000 && RomHeaderUtils.readInternalTitle(h, 0x7FC0).startsWith(\"EXTERNAL DUMMY\");\n"
            + "  }\n"
            + "  @Override public RomProfileAdapter romProfile() {\n"
            + "    return new RomProfileAdapter() {\n"
            + "      @Override public RomMapper mapper() { return RomMapper.LOROM; }\n"
            + "      @Override public int defaultRomSizeBytes() { return 0x80000; }\n"
            + "      @Override public List<MemoryPoolSpec> memoryPools() { return Collections.emptyList(); }\n"
            + "      @Override public Map<String, CompressionCodec> codecs() { return Collections.emptyMap(); }\n"
            + "    };\n"
            + "  }\n"
            + "}\n";

    Path srcFile = workDir.resolve("ExternalDummyPlugin.java");
    Files.writeString(srcFile, pluginSource, StandardCharsets.UTF_8);

    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    int rc =
        compiler.run(
            null,
            null,
            null,
            "-cp",
            System.getProperty("java.class.path"),
            "-d",
            classesDir.toString(),
            srcFile.toString());
    assertEquals("External plugin compilation should succeed", 0, rc);

    Path jarPath = pluginsDir.resolve("external-dummy-plugin.jar");
    Path classFile = classesDir.resolve("sozo/plugin/testext/ExternalDummyPlugin.class");
    Path innerClassFile = classesDir.resolve("sozo/plugin/testext/ExternalDummyPlugin$1.class");
    try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
      writeJarEntry(
          jos, "sozo/plugin/testext/ExternalDummyPlugin.class", Files.readAllBytes(classFile));
      writeJarEntry(
          jos,
          "sozo/plugin/testext/ExternalDummyPlugin$1.class",
          Files.readAllBytes(innerClassFile));
      writeJarEntry(
          jos,
          "META-INF/services/sozo.plugin.api.SozoGamePlugin",
          "sozo.plugin.testext.ExternalDummyPlugin\n".getBytes(StandardCharsets.UTF_8));
    }

    try (SozoPluginRegistry reg = SozoPluginRegistry.loadFromDirectory(pluginsDir, false)) {
      assertEquals(1, reg.allPlugins().size());
      SozoGamePlugin ext = reg.findById("external_dummy").orElseThrow();
      assertEquals("External Dummy", ext.displayName());

      byte[] dummyRom = new byte[0x80000];
      byte[] title = "EXTERNAL DUMMY       ".getBytes(StandardCharsets.ISO_8859_1);
      System.arraycopy(title, 0, dummyRom, 0x7FC0, title.length);
      assertEquals("external_dummy", reg.detect(dummyRom).orElseThrow().id());
    }
  }

  private static SozoGamePlugin syntheticFastHiRomPlugin(
      String id, String displayName, String expectedTitlePrefix, int romSize) {
    return new SozoGamePlugin() {
      @Override
      public String id() {
        return id;
      }

      @Override
      public String displayName() {
        return displayName;
      }

      @Override
      public List<String> supportedRevisions() {
        return List.of(id + "-1.0");
      }

      @Override
      public boolean matchesRom(byte[] romBytes) {
        byte[] h = RomHeaderUtils.stripSmcHeader(romBytes);
        return h.length == romSize
            && RomHeaderUtils.readInternalTitle(h, RomMapper.FAST_HIROM.headerOffset())
                .startsWith(expectedTitlePrefix.trim());
      }

      @Override
      public RomProfileAdapter romProfile() {
        return new RomProfileAdapter() {
          @Override
          public RomMapper mapper() {
            return RomMapper.FAST_HIROM;
          }

          @Override
          public int defaultRomSizeBytes() {
            return romSize;
          }

          @Override
          public List<MemoryPoolSpec> memoryPools() {
            return Collections.emptyList();
          }

          @Override
          public Map<String, CompressionCodec> codecs() {
            return Collections.emptyMap();
          }
        };
      }
    };
  }

  private static void writeJarEntry(JarOutputStream jos, String name, byte[] bytes)
      throws IOException {
    jos.putNextEntry(new JarEntry(name));
    jos.write(bytes);
    jos.closeEntry();
  }

  private static byte[] buildSyntheticFastHiRom(
      int size, String title21, int checksum, int complement) {
    byte[] rom = new byte[size];
    int hdr = RomMapper.FAST_HIROM.headerOffset();
    byte[] titleBytes = title21.getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(titleBytes, 0, rom, hdr, Math.min(21, titleBytes.length));
    rom[hdr + 0x15] = (byte) RomMapper.FAST_HIROM.mapModeByte();
    rom[hdr + 0x1C] = (byte) (complement & 0xFF);
    rom[hdr + 0x1D] = (byte) ((complement >> 8) & 0xFF);
    rom[hdr + 0x1E] = (byte) (checksum & 0xFF);
    rom[hdr + 0x1F] = (byte) ((checksum >> 8) & 0xFF);
    return rom;
  }

  private static byte[] prependSmcHeader(byte[] rom) {
    ByteArrayOutputStream out =
        new ByteArrayOutputStream(rom.length + RomHeaderUtils.SMC_HEADER_BYTES);
    out.write(new byte[RomHeaderUtils.SMC_HEADER_BYTES], 0, RomHeaderUtils.SMC_HEADER_BYTES);
    out.write(rom, 0, rom.length);
    return out.toByteArray();
  }
}
