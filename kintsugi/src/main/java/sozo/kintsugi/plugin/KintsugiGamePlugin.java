package sozo.kintsugi.plugin;

import java.util.List;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.GameProfile;
import sozo.plugin.api.SozoGamePlugin;

/**
 * Kintsugi-aware {@link SozoGamePlugin} extension contributing concrete {@link GameProfile}s and
 * optional {@link sozo.kintsugi.profile.RegionCodec} / {@link
 * sozo.kintsugi.profile.LiftContributor} registrations.
 */
public interface KintsugiGamePlugin extends SozoGamePlugin {

  /** All {@link GameProfile} revisions contributed by this game plugin. */
  List<GameProfile> gameProfiles();

  /** Optional hook to register game-specific region codecs or lift contributors. */
  default void registerCodecs(CodecRegistry.Builder builder) {}
}
