package sozo.kintsugi.pack;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.mod.ModLoader;
import sozo.kintsugi.mod.ModStack;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.ProfileRegistry;

/** Configuration options for {@link ProjectPacker}. */
public final class PackOptions {
  private final Path baseRom;
  private final boolean verify;
  private final boolean recompressAll;
  private final String expand;
  private final ModStack modStack;
  private final List<Path> mods;
  private final boolean relaxBranches;
  private final boolean breakSrmCompat;
  private final boolean compact;
  private final Set<String> compactPools;
  private final boolean emitRatsTags;
  private final boolean emitSymMap;
  private final Long shuffleSeed;
  private final int padMin;
  private final int padMax;
  private final Set<String> supportedExtensions;
  private final ModLoader.ContentPolicy modContentPolicy;
  private final GameProfile explicitProfile;
  private final ProfileRegistry profiles;
  private final CodecRegistry codecs;

  private PackOptions(Builder b) {
    this.baseRom = b.baseRom;
    this.verify = b.verify;
    this.recompressAll = b.recompressAll;
    this.expand = b.expand;
    this.modStack = b.modStack;
    this.mods = Collections.unmodifiableList(new ArrayList<>(b.mods));
    this.relaxBranches = b.relaxBranches;
    this.breakSrmCompat = b.breakSrmCompat;
    this.compact = b.compact;
    this.compactPools = Collections.unmodifiableSet(new LinkedHashSet<>(b.compactPools));
    if (b.padMin < 0 || b.padMax < b.padMin) {
      throw new IllegalArgumentException(
          "Invalid random pad range: min=" + b.padMin + " max=" + b.padMax);
    }
    if ((b.padMin > 0 || b.padMax > 0) && b.shuffleSeed == null) {
      throw new IllegalArgumentException("Random padding requires shuffleSeed to be set");
    }
    this.emitRatsTags = b.emitRatsTags;
    this.emitSymMap = b.emitSymMap;
    this.shuffleSeed = b.shuffleSeed;
    this.padMin = b.padMin;
    this.padMax = b.padMax;
    this.supportedExtensions =
        Collections.unmodifiableSet(new LinkedHashSet<>(b.supportedExtensions));
    this.modContentPolicy =
        b.modContentPolicy != null ? b.modContentPolicy : ModLoader.ContentPolicy.none();
    this.explicitProfile = b.explicitProfile;
    this.profiles = b.profiles;
    this.codecs = b.codecs;
  }

  public static PackOptions defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public Path baseRom() {
    return baseRom;
  }

  public boolean verify() {
    return verify;
  }

  public boolean recompressAll() {
    return recompressAll;
  }

  public String expand() {
    return expand;
  }

  public ModStack modStack() {
    return modStack;
  }

  public List<Path> mods() {
    return mods;
  }

  public boolean relaxBranches() {
    return relaxBranches;
  }

  public boolean breakSrmCompat() {
    return breakSrmCompat;
  }

  public boolean compact() {
    return compact;
  }

  public Set<String> compactPools() {
    return compactPools;
  }

  public boolean emitRatsTags() {
    return emitRatsTags;
  }

  public boolean emitSymMap() {
    return emitSymMap;
  }

  public Long shuffleSeed() {
    return shuffleSeed;
  }

  public int padMin() {
    return padMin;
  }

  public int padMax() {
    return padMax;
  }

  public Set<String> supportedExtensions() {
    return supportedExtensions;
  }

  public ModLoader.ContentPolicy modContentPolicy() {
    return modContentPolicy;
  }

  public GameProfile explicitProfile() {
    return explicitProfile;
  }

  public ProfileRegistry profiles() {
    return profiles != null ? profiles : ProfileRegistry.withBuiltins();
  }

  public CodecRegistry codecs() {
    return codecs != null ? codecs : CodecRegistry.withDefaults();
  }

