package sozo.kintsugi.ir;

/** Whether an {@link Atom} may move away from its original ROM offset during packing. */
public enum Relocatability {
  TRUE,
  FALSE,
  VIA_GROUP;

  public static final String WIRE_VIA_GROUP = "via_group";
}
