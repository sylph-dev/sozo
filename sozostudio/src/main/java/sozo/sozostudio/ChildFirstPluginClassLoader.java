package sozo.sozostudio;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Parallel-capable child-first {@link URLClassLoader} for isolated hot-reloading of external Sozo
 * Studio plugins.
 *
 * <p>Classes and resources under {@link #DEFAULT_PARENT_FIRST_PACKAGES} (standard JDK packages plus
 * Sozo core and SPI packages) and any caller-supplied additional parent-first prefixes are always
 * delegated to the parent classloader first so SPI types such as {@link
 * sozo.sozostudio.plugin.SozoStudioPlugin}, {@link sozo.sozostudio.plugin.StudioSession}, and
 * {@link sozo.plugin.api.SozoGamePlugin} share a single defining loader across host and plugin.
 *
 * <p>All other classes and resources are resolved from this loader's URLs first (even if an older
 * copy of the plugin JAR is also present on the JVM application classpath), falling back to the
 * parent classloader when absent.
 */
public final class ChildFirstPluginClassLoader extends URLClassLoader {

  /**
   * Built-in package prefixes (each ending with {@code '.'}) always delegated parent-first. Covers
   * standard JDK/HTTP-server packages and every core Java package shipped in Sozo.
   */
  public static final List<String> DEFAULT_PARENT_FIRST_PACKAGES =
      List.of(
          "java.",
          "javax.",
          "jdk.",
          "sun.",
          "com.sun.",
          "org.w3c.dom.",
          "org.xml.sax.",
          "sozo.plugin.",
          "sozo.kintsugi.",
          "sozo.luascript.",
          "sozo.sozomap.",
          "sozo.sozosprite.",
          "sozo.sozostudio.");

  static {
    registerAsParallelCapable();
  }

  private final List<String> parentFirstClassPrefixes;
  private final List<String> parentFirstResourcePrefixes;

  public ChildFirstPluginClassLoader(URL[] urls, ClassLoader parent) {
    this(urls, parent, List.of());
  }

  public ChildFirstPluginClassLoader(
      URL[] urls, ClassLoader parent, Collection<String> extraParentPackages) {
    super("sozostudio-plugin", urls, parent);
    Set<String> classPrefixes = new LinkedHashSet<>(DEFAULT_PARENT_FIRST_PACKAGES);
    if (extraParentPackages != null) {
      for (String raw : extraParentPackages) {
        if (raw != null && !raw.isBlank()) {
          classPrefixes.add(PluginReloadConfig.normalizePackagePrefix(raw));
        }
      }
    }
    this.parentFirstClassPrefixes = Collections.unmodifiableList(new ArrayList<>(classPrefixes));
    List<String> resPrefixes = new ArrayList<>(this.parentFirstClassPrefixes.size());
    for (String pkg : this.parentFirstClassPrefixes) {
      resPrefixes.add(pkg.replace('.', '/'));
    }
    this.parentFirstResourcePrefixes = Collections.unmodifiableList(resPrefixes);
  }

  /** Returns the effective list of parent-first package prefixes (each ending with {@code '.'}). */
  public List<String> parentFirstPackages() {
    return parentFirstClassPrefixes;
  }

  /** Returns {@code true} if the binary class name is delegated parent-first. */
  public boolean isParentFirstClass(String binaryName) {
    if (binaryName == null) {
      return true;
    }
    for (String prefix : parentFirstClassPrefixes) {
      if (binaryName.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  /** Returns {@code true} if the classpath resource path is delegated parent-first. */
  public boolean isParentFirstResource(String resourceName) {
    if (resourceName == null) {
      return true;
    }
    String normalized = resourceName.startsWith("/") ? resourceName.substring(1) : resourceName;
    for (String prefix : parentFirstResourcePrefixes) {
      if (normalized.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  @Override
  protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    synchronized (getClassLoadingLock(name)) {
      Class<?> loaded = findLoadedClass(name);
      if (loaded != null) {
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
      if (isParentFirstClass(name)) {
        Class<?> parentClass;
        try {
          parentClass = loadFromParent(name);
        } catch (ClassNotFoundException ignored) {
          parentClass = findClass(name);
        }
        if (resolve) {
          resolveClass(parentClass);
        }
        return parentClass;
      }
      try {
        Class<?> childClass = findClass(name);
        if (resolve) {
          resolveClass(childClass);
        }
        return childClass;
      } catch (ClassNotFoundException ignored) {
        // Delegate to parent when not supplied by this plugin generation.
      }
      Class<?> fallback = loadFromParent(name);
      if (resolve) {
        resolveClass(fallback);
      }
      return fallback;
    }
  }

  private Class<?> loadFromParent(String name) throws ClassNotFoundException {
    ClassLoader parent = getParent();
    if (parent != null) {
      return parent.loadClass(name);
    }
    return getPlatformClassLoader().loadClass(name);
  }

  @Override
  public URL getResource(String name) {
    if (name == null) {
      return null;
    }
    if (isParentFirstResource(name)) {
      return super.getResource(name);
    }
    URL child = findResource(name);
    if (child != null) {
      return child;
    }
    ClassLoader parent = getParent();
    return parent != null ? parent.getResource(name) : getPlatformClassLoader().getResource(name);
  }

  @Override
  public Enumeration<URL> getResources(String name) throws IOException {
    if (name == null) {
      return Collections.emptyEnumeration();
    }
    if (isParentFirstResource(name)) {
      return super.getResources(name);
    }
    List<URL> combined = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    Enumeration<URL> child = findResources(name);
    while (child.hasMoreElements()) {
      URL url = child.nextElement();
      if (url != null && seen.add(url.toExternalForm())) {
        combined.add(url);
      }
    }
    ClassLoader parent = getParent();
    Enumeration<URL> parentUrls =
        parent != null ? parent.getResources(name) : getPlatformClassLoader().getResources(name);
    while (parentUrls != null && parentUrls.hasMoreElements()) {
      URL url = parentUrls.nextElement();
      if (url != null && seen.add(url.toExternalForm())) {
        combined.add(url);
      }
    }
    return Collections.enumeration(combined);
  }

  @Override
  public InputStream getResourceAsStream(String name) {
    URL url = getResource(name);
    if (url == null) {
      return null;
    }
    try {
      URLConnection conn = url.openConnection();
      // Avoid pinning closed per-generation temp JARs inside the JVM's global JarURLConnection cache.
      conn.setUseCaches(false);
      return conn.getInputStream();
    } catch (IOException e) {
      return null;
    }
  }
}
