package sozo.kintsugi.pack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Structured report returned by {@link ProjectVerifier}. */
public record VerifyResult(
    boolean ok,
    List<String> errors,
    String inventorySha256,
    String packedRomSha256,
    boolean allClean) {
  public VerifyResult {
    errors =
        errors == null
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(errors));
  }

  public static VerifyResult failure(List<String> errors) {
    Objects.requireNonNull(errors, "errors");
    return new VerifyResult(false, errors, null, null, false);
  }
}
