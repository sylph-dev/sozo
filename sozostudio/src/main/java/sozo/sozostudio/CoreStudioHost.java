package sozo.sozostudio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.plugin.api.SozoGamePlugin;
import sozo.plugin.api.SozoPluginRegistry;
import sozo.sozostudio.plugin.RegionContext;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.SozoStudioPluginRegistry;
import sozo.sozostudio.plugin.StudioSession;

/**
 * Pure game-agnostic host coordinating {@link SozoPluginRegistry}, {@link
 * SozoStudioPluginRegistry}, {@link StudioSession}, {@link CorePaletteStore}, {@link
 * LocalizationStore}, and {@link CrossRegionResolver}.
 */
public final class CoreStudioHost {
  private final SozoStudioServer.Config config;
  private final PluginSnapshot gamePlugin;
  private final SozoStudioPlugin studioPlugin;
  private final StudioSession session;
  private final CorePaletteStore paletteStore;
  private final LocalizationStore localizationStore;
  private final CrossRegionResolver crossRegionResolver;
  private final RegionContext regionContext;

  /** Detected {@link SozoGamePlugin} and its enabled capabilities. */
  public record PluginSnapshot(
      String id,
      String displayName,
      List<String> revisions,
      boolean map,
      boolean sprite,
      boolean script,
      boolean text,
      boolean audio,
      List<String> enabledCapabilities,
      List<String> availablePlugins) {
    public PluginSnapshot(
        String id,
        String displayName,
        List<String> revisions,
        boolean map,
        boolean sprite,
        boolean script,
        boolean text,
        List<String> enabledCapabilities,
        List<String> availablePlugins) {
      this(
          id,
          displayName,
          revisions,
          map,
          sprite,
          script,
          text,
          false,
          enabledCapabilities,
          availablePlugins);
    }
  }

  CoreStudioHost(SozoStudioServer.Config config) throws IOException {
    this(config, null);
  }

  CoreStudioHost(SozoStudioServer.Config config, SozoStudioPlugin pluginOverride) throws IOException {
    this.config = Objects.requireNonNull(config, "config");
    this.gamePlugin = detectActiveGamePlugin(config);
    this.studioPlugin =
        pluginOverride != null
            ? pluginOverride
            : SozoStudioPluginRegistry.loadDefault().resolve(config.gameId(), gamePlugin.id());
    this.localizationStore = new LocalizationStore(config.kintsugiDir(), config.primaryRegion());
    this.crossRegionResolver = new CrossRegionResolver(config, this.localizationStore);
    this.regionContext =
        new RegionContext() {
          @Override
          public String primaryRegion() {
            return config.primaryRegion();
          }

          @Override
          public List<String> regionIds() {
            return config.regionIds();
          }

          @Override
          public Path romPath(String regionId) {
            return config.regionRomPath(regionId);
          }

          @Override
          public byte[] readRomBytes(String regionId) throws IOException {
            return crossRegionResolver.readRomBytes(regionId);
          }

          @Override
          public byte[] readRomSlice(String regionId, long offset, int length) throws IOException {
            return crossRegionResolver.readRomSlice(regionId, offset, length);
          }

          @Override
          public Path projectDir(String regionId) {
            RegionBinding binding = config.regionBinding(regionId);
            return binding != null ? binding.projectDir() : null;
          }

          @Override
          public LocalizationStore localizationStore() {
            return localizationStore;
          }

          @Override
          public CrossRegionResolver resolver() {
            return crossRegionResolver;
          }
        };
    this.session = studioPlugin.createSession(config);
    this.session.attachRegions(this.regionContext);
    this.paletteStore = new CorePaletteStore(config.kintsugiDir(), studioPlugin);
  }

  public SozoStudioServer.Config config() {
    return config;
  }

  public PluginSnapshot gamePlugin() {
    return gamePlugin;
  }

  public SozoStudioPlugin studioPlugin() {
    return studioPlugin;
  }

  public StudioSession session() {
    return session;
  }

  public CorePaletteStore paletteStore() {
    return paletteStore;
  }

  public LocalizationStore localizationStore() {
    return localizationStore;
  }

  public CrossRegionResolver crossRegionResolver() {
    return crossRegionResolver;
  }

  public RegionContext regionContext() {
    return regionContext;
  }

  public boolean hasKintsugi() {
    return Files.isRegularFile(config.kintsugiDir().resolve("manifest.json"))
        || Files.isRegularFile(config.kintsugiDir().resolve("maps/index.json"));
  }

  /**
   * Detects the active {@link SozoGamePlugin} via {@link SozoPluginRegistry} from {@code
   * config.baseRomPath()} (when present) or {@code ir/kintsugi/manifest.json}'s {@code namespace}.
   */
  public static PluginSnapshot detectActiveGamePlugin(SozoStudioServer.Config config) {
    SozoPluginRegistry registry = SozoPluginRegistry.loadDefault();
    List<String> availableIds = new ArrayList<>();
    for (SozoGamePlugin p : registry.allPlugins()) {
      availableIds.add(p.id());
    }

    Optional<SozoGamePlugin> detected = Optional.empty();
    Path baseRom = config.regionRomPath(config.primaryRegion());
    if (baseRom != null && Files.isRegularFile(baseRom)) {
      try {
        detected = registry.detect(Files.readAllBytes(baseRom));
      } catch (IOException ignored) {
        // Fall through to manifest-based detection.
      }
    }

    if (detected.isEmpty()) {
      Path manifestPath = config.kintsugiDir().resolve("manifest.json");
      if (Files.isRegularFile(manifestPath)) {
        try {
          JsonObject manifest = JsonParser.parseObject(Files.readString(manifestPath));
          String ns = manifest.getString("namespace");
          for (SozoGamePlugin p : registry.allPlugins()) {
            if (p.supportedRevisions().contains(ns)) {
              detected = Optional.of(p);
              break;
            }
          }
        } catch (IOException | RuntimeException ignored) {
          // Non-fatal fallback.
        }
      }
    }

    return snapshotFor(detected, availableIds);
  }

  static PluginSnapshot snapshotFor(Optional<SozoGamePlugin> detected, List<String> availableIds) {
    List<String> available = Collections.unmodifiableList(new ArrayList<>(availableIds));
    if (detected.isEmpty()) {
      return new PluginSnapshot(
          "unknown",
          "Unknown Game",
          Collections.emptyList(),
          false,
          false,
          false,
          false,
          false,
          Collections.emptyList(),
          available);
    }

    SozoGamePlugin plugin = detected.get();
    boolean hasMap = plugin.mapAdapter().isPresent();
    boolean hasSprite = plugin.spriteAdapter().isPresent();
    boolean hasScript = plugin.scriptAdapter().isPresent();
    boolean hasText = plugin.textAdapter().isPresent();
    boolean hasAudio = plugin.audioAdapter().isPresent();
    List<String> caps = new ArrayList<>();
    if (hasMap) caps.add("map");
    if (hasSprite) caps.add("sprite");
    if (hasScript) caps.add("script");
    if (hasText) caps.add("text");
    if (hasAudio) caps.add("audio");
    return new PluginSnapshot(
        plugin.id(),
        plugin.displayName(),
        plugin.supportedRevisions(),
        hasMap,
        hasSprite,
        hasScript,
        hasText,
        hasAudio,
        Collections.unmodifiableList(caps),
        available);
  }
}
