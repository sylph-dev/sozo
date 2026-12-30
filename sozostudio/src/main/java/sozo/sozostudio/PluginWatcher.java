package sozo.sozostudio;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Lightweight daemon polling watcher for {@link ReloadablePluginSlot} classpath entries.
 *
 * <p>Uses bounded metadata scans ({@code mtime}, size, and platform {@code fileKey} when available)
 * with a quiet-window debounce so both in-place archive overwrites, atomic renames, and multi-file
 * compiler outputs trigger a single clean reload without spinning.
 */
final class PluginWatcher {
  static final long DEFAULT_DEBOUNCE_MS = 400L;
  private static final int MAX_SCANNED_FILES = 65_536;
  private static final char[] HEX = "0123456789abcdef".toCharArray();
  private static final Logger LOG = Logger.getLogger(PluginWatcher.class.getName());

  private final List<Path> classpath;
  private final long intervalMs;
  private final long debounceMs;
  private final String initialDigest;
  private final Consumer<String> onStableChange;
  private final Object lifecycleLock = new Object();

  private volatile boolean running;
  private Thread thread;

  record Fingerprint(String digest, boolean anyMissing) {}

  PluginWatcher(
      List<Path> classpath,
      long intervalMs,
      long debounceMs,
      String initialDigest,
      Consumer<String> onStableChange) {
    this.classpath = List.copyOf(Objects.requireNonNull(classpath, "classpath"));
    this.intervalMs =
        Math.max(
            PluginReloadConfig.MIN_WATCH_INTERVAL_MS,
            Math.min(PluginReloadConfig.MAX_WATCH_INTERVAL_MS, intervalMs));
    this.debounceMs = Math.max(0L, debounceMs);
    this.initialDigest = initialDigest != null ? initialDigest : "";
    this.onStableChange = Objects.requireNonNull(onStableChange, "onStableChange");
  }

  void start() {
    synchronized (lifecycleLock) {
      if (running) {
        return;
      }
      running = true;
      Thread t = new Thread(this::runLoop, "sozostudio-plugin-watcher");
      t.setDaemon(true);
      this.thread = t;
      t.start();
    }
  }

  void stop() {
    Thread toJoin;
    synchronized (lifecycleLock) {
      if (!running) {
        return;
      }
      running = false;
      toJoin = this.thread;
      this.thread = null;
      if (toJoin != null) {
        toJoin.interrupt();
      }
    }
    if (toJoin != null && toJoin != Thread.currentThread()) {
      try {
        toJoin.join(2_000L);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  boolean isRunning() {
    return running;
  }

  private void runLoop() {
    String appliedDigest = initialDigest;
    String pendingDigest = null;
    long pendingSinceNanos = 0L;

    while (running) {
      try {
        Thread.sleep(intervalMs);
      } catch (InterruptedException e) {
        if (!running) {
          break;
        }
        continue;
      }
      if (!running) {
        break;
      }
      Fingerprint current;
      try {
        current = fingerprint(classpath);
      } catch (RuntimeException e) {
        LOG.log(Level.FINE, "Transient error scanning plugin classpath", e);
        continue;
      }
      if (current.anyMissing()) {
        // Wait for build tools to finish replacing or recreating removed entries.
        pendingDigest = current.digest();
        pendingSinceNanos = System.nanoTime();
        continue;
      }
      if (current.digest().equals(appliedDigest)) {
        pendingDigest = null;
        continue;
      }
      if (!current.digest().equals(pendingDigest)) {
        pendingDigest = current.digest();
        pendingSinceNanos = System.nanoTime();
        continue;
      }
      long quietMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pendingSinceNanos);
      if (quietMs < debounceMs) {
        continue;
      }
      appliedDigest = current.digest();
      pendingDigest = null;
      try {
        onStableChange.accept(current.digest());
      } catch (Throwable t) {
        if (t instanceof VirtualMachineError) {
          throw (VirtualMachineError) t;
        }
        LOG.log(Level.WARNING, "Unexpected error during watched plugin reload", t);
      }
    }
  }

  static Fingerprint fingerprint(List<Path> classpath) {
    MessageDigest md;
    try {
      md = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
    boolean anyMissing = false;
    int[] remaining = new int[] {MAX_SCANNED_FILES};

    for (int i = 0; i < classpath.size(); i++) {
      Path entry = classpath.get(i);
      BasicFileAttributes attrs;
      try {
        attrs = Files.readAttributes(entry, BasicFileAttributes.class);
      } catch (IOException e) {
        anyMissing = true;
        update(md, "M\0" + i + "\n");
        continue;
      }
      if (attrs.isRegularFile()) {
        Instant mtime = attrs.lastModifiedTime().toInstant();
        Object key = attrs.fileKey();
        update(
            md,
            "F\0"
                + i
                + "\0"
                + attrs.size()
                + "\0"
                + mtime.getEpochSecond()
                + "\0"
                + mtime.getNano()
                + "\0"
                + (key != null ? key.toString() : "")
                + "\n");
      } else if (attrs.isDirectory()) {
        List<String> lines = new ArrayList<>();
        boolean[] truncated = new boolean[] {false};
        try {
          Files.walkFileTree(
              entry,
              new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes fa) {
                  if (!runningOrStandalone(remaining)) {
                    truncated[0] = true;
                    return FileVisitResult.TERMINATE;
                  }
                  remaining[0]--;
                  Instant mtime = fa.lastModifiedTime().toInstant();
                  String rel = entry.relativize(file).toString().replace('\\', '/');
                  lines.add(
                      rel
                          + "\0"
                          + fa.size()
                          + "\0"
                          + mtime.getEpochSecond()
                          + "\0"
                          + mtime.getNano());
                  return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                  return FileVisitResult.CONTINUE;
                }
              });
        } catch (IOException ignored) {
          anyMissing = true;
        }
        Collections.sort(lines);
        update(md, "D\0" + i + "\0" + lines.size() + "\0" + (truncated[0] ? '1' : '0') + "\n");
        for (String line : lines) {
          update(md, line + "\n");
        }
      } else {
        anyMissing = true;
        update(md, "O\0" + i + "\n");
      }
    }
    return new Fingerprint(toHex(md.digest()), anyMissing);
  }

  private static boolean runningOrStandalone(int[] remaining) {
    return remaining[0] > 0;
  }

  private static void update(MessageDigest md, String s) {
    md.update(s.getBytes(StandardCharsets.UTF_8));
  }

  private static String toHex(byte[] bytes) {
    char[] out = new char[bytes.length * 2];
    for (int i = 0; i < bytes.length; i++) {
      int v = bytes[i] & 0xFF;
      out[i * 2] = HEX[v >>> 4];
      out[i * 2 + 1] = HEX[v & 0x0F];
    }
    return new String(out);
  }
}
