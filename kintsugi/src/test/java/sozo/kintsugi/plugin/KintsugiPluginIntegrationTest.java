package sozo.kintsugi.plugin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import sozo.kintsugi.cli.KintsugiCli;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.MemoryPool;
import sozo.kintsugi.profile.ProfileRegistry;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;
import sozo.plugin.api.CompressionCodec;
import sozo.plugin.api.MemoryPoolSpec;
import sozo.plugin.api.RomHeaderUtils;
import sozo.plugin.api.RomMapper;
import sozo.plugin.api.RomProfileAdapter;
import sozo.plugin.api.SozoGamePlugin;
import sozo.plugin.api.SozoPluginRegistry;

public class KintsugiPluginIntegrationTest {

  @Test
  public void profileAndCodecRegistriesLoadFromKintsugiGamePlugin() {
    GameProfile sampleProfile =
        new GameProfile(
            GameProfile.FORMAT_V0,
            GameProfile.SCHEMA_VERSION_V0,
            "sample-us-1.0",
            "0.1.0",
            0x80000,
            null,
            MapMode.HIROM,
            true,
            RomImage.HIROM_HEADER_OFFSET,
            0xFF,
            List.of(
                new MemoryPool(
                    "bank_00",
                    0,
                    0x80000,
                    List.of(BusView.HIROM_FULL),
                    false,
                    0xFF,
                    "fast",
                    "base")),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList(),
            Collections.emptyList());

    KintsugiGamePlugin plugin =
        new KintsugiGamePlugin() {
          @Override
          public String id() {
            return "sample_game";
          }

          @Override
          public String displayName() {
            return "Sample Game";
          }

          @Override
          public List<String> supportedRevisions() {
            return List.of("sample-us-1.0");
          }

          @Override
          public boolean matchesRom(byte[] romBytes) {
            byte[] h = RomHeaderUtils.stripSmcHeader(romBytes);
            return h.length == 0x80000;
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
                return 0x80000;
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

          @Override
          public List<GameProfile> gameProfiles() {
            return List.of(sampleProfile);
          }

          @Override
          public void registerCodecs(CodecRegistry.Builder builder) {
            // Uses built-in opaque codec.
          }
        };

    SozoPluginRegistry reg = SozoPluginRegistry.of(List.of(plugin));
    SozoGamePlugin resolved = reg.findById("sample_game").orElseThrow();
    assertEquals("Sample Game", resolved.displayName());

    ProfileRegistry profiles = ProfileRegistry.fromPluginRegistry(reg);
    assertNotNull(profiles.find("sample-us-1.0"));

    CodecRegistry codecs = CodecRegistry.withPlugins(reg);
    assertNotNull(codecs.find("opaque"));
  }

  @Test
  public void cliPluginsCommandExitsZero() {
    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    int rc =
        KintsugiCli.run(
            new String[] {"plugins"},
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8));
    assertEquals(0, rc);
    assertTrue(errBuf.toString(StandardCharsets.UTF_8).isEmpty());
  }
}
