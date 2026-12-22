package sozo.kintsugi.pack.link;

import java.util.List;
import java.util.Map;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocation;

/**
 * Applies all 12 {@link RelocKind}s against an assembled ROM buffer, enforcing {@code
 * expected_bank}, same-bank, sentinel, and signed-displacement invariants.
 */
final class RelocationPatcher {
  private static final int TWO_MIB = 0x200000;
  private static final int MAX_HIROM_BYTES = 0x400000;

  private RelocationPatcher() {}

  /**
   * Patches a single {@link Relocation} into {@code rom}.
   *
   * @param overflowingRel8Indices optional collector; when non-null, an out-of-range {@link
   *     RelocKind#REL8} appends {@code relIndex} and returns {@code false} instead of throwing
   * @return {@code true} if at least one byte in {@code rom} changed value
   */
  static boolean patch(
      byte[] rom,
      PlacedAtom siteAtom,
      int relIndex,
      Relocation rel,
      Map<String, ResolvedSymbol> symbols,
      List<String> warnings,
      List<Integer> overflowingRel8Indices) {
    int width = rel.kind().widthBytes();
    if (rel.siteOffset() < 0 || rel.siteOffset() + width > siteAtom.length()) {
      throw new LinkException(
          "Relocation "
              + rel.kind().wireName()
              + " at "
              + rel.atomId()
              + "+"
              + HexUtil.formatOffset(rel.siteOffset())
              + " (width "
              + width
              + ") exceeds atom length "
              + siteAtom.length());
    }

    int siteFileOffset = siteAtom.localToFileOffset(rel.siteOffset());
    if (rel.kind() == RelocKind.PTR16_SENTINEL && rel.targetSymbol() == null) {
      if (rel.sentinel() == null) {
        throw new LinkException(
            "PTR16_SENTINEL at "
                + describeSite(rel, siteFileOffset)
                + " has null targetSymbol and null sentinel");
      }
      return writeLe(rom, siteAtom, rel.siteOffset(), rel.sentinel(), 2);
    }

    ResolvedSymbol sym = symbols.get(rel.targetSymbol());
    if (sym == null) {
      throw new LinkException(
          "Unresolved target symbol '"
              + rel.targetSymbol()
              + "' referenced by "
              + describeSite(rel, siteFileOffset));
    }

    return switch (rel.kind()) {
      case ABS16, ABS16_OFFSET -> {
        int base = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        checkExpectedBank(rel, (base >>> 16) & 0xFF, siteFileOffset);
        int eff = (base & 0xFFFF) + rel.addend();
        if (eff < 0 || eff > 0xFFFF) {
          throw new LinkException(
              rel.kind().wireName()
                  + " at "
                  + describeSite(rel, siteFileOffset)
                  + " wraps 16-bit bank offset: "
                  + HexUtil.formatBusAddr(base)
                  + " + "
                  + rel.addend());
        }
        yield writeLe(rom, siteAtom, rel.siteOffset(), eff, 2);
      }
      case PTR16_SENTINEL -> {
        int base = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        checkExpectedBank(rel, (base >>> 16) & 0xFF, siteFileOffset);
        int eff = (base & 0xFFFF) + rel.addend();
        if (eff < 0 || eff > 0xFFFF) {
          throw new LinkException(
              "PTR16_SENTINEL at "
                  + describeSite(rel, siteFileOffset)
                  + " wraps 16-bit bank offset: "
                  + HexUtil.formatBusAddr(base)
                  + " + "
                  + rel.addend());
        }
        if (rel.sentinel() != null && eff == rel.sentinel()) {
          throw new LinkException(
              "PTR16_SENTINEL at "
                  + describeSite(rel, siteFileOffset)
                  + " collided with sentinel value "
                  + HexUtil.formatU16(rel.sentinel()));
        }
        yield writeLe(rom, siteAtom, rel.siteOffset(), eff, 2);
      }
      case LONG24, LONG24_OFFSET -> {
        int base = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        long effLong = (long) base + rel.addend();
        if (effLong < 0 || effLong > 0xFFFFFFL) {
          throw new LinkException(
              rel.kind().wireName()
                  + " at "
                  + describeSite(rel, siteFileOffset)
                  + " overflows 24-bit SNES address: "
                  + HexUtil.formatBusAddr(base)
                  + " + "
                  + rel.addend());
        }
        int eff = (int) effLong;
        checkExpectedBank(rel, (eff >>> 16) & 0xFF, siteFileOffset);
        yield writeLe(rom, siteAtom, rel.siteOffset(), eff, 3);
      }
      case BYTE_LO -> {
        int base = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        checkExpectedBank(rel, (base >>> 16) & 0xFF, siteFileOffset);
        int val = (base + rel.addend()) & 0xFF;
        yield writeLe(rom, siteAtom, rel.siteOffset(), val, 1);
      }
      case BYTE_HI -> {
        int base = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        checkExpectedBank(rel, (base >>> 16) & 0xFF, siteFileOffset);
        int val = ((base + rel.addend()) >>> 8) & 0xFF;
        yield writeLe(rom, siteAtom, rel.siteOffset(), val, 1);
      }
      case BANK8 -> {
        int base = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        int bank = (base >>> 16) & 0xFF;
        checkExpectedBank(rel, bank, siteFileOffset);
        yield writeLe(rom, siteAtom, rel.siteOffset(), bank, 1);
      }
      case BANK16_ZEXT -> {
        int base = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        int bank = (base >>> 16) & 0xFF;
        checkExpectedBank(rel, bank, siteFileOffset);
        yield writeLe(rom, siteAtom, rel.siteOffset(), bank, 2);
      }
      case VIRTUAL_PTR24 -> {
        long effFileLong = (long) sym.fileOffset() + rel.addend();
        if (effFileLong < 0 || effFileLong >= MAX_HIROM_BYTES) {
          throw new LinkException(
              "VIRTUAL_PTR24 at "
                  + describeSite(rel, siteFileOffset)
                  + " target file offset out of 4 MiB HiROM range: "
                  + effFileLong);
        }
        int effFile = (int) effFileLong;
        boolean wantVirtual = Relocation.VARIANT_VPTR_VIRTUAL.equals(rel.encodingVariant());
        boolean useVirtual = wantVirtual && effFile < TWO_MIB;
        if (wantVirtual && !useVirtual && warnings != null) {
          warnings.add(
              "Auto-upgraded VIRTUAL_PTR24 at "
                  + describeSite(rel, siteFileOffset)
                  + " from vptr_virtual to vptr_direct for expanded target "
                  + HexUtil.formatOffset(effFile));
        }
        boolean isHi = (effFile & 0xFFFF) >= FreeSpacePool.HALF_BANK;
        boolean fastHiMirror =
            rel.busView() == BusView.FAST_HI
                || (isHi && rel.busView() != BusView.HIROM_FULL);
        int packed = encodeVirtualPtr(effFile, fastHiMirror, useVirtual);
        checkExpectedBank(rel, (packed >>> 16) & 0xFF, siteFileOffset);
        yield writeLe(rom, siteAtom, rel.siteOffset(), packed, 3);
      }
      case REL8 -> {
        int targetSnes = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        int siteSnes = toSnes24(rel.busView(), siteFileOffset, rel, siteFileOffset);
        int targetBank = (targetSnes >>> 16) & 0xFF;
        int siteBank = (siteSnes >>> 16) & 0xFF;
        if (targetBank != siteBank) {
          throw new LinkException(
              "REL8 at "
                  + describeSite(rel, siteFileOffset)
                  + " crosses bank from "
                  + HexUtil.formatU8(siteBank)
                  + " to "
                  + HexUtil.formatU8(targetBank));
        }
        checkExpectedBank(rel, targetBank, siteFileOffset);
        int targetAddr = (targetSnes & 0xFFFF) + rel.addend();
        int delta = targetAddr - ((siteSnes & 0xFFFF) + 1);
        if (delta < -128 || delta > 127) {
          if (overflowingRel8Indices != null) {
            overflowingRel8Indices.add(relIndex);
            yield false;
          }
          throw new LinkException(
              "REL8 overflow ("
                  + delta
                  + ") at "
                  + describeSite(rel, siteFileOffset)
                  + " targeting '"
                  + rel.targetSymbol()
                  + "' (enable relaxBranches to convert to BRL)");
        }
        yield writeLe(rom, siteAtom, rel.siteOffset(), delta & 0xFF, 1);
      }
      case REL16 -> {
        int targetSnes = toSnes24(rel.busView(), sym.fileOffset(), rel, siteFileOffset);
        int siteSnes = toSnes24(rel.busView(), siteFileOffset, rel, siteFileOffset);
        int targetBank = (targetSnes >>> 16) & 0xFF;
        int siteBank = (siteSnes >>> 16) & 0xFF;
        if (targetBank != siteBank) {
          throw new LinkException(
              "REL16 at "
                  + describeSite(rel, siteFileOffset)
                  + " crosses bank from "
                  + HexUtil.formatU8(siteBank)
                  + " to "
                  + HexUtil.formatU8(targetBank));
        }
        checkExpectedBank(rel, targetBank, siteFileOffset);
        int targetAddr = (targetSnes & 0xFFFF) + rel.addend();
        int delta = targetAddr - ((siteSnes & 0xFFFF) + 2);
        if (delta < -32768 || delta > 32767) {
          throw new LinkException(
              "REL16 overflow ("
                  + delta
                  + ") at "
                  + describeSite(rel, siteFileOffset)
                  + " targeting '"
                  + rel.targetSymbol()
                  + "'");
        }
        yield writeLe(rom, siteAtom, rel.siteOffset(), delta & 0xFFFF, 2);
      }
    };
  }

