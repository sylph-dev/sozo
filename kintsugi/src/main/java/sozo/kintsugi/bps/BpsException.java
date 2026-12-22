package sozo.kintsugi.bps;

/** Thrown when decoding, validating, or applying a malformed or mismatched BPS patch. */
public final class BpsException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public BpsException(String message) {
    super(message);
  }

  public BpsException(String message, Throwable cause) {
    super(message, cause);
  }
}
