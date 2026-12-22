package sozo.kintsugi.pack.link;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.pack.link.FreeSpacePool.Allocation;
import sozo.kintsugi.pack.link.FreeSpacePool.Interval;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.rom.MapMode;

/**
 * Materializes deduplicated per-bank copies ({@code <atom>.__bank_<bb>}) for {@link
 * CallTargetPolicy.Mode#CLONE_PER_BANK} library atoms and their companion tables after Stage 3
 * primary placement completes.
 */
final class BankClonePlanner {
  private static final String ZERO_SHA256 =
      "0000000000000000000000000000000000000000000000000000000000000000";

  private BankClonePlanner() {}

  record Result(
      List<LinkAtom> liveAtoms,
      List<PlacedAtom> placedAtoms,
      Map<String, PlacedAtom> placedById,
      List<Symbol> symbols,
      Map<String, Integer> ratsPayloadByAtomId,
      int clonesCreated) {}

  record BankAtomKey(int physBank, String origAtomId) {}

  /**
   * Tracks eager per-bank clone reservations during Stage 3 dynamic placement so unrelated FFD /
   * random allocations cannot consume the remaining bytes needed by callers' bank clones.
   */
  static final class ReserveSession {
    private final GameProfile profile;
    private final LinkOptions options;
    private final Map<String, LinkAtom> atomById;
    private final Set<String> libraryAtomIds;
    private final Map<String, List<String>> cloneClosureByAtom;
    private final Map<BankAtomKey, Allocation> reserved = new LinkedHashMap<>();

    ReserveSession(
        GameProfile profile,
        LinkOptions options,
        Map<String, CallTargetPolicy> policies,
        List<LinkAtom> liveAtoms,
        List<Symbol> symbols) {
      this.profile = profile;
      this.options = options;
      this.atomById = new HashMap<>(liveAtoms.size() * 2 + 1);
      for (LinkAtom la : liveAtoms) {
        atomById.put(la.id(), la);
      }
      Map<String, Symbol> symById = new HashMap<>(symbols.size() * 2 + 1);
      for (Symbol s : symbols) {
        symById.put(s.id(), s);
      }
      Set<String> libs = new HashSet<>();
      for (CallTargetPolicy pol : policies.values()) {
        if (pol.mode() == CallTargetPolicy.Mode.CLONE_PER_BANK) {
          libs.add(pol.atomId());
          libs.addAll(pol.companionAtomIds());
        }
      }
      this.libraryAtomIds = Collections.unmodifiableSet(libs);
      this.cloneClosureByAtom = new HashMap<>();
      for (LinkAtom caller : liveAtoms) {
        List<String> closure = computeCallerClosure(caller, policies, symById, atomById);
        if (!closure.isEmpty()) {
          cloneClosureByAtom.put(caller.id(), closure);
        }
      }
    }

    private ReserveSession(ReserveSession other) {
      this.profile = other.profile;
      this.options = other.options;
      this.atomById = other.atomById;
      this.libraryAtomIds = other.libraryAtomIds;
      this.cloneClosureByAtom = other.cloneClosureByAtom;
      this.reserved.putAll(other.reserved);
    }

    ReserveSession copy() {
      return new ReserveSession(this);
    }

    boolean isLibraryAtom(String atomId) {
      return libraryAtomIds.contains(atomId);
    }

    boolean hasDeps(String atomId) {
      return cloneClosureByAtom.containsKey(atomId);
    }

    Map<BankAtomKey, Allocation> allocations() {
      return reserved;
    }

    void seedExistingPlacements(
        FreeSpacePool freePool,
        List<LinkAtom> liveAtoms,
        RomLinker.PlacementRecord[] placements,
        Map<String, Integer> liveIndexById) {
      for (int i = 0; i < liveAtoms.size(); i++) {
        if (placements[i] != null) {
          LinkAtom la = liveAtoms.get(i);
          int bank = placements[i].placed().firstOffset() >>> 16;
          commitForAtoms(
              Collections.singletonList(la), bank, freePool, placements, liveIndexById);
        }
      }
    }

