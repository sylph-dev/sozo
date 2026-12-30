package sozo.sozostudio;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable configuration for optional development-time {@link
 * sozo.sozostudio.plugin.SozoStudioPlugin} hot-reload and live {@code /plugin/*} web-asset
 * overrides.
 *
 * <p>Disabled by default ({@link #DISABLED}). Hot-reload is active only when {@link #classpath()}
 * is non-empty.
 */
public record PluginReloadConfig(
    List<Path> classpath,
    String pluginClass,
    Path webDir,
    boolean watch,
    long watchIntervalMs,
    List<String> extraParentPackages) {

  public static final long DEFAULT_WATCH_INTERVAL_MS = 500L;
  public static final long MIN_WATCH_INTERVAL_MS = 100L;
  public static final long MAX_WATCH_INTERVAL_MS = 60_000L;

  public static final PluginReloadConfig DISABLED =
      new PluginReloadConfig(List.of(), null, null, false, DEFAULT_WATCH_INTERVAL_MS, List.of());

  private static final Pattern PATH_SEP = Pattern.compile(Pattern.quote(File.pathSeparator));
  private static final Pattern JAVA_IDENT = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*$");

  public PluginReloadConfig {
    if (classpath == null || classpath.isEmpty()) {
      classpath = List.of();
    } else {
      Set<Path> unique = new LinkedHashSet<>(classpath.size());
      for (Path entry : classpath) {
        if (entry != null) {
          unique.add(entry.toAbsolutePath().normalize());
        }
      }
      classpath = Collections.unmodifiableList(new ArrayList<>(unique));
    }
    if (pluginClass != null) {
      String trimmed = pluginClass.trim();
      pluginClass = trimmed.isEmpty() ? null : validateClassName(trimmed);
    }
    webDir = webDir != null ? webDir.toAbsolutePath().normalize() : null;
    if (watchIntervalMs <= 0L) {
      watchIntervalMs = DEFAULT_WATCH_INTERVAL_MS;
    } else {
      watchIntervalMs =
          Math.max(MIN_WATCH_INTERVAL_MS, Math.min(MAX_WATCH_INTERVAL_MS, watchIntervalMs));
    }
    if (extraParentPackages == null || extraParentPackages.isEmpty()) {
      extraParentPackages = List.of();
    } else {
      Set<String> normalized = new LinkedHashSet<>(extraParentPackages.size());
      for (String raw : extraParentPackages) {
        if (raw == null || raw.isBlank()) {
          continue;
        }
        normalized.add(normalizePackagePrefix(raw));
      }
      extraParentPackages = Collections.unmodifiableList(new ArrayList<>(normalized));
    }
  }

  /** Returns {@code true} when {@link ReloadablePluginSlot} hot-reload is enabled. */
  public boolean isHotReloadEnabled() {
    return !classpath.isEmpty();
  }

  /** Returns {@code true} when a live on-disk {@code /plugin/*} override directory is configured. */
  public boolean isWebDirEnabled() {
    return webDir != null;
  }

  public PluginReloadConfig withClasspath(List<Path> newClasspath) {
    return new PluginReloadConfig(
        newClasspath, pluginClass, webDir, watch, watchIntervalMs, extraParentPackages);
  }

  public PluginReloadConfig withPluginClass(String newPluginClass) {
    return new PluginReloadConfig(
        classpath, newPluginClass, webDir, watch, watchIntervalMs, extraParentPackages);
  }

  public PluginReloadConfig withWebDir(Path newWebDir) {
    return new PluginReloadConfig(
        classpath, pluginClass, newWebDir, watch, watchIntervalMs, extraParentPackages);
  }

  public PluginReloadConfig withWatch(boolean newWatch) {
    return new PluginReloadConfig(
        classpath, pluginClass, webDir, newWatch, watchIntervalMs, extraParentPackages);
  }

  public PluginReloadConfig withWatchIntervalMs(long newWatchIntervalMs) {
    return new PluginReloadConfig(
        classpath, pluginClass, webDir, watch, newWatchIntervalMs, extraParentPackages);
  }

  public PluginReloadConfig withExtraParentPackages(List<String> newExtraParentPackages) {
    return new PluginReloadConfig(
        classpath, pluginClass, webDir, watch, watchIntervalMs, newExtraParentPackages);
  }

  /** Parses a platform {@link File#pathSeparator}-delimited classpath string. */
  public static List<Path> parseClasspath(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    List<Path> out = new ArrayList<>();
    for (String part : PATH_SEP.split(raw)) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        out.add(Paths.get(trimmed).toAbsolutePath().normalize());
      }
    }
    return out;
  }

  /** Parses a comma-separated list of package prefixes (e.g. {@code "com.example.spi,org.foo.*"}). */
  public static List<String> parsePackageList(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        out.add(normalizePackagePrefix(trimmed));
      }
    }
    return out;
  }

  /**
   * Normalizes a Java package prefix to end with {@code '.'} (accepting {@code "a.b"}, {@code
   * "a.b."}, or {@code "a.b.*"}).
   */
  public static String normalizePackagePrefix(String raw) {
    String s = raw == null ? "" : raw.trim();
    if (s.endsWith(".*")) {
      s = s.substring(0, s.length() - 2);
    }
    while (s.endsWith(".")) {
      s = s.substring(0, s.length() - 1);
    }
    if (s.isEmpty()) {
      throw new IllegalArgumentException("Package prefix must not be empty");
    }
    String[] parts = s.split("\\.", -1);
    for (String p : parts) {
      if (!JAVA_IDENT.matcher(p).matches()) {
        throw new IllegalArgumentException("Invalid package prefix: " + raw);
      }
    }
    return s + ".";
  }

  private static String validateClassName(String name) {
    String[] parts = name.split("\\.", -1);
    for (String p : parts) {
      if (!JAVA_IDENT.matcher(p).matches()) {
        throw new IllegalArgumentException("Invalid plugin class name: " + name);
      }
    }
    return name;
  }

  @Override
  public String toString() {
    return "PluginReloadConfig[enabled="
        + isHotReloadEnabled()
        + ", entries="
        + classpath.size()
        + ", pluginClass="
        + pluginClass
        + ", webDirEnabled="
        + isWebDirEnabled()
        + ", watch="
        + watch
        + ", watchIntervalMs="
        + watchIntervalMs
        + "]";
  }
}
