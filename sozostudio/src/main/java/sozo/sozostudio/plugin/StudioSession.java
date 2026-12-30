package sozo.sozostudio.plugin;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import sozo.kintsugi.json.JsonObject;

/**
 * Per-server session created by a {@link SozoStudioPlugin} for a specific project workspace.
 *
 * <p>Game studios implement this interface to handle game-specific REST endpoints (maps, tilesets,
 * sprites, scripts, budgets), enrich {@code GET /api/status}, and provide ROM packing for Core's
 * one-click {@code POST /api/pack-and-reload}.
 */
public interface StudioSession extends AutoCloseable {

  /**
   * Handles a game-specific {@code /api/...} request.
   *
   * @return {@code true} if this session wrote the HTTP response; {@code false} to let Core return
   *     404.
   */
  default boolean handleApi(HttpExchange exchange, String method, String rawPath, String[] segs)
      throws IOException {
    return false;
  }

  /** Appends game-specific status fields (counts, budget summary, etc.) to {@code GET /api/status}. */
  default void enrichStatus(JsonObject.Builder statusBuilder) throws IOException {}

  /** Whether this studio session supports workspace ROM packing via {@link #packRom}. */
  default boolean supportsPackRom() {
    return false;
  }

  /**
   * Packs the workspace ROM for Core's {@code POST /api/pack-and-reload}.
   *
   * @param requestBody optional JSON request body (may be {@code null})
   * @return summary of the packed ROM, or {@link Optional#empty()} if packing is unsupported
   */
  default Optional<PackOutcomeSummary> packRom(JsonObject requestBody) throws IOException {
    return Optional.empty();
  }

  /**
   * Returns the most recently packed workspace ROM path, if known by this session.
   *
   * <p>Used as a fallback by {@code POST /api/sylph/rom/swap} when {@code source} is {@code
   * "packed"}.
   */
  default Optional<Path> lastPackedRom() {
    return Optional.empty();
  }

  /** Optional hook invoked after Core's generic BGR555 Palette Lab writes a palette JSON to disk. */
  default void afterPaletteSaved(String paletteId, List<List<Integer>> rows, boolean syncExtra)
      throws IOException {}

  /** Optional CLI startup lines printed by {@code SozoStudioCli}. */
  default void printStartupSummary(PrintStream out) throws IOException {}

  /**
   * Optional hook invoked once when the Studio host initializes, providing read-only access to
   * configured multi-region BYOR ROMs, donor project directories, and {@code
   * localization.json}-backed cross-region import resolution.
   */
  default void attachRegions(RegionContext ctx) throws IOException {}

  /**
   * Whether this session directly handles non-primary {@code ?region=<id>} parameters on {@code
   * /api/ide/*} requests. Defaults to {@code false} so Core serves non-primary region reads from
   * that region's bound project directory without silently returning primary-region files.
   */
  default boolean supportsRegionIde() {
    return false;
  }

  /**
   * Releases resources owned by this session (background threads, executors, file watchers, open
   * streams/bundles, or static/global caches referencing plugin classes) when the server stops or a
   * new plugin generation is hot-reloaded.
   *
   * <p>Invoked after active requests on this generation finish draining (or a bounded drain timeout
   * elapses) and immediately before the plugin's {@link java.net.URLClassLoader} is closed.
   */
  @Override
  default void close() throws IOException {}

  /** Minimal game-agnostic summary of a packed ROM returned to Core for hot-reloading. */
  record PackOutcomeSummary(
      Path outputRom,
      long sizeBytes,
      int checksum,
      boolean checksumValid,
      String sha256,
      long elapsedMs) {}
}