  private static int toSnes24(BusView view, int fileOffset, Relocation rel, int siteFileOffset) {
    try {
      return view.toSnes24(fileOffset);
    } catch (IllegalArgumentException e) {
      throw new LinkException(
          rel.kind().wireName()
              + " at "
              + describeSite(rel, siteFileOffset)
              + ": "
              + e.getMessage(),
          e);
    }
  }

  private static void checkExpectedBank(Relocation rel, int actualBank, int siteFileOffset) {
    if (Relocation.VARIANT_SITE_BANK.equals(rel.encodingVariant())) {
      int siteSnes = toSnes24(rel.busView(), siteFileOffset, rel, siteFileOffset);
      boolean isHiRom = rel.busView() == BusView.FAST_HI || rel.busView() == BusView.HIROM_FULL;
      int rawSiteBank = (siteSnes >>> 16) & 0xFF;
      int siteBank = isHiRom ? canonicalHiRomBank(rawSiteBank) : rawSiteBank;
      int effActual = isHiRom ? canonicalHiRomBank(actualBank) : actualBank;
      if (effActual != siteBank) {
        throw new LinkException(
            rel.kind().wireName()
                + " at "
                + describeSite(rel, siteFileOffset)
                + " expected site bank "
                + HexUtil.formatU8(siteBank)
                + " but resolved to "
                + HexUtil.formatU8(effActual)
                + " for symbol '"
                + rel.targetSymbol()
                + "'");
      }
      return;
    }
    if (rel.expectedBank() != null && actualBank != rel.expectedBank()) {
      throw new LinkException(
          rel.kind().wireName()
              + " at "
              + describeSite(rel, siteFileOffset)
              + " expected bank "
              + HexUtil.formatU8(rel.expectedBank())
              + " but resolved to "
              + HexUtil.formatU8(actualBank)
              + " for symbol '"
              + rel.targetSymbol()
              + "'");
    }
  }

