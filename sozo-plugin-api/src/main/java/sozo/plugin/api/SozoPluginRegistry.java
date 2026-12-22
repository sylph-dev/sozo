package sozo.plugin.api;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.stream.Stream;

/**
 * Registry and loader for {@link SozoGamePlugin} implementations.
 *
 * <p>Supports classpath discovery via {@link ServiceLoader} as well as dynamic loading of external
 * plugin JARs from a directory via {@link URLClassLoader}.
 */
public final class SozoPluginRegistry implements AutoCloseable {

  private final Map<String, SozoGamePlugin> pluginsById;
  private final List<URLClassLoader> ownedClassLoaders;

  private SozoPluginRegistry(
      Map<String, SozoGamePlugin> pluginsById, List<URLClassLoader> ownedClassLoaders) {
    this.pluginsById = Collections.unmodifiableMap(new LinkedHashMap<>(pluginsById));
    this.ownedClassLoaders =
        ownedClassLoaders == null
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(ownedClassLoaders));
  }

  /** Loads all {@link SozoGamePlugin} providers visible on the current classloader. */
  public static SozoPluginRegistry loadDefault() {
    return loadWithClassLoader(SozoPluginRegistry.class.getClassLoader());
  }

  /** Loads all {@link SozoGamePlugin} providers visible to {@code classLoader}. */
  public static SozoPluginRegistry loadWithClassLoader(ClassLoader classLoader) {
    Objects.requireNonNull(classLoader, "classLoader");
    Map<String, SozoGamePlugin> map = new LinkedHashMap<>();
    loadInto(ServiceLoader.load(SozoGamePlugin.class, classLoader), map);
    return new SozoPluginRegistry(map, Collections.emptyList());
  }

  /**
   * Loads plugins from {@code *.jar} files in {@code pluginDir} using a child {@link
   * URLClassLoader}, optionally merged with classpath plugins.
   */
  public static SozoPluginRegistry loadFromDirectory(Path pluginDir, boolean includeClasspath)
      throws IOException {
    Objects.requireNonNull(pluginDir, "pluginDir");
    Map<String, SozoGamePlugin> map = new LinkedHashMap<>();
    if (includeClasspath) {
      loadInto(
          ServiceLoader.load(SozoGamePlugin.class, SozoPluginRegistry.class.getClassLoader()), map);
    }

    if (!Files.isDirectory(pluginDir)) {
      return new SozoPluginRegistry(map, Collections.emptyList());
    }

    List<Path> jarPaths = new ArrayList<>();
    try (Stream<Path> stream = Files.list(pluginDir)) {
      stream
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".jar"))
          .sorted(Comparator.comparing(p -> p.getFileName().toString()))
          .forEach(jarPaths::add);
    }

    if (jarPaths.isEmpty()) {
      return new SozoPluginRegistry(map, Collections.emptyList());
    }

    URL[] urls = new URL[jarPaths.size()];
    for (int i = 0; i < jarPaths.size(); i++) {
      urls[i] = jarPaths.get(i).toUri().toURL();
    }
    URLClassLoader urlCl =
        new URLClassLoader(urls, SozoPluginRegistry.class.getClassLoader());
    loadInto(
        ServiceLoader.load(SozoGamePlugin.class, urlCl),
        map,
        includeClasspath ? null : urlCl);
    return new SozoPluginRegistry(map, Collections.singletonList(urlCl));
  }

  /** Creates a registry from an explicit collection of plugins (useful for unit tests). */
  public static SozoPluginRegistry of(Collection<SozoGamePlugin> plugins) {
    Objects.requireNonNull(plugins, "plugins");
    Map<String, SozoGamePlugin> map = new LinkedHashMap<>();
    for (SozoGamePlugin plugin : plugins) {
      Objects.requireNonNull(plugin, "plugin");
      map.put(plugin.id(), plugin);
    }
    return new SozoPluginRegistry(map, Collections.emptyList());
  }

  private static void loadInto(
      ServiceLoader<SozoGamePlugin> loader, Map<String, SozoGamePlugin> target) {
    loadInto(loader, target, null);
  }

  private static void loadInto(
      ServiceLoader<SozoGamePlugin> loader,
      Map<String, SozoGamePlugin> target,
      ClassLoader requiredDefiningLoader) {
    List<SozoGamePlugin> discovered = new ArrayList<>();
    loader
        .stream()
        .filter(
            provider ->
                requiredDefiningLoader == null
                    || provider.type().getClassLoader() == requiredDefiningLoader)
        .map(ServiceLoader.Provider::get)
        .forEach(discovered::add);
    discovered.sort(
        Comparator.comparing(SozoGamePlugin::id)
            .thenComparing(Comparator.comparingInt(SozoGamePlugin::priority).reversed())
            .thenComparing(p -> p.getClass().getName()));
    for (SozoGamePlugin p : discovered) {
      SozoGamePlugin existing = target.get(p.id());
      if (existing == null || p.priority() > existing.priority()) {
        target.put(p.id(), p);
      }
    }
  }

  /** Returns all registered plugins in deterministic ID order. */
  public List<SozoGamePlugin> allPlugins() {
    return List.copyOf(pluginsById.values());
  }

  /** Looks up a registered plugin by {@link SozoGamePlugin#id()}. */
  public Optional<SozoGamePlugin> findById(String pluginId) {
    Objects.requireNonNull(pluginId, "pluginId");
    return Optional.ofNullable(pluginsById.get(pluginId));
  }

  /**
   * Auto-detects the plugin matching {@code romBytes} (automatically stripping an optional
   * 512-byte SMC copier header before querying plugins).
   */
  public Optional<SozoGamePlugin> detect(byte[] romBytes) {
    Objects.requireNonNull(romBytes, "romBytes");
    byte[] headerless = RomHeaderUtils.stripSmcHeader(romBytes);
    for (SozoGamePlugin plugin : pluginsById.values()) {
      if (plugin.matchesRom(headerless)) {
        return Optional.of(plugin);
      }
    }
    return Optional.empty();
  }

  @Override
  public void close() throws IOException {
    IOException firstError = null;
    for (URLClassLoader cl : ownedClassLoaders) {
      try {
        cl.close();
      } catch (IOException e) {
        if (firstError == null) {
          firstError = e;
        } else {
          firstError.addSuppressed(e);
        }
      }
    }
    if (firstError != null) {
      throw firstError;
    }
  }
}
