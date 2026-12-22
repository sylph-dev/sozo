package sozo.kintsugi.mod;

/** Records an unordered overlapping modification between two mod packages. */
public record ModConflict(
    String modA, String modB, String targetPath, String keyOrPointer, String detail) {}
