package sozo.luascript.names;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Clean-room standard SNES hardware I/O register lookup mapping between 16-bit bus addresses
 * ({@code $2100..$2183}, {@code $4200..$437F}) and symbolic {@code ppu.*}, {@code dma.*}, and
 * {@code hdma.*} names.
 *
 * <p>Pure Java 17 / Android API 28+ compatible.
 */
public final class SnesHardwareRegs {

  /** Symbolic hardware register descriptor. */
  public record RegSpec(int addr16, String namespace, String field, boolean readOnly, boolean writeOnly) {
    public String fullName() {
      return namespace + "." + field;
    }
  }

  private static final Map<Integer, RegSpec> BY_ADDR;
  private static final Map<String, RegSpec> BY_NAME;

  static {
    Map<Integer, RegSpec> byAddr = new LinkedHashMap<>();
    Map<String, RegSpec> byName = new LinkedHashMap<>();

    // PPU registers $2100..$213F
    reg(byAddr, byName, 0x2100, "ppu", "inidisp", false, true);
    reg(byAddr, byName, 0x2101, "ppu", "obsel", false, true);
    reg(byAddr, byName, 0x2102, "ppu", "oamaddl", false, true);
    reg(byAddr, byName, 0x2103, "ppu", "oamaddh", false, true);
    reg(byAddr, byName, 0x2104, "ppu", "oamdata", false, true);
    reg(byAddr, byName, 0x2105, "ppu", "bgmode", false, true);
    reg(byAddr, byName, 0x2106, "ppu", "mosaic", false, true);
    reg(byAddr, byName, 0x2107, "ppu", "bg1sc", false, true);
    reg(byAddr, byName, 0x2108, "ppu", "bg2sc", false, true);
    reg(byAddr, byName, 0x2109, "ppu", "bg3sc", false, true);
    reg(byAddr, byName, 0x210A, "ppu", "bg4sc", false, true);
    reg(byAddr, byName, 0x210B, "ppu", "bg12nba", false, true);
    reg(byAddr, byName, 0x210C, "ppu", "bg34nba", false, true);
    reg(byAddr, byName, 0x210D, "ppu", "bg1hofs", false, true);
    reg(byAddr, byName, 0x210E, "ppu", "bg1vofs", false, true);
    reg(byAddr, byName, 0x210F, "ppu", "bg2hofs", false, true);
    reg(byAddr, byName, 0x2110, "ppu", "bg2vofs", false, true);
    reg(byAddr, byName, 0x2111, "ppu", "bg3hofs", false, true);
    reg(byAddr, byName, 0x2112, "ppu", "bg3vofs", false, true);
    reg(byAddr, byName, 0x2113, "ppu", "bg4hofs", false, true);
    reg(byAddr, byName, 0x2114, "ppu", "bg4vofs", false, true);
    reg(byAddr, byName, 0x2115, "ppu", "vmain", false, true);
    reg(byAddr, byName, 0x2116, "ppu", "vmaddl", false, true);
    reg(byAddr, byName, 0x2117, "ppu", "vmaddh", false, true);
    reg(byAddr, byName, 0x2118, "ppu", "vmdatal", false, true);
    reg(byAddr, byName, 0x2119, "ppu", "vmdatah", false, true);
    reg(byAddr, byName, 0x211A, "ppu", "m7sel", false, true);
    reg(byAddr, byName, 0x211B, "ppu", "m7a", false, true);
    reg(byAddr, byName, 0x211C, "ppu", "m7b", false, true);
    reg(byAddr, byName, 0x211D, "ppu", "m7c", false, true);
    reg(byAddr, byName, 0x211E, "ppu", "m7d", false, true);
    reg(byAddr, byName, 0x211F, "ppu", "m7x", false, true);
    reg(byAddr, byName, 0x2120, "ppu", "m7y", false, true);
    reg(byAddr, byName, 0x2121, "ppu", "cgadd", false, true);
    reg(byAddr, byName, 0x2122, "ppu", "cgdata", false, true);
    reg(byAddr, byName, 0x2123, "ppu", "w12sel", false, true);
    reg(byAddr, byName, 0x2124, "ppu", "w34sel", false, true);
    reg(byAddr, byName, 0x2125, "ppu", "wobjsel", false, true);
    reg(byAddr, byName, 0x2126, "ppu", "wh0", false, true);
    reg(byAddr, byName, 0x2127, "ppu", "wh1", false, true);
    reg(byAddr, byName, 0x2128, "ppu", "wh2", false, true);
    reg(byAddr, byName, 0x2129, "ppu", "wh3", false, true);
    reg(byAddr, byName, 0x212A, "ppu", "wbglog", false, true);
    reg(byAddr, byName, 0x212B, "ppu", "wobjlog", false, true);
    reg(byAddr, byName, 0x212C, "ppu", "tm", false, true);
    reg(byAddr, byName, 0x212D, "ppu", "ts", false, true);
    reg(byAddr, byName, 0x212E, "ppu", "tmw", false, true);
    reg(byAddr, byName, 0x212F, "ppu", "tsw", false, true);
    reg(byAddr, byName, 0x2130, "ppu", "cgwsel", false, true);
    reg(byAddr, byName, 0x2131, "ppu", "cgadsub", false, true);
    reg(byAddr, byName, 0x2132, "ppu", "coldata", false, true);
    reg(byAddr, byName, 0x2133, "ppu", "setini", false, true);
    reg(byAddr, byName, 0x2134, "ppu", "mpyl", true, false);
    reg(byAddr, byName, 0x2135, "ppu", "mpym", true, false);
    reg(byAddr, byName, 0x2136, "ppu", "mpyh", true, false);
    reg(byAddr, byName, 0x2137, "ppu", "slhv", true, false);
    reg(byAddr, byName, 0x2138, "ppu", "oamdataread", true, false);
    reg(byAddr, byName, 0x2139, "ppu", "vmdatalread", true, false);
    reg(byAddr, byName, 0x213A, "ppu", "vmdatahread", true, false);
    reg(byAddr, byName, 0x213B, "ppu", "cgdataread", true, false);
    reg(byAddr, byName, 0x213C, "ppu", "ophct", true, false);
    reg(byAddr, byName, 0x213D, "ppu", "opvct", true, false);
    reg(byAddr, byName, 0x213E, "ppu", "stat77", true, false);
    reg(byAddr, byName, 0x213F, "ppu", "stat78", true, false);
    reg(byAddr, byName, 0x2180, "ppu", "wmdata", false, false);
    reg(byAddr, byName, 0x2181, "ppu", "wmaddl", false, true);
    reg(byAddr, byName, 0x2182, "ppu", "wmaddm", false, true);
    reg(byAddr, byName, 0x2183, "ppu", "wmaddh", false, true);

    // CPU hardware I/O registers $4200..$421F
    reg(byAddr, byName, 0x4200, "ppu", "nmitimen", false, true);
    reg(byAddr, byName, 0x4201, "ppu", "wrio", false, true);
    reg(byAddr, byName, 0x4202, "ppu", "wrmpya", false, true);
    reg(byAddr, byName, 0x4203, "ppu", "wrmpyb", false, true);
    reg(byAddr, byName, 0x4204, "ppu", "wrdivl", false, true);
    reg(byAddr, byName, 0x4205, "ppu", "wrdivh", false, true);
    reg(byAddr, byName, 0x4206, "ppu", "wrdivb", false, true);
    reg(byAddr, byName, 0x4207, "ppu", "htimel", false, true);
    reg(byAddr, byName, 0x4208, "ppu", "htimeh", false, true);
    reg(byAddr, byName, 0x4209, "ppu", "vtimel", false, true);
    reg(byAddr, byName, 0x420A, "ppu", "vtimeh", false, true);
    reg(byAddr, byName, 0x420B, "dma", "enable", false, true);
    reg(byAddr, byName, 0x420C, "hdma", "enable", false, true);
    reg(byAddr, byName, 0x420D, "ppu", "memsel", false, true);
    reg(byAddr, byName, 0x4210, "ppu", "rdnmi", true, false);
    reg(byAddr, byName, 0x4211, "ppu", "timeup", true, false);
    reg(byAddr, byName, 0x4212, "ppu", "hvbjoy", true, false);
    reg(byAddr, byName, 0x4213, "ppu", "rdio", true, false);
    reg(byAddr, byName, 0x4214, "ppu", "rddivl", true, false);
    reg(byAddr, byName, 0x4215, "ppu", "rddivh", true, false);
    reg(byAddr, byName, 0x4216, "ppu", "rdmpyl", true, false);
    reg(byAddr, byName, 0x4217, "ppu", "rdmpyh", true, false);
    reg(byAddr, byName, 0x4218, "ppu", "joy1l", true, false);
    reg(byAddr, byName, 0x4219, "ppu", "joy1h", true, false);
    reg(byAddr, byName, 0x421A, "ppu", "joy2l", true, false);
    reg(byAddr, byName, 0x421B, "ppu", "joy2h", true, false);

    // DMA / HDMA channels 0..7 ($43x0..$43xA)
    String[] dmaFields = {
      "dmap", "bbad", "a1tl", "a1th", "a1tb", "dasl", "dash", "dasb", "a2al", "a2ah", "nltr"
    };
    for (int ch = 0; ch < 8; ch++) {
      for (int off = 0; off < dmaFields.length; off++) {
        int addr = 0x4300 + (ch << 4) + off;
        String field = "ch" + ch + "_" + dmaFields[off];
        RegSpec dmaSpec = new RegSpec(addr, "dma", field, false, false);
        byAddr.put(Integer.valueOf(addr), dmaSpec);
        byName.put(dmaSpec.fullName(), dmaSpec);
        byName.put("hdma." + field, dmaSpec);
      }
    }

    BY_ADDR = Collections.unmodifiableMap(byAddr);
    BY_NAME = Collections.unmodifiableMap(byName);
  }

  private SnesHardwareRegs() {}

  private static void reg(
      Map<Integer, RegSpec> byAddr,
      Map<String, RegSpec> byName,
      int addr16,
      String ns,
      String field,
      boolean ro,
      boolean wo) {
    RegSpec spec = new RegSpec(addr16 & 0xFFFF, ns, field, ro, wo);
    byAddr.put(Integer.valueOf(addr16 & 0xFFFF), spec);
    byName.put(spec.fullName(), spec);
  }

  /** Looks up the canonical register descriptor by 16-bit bus address, or {@code null}. */
  public static RegSpec byAddr(int addr16) {
    return BY_ADDR.get(Integer.valueOf(addr16 & 0xFFFF));
  }

  /** Looks up a register descriptor by {@code "ppu.tm"}, {@code "dma.enable"}, etc., or {@code null}. */
  public static RegSpec byFullName(String fullName) {
    if (fullName == null) {
      return null;
    }
    return BY_NAME.get(fullName.toLowerCase(Locale.ROOT));
  }

  /** Convenience lookup by module + field name. */
  public static RegSpec byModuleField(String module, String field) {
    if (module == null || field == null) {
      return null;
    }
    return byFullName(module + "." + field);
  }
}
