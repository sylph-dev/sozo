package sozo.plugin.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.Test;
import sozo.plugin.api.AudioLiftAdapter.AudioTrackIr;

public class AudioLiftAdapterTest {

  @Test
  public void audioTrackIrNormalizesAndProtectsMetadata() {
    Map<String, String> source = new LinkedHashMap<>();
    source.put("bank", "0x10");
    source.put("driver", "generic");

    AudioTrackIr track =
        new AudioTrackIr("bgm_01", "Overworld Theme", "bgm", 0x10000, 2048, -0.0, true, source);
    source.put("mutated", "yes");

    assertEquals("bgm_01", track.trackId());
    assertEquals("Overworld Theme", track.title());
    assertEquals("bgm", track.kind());
    assertEquals(0x10000, track.romOffset());
    assertEquals(2048, track.byteLength());
    assertEquals(0, Double.compare(0.0, track.durationSeconds()));
    assertTrue(track.loops());
    assertEquals(Map.of("bank", "0x10", "driver", "generic"), track.metadata());
    assertEquals(List.of("bank", "driver"), List.copyOf(track.metadata().keySet()));
    assertThrows(UnsupportedOperationException.class, () -> track.metadata().put("x", "y"));

    AudioTrackIr nullMeta = new AudioTrackIr("sfx_01", "Chime", "sfx", 0, 0, 0.25, false, null);
    assertTrue(nullMeta.metadata().isEmpty());
    assertFalse(nullMeta.loops());
    assertThrows(UnsupportedOperationException.class, () -> nullMeta.metadata().put("x", "y"));
  }

  @Test
  public void audioTrackIrRejectsInvalidArguments() {
    assertThrows(
        NullPointerException.class,
        () -> new AudioTrackIr(null, "Title", "bgm", 0, 0, 0.0, false, null));
    assertThrows(
        NullPointerException.class,
        () -> new AudioTrackIr("id", null, "bgm", 0, 0, 0.0, false, null));
    assertThrows(
        NullPointerException.class,
        () -> new AudioTrackIr("id", "Title", null, 0, 0, 0.0, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AudioTrackIr("id", "Title", "bgm", -1, 0, 0.0, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AudioTrackIr("id", "Title", "bgm", 0, -1, 0.0, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AudioTrackIr("id", "Title", "bgm", 0, 0, -0.5, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AudioTrackIr("id", "Title", "bgm", 0, 0, Double.NaN, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AudioTrackIr("id", "Title", "bgm", 0, 0, Double.POSITIVE_INFINITY, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AudioTrackIr("id", "Title", "bgm", 0, 0, Double.NEGATIVE_INFINITY, false, null));
  }

  @Test
  public void defaultAudioAdapterAndExportMethodsReturnEmpty() {
    SozoGamePlugin plugin =
        new SozoGamePlugin() {
          @Override
          public String id() {
            return "minimal";
          }

          @Override
          public String displayName() {
            return "Minimal";
          }

          @Override
          public List<String> supportedRevisions() {
            return List.of("minimal-1.0");
          }

          @Override
          public boolean matchesRom(byte[] romBytes) {
            return false;
          }

          @Override
          public RomProfileAdapter romProfile() {
            return new RomProfileAdapter() {
              @Override
              public RomMapper mapper() {
                return RomMapper.LOROM;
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
        };

    assertEquals(Optional.empty(), plugin.audioAdapter());

    AudioLiftAdapter adapter =
        new AudioLiftAdapter() {
          @Override
          public List<String> listTrackIds(byte[] headerlessRom) {
            return List.of("bgm_01");
          }

          @Override
          public AudioTrackIr liftTrack(byte[] headerlessRom, String trackId) {
            return new AudioTrackIr(trackId, "Track", "bgm", 0, 16, 1.0, false, null);
          }
        };
    assertEquals(Optional.empty(), adapter.exportSpc(new byte[0], "bgm_01"));
    assertEquals(Optional.empty(), adapter.renderWav(new byte[0], "bgm_01", 30));
  }
}
