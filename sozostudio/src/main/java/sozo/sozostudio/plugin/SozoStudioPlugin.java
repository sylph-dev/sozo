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
   * Loads an optional game-specific Web UI resource (e.g., {@code "index.html"}, {@code "app.js"},
   * {@code "style.css"}, or {@code "plugin.js"}). Return {@link Optional#empty()} to use Sozo
   * Studio Core's built-in resource.
   */
  default Optional<byte[]> loadWebResource(String fileName) throws IOException {
    return Optional.empty();
  }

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
