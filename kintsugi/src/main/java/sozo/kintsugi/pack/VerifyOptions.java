package sozo.kintsugi.pack;

import java.nio.file.Path;
import java.util.Objects;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.ProfileRegistry;

/** Configuration options for {@link ProjectVerifier}. */
public final class VerifyOptions {
  private final Path romPath;
  private final boolean strict;
  private final GameProfile explicitProfile;
  private final ProfileRegistry profiles;
  private final CodecRegistry codecs;

  private VerifyOptions(Builder b) {
    this.romPath = b.romPath;
    this.strict = b.strict;
    this.explicitProfile = b.explicitProfile;
    this.profiles = b.profiles;
    this.codecs = b.codecs;
  }

  public static VerifyOptions defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public Path romPath() {
    return romPath;
  }

  public boolean strict() {
    return strict;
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

  public static final class Builder {
    private Path romPath;
    private boolean strict;
    private GameProfile explicitProfile;
    private ProfileRegistry profiles;
    private CodecRegistry codecs;

    private Builder() {}

    public Builder romPath(Path romPath) {
      this.romPath = romPath;
      return this;
    }

    public Builder strict(boolean strict) {
      this.strict = strict;
      return this;
    }

    public Builder explicitProfile(GameProfile profile) {
      this.explicitProfile = Objects.requireNonNull(profile, "profile");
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

    public VerifyOptions build() {
      return new VerifyOptions(this);
    }
  }
}
