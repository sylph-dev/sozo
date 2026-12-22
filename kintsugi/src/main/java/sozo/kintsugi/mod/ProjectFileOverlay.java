package sozo.kintsugi.mod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.res.ProjectFileReader;

/**
 * Copy-on-write virtual filesystem overlay backed by either a read-only lifted project directory on
 * disk or an in-memory {@link ProjectFileReader} (so applying mods during {@code pack}, {@code
 * bundle}, or live {@link sozo.kintsugi.res.ProjectStore} stacking never mutates the user's lifted
 * workspace on disk).
 */
public final class ProjectFileOverlay implements ProjectFileReader {
  private final Path baseDir;
  private final ProjectFileReader baseReader;
  private final Map<String, byte[]> overrides = new LinkedHashMap<>();

  public ProjectFileOverlay(Path baseDir) {
    this.baseDir = Objects.requireNonNull(baseDir, "baseDir").toAbsolutePath().normalize();
    this.baseReader = null;
  }

  /** Creates a purely in-memory copy-on-write overlay backed by {@code baseReader}. */
  public ProjectFileOverlay(ProjectFileReader baseReader) {
    this.baseDir = null;
    this.baseReader = Objects.requireNonNull(baseReader, "baseReader");
  }

  /** Returns the backing project directory, or {@code null} when backed by a {@link ProjectFileReader}. */
  public Path baseDir() {
    return baseDir;
  }

  @Override
  public boolean exists(String relPosixPath) throws IOException {
    validateRelativePosixPath(relPosixPath);
    if (overrides.containsKey(relPosixPath)) {
      return true;
    }
    if (baseReader != null) {
      return baseReader.exists(relPosixPath);
    }
    Path p = ProjectPaths.resolveSafe(baseDir, relPosixPath);
    if (!Files.isRegularFile(p)) {
      return false;
    }
    ProjectPaths.checkNoSymlinkEscape(baseDir, p);
    return true;
  }

  @Override
  public byte[] read(String relPosixPath) throws IOException {
    validateRelativePosixPath(relPosixPath);
    byte[] over = overrides.get(relPosixPath);
    if (over != null) {
      return over.clone();
    }
    if (baseReader != null) {
      byte[] raw = baseReader.read(relPosixPath);
      return raw.clone();
    }
    Path p = ProjectPaths.resolveSafe(baseDir, relPosixPath);
    if (!Files.isRegularFile(p)) {
      throw new IOException("Missing project file: " + relPosixPath);
    }
    ProjectPaths.checkNoSymlinkEscape(baseDir, p);
    return Files.readAllBytes(p);
  }

  public void write(String relPosixPath, byte[] bytes) {
    if (baseDir != null) {
      ProjectPaths.resolveSafe(baseDir, relPosixPath);
    } else {
      validateRelativePosixPath(relPosixPath);
    }
    overrides.put(relPosixPath, Objects.requireNonNull(bytes, "bytes").clone());
  }

  /** Returns unmodifiable map of overlaid relative paths to their modified byte arrays. */
  public Map<String, byte[]> overrides() {
    Map<String, byte[]> copy = new LinkedHashMap<>();
    for (Map.Entry<String, byte[]> e : overrides.entrySet()) {
      copy.put(e.getKey(), e.getValue().clone());
    }
    return Collections.unmodifiableMap(copy);
  }

  /** Writes all overlaid files into {@code targetDir} (for debugging or materialized staging). */
  public void writeOverridesTo(Path targetDir) throws IOException {
    for (Map.Entry<String, byte[]> e : overrides.entrySet()) {
      Path dst = ProjectPaths.resolveSafe(targetDir, e.getKey());
      Path parent = dst.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.write(dst, e.getValue());
    }
  }

  private static void validateRelativePosixPath(String relPosixPath) {
    Objects.requireNonNull(relPosixPath, "relPosixPath");
    if (relPosixPath.isEmpty()
        || relPosixPath.startsWith("/")
        || relPosixPath.endsWith("/")
        || relPosixPath.indexOf('\\') >= 0
        || relPosixPath.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Unsafe relative project path: " + relPosixPath);
    }
    String[] parts = relPosixPath.split("/", -1);
    for (int i = 0; i < parts.length; i++) {
      String part = parts[i];
      if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
        throw new IllegalArgumentException("Unsafe path segment in: " + relPosixPath);
      }
    }
  }
}
