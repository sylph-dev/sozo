package sozo.sozostudio;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import sozo.sozostudio.CoreStudioHost.PluginSnapshot;
import sozo.sozostudio.plugin.RegionContext;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.StudioSession;

/**
 * Manages the active {@link SozoStudioPlugin} / {@link StudioSession} generation behind a
 * child-first {@link java.net.URLClassLoader} with atomic swap, rollback on failure, bounded in-flight
 * request draining, per-generation archive temp-copies, and optional watched auto-reload.
 */
public final class ReloadablePluginSlot implements AutoCloseable {
  public static final long DEFAULT_DRAIN_TIMEOUT_MS = 5_000L;
  private static final long SHUTDOWN_DRAIN_CAP_MS = 1_000L;
  private static final int MAX_ERROR_LENGTH = 300;
  private static final Logger LOG = Logger.getLogger(ReloadablePluginSlot.class.getName());
  private static final Pattern FILE_URL_RE =
      Pattern.compile("(?<![A-Za-z0-9_])(?:jar:)?file:/[^\\s'\":;)\\]!]+");
  private static final Pattern UNIX_ABS_PATH_RE =
      Pattern.compile(
          "(?<![A-Za-z0-9_])/(?:tmp|var|usr|home|Users|opt|etc|private|mnt|root|proc|sys)/[^\\s'\":;)\\]]+");
  private static final Pattern WIN_ABS_PATH_RE =
      Pattern.compile("(?<![A-Za-z0-9_])[A-Za-z]:\\\\[^\\s'\":;)\\]]+");

  /** Immutable snapshot returned by {@link #status()} and serialized by {@code GET /api/dev/plugin}. */
  public record Status(
      boolean enabled,
      long generation,
      String pluginClass,
      Instant loadedAt,
      boolean watching,
      boolean webDirEnabled,
      int classpathEntriesCount,
      long lastReloadMs,
      long reloadCount,
      String lastError) {}

  /** Outcome of a single {@link #reload()} invocation. */
  public record ReloadResult(
      boolean ok, long generation, long elapsedMs, String pluginClass, String error) {
    static ReloadResult success(long generation, long elapsedMs, String pluginClass) {
      return new ReloadResult(true, generation, elapsedMs, pluginClass, null);
    }

    static ReloadResult failure(long generation, String error) {
      return new ReloadResult(false, generation, 0L, null, error);
    }
  }

  /**
   * Scoped in-flight reference to a single plugin generation. Acquiring a lease pins the generation
   * against disposal until {@link #close()} runs, and binds the generation's classloader as the
   * current thread's context classloader for the duration of the lease (restoring it on close).
   */
  public static final class Lease implements AutoCloseable {
    private final Generation generation;
    private final SozoStudioPlugin plugin;
    private final StudioSession session;
    private final PluginSnapshot gamePlugin;
    private final Thread ownerThread;
    private final ClassLoader previousTccl;
    private final boolean restoredTccl;
    private boolean released;

    private Lease(Generation generation) {
      this.generation = generation;
      this.plugin = generation.plugin;
      this.session = generation.session;
      this.gamePlugin = generation.gamePlugin;
      if (generation.classLoader != null) {
        Thread current = Thread.currentThread();
        this.ownerThread = current;
        this.previousTccl = current.getContextClassLoader();
        current.setContextClassLoader(generation.classLoader);
        this.restoredTccl = true;
      } else {
        this.ownerThread = null;
        this.previousTccl = null;
        this.restoredTccl = false;
      }
    }

    private Lease(SozoStudioPlugin plugin, StudioSession session, PluginSnapshot gamePlugin) {
      this.generation = null;
      this.plugin = plugin;
      this.session = session;
      this.gamePlugin = gamePlugin;
      this.ownerThread = null;
      this.previousTccl = null;
      this.restoredTccl = false;
    }

