package sozo.kintsugi.ir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Standard relative paths and safe path-resolution helpers for a lifted Kintsugi project. */
public final class ProjectPaths {
  public static final String MANIFEST = "manifest.json";
  public static final String PROVENANCE = "provenance.json";
  public static final String SYMBOLS = "symbols.json";
  public static final String RELOCATIONS = "relocations.json";
  public static final String LOCALIZATION = "localization.json";
  public static final String RAW_PACK_DIR = ".kintsugi";
  public static final String RAW_PACK = ".kintsugi/raw.pack";
  public static final String OPAQUE_DIR = "opaque";

  private ProjectPaths() {}

  /**
   * Resolves a POSIX-style relative path inside {@code projectRoot}, rejecting absolute paths,
   * backslashes, {@code ..} traversal, and symlinks escaping {@code projectRoot}.
   */
  public static Path resolveSafe(Path projectRoot, String relPosixPath) {
    Objects.requireNonNull(projectRoot, "projectRoot");
    Objects.requireNonNull(relPosixPath, "relPosixPath");
    if (relPosixPath.isEmpty()
        || relPosixPath.startsWith("/")
        || relPosixPath.endsWith("/")
        || relPosixPath.indexOf('\\') >= 0
        || relPosixPath.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Unsafe relative project path: " + relPosixPath);
    }
    String[] parts = relPosixPath.split("/", -1);
    for (String part : parts) {
      if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
        throw new IllegalArgumentException("Unsafe path segment in: " + relPosixPath);
      }
    }
    Path normRoot = projectRoot.toAbsolutePath().normalize();
    Path resolved = normRoot.resolve(relPosixPath).normalize();
    if (!resolved.startsWith(normRoot) || resolved.equals(normRoot)) {
      throw new IllegalArgumentException("Path escapes project root: " + relPosixPath);
    }
    return resolved;
  }

  /** Rejects symbolic links along any segment between {@code projectRoot} and {@code target}. */
  public static void checkNoSymlinkEscape(Path projectRoot, Path target) throws IOException {
    Path normRoot = projectRoot.toAbsolutePath().normalize();
    Path normTarget = target.toAbsolutePath().normalize();
    if (!normTarget.startsWith(normRoot)) {
      throw new IOException("Path escapes project root: " + target);
    }
    Path cur = normRoot;
    for (Path segment : normRoot.relativize(normTarget)) {
      cur = cur.resolve(segment);
      if (Files.isSymbolicLink(cur)) {
        throw new IOException("Symbolic links are forbidden inside project: " + cur);
      }
    }
  }

  /** Reads all bytes from {@code in} into a byte array (avoids API 33+ {@code readAllBytes}). */
  public static byte[] readStream(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
    byte[] buf = new byte[8192];
    int n;
    while ((n = in.read(buf)) != -1) {
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }
}
