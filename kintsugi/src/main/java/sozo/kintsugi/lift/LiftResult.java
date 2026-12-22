package sozo.kintsugi.lift;

import java.nio.file.Path;
import sozo.kintsugi.ir.Manifest;

/** Outcome metadata returned by {@link ProjectLifter}. */
public record LiftResult(
    Path outputDir, Manifest manifest, int atomCount, int fileCount, boolean wroteRawCache) {}
