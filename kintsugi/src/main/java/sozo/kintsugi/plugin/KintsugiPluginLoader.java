package sozo.kintsugi.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;
import sozo.plugin.api.SozoPluginRegistry;

/**
 * Helper for loading {@link SozoPluginRegistry} from the classpath plus an optional external
 * plugin directory ({@code --plugin-dir} or {@code ~/.sozo/plugins/}).
 */
public final class KintsugiPluginLoader {

  private KintsugiPluginLoader() {}

  /** Returns the default user plugin directory ({@code ~/.sozo/plugins}) if {@code user.home} is set. */
  public static Optional<Path> defaultUserPluginDir() {
    String home = System.getProperty("user.home");
    if (home == null || home.isBlank()) {
      return Optional.empty();
    }
    Path dir = Paths.get(home, ".sozo", "plugins");
    return Files.isDirectory(dir) ? Optional.of(dir) : Optional.empty();
  }

  /**
   * Loads a {@link SozoPluginRegistry} combining classpath {@code ServiceLoader} plugins with
   * optional external JARs from {@code explicitPluginDir} (or {@code ~/.sozo/plugins} when {@code
   * explicitPluginDir} is {@code null} and that directory exists).
   */
  public static SozoPluginRegistry load(Path explicitPluginDir) throws IOException {
    if (explicitPluginDir != null) {
      return SozoPluginRegistry.loadFromDirectory(explicitPluginDir, true);
    }
    Optional<Path> userDir = defaultUserPluginDir();
    if (userDir.isPresent()) {
      return SozoPluginRegistry.loadFromDirectory(userDir.get(), true);
    }
    return SozoPluginRegistry.loadDefault();
  }
}
