package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.GroupLayout;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.pack.link.BranchRelaxer.RelaxedState;
import sozo.kintsugi.pack.link.BranchRelaxer.SiteEdit;

/**
 * Materializes 4-byte {@code jsr fn; rtl} long-call shims in callee banks and relaxes cross-bank
 * {@code jsr.abs} ({@code 0x20 -> jsl 0x22}) / {@code jmp.abs} ({@code 0x4C -> jml 0x5C} or
 * {@code jsl shim; rts}) sites when {@link CallTargetPolicy.Mode#LONG_CALL_SHIM} is enabled.
 */
final class CallShimRelaxer {
  private static final int OPCODE_JSR_ABS = 0x20;
  private static final int OPCODE_JSL = 0x22;
  private static final int OPCODE_JMP_ABS = 0x4C;
  private static final int OPCODE_JML = 0x5C;
  private static final int OPCODE_RTS = 0x60;
  private static final int OPCODE_RTL = 0x6B;
  private static final String ZERO_SHA256 =
      "0000000000000000000000000000000000000000000000000000000000000000";

  private CallShimRelaxer() {}

  record ShimRequest(
      String callerAtomId,
      int relIndex,
      String targetAtomId,
      String targetSymbol,
      int targetAddend) {}

  record RelaxedShims(
      List<LinkAtom> atoms,
      List<Group> groups,
      List<Symbol> symbols,
      List<SharedBytes> sharedBytes) {}

