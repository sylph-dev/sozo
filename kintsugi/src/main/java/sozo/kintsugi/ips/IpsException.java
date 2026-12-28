package sozo.kintsugi.ips;

/** Thrown when decoding, validating, encoding, or applying a malformed or oversized IPS patch. */
public final class IpsException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public IpsException(String message) {
    super(message);
  }

  public IpsException(String message, Throwable cause) {
    super(message, cause);
  }
}
