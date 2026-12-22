package sozo.kintsugi.pack.link;

import sozo.kintsugi.ir.BusView;

/** Resolved physical and SNES bus address of a linked {@code Symbol}. */
public record ResolvedSymbol(
    String id,
    String atomId,
    int localOffset,
    int fileOffset,
    BusView defaultBusView,
    int defaultSnes24,
    boolean exported) {}
