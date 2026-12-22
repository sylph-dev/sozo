package sozo.kintsugi.mod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Thrown when a mod fails validation, dependency resolution, or application (incl. conflicts). */
public final class ModException extends RuntimeException {
  private static final long serialVersionUID = 1L;
  private final List<ModConflict> conflicts;

  public ModException(String message) {
    super(message);
    this.conflicts = Collections.emptyList();
  }

  public ModException(String message, Throwable cause) {
    super(message, cause);
    this.conflicts = Collections.emptyList();
  }

  public ModException(String message, List<ModConflict> conflicts) {
    super(message);
    this.conflicts =
        conflicts == null
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(conflicts));
  }

  public List<ModConflict> conflicts() {
    return conflicts;
  }
}
