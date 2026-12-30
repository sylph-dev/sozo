package sozo.sozostudio.plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import sozo.sozostudio.CrossRegionResolver;
import sozo.sozostudio.LocalizationStore;

/**
 * Read-only view of configured multi-region BYOR ROMs, optional donor project directories, and
 * cross-region import resolution supplied to {@link StudioSession} implementations via {@link
 * StudioSession#attachRegions(RegionContext)}.
 *
 * <p>Plugins should never serialize or return raw host filesystem paths from {@link
 * #romPath(String)} or {@link #projectDir(String)} in HTTP responses or tracked project manifests.
 */
public interface RegionContext {

  /** Active primary region slug (defaults to {@code "main"}). */
  String primaryRegion();

  /** Ordered list of configured region IDs (primary region first). */
  List<String> regionIds();

  /** Returns {@code true} when more than one region is configured. */
  default boolean hasMultipleRegions() {
    return regionIds().size() > 1;
  }

  /** Returns the bound local ROM path for {@code regionId}, or {@code null} if unbound. */
  Path romPath(String regionId);

  /** Returns a defensive copy of the headerless ROM bytes for {@code regionId}. */
  byte[] readRomBytes(String regionId) throws IOException;

  /** Reads a bounded, read-only slice from {@code regionId}'s headerless ROM. */
  byte[] readRomSlice(String regionId, long offset, int length) throws IOException;

  /** Returns the bound local project directory for {@code regionId}, or {@code null} if unbound. */
  Path projectDir(String regionId);

  /** Trackable BYOR {@code ir/kintsugi/localization.json} store. */
  LocalizationStore localizationStore();

  /** Shared cross-region ROM verifier and import resolver. */
  CrossRegionResolver resolver();
}