    static Lease unmanaged(
        SozoStudioPlugin plugin, StudioSession session, PluginSnapshot gamePlugin) {
      return new Lease(plugin, session, gamePlugin);
    }

    public SozoStudioPlugin plugin() {
      return plugin;
    }

    public StudioSession session() {
      return session;
    }

    public PluginSnapshot gamePlugin() {
      return gamePlugin;
    }

    public long generationId() {
      return generation != null ? generation.id : 0L;
    }

    @Override
    public void close() {
      if (generation == null || released) {
        return;
      }
      released = true;
      try {
        if (restoredTccl && Thread.currentThread() == ownerThread) {
          ownerThread.setContextClassLoader(previousTccl);
        }
      } finally {
        generation.release();
      }
    }
  }

  static final class Generation {
    final long id;
    final Instant loadedAt;
    final String pluginClass;
    final ChildFirstPluginClassLoader classLoader;
    final SozoStudioPlugin plugin;
    final StudioSession session;
    final PluginSnapshot gamePlugin;
    final Path tempDir;
    final long loadElapsedMs;
    final long reloadCount;
    final String sourceFingerprint;

    private final Object drainMonitor = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private int inFlight;
    private boolean retired;

    Generation(
        long id,
        Instant loadedAt,
        String pluginClass,
        ChildFirstPluginClassLoader classLoader,
        SozoStudioPlugin plugin,
        StudioSession session,
        PluginSnapshot gamePlugin,
        Path tempDir,
        long loadElapsedMs,
        long reloadCount,
        String sourceFingerprint) {
      this.id = id;
      this.loadedAt = loadedAt;
      this.pluginClass = pluginClass;
      this.classLoader = classLoader;
      this.plugin = plugin;
      this.session = session;
      this.gamePlugin = gamePlugin;
      this.tempDir = tempDir;
      this.loadElapsedMs = loadElapsedMs;
      this.reloadCount = reloadCount;
      this.sourceFingerprint = sourceFingerprint;
    }

    boolean tryAcquire() {
      synchronized (drainMonitor) {
        if (retired) {
          return false;
        }
        inFlight++;
        return true;
      }
    }

    void release() {
      synchronized (drainMonitor) {
        inFlight--;
        if (inFlight == 0 && retired) {
          drainMonitor.notifyAll();
        }
      }
    }

    boolean markRetiredAndAwait(long timeoutMs) {
      long deadlineNanos =
          System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
      synchronized (drainMonitor) {
        retired = true;
        while (inFlight > 0) {
          long remainingNanos = deadlineNanos - System.nanoTime();
          if (remainingNanos <= 0L) {
            return false;
          }
          long millis = remainingNanos / 1_000_000L;
          int nanos = (int) (remainingNanos % 1_000_000L);
          try {
            drainMonitor.wait(millis, nanos);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return inFlight == 0;
          }
        }
        return true;
      }
    }

    int inFlightCount() {
      synchronized (drainMonitor) {
        return inFlight;
      }
    }

    boolean markClosed() {
      return closed.compareAndSet(false, true);
    }
  }

  private final PluginReloadConfig reloadConfig;
  private final SozoStudioServer.Config serverConfig;
  private final RegionContext regionContext;
  private final String requestedGameId;
  private final String effectivePluginClass;
  private final ClassLoader parentClassLoader;
  private final long drainTimeoutMs;
  private final long debounceMs;
  private final Object reloadLock = new Object();
  private final Object watcherLock = new Object();
  private final AtomicReference<Generation> active = new AtomicReference<>();
  private final Set<Path> liveTempDirs = ConcurrentHashMap.newKeySet();
  private final Thread shutdownHook;

  private volatile boolean slotClosed;
  private volatile String lastError;
  private PluginWatcher watcher;

