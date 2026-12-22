package sozo.kintsugi.ir;

import java.util.Objects;

/** Bank/half-bank boundary crossing constraint enforced by the linker for an {@link Atom}. */
public enum CrossingPolicy {
  NO_HALF_BANK("NO_HALF_BANK"),
  NO_BANK("NO_BANK"),
  WRAP_LO_HALF("WRAP_LO_HALF"),
  ANY("ANY");

  private final String wireName;

  CrossingPolicy(String wireName) {
    this.wireName = wireName;
  }

  public String wireName() {
    return wireName;
  }

  public static CrossingPolicy fromWireName(String name) {
    Objects.requireNonNull(name, "name");
    return switch (name) {
      case "NO_HALF_BANK" -> NO_HALF_BANK;
      case "NO_BANK" -> NO_BANK;
      case "WRAP_LO_HALF" -> WRAP_LO_HALF;
      case "ANY" -> ANY;
      default -> throw new IllegalArgumentException("Unknown CrossingPolicy: " + name);
    };
  }
}
