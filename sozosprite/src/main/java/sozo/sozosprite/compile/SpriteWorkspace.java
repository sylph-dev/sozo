package sozo.sozosprite.compile;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Path handling shared by the compiler and CLI. Never edit through links into a source project. */
public final class SpriteWorkspace {
  private SpriteWorkspace() {}

  public static Path input(Path dir, String relative) throws IOException {
    Path name = Paths.get(relative);
    Path root = dir.toRealPath();
    if (name.isAbsolute() || name.normalize().startsWith("..")) {
      throw new IOException("Expected a project-relative path: " + relative);
    }
    Path file = root.resolve(name).toRealPath();
    if (!file.startsWith(root)) throw new IOException("Path escapes project: " + relative);
    return file;
  }

  public static List<Path> manifests(Path spritesDir) throws IOException {
    Path dir = spritesDir.resolve("packs");
    List<Path> packs = new ArrayList<>();
    try (var stream = Files.newDirectoryStream(dir, "*.pack.json")) {
      for (Path p : stream) packs.add(input(dir, p.getFileName().toString()));
    }
    if (packs.isEmpty()) throw new IOException("No sprite packs under " + dir);
    Collections.sort(packs);
    return packs;
  }

  static void copyProject(Path source, Path destination) throws IOException {
    Path root = source.toRealPath();
    if (Files.isSymbolicLink(destination)
        || destination.toAbsolutePath().normalize().startsWith(root)) {
      throw new IOException("Stage outside the source project");
    }
    Path target = Files.createDirectories(destination).toRealPath();
    try (var files = Files.newDirectoryStream(target)) {
      if (target.startsWith(root) || files.iterator().hasNext()) {
        throw new IOException("Staging requires a separate empty directory");
      }
    }
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
              throws IOException {
            if (!dir.equals(root)) Files.createDirectory(target.resolve(root.relativize(dir)));
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path path, BasicFileAttributes attrs)
              throws IOException {
            if (!attrs.isRegularFile()) throw new IOException("Unsupported project entry: " + path);
            Files.copy(path, target.resolve(root.relativize(path)));
            return FileVisitResult.CONTINUE;
          }
        });
  }

  static void cleanup(Path root) throws IOException {
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult visitFile(Path path, BasicFileAttributes attrs)
              throws IOException {
            Files.delete(path);
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path dir, IOException error)
              throws IOException {
            if (error != null) throw error;
            Files.delete(dir);
            return FileVisitResult.CONTINUE;
          }
        });
  }
}