    boolean tryReserveOnTrial(
        List<LinkAtom> atoms,
        int physBank,
        FreeSpacePool trialPool,
        RomLinker.PlacementRecord[] placements,
        Map<String, Integer> liveIndexById) {
      return reserveInternal(atoms, physBank, trialPool, placements, liveIndexById, false, null);
    }

    void commitForAtoms(
        List<LinkAtom> atoms,
        int physBank,
        FreeSpacePool freePool,
        RomLinker.PlacementRecord[] placements,
        Map<String, Integer> liveIndexById) {
      reserveInternal(atoms, physBank, freePool, placements, liveIndexById, true, reserved);
    }

    List<Interval> filterBanksWithRoom(
        LinkAtom caller,
        List<Interval> eligible,
        FreeSpacePool freePool,
        RomLinker.PlacementRecord[] placements,
        Map<String, Integer> liveIndexById) {
      List<String> deps = cloneClosureByAtom.get(caller.id());
      if (deps == null || deps.isEmpty() || eligible.isEmpty()) {
        return eligible;
      }
      int ratsBytes = options.emitRatsTags() ? FreeSpacePool.RATS_HEADER_BYTES : 0;
      int callerReserve =
          caller.length()
              + (options.emitRatsTags() && caller.length() >= 1 && caller.length() <= 65536
                  ? FreeSpacePool.RATS_HEADER_BYTES
                  : 0);
      List<Interval> filtered = new ArrayList<>();
      for (Interval iv : eligible) {
        int bStart = iv.start() >>> 16;
        int bEnd = (iv.end() - 1) >>> 16;
        for (int b = bStart; b <= bEnd; b++) {
          int bs = Math.max(iv.start(), b << 16);
          int be = Math.min(iv.end(), (b + 1) << 16);
          if (bs >= be) {
            continue;
          }
          int need = 0;
          for (String depId : deps) {
            if (!isSatisfiedInBank(depId, b, freePool, placements, liveIndexById)) {
              LinkAtom dla = atomById.get(depId);
              if (dla != null) {
                need += dla.length() + ratsBytes;
              }
            }
          }
          if (need == 0 || freePool.totalFreeInRange(b << 16, (b + 1) << 16) >= callerReserve + need) {
            filtered.add(new Interval(bs, be));
          }
        }
      }
      return filtered.isEmpty() ? eligible : filtered;
    }

    private boolean isSatisfiedInBank(
        String origId,
        int physBank,
        FreeSpacePool pool,
        RomLinker.PlacementRecord[] placements,
        Map<String, Integer> liveIndexById) {
      if (reserved.containsKey(new BankAtomKey(physBank, origId))) {
        return true;
      }
      Integer idx = liveIndexById.get(origId);
      if (idx != null && placements[idx] != null) {
        return (placements[idx].placed().firstOffset() >>> 16) == physBank;
      }
      return onlyAllowedBankIs(pool, atomById.get(origId), physBank);
    }

    private static boolean onlyAllowedBankIs(FreeSpacePool pool, LinkAtom origLa, int physBank) {
      if (origLa == null) {
        return false;
      }
      if (!origLa.atom().spans().isEmpty()
          && (origLa.atom().pinned() || origLa.atom().relocatable() == Relocatability.FALSE)) {
        return (origLa.atom().firstSpan().offset() >>> 16) == physBank;
      }
      List<String> specs = origLa.atom().allowedPools();
      if (specs == null || specs.isEmpty()) {
        return false;
      }
      List<Interval> allowed = pool.resolvePools(specs);
      if (allowed.isEmpty()) {
        return false;
      }
      for (Interval iv : allowed) {
        if ((iv.start() >>> 16) != physBank || ((iv.end() - 1) >>> 16) != physBank) {
          return false;
        }
      }
      return true;
    }

