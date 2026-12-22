package sozo.kintsugi.pack.link;

/** Thrown when whole-ROM linking fails (overflow, overlap, gap, or relocation invariant error). */
public final class LinkException extends IllegalStateException {
  private static final long serialVersionUID = 1L;

  public LinkException(String message) {
    super(message);
  }

  public LinkException(String message, Throwable cause) {
    super(message, cause);
  }
}
