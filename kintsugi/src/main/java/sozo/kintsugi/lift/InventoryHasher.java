package sozo.kintsugi.lift;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.ProjectPaths;

/**
 * Computes deterministic {@code file_inventory_sha256} over all lifted project files excluding
 * {@code manifest.json} and {@code .kintsugi/raw.pack} (so {@code lift} and {@code lift
 * --no-raw-cache} produce identical inventory digests).
 */
public final class InventoryHasher {
  private InventoryHasher() {}

  /** Computes the inventory SHA-256 directly from an in-memory map of relative path to SHA-256 hex. */
  public static String hashEntries(Map<String, Entry> pathToEntry) {
    List<String> keys = new ArrayList<>(pathToEntry.keySet());
    keys.sort(
        new Comparator<String>() {
          @Override
          public int compare(String a, String b) {
            return Hashes.compareUtf8Unsigned(a, b);
          }
        });
    MessageDigest md = Hashes.newSha256();
    for (String path : keys) {
      if (isExcluded(path)) {
        continue;
      }
      Entry e = pathToEntry.get(path);
      byte[] pb = path.getBytes(StandardCharsets.UTF_8);
      updateU32Le(md, pb.length);
      md.update(pb);
      updateU64Le(md, e.length());
      md.update(e.sha256Hex().getBytes(StandardCharsets.US_ASCII));
    }
    return Hashes.toHexLower(md.digest());
  }

  /** Walks {@code projectDir} on disk (rejecting symlinks) and computes the inventory SHA-256. */
  public static String hashDirectory(Path projectDir) throws IOException {
    Path normRoot = projectDir.toAbsolutePath().normalize();
    List<String> relPaths = new ArrayList<>();
    walk(normRoot, normRoot, relPaths);
    relPaths.sort(
        new Comparator<String>() {
          @Override
          public int compare(String a, String b) {
            return Hashes.compareUtf8Unsigned(a, b);
          }
        });
    MessageDigest md = Hashes.newSha256();
    for (String rel : relPaths) {
      Path file = normRoot.resolve(rel);
      byte[] data = Files.readAllBytes(file);
      byte[] pb = rel.getBytes(StandardCharsets.UTF_8);
      updateU32Le(md, pb.length);
      md.update(pb);
      updateU64Le(md, data.length);
      md.update(Hashes.sha256Hex(data).getBytes(StandardCharsets.US_ASCII));
    }
    return Hashes.toHexLower(md.digest());
  }

  public static boolean isExcluded(String relPosixPath) {
    return ProjectPaths.MANIFEST.equals(relPosixPath)
        || ProjectPaths.RAW_PACK.equals(relPosixPath)
        || relPosixPath.startsWith(ProjectPaths.RAW_PACK_DIR + "/");
  }

  public record Entry(long length, String sha256Hex) {}

  private static void walk(Path root, Path current, List<String> out) throws IOException {
    List<Path> children = new ArrayList<>();
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(current)) {
      for (Path p : ds) {
        children.add(p);
      }
    }
    Collections.sort(children);
    for (Path p : children) {
      if (Files.isSymbolicLink(p)) {
        throw new IOException("Symbolic links are forbidden inside project: " + p);
      }
      String rel = root.relativize(p).toString().replace('\\', '/');
      if (Files.isDirectory(p)) {
        if (!ProjectPaths.RAW_PACK_DIR.equals(rel)) {
          walk(root, p, out);
        }
      } else if (Files.isRegularFile(p)) {
        if (!isExcluded(rel)) {
          out.add(rel);
        }
      }
    }
  }

  private static void updateU32Le(MessageDigest md, int v) {
    md.update((byte) (v & 0xFF));
    md.update((byte) ((v >>> 8) & 0xFF));
    md.update((byte) ((v >>> 16) & 0xFF));
    md.update((byte) ((v >>> 24) & 0xFF));
  }

  private static void updateU64Le(MessageDigest md, long v) {
    for (int i = 0; i < 8; i++) {
      md.update((byte) ((v >>> (i * 8)) & 0xFF));
    }
  }
}