  public ReloadablePluginSlot(
      PluginReloadConfig reloadConfig,
      SozoStudioServer.Config serverConfig,
      RegionContext regionContext,
      String defaultPluginClass)
      throws IOException {
    this(
        reloadConfig,
        serverConfig,
        regionContext,
        defaultPluginClass,
        SozoStudioServer.class.getClassLoader(),
        DEFAULT_DRAIN_TIMEOUT_MS,
        PluginWatcher.DEFAULT_DEBOUNCE_MS);
  }

  ReloadablePluginSlot(
      PluginReloadConfig reloadConfig,
      SozoStudioServer.Config serverConfig,
      RegionContext regionContext,
      String defaultPluginClass,
      ClassLoader parentClassLoader,
      long drainTimeoutMs,
      long debounceMs)
      throws IOException {
    this.reloadConfig = Objects.requireNonNull(reloadConfig, "reloadConfig");
    if (!reloadConfig.isHotReloadEnabled()) {
      throw new IllegalArgumentException("Plugin hot-reload classpath must not be empty");
    }
    this.serverConfig = Objects.requireNonNull(serverConfig, "serverConfig");
    this.regionContext = regionContext;
    this.requestedGameId = serverConfig.gameId();
    String fallbackClass =
        (defaultPluginClass == null || defaultPluginClass.isBlank())
            ? null
            : defaultPluginClass.trim();
    this.effectivePluginClass =
        reloadConfig.pluginClass() != null ? reloadConfig.pluginClass() : fallbackClass;
    this.parentClassLoader =
        parentClassLoader != null ? parentClassLoader : SozoStudioServer.class.getClassLoader();
    this.drainTimeoutMs = Math.max(0L, drainTimeoutMs);
    this.debounceMs = Math.max(0L, debounceMs);
    this.shutdownHook =
        new Thread(this::cleanupAllTempDirs, "sozostudio-plugin-tmp-cleanup");

    try {
      Generation initial = loadGeneration(1L, 0L);
      this.active.set(initial);
    } catch (Throwable t) {
      cleanupAllTempDirs();
      if (t instanceof VirtualMachineError) {
        throw (VirtualMachineError) t;
      }
      if (t instanceof IOException) {
        throw (IOException) t;
      }
      throw new IOException(
          "Failed to load initial plugin generation: "
              + sanitizeError(t, reloadConfig.classpath(), null),
          t);
    }

    try {
      Runtime.getRuntime().addShutdownHook(this.shutdownHook);
    } catch (IllegalStateException ignored) {
      // JVM shutdown already in progress; close() will clean up.
    }
  }

  /** Acquires a pinned {@link Lease} on the active plugin generation. */
  public Lease acquire() {
    while (true) {
      Generation gen = active.get();
      if (gen == null || slotClosed) {
        throw new IllegalStateException("Plugin slot is closed");
      }
      if (gen.tryAcquire()) {
        return new Lease(gen);
      }
      Thread.onSpinWait();
    }
  }

  public SozoStudioPlugin currentPlugin() {
    return requireActive().plugin;
  }

  public StudioSession currentSession() {
    return requireActive().session;
  }

  public PluginSnapshot currentGamePlugin() {
    return requireActive().gamePlugin;
  }

  public PluginReloadConfig config() {
    return reloadConfig;
  }

  /** Returns a consistent snapshot of the slot's runtime status without blocking on reloads. */
  public Status status() {
    Generation gen = active.get();
    long id = gen != null ? gen.id : 0L;
    String cls = gen != null ? gen.pluginClass : null;
    Instant loadedAt = gen != null ? gen.loadedAt : null;
    long lastMs = gen != null ? gen.loadElapsedMs : 0L;
    long count = gen != null ? gen.reloadCount : 0L;
    return new Status(
        true,
        id,
        cls,
        loadedAt,
        isWatching(),
        reloadConfig.isWebDirEnabled(),
        reloadConfig.classpath().size(),
        lastMs,
        count,
        lastError);
  }

