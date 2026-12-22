package sozo.kintsugi.profile;

import java.io.IOException;
import java.util.List;

/**
 * Optional multi-region lift hook allowing milestone codecs (e.g., M3 bank-grouped {@code .kasm},
 * M1 60-sample split-bank BRR chains, M2 cross-region map bundles) to claim a group of {@link
 * RegionDef}s without modifying M0 core {@code ProjectLifter}.
 *
 * <p>Unclaimed regions fall through to per-region {@link RegionCodec} dispatch.
 */
public interface LiftContributor {
  String id();

  /** Lower numbers execute earlier; ties break lexicographically by {@link #id()}. */
  default int priority() {
    return 100;
  }

  /** Returns {@code true} if this contributor handles lifting {@code region}. */
  boolean claims(RegionDef region, GameProfile profile);

  /** Lifts all regions claimed by this contributor (sorted by offset, then id). */
  void liftClaimed(List<RegionDef> claimedRegions, LiftContext ctx) throws IOException;
}
