package sozo.sozostudio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.plugin.api.AudioLiftAdapter;
import sozo.plugin.api.CompressionCodec;
import sozo.plugin.api.MemoryPoolSpec;
import sozo.plugin.api.RomMapper;
import sozo.plugin.api.RomProfileAdapter;
import sozo.plugin.api.SozoGamePlugin;

public final class StudioHttpUtilTest {

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void sendBytesWithRangeHandlesFullPartialSuffixUnsatisfiableAndFallback()
      throws Exception {
    byte[] payload = "0123456789".getBytes(StandardCharsets.US_ASCII);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/audio",
        ex -> {
          try {
            StudioHttpUtil.sendBytesWithRange(ex, "audio/wav", payload);
          } finally {
            ex.close();
          }
        });
    server.createContext(
        "/empty",
        ex -> {
          try {
            StudioHttpUtil.sendBytesWithRange(ex, "audio/wav", new byte[0]);
          } finally {
            ex.close();
          }
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      HttpClient client = HttpClient.newHttpClient();

      // Full GET without Range
      HttpResponse<byte[]> full =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/audio")).GET().build(),
              HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, full.statusCode());
      assertEquals("bytes", full.headers().firstValue("Accept-Ranges").orElseThrow());
      assertEquals("audio/wav", full.headers().firstValue("Content-Type").orElseThrow());
      assertArrayEquals(payload, full.body());

      // Closed range (Safari probe)
      HttpResponse<byte[]> probe = getRange(client, base + "/audio", "bytes=0-1");
      assertEquals(206, probe.statusCode());
      assertEquals("bytes", probe.headers().firstValue("Accept-Ranges").orElseThrow());
      assertEquals("bytes 0-1/10", probe.headers().firstValue("Content-Range").orElseThrow());
      assertArrayEquals("01".getBytes(StandardCharsets.US_ASCII), probe.body());

      // Open-ended range (Chrome probe / seek)
      HttpResponse<byte[]> open = getRange(client, base + "/audio", "bytes=6-");
      assertEquals(206, open.statusCode());
      assertEquals("bytes 6-9/10", open.headers().firstValue("Content-Range").orElseThrow());
      assertArrayEquals("6789".getBytes(StandardCharsets.US_ASCII), open.body());

      // End clamped past EOF (including huge overflow)
      HttpResponse<byte[]> clamped =
          getRange(client, base + "/audio", "bytes=8-999999999999999999999");
      assertEquals(206, clamped.statusCode());
      assertEquals("bytes 8-9/10", clamped.headers().firstValue("Content-Range").orElseThrow());
      assertArrayEquals("89".getBytes(StandardCharsets.US_ASCII), clamped.body());

      // Suffix range and suffix larger than payload
      HttpResponse<byte[]> suffix = getRange(client, base + "/audio", "bytes=-3");
      assertEquals(206, suffix.statusCode());
      assertEquals("bytes 7-9/10", suffix.headers().firstValue("Content-Range").orElseThrow());
      assertArrayEquals("789".getBytes(StandardCharsets.US_ASCII), suffix.body());

      HttpResponse<byte[]> bigSuffix = getRange(client, base + "/audio", "bytes=-999");
      assertEquals(206, bigSuffix.statusCode());
      assertEquals("bytes 0-9/10", bigSuffix.headers().firstValue("Content-Range").orElseThrow());
      assertArrayEquals(payload, bigSuffix.body());

      // HEAD with and without Range
      HttpResponse<byte[]> headFull =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/audio"))
                  .method("HEAD", HttpRequest.BodyPublishers.noBody())
                  .build(),
              HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, headFull.statusCode());
      assertEquals("bytes", headFull.headers().firstValue("Accept-Ranges").orElseThrow());
      assertEquals("10", headFull.headers().firstValue("Content-Length").orElseThrow());
      assertEquals(0, headFull.body().length);