  /**
   * Synchronously builds a new plugin generation, swaps it in atomically, drains the previous
   * generation (up to the configured timeout), and disposes the previous session, classloader, and
   * temp copy directory. Concurrent calls are serialized. On any failure, the previous generation
   * remains active and untouched.
   */
  public ReloadResult reload() {
    return reloadInternal(null);
  }

  /**
   * Used by {@link PluginWatcher} to skip a duplicate reload when a manual reload has already
   * loaded the observed classpath fingerprint.
   */
  ReloadResult reloadIfFingerprintChanged(String observedDigest) {
    return reloadInternal(observedDigest);
  }

  private ReloadResult reloadInternal(String expectedNewDigest) {
    synchronized (reloadLock) {
      Generation old = active.get();
      if (slotClosed || old == null) {
        return ReloadResult.failure(0L, "Plugin slot is closed");
      }
      if (expectedNewDigest != null && expectedNewDigest.equals(old.sourceFingerprint)) {
        return ReloadResult.success(old.id, old.loadElapsedMs, old.pluginClass);
      }
      long nextId = old.id + 1L;
      long nextReloadCount = old.reloadCount + 1L;
      Generation next;
      Path[] attemptedTempDir = new Path[1];
      try {
        next = loadGeneration(nextId, nextReloadCount, attemptedTempDir);
      } catch (Throwable t) {
        if (t instanceof VirtualMachineError) {
          throw (VirtualMachineError) t;
        }
        String sanitized = sanitizeError(t, reloadConfig.classpath(), attemptedTempDir[0]);
        this.lastError = sanitized;
        LOG.log(Level.WARNING, "Plugin reload to generation " + nextId + " failed: " + sanitized, t);
        return ReloadResult.failure(old.id, sanitized);
      }

      // Publish atomically so new requests immediately see the new generation while old drains.
      this.lastError = null;
      this.active.set(next);

      boolean drained = old.markRetiredAndAwait(drainTimeoutMs);
      if (!drained) {
        LOG.warning(
            "Timed out waiting "
                + drainTimeoutMs
                + " ms for "
                + old.inFlightCount()
                + " in-flight request(s) on plugin generation "
                + old.id
                + "; closing anyway");
      }
      disposeGeneration(old);
      return ReloadResult.success(next.id, next.loadElapsedMs, next.pluginClass);
    }
  }

  /** Starts the background daemon classpath watcher if enabled in {@link PluginReloadConfig}. */
  public void startWatching() {
    if (!reloadConfig.watch() || slotClosed) {
      return;
    }
    synchronized (watcherLock) {
      if (slotClosed || (watcher != null && watcher.isRunning())) {
        return;
      }
      Generation gen = active.get();
      String baseline =
          gen != null
              ? gen.sourceFingerprint
              : PluginWatcher.fingerprint(reloadConfig.classpath()).digest();
      watcher =
          new PluginWatcher(
              reloadConfig.classpath(),
              reloadConfig.watchIntervalMs(),
              debounceMs,
              baseline,
              digest -> {
                ReloadResult res = reloadIfFingerprintChanged(digest);
                if (!res.ok()) {
                  LOG.warning(
                      "Watched plugin reload failed (staying on generation "
                          + res.generation()
                          + "): "
                          + res.error());
                }
              });
      watcher.start();
    }
  }

  /** Stops the background daemon classpath watcher if running. */
  public void stopWatching() {
    PluginWatcher w;
    synchronized (watcherLock) {
      w = this.watcher;
      this.watcher = null;
    }
    if (w != null) {
      w.stop();
    }
  }

  /** Returns {@code true} while the background classpath watcher is running. */
  public boolean isWatching() {
    synchronized (watcherLock) {
      return watcher != null && watcher.isRunning();
    }
  }

