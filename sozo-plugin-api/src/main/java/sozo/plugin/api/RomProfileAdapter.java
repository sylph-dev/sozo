package sozo.plugin.api;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Required per-game capability describing ROM mapping, default size, header location, memory pools,
 * and registered compression codecs.
 */
public interface RomProfileAdapter {

  /** SNES cartridge memory mapper (e.g. {@link RomMapper#FAST_HIROM}). */
  RomMapper mapper();

  /** Default physical ROM size in bytes (e.g. {@code 0x200000} for 2 MiB, {@code 0x280000} for 2.5 MiB). */
  int defaultRomSizeBytes();

  /** Byte offset of the 32-byte SNES internal ROM header in a headerless ROM. */
  default int snesHeaderOffset() {
    return mapper().headerOffset();
  }

  /** Memory pools available for linking and bank partitioning. */
  List<MemoryPoolSpec> memoryPools();

  /** Compression codecs indexed by {@link CompressionCodec#id()}. */
  Map<String, CompressionCodec> codecs();

  /** Looks up a registered compression codec by ID. */
  default Optional<CompressionCodec> codec(String codecId) {
    return Optional.ofNullable(codecs().get(codecId));
  }
}