      HttpResponse<byte[]> headRange =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/audio"))
                  .method("HEAD", HttpRequest.BodyPublishers.noBody())
                  .header("Range", "bytes=2-5")
                  .build(),
              HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(206, headRange.statusCode());
      assertEquals("bytes 2-5/10", headRange.headers().firstValue("Content-Range").orElseThrow());
      assertEquals("4", headRange.headers().firstValue("Content-Length").orElseThrow());
      assertEquals(0, headRange.body().length);

      // Unsatisfiable ranges -> 416
      for (String bad :
          List.of("bytes=10-", "bytes=10-12", "bytes=999999999999999999999-", "bytes=-0")) {
        HttpResponse<byte[]> resp = getRange(client, base + "/audio", bad);
        assertEquals(bad, 416, resp.statusCode());
        assertEquals(bad, "bytes */10", resp.headers().firstValue("Content-Range").orElseThrow());
      }

      // Malformed / multi-range / unsupported unit -> fallback 200 full
      for (String fallback :
          List.of("items=0-1", "bytes=", "bytes=-", "bytes=5-2", "bytes=a-b", "bytes=0-1, 4-5")) {
        HttpResponse<byte[]> resp = getRange(client, base + "/audio", fallback);
        assertEquals(fallback, 200, resp.statusCode());
        assertTrue(fallback, resp.headers().firstValue("Content-Range").isEmpty());
        assertArrayEquals(fallback, payload, resp.body());
      }

      // Empty payload
      HttpResponse<byte[]> emptyFull =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/empty")).GET().build(),
              HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, emptyFull.statusCode());
      assertEquals(0, emptyFull.body().length);

      HttpResponse<byte[]> emptyRange = getRange(client, base + "/empty", "bytes=0-0");
      assertEquals(416, emptyRange.statusCode());
      assertEquals("bytes */0", emptyRange.headers().firstValue("Content-Range").orElseThrow());
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void pluginSnapshotAndApiPluginExposeAudioCapability() throws Exception {
    CoreStudioHost.PluginSnapshot none = CoreStudioHost.snapshotFor(Optional.empty(), List.of());
    assertFalse(none.audio());
    assertTrue(none.enabledCapabilities().isEmpty());

    SozoGamePlugin audioPlugin =
        new SozoGamePlugin() {
          @Override
          public String id() {
            return "synth_audio";
          }

          @Override
          public String displayName() {
            return "Synth Audio";
          }

          @Override
          public List<String> supportedRevisions() {
            return List.of("synth-1.0");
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

          @Override
          public Optional<AudioLiftAdapter> audioAdapter() {
            return Optional.of(
                new AudioLiftAdapter() {
                  @Override
                  public List<String> listTrackIds(byte[] headerlessRom) {
                    return List.of();
                  }

                  @Override
                  public AudioTrackIr liftTrack(byte[] headerlessRom, String trackId) {
                    throw new IllegalArgumentException("Unknown track: " + trackId);
                  }
                });
          }
        };

    CoreStudioHost.PluginSnapshot withAudio =
        CoreStudioHost.snapshotFor(Optional.of(audioPlugin), List.of("synth_audio"));
    assertTrue(withAudio.audio());
    assertTrue(withAudio.enabledCapabilities().contains("audio"));

    SozoStudioServer.Config cfg =
        SozoStudioServer.Config.forProject(tempFolder.newFolder("plugin-api").toPath()).withPort(0);
    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      server.start();
      HttpClient client = HttpClient.newHttpClient();
      HttpResponse<String> resp =
          client.send(
              HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/plugin")).GET().build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, resp.statusCode());
      JsonObject body = JsonParser.parseObject(resp.body());
      JsonObject caps = body.getObject("capabilities");
      assertTrue(caps.containsKey("audio"));
      assertFalse(caps.getBool("audio"));
    }
  }

  private static HttpResponse<byte[]> getRange(HttpClient client, String url, String range)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(url)).header("Range", range).GET().build(),
        HttpResponse.BodyHandlers.ofByteArray());
  }
}
