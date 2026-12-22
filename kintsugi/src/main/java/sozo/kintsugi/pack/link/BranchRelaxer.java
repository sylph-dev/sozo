package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Symbol;

/**
 * Opt-in 65C816 {@link RelocKind#REL8} branch relaxer used by {@link RomLinker} when {@link
 * LinkOptions#relaxBranches()} is enabled. Also provides shared atom byte-expansion and offset
 * shifting ({@link #applySiteEdits}) for {@link CallShimRelaxer}.
 *
 * <ul>
 *   <li>Unconditional {@code BRA rel8} ({@code 0x80}, 2 B) becomes {@code BRL rel16} ({@code 0x82},
 *       3 B, {@code +1} byte).
 *   <li>Conditional {@code Bcc rel8} ({@code 0x10/30/50/70/90/B0/D0/F0}, 2 B) becomes {@code B!cc
 *       +3; BRL rel16} (5 B, {@code +3} bytes).
 * </ul>
 *
 * <p>Shifts all subsequent internal {@link Symbol} offsets, {@link Relocation} site offsets (and
 * same-atom local target addends), and {@link SharedBytes.Owner} local offsets inside relaxed
 * atoms.
 */
final class BranchRelaxer {
  private static final int OPCODE_BRA = 0x80;
  private static final int OPCODE_BRL = 0x82;

  private BranchRelaxer() {}

  record RelaxedState(
      List<LinkAtom> atoms,
      List<Symbol> symbols,
      List<SharedBytes> sharedBytes,
      int relaxedCount) {}

  record SiteEdit(
      int relIndex,
      int opOffset,
      int oldOpLen,
      int oldSiteOffset,
      byte[] replacementBytes,
      int newRelSiteInReplacement,
      RelocKind newKind,
      String newTargetSymbol,
      int newAddend,
      BusView newBusView,
      Integer newExpectedBank,
      Integer newSentinel,
      String newVariant) {
    int delta() {
      return replacementBytes.length - oldOpLen;
    }
  }

  /** Relaxes all specified {@code REL8} relocation indices grouped by owning atom ID. */
  static RelaxedState relax(
      List<LinkAtom> atoms,
      List<Symbol> symbols,
      List<SharedBytes> sharedBytes,
      Map<String, List<Integer>> overflowingRelIndicesByAtom) {
    Map<String, List<SiteEdit>> editsByAtom = new HashMap<>();
    Map<String, LinkAtom> atomById = new HashMap<>(atoms.size() * 2 + 1);
    for (LinkAtom la : atoms) {
      atomById.put(la.id(), la);
    }

    for (Map.Entry<String, List<Integer>> entry : overflowingRelIndicesByAtom.entrySet()) {
      String atomId = entry.getKey();
      LinkAtom la = atomById.get(atomId);
      if (la == null) {
        throw new LinkException("BranchRelaxer: unknown atom " + atomId);
      }
      byte[] bytes = la.rawBytesUnsafe();
      List<Relocation> rels = la.relocations();
      Set<Integer> seenOffsets = new HashSet<>();
      List<SiteEdit> edits = new ArrayList<>();
      for (int relIdx : entry.getValue()) {
        Relocation rel = rels.get(relIdx);
        if (rel.kind() != RelocKind.REL8) {
          throw new LinkException(
              "BranchRelaxer: expected REL8 at " + atomId + "+" + rel.siteOffset());
        }
        int siteOff = rel.siteOffset();
        if (!seenOffsets.add(siteOff)) {
          continue;
        }
        int opOff = siteOff - 1;
        if (opOff < 0 || siteOff >= bytes.length) {
          throw new LinkException(
              "Cannot relax REL8 at "
                  + atomId
                  + "+"
                  + HexUtil.formatOffset(siteOff)
                  + ": missing preceding opcode byte");
        }
        int opcode = bytes[opOff] & 0xFF;
        byte[] repl;
        int relOffInRepl;
        if (opcode == OPCODE_BRA) {
          repl = new byte[] {(byte) OPCODE_BRL, 0, 0};
          relOffInRepl = 1;
        } else if (isConditionalBranch(opcode)) {
          // Inverted condition skips 3-byte BRL.
          repl = new byte[] {(byte) (opcode ^ 0x20), 0x03, (byte) OPCODE_BRL, 0, 0};
          relOffInRepl = 3;
        } else {
          throw new LinkException(
              "Cannot relax REL8 at "
                  + atomId
                  + "+"
                  + HexUtil.formatOffset(siteOff)
                  + ": unsupported opcode "
                  + HexUtil.formatU8(opcode));
        }
        edits.add(
            new SiteEdit(
                relIdx,
                opOff,
                2,
                siteOff,
                repl,
                relOffInRepl,
                RelocKind.REL16,
                rel.targetSymbol(),
                rel.addend(),
                rel.busView(),
                rel.expectedBank(),
                rel.sentinel(),
                rel.encodingVariant()));
      }
      editsByAtom.put(atomId, edits);
    }

    return applySiteEdits(atoms, symbols, sharedBytes, editsByAtom, "REL8");
  }