  @Override
  public void close() {
    stopWatching();
    Generation prev;
    synchronized (reloadLock) {
      if (slotClosed) {
        return;
      }
      slotClosed = true;
      prev = active.getAndSet(null);
    }
    if (prev != null) {
      prev.markRetiredAndAwait(Math.min(drainTimeoutMs, SHUTDOWN_DRAIN_CAP_MS));
      disposeGeneration(prev);
    }
    cleanupAllTempDirs();
    try {
      Runtime.getRuntime().removeShutdownHook(this.shutdownHook);
    } catch (IllegalStateException ignored) {
      // JVM is already shutting down.
    }
  }

  Path activeTempDir() {
    Generation gen = active.get();
    return gen != null ? gen.tempDir : null;
  }

  int liveTempDirCount() {
    return liveTempDirs.size();
  }

  private Generation requireActive() {
    Generation gen = active.get();
    if (gen == null || slotClosed) {
      throw new IllegalStateException("Plugin slot is closed");
    }
    return gen;
  }

  private Generation loadGeneration(long genId, long reloadCount) throws Throwable {
    return loadGeneration(genId, reloadCount, new Path[1]);
  }

  private Generation loadGeneration(long genId, long reloadCount, Path[] tempDirOut)
      throws Throwable {
    long startNanos = System.nanoTime();
    String sourceFp = PluginWatcher.fingerprint(reloadConfig.classpath()).digest();
    Path tempDir = null;
    ChildFirstPluginClassLoader childLoader = null;
    StudioSession session = null;

    try {
      List<Path> entries = reloadConfig.classpath();
      List<URL> urls = new ArrayList<>(entries.size());
      for (int i = 0; i < entries.size(); i++) {
        Path entry = entries.get(i);
        if (Files.isDirectory(entry)) {
          urls.add(entry.toUri().toURL());
        } else if (Files.isRegularFile(entry)) {
          String fileName = entry.getFileName() != null ? entry.getFileName().toString() : "plugin.jar";
          String lower = fileName.toLowerCase(Locale.ROOT);
          if (!lower.endsWith(".jar") && !lower.endsWith(".zip")) {
            throw new IOException(
                "Unsupported plugin classpath entry (expected directory, .jar, or .zip): "
                    + fileName);
          }
          if (tempDir == null) {
            tempDir = Files.createTempDirectory("sozostudio-plugin-gen-" + genId + "-");
            tempDirOut[0] = tempDir;
            liveTempDirs.add(tempDir);
          }
          Path dest = tempDir.resolve(String.format(Locale.ROOT, "%03d-%s", i, fileName));
          Files.copy(entry, dest, StandardCopyOption.REPLACE_EXISTING);
          try (ZipFile zf = new ZipFile(dest.toFile())) {
            zf.size();
          }
          urls.add(dest.toUri().toURL());
        } else {
          String label = entry.getFileName() != null ? entry.getFileName().toString() : "entry";
          throw new IOException("Plugin classpath entry does not exist: " + label);
        }
      }

      childLoader =
          new ChildFirstPluginClassLoader(
              urls.toArray(new URL[0]), parentClassLoader, reloadConfig.extraParentPackages());

      Thread currentThread = Thread.currentThread();
      ClassLoader prevTccl = currentThread.getContextClassLoader();
      currentThread.setContextClassLoader(childLoader);
      PluginSnapshot gamePlugin;
      SozoStudioPlugin plugin;
      try {
        gamePlugin = CoreStudioHost.detectActiveGamePlugin(serverConfig, childLoader);
        plugin = instantiatePlugin(childLoader, gamePlugin.id());
        session =
            Objects.requireNonNull(
                plugin.createSession(serverConfig), "SozoStudioPlugin.createSession returned null");
        if (regionContext != null) {
          session.attachRegions(regionContext);
        }
      } finally {
        currentThread.setContextClassLoader(prevTccl);
      }

      long elapsedMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
      return new Generation(
          genId,
          Instant.now(),
          plugin.getClass().getName(),
          childLoader,
          plugin,
          session,
          gamePlugin,
          tempDir,
          elapsedMs,
          reloadCount,
          sourceFp);
    } catch (Throwable t) {
      safeCloseSession(session, genId);
      safeCloseClassLoader(childLoader, genId);
      safeDeleteTempDir(tempDir);
      throw t;
    }
  }