    private boolean reserveInternal(
        List<LinkAtom> atoms,
        int physBank,
        FreeSpacePool pool,
        RomLinker.PlacementRecord[] placements,
        Map<String, Integer> liveIndexById,
        boolean throwOnFail,
        Map<BankAtomKey, Allocation> commitTarget) {
      int ratsBytes = options.emitRatsTags() ? FreeSpacePool.RATS_HEADER_BYTES : 0;
      Set<BankAtomKey> trialAdded = commitTarget == null ? new HashSet<>() : null;
      for (LinkAtom caller : atoms) {
        List<String> deps = cloneClosureByAtom.get(caller.id());
        if (deps == null) {
          continue;
        }
        for (String origId : deps) {
          BankAtomKey key = new BankAtomKey(physBank, origId);
          if ((trialAdded != null && trialAdded.contains(key))
              || isSatisfiedInBank(origId, physBank, pool, placements, liveIndexById)) {
            continue;
          }
          Integer idx = liveIndexById.get(origId);
          LinkAtom origLa = atomById.get(origId);
          if (origLa == null) {
            continue;
          }
          RomLinker.PlacementRecord origRec = idx != null ? placements[idx] : null;
          PlacedAtom origPa = origRec != null ? origRec.placed() : null;
          List<Interval> eligible =
              resolveCloneIntervalsInBank(profile, pool, origLa, origPa, physBank);
          Set<Integer> excl =
              origLa.atom().excludeHalfbankOffsets().isEmpty()
                  ? Collections.emptySet()
                  : new HashSet<>(origLa.atom().excludeHalfbankOffsets());
          Allocation alloc =
              pool.findBestFit(
                  origLa.length(),
                  eligible,
                  origLa.atom().alignment(),
                  origLa.atom().crossing(),
                  excl,
                  ratsBytes);
          if (alloc == null) {
            if (!throwOnFail) {
              return false;
            }
            String msg =
                String.format(
                    Locale.ROOT,
                    "Out of free space in bank %s for reserved CLONE_PER_BANK atom '%s' (%d B, free=%d B)",
                    formatBankTag(profile, physBank),
                    origId + ".__bank_" + formatBankTag(profile, physBank),
                    origLa.length(),
                    pool.totalFree(eligible));
            if (options.isShuffling()) {
              throw new RomLinker.AllocationOverflowException(msg);
            }
            throw new LinkException(msg);
          }
          pool.reserve(alloc.allocStart(), alloc.allocStart() + alloc.totalReserved());
          if (commitTarget != null) {
            commitTarget.put(key, alloc);
          } else {
            trialAdded.add(key);
          }
        }
      }
      return true;
    }

    private static List<String> computeCallerClosure(
        LinkAtom caller,
        Map<String, CallTargetPolicy> policies,
        Map<String, Symbol> symById,
        Map<String, LinkAtom> atomById) {
      List<String> seeds = null;
      for (Relocation r : caller.relocations()) {
        if (!isBankCoupled16BitReloc(r)) {
          continue;
        }
        Symbol sym = symById.get(r.targetSymbol());
        if (sym == null) {
          continue;
        }
        CallTargetPolicy pol = policies.get(sym.atomId());
        if (pol == null || pol.mode() != CallTargetPolicy.Mode.CLONE_PER_BANK) {
          continue;
        }
        if (seeds == null) {
          seeds = new ArrayList<>();
        }
        seeds.add(sym.atomId());
      }
      if (seeds == null) {
        return Collections.emptyList();
      }
      Set<String> visited = new LinkedHashSet<>();
      Queue<String> q = new ArrayDeque<>(seeds);
      visited.addAll(seeds);
      while (!q.isEmpty()) {
        String id = q.poll();
        CallTargetPolicy pol = policies.get(id);
        if (pol != null) {
          for (String comp : pol.companionAtomIds()) {
            if (visited.add(comp)) {
              q.add(comp);
            }
          }
        }
        LinkAtom orig = atomById.get(id);
        if (orig != null) {
          for (Relocation r : orig.relocations()) {
            if (!isBankCoupled16BitReloc(r)) {
              continue;
            }
            Symbol sym = symById.get(r.targetSymbol());
            if (sym == null) {
              continue;
            }
            CallTargetPolicy dp = policies.get(sym.atomId());
            if (shouldAutoCloneTarget(dp, atomById.get(sym.atomId()))) {
              if (visited.add(sym.atomId())) {
                q.add(sym.atomId());
              }
            }
          }
        }
      }
      return new ArrayList<>(visited);
    }
  }