  /** Applies non-overlapping instruction replacement edits and shifts all downstream offsets. */
  static RelaxedState applySiteEdits(
      List<LinkAtom> atoms,
      List<Symbol> symbols,
      List<SharedBytes> sharedBytes,
      Map<String, List<SiteEdit>> editsByAtom,
      String contextName) {
    Map<String, List<SiteEdit>> sortedByAtom = new HashMap<>(editsByAtom.size() * 2 + 1);
    int totalEdited = 0;
    for (Map.Entry<String, List<SiteEdit>> e : editsByAtom.entrySet()) {
      List<SiteEdit> list = new ArrayList<>(e.getValue());
      if (list.isEmpty()) {
        continue;
      }
      list.sort(
          new Comparator<SiteEdit>() {
            @Override
            public int compare(SiteEdit a, SiteEdit b) {
              return Integer.compare(a.opOffset(), b.opOffset());
            }
          });
      for (int i = 1; i < list.size(); i++) {
        if (list.get(i).opOffset() < list.get(i - 1).opOffset() + list.get(i - 1).oldOpLen()) {
          throw new LinkException(
              "Overlapping "
                  + contextName
                  + " instructions in atom "
                  + e.getKey()
                  + " at "
                  + HexUtil.formatOffset(list.get(i).opOffset()));
        }
      }
      sortedByAtom.put(e.getKey(), list);
      totalEdited += list.size();
    }

    List<LinkAtom> newAtoms = new ArrayList<>(atoms.size());
    for (LinkAtom la : atoms) {
      List<SiteEdit> edits = sortedByAtom.get(la.id());
      if (edits == null || edits.isEmpty()) {
        newAtoms.add(la);
        continue;
      }
      byte[] oldBytes = la.rawBytesUnsafe();
      int extra = 0;
      for (SiteEdit s : edits) {
        extra += s.delta();
      }
      byte[] expanded = new byte[oldBytes.length + extra];
      int src = 0;
      int dst = 0;
      Map<Integer, Integer> newRelSiteByIndex = new HashMap<>(edits.size() * 2 + 1);
      Map<Integer, SiteEdit> byRelIndex = new HashMap<>(edits.size() * 2 + 1);
      for (SiteEdit s : edits) {
        int copyLen = s.opOffset() - src;
        if (copyLen > 0) {
          System.arraycopy(oldBytes, src, expanded, dst, copyLen);
          dst += copyLen;
          src += copyLen;
        }
        System.arraycopy(s.replacementBytes(), 0, expanded, dst, s.replacementBytes().length);
        newRelSiteByIndex.put(s.relIndex(), dst + s.newRelSiteInReplacement());
        byRelIndex.put(s.relIndex(), s);
        dst += s.replacementBytes().length;
        src += s.oldOpLen();
      }
      int tail = oldBytes.length - src;
      if (tail > 0) {
        System.arraycopy(oldBytes, src, expanded, dst, tail);
      }

      List<Relocation> oldRels = la.relocations();
      List<Relocation> newRels = new ArrayList<>(oldRels.size());
      for (int i = 0; i < oldRels.size(); i++) {
        Relocation r = oldRels.get(i);
        SiteEdit edit = byRelIndex.get(i);
        if (edit != null) {
          int shiftedAddend =
              shiftLocalAddendIfSameAtom(oldBytes, la.id(), r, edit.newTargetSymbol(), edit.newAddend(), edits, contextName);
          newRels.add(
              new Relocation(
                  r.atomId(),
                  newRelSiteByIndex.get(i),
                  edit.newKind(),
                  edit.newTargetSymbol(),
                  shiftedAddend,
                  edit.newBusView(),
                  edit.newExpectedBank(),
                  edit.newSentinel(),
                  edit.newVariant()));
        } else {
          int shiftedSite =
              shiftOffset(r.siteOffset(), edits, la.id(), "relocation", contextName);
          int shiftedAddend =
              shiftLocalAddendIfSameAtom(oldBytes, la.id(), r, r.targetSymbol(), r.addend(), edits, contextName);
          newRels.add(
              new Relocation(
                  r.atomId(),
                  shiftedSite,
                  r.kind(),
                  r.targetSymbol(),
                  shiftedAddend,
                  r.busView(),
                  r.expectedBank(),
                  r.sentinel(),
                  r.encodingVariant()));
        }
      }
      newAtoms.add(
          new LinkAtom(la.atom(), expanded, false, la.reclaimablePadding(), newRels));
    }

    List<Symbol> newSymbols = new ArrayList<>(symbols.size());
    for (Symbol sym : symbols) {
      List<SiteEdit> edits = sortedByAtom.get(sym.atomId());
      if (edits == null || edits.isEmpty()) {
        newSymbols.add(sym);
      } else {
        int shifted =
            shiftOffset(sym.localOffset(), edits, sym.atomId(), "symbol " + sym.id(), contextName);
        newSymbols.add(new Symbol(sym.id(), sym.atomId(), shifted, sym.exported()));
      }
    }

    List<SharedBytes> newShared;
    if (sharedBytes.isEmpty()) {
      newShared = Collections.emptyList();
    } else {
      newShared = new ArrayList<>(sharedBytes.size());
      for (SharedBytes sb : sharedBytes) {
        boolean touched = false;
        List<SharedBytes.Owner> owners = new ArrayList<>(sb.owners().size());
        for (SharedBytes.Owner o : sb.owners()) {
          List<SiteEdit> edits = sortedByAtom.get(o.atomId());
          if (edits == null || edits.isEmpty()) {
            owners.add(o);
          } else {
            int shifted =
                shiftOffset(
                    o.localOffset(), edits, o.atomId(), "shared_bytes owner offset", contextName);
            if (shifted != o.localOffset()) {
              touched = true;
            }
            owners.add(new SharedBytes.Owner(o.atomId(), shifted));
          }
        }
        newShared.add(
            touched
                ? new SharedBytes(sb.fileOffset(), sb.length(), owners, sb.detachOnEdit())
                : sb);
      }
    }

    return new RelaxedState(newAtoms, newSymbols, newShared, totalEdited);
  }