  static RelaxedShims relax(
      List<LinkAtom> atoms,
      List<Group> groups,
      List<Symbol> symbols,
      List<SharedBytes> sharedBytes,
      List<ShimRequest> requests) {
    Map<String, LinkAtom> atomById = new HashMap<>(atoms.size() * 2 + 1);
    Set<String> usedAtomIds = new HashSet<>(atoms.size() * 2 + 1);
    for (LinkAtom la : atoms) {
      atomById.put(la.id(), la);
      usedAtomIds.add(la.id());
    }
    Set<String> usedSymIds = new HashSet<>(symbols.size() * 2 + 1);
    for (Symbol s : symbols) {
      usedSymIds.add(s.id());
    }
    Set<String> usedGroupIds = new HashSet<>(groups.size() * 2 + 1);
    Map<String, List<String>> groupedAtomToGroupIds = new HashMap<>();
    for (Group g : groups) {
      usedGroupIds.add(g.id());
      for (String m : g.members()) {
        groupedAtomToGroupIds.computeIfAbsent(m, k -> new ArrayList<>()).add(g.id());
      }
    }

    // Deduplicate shim stubs per (targetSymbol, addend).
    record ShimKey(String symbol, int addend) {}
    Map<ShimKey, String> shimAtomByKey = new LinkedHashMap<>();
    Map<String, ShimKey> keyByShimAtomId = new LinkedHashMap<>();
    Map<String, String> targetAtomByShim = new LinkedHashMap<>();
    Map<String, List<SiteEdit>> editsByCaller = new LinkedHashMap<>();

    for (ShimRequest req : requests) {
      LinkAtom caller = atomById.get(req.callerAtomId());
      if (caller == null) {
        throw new LinkException("CallShimRelaxer: unknown caller atom " + req.callerAtomId());
      }
      if (caller.atom().pinned() || caller.atom().relocatable() == Relocatability.FALSE) {
        throw new LinkException(
            "Cannot rewrite cross-bank call in pinned fixed-size atom '"
                + caller.id()
                + "' targeting '"
                + req.targetSymbol()
                + "'; unpin caller or use CLONE_PER_BANK");
      }
      LinkAtom target = atomById.get(req.targetAtomId());
      if (target == null) {
        throw new LinkException("CallShimRelaxer: unknown target atom " + req.targetAtomId());
      }
      Relocation rel = caller.relocations().get(req.relIndex());
      byte[] oldBytes = caller.rawBytesUnsafe();
      int opOff = rel.siteOffset() - 1;
      if (opOff < 0 || rel.siteOffset() + 1 >= oldBytes.length) {
        throw new LinkException(
            "CallShimRelaxer: invalid relocation site "
                + caller.id()
                + "+"
                + HexUtil.formatOffset(rel.siteOffset()));
      }
      int opcode = oldBytes[opOff] & 0xFF;
      byte[] targetBytes = target.rawBytesUnsafe();
      boolean targetEndsWithRtl =
          targetBytes.length > 0 && (targetBytes[targetBytes.length - 1] & 0xFF) == OPCODE_RTL;

      if (opcode == OPCODE_JMP_ABS && targetEndsWithRtl) {
        RelocKind newKind =
            req.targetAddend() != 0 ? RelocKind.LONG24_OFFSET : RelocKind.LONG24;
        editsByCaller
            .computeIfAbsent(caller.id(), k -> new ArrayList<>())
            .add(
                new SiteEdit(
                    req.relIndex(),
                    opOff,
                    3,
                    rel.siteOffset(),
                    new byte[] {(byte) OPCODE_JML, 0, 0, 0},
                    1,
                    newKind,
                    req.targetSymbol(),
                    req.targetAddend(),
                    BusView.FAST_HI,
                    null,
                    null,
                    null));
        continue;
      }

      if (opcode != OPCODE_JSR_ABS && opcode != OPCODE_JMP_ABS) {
        throw new LinkException(
            "CallShimRelaxer: unsupported cross-bank 16-bit call opcode "
                + HexUtil.formatU8(opcode)
                + " at "
                + caller.id()
                + "+"
                + HexUtil.formatOffset(opOff)
                + " targeting '"
                + req.targetSymbol()
                + "'");
      }

      ShimKey key = new ShimKey(req.targetSymbol(), req.targetAddend());
      String shimAtomId = shimAtomByKey.get(key);
      if (shimAtomId == null) {
        String base =
            req.targetSymbol()
                + (req.targetAddend() != 0 ? "_off" + Integer.toHexString(req.targetAddend()) : "")
                + ".__shim";
        shimAtomId = uniqueId(base, usedAtomIds, usedSymIds);
        shimAtomByKey.put(key, shimAtomId);
        keyByShimAtomId.put(shimAtomId, key);
        targetAtomByShim.put(shimAtomId, req.targetAtomId());
      }

      byte[] repl =
          opcode == OPCODE_JSR_ABS
              ? new byte[] {(byte) OPCODE_JSL, 0, 0, 0}
              : new byte[] {(byte) OPCODE_JSL, 0, 0, 0, (byte) OPCODE_RTS};
      editsByCaller
          .computeIfAbsent(caller.id(), k -> new ArrayList<>())
          .add(
              new SiteEdit(
                  req.relIndex(),
                  opOff,
                  3,
                  rel.siteOffset(),
                  repl,
                  1,
                  RelocKind.LONG24,
                  shimAtomId,
                  0,
                  BusView.FAST_HI,
                  null,
                  null,
                  null));
    }

    RelaxedState relaxed =
        BranchRelaxer.applySiteEdits(atoms, symbols, sharedBytes, editsByCaller, "LONG_CALL_SHIM");

    List<LinkAtom> outAtoms = new ArrayList<>(relaxed.atoms().size() + keyByShimAtomId.size());
    outAtoms.addAll(relaxed.atoms());
    List<Symbol> outSymbols = new ArrayList<>(relaxed.symbols().size() + keyByShimAtomId.size());
    outSymbols.addAll(relaxed.symbols());
    List<Group> outGroups = new ArrayList<>(groups);

    // Group new shims by target atom so a relocatable ungrouped target places its stub(s) adjacent.
    Map<String, List<String>> newShimsByTarget = new LinkedHashMap<>();
    for (Map.Entry<String, ShimKey> entry : keyByShimAtomId.entrySet()) {
      String shimAtomId = entry.getKey();
      ShimKey key = entry.getValue();
      String targetAtomId = targetAtomByShim.get(shimAtomId);
      LinkAtom target = atomById.get(targetAtomId);
      if (atomById.containsKey(shimAtomId)) {
        continue;
      }

      byte[] stubBytes = new byte[] {(byte) OPCODE_JSR_ABS, 0x00, 0x00, (byte) OPCODE_RTL};
      RelocKind stubRelKind = key.addend() != 0 ? RelocKind.ABS16_OFFSET : RelocKind.ABS16;
      Relocation stubRel =
          new Relocation(
              shimAtomId,
              1,
              stubRelKind,
              key.symbol(),
              key.addend(),
              BusView.FAST_HI,
              null,
              null,
              Relocation.VARIANT_SITE_BANK);
      Atom stubAtom =
          Atom.builder(shimAtomId, target.atom().kind())
              .codec("opaque")
              .singleSpan(new Span(0, 0, target.atom().firstSpan().busAddr()))
              .origRawSha256(ZERO_SHA256)
              .origDecodedSha256(ZERO_SHA256)
              .pinned(false)
              .relocatable(Relocatability.TRUE)
              .allowedPools(target.atom().allowedPools())
              .alignment(1)
              .crossing(CrossingPolicy.NO_HALF_BANK)
              .sramReferenced(false)
              .build();
      outAtoms.add(
          new LinkAtom(stubAtom, stubBytes, false, false, Collections.singletonList(stubRel)));
      outSymbols.add(new Symbol(shimAtomId, shimAtomId, 0, true));
      newShimsByTarget.computeIfAbsent(targetAtomId, k -> new ArrayList<>()).add(shimAtomId);
    }

    for (Map.Entry<String, List<String>> e : newShimsByTarget.entrySet()) {
      String targetAtomId = e.getKey();
      List<String> shims = e.getValue();
      LinkAtom target = atomById.get(targetAtomId);
      List<String> existingGroupIds = groupedAtomToGroupIds.get(targetAtomId);
      if (existingGroupIds != null && !existingGroupIds.isEmpty()) {
        // Attach to target's SAME_BANK group if present, else create a SAME_BANK group.
        String attachedGid = null;
        for (int gi = 0; gi < outGroups.size(); gi++) {
          Group g = outGroups.get(gi);
          if (existingGroupIds.contains(g.id())
              && (g.layout() == GroupLayout.SAME_BANK || g.layout() == GroupLayout.ADJACENT)) {
            List<String> merged = new ArrayList<>(g.members().size() + shims.size());
            merged.addAll(g.members());
            merged.addAll(shims);
            outGroups.set(
                gi,
                new Group(
                    g.id(),
                    g.layout(),
                    merged,
                    g.relocatable(),
                    g.allowedPools(),
                    g.alignment()));
            attachedGid = g.id();
            break;
          }
        }
        if (attachedGid == null) {
          addSameBankShimGroup(target, shims, outGroups, usedGroupIds);
        }
      } else if (!target.atom().pinned()
          && target.atom().relocatable() != Relocatability.FALSE
          && !target.atom().sramReferenced()) {
        // Ungrouped relocatable target: place 4-byte stub(s) directly adjacent after fn.
        String gid = uniqueGroupId("grp.shim." + targetAtomId, usedGroupIds);
        List<String> members = new ArrayList<>(1 + shims.size());
        members.add(targetAtomId);
        members.addAll(shims);
        outGroups.add(
            new Group(
                gid,
                GroupLayout.ADJACENT,
                members,
                true,
                target.atom().allowedPools(),
                1));
      } else {
        addSameBankShimGroup(target, shims, outGroups, usedGroupIds);
      }
    }

    return new RelaxedShims(outAtoms, outGroups, outSymbols, relaxed.sharedBytes());
  }

  private static void addSameBankShimGroup(
      LinkAtom target,
      List<String> shims,
      List<Group> outGroups,
      Set<String> usedGroupIds) {
    String gid = uniqueGroupId("grp.shim." + target.id(), usedGroupIds);
    List<String> members = new ArrayList<>(1 + shims.size());
    members.add(target.id());
    members.addAll(shims);
    boolean reloc =
        !target.atom().pinned()
            && target.atom().relocatable() != Relocatability.FALSE
            && !target.atom().sramReferenced();
    outGroups.add(
        new Group(
            gid,
            GroupLayout.SAME_BANK,
            members,
            reloc,
            target.atom().allowedPools(),
            1));
  }

  private static String uniqueId(String base, Set<String> usedAtoms, Set<String> usedSyms) {
    String cand = base;
    int idx = 2;
    while (usedAtoms.contains(cand) || usedSyms.contains(cand)) {
      cand = base + "_" + idx++;
    }
    usedAtoms.add(cand);
    usedSyms.add(cand);
    return cand;
  }

  private static String uniqueGroupId(String base, Set<String> usedGroups) {
    String cand = base;
    int idx = 2;
    while (!usedGroups.add(cand)) {
      cand = base + "_" + idx++;
    }
    return cand;
  }
}