  static Result materializeClones(
      GameProfile profile,
      LinkOptions options,
      Map<String, CallTargetPolicy> policies,
      FreeSpacePool freePool,
      int[] byteOwner,
      List<LinkAtom> baseLiveAtoms,
      List<PlacedAtom> basePlacedAtoms,
      Map<String, PlacedAtom> basePlacedById,
      List<Symbol> baseSymbols,
      Map<String, Integer> baseRatsByAtomId) {
    return materializeClones(
        profile,
        options,
        policies,
        freePool,
        byteOwner,
        baseLiveAtoms,
        basePlacedAtoms,
        basePlacedById,
        baseSymbols,
        baseRatsByAtomId,
        Collections.emptyMap());
  }

  static Result materializeClones(
      GameProfile profile,
      LinkOptions options,
      Map<String, CallTargetPolicy> policies,
      FreeSpacePool freePool,
      int[] byteOwner,
      List<LinkAtom> baseLiveAtoms,
      List<PlacedAtom> basePlacedAtoms,
      Map<String, PlacedAtom> basePlacedById,
      List<Symbol> baseSymbols,
      Map<String, Integer> baseRatsByAtomId,
      Map<BankAtomKey, Allocation> preReserved) {
    if (policies == null || policies.isEmpty()) {
      return new Result(
          baseLiveAtoms, basePlacedAtoms, basePlacedById, baseSymbols, baseRatsByAtomId, 0);
    }

    Map<String, Symbol> symbolById = new HashMap<>(baseSymbols.size() * 2 + 1);
    Map<String, List<Symbol>> symbolsByAtom = new HashMap<>(baseLiveAtoms.size() * 2 + 1);
    Set<String> usedSymIds = new HashSet<>(baseSymbols.size() * 2 + 1);
    Set<String> usedAtomIds = new HashSet<>(baseLiveAtoms.size() * 2 + 1);
    for (LinkAtom la : baseLiveAtoms) {
      usedAtomIds.add(la.id());
    }
    for (Symbol s : baseSymbols) {
      symbolById.put(s.id(), s);
      symbolsByAtom.computeIfAbsent(s.atomId(), k -> new ArrayList<>()).add(s);
      usedSymIds.add(s.id());
    }

    Map<String, LinkAtom> atomById = new HashMap<>(baseLiveAtoms.size() * 2 + 1);
    for (LinkAtom la : baseLiveAtoms) {
      atomById.put(la.id(), la);
    }

    // 1. Seed per-bank clone demand from placed primary atoms and compute transitive closure
    //    over companionAtomIds and downstream CLONE_PER_BANK callees.
    Map<Integer, Set<String>> neededByPhysBank = new LinkedHashMap<>();
    Queue<BankAtomKey> queue = new ArrayDeque<>();
    Set<BankAtomKey> enqueued = new HashSet<>();

    for (LinkAtom caller : baseLiveAtoms) {
      PlacedAtom callerPa = basePlacedById.get(caller.id());
      if (callerPa == null) {
        continue;
      }
      int callerBank = callerPa.firstOffset() >>> 16;
      for (Relocation r : caller.relocations()) {
        if (!isBankCoupled16BitReloc(r)) {
          continue;
        }
        Symbol sym = symbolById.get(r.targetSymbol());
        if (sym == null) {
          continue;
        }
        String targetAtomId = sym.atomId();
        CallTargetPolicy pol = policies.get(targetAtomId);
        if (pol == null || pol.mode() != CallTargetPolicy.Mode.CLONE_PER_BANK) {
          continue;
        }
        PlacedAtom targetPa = basePlacedById.get(targetAtomId);
        if (targetPa == null) {
          continue;
        }
        int targetBank = targetPa.firstOffset() >>> 16;
        if (targetBank != callerBank) {
          BankAtomKey key = new BankAtomKey(callerBank, targetAtomId);
          if (enqueued.add(key)) {
            queue.add(key);
          }
        }
      }
    }

    while (!queue.isEmpty()) {
      BankAtomKey cur = queue.poll();
      int bank = cur.physBank();
      String origId = cur.origAtomId();
      LinkAtom origAtom = atomById.get(origId);
      PlacedAtom origPa = basePlacedById.get(origId);
      if (origAtom == null || origPa == null) {
        throw new LinkException(
            "CLONE_PER_BANK target atom '" + origId + "' is not present as a live atom");
      }
      neededByPhysBank.computeIfAbsent(bank, k -> new LinkedHashSet<>()).add(origId);

      CallTargetPolicy pol = policies.get(origId);
      if (pol != null) {
        for (String compId : pol.companionAtomIds()) {
          PlacedAtom compPa = basePlacedById.get(compId);
          if (compPa == null) {
            throw new LinkException(
                "CLONE_PER_BANK companion atom '"
                    + compId
                    + "' for '"
                    + origId
                    + "' is not present as a live atom");
          }
          if ((compPa.firstOffset() >>> 16) != bank) {
            BankAtomKey depKey = new BankAtomKey(bank, compId);
            if (enqueued.add(depKey)) {
              queue.add(depKey);
            }
          }
        }
      }

      for (Relocation r : origAtom.relocations()) {
        if (!isBankCoupled16BitReloc(r)) {
          continue;
        }
        Symbol sym = symbolById.get(r.targetSymbol());
        if (sym == null || origId.equals(sym.atomId())) {
          continue;
        }
        String depAtomId = sym.atomId();
        CallTargetPolicy depPol = policies.get(depAtomId);
        if (shouldAutoCloneTarget(depPol, atomById.get(depAtomId))) {
          PlacedAtom depPa = basePlacedById.get(depAtomId);
          if (depPa != null && (depPa.firstOffset() >>> 16) != bank) {
            BankAtomKey depKey = new BankAtomKey(bank, depAtomId);
            if (enqueued.add(depKey)) {
              queue.add(depKey);
            }
          }
        }
      }
    }

    if (neededByPhysBank.isEmpty()) {
      if (preReserved != null) {
        for (Allocation a : preReserved.values()) {
          freePool.free(a.allocStart(), a.allocStart() + a.totalReserved());
        }
      }
      return new Result(
          baseLiveAtoms, basePlacedAtoms, basePlacedById, baseSymbols, baseRatsByAtomId, 0);
    }
    Map<BankAtomKey, Allocation> remainingPreReserved =
        preReserved == null ? Collections.emptyMap() : new LinkedHashMap<>(preReserved);

    // 2. Allocate deduplicated clone atoms and cloned symbols inside each calling bank.
    List<LinkAtom> outLive = new ArrayList<>(baseLiveAtoms);
    List<PlacedAtom> outPlaced = new ArrayList<>(basePlacedAtoms);
    Map<String, PlacedAtom> outPlacedById = new HashMap<>(basePlacedById);
    List<Symbol> outSymbols = new ArrayList<>(baseSymbols);
    Map<String, Integer> outRatsByAtom = new HashMap<>(baseRatsByAtomId);

    Map<BankAtomKey, String> cloneAtomIdByKey = new LinkedHashMap<>();
    // Per bank, maps original symbol ID -> cloned symbol ID in that bank.
    Map<Integer, Map<String, String>> clonedSymByBank = new HashMap<>();
    int ratsBytes = options.emitRatsTags() ? FreeSpacePool.RATS_HEADER_BYTES : 0;

    List<Integer> sortedBanks = new ArrayList<>(neededByPhysBank.keySet());
    Collections.sort(sortedBanks);
    int clonesCreated = 0;

    for (int physBank : sortedBanks) {
      String bankSuffix = ".__bank_" + formatBankTag(profile, physBank);
      Map<String, String> symRewrite = new HashMap<>();
      clonedSymByBank.put(physBank, symRewrite);

      for (String origId : neededByPhysBank.get(physBank)) {
        LinkAtom origLa = atomById.get(origId);
        PlacedAtom origPa = basePlacedById.get(origId);
        String cloneId = uniqueAtomId(origId + bankSuffix, usedAtomIds);
        cloneAtomIdByKey.put(new BankAtomKey(physBank, origId), cloneId);

        List<Symbol> origSyms = symbolsByAtom.get(origId);
        if (origSyms != null) {
          for (Symbol s : origSyms) {
            String clonedSymId = uniqueSymId(s.id() + bankSuffix, usedSymIds);
            symRewrite.put(s.id(), clonedSymId);
            outSymbols.add(new Symbol(clonedSymId, cloneId, s.localOffset(), s.exported()));
          }
        }
        // Always ensure root atom symbol exists in clone even if original had no explicit entry.
        if (!symRewrite.containsKey(origId)) {
          String clonedRootSym = uniqueSymId(cloneId, usedSymIds);
          symRewrite.put(origId, clonedRootSym);
          outSymbols.add(new Symbol(clonedRootSym, cloneId, 0, true));
        }

        // Allocate space in physBank matching the original atom's half-bank view.
        BankAtomKey reserveKey = new BankAtomKey(physBank, origId);
        Allocation alloc = remainingPreReserved.remove(reserveKey);
        if (alloc == null) {
          List<Interval> eligible =
              resolveCloneIntervalsInBank(profile, freePool, origLa, origPa, physBank);
          Set<Integer> excl =
              origLa.atom().excludeHalfbankOffsets().isEmpty()
                  ? Collections.emptySet()
                  : new HashSet<>(origLa.atom().excludeHalfbankOffsets());
          alloc =
              freePool.findBestFit(
                  origLa.length(),
                  eligible,
                  origLa.atom().alignment(),
                  origLa.atom().crossing(),
                  excl,
                  ratsBytes);
          if (alloc == null) {
            String msg =
                String.format(
                    Locale.ROOT,
                    "Out of free space in bank %s for CLONE_PER_BANK atom '%s' (%d B, orig=%s, free=%d B, largest=%d B, intervals=%s)",
                    formatBankTag(profile, physBank),
                    cloneId,
                    origLa.length(),
                    HexUtil.formatOffset(origPa.firstOffset()),
                    freePool.totalFree(eligible),
                    freePool.largestFree(eligible, origLa.atom().crossing()),
                    eligible);
            if (options.isShuffling()) {
              throw new RomLinker.AllocationOverflowException(msg);
            }
            throw new LinkException(msg);
          }
          freePool.reserve(alloc.allocStart(), alloc.allocStart() + alloc.totalReserved());
        }

        int newLiveIdx = outLive.size();
        for (int k = 0; k < ratsBytes; k++) {
          byteOwner[alloc.allocStart() + k] = RomLinker.OWNER_RATS_MARKER;
        }
        for (int k = 0; k < origLa.length(); k++) {
          byteOwner[alloc.payloadStart() + k] = newLiveIdx;
        }

        BusView bv = defaultBusView(profile, alloc.payloadStart());
        Span placedSpan = Span.of(alloc.payloadStart(), origLa.length(), bv);
        Atom cloneMeta =
            Atom.builder(cloneId, origLa.atom().kind())
                .codec(origLa.atom().codec())
                .singleSpan(new Span(0, 0, placedSpan.busAddr()))
                .origRawSha256(ZERO_SHA256)
                .origDecodedSha256(ZERO_SHA256)
                .pinned(false)
                .relocatable(Relocatability.TRUE)
                .alignment(origLa.atom().alignment())
                .crossing(origLa.atom().crossing())
                .excludeHalfbankOffsets(origLa.atom().excludeHalfbankOffsets())
                .sramReferenced(false)
                .build();
        // Relocations for the clone are populated in Step 3 below once symRewrite for bank is full.
        LinkAtom placeholderClone =
            new LinkAtom(
                cloneMeta, origLa.rawBytesUnsafe(), false, false, Collections.emptyList());
        outLive.add(placeholderClone);

        PlacedAtom clonePa =
            new PlacedAtom(
                cloneId,
                origLa.atom().kind(),
                Collections.singletonList(placedSpan),
                origLa.length(),
                false,
                false,
                false,
                ratsBytes > 0,
                origLa.atom().firstSpan().offset());
        outPlaced.add(clonePa);
        outPlacedById.put(cloneId, clonePa);
        if (ratsBytes > 0) {
          outRatsByAtom.put(cloneId, origLa.length());
        }
        clonesCreated++;
      }
    }

    for (Allocation unused : remainingPreReserved.values()) {
      freePool.free(unused.allocStart(), unused.allocStart() + unused.totalReserved());
    }

    // 3. Rewrite relocations in callers and clones within each bank to point at bank clones.
    for (int i = 0; i < outLive.size(); i++) {
      LinkAtom la = outLive.get(i);
      PlacedAtom pa = outPlacedById.get(la.id());
      if (pa == null) {
        continue;
      }
      int physBank = pa.firstOffset() >>> 16;
      Map<String, String> bankSymRewrite = clonedSymByBank.get(physBank);

      // If this entry is a clone placeholder, start from its original atom's relocations.
      LinkAtom relSource = la;
      for (Map.Entry<BankAtomKey, String> e : cloneAtomIdByKey.entrySet()) {
        if (e.getValue().equals(la.id())) {
          relSource = atomById.get(e.getKey().origAtomId());
          break;
        }
      }
      if (bankSymRewrite == null && relSource == la) {
        continue;
      }
      List<Relocation> srcRels = relSource.relocations();
      if (srcRels.isEmpty()) {
        continue;
      }
      boolean changed = relSource != la;
      List<Relocation> rewritten = new ArrayList<>(srcRels.size());
      for (Relocation r : srcRels) {
        String newTarget = r.targetSymbol();
        String newVariant = r.encodingVariant();
        BusView newView = r.busView();
        Integer newExpBank = r.expectedBank();
        if (bankSymRewrite != null && isBankCoupled16BitReloc(r) && r.targetSymbol() != null) {
          String mapped = bankSymRewrite.get(r.targetSymbol());
          if (mapped != null) {
            newTarget = mapped;
            newVariant = Relocation.VARIANT_SITE_BANK;
            newView = defaultBusView(profile, pa.firstOffset());
            newExpBank = null;
            changed = true;
          }
        }
        if (relSource != la && Relocation.VARIANT_SITE_BANK.equals(r.encodingVariant())) {
          newView = defaultBusView(profile, pa.firstOffset());
        }
        if (relSource != la) {
          // Cloned atom has a new atomId.
          rewritten.add(
              new Relocation(
                  la.id(),
                  r.siteOffset(),
                  r.kind(),
                  newTarget,
                  r.addend(),
                  newView,
                  newExpBank,
                  r.sentinel(),
                  newVariant));
        } else if (!java.util.Objects.equals(newTarget, r.targetSymbol())
            || !java.util.Objects.equals(newVariant, r.encodingVariant())) {
          rewritten.add(
              new Relocation(
                  r.atomId(),
                  r.siteOffset(),
                  r.kind(),
                  newTarget,
                  r.addend(),
                  newView,
                  newExpBank,
                  r.sentinel(),
                  newVariant));
        } else {
          rewritten.add(r);
        }
      }
      if (changed) {
        outLive.set(
            i,
            new LinkAtom(
                la.atom(), la.rawBytesUnsafe(), false, la.reclaimablePadding(), rewritten));
      }
    }

    return new Result(
        outLive, outPlaced, outPlacedById, outSymbols, outRatsByAtom, clonesCreated);
  }

