package sozo.kintsugi.mod;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.mod.ModManifest.PatchEntry;
import sozo.kintsugi.mod.ModManifest.PatchKind;
import sozo.kintsugi.rom.MapMode;

/** Unit tests covering {@link ModLoader}, {@link JsonPatcher}, {@link ModResolver}, and {@link ModApplier}. */
public final class ModPipelineTest {
  private static final String BASE_SHA = Hashes.sha256Hex("synthetic-base-rom");
  private static final String INV_SHA = Hashes.sha256Hex("synthetic-inv");
  private static final String SIG_SHA = Hashes.sha256Hex("synthetic-sig");

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void manifestJsonRoundTripAndUserFields() {
    ModManifest mm =
        new ModManifest(
            ModManifest.SCHEMA_V0,
            "example.rebalance",
            "1.2.0",
            "test-ns",
            BASE_SHA,
            Arrays.asList(ModManifest.TARGET_ROM, ModManifest.TARGET_ANDROID),
            Collections.singletonList("ext.custom"),
            Collections.singletonList("example.base"),
            Collections.singletonList(
                new PatchEntry(PatchKind.RECORD_PATCH, "tables/stats.json", "patches/stats.json")),
            JsonObject.builder().put("user_author", "alice").build());
    JsonObject json = ModManifestJson.toJson(mm);
    ModManifest parsed = ModManifestJson.fromJson(JsonParser.parseObject(JsonCanonical.formatBytes(json)));
    assertEquals(mm, parsed);
    assertEquals("alice", parsed.userFields().getString("user_author"));
  }

  @Test
  public void loaderZipAndDirectoryProduceIdenticalHash() throws Exception {
    ModManifest mm = simpleManifest("example.m1", Collections.emptyList(), Collections.emptyList());
    Map<String, byte[]> files = new LinkedHashMap<>();
    files.put("mod.json", JsonCanonical.formatBytes(ModManifestJson.toJson(mm)));
    files.put("patches/a.json", "{\"x\":1}\n".getBytes(StandardCharsets.UTF_8));
    files.put("scripts/fix.kasm", "proc foo {\n  nop\n}\n".getBytes(StandardCharsets.UTF_8));

    Path dir = writeModDir("m1-dir", files);
    Path zip = writeModZip("m1.kintsugimod", files);

    ModPackage fromDir = ModLoader.load(dir);
    ModPackage fromZip = ModLoader.load(zip);
    assertEquals(fromDir.manifest(), fromZip.manifest());
    assertEquals(fromDir.contentSha256(), fromZip.contentSha256());
    assertEquals(Arrays.asList("mod.json", "patches/a.json", "scripts/fix.kasm"), fromZip.filePaths());
  }

