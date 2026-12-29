package sozo.sozostudio.plugin;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import sozo.sozostudio.SozoStudioServer;

/**
 * Clean-room SPI for game-specific studios hosted inside Sozo Studio Core.
 *
 * <p>Each game studio module registers an implementation via
 * {@code META-INF/services/sozo.sozostudio.plugin.SozoStudioPlugin}. It declares
 * its studio branding, authoring tabs, featured BGR555 palette presets, optional Web UI resource
 * overrides, and a {@link StudioSession} factory for game-specific HTTP endpoints and ROM packing.
 */
public interface SozoStudioPlugin {

  /** Canonical game identifier matching {@code SozoGamePlugin.id()} (e.g., {@code "generic"}). */
  String gameId();

  /** Display branding for the studio topbar &amp; page title. */
  String studioTitle();

  /** Short badge/subtitle shown next to the studio title. */
  String subtitle();

  /** Primary CSS accent color hex (e.g., {@code "#38bdf8"}). */
  String brandAccent();

  /** Ordered list of navigation tabs exposed by this studio. */
  List<StudioTabSpec> tabs();

  /** Featured BGR555 palette files with their default runtime CGRAM start indices. */
  List<PaletteTarget> featuredPalettes();

  /** Concise ROM budget / bank-scarcity guidance shown in the UI. */
  List<String> budgetNotes();

  /** Creates a workspace session for the given {@link SozoStudioServer.Config}. */
  default StudioSession createSession(SozoStudioServer.Config config) throws IOException {
    return new StudioSession() {};
  }

  /**
   * Optional custom top-bar workspace views hosted inside the primary IDE shell ({@code /}) as
   * lazily loaded same-origin iframes (inserted before the Classic view). Invalid entries
   * (malformed or reserved IDs, blank labels, or URLs outside {@code /plugin/}) are ignored by the
   * server and shell.
   */
  default List<WorkspaceViewSpec> workspaceViews() {
    return List.of();
  }

  /**
   * Loads an optional game-specific Web UI resource (e.g., {@code "index.html"}, {@code "app.js"},
   * {@code "style.css"}, or {@code "plugin.js"}). Return {@link Optional#empty()} to use Sozo
   * Studio Core's built-in resource.
   */
  default Optional<byte[]> loadWebResource(String fileName) throws IOException {
    return Optional.empty();
  }

  /**
   * Descriptor for an optional plugin-supplied workspace view embedded in the primary IDE shell.
   *
   * @param id safe lowercase slug matching {@code [a-z0-9-]+} and distinct from built-in view IDs
   *     ({@code workbench}, {@code search}, {@code research}, {@code play}, {@code palettes},
   *     {@code compare}, {@code classic})
   * @param label non-blank button text shown in the IDE top bar
   * @param url safe same-origin path starting with {@code /plugin/} (no {@code ..}, {@code //},
   *     backslashes, or whitespace), served via {@link #loadWebResource(String)}
   * @param title tooltip and iframe accessible title (defaults to {@code label} when null or blank)
   */
  record WorkspaceViewSpec(String id, String label, String url, String title) {}

  /** Descriptor for a Studio navigation tab. */
  record StudioTabSpec(String id, String label, String shortcutKey, String description) {}

  /** Descriptor for a featured palette JSON under {@code ir/kintsugi/palettes/}. */
  record PaletteTarget(
      String id,
      String label,
      int defaultCgramStart,
      int srcStartColor,
      boolean syncExtra,
      String notes) {}
}
