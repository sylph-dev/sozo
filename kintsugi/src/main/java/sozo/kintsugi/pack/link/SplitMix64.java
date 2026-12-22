package sozo.kintsugi.pack.link;

import java.util.List;

/**
 * Portable, deterministic 64-bit SplitMix64 PRNG (Android API 1+ safe, zero external dependencies).
 *
 * <p>Used exclusively when {@link LinkOptions#shuffleSeed()} is set so every seed yields
 * bit-identical placement and gap-fill bytes across all JVM and Android runtimes.
 */
final class SplitMix64 {
  private long state;

  SplitMix64(long seed) {
    this.state = seed;
  }

  long nextLong() {
    long z = (state += 0x9E3779B97F4A7C15L);
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }

  /** Returns a uniformly distributed int in {@code [0, bound)} via unbiased rejection sampling. */
  int nextInt(int bound) {
    if (bound <= 0) {
      throw new IllegalArgumentException("bound must be > 0: " + bound);
    }
    long uBound = bound;
    if ((uBound & (uBound - 1L)) == 0L) {
      return (int) (nextLong() & (uBound - 1L));
    }
    long threshold = (1L << 32) % uBound;
    while (true) {
      long r = nextLong() & 0xFFFFFFFFL;
      if (r >= threshold) {
        return (int) (r % uBound);
      }
    }
  }

  /** Fills {@code dst[offset .. offset + length)} with deterministic pseudo-random bytes. */
  void nextBytes(byte[] dst, int offset, int length) {
    int i = offset;
    int end = offset + length;
    while (i + 8 <= end) {
      long v = nextLong();
      dst[i] = (byte) v;
      dst[i + 1] = (byte) (v >>> 8);
      dst[i + 2] = (byte) (v >>> 16);
      dst[i + 3] = (byte) (v >>> 24);
      dst[i + 4] = (byte) (v >>> 32);
      dst[i + 5] = (byte) (v >>> 40);
      dst[i + 6] = (byte) (v >>> 48);
      dst[i + 7] = (byte) (v >>> 56);
      i += 8;
    }
    if (i < end) {
      long v = nextLong();
      while (i < end) {
        dst[i++] = (byte) v;
        v >>>= 8;
      }
    }
  }

  /** In-place deterministic Fisher-Yates shuffle. */
  <T> void shuffle(List<T> list) {
    for (int i = list.size() - 1; i > 0; i--) {
      int j = nextInt(i + 1);
      if (i != j) {
        T tmp = list.get(i);
        list.set(i, list.get(j));
        list.set(j, tmp);
      }
    }
  }
}