  @Test
  public void loaderRejectsTraversalSymlinkDuplicateBannedExtMagicAndR6Content() throws Exception {
    byte[] manifestBytes =
        JsonCanonical.formatBytes(
            ModManifestJson.toJson(
                simpleManifest("example.bad", Collections.emptyList(), Collections.emptyList())));

    // Path traversal in ZIP
    Path traversalZip = tmp.newFile("traversal.zip").toPath();
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(traversalZip))) {
      putZipEntry(zos, "mod.json", manifestBytes);
      putZipEntry(zos, "../evil.json", "{}".getBytes(StandardCharsets.UTF_8));
    }
    expectModFailure(() -> loadUnchecked(traversalZip), "path traversal");

    // Duplicate ZIP entry
    Path dupZip = tmp.newFile("dup.zip").toPath();
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(dupZip))) {
      putZipEntry(zos, "mod.json", manifestBytes);
      putZipEntry(zos, "a.json", "{}".getBytes(StandardCharsets.UTF_8));
      try {
        putZipEntry(zos, "a.json", "{}".getBytes(StandardCharsets.UTF_8));
      } catch (java.util.zip.ZipException ok) {
        // JDK ZipOutputStream itself forbids duplicates; craft raw ZIP bytes with two entries below.
      }
    }
    Path rawDupZip = tmp.newFile("raw-dup.zip").toPath();
    Files.write(rawDupZip, craftDuplicateZip(manifestBytes));
    expectModFailure(() -> loadUnchecked(rawDupZip), "duplicate zip entry");

    // Symlink inside directory mod
    Path symDir = tmp.newFolder("sym-mod").toPath();
    Files.write(symDir.resolve("mod.json"), manifestBytes);
    Path outside = tmp.newFile("outside.txt").toPath();
    Files.write(outside, "secret".getBytes(StandardCharsets.UTF_8));
    Files.createSymbolicLink(symDir.resolve("link.json"), outside);
    expectModFailure(() -> loadUnchecked(symDir), "symlink");

    // Banned extensions
    for (String ext : new String[] {"ips", "sfc", "smc", "dex", "zip", "exe"}) {
      Map<String, byte[]> files = new LinkedHashMap<>();
      files.put("mod.json", manifestBytes);
      files.put("payload." + ext, "harmless".getBytes(StandardCharsets.UTF_8));
      Path z = writeModZip("bad-" + ext + ".zip", files);
      expectModFailure(() -> loadUnchecked(z), "banned ext ." + ext);
    }

    // Banned binary magic (ELF, DEX, PK, CAFEBABE, MZ)
    byte[][] magics =
        new byte[][] {
          new byte[] {0x7F, 'E', 'L', 'F', 0},
          new byte[] {'d', 'e', 'x', '\n', 0},
          new byte[] {'P', 'K', 0x03, 0x04, 0},
          new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE},
          new byte[] {'M', 'Z', 0x00, 0x01}
        };
    for (int i = 0; i < magics.length; i++) {
      Map<String, byte[]> files = new LinkedHashMap<>();
      files.put("mod.json", manifestBytes);
      files.put("blob.dat", magics[i]);
      Path z = writeModZip("magic-" + i + ".zip", files);
      expectModFailure(() -> loadUnchecked(z), "banned magic #" + i);
    }

    // R6 ContentPolicy: banned 32-byte 4bpp tile SHA-256
    byte[] tile = new byte[32];
    new Random(42L).nextBytes(tile);
    String tileSha = Hashes.sha256Hex(tile);
    ModLoader.ContentPolicy tilePolicy =
        new ModLoader.ContentPolicy(Collections.singleton(tileSha), null);
    Map<String, byte[]> tileFiles = new LinkedHashMap<>();
    tileFiles.put("mod.json", manifestBytes);
    tileFiles.put("gfx/hero.chr", tile);
    Path tileZip = writeModZip("r6-tile.zip", tileFiles);
    expectModFailure(
        () -> {
          try {
            ModLoader.load(tileZip, tilePolicy);
          } catch (IOException e) {
            throw new AssertionError(e);
          }
        },
        "banned tile SHA-256");

    // R6 ContentPolicy: banned 64-byte ROM slice
    byte[] fakeRom = new byte[512];
    new Random(77L).nextBytes(fakeRom);
    ModLoader.ContentPolicy romPolicy = new ModLoader.ContentPolicy(null, fakeRom);
    byte[] embedded = new byte[80];
    System.arraycopy(fakeRom, 128, embedded, 7, 64);
    Map<String, byte[]> romFiles = new LinkedHashMap<>();
    romFiles.put("mod.json", manifestBytes);
    romFiles.put("data/stolen.dat", embedded);
    Path romZip = writeModZip("r6-slice.zip", romFiles);
    expectModFailure(
        () -> {
          try {
            ModLoader.load(romZip, romPolicy);
          } catch (IOException e) {
            throw new AssertionError(e);
          }
        },
        "banned 64-byte ROM slice");

    // Trivial 64-byte zero slice is allowed
    Map<String, byte[]> cleanFiles = new LinkedHashMap<>();
    cleanFiles.put("mod.json", manifestBytes);
    cleanFiles.put("data/zeros.dat", new byte[64]);
    Path cleanZip = writeModZip("r6-ok.zip", cleanFiles);
    assertNotNull(ModLoader.load(cleanZip, romPolicy));
  }

  @Test
  public void rfc6902AllSixOpsAndPointerEscapes() {
    JsonObject doc =
        JsonParser.parseObject(
            "{\"a~b\":1,\"c/d\":[10,20],\"obj\":{\"k\":\"v\"},\"keep\":true}");
    JsonArray ops =
        JsonParser.parse(
            "["
                + "{\"op\":\"test\",\"path\":\"/a~0b\",\"value\":1},"
                + "{\"op\":\"replace\",\"path\":\"/a~0b\",\"value\":2},"
                + "{\"op\":\"add\",\"path\":\"/c~1d/1\",\"value\":15},"
                + "{\"op\":\"add\",\"path\":\"/c~1d/-\",\"value\":30},"
                + "{\"op\":\"copy\",\"from\":\"/obj/k\",\"path\":\"/copied\"},"
                + "{\"op\":\"move\",\"from\":\"/obj/k\",\"path\":\"/moved\"},"
                + "{\"op\":\"remove\",\"path\":\"/keep\"}"
                + "]").asArray();
    JsonPatcher.ApplyResult res = JsonPatcher.applyRfc6902(doc, ops);
    JsonObject out = res.value().asObject();
    assertEquals(2L, out.getLong("a~b"));
    assertEquals(4, out.getArray("c/d").size());
    assertEquals(15L, out.getArray("c/d").get(1).asLong());
    assertEquals(30L, out.getArray("c/d").get(3).asLong());
    assertEquals("v", out.getString("copied"));
    assertEquals("v", out.getString("moved"));
    assertFalse(out.getObject("obj").containsKey("k"));
    assertFalse(out.containsKey("keep"));
    // Original doc remains immutable
    assertEquals(1L, doc.getLong("a~b"));
    assertTrue(res.touchedPointers().contains("/a~0b"));

    // Failed test op throws
    JsonArray badTest =
        JsonParser.parse("[{\"op\":\"test\",\"path\":\"/a~0b\",\"value\":999}]").asArray();
    expectModFailure(() -> JsonPatcher.applyRfc6902(doc, badTest), "failed test op");
  }

  @Test
  public void rfc7396MergeAndRecordPatch() {
    JsonObject doc =
        JsonParser.parseObject(
            "{\"str_1\":\"old\",\"drop\":\"bye\",\"arr\":[1,2,3],\"nested\":{\"a\":1,\"b\":2}}");
    JsonObject merge =
        JsonParser.parseObject(
            "{\"str_1\":\"new\",\"drop\":null,\"arr\":[9],\"nested\":{\"b\":20}}");
    JsonPatcher.ApplyResult res = JsonPatcher.applyRfc7396(doc, merge);
    JsonObject out = res.value().asObject();
    assertEquals("new", out.getString("str_1"));
    assertFalse(out.containsKey("drop"));
    assertEquals(1, out.getArray("arr").size());
    assertEquals(1L, out.getObject("nested").getLong("a"));
    assertEquals(20L, out.getObject("nested").getLong("b"));
    assertFalse("Expected array-replace warning", res.warnings().isEmpty());

    JsonObject table =
        JsonParser.parseObject(
            "{\"slime\":{\"hp\":10,\"atk\":2},\"bat\":{\"hp\":5,\"atk\":1}}");
    JsonObject rp1 = JsonParser.parseObject("{\"patch\":\"slime\",\"set\":{\"hp\":99}}");
    JsonPatcher.ApplyResult r1 = JsonPatcher.applyRecordPatch(table, rp1);
    assertEquals(99L, r1.value().asObject().getObject("slime").getLong("hp"));
    assertEquals(2L, r1.value().asObject().getObject("slime").getLong("atk"));
    assertTrue(r1.touchedPointers().contains("/slime/hp"));

    JsonObject rp2 =
        JsonParser.parseObject("{\"entries\":{\"bat\":{\"atk\":7},\"slime\":{\"atk\":4}}}");
    JsonPatcher.ApplyResult r2 = JsonPatcher.applyRecordPatch(r1.value().asObject(), rp2);
    assertEquals(7L, r2.value().asObject().getObject("bat").getLong("atk"));
    assertEquals(4L, r2.value().asObject().getObject("slime").getLong("atk"));
  }

  @Test
  public void applierKasmOverrideReplaceAppendAndConflictDetection() throws Exception {
    Path project = createProjectDir();
    String baseKasm =
        "; header\n"
            + "entity hero_init {\n"
            + "  cop #$01\n"
            + "}\n"
            + "\n"
            + "proc\thelper {\n"
            + "  rtl\n"
            + "}\n";
    Files.createDirectories(project.resolve("scripts"));
    Files.write(project.resolve("scripts/bank_80.kasm"), baseKasm.getBytes(StandardCharsets.UTF_8));
    Files.write(
        project.resolve("tables.json"),
        "{\"slime\":{\"hp\":10,\"atk\":2}}\n".getBytes(StandardCharsets.UTF_8));

    // Two unordered mods touching the same record field -> ModConflict
    ModPackage mA =
        inMemoryMod(
            simpleManifest(
                "mod.a",
                Collections.emptyList(),
                Collections.singletonList(
                    new PatchEntry(PatchKind.RECORD_PATCH, "tables.json", "p.json"))),
            Collections.singletonMap(
                "p.json", "{\"patch\":\"slime\",\"set\":{\"hp\":20}}".getBytes(StandardCharsets.UTF_8)));
    ModPackage mB =
        inMemoryMod(
            simpleManifest(
                "mod.b",
                Collections.emptyList(),
                Collections.singletonList(
                    new PatchEntry(PatchKind.RECORD_PATCH, "tables.json", "p.json"))),
            Collections.singletonMap(
                "p.json", "{\"patch\":\"slime\",\"set\":{\"hp\":30}}".getBytes(StandardCharsets.UTF_8)));
    try {
      ModApplier.apply(project, Arrays.asList(mA, mB), ModManifest.TARGET_ROM, Collections.emptySet());
      fail("Expected ModException with conflict");
    } catch (ModException ex) {
      assertFalse(ex.conflicts().isEmpty());
      assertEquals("/slime/hp", ex.conflicts().get(0).keyOrPointer());
    }

    // Ordered via load_after -> mod.b wins cleanly; plus kasm replace (including tab header) & append & replace_file
    ModPackage mBOrdered =
        inMemoryMod(
            simpleManifest(
                "mod.b",
                Collections.singletonList("mod.a"),
                Arrays.asList(
                    new PatchEntry(PatchKind.RECORD_PATCH, "tables.json", "p.json"),
                    new PatchEntry(PatchKind.KASM_OVERRIDE, "scripts/bank_80.kasm", "ov.kasm"),
                    new PatchEntry(PatchKind.REPLACE_FILE, "custom.txt", "custom.txt"))),
            mapOf(
                "p.json",
                "{\"patch\":\"slime\",\"set\":{\"hp\":30}}".getBytes(StandardCharsets.UTF_8),
                "ov.kasm",
                ("proc helper {\n  nop\n  rtl\n}\n\nproc added {\n  rts\n}\n")
                    .getBytes(StandardCharsets.UTF_8),
                "custom.txt",
                "replaced!".getBytes(StandardCharsets.UTF_8)));

    ModApplier.ApplySummary summary =
        ModApplier.apply(
            project, Arrays.asList(mBOrdered, mA), ModManifest.TARGET_ROM, Collections.emptySet());
    assertEquals("mod.a", summary.resolved().ordered().get(0).manifest().id());
    assertEquals("mod.b", summary.resolved().ordered().get(1).manifest().id());
    assertTrue(summary.resolved().isOrderedBefore("mod.a", "mod.b"));

    JsonObject patchedTables = JsonParser.parseObject(summary.overlay().read("tables.json"));
    assertEquals(30L, patchedTables.getObject("slime").getLong("hp"));
    String patchedKasm =
        new String(summary.overlay().read("scripts/bank_80.kasm"), StandardCharsets.UTF_8);
    assertTrue(patchedKasm.contains("entity hero_init"));
    assertTrue(patchedKasm.contains("nop"));
    assertTrue(patchedKasm.contains("proc added"));
    assertArrayEquals(
        "replaced!".getBytes(StandardCharsets.UTF_8), summary.overlay().read("custom.txt"));

    // Base project directory must NOT be mutated
    assertFalse(Files.exists(project.resolve("custom.txt")));
    assertEquals(
        10L,
        JsonParser.parseObject(Files.readAllBytes(project.resolve("tables.json")))
            .getObject("slime")
            .getLong("hp"));
  }

  @Test
  public void resolverValidatesMetadataTargetsExtensionsCyclesAndCoreProtection() throws Exception {
    Path project = createProjectDir();
    Manifest manifest =
        IrJson.manifestFromJson(
            JsonParser.parseObject(Files.readAllBytes(project.resolve(ProjectPaths.MANIFEST))));

    // Wrong namespace
    ModPackage badNs =
        inMemoryMod(
            new ModManifest(
                ModManifest.SCHEMA_V0,
                "m.ns",
                "1.0",
                "other-ns",
                BASE_SHA,
                Collections.singletonList("rom"),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                JsonObject.empty()),
            Collections.emptyMap());
    expectModFailure(
        () -> ModResolver.resolve(Collections.singletonList(badNs), manifest, "rom", Collections.emptySet()),
        "wrong namespace");

    // Wrong base ROM SHA-256
    ModPackage badSha =
        inMemoryMod(
            new ModManifest(
                ModManifest.SCHEMA_V0,
                "m.sha",
                "1.0",
                "test-ns",
                Hashes.sha256Hex("wrong"),
                Collections.singletonList("rom"),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                JsonObject.empty()),
            Collections.emptyMap());
    expectModFailure(
        () -> ModResolver.resolve(Collections.singletonList(badSha), manifest, "rom", Collections.emptySet()),
        "wrong base sha");

    // Unsupported target
    ModPackage androidOnly =
        inMemoryMod(
            new ModManifest(
                ModManifest.SCHEMA_V0,
                "m.and",
                "1.0",
                "test-ns",
                BASE_SHA,
                Collections.singletonList("android"),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                JsonObject.empty()),
            Collections.emptyMap());
    expectModFailure(
        () ->
            ModResolver.resolve(
                Collections.singletonList(androidOnly), manifest, "rom", Collections.emptySet()),
        "unsupported target");

    // Missing required extension
    ModPackage needsExt =
        inMemoryMod(
            new ModManifest(
                ModManifest.SCHEMA_V0,
                "m.ext",
                "1.0",
                "test-ns",
                BASE_SHA,
                Collections.singletonList("rom"),
                Collections.singletonList("ext.needed"),
                Collections.emptyList(),
                Collections.emptyList(),
                JsonObject.empty()),
            Collections.emptyMap());
    expectModFailure(
        () ->
            ModResolver.resolve(
                Collections.singletonList(needsExt), manifest, "rom", Collections.emptySet()),
        "missing extension");
    assertNotNull(
        ModResolver.resolve(
            Collections.singletonList(needsExt),
            manifest,
            "rom",
            Collections.singleton("ext.needed")));

    // Cycle detection
    ModPackage c1 =
        inMemoryMod(
            simpleManifest("c1", Collections.singletonList("c2"), Collections.emptyList()),
            Collections.emptyMap());
    ModPackage c2 =
        inMemoryMod(
            simpleManifest("c2", Collections.singletonList("c1"), Collections.emptyList()),
            Collections.emptyMap());
    expectModFailure(
        () -> ModResolver.resolve(Arrays.asList(c1, c2), manifest, "rom", Collections.emptySet()),
        "cycle");

    // Directly patching core IR metadata files is forbidden
    for (String forbidden :
        new String[] {
          ProjectPaths.MANIFEST,
          ProjectPaths.PROVENANCE,
          ProjectPaths.SYMBOLS,
          ProjectPaths.RELOCATIONS
        }) {
      ModPackage badCore =
          inMemoryMod(
              simpleManifest(
                  "m.core",
                  Collections.emptyList(),
                  Collections.singletonList(
                      new PatchEntry(PatchKind.REPLACE_FILE, forbidden, "x.json"))),
              Collections.singletonMap("x.json", "{}".getBytes(StandardCharsets.UTF_8)));
      expectModFailure(
          () -> {
            try {
              ModApplier.apply(
                  project, Collections.singletonList(badCore), "rom", Collections.emptySet());
            } catch (IOException e) {
              throw new AssertionError(e);
            }
          },
          "forbidden core target " + forbidden);
    }
  }

  private Path createProjectDir() throws IOException {
    Path dir = tmp.newFolder("project").toPath();
    Manifest m =
        new Manifest(
            Manifest.FORMAT_V0,
            Manifest.SCHEMA_VERSION_V0,
            "0.1.0",
            "test-ns",
            "1.0",
            BASE_SHA,
            0x10000,
            MapMode.HIROM,
            true,
            false,
            false,
            Collections.emptyList(),
            Collections.emptyList(),
            JsonObject.empty(),
            null,
            INV_SHA,
            SIG_SHA,
            JsonObject.empty());
    JsonCanonical.write(dir.resolve(ProjectPaths.MANIFEST), IrJson.toJson(m));
    return dir;
  }

  private static ModManifest simpleManifest(
      String id, java.util.List<String> loadAfter, java.util.List<PatchEntry> patches) {
    return new ModManifest(
        ModManifest.SCHEMA_V0,
        id,
        "1.0.0",
        "test-ns",
        BASE_SHA,
        Collections.singletonList(ModManifest.TARGET_ROM),
        Collections.emptyList(),
        loadAfter,
        patches,
        JsonObject.empty());
  }

  private static ModPackage inMemoryMod(ModManifest mm, Map<String, byte[]> files) {
    return new ModPackage(mm, files);
  }

  private Path writeModDir(String name, Map<String, byte[]> files) throws IOException {
    Path dir = tmp.newFolder(name).toPath();
    for (Map.Entry<String, byte[]> e : files.entrySet()) {
      Path p = dir.resolve(e.getKey());
      Files.createDirectories(p.getParent());
      Files.write(p, e.getValue());
    }
    return dir;
  }

  private Path writeModZip(String name, Map<String, byte[]> files) throws IOException {
    Path zip = tmp.newFile(name).toPath();
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
      for (Map.Entry<String, byte[]> e : files.entrySet()) {
        putZipEntry(zos, e.getKey(), e.getValue());
      }
    }
    return zip;
  }

  private static void putZipEntry(ZipOutputStream zos, String name, byte[] data)
      throws IOException {
    ZipEntry ze = new ZipEntry(name);
    ze.setTime(0L);
    zos.putNextEntry(ze);
    zos.write(data);
    zos.closeEntry();
  }

  /** Builds a minimal valid STORED ZIP containing two entries named {@code dup.json}. */
  private static byte[] craftDuplicateZip(byte[] manifestBytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream cd = new ByteArrayOutputStream();
    String[] names = new String[] {"mod.json", "dup.json", "dup.json"};
    byte[][] payloads =
        new byte[][] {
          manifestBytes,
          "{}".getBytes(StandardCharsets.UTF_8),
          "{}".getBytes(StandardCharsets.UTF_8)
        };
    for (int i = 0; i < names.length; i++) {
      byte[] nb = names[i].getBytes(StandardCharsets.UTF_8);
      byte[] pb = payloads[i];
      int crc = Hashes.crc32(pb);
      int localOff = out.size();
      writeLe32(out, 0x04034B50);
      writeLe16(out, 20);
      writeLe16(out, 0);
      writeLe16(out, 0);
      writeLe16(out, 0);
      writeLe16(out, 0);
      writeLe32(out, crc);
      writeLe32(out, pb.length);
      writeLe32(out, pb.length);
      writeLe16(out, nb.length);
      writeLe16(out, 0);
      out.write(nb);
      out.write(pb);

      writeLe32(cd, 0x02014B50);
      writeLe16(cd, 20);
      writeLe16(cd, 20);
      writeLe16(cd, 0);
      writeLe16(cd, 0);
      writeLe16(cd, 0);
      writeLe16(cd, 0);
      writeLe32(cd, crc);
      writeLe32(cd, pb.length);
      writeLe32(cd, pb.length);
      writeLe16(cd, nb.length);
      writeLe16(cd, 0);
      writeLe16(cd, 0);
      writeLe16(cd, 0);
      writeLe16(cd, 0);
      writeLe32(cd, 0);
      writeLe32(cd, localOff);
      cd.write(nb);
    }
    int cdOff = out.size();
    byte[] cdBytes = cd.toByteArray();
    out.write(cdBytes);
    writeLe32(out, 0x06054B50);
    writeLe16(out, 0);
    writeLe16(out, 0);
    writeLe16(out, names.length);
    writeLe16(out, names.length);
    writeLe32(out, cdBytes.length);
    writeLe32(out, cdOff);
    writeLe16(out, 0);
    return out.toByteArray();
  }

  private static void writeLe16(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
  }

  private static void writeLe32(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
    out.write((v >>> 16) & 0xFF);
    out.write((v >>> 24) & 0xFF);
  }

  private static Map<String, byte[]> mapOf(
      String k1, byte[] v1, String k2, byte[] v2, String k3, byte[] v3) {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put(k1, v1);
    m.put(k2, v2);
    m.put(k3, v3);
    return m;
  }

  private static void loadUnchecked(Path p) {
    try {
      ModLoader.load(p);
    } catch (IOException e) {
      throw new ModException("io", e);
    }
  }

  private static void expectModFailure(Runnable r, String label) {
    try {
      r.run();
      fail("Expected ModException for " + label);
    } catch (ModException expected) {
      // expected
    }
  }
}
