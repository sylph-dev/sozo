package sozo.sozostudio;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonString;
import sozo.plugin.api.RomHeaderUtils;
import sozo.sozostudio.CrossRegionResolver.RegionStatus;
import sozo.sozostudio.CrossRegionResolver.ResolvedImport;
import sozo.sozostudio.LocalizationStore.ImportEntry;
import sozo.sozostudio.LocalizationStore.RegionMeta;
import sozo.sozostudio.LocalizationStore.SourceSpan;
import sozo.sozostudio.SozoStudioCli.UsageException;
import sozo.sozostudio.SozoStudioServer.Config;
import sozo.sozostudio.plugin.RegionContext;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.StudioSession;

/** Comprehensive tests for multi-ROM / multi-region localization support in Sozo Studio. */
public final class MultiRegionLocalizationTest {
  private static final String TEST_STUDIO_TOKEN = "test-studio-auth-token";
  private static final String TEST_SYLPH_TOKEN = "test-sylph-auth-token";

  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  // ------------------------------------------------------------------ 1. CLI & Config

  @Test
  public void cliParsesMultiRegionFlagsAndRejectsInvalidSlugs() throws Exception {
    Path projectDir = temp.newFolder("proj-cli").toPath();
    Path romA = Files.write(temp.newFile("alpha.bin").toPath(), new byte[] {1, 2, 3, 4});
    Path romB = Files.write(temp.newFile("beta.bin").toPath(), new byte[] {5, 6, 7, 8});
    Path projB = temp.newFolder("proj-beta").toPath();
    PrintStream sink = new PrintStream(new ByteArrayOutputStream(), true, UTF_8);

    Config cfg =
        SozoStudioCli.parseArgs(
            new String[] {
              "--project", projectDir.toString(),
              "--port", "0",
              "--region", "us",
              "--rom", romA.toString(),
              "--region-rom", "jp=" + romB,
              "--region-sylph-region", "jp=jp_1_0",
              "--region-project", "jp=" + projB,
              "--region-sylph-url", "eu=http://127.0.0.1:19991/",
              "--sylph-url", "http://127.0.0.1:19990",
              "--password", TEST_STUDIO_TOKEN,
              "--sylph-password", TEST_SYLPH_TOKEN
            },
            sink);
    assertNotNull(cfg);
    assertEquals("us", cfg.primaryRegion());
    assertTrue(cfg.hasMultipleRegions());
    assertEquals(List.of("us", "eu", "jp"), cfg.regionIds());
    assertEquals(romA.toAbsolutePath().normalize(), cfg.regionRomPath("us"));
    assertEquals(romB.toAbsolutePath().normalize(), cfg.regionRomPath("jp"));
    assertNull(cfg.regionRomPath("eu"));
    assertEquals("jp_1_0", cfg.effectiveSylphRegion("jp"));
    assertFalse(cfg.hasDedicatedSylph("us"));
    assertFalse(cfg.hasDedicatedSylph("jp"));
    assertTrue(cfg.hasDedicatedSylph("eu"));
    assertEquals("http://127.0.0.1:19991", cfg.effectiveSylphUrl("eu"));
    assertEquals("http://127.0.0.1:19990", cfg.effectiveSylphUrl("jp"));
    assertEquals(projB.toAbsolutePath().normalize(), cfg.regionBinding("jp").projectDir());

    // toString() never exposes raw local paths or passwords.
    String cfgText = cfg.toString();
    assertFalse(cfgText.contains(projectDir.toString()));
    assertFalse(cfgText.contains(romA.toString()));
    assertFalse(cfgText.contains(romB.toString()));
    assertFalse(cfgText.contains(TEST_STUDIO_TOKEN));
    assertFalse(cfgText.contains(TEST_SYLPH_TOKEN));
    String bindText = cfg.regionBinding("jp").toString();
    assertFalse(bindText.contains(romB.toString()));
    assertFalse(bindText.contains(projB.toString()));

    // Invalid slugs, reserved IDs, and malformed values are rejected.
    String tooLong = "a".repeat(33);
    for (String bad :
        List.of("", "JP", "Us", "-jp", "_jp", "../etc", "a/b", "a b", tooLong, "imports", "all", "lockstep")) {
      assertThrows(
          "Expected rejection for --region " + bad,
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {"--project", projectDir.toString(), "--region", bad}, sink));
      assertThrows(
          "Expected rejection for --region-rom " + bad,
          UsageException.class,
          () ->
              SozoStudioCli.parseArgs(
                  new String[] {
                    "--project", projectDir.toString(), "--region-rom", bad + "=" + romB
                  },
                  sink));
    }
    assertThrows(
        UsageException.class,
        () ->
            SozoStudioCli.parseArgs(
                new String[] {"--project", projectDir.toString(), "--region-rom", "jp_no_equals"},
                sink));
    assertThrows(
        UsageException.class,
        () ->
            SozoStudioCli.parseArgs(
                new String[] {"--project", projectDir.toString(), "--region-rom", "jp="}, sink));
    assertThrows(
        UsageException.class,
        () ->
            SozoStudioCli.parseArgs(
                new String[] {
                  "--project",
                  projectDir.toString(),
                  "--region-sylph-url",
                  "jp=http://user:pw@127.0.0.1:9999"
                },
                sink));
  }

  @Test
  public void legacyConfigConstructorsRemainBackwardsCompatible() throws Exception {
    Path dir = temp.newFolder("proj-legacy").toPath();
    Path rom = Files.write(temp.newFile("base.bin").toPath(), new byte[64]);

    Config c11 =
        new Config(dir, null, null, null, null, null, null, rom, "127.0.0.1", 0, "http://127.0.0.1:18880");
    assertEquals("main", c11.primaryRegion());
    assertTrue(c11.regions().isEmpty());
    assertFalse(c11.hasMultipleRegions());
    assertEquals(List.of("main"), c11.regionIds());
    assertEquals(rom.toAbsolutePath().normalize(), c11.regionRomPath("main"));
    assertEquals("http://127.0.0.1:18880", c11.regionBinding("main").sylphUrl());

    Config c14 =
        new Config(
            dir, null, null, null, null, null, null, rom, "127.0.0.1", 0, null, "generic", null, null);
    assertEquals("main", c14.primaryRegion());
    assertEquals(rom.toAbsolutePath().normalize(), c14.regionBinding("main").romPath());

    Config c16 =
        new Config(
            dir,
            null,
            null,
            null,
            null,
            null,
            null,
            rom,
            "127.0.0.1",
            0,
            null,
            "generic",
            null,
            null,
            null,
            null);
    assertEquals("main", c16.primaryRegion());
    assertNull(c16.regionBinding("other"));

    // with* helpers preserve primaryRegion and regions.
    RegionBinding jp = new RegionBinding("jp", rom, null, "jp", null);
    Config multi = c16.withPrimaryRegion("us").withRegions(Map.of("jp", jp)).withPort(12345);
    assertEquals("us", multi.primaryRegion());
    assertEquals(12345, multi.port());
    assertEquals(List.of("us", "jp"), multi.regionIds());
    assertTrue(multi.hasMultipleRegions());
  }

  // ------------------------------------------------------------------ 2. Store, Resolver & SPI

  @Test
  public void localizationStoreAndCrossRegionResolverVerifyByorAndPaths() throws Exception {
    Path proj = temp.newFolder("proj-store").toPath();
    Path kintsugi = proj.resolve("ir/kintsugi");
    LocalizationStore store = new LocalizationStore(kintsugi, "us");

    // Absent localization.json is never created on read.
    assertFalse(store.exists());
    assertTrue(store.read().regions().isEmpty());
    assertTrue(store.read().imports().isEmpty());
    assertFalse(Files.exists(kintsugi));

    // Span parsing: inclusive, plus-length, object, hex prefixes.
    SourceSpan s1 = SourceSpan.parse(new JsonString("0x0010..0x001F"));
    SourceSpan s2 = SourceSpan.parse(new JsonString("0x0010+0x10"));
    SourceSpan s3 =
        SourceSpan.parse(JsonObject.builder().put("offset", 16).put("length", 16).build());
    SourceSpan s4 = SourceSpan.parseString("$0010..$001F");
    assertEquals(s1, s2);
    assertEquals(s1, s3);
    assertEquals(s1, s4);
    assertEquals(16, s1.offset());
    assertEquals(16, s1.length());
    assertEquals("0x000010..0x00001F", s1.formatInclusive());
    assertThrows(IllegalArgumentException.class, () -> SourceSpan.parseString("0x20..0x10"));
    assertThrows(IllegalArgumentException.class, () -> SourceSpan.parseString("0x10+0"));
    assertThrows(IllegalArgumentException.class, () -> SourceSpan.parseString("not-a-span"));

    // Create a headered 32 KiB + 512 B LoROM donor image with valid checksum complement.
    byte[] headerless = new byte[0x8000];
    for (int i = 0; i < 64; i++) {
      headerless[0x100 + i] = (byte) (0x40 + i);
    }
    headerless[RomHeaderUtils.LOROM_HEADER_OFFSET + 0x15] = 0x20;
    headerless[RomHeaderUtils.LOROM_HEADER_OFFSET + 0x1C] = 0x34;
    headerless[RomHeaderUtils.LOROM_HEADER_OFFSET + 0x1D] = 0x12;
    headerless[RomHeaderUtils.LOROM_HEADER_OFFSET + 0x1E] = (byte) 0xCB;
    headerless[RomHeaderUtils.LOROM_HEADER_OFFSET + 0x1F] = (byte) 0xED;
    byte[] withSmc = new byte[512 + headerless.length];
    System.arraycopy(headerless, 0, withSmc, 512, headerless.length);
    String expectedSha = Hashes.sha256Hex(headerless);

    Path donorRom = Files.write(temp.newFile("donor.bin").toPath(), withSmc);
    Path donorProj = temp.newFolder("donor-proj").toPath();
    Files.createDirectories(donorProj.resolve("ir/kintsugi/text"));
    byte[] donorResBytes = "{\"ok\":true}\n".getBytes(UTF_8);
    Files.write(donorProj.resolve("ir/kintsugi/text/table.json"), donorResBytes);
    Path outsideSecret = Files.writeString(temp.newFile("outside.txt").toPath(), "secret", UTF_8);
    Files.createSymbolicLink(donorProj.resolve("ir/kintsugi/link.txt"), outsideSecret);
    Path outsideDir = temp.newFolder("outside-dir").toPath();
    Files.writeString(outsideDir.resolve("nested.txt"), "secret2", UTF_8);
    Files.createSymbolicLink(donorProj.resolve("ir/kintsugi/linkdir"), outsideDir);

    RegionBinding jpBind = new RegionBinding("jp", donorRom, null, "jp", donorProj);
    Config cfg =
        Config.forProject(proj)
            .withPrimaryRegion("us")
            .withRegions(Map.of("jp", jpBind));
    CrossRegionResolver resolver = new CrossRegionResolver(cfg, store);

    RegionStatus before = resolver.regionStatus("jp").orElseThrow();
    assertTrue(before.romLoaded());
    assertEquals(expectedSha, before.romSha256());
    assertEquals(Long.valueOf(0x8000), before.sizeBytes());
    assertEquals("LoROM", before.mapper());
    assertEquals("donor.bin", before.romName());
    assertNull(before.sha256Match());

    // Persist region + imports; file must contain zero host paths.
    store.putRegion(new RegionMeta("jp", "Region B", "donor", expectedSha, 0x8000L, "LoROM", null));
    store.putImport(
        new ImportEntry(
            "font_slice",
            "mods/font.bin",
            "jp",
            "asset",
            null,
            SourceSpan.parseString("0x100+0x10"),
            "overlay",
            null));
    store.putImport(
        new ImportEntry(
            "text_tbl",
            "mods/text.json",
            "jp",
            "text",
            "ir/kintsugi/text/table.json",
            null,
            "reference",
            null));
    String persisted = Files.readString(store.file(), UTF_8);
    assertFalse(persisted.contains(donorRom.toString()));
    assertFalse(persisted.contains(donorProj.toString()));
    assertTrue(persisted.contains("\"sozo-localization/1\""));

    // Resolve valid span & resource (and filtered resolveImports).
    ResolvedImport resSpan = resolver.resolveImport("font_slice");
    assertTrue(resSpan.ok());
    assertEquals(16, resSpan.bytes());
    assertEquals(0x40, resSpan.copyData()[0] & 0xFF);
    assertEquals(0x4F, resSpan.copyData()[15] & 0xFF);
    assertEquals(1, resolver.resolveImports(Set.of("font_slice")).size());

    ResolvedImport resFile = resolver.resolveImport("text_tbl");
    assertTrue(resFile.ok());
    assertArrayEquals(donorResBytes, resFile.copyData());

    // Mutating returned bytes never mutates cached ROM.
    byte[] slice = resolver.readRomSlice("jp", 0x100, 4);
    slice[0] = (byte) 0xFF;
    assertEquals(0x40, resolver.readRomSlice("jp", 0x100, 1)[0] & 0xFF);

    // Path traversal & symlink escapes rejected without leaking host paths.
    assertThrows(
        IllegalArgumentException.class, () -> resolver.readProjectResource("jp", "../outside.txt"));
    assertThrows(
        IllegalArgumentException.class, () -> resolver.readProjectResource("jp", "/etc/passwd"));
    SecurityException symErr =
        assertThrows(
            SecurityException.class,
            () -> resolver.readProjectResource("jp", "ir/kintsugi/link.txt"));
    assertFalse(symErr.getMessage().contains(donorProj.toString()));
    assertThrows(
        SecurityException.class,
        () -> resolver.readProjectResource("jp", "ir/kintsugi/linkdir/nested.txt"));

    ResolvedImport symImport =
        resolver.resolveImport(
            new ImportEntry(
                "bad_link",
                "mods/x.txt",
                "jp",
                "raw",
                "ir/kintsugi/link.txt",
                null,
                "reference",
                null));
    assertFalse(symImport.ok());
    assertEquals("invalid_path", symImport.status());
    assertFalse(symImport.error().contains(outsideSecret.toString()));

    // Hash mismatch detected cleanly.
    String wrongSha = "0".repeat(64);
    store.putRegion(new RegionMeta("jp", "Region B", "donor", wrongSha, 0x8000L, "LoROM", null));
    assertEquals(Boolean.FALSE, resolver.regionStatus("jp").orElseThrow().sha256Match());
    ResolvedImport mismatch = resolver.resolveImport("font_slice");
    assertFalse(mismatch.ok());
    assertEquals("hash_mismatch", mismatch.status());

    // Out-of-bounds span detected cleanly.
    store.putRegion(new RegionMeta("jp", "Region B", "donor", expectedSha, 0x8000L, "LoROM", null));
    ResolvedImport oob =
        resolver.resolveImport(
            new ImportEntry(
                "oob", "mods/x.bin", "jp", "raw", null, new SourceSpan(0x7FF8, 16), null, null));
    assertFalse(oob.ok());
    assertEquals("out_of_bounds", oob.status());

    // Deleting primary region is rejected; reserved import ID "resolve" rejected; XOR enforced.
    assertThrows(IllegalArgumentException.class, () -> store.deleteRegion("us", "us"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ImportEntry(
                "resolve", "mods/x", "jp", "raw", null, new SourceSpan(0, 4), null, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ImportEntry(
                "both",
                "mods/x",
                "jp",
                "raw",
                "ir/kintsugi/a.json",
                new SourceSpan(0, 4),
                null,
                null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ImportEntry("neither", "mods/x", "jp", "raw", null, null, null, null));

    // Reject unknown path key in localization.json on disk.
    Files.writeString(
        store.file(),
        "{\"schema\":\"sozo-localization/1\",\"primary_region\":\"us\",\"regions\":[{\"id\":\"jp\",\"path\":\"/tmp/x\"}],\"imports\":[]}",
        UTF_8);
    assertThrows(IOException.class, store::read);

    // RegionContext is attached to StudioSession on startup.
    AtomicReference<RegionContext> attached = new AtomicReference<>();
    SozoStudioPlugin plugin =
        new TestStudioPlugin(
            new StudioSession() {
              @Override
              public void attachRegions(RegionContext ctx) {
                attached.set(ctx);
              }
            });
    try (SozoStudioServer server = new SozoStudioServer(cfg.withPort(0), plugin)) {
      assertNotNull(server.host().crossRegionResolver());
      assertNotNull(server.host().localizationStore());
      RegionContext ctx = attached.get();
      assertNotNull(ctx);
      assertEquals("us", ctx.primaryRegion());
      assertEquals(List.of("us", "jp"), ctx.regionIds());
      assertTrue(ctx.hasMultipleRegions());
      assertEquals(0x41, ctx.readRomSlice("jp", 0x101, 1)[0] & 0xFF);
      assertEquals(donorProj.toAbsolutePath().normalize(), ctx.projectDir("jp"));
    }
  }

  // ------------------------------------------------------------------ 3. HTTP endpoints & Auth

  @Test
  public void regionHttpEndpointsAuthAndRegionQualifiedIde() throws Exception {
    Path projUs = temp.newFolder("proj-http-us").toPath();
    Path projJp = temp.newFolder("proj-http-jp").toPath();
    Files.createDirectories(projUs.resolve("mods"));
    Files.createDirectories(projJp.resolve("mods"));
    Files.createDirectories(projJp.resolve("ir/kintsugi/palettes"));
    Files.writeString(
        projJp.resolve("ir/kintsugi/palettes/pal_jp.json"),
        "{\"color_count\":16,\"colors\":[[\"0x0000\",\"0x001f\"]],\"encoding\":\"bgr555\"}\n",
        UTF_8);
    Files.writeString(projUs.resolve("mods/note.txt"), "primary-us", UTF_8);
    Files.writeString(projJp.resolve("mods/note.txt"), "secondary-jp", UTF_8);

    byte[] romUsBytes = new byte[256];
    byte[] romJpBytes = new byte[256];
    for (int i = 0; i < 256; i++) {
      romUsBytes[i] = (byte) i;
      romJpBytes[i] = (byte) i;
    }
    romJpBytes[0x12] = (byte) 0xAA;
    romJpBytes[0x15] = (byte) 0xBB;
    romJpBytes[0x19] = (byte) 0xCC;
    Path romUs = Files.write(temp.newFile("reg_us.bin").toPath(), romUsBytes);
    Path romJp = Files.write(temp.newFile("reg_jp.bin").toPath(), romJpBytes);

    Config cfg =
        Config.forProject(projUs)
            .withPort(0)
            .withBaseRomPath(romUs)
            .withPrimaryRegion("us")
            .withRegions(
                Map.of(
                    "jp", new RegionBinding("jp", romJp, null, "jp", projJp),
                    "eu", new RegionBinding("eu", null, null, "eu", null)))
            .withPassword(TEST_STUDIO_TOKEN);

    // Legacy plugin returns primary-owned JSON for /api/ide/* and does NOT support ?region=.
    AtomicBoolean pluginCalled = new AtomicBoolean(false);
    SozoStudioPlugin plugin =
        new TestStudioPlugin(
            new StudioSession() {
              @Override
              public boolean handleApi(
                  HttpExchange exchange, String method, String rawPath, String[] segs)
                  throws IOException {
                if (segs.length >= 2 && "ide".equals(segs[1])) {
                  pluginCalled.set(true);
                  StudioHttpUtil.sendJson(
                      exchange,
                      200,
                      JsonObject.builder().put("resources", JsonArray.empty()).build());
                  return true;
                }
                return false;
              }
            });

    try (SozoStudioServer server = new SozoStudioServer(cfg, plugin)) {
      server.start();
      String base = server.baseUrl();
      HttpClient client = HttpClient.newHttpClient();

      // Unauthenticated requests are rejected with 401.
      assertEquals(401, send(client, "GET", base + "/api/regions", null, null, null).statusCode());
      assertEquals(
          401, send(client, "PUT", base + "/api/regions/jp", null, "{}", null).statusCode());
      assertEquals(
          401, send(client, "DELETE", base + "/api/regions/jp", null, null, null).statusCode());
      assertEquals(
          401, send(client, "GET", base + "/api/sylph/lockstep", null, null, null).statusCode());
      assertEquals(
          401,
          send(client, "GET", base + "/api/sylph-region/jp/status", null, null, null).statusCode());
      assertEquals(
          401,
          send(client, "GET", base + "/embed/sylph-region/jp/", null, null, null).statusCode());

      // Login to obtain session cookie.
      HttpResponse<String> login =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/login"))
                  .header("Content-Type", "application/x-www-form-urlencoded")
                  .header("Origin", base)
                  .POST(HttpRequest.BodyPublishers.ofString("password=" + TEST_STUDIO_TOKEN))
                  .build(),
              HttpResponse.BodyHandlers.ofString(UTF_8));
      assertEquals(303, login.statusCode());
      String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];

      // Cross-origin write is rejected with 403.
      assertEquals(
          403,
          send(client, "PUT", base + "/api/regions/jp", cookie, "{}", "https://evil.invalid")
              .statusCode());

      // GET /api/status includes additive primary_region & regions.
      JsonObject status =
          JsonParser.parseObject(
              send(client, "GET", base + "/api/status", cookie, null, null).body());
      assertEquals("us", status.getString("primary_region"));
      assertTrue(status.getBool("multi_region"));
      assertEquals(3, status.getArray("regions").size());

      // GET /api/regions returns metadata with zero raw host paths.
      String regionsBody = send(client, "GET", base + "/api/regions", cookie, null, null).body();
      assertFalse(regionsBody.contains(romUs.getParent().toString()));
      assertFalse(regionsBody.contains(projUs.toString()));
      assertFalse(regionsBody.contains(projJp.toString()));
      JsonObject regionsJson = JsonParser.parseObject(regionsBody);
      assertEquals(0, regionsJson.getInt("imports_count"));

      // PUT /api/regions/jp rejects unknown "path" key, accepts capture_sha256.
      assertEquals(
          400,
          send(
                  client,
                  "PUT",
                  base + "/api/regions/jp",
                  cookie,
                  "{\"path\":\"/tmp/bad\"}",
                  base)
              .statusCode());
      HttpResponse<String> putJp =
          send(
              client,
              "PUT",
              base + "/api/regions/jp",
              cookie,
              "{\"label\":\"JP 1.0\",\"role\":\"donor\",\"capture_sha256\":true}",
              base);
      assertEquals(200, putJp.statusCode());
      JsonObject jpMeta = JsonParser.parseObject(putJp.body()).getObject("region");
      assertEquals(Hashes.sha256Hex(romJpBytes), jpMeta.getString("expected_sha256"));
      assertTrue(jpMeta.getBool("sha256_match"));

      // capture_sha256 on region without a loaded ROM fails with 400.
      assertEquals(
          400,
          send(
                  client,
                  "PUT",
                  base + "/api/regions/eu",
                  cookie,
                  "{\"capture_sha256\":true}",
                  base)
              .statusCode());

      // GET /api/regions/jp/read
      HttpResponse<String> readResp =
          send(
              client,
              "GET",
              base + "/api/regions/jp/read?offset=0x10&length=4",
              cookie,
              null,
              null);
      assertEquals(200, readResp.statusCode());
      JsonObject readJson = JsonParser.parseObject(readResp.body());
      assertEquals("1011aa13", readJson.getString("hex"));
      assertArrayEquals(
          new byte[] {0x10, 0x11, (byte) 0xAA, 0x13},
          Base64.getDecoder().decode(readJson.getString("base64")));
      assertEquals(
          400,
          send(client, "GET", base + "/api/regions/jp/read?offset=0&length=65537", cookie, null, null)
              .statusCode());
      assertEquals(
          404,
          send(client, "GET", base + "/api/regions/eu/read?offset=0&length=4", cookie, null, null)
              .statusCode());

      // GET /api/regions/us/diff?other=jp&offset=0x10&length=16&limit=2
      HttpResponse<String> diffResp =
          send(
              client,
              "GET",
              base + "/api/regions/us/diff?other=jp&offset=0x10&length=16&limit=2",
              cookie,
              null,
              null);
      assertEquals(200, diffResp.statusCode());
      JsonObject diffJson = JsonParser.parseObject(diffResp.body());
      assertEquals(3, diffJson.getInt("diff_count"));
      assertTrue(diffJson.getBool("truncated"));
      assertEquals(2, diffJson.getArray("diffs").size());

      // Imports CRUD + resolve (metadata only, no raw ROM bytes).
      HttpResponse<String> postImp =
          send(
              client,
              "POST",
              base + "/api/regions/imports",
              cookie,
              "{\"id\":\"gfx_a\",\"target_resource\":\"mods/gfx.bin\",\"source_region\":\"jp\",\"kind\":\"asset\",\"source_span\":\"0x10..0x13\",\"mode\":\"overlay\"}",
              base);
      assertEquals(200, postImp.statusCode());
      JsonObject listImp =
          JsonParser.parseObject(
              send(client, "GET", base + "/api/regions/imports", cookie, null, null).body());
      assertEquals(1, listImp.getInt("count"));

      JsonObject resolve =
          JsonParser.parseObject(
              send(client, "POST", base + "/api/regions/imports/resolve", cookie, "{}", base)
                  .body());
      assertTrue(resolve.getBool("all_ok"));
      JsonObject r0 = resolve.getArray("results").get(0).asObject();
      assertTrue(r0.getBool("ok"));
      assertEquals(4, r0.getInt("bytes"));
      assertFalse(r0.containsKey("data"));
      assertFalse(r0.containsKey("base64"));
      assertFalse(r0.containsKey("hex"));

      assertEquals(
          200,
          send(client, "DELETE", base + "/api/regions/imports/gfx_a", cookie, null, base)
              .statusCode());

      // DELETE primary rejected; DELETE declared secondary succeeds.
      assertEquals(
          400, send(client, "DELETE", base + "/api/regions/us", cookie, null, base).statusCode());
      assertEquals(
          200, send(client, "DELETE", base + "/api/regions/jp", cookie, null, base).statusCode());
      assertEquals(
          404, send(client, "DELETE", base + "/api/regions/jp", cookie, null, base).statusCode());

      // Region-qualified /api/ide/* bypasses non-region-aware plugin and serves jp read-only.
      pluginCalled.set(false);
      HttpResponse<String> jpTree =
          send(client, "GET", base + "/api/ide/resources?region=jp", cookie, null, null);
      assertEquals(200, jpTree.statusCode());
      assertFalse(pluginCalled.get());
      assertTrue(jpTree.body().contains("core:mod:note.txt"));
      JsonObject jpNote =
          JsonParser.parseObject(
              send(
                      client,
                      "GET",
                      base + "/api/ide/resource?region=jp&id=core:mod:note.txt",
                      cookie,
                      null,
                      null)
                  .body());
      assertEquals("secondary-jp", jpNote.getString("text"));
      assertFalse(jpNote.getBool("editable"));
      assertEquals(
          403,
          send(
                  client,
                  "POST",
                  base + "/api/ide/resource?region=jp",
                  cookie,
                  "{\"id\":\"core:mod:note.txt\",\"text\":\"hack\",\"revision\":\"x\"}",
                  base)
              .statusCode());

      // Secondary region without a bound projectDir returns 404 JSON (never falls back to primary).
      HttpResponse<String> euTree =
          send(client, "GET", base + "/api/ide/resources?region=eu", cookie, null, null);
      assertEquals(404, euTree.statusCode());
      assertFalse(pluginCalled.get());
      assertFalse(JsonParser.parseObject(euTree.body()).getBool("ok"));

      // Secondary region palettes are readable on GET and read-only on POST.
      HttpResponse<String> jpPals =
          send(client, "GET", base + "/api/palettes?region=jp", cookie, null, null);
      assertEquals(200, jpPals.statusCode());
      assertTrue(jpPals.body().contains("pal_jp"));
      assertEquals(
          403,
          send(client, "POST", base + "/api/palettes/pal_jp?region=jp", cookie, "{\"rows\":[]}", base)
              .statusCode());
      assertEquals(
          404, send(client, "GET", base + "/api/palettes?region=eu", cookie, null, null).statusCode());

      // Primary region still delegates to plugin normally.
      assertEquals(
          200, send(client, "GET", base + "/api/ide/resources", cookie, null, null).statusCode());
      assertTrue(pluginCalled.get());
    }
  }

  // ------------------------------------------------------------------ 4. Per-region Sylph proxy

  @Test
  public void perRegionSylphProxyEmbedLockstepAndResearchRouting() throws Exception {
    List<String> sharedLog = Collections.synchronizedList(new ArrayList<>());
    List<String> dedicatedLog = Collections.synchronizedList(new ArrayList<>());
    AtomicBoolean lockstepSupported = new AtomicBoolean(true);

    HttpServer sharedSylph =
        startMockSylph(sharedLog, "shared", lockstepSupported, TEST_SYLPH_TOKEN);
    HttpServer dedicatedSylph =
        startMockSylph(dedicatedLog, "dedicated", new AtomicBoolean(false), TEST_SYLPH_TOKEN);
    sharedSylph.start();
    dedicatedSylph.start();

    try {
      Path proj = temp.newFolder("proj-proxy").toPath();
      String sharedUrl = "http://127.0.0.1:" + sharedSylph.getAddress().getPort();
      String dedicatedUrl = "http://127.0.0.1:" + dedicatedSylph.getAddress().getPort();
      Config cfg =
          Config.forProject(proj)
              .withPort(0)
              .withPrimaryRegion("us")
              .withSylphUrl(sharedUrl)
              .withSylphPassword(TEST_SYLPH_TOKEN)
              .withRegions(
                  Map.of(
                      "jp", new RegionBinding("jp", null, null, "jp_1_0", null),
                      "eu", new RegionBinding("eu", null, dedicatedUrl, "eu", null)));

      try (SozoStudioServer server = new SozoStudioServer(cfg)) {
        server.start();
        String base = server.baseUrl();
        HttpClient client = HttpClient.newHttpClient();

        // Shared GET replaces spoofed ?region=us with ?region=jp_1_0.
        HttpResponse<String> stJp =
            send(client, "GET", base + "/api/sylph-region/jp/status?region=us&foo=1", null, null, null);
        assertEquals(200, stJp.statusCode());
        assertTrue(sharedLog.get(sharedLog.size() - 1).contains("GET /api/status?foo=1&region=jp_1_0"));

        // Shared POST /tool injects "region": "jp_1_0" into JSON body (overriding spoofed region).
        HttpResponse<String> toolJp =
            send(
                client,
                "POST",
                base + "/api/sylph-region/jp/tool",
                null,
                "{\"tool\":\"sylph_lockstep\",\"region\":\"us\",\"args\":{\"op\":\"status\"}}",
                null);
        assertEquals(200, toolJp.statusCode());
        String lastShared = sharedLog.get(sharedLog.size() - 1);
        assertTrue(lastShared.contains("\"region\":\"jp_1_0\""));
        assertTrue(lastShared.contains("pwd=" + TEST_SYLPH_TOKEN));

        // Disallowed tool and unsafe sylph_lockstep args blocked with 403.
        assertEquals(
            403,
            send(
                    client,
                    "POST",
                    base + "/api/sylph-region/jp/tool",
                    null,
                    "{\"tool\":\"sylph_exec_shell\",\"args\":{}}",
                    null)
                .statusCode());
        assertEquals(
            403,
            send(
                    client,
                    "POST",
                    base + "/api/sylph/tool",
                    null,
                    "{\"tool\":\"sylph_lockstep\",\"args\":{\"op\":\"save_pair\",\"slot\":\"../x\"}}",
                    null)
                .statusCode());
        assertEquals(
            403,
            send(
                    client,
                    "POST",
                    base + "/api/sylph/tool",
                    null,
                    "{\"tool\":\"sylph_lockstep\",\"args\":{\"op\":\"status\",\"path\":\"/tmp/x\"}}",
                    null)
                .statusCode());

        // Dedicated region routes to dedicated server without injecting ?region=.
        HttpResponse<String> stEu =
            send(client, "GET", base + "/api/sylph-region/eu/status", null, null, null);
        assertEquals(200, stEu.statusCode());
        assertTrue(dedicatedLog.get(dedicatedLog.size() - 1).contains("GET /api/status "));
        HttpResponse<String> toolEu =
            send(
                client,
                "POST",
                base + "/api/sylph-region/eu/tool",
                null,
                "{\"tool\":\"sylph_cpu\",\"args\":{}}",
                null);
        assertEquals(200, toolEu.statusCode());
        assertFalse(dedicatedLog.get(dedicatedLog.size() - 1).contains("\"region\":"));

        // Embed proxy rewrites HTML links, forwards ?region=jp_1_0, and blocks unsafe tool POSTs.
        HttpResponse<String> embedHtml =
            send(
                client,
                "GET",
                base + "/embed/sylph-region/jp/?view=play&embed=1",
                null,
                null,
                null);
        assertEquals(200, embedHtml.statusCode());
        assertTrue(embedHtml.body().contains("'/embed/sylph-region/jp/api/play/input'"));
        assertTrue(embedHtml.body().contains("'/embed/sylph-region/jp/events?x=1'"));
        assertTrue(embedHtml.body().contains("\"/embed/sylph-region/jp/frame.png?t=1\""));
        assertTrue(sharedLog.get(sharedLog.size() - 1).contains("region=jp_1_0"));
        assertEquals(
            403,
            send(
                    client,
                    "POST",
                    base + "/embed/sylph-region/jp/api/tool",
                    null,
                    "{\"tool\":\"disallowed_tool\"}",
                    null)
                .statusCode());

        // Embedded SSE stream preserves Cache-Control: no-store and X-Accel-Buffering: no.
        HttpResponse<String> sse =
            send(client, "GET", base + "/embed/sylph-region/jp/events", null, null, null);
        assertEquals(200, sse.statusCode());
        assertEquals("no", sse.headers().firstValue("X-Accel-Buffering").orElse(""));
        assertEquals("no-store", sse.headers().firstValue("Cache-Control").orElse(""));
        assertTrue(sharedLog.get(sharedLog.size() - 1).contains("GET /events?region=jp_1_0"));

        // /api/sylph/lockstep and /api/sylph/regions proxy cleanly and reject bad POST keys.
        JsonObject lsGet =
            JsonParser.parseObject(
                send(client, "GET", base + "/api/sylph/lockstep", null, null, null).body());
        assertTrue(lsGet.getBool("ok"));
        assertTrue(lsGet.getBool("supported"));
        assertEquals(
            200,
            send(
                    client,
                    "POST",
                    base + "/api/sylph/lockstep",
                    null,
                    "{\"enabled\":true,\"members\":[\"us\",\"jp\"],\"offsets\":{\"jp\":2},\"broadcast_input\":true}",
                    null)
                .statusCode());
        assertEquals(
            400,
            send(
                    client,
                    "POST",
                    base + "/api/sylph/lockstep",
                    null,
                    "{\"unknown\":true}",
                    null)
                .statusCode());
        JsonObject srGet =
            JsonParser.parseObject(
                send(client, "GET", base + "/api/sylph/regions", null, null, null).body());
        assertTrue(srGet.getBool("ok"));

        // Older single-ROM Sylph returning 404 degrades gracefully to {ok: false, supported: false}.
        lockstepSupported.set(false);
        HttpResponse<String> ls404 =
            send(client, "GET", base + "/api/sylph/lockstep", null, null, null);
        assertEquals(200, ls404.statusCode());
        JsonObject ls404Json = JsonParser.parseObject(ls404.body());
        assertFalse(ls404Json.getBool("ok"));
        assertFalse(ls404Json.getBool("supported"));
        assertEquals(404, ls404Json.getInt("upstream_status"));

        // ResearchApi ?region= targets selected region's Sylph (shared vs dedicated).
        int beforeShared = sharedLog.size();
        HttpResponse<String> watchJp =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/research/watch?region=jp"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"space\":\"wram\",\"address\":0,\"length\":2}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString(UTF_8));
        assertEquals(200, watchJp.statusCode());
        assertTrue(sharedLog.size() > beforeShared);
        assertTrue(sharedLog.get(sharedLog.size() - 1).contains("\"region\":\"jp_1_0\""));

        int beforeDed = dedicatedLog.size();
        HttpResponse<String> watchEu =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/research/watch?region=eu"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "{\"space\":\"wram\",\"address\":0,\"length\":2}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString(UTF_8));
        assertEquals(200, watchEu.statusCode());
        assertTrue(dedicatedLog.size() > beforeDed);
      }

      // Offline Sylph degrades gracefully to {ok: false, supported: false, online: false}.
      sharedSylph.stop(0);
      try (SozoStudioServer server = new SozoStudioServer(cfg)) {
        server.start();
        HttpClient client = HttpClient.newHttpClient();
        JsonObject offline =
            JsonParser.parseObject(
                send(client, "GET", server.baseUrl() + "/api/sylph/lockstep", null, null, null)
                    .body());
        assertFalse(offline.getBool("ok"));
        assertFalse(offline.getBool("supported"));
        assertFalse(offline.getBool("online"));
      }
    } finally {
      sharedSylph.stop(0);
      dedicatedSylph.stop(0);
    }
  }

  // ------------------------------------------------------------------ 5. local-regions.json

  @Test
  public void localRegionsJsonLoadsWithCliPrecedence() throws Exception {
    Path proj = temp.newFolder("proj-local-cfg").toPath();
    Path localUs = Files.write(proj.resolve("local_us.bin"), new byte[16]);
    Path localJp = Files.write(temp.newFile("local_jp.bin").toPath(), new byte[16]);
    Path cliJp = Files.write(temp.newFile("cli_jp.bin").toPath(), new byte[16]);
    Path sozoDir = Files.createDirectories(proj.resolve(".sozo"));
    Files.writeString(
        sozoDir.resolve("local-regions.json"),
        """
        {
          "schema": "sozo-local-regions/1",
          "primary_region": "us",
          "regions": {
            "us": { "rom": "local_us.bin" },
            "jp": {
              "rom": "%s",
              "sylph_url": "http://127.0.0.1:19995",
              "sylph_region": "jp_local"
            }
          }
        }
        """
            .formatted(localJp.toString().replace("\\", "\\\\")),
        UTF_8);

    PrintStream sink = new PrintStream(new ByteArrayOutputStream(), true, UTF_8);
    // Without CLI overrides, local-regions.json populates primary and secondary bindings.
    Config fromLocal =
        SozoStudioCli.parseArgs(new String[] {"--project", proj.toString(), "--port", "0"}, sink);
    assertEquals("us", fromLocal.primaryRegion());
    assertEquals(localUs.toAbsolutePath().normalize(), fromLocal.baseRomPath());
    assertEquals(localJp.toAbsolutePath().normalize(), fromLocal.regionRomPath("jp"));
    assertTrue(fromLocal.hasDedicatedSylph("jp"));
    assertEquals("jp_local", fromLocal.effectiveSylphRegion("jp"));

    // CLI flags always take precedence (including --region-sylph-url jp=none clearing dedicated URL).
    Config overridden =
        SozoStudioCli.parseArgs(
            new String[] {
              "--project", proj.toString(),
              "--port", "0",
              "--region-rom", "jp=" + cliJp,
              "--region-sylph-url", "jp=none",
              "--region-sylph-region", "jp=jp_cli"
            },
            sink);
    assertEquals(cliJp.toAbsolutePath().normalize(), overridden.regionRomPath("jp"));
    assertFalse(overridden.hasDedicatedSylph("jp"));
    assertEquals("jp_cli", overridden.effectiveSylphRegion("jp"));
    assertEquals(localUs.toAbsolutePath().normalize(), overridden.baseRomPath());

    // Malformed local-regions.json fails cleanly.
    Files.writeString(sozoDir.resolve("local-regions.json"), "{\"bad\":1}", UTF_8);
    assertThrows(
        UsageException.class,
        () -> SozoStudioCli.parseArgs(new String[] {"--project", proj.toString()}, sink));

    // Symlinked local-regions.json is rejected.
    Path ext = Files.writeString(temp.newFile("ext.json").toPath(), "{}", UTF_8);
    Files.delete(sozoDir.resolve("local-regions.json"));
    Files.createSymbolicLink(sozoDir.resolve("local-regions.json"), ext);
    assertThrows(
        UsageException.class,
        () -> SozoStudioCli.parseArgs(new String[] {"--project", proj.toString()}, sink));
  }

  // ------------------------------------------------------------------ Helpers

  private static HttpResponse<String> send(
      HttpClient client, String method, String url, String cookie, String body, String origin)
      throws Exception {
    HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url));
    if (cookie != null) {
      rb.header("Cookie", cookie);
    }
    if (origin != null) {
      rb.header("Origin", origin);
    }
    if (body != null) {
      rb.header("Content-Type", "application/json");
      rb.method(method, HttpRequest.BodyPublishers.ofString(body, UTF_8));
    } else {
      rb.method(method, HttpRequest.BodyPublishers.noBody());
    }
    return client.send(rb.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
  }

  private static HttpServer startMockSylph(
      List<String> log, String tag, AtomicBoolean lockstepSupported, String expectedPwd)
      throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          try {
            String method = ex.getRequestMethod();
            String uri = ex.getRequestURI().toString();
            String pwd = ex.getRequestHeaders().getFirst("X-Sylph-Password");
            String body = new String(ex.getRequestBody().readAllBytes(), UTF_8);
            log.add(method + " " + uri + " pwd=" + pwd + " body=" + body);
            if (!expectedPwd.equals(pwd)) {
              reply(ex, 401, "application/json", "{\"ok\":false}");
              return;
            }
            String path = ex.getRequestURI().getPath();
            if ("/".equals(path)) {
              reply(
                  ex,
                  200,
                  "text/html; charset=utf-8",
                  "<script>fetch('/api/play/input');new EventSource('/events?x=1');img.src=\"/frame.png?t=1\";</script>");
            } else if ("/events".equals(path)) {
              reply(ex, 200, "text/event-stream; charset=utf-8", "data: ok\n\n");
            } else if ("/api/status".equals(path)) {
              reply(ex, 200, "application/json", "{\"ok\":true,\"tag\":\"" + tag + "\"}");
            } else if ("/api/lockstep".equals(path) || "/api/regions".equals(path)) {
              if (!lockstepSupported.get()) {
                reply(ex, 404, "application/json", "{\"ok\":false,\"error\":\"not found\"}");
              } else {
                reply(ex, 200, "application/json", "{\"ok\":true,\"enabled\":true,\"tag\":\"" + tag + "\"}");
              }
            } else if ("/api/tool".equals(path)) {
              JsonObject req = JsonParser.parseObject(body);
              String tool = req.getString("tool");
              if ("sylph_read".equals(tool)) {
                reply(ex, 200, "application/json", "{\"ok\":true,\"result\":{\"data\":\"1234\"}}");
              } else {
                reply(ex, 200, "application/json", "{\"ok\":true,\"result\":{\"tag\":\"" + tag + "\"}}");
              }
            } else {
              reply(ex, 404, "application/json", "{\"ok\":false}");
            }
          } finally {
            ex.close();
          }
        });
    return server;
  }

  private static void reply(HttpExchange ex, int code, String ct, String body) throws IOException {
    byte[] bytes = body.getBytes(UTF_8);
    ex.getResponseHeaders().set("Content-Type", ct);
    ex.sendResponseHeaders(code, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  private record TestStudioPlugin(StudioSession session) implements SozoStudioPlugin {
    @Override
    public String gameId() {
      return "test-multi";
    }

    @Override
    public String studioTitle() {
      return "Test Studio";
    }

    @Override
    public String subtitle() {
      return "Test";
    }

    @Override
    public String brandAccent() {
      return "#38bdf8";
    }

    @Override
    public List<StudioTabSpec> tabs() {
      return List.of();
    }

    @Override
    public List<PaletteTarget> featuredPalettes() {
      return List.of();
    }

    @Override
    public List<String> budgetNotes() {
      return List.of();
    }

    @Override
    public StudioSession createSession(Config config) {
      return session;
    }
  }
}