  private SozoStudioPlugin instantiatePlugin(
      ChildFirstPluginClassLoader childLoader, String detectedGameId) throws Exception {
    if (effectivePluginClass != null) {
      Class<?> raw = Class.forName(effectivePluginClass, true, childLoader);
      if (!SozoStudioPlugin.class.isAssignableFrom(raw)) {
        throw new IllegalStateException(
            "Class " + effectivePluginClass + " does not implement SozoStudioPlugin");
      }
      if (raw.getClassLoader() != childLoader) {
        throw new IllegalStateException(
            "Plugin class "
                + effectivePluginClass
                + " was loaded by parent classloader instead of plugin classpath");
      }
      return raw.asSubclass(SozoStudioPlugin.class).getConstructor().newInstance();
    }

    List<SozoStudioPlugin> discovered = new ArrayList<>();
    ServiceLoader.load(SozoStudioPlugin.class, childLoader)
        .stream()
        .filter(provider -> provider.type().getClassLoader() == childLoader)
        .map(ServiceLoader.Provider::get)
        .forEach(
            plugin -> {
              if (plugin != null) {
                discovered.add(plugin);
              }
            });
    if (discovered.isEmpty()) {
      throw new IllegalStateException("No SozoStudioPlugin provider found in plugin classpath");
    }
    discovered.sort(Comparator.comparing(p -> p.getClass().getName()));

    Map<String, SozoStudioPlugin> byId = new LinkedHashMap<>();
    for (SozoStudioPlugin p : discovered) {
      if (p.gameId() != null && !p.gameId().isBlank()) {
        byId.putIfAbsent(p.gameId().trim().toLowerCase(Locale.ROOT), p);
      }
    }

    if (requestedGameId != null
        && !requestedGameId.isBlank()
        && !"auto".equalsIgnoreCase(requestedGameId.trim())) {
      String key = requestedGameId.trim().toLowerCase(Locale.ROOT);
      SozoStudioPlugin match = byId.get(key);
      if (match != null) {
        return match;
      }
      if (!"generic".equals(key)) {
        throw new IllegalStateException(
            "No SozoStudioPlugin with gameId '" + key + "' found in plugin classpath");
      }
    }

    if (detectedGameId != null
        && !detectedGameId.isBlank()
        && !"unknown".equalsIgnoreCase(detectedGameId.trim())) {
      SozoStudioPlugin match = byId.get(detectedGameId.trim().toLowerCase(Locale.ROOT));
      if (match != null) {
        return match;
      }
    }

    if (discovered.size() == 1) {
      return discovered.get(0);
    }
    throw new IllegalStateException(
        "Multiple SozoStudioPlugin providers found in plugin classpath; specify --plugin-class or --game");
  }

  private void disposeGeneration(Generation gen) {
    if (!gen.markClosed()) {
      return;
    }
    safeCloseSession(gen.session, gen.id);
    safeCloseClassLoader(gen.classLoader, gen.id);
    safeDeleteTempDir(gen.tempDir);
  }

  private static void safeCloseSession(StudioSession session, long genId) {
    if (session == null) {
      return;
    }
    try {
      session.close();
    } catch (Throwable t) {
      if (t instanceof VirtualMachineError) {
        throw (VirtualMachineError) t;
      }
      LOG.log(Level.WARNING, "Error closing plugin session for generation " + genId, t);
    }
  }

  private static void safeCloseClassLoader(ChildFirstPluginClassLoader loader, long genId) {
    if (loader == null) {
      return;
    }
    try {
      loader.close();
    } catch (Throwable t) {
      if (t instanceof VirtualMachineError) {
        throw (VirtualMachineError) t;
      }
      LOG.log(Level.WARNING, "Error closing plugin classloader for generation " + genId, t);
    }
  }

