package sozo.sozostudio.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Discovers and resolves {@link SozoStudioPlugin} implementations via {@link ServiceLoader},
 * falling back cleanly to {@link GenericStudioPlugin} when no game-specific studio plugin matches.
 */
public final class SozoStudioPluginRegistry {
  private static final GenericStudioPlugin GENERIC = new GenericStudioPlugin();

  private final Map<String, SozoStudioPlugin> byId;

  private SozoStudioPluginRegistry(Map<String, SozoStudioPlugin> byId) {
    this.byId = Collections.unmodifiableMap(byId);
  }

  public static SozoStudioPluginRegistry loadDefault() {
    Map<String, SozoStudioPlugin> map = new LinkedHashMap<>();
    ServiceLoader<SozoStudioPlugin> loader =
        ServiceLoader.load(SozoStudioPlugin.class, SozoStudioPluginRegistry.class.getClassLoader());
    for (SozoStudioPlugin plugin : loader) {
      if (plugin != null && plugin.gameId() != null && !plugin.gameId().isBlank()) {
        map.putIfAbsent(plugin.gameId().toLowerCase(Locale.ROOT), plugin);
      }
    }
    return new SozoStudioPluginRegistry(map);
  }

  public Optional<SozoStudioPlugin> find(String gameId) {
    if (gameId == null || gameId.isBlank() || "auto".equalsIgnoreCase(gameId.trim())) {
      return Optional.empty();
    }
    String key = gameId.trim().toLowerCase(Locale.ROOT);
    if (GENERIC.gameId().equals(key)) {
      return Optional.of(GENERIC);
    }
    return Optional.ofNullable(byId.get(key));
  }

  /**
   * Resolves the active {@link SozoStudioPlugin} given an explicit CLI {@code --game} override (if
   * non-empty and not {@code auto}) and the auto-detected {@code SozoGamePlugin.id()}.
   */
  public SozoStudioPlugin resolve(String requestedGameId, String detectedGameId) {
    Optional<SozoStudioPlugin> explicit = find(requestedGameId);
    if (explicit.isPresent()) {
      return explicit.get();
    }
    Optional<SozoStudioPlugin> detected = find(detectedGameId);
    if (detected.isPresent()) {
      return detected.get();
    }
    if (byId.size() == 1) {
      return byId.values().iterator().next();
    }
    return GENERIC;
  }

  public List<SozoStudioPlugin> allPlugins() {
    return Collections.unmodifiableList(new ArrayList<>(byId.values()));
  }

  public List<String> allIds() {
    return Collections.unmodifiableList(new ArrayList<>(byId.keySet()));
  }
}