  private static int shiftLocalAddendIfSameAtom(
      byte[] oldBytes,
      String atomId,
      Relocation r,
      String targetSymbol,
      int addend,
      List<SiteEdit> edits,
      String contextName) {
    if (!atomId.equals(targetSymbol) || addend == 0) {
      return addend;
    }
    RelocKind k = r.kind();
    if (k != RelocKind.ABS16_OFFSET
        && k != RelocKind.LONG24_OFFSET
        && k != RelocKind.REL8
        && k != RelocKind.REL16) {
      return addend;
    }
    int pre = r.siteOffset() - 1;
    boolean isPea = pre >= 0 && pre < oldBytes.length && (oldBytes[pre] & 0xFF) == 0xF4;
    if (isPea) {
      int shiftedTarget =
          shiftOffset(addend + 1, edits, atomId, "local target addend", contextName);
      return shiftedTarget - 1;
    }
    return shiftOffset(addend, edits, atomId, "local target addend", contextName);
  }

  static boolean isConditionalBranch(int opcode) {
    return opcode == 0x10
        || opcode == 0x30
        || opcode == 0x50
        || opcode == 0x70
        || opcode == 0x90
        || opcode == 0xB0
        || opcode == 0xD0
        || opcode == 0xF0;
  }

  private static int shiftOffset(
      int oldOff, List<SiteEdit> edits, String atomId, String label, String contextName) {
    int shift = 0;
    for (SiteEdit s : edits) {
      if (oldOff == s.oldSiteOffset()
          || (oldOff > s.opOffset() && oldOff < s.opOffset() + s.oldOpLen())) {
        throw new LinkException(
            "Cannot expand "
                + contextName
                + " in "
                + atomId
                + ": "
                + label
                + " points directly into replaced operand at "
                + HexUtil.formatOffset(oldOff));
      }
      if (oldOff >= s.opOffset() + s.oldOpLen()) {
        shift += s.delta();
      } else {
        break;
      }
    }
    return oldOff + shift;
  }
}
