package sozo.kintsugi.bps;

/** Parsed header, footer CRC-32s, and action statistics for a BPS v1 patch file. */
public record BpsHeader(
    long sourceSize,
    long targetSize,
    String metadata,
    int sourceCrc32,
    int targetCrc32,
    int patchCrc32,
    int sourceReadOps,
    int targetReadOps,
    int sourceCopyOps,
    int targetCopyOps,
    long targetReadBytes) {}
