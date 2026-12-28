package sozo.plugin.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Optional capability adapter that lifts game-specific audio track metadata into Sozo's canonical
 * audio IR and optionally exports standalone SPC snapshots or rendered WAV audio.
 */
public interface AudioLiftAdapter {

  /** Game-agnostic canonical audio track IR. */
  record AudioTrackIr(
      String trackId,
      String title,
      String kind, // e.g. "bgm", "sfx", "brr", "voice"
      int romOffset,
      int byteLength,
      double durationSeconds,
      boolean loops,
      Map<String, String> metadata) {
    public AudioTrackIr {
      Objects.requireNonNull(trackId, "trackId");
      Objects.requireNonNull(title, "title");
      Objects.requireNonNull(kind, "kind");
      if (romOffset < 0) {
        throw new IllegalArgumentException("romOffset must be >= 0: " + romOffset);
      }
      if (byteLength < 0) {
        throw new IllegalArgumentException("byteLength must be >= 0: " + byteLength);
      }
      if (!Double.isFinite(durationSeconds) || durationSeconds < 0.0) {
        throw new IllegalArgumentException(
            "durationSeconds must be finite and >= 0: " + durationSeconds);
      }
      if (durationSeconds == 0.0) {
        durationSeconds = 0.0;
      }
      metadata =
          metadata == null
              ? Collections.emptyMap()
              : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
  }

  /** Lists addressable audio track IDs in the given headerless ROM. */
  List<String> listTrackIds(byte[] headerlessRom);

  /** Lifts a single audio track from {@code headerlessRom} into canonical {@link AudioTrackIr}. */
  AudioTrackIr liftTrack(byte[] headerlessRom, String trackId);

  /** Optionally exports a standalone SPC snapshot ({@code .spc}) for {@code trackId}. */
  default Optional<byte[]> exportSpc(byte[] headerlessRom, String trackId) {
    return Optional.empty();
  }

  /** Optionally renders {@code trackId} as WAV audio for {@code durationSeconds} seconds. */
  default Optional<byte[]> renderWav(byte[] headerlessRom, String trackId, int durationSeconds) {
    return Optional.empty();
  }
}
