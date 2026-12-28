package sozo.kintsugi.ips;

/**
 * Parsed structural summary for an IPS patch file.
 *
 * @param literalHunks number of non-RLE literal data records
 * @param rleHunks number of RLE fill records ({@code size == 0})
 * @param totalWrittenBytes sum of bytes written across all literal and RLE records
 * @param minTargetSize highest end offset written by any record ({@code 0} if empty)
 * @param truncateSize optional 3-byte truncation length following {@code EOF}, or {@code -1} if
 *     absent
 */
public record IpsHeader(
    int literalHunks,
    int rleHunks,
    long totalWrittenBytes,
    int minTargetSize,
    int truncateSize) {

  /** Returns the total number of records (literal + RLE). */
  public int totalHunks() {
    return literalHunks + rleHunks;
  }

  /** Returns {@code true} if the patch carries an explicit 3-byte truncation suffix. */
  public boolean hasTruncation() {
    return truncateSize >= 0;
  }
}
