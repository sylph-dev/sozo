/**
 * Standalone Lifted Format v0 runtime bundle ({@code .kgb}) container and binary chunk codecs
 * ({@code docs/research/00-format-recommendation.md} §3.6).
 *
 * <p>Uncompressed, 8-byte-aligned, strictly deterministic, little-endian, read via {@link
 * java.nio.channels.FileChannel} positional reads by default (with optional {@code mmap} view),
 * validated by {@link java.util.zip.CRC32} (Android API 1+), and Android API 28+ safe with zero
 * third-party runtime dependencies.
 */
package sozo.kintsugi.bundle;
