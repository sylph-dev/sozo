package sozo.kintsugi.profile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.plugin.KintsugiGamePlugin;
import sozo.kintsugi.plugin.KintsugiPluginLoader;
import sozo.kintsugi.rom.RomImage;
import sozo.plugin.api.SozoGamePlugin;
import sozo.plugin.api.SozoPluginRegistry;

/** Registry resolving {@link GameProfile} instances by namespace or {@link RomImage} identity. */
public final class ProfileRegistry {
  private final Map<String, GameProfile> profiles;

  private ProfileRegistry(Map<String, GameProfile> profiles) {
    this.profiles = profiles;
  }

  /**
   * Returns a registry populated with all profiles contributed by {@link KintsugiGamePlugin}s
   * discovered via {@link SozoPluginRegistry#loadDefault()}.
   */
  public static ProfileRegistry withBuiltins() {
    return fromPluginRegistry(SozoPluginRegistry.loadDefault());
  }

  /**
   * Builds a {@link ProfileRegistry} from all {@link KintsugiGamePlugin}s registered in {@code
   * pluginRegistry}.
   */
  public static ProfileRegistry fromPluginRegistry(SozoPluginRegistry pluginRegistry) {
    Objects.requireNonNull(pluginRegistry, "pluginRegistry");
    Builder b = builder();
    for (SozoGamePlugin plugin : pluginRegistry.allPlugins()) {
      if (plugin instanceof KintsugiGamePlugin kp) {
        for (GameProfile profile : kp.gameProfiles()) {
          if (b.find(profile.namespace()) == null) {
            b.register(profile);
          }
        }
      }
    }
    return b.build();
  }

  /**
   * Loads a {@link ProfileRegistry} from classpath plugins plus an optional external plugin
   * directory ({@code --plugin-dir} or {@code ~/.sozo/plugins/}).
   */
  public static ProfileRegistry withPluginDir(Path pluginDir) throws IOException {
    try (SozoPluginRegistry reg = KintsugiPluginLoader.load(pluginDir)) {
      return fromPluginRegistry(reg);
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  public GameProfile require(String namespace) {
    Objects.requireNonNull(namespace, "namespace");
    GameProfile p = profiles.get(namespace);
    if (p == null) {
      throw new IllegalArgumentException(
          "Unknown profile namespace: " + namespace + " (available: " + profiles.keySet() + ")");
    }
    return p;
  }

  public GameProfile find(String namespace) {
    return profiles.get(namespace);
  }

  /** Matches a registered profile against {@code rom}, throwing if none or multiple match. */
  public GameProfile detect(RomImage rom) {
    Objects.requireNonNull(rom, "rom");
    GameProfile match = null;
    for (GameProfile p : profiles.values()) {
      if (p.matches(rom)) {
        if (match != null) {
          throw new IllegalArgumentException(
              "Multiple profiles match ROM ("
                  + match.namespace()
                  + ", "
                  + p.namespace()
                  + "); pass --profile");
        }
        match = p;
      }
    }
    if (match == null) {
      throw new IllegalArgumentException(
          "No registered profile matches ROM (sha256="
              + rom.sha256()
              + ", size="
              + rom.sizeBytes()
              + ", mode="
              + rom.header().formattedMapMode()
              + ")");
    }
    return match;
  }

  public static final class Builder {
    private final Map<String, GameProfile> profiles = new LinkedHashMap<>();

    private Builder() {}

    public Builder register(GameProfile profile) {
      Objects.requireNonNull(profile, "profile");
      if (profiles.put(profile.namespace(), profile) != null) {
        throw new IllegalArgumentException("Duplicate profile namespace: " + profile.namespace());
      }
      return this;
    }

    GameProfile find(String namespace) {
      return profiles.get(namespace);
    }

    public ProfileRegistry build() {
      return new ProfileRegistry(Collections.unmodifiableMap(new LinkedHashMap<>(profiles)));
    }
  }
}
