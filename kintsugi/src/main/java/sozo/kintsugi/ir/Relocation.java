package sozo.kintsugi.ir;

import java.util.Objects;

/**
 * Typed symbolic relocation site recorded at {@code (atomId, siteOffset)} for opaque or
 * un-re-encoded atoms (dirty structured atoms regenerate relocations from anchors in stage 2).
 */
public record Relocation(
    String atomId,
    int siteOffset,
    RelocKind kind,
    String targetSymbol,
    int addend,
    BusView busView,
    Integer expectedBank,
    Integer sentinel,
    String encodingVariant) {
  public static final String VARIANT_VPTR_DIRECT = "vptr_direct";
  public static final String VARIANT_VPTR_VIRTUAL = "vptr_virtual";
  /**
   * Enforces that a bank-coupled 16-bit relocation resolves into the placed canonical bank of its
   * owning site atom (even when that site atom or bank clone moved from its lifted origin bank).
   */
  public static final String VARIANT_SITE_BANK = "site_bank";

  public Relocation {
    Objects.requireNonNull(atomId, "atomId");
    if (atomId.isEmpty()) {
      throw new IllegalArgumentException("Empty relocation atomId");
    }
    if (siteOffset < 0) {
      throw new IllegalArgumentException("Negative siteOffset: " + siteOffset);
    }
    Objects.requireNonNull(kind, "kind");
    if (targetSymbol == null && kind != RelocKind.PTR16_SENTINEL) {
      throw new IllegalArgumentException("Non-sentinel relocation requires targetSymbol");
    }
    Objects.requireNonNull(busView, "busView");
    if (expectedBank != null && (expectedBank < 0 || expectedBank > 0xFF)) {
      throw new IllegalArgumentException("expectedBank out of range: " + expectedBank);
    }
    if (sentinel != null && (sentinel < 0 || sentinel > 0xFFFF)) {
      throw new IllegalArgumentException("sentinel out of range: " + sentinel);
    }
    if (encodingVariant != null
        && !VARIANT_VPTR_DIRECT.equals(encodingVariant)
        && !VARIANT_VPTR_VIRTUAL.equals(encodingVariant)
        && !VARIANT_SITE_BANK.equals(encodingVariant)) {
      throw new IllegalArgumentException("Unknown encodingVariant: " + encodingVariant);
    }
  }
}
