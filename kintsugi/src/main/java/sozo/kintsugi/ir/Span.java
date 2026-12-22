package sozo.kintsugi.ir;

import java.util.Objects;

/**
 * Contiguous slice {@code [offset, offset + length)} in a headerless SNES ROM image.
 *
 * <p>To convert to Sylph's inclusive convention, use {@link #endInclusive()} ({@code offset +
 * length - 1}).
 */
public record Span(int offset, int length, String busAddr) {
  public Span {
    if (offset < 0) {
      throw new IllegalArgumentException("Negative span offset: " + offset);
    }
    if (length < 0) {
      throw new IllegalArgumentException("Negative span length: " + length);
    }
    Objects.requireNonNull(busAddr, "busAddr");
  }

  /** Creates a span deriving {@code busAddr} from {@code busView}. */
  public static Span of(int offset, int length, BusView busView) {
    Objects.requireNonNull(busView, "busView");
    return new Span(offset, length, busView.formatBusAddr(offset));
  }

  public int endExclusive() {
    return offset + length;
  }

  public int endInclusive() {
    return offset + length - 1;
  }
}
