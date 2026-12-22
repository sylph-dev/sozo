package sozo.kintsugi.profile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.lift.OpaqueRegionCodec;
import sozo.kintsugi.plugin.KintsugiGamePlugin;
import sozo.plugin.api.SozoGamePlugin;
import sozo.plugin.api.SozoPluginRegistry;

/** Registry of {@link RegionCodec}s and {@link LiftContributor}s used by {@code lift} and {@code pack}. */
public final class CodecRegistry {
  private final Map<String, RegionCodec> codecs;
  private final List<LiftContributor> contributors;

  private CodecRegistry(Map<String, RegionCodec> codecs, List<LiftContributor> contributors) {
    this.codecs = codecs;
    this.contributors = contributors;
  }

  /** Returns a registry containing only the built-in {@code opaque} codec (M0 baseline). */
  public static CodecRegistry opaqueOnly() {
    return builder().register(OpaqueRegionCodec.INSTANCE).build();
  }

  /**
   * Returns the default registry containing the built-in {@code opaque} codec plus all codecs and
   * contributors registered by discovered {@link KintsugiGamePlugin}s.
   */
  public static CodecRegistry withDefaults() {
    return withPlugins(SozoPluginRegistry.loadDefault());
  }

  /** Returns the default registry augmented with codecs from {@code pluginRegistry}. */
  public static CodecRegistry withPlugins(SozoPluginRegistry pluginRegistry) {
    Builder b = builder().register(OpaqueRegionCodec.INSTANCE);
    if (pluginRegistry != null) {
      for (SozoGamePlugin plugin : pluginRegistry.allPlugins()) {
        if (plugin instanceof KintsugiGamePlugin kp) {
          kp.registerCodecs(b);
        }
      }
    }
    return b.build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public RegionCodec require(String codecId) {
    Objects.requireNonNull(codecId, "codecId");
    RegionCodec codec = codecs.get(codecId);
    if (codec == null) {
      throw new IllegalArgumentException(
          "Unknown codec: " + codecId + " (registered: " + codecs.keySet() + ")");
    }
    return codec;
  }

  public RegionCodec find(String codecId) {
    return codecs.get(codecId);
  }

  public List<LiftContributor> contributors() {
    return contributors;
  }

  public static final class Builder {
    private final Map<String, RegionCodec> codecs = new LinkedHashMap<>();
    private final List<LiftContributor> contributors = new ArrayList<>();

    private Builder() {}

    public Builder register(RegionCodec codec) {
      Objects.requireNonNull(codec, "codec");
      if (codecs.put(codec.id(), codec) != null) {
        throw new IllegalArgumentException("Duplicate codec id: " + codec.id());
      }
      return this;
    }

    public Builder addContributor(LiftContributor contributor) {
      Objects.requireNonNull(contributor, "contributor");
      contributors.add(contributor);
      return this;
    }

    /** Returns {@code true} if a {@link LiftContributor} with {@code id} has been added. */
    public boolean hasContributor(String id) {
      Objects.requireNonNull(id, "id");
      for (LiftContributor c : contributors) {
        if (id.equals(c.id())) {
          return true;
        }
      }
      return false;
    }

    public CodecRegistry build() {
      if (!codecs.containsKey(OpaqueRegionCodec.ID)) {
        codecs.put(OpaqueRegionCodec.ID, OpaqueRegionCodec.INSTANCE);
      }
      List<LiftContributor> sorted = new ArrayList<>(contributors);
      sorted.sort(
          new Comparator<LiftContributor>() {
            @Override
            public int compare(LiftContributor a, LiftContributor b) {
              int c = Integer.compare(a.priority(), b.priority());
              return c != 0 ? c : a.id().compareTo(b.id());
            }
          });
      return new CodecRegistry(
          Collections.unmodifiableMap(new LinkedHashMap<>(codecs)),
          Collections.unmodifiableList(sorted));
    }
  }
}