  /** Returns a pre-populated {@link Builder} copying all options in this instance. */
  public Builder toBuilder() {
    Builder b = new Builder();
    b.baseRom = this.baseRom;
    b.verify = this.verify;
    b.recompressAll = this.recompressAll;
    b.expand = this.expand;
    b.modStack = this.modStack;
    b.mods.addAll(this.mods);
    b.relaxBranches = this.relaxBranches;
    b.breakSrmCompat = this.breakSrmCompat;
    b.compact = this.compact;
    b.compactPools.addAll(this.compactPools);
    b.emitRatsTags = this.emitRatsTags;
    b.emitSymMap = this.emitSymMap;
    b.shuffleSeed = this.shuffleSeed;
    b.padMin = this.padMin;
    b.padMax = this.padMax;
    b.supportedExtensions.addAll(this.supportedExtensions);
    b.modContentPolicy = this.modContentPolicy;
    b.explicitProfile = this.explicitProfile;
    b.profiles = this.profiles;
    b.codecs = this.codecs;
    return b;
  }

  public static final class Builder {
    private Path baseRom;
    private boolean verify;
    private boolean recompressAll;
    private String expand;
    private ModStack modStack;
    private final List<Path> mods = new ArrayList<>();
    private boolean relaxBranches;
    private boolean breakSrmCompat;
    private boolean compact;
    private final Set<String> compactPools = new LinkedHashSet<>();
    private boolean emitRatsTags;
    private boolean emitSymMap = true;
    private Long shuffleSeed;
    private int padMin;
    private int padMax;
    private final Set<String> supportedExtensions = new LinkedHashSet<>();
    private ModLoader.ContentPolicy modContentPolicy = ModLoader.ContentPolicy.none();
    private GameProfile explicitProfile;
    private ProfileRegistry profiles;
    private CodecRegistry codecs;

    private Builder() {}

    public Builder baseRom(Path baseRom) {
      this.baseRom = baseRom;
      return this;
    }

    public Builder verify(boolean verify) {
      this.verify = verify;
      return this;
    }

    public Builder recompressAll(boolean recompressAll) {
      this.recompressAll = recompressAll;
      return this;
    }

    public Builder expand(String expand) {
      this.expand = expand;
      return this;
    }

    public Builder modStack(ModStack modStack) {
      this.modStack = modStack;
      return this;
    }

    public Builder addMod(Path modZip) {
      this.mods.add(Objects.requireNonNull(modZip, "modZip"));
      return this;
    }

    public Builder mods(List<Path> mods) {
      this.mods.clear();
      if (mods != null) {
        for (Path p : mods) {
          this.mods.add(Objects.requireNonNull(p, "modZip"));
        }
      }
      return this;
    }

    public Builder relaxBranches(boolean relaxBranches) {
      this.relaxBranches = relaxBranches;
      return this;
    }

    public Builder breakSrmCompat(boolean breakSrmCompat) {
      this.breakSrmCompat = breakSrmCompat;
      return this;
    }

    public Builder compact(boolean compact) {
      this.compact = compact;
      return this;
    }

    public Builder addCompactPool(String poolId) {
      this.compactPools.add(Objects.requireNonNull(poolId, "poolId"));
      return this;
    }

    public Builder compactPools(Set<String> poolIds) {
      this.compactPools.clear();
      if (poolIds != null) {
        for (String id : poolIds) {
          this.compactPools.add(Objects.requireNonNull(id, "poolId"));
        }
      }
      return this;
    }

    public Builder emitRatsTags(boolean emitRatsTags) {
      this.emitRatsTags = emitRatsTags;
      return this;
    }

    public Builder emitSymMap(boolean emitSymMap) {
      this.emitSymMap = emitSymMap;
      return this;
    }

    public Builder shuffleSeed(Long shuffleSeed) {
      this.shuffleSeed = shuffleSeed;
      return this;
    }

    public Builder randomPad(int minBytes, int maxBytes) {
      this.padMin = minBytes;
      this.padMax = maxBytes;
      return this;
    }

    public Builder addSupportedExtension(String extensionId) {
      this.supportedExtensions.add(Objects.requireNonNull(extensionId, "extensionId"));
      return this;
    }

    public Builder modContentPolicy(ModLoader.ContentPolicy modContentPolicy) {
      this.modContentPolicy = modContentPolicy;
      return this;
    }

    public Builder explicitProfile(GameProfile explicitProfile) {
      this.explicitProfile = explicitProfile;
      return this;
    }

    public Builder profiles(ProfileRegistry profiles) {
      this.profiles = profiles;
      return this;
    }

    public Builder codecs(CodecRegistry codecs) {
      this.codecs = codecs;
      return this;
    }

    public PackOptions build() {
      return new PackOptions(this);
    }
  }
}
