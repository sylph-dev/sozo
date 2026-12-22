package sozo.kintsugi.ir;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class RawPackStoreAndIrTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void writesAndReadsDeterministicallyRegardlessOfInputOrder() throws IOException {
    Map<String, byte[]> a = new LinkedHashMap<>();
    a.put("zeta.item", new byte[] {1, 2, 3, 4});
    a.put("alpha.item", new byte[0]);
    a.put("mid.item", "synthetic-payload".getBytes(StandardCharsets.UTF_8));

    Map<String, byte[]> b = new LinkedHashMap<>();
    b.put("mid.item", "synthetic-payload".getBytes(StandardCharsets.UTF_8));
    b.put("alpha.item", new byte[0]);
    b.put("zeta.item", new byte[] {1, 2, 3, 4});

    Path p1 = tmp.getRoot().toPath().resolve("sub/raw1.pack");
    Path p2 = tmp.getRoot().toPath().resolve("sub/raw2.pack");
    RawPackStore.write(p1, a);
    RawPackStore.write(p2, b);
    assertArrayEquals(Files.readAllBytes(p1), Files.readAllBytes(p2));

    try (RawPackStore store = RawPackStore.open(p1)) {
      assertEquals(3, store.size());
      assertTrue(store.contains("alpha.item"));
      assertFalse(store.contains("missing"));
      assertArrayEquals(new byte[0], store.read("alpha.item"));
      assertArrayEquals(new byte[] {1, 2, 3, 4}, store.read("zeta.item"));
      assertArrayEquals(
          "synthetic-payload".getBytes(StandardCharsets.UTF_8), store.read("mid.item"));
      assertThrows(IOException.class, () -> store.read("missing"));
    }
  }

  @Test
  public void detectsCorruptedRawPack() throws IOException {
    Path p = tmp.getRoot().toPath().resolve("raw.pack");
    Map<String, byte[]> blobs = new LinkedHashMap<>();
    blobs.put("k", new byte[] {0x11, 0x22, 0x33});
    RawPackStore.write(p, blobs);

    byte[] bytes = Files.readAllBytes(p);
    bytes[bytes.length - 1] ^= 0x01;
    Files.write(p, bytes);

    assertThrows(IOException.class, () -> RawPackStore.open(p));
  }

  @Test
  public void roundTripsEmptyRawPack() throws IOException {
    Path p = tmp.getRoot().toPath().resolve("empty.pack");
    RawPackStore.write(p, new LinkedHashMap<>());
    try (RawPackStore store = RawPackStore.open(p)) {
      assertEquals(0, store.size());
    }
  }

  @Test
  public void slicesMultiSpanBytes() {
    byte[] rom = new byte[] {10, 20, 30, 40, 50, 60};
    byte[] sliced =
        RawPackStore.sliceFromBytes(
            rom, Arrays.asList(new Span(1, 2, "$c0:0001"), new Span(4, 2, "$c0:0004")));
    assertArrayEquals(new byte[] {20, 30, 50, 60}, sliced);
  }

  @Test
  public void busViewAndHexConversions() {
    assertEquals(0x808000, BusView.FAST_HI.toSnes24(0x008000));
    assertEquals(0x008000, BusView.FAST_HI.toFileOffset(0x808000));
    assertEquals("$84:f000", BusView.FAST_HI.formatBusAddr(0x04F000));
    assertEquals(0xC57F00, BusView.HIROM_FULL.toSnes24(0x057F00));
    assertEquals(0x057F00, BusView.HIROM_FULL.toFileOffset(0xC57F00));
    assertEquals(0x408000, BusView.EX_SLOW.toSnes24(0x408000));
    assertEquals(0x808000, BusView.LOROM_FAST.toSnes24(0x000000));
    assertEquals(0x818123, BusView.LOROM_FAST.toSnes24(0x008123));
    assertEquals(0x008123, BusView.LOROM_FAST.toFileOffset(0x818123));
    assertThrows(IllegalArgumentException.class, () -> BusView.FAST_HI.toSnes24(0x007FFF));
    assertThrows(IllegalArgumentException.class, () -> BusView.HIROM_FULL.toSnes24(0x400000));

    assertEquals("0x0dafff", HexUtil.formatOffset(0x0DAFFF));
    assertEquals(0x0DAFFF, HexUtil.parseHexInt("0x0dafff"));
    assertEquals(0x84F000, HexUtil.parseBusAddr("$84:f000"));
    assertEquals(12, RelocKind.values().length);
  }

  @Test
  public void rejectsUnsafeProjectPaths() {
    Path root = tmp.getRoot().toPath();
    assertThrows(IllegalArgumentException.class, () -> ProjectPaths.resolveSafe(root, "../evil"));
    assertThrows(IllegalArgumentException.class, () -> ProjectPaths.resolveSafe(root, "/abs"));
    assertThrows(IllegalArgumentException.class, () -> ProjectPaths.resolveSafe(root, "a\\b"));
    assertThrows(IllegalArgumentException.class, () -> ProjectPaths.resolveSafe(root, "a/../b"));
    assertThrows(IllegalArgumentException.class, () -> ProjectPaths.resolveSafe(root, ""));
    assertEquals(
        root.toAbsolutePath().normalize().resolve("opaque/code.008000.bin"),
        ProjectPaths.resolveSafe(root, "opaque/code.008000.bin"));
  }
}