  private static int canonicalHiRomBank(int bank) {
    int b = bank & 0xFF;
    return (b >= 0xC0 && b <= 0xFF) ? b - 0x40 : b;
  }

  private static boolean writeLe(
      byte[] rom, PlacedAtom siteAtom, int localSiteOffset, int value, int width) {
    boolean changed = false;
    for (int i = 0; i < width; i++) {
      int phys = siteAtom.localToFileOffset(localSiteOffset + i);
      byte b = (byte) ((value >>> (8 * i)) & 0xFF);
      if (rom[phys] != b) {
        rom[phys] = b;
        changed = true;
      }
    }
    return changed;
  }

  private static int encodeVirtualPtr(int romOffset, boolean fastHiMirror, boolean virtualEncoding) {
    int bankIdx = (romOffset >>> 16) & 0x3F;
    int addr16 = romOffset & 0xFFFF;
    boolean isHi = addr16 >= FreeSpacePool.HALF_BANK;
    if (virtualEncoding) {
      if (bankIdx >= 0x20) {
        throw new IllegalArgumentException(
            "Virtual encoding only covers 0..2 MiB: " + HexUtil.formatOffset(romOffset));
      }
      int vBank = isHi ? bankIdx : (bankIdx + 0x20);
      return (vBank << 16) | addr16;
    }
    int snesBank = (isHi && fastHiMirror) ? (0x80 + bankIdx) : (0xC0 + bankIdx);
    return (snesBank << 16) | addr16;
  }

  private static String describeSite(Relocation rel, int siteFileOffset) {
    return rel.atomId()
        + "+"
        + HexUtil.formatOffset(rel.siteOffset())
        + " ("
        + HexUtil.formatOffset(siteFileOffset)
        + ")";
  }
}