  private static boolean shouldAutoCloneTarget(CallTargetPolicy depPol, LinkAtom depAtom) {
    if (depPol != null && depPol.mode() == CallTargetPolicy.Mode.CLONE_PER_BANK) {
      return true;
    }
    if (depPol == null
        && depAtom != null
        && !depAtom.atom().sramReferenced()
        && depAtom.length() <= 4096) {
      String k = depAtom.atom().kind();
      return "SCRIPT_TEXT".equals(k)
          || "TEXT_STRING".equals(k)
          || "SCRIPT_DATA".equals(k)
          || "SCRIPT_RAW".equals(k);
    }
    return false;
  }

  private static boolean isBankCoupled16BitReloc(Relocation r) {
    if (r.targetSymbol() == null) {
      return false;
    }
    return switch (r.kind()) {
      case ABS16, ABS16_OFFSET, PTR16_SENTINEL, BYTE_LO, BYTE_HI, REL8, REL16 ->
          r.expectedBank() != null || Relocation.VARIANT_SITE_BANK.equals(r.encodingVariant());
      case LONG24, LONG24_OFFSET, BANK8, BANK16_ZEXT, VIRTUAL_PTR24 -> false;
    };
  }

  private static List<Interval> resolveCloneIntervalsInBank(
      GameProfile profile,
      FreeSpacePool freePool,
      LinkAtom origLa,
      PlacedAtom origPa,
      int physBank) {
    if (profile.mapMode() == MapMode.LOROM) {
      return freePool.restrictToBank(
          freePool.resolvePools(Collections.singletonList("ANY_LOROM")), physBank);
    }
    int sampleOff =
        origPa != null
            ? origPa.firstOffset()
            : HexUtil.parseBusAddr(origLa.atom().firstSpan().busAddr());
    boolean isHiHalf = (sampleOff & 0xFFFF) >= FreeSpacePool.HALF_BANK;
    String alias = isHiHalf ? "ANY_FAST_HI" : "ANY_HIROM_LO";
    List<Interval> resolved = freePool.resolvePools(Collections.singletonList(alias));
    return freePool.restrictToBank(resolved, physBank);
  }

  private static BusView defaultBusView(GameProfile profile, int fileOffset) {
    if (profile.mapMode() == MapMode.LOROM) {
      return profile.fastRom() ? BusView.LOROM_FAST : BusView.LOROM_SLOW;
    }
    if (fileOffset >= 0x400000) {
      return BusView.EX_SLOW;
    }
    return BusView.defaultForFastHiRom(fileOffset);
  }

  private static String formatBankTag(GameProfile profile, int physBank) {
    int disp = profile.mapMode() == MapMode.LOROM ? physBank : (0x80 + physBank);
    return String.format(Locale.ROOT, "%02x", disp & 0xFF);
  }

  private static String uniqueAtomId(String base, Set<String> usedAtoms) {
    String cand = base;
    int idx = 2;
    while (usedAtoms.contains(cand)) {
      cand = base + "_" + idx++;
    }
    usedAtoms.add(cand);
    return cand;
  }

  private static String uniqueSymId(String base, Set<String> usedSyms) {
    String cand = base;
    int idx = 2;
    while (usedSyms.contains(cand)) {
      cand = base + "_" + idx++;
    }
    usedSyms.add(cand);
    return cand;
  }
}