  private void safeDeleteTempDir(Path dir) {
    if (dir == null) {
      return;
    }
    try {
      deleteRecursively(dir);
    } catch (IOException e) {
      LOG.log(Level.FINE, "Failed to delete plugin temp directory", e);
    } finally {
      liveTempDirs.remove(dir);
    }
  }

  private void cleanupAllTempDirs() {
    List<Path> dirs = new ArrayList<>(liveTempDirs);
    for (Path dir : dirs) {
      safeDeleteTempDir(dir);
    }
  }

  static void deleteRecursively(Path dir) throws IOException {
    if (dir == null || Files.notExists(dir)) {
      return;
    }
    List<Path> toDelete;
    try (Stream<Path> walk = Files.walk(dir)) {
      toDelete = walk.sorted(Comparator.reverseOrder()).toList();
    }
    IOException first = null;
    for (Path p : toDelete) {
      try {
        Files.deleteIfExists(p);
      } catch (IOException e) {
        if (first == null) {
          first = e;
        } else {
          first.addSuppressed(e);
        }
      }
    }
    if (first != null) {
      throw first;
    }
  }

  static String sanitizeError(Throwable raw, List<Path> configuredPaths, Path tempDir) {
    Throwable t = raw;
    while ((t instanceof InvocationTargetException || t instanceof ServiceConfigurationError)
        && t.getCause() != null) {
      t = t.getCause();
    }
    String type = t.getClass().getSimpleName();
    if (type.isEmpty()) {
      type = t.getClass().getName();
    }
    String msg = t.getMessage();
    if ((msg == null || msg.isBlank()) && t.getCause() != null) {
      Throwable cause = t.getCause();
      String causeType = cause.getClass().getSimpleName();
      String causeMsg = cause.getMessage();
      msg = causeMsg != null && !causeMsg.isBlank() ? causeType + ": " + causeMsg : causeType;
    }
    String combined = (msg == null || msg.isBlank()) ? type : type + ": " + msg;

    Set<Path> redactDirs = new LinkedHashSet<>();
    if (tempDir != null) {
      addPathVariants(redactDirs, tempDir);
    }
    for (String prop : List.of("java.io.tmpdir", "user.home", "user.dir")) {
      String val = System.getProperty(prop);
      if (val != null && !val.isBlank()) {
        try {
          addPathVariants(redactDirs, Path.of(val));
        } catch (IllegalArgumentException ignored) {
          // Ignore malformed system property.
        }
      }
    }
    if (configuredPaths != null) {
      for (Path p : configuredPaths) {
        if (p != null) {
          addPathVariants(redactDirs, p);
          if (p.getParent() != null) {
            addPathVariants(redactDirs, p.getParent());
          }
        }
      }
    }

    combined = FILE_URL_RE.matcher(combined).replaceAll("<path>");
    List<String> sortedRedactions =
        redactDirs.stream()
            .map(Path::toString)
            .filter(s -> s.length() > 1)
            .sorted(Comparator.comparingInt(String::length).reversed())
            .toList();
    for (String needle : sortedRedactions) {
      combined = combined.replace(needle, "<path>");
    }
    combined = UNIX_ABS_PATH_RE.matcher(combined).replaceAll("<path>");
    combined = WIN_ABS_PATH_RE.matcher(combined).replaceAll("<path>");
    combined = combined.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
    if (combined.length() > MAX_ERROR_LENGTH) {
      combined = combined.substring(0, MAX_ERROR_LENGTH - 3) + "...";
    }
    return combined;
  }

  private static void addPathVariants(Set<Path> out, Path path) {
    Path abs = path.toAbsolutePath().normalize();
    out.add(abs);
    try {
      out.add(abs.toRealPath());
    } catch (IOException ignored) {
      // Path may not exist yet or was already deleted.
    }
  }
}
