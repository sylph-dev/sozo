package sozo.kintsugi.lift;

import java.util.Objects;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.ProfileRegistry;

/** Configuration options for {@link ProjectLifter}. */
public final class LiftOptions {
  private final String profileNamespace;
  private final GameProfile explicitProfile;
  private final boolean rawCache;
  private final boolean force;
  private final ProfileRegistry profiles;
  private final CodecRegistry codecs;

  private LiftOptions(Builder b) {
    this.profileNamespace = b.profileNamespace;
    this.explicitProfile = b.explicitProfile;
    this.rawCache = b.rawCache;
    this.force = b.force;
    this.profiles = b.profiles;
    this.codecs = b.codecs;
  }

  public static LiftOptions defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public String profileNamespace() {
    return profileNamespace;
  }

  public GameProfile explicitProfile() {
    return explicitProfile;
  }

  public boolean rawCache() {
    return rawCache;
  }

  public boolean force() {
    return force;
  }

  public ProfileRegistry profiles() {
    return profiles != null ? profiles : ProfileRegistry.withBuiltins();
  }

  public CodecRegistry codecs() {
    return codecs != null ? codecs : CodecRegistry.withDefaults();
  }

  public static final class Builder {
    private String profileNamespace;
    private GameProfile explicitProfile;
    private boolean rawCache = true;
    private boolean force;
    private ProfileRegistry profiles;
    private CodecRegistry codecs;

    private Builder() {}

    public Builder profileNamespace(String namespace) {
      this.profileNamespace = namespace;
      return this;
    }

    public Builder explicitProfile(GameProfile profile) {
      this.explicitProfile = Objects.requireNonNull(profile, "profile");
      return this;
    }

    public Builder rawCache(boolean rawCache) {
      this.rawCache = rawCache;
      return this;
    }

    public Builder force(boolean force) {
      this.force = force;
      return this;
    }

    public Builder profiles(ProfileRegistry profiles) {
      this.profiles = Objects.requireNonNull(profiles, "profiles");
      return this;
    }

    public Builder codecs(CodecRegistry codecs) {
      this.codecs = Objects.requireNonNull(codecs, "codecs");
      return this;
    }

    public LiftOptions build() {
      return new LiftOptions(this);
    }
  }
}
