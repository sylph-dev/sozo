package sozo.plugin.api;

import java.util.Objects;

/**
 * Pluggable ROM compression codec (e.g. LZSS, LZ77, RLE, Huffman).
 *
 * <p>Implementations must be stateless and thread-safe.
 */
public interface CompressionCodec {

  /** Decompression result carrying both the uncompressed payload and input bytes consumed. */
  record DecompressResult(byte[] data, int compressedBytesConsumed) {
    public DecompressResult {
      Objects.requireNonNull(data, "data");
      if (compressedBytesConsumed < 0) {
        throw new IllegalArgumentException(
            "compressedBytesConsumed must be >= 0: " + compressedBytesConsumed);
      }
    }
  }

  /** Stable codec identifier (e.g. {@code "lzss-ring"}, {@code "lz77-block"}). */
  String id();

  /** Decompresses a stream starting at {@code offset} inside {@code romData}. */
  DecompressResult decompressWithLength(byte[] romData, int offset);

  /** Convenience wrapper returning only the decompressed bytes. */
  default byte[] decompress(byte[] romData, int offset) {
    return decompressWithLength(romData, offset).data();
  }

  /** Compresses {@code rawData} into a valid stream decodable by {@link #decompress(byte[], int)}. */
  byte[] compress(byte[] rawData);
}
