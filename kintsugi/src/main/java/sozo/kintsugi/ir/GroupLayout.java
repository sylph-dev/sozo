package sozo.kintsugi.ir;

import java.util.Objects;

/** Placement constraint coupling members of a {@link Group}. */
public enum GroupLayout {
  ADJACENT("adjacent"),
  CONTIGUOUS_LO_CHAIN("contiguous_lo_chain"),
  SAME_BANK("same_bank");

  private final String wireName;

  GroupLayout(String wireName) {
    this.wireName = wireName;
  }

  public String wireName() {
    return wireName;
  }

  public static GroupLayout fromWireName(String name) {
    Objects.requireNonNull(name, "name");
    return switch (name) {
      case "adjacent" -> ADJACENT;
      case "contiguous_lo_chain" -> CONTIGUOUS_LO_CHAIN;
      case "same_bank" -> SAME_BANK;
      default -> throw new IllegalArgumentException("Unknown GroupLayout: " + name);
    };
  }
}
