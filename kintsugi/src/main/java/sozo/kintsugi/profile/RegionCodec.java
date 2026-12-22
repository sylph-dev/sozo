package sozo.kintsugi.profile;

import java.io.IOException;
import sozo.kintsugi.ir.Atom;

/**
 * Plug-in codec SPI used by {@code lift} and {@code pack} for single-region codecs (M0 opaque plus
 * M1/M2/M3 typed codecs).
 *
 * <p>Implementations must be deterministic (R5) and Android API 28+ safe (R8).
 */
public interface RegionCodec {
  /** Stable codec identifier stored in {@link RegionDef#codec()} and {@link Atom#codec()}. */
  String id();

  /**
   * Returns {@code true} when encoding is 1-to-1 (e.g., {@code opaque} or {@code kasm}), so clean
   * atoms re-encode and verify against {@link Atom#origRawSha256()} instead of passing through raw
   * sidecar bytes. Returns {@code false} for non-injective codecs (e.g., LZSS, dictionary text).
   */
  boolean isInjective();

  /**
   * Returns {@code true} when untouched raw bytes are stored directly in the atom's {@code
   * content_ref} file rather than in {@code .kintsugi/raw.pack} (true for {@code opaque}).
   */
  default boolean rawIsContentFile() {
    return false;
  }

  /**
   * Returns {@code true} when {@link #encode} regenerates and emits the complete relocation list
   * for the encoded atom via {@link PackContext#emitRelocation} (replacing any static entries in
   * {@code relocations.json}). Codecs returning {@code false} retain static {@code
   * relocations.json} entries when encoded length is unchanged and fail closed if length changes.
   */
  default boolean emitsRelocationsOnEncode() {
    return false;
  }

  /** Lifts {@code region} from {@code ctx.rom()} and registers emitted files/atoms/symbols. */
  void lift(RegionDef region, LiftContext ctx) throws IOException;

  /**
   * Computes the canonical SHA-256 of the atom's current decoded representation for dirty-checking
   * against {@link Atom#origDecodedSha256()}.
   */
  String canonicalDecodedSha256(Atom atom, PackContext ctx) throws IOException;

  /**
   * Encodes {@code atom} back into raw SNES bytes. For injective codecs invoked on clean atoms,
   * this must reproduce {@link Atom#origRawSha256()} against original symbol addresses.
   */
  byte[] encode(Atom atom, PackContext ctx) throws IOException;
}
