package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.GroupLayout;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.RelocKind;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.pack.RomChecksumUtil;
import sozo.kintsugi.pack.link.FreeSpacePool.Allocation;
import sozo.kintsugi.pack.link.FreeSpacePool.ChainAllocation;
import sozo.kintsugi.pack.link.FreeSpacePool.Interval;
import sozo.kintsugi.pack.link.FreeSpacePool.RandomAllocation;
import sozo.kintsugi.pack.link.LinkCoverage.BreakdownRow;
import sozo.kintsugi.pack.link.LinkCoverage.CountBytes;
import sozo.kintsugi.pack.link.LinkCoverage.SpanMapping;
import sozo.kintsugi.profile.ExpansionTier;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.MemoryPool;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;

/**
 * Deterministic 6-stage whole-ROM constraint linker (pack stages 3–6).
 *
 * <p>Stages:
 *
 * <ol>
 *   <li>Validate profile, opt-in expansion tier (never silently expands; ExHiROM deferred), atoms,
 *       groups, and symbols.
 *   <li>Evaluate {@link SharedBytes} entries (keep shared when clean/identical; detach on edit when
 *       {@code detach_on_edit} is true).
 *   <li>Place pinned/fixed units, lazy in-place clean/same-size/shrunk units, attempt adjacent
 *       in-place growth, then allocate remaining grown/new/detached/grouped units deterministically
 *       by {@code (strictest_pool_count, -total_bytes, id)} using best-fit FFD.
 *   <li>Emit ROM bytes (preserving untouched verbatim padding, optional {@code "STAR"} RATS tags)
 *       and verify zero undeclared overlaps and zero gaps across {@code [0, baseRomSize)}.
 *   <li>Resolve {@link Symbol}s and patch all 12 {@link sozo.kintsugi.ir.RelocKind}s, iterating via
 *       {@link BranchRelaxer} when {@link LinkOptions#relaxBranches()} is set.
 *   <li>Update header bytes ({@code $FFD5}/{@code $FFD7}) on expansion, recompute SNES checksum
 *       when modified/expanded/forced, and format deterministic {@code .sym} and {@code .map}
 *       outputs.
 * </ol>
 *
 * <p>Note: A brand-new mod-added atom (no prior ROM slot) is represented by a single zero-length
 * sentinel span ({@code totalOrigLength() == 0}), {@code pinned == false}, {@code relocatable ==
 * Relocatability.TRUE}, {@code clean == false}, and non-empty {@code encodedBytes}.
 */
public final class RomLinker {
  private static final int MAX_RELAX_PASSES = 32;
  private static final int MAX_HIROM_BYTES = 0x400000;
  private static final int MAX_RATS_PAYLOAD = 65536;
  private static final int OWNER_EMPTY = -1;
  private static final int OWNER_RATS = -2;
  static final int OWNER_RATS_MARKER = OWNER_RATS;
  private static final int OWNER_GAP = -3;
  private static final long FILL_SEED_SALT = 0x9E3779B97F4A7C15L;
  private static final long ATTEMPT_SEED_SALT = 0xD1B54A32D192ED03L;

  private enum ShuffleStrategy {
    FULL_SHUFFLE_STRICT_PAD(true, false, false, false, 4),
    TIERED_SHUFFLE_STRICT_PAD(false, false, false, true, 4),
    FFD_RANDOM_BUCKET_STRICT_PAD(false, false, false, true, 4),
    TIERED_SHUFFLE_SOFT_PAD(false, true, false, true, 4),
    FFD_RANDOM_BUCKET_SOFT_PAD(false, true, false, true, 4),
    FFD_BEST_FIT_NO_PAD(false, true, true, true, 1);

    final boolean randomizeOffset;
    final boolean softPad;
    final boolean useBestFit;
    final boolean sameBankFirst;
    final int retries;

    ShuffleStrategy(
        boolean randomizeOffset,
        boolean softPad,
        boolean useBestFit,
        boolean sameBankFirst,
        int retries) {
      this.randomizeOffset = randomizeOffset;
      this.softPad = softPad;
      this.useBestFit = useBestFit;
      this.sameBankFirst = sameBankFirst;
      this.retries = retries;
    }
  }

  private static final class ShuffleContext {
    final SplitMix64 rng;
    final ShuffleStrategy strategy;
    final int attempt;
    final int padMin;
    final int padMax;
    long gapBytesInserted;
    int atomsWithReducedGap;

    ShuffleContext(SplitMix64 rng, ShuffleStrategy strategy, int attempt, int padMin, int padMax) {
      this.rng = rng;
      this.strategy = strategy;
      this.attempt = attempt;
      this.padMin = padMin;
      this.padMax = padMax;
    }

    boolean hasPad() {
      return padMin > 0 || padMax > 0;
    }

    int sampleDesiredGap() {
      if (strategy.useBestFit || !hasPad()) {
        return 0;
      }
      if (padMin == padMax) {
        return padMin;
      }
      return padMin + rng.nextInt(padMax - padMin + 1);
    }
  }

  static final class AllocationOverflowException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    AllocationOverflowException(String message) {
      super(message);
    }
  }

  private RomLinker() {}

  /** Links the supplied atoms, groups, shared-byte declarations, and symbols into a ROM image. */
  public static LinkResult link(LinkInput input) {
    Objects.requireNonNull(input, "input");
    GameProfile profile = input.profile();
    LinkOptions options = input.options();
    int baseRomSize = profile.expectedRomSize();
    ExpansionTier tier = resolveExpansionTier(profile, options.expandTierId());
    int targetSize = tier != null ? tier.targetSizeBytes() : baseRomSize;
    if (targetSize < baseRomSize) {
      throw new LinkException(
          "Expansion tier '"
              + tier.id()
              + "' shrinks ROM from "
              + baseRomSize
              + " to "
              + targetSize);
    }
    boolean expanded = targetSize > baseRomSize;

    List<MemoryPool> activePools = new ArrayList<>(profile.pools());
    if (tier != null) {
      activePools.addAll(tier.extraPools());
    }

    List<LinkAtom> currentAtoms = input.atoms();
    List<Group> currentGroups = input.groups();
    List<Symbol> currentSymbols = input.symbols();
    List<SharedBytes> currentShared = input.sharedBytes();

    for (int pass = 0; pass <= MAX_RELAX_PASSES; pass++) {
      PassOutcome outcome =
          runPass(
              profile,
              input.baseRomSha256(),
              tier,
              baseRomSize,
              targetSize,
              expanded,
              activePools,
              currentAtoms,
              currentGroups,
              currentShared,
              currentSymbols,
              input.pinReasons(),
              options);
      if (outcome.result != null) {
        return outcome.result;
      }
      if (pass == MAX_RELAX_PASSES) {
        throw new LinkException(
            "Branch/call-shim relaxation did not converge within " + MAX_RELAX_PASSES + " passes");
      }
      if (!outcome.shimRequests.isEmpty()) {
        CallShimRelaxer.RelaxedShims shimmed =
            CallShimRelaxer.relax(
                currentAtoms,
                currentGroups,
                currentSymbols,
                currentShared,
                outcome.shimRequests);
        currentAtoms = shimmed.atoms();
        currentGroups = shimmed.groups();
        currentSymbols = shimmed.symbols();
        currentShared = shimmed.sharedBytes();
      } else {
        BranchRelaxer.RelaxedState relaxed =
            BranchRelaxer.relax(
                currentAtoms, currentSymbols, currentShared, outcome.overflowingRel8ByAtom);
        currentAtoms = relaxed.atoms();
        currentSymbols = relaxed.symbols();
        currentShared = relaxed.sharedBytes();
      }
    }
    throw new IllegalStateException("Unreachable");
  }

  private record PassOutcome(
      LinkResult result,
      Map<String, List<Integer>> overflowingRel8ByAtom,
      List<CallShimRelaxer.ShimRequest> shimRequests) {}

  record PlacementRecord(PlacedAtom placed, int ratsPayloadLength) {}

  private static ExpansionTier resolveExpansionTier(GameProfile profile, String tierId) {
    if (tierId == null || tierId.isEmpty()) {
      return null;
    }
    ExpansionTier tier = profile.findExpansionTier(tierId);
    if (tier == null) {
      String upper = tierId.toUpperCase(Locale.ROOT);
      if ("6M".equals(upper)
          || "6MB".equals(upper)
          || "8M".equals(upper)
          || "8MB".equals(upper)
          || "EXHIROM".equals(upper)) {
        throw new LinkException(
            "Expansion tier '"
                + tierId
                + "' (ExHiROM) is deferred and not supported yet; use '4M' (Fast HiROM 0x31)");
      }
      throw new LinkException(
          "Unknown expansion tier '" + tierId + "' for profile " + profile.namespace());
    }
    if (tier.mapMode() == MapMode.EXHIROM
        || tier.mapMode() == MapMode.EXLOROM
        || tier.targetSizeBytes() > MAX_HIROM_BYTES) {
      throw new LinkException(
          "Expansion tier '"
              + tierId
              + "' ("
              + tier.mapMode().displayName()
              + ") is deferred and not supported yet");
    }
    return tier;
  }

  private static PassOutcome runPass(
      GameProfile profile,
      String baseRomSha256,
      ExpansionTier tier,
      int baseRomSize,
      int targetSize,
      boolean expanded,
      List<MemoryPool> activePools,
      List<LinkAtom> allAtoms,
      List<Group> groups,
      List<SharedBytes> sharedBytes,
      List<Symbol> symbols,
      Map<String, String> inputPinReasons,
      LinkOptions options) {
    List<String> warnings = new ArrayList<>();

    // Stage 1: Index and validate atoms, groups, symbols.
    Map<String, LinkAtom> atomById = new LinkedHashMap<>(allAtoms.size() * 2 + 1);
    List<LinkAtom> liveAtoms = new ArrayList<>();
    List<LinkAtom> reclaimablePads = new ArrayList<>();
    Map<String, Integer> liveIndexById = new HashMap<>();
    boolean[] origCovered = new boolean[baseRomSize];
    long origOverlapBytes = 0;

    for (LinkAtom la : allAtoms) {
      String id = la.id();
      if (atomById.put(id, la) != null) {
        throw new LinkException("Duplicate atom id: " + id);
      }
      if (!isNewAtom(la)) {
        for (Span s : la.atom().spans()) {
          if (s.endExclusive() > baseRomSize) {
            throw new LinkException(
                "Original span of atom "
                    + id
                    + " ("
                    + HexUtil.formatOffset(s.offset())
                    + ".."
                    + HexUtil.formatOffset(s.endExclusive())
                    + ") exceeds base ROM size "
                    + baseRomSize);
          }
          if (s.length() > 0) {
            for (int off = s.offset(); off < s.endExclusive(); off++) {
              if (origCovered[off]) {
                origOverlapBytes++;
              } else {
                origCovered[off] = true;
              }
            }
          }
        }
      }
      if (la.reclaimablePadding()) {
        if (!isNewAtom(la) && la.length() != la.atom().totalOrigLength()) {
          throw new LinkException(
              "Reclaimable padding atom "
                  + id
                  + " encoded length ("
                  + la.length()
                  + ") must match original span length ("
                  + la.atom().totalOrigLength()
                  + ")");
        }
        reclaimablePads.add(la);
      } else {
        liveIndexById.put(id, liveAtoms.size());
        liveAtoms.add(la);
      }
    }

    Map<String, Group> groupById = new LinkedHashMap<>(groups.size() * 2 + 1);
    Map<String, Group> groupOfAtom = new HashMap<>();
    for (Group g : groups) {
      if (groupById.put(g.id(), g) != null) {
        throw new LinkException("Duplicate group id: " + g.id());
      }
      for (String memberId : g.members()) {
        Integer idx = liveIndexById.get(memberId);
        if (idx == null) {
          throw new LinkException(
              "Group " + g.id() + " references unknown or padding atom: " + memberId);
        }
        Group prev = groupOfAtom.put(memberId, g);
        if (prev != null) {
          throw new LinkException(
              "Atom " + memberId + " belongs to multiple groups: " + prev.id() + ", " + g.id());
        }
      }
    }

    Set<String> seenSymbolIds = new HashSet<>(symbols.size() * 2 + 1);
    for (Symbol sym : symbols) {
      if (!seenSymbolIds.add(sym.id())) {
        throw new LinkException("Duplicate symbol id: " + sym.id());
      }
      if (!atomById.containsKey(sym.atomId())) {
        throw new LinkException(
            "Symbol '" + sym.id() + "' references unknown atom: " + sym.atomId());
      }
    }

    // Stage 2: Evaluate shared_bytes (keep vs detach_on_edit).
    List<SharedBytes> activeShared = new ArrayList<>();
    Set<String> mustRelocate = new HashSet<>();
    for (SharedBytes sb : sharedBytes) {
      evaluateSharedBytes(sb, atomById, groupOfAtom, activeShared, mustRelocate, warnings);
    }

    Map<Integer, List<SharedBytes>> activeSharedByOffset = new HashMap<>();
    Set<String> sharedNoDetachOwners = new HashSet<>();
    for (SharedBytes sb : activeShared) {
      for (int off = sb.fileOffset(); off < sb.endExclusive(); off++) {
        activeSharedByOffset.computeIfAbsent(off, k -> new ArrayList<>()).add(sb);
      }
      if (!sb.detachOnEdit()) {
        for (SharedBytes.Owner o : sb.owners()) {
          sharedNoDetachOwners.add(o.atomId());
        }
      }
    }

    // Stage 3: Placement.
    Map<String, Integer> effectivePoolPriorities =
        PoolScarcity.inferEffectivePrioritiesFromLinkAtoms(activePools, allAtoms);
    FreeSpacePool freePool = new FreeSpacePool(targetSize, activePools, effectivePoolPriorities);
    if (tier != null) {
      for (MemoryPool ep : tier.extraPools()) {
        if (ep.reclaimable()) {
          freePool.free(ep.fileStart(), Math.min(targetSize, ep.fileEnd()));
        }
      }
    }
    for (LinkAtom pad : reclaimablePads) {
      for (Span s : pad.atom().spans()) {
        freePool.free(s.offset(), s.endExclusive());
      }
    }

    int[] byteOwner = new int[targetSize];
    Arrays.fill(byteOwner, OWNER_EMPTY);
    PlacementRecord[] placements = new PlacementRecord[liveAtoms.size()];

    // Collect ungrouped live atoms and groups into placement queues.
    List<Interval> compactIntervals =
        (options.compact() && !options.isShuffling() && !options.compactPools().isEmpty())
            ? freePool.resolvePools(new ArrayList<>(options.compactPools()))
            : Collections.emptyList();
    List<LinkAtom> pinnedSingles = new ArrayList<>();
    List<LinkAtom> keepSingles = new ArrayList<>();
    List<LinkAtom> deferredSingles = new ArrayList<>();

    for (LinkAtom la : liveAtoms) {
      if (groupOfAtom.containsKey(la.id())) {
        continue;
      }
      boolean isNew = isNewAtom(la);
      boolean detached = mustRelocate.contains(la.id());
      int origLen = la.atom().totalOrigLength();
      boolean fixed = !isNew && isSingletonFixed(la.atom());
      if (fixed) {
        if (detached) {
          throw new LinkException(
              "Cannot detach shared_bytes: atom " + la.id() + " is pinned/non-relocatable");
        }
        pinnedSingles.add(la);
      } else if (!isNew
          && !detached
          && la.length() <= origLen
          && origSpansInAllowedPools(la, freePool)
          && (!shouldVacateAtom(la.atom(), options, compactIntervals)
              || isSramLocked(la.atom(), options)
              || sharedNoDetachOwners.contains(la.id()))) {
        keepSingles.add(la);
      } else {
        deferredSingles.add(la);
      }
    }

    List<Group> pinnedGroups = new ArrayList<>();
    List<Group> deferredGroups = new ArrayList<>();
    for (Group g : groups) {
      if (g.members().isEmpty()) {
        continue;
      }
      if (!g.relocatable() && g.layout() != GroupLayout.SAME_BANK) {
        pinnedGroups.add(g);
      } else if (g.layout() != GroupLayout.SAME_BANK
          && isGroupFixedByMembers(g, atomById)) {
        pinnedGroups.add(g);
      } else {
        deferredGroups.add(g);
      }
    }

    // 3a. Place pinned/fixed singletons.
    for (LinkAtom la : pinnedSingles) {
      placePinnedSingleton(
          la, liveIndexById.get(la.id()), freePool, byteOwner, placements, liveAtoms, activeSharedByOffset, profile);
    }

    // 3a'. Place pinned/fixed groups (non-relocatable ADJACENT or CONTIGUOUS_LO_CHAIN).
    for (Group g : pinnedGroups) {
      placeFixedGroup(
          g,
          atomById,
          liveIndexById,
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          mustRelocate,
          profile,
          options,
          warnings);
    }

    // 3b. Place lazy in-place singletons (clean/same-size/shrunk).
    for (LinkAtom la : keepSingles) {
      placeInPlacePrefix(
          la,
          liveIndexById.get(la.id()),
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          profile);
    }

    // Also place clean/unchanged ADJACENT/CONTIGUOUS_LO_CHAIN groups in place if !compact and none detached.
    List<Group> needsAllocGroups = new ArrayList<>();
    List<Group> sameBankGroups = new ArrayList<>();
    for (Group g : deferredGroups) {
      if (g.layout() == GroupLayout.SAME_BANK) {
        sameBankGroups.add(g);
        continue;
      }
      if (canKeepGroupInPlace(g, atomById, mustRelocate, sharedNoDetachOwners, options, compactIntervals)) {
        for (String mid : g.members()) {
          LinkAtom m = atomById.get(mid);
          placeExactOriginal(
              m,
              liveIndexById.get(mid),
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset);
        }
      } else {
        needsAllocGroups.add(g);
      }
    }

    // 3b'. Handle SAME_BANK groups: pin fixed members in place first, track relocatable members.
    Map<String, List<LinkAtom>> sameBankPending = new LinkedHashMap<>();
    for (Group g : sameBankGroups) {
      List<LinkAtom> pending = new ArrayList<>();
      for (String mid : g.members()) {
        LinkAtom m = atomById.get(mid);
        boolean isNew = isNewAtom(m);
        boolean detached = mustRelocate.contains(mid);
        boolean fixedMember = !isNew && (m.atom().pinned() || m.atom().relocatable() == Relocatability.FALSE);
        if (fixedMember) {
          if (detached) {
            throw new LinkException(
                "Cannot detach shared_bytes: same_bank member "
                    + mid
                    + " is pinned/non-relocatable");
          }
          placePinnedSingleton(
              m,
              liveIndexById.get(mid),
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset,
              profile);
        } else if (!isNew
            && !detached
            && m.length() <= m.atom().totalOrigLength()
            && origSpansInAllowedPools(m, freePool)
            && (!shouldVacateAtom(m.atom(), options, compactIntervals)
                || isSramLocked(m.atom(), options)
                || sharedNoDetachOwners.contains(mid))) {
          placeInPlacePrefix(
              m,
              liveIndexById.get(mid),
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset,
              profile);
        } else {
          pending.add(m);
        }
      }
      if (!pending.isEmpty()) {
        sameBankPending.put(g.id(), pending);
      } else {
        verifySameBank(g, liveIndexById, placements);
      }
    }

    // 3c. Release old slots of singletons/groups that must relocate or are compacted,
    // after attempting adjacent in-place growth for singletons/groups eligible to stay put.
    // First release atoms that are definitely vacating (detached or compacted).
    for (LinkAtom la : deferredSingles) {
      if (!isNewAtom(la)
          && (mustRelocate.contains(la.id())
              || shouldVacateAtom(la.atom(), options, compactIntervals))) {
        freeUnownedOriginalSpans(la, freePool, byteOwner);
      }
    }
    for (Group g : needsAllocGroups) {
      for (String mid : g.members()) {
        LinkAtom m = atomById.get(mid);
        if (!isNewAtom(m)) {
          freeUnownedOriginalSpans(m, freePool, byteOwner);
        }
      }
    }
    for (List<LinkAtom> pending : sameBankPending.values()) {
      for (LinkAtom m : pending) {
        if (!isNewAtom(m)) {
          freeUnownedOriginalSpans(m, freePool, byteOwner);
        }
      }
    }

    // Attempt adjacent in-place growth for grown singletons (not detached, not compacted, single-span).
    deferredSingles.sort(
        new Comparator<LinkAtom>() {
          @Override
          public int compare(LinkAtom a, LinkAtom b) {
            return Hashes.compareUtf8Unsigned(a.id(), b.id());
          }
        });
    List<LinkAtom> ffdSingles = new ArrayList<>();
    for (LinkAtom la : deferredSingles) {
      if (!isNewAtom(la)
          && !mustRelocate.contains(la.id())
          && !shouldVacateAtom(la.atom(), options, compactIntervals)
          && la.atom().spans().size() == 1
          && la.length() > la.atom().totalOrigLength()
          && tryGrowSingletonInPlace(
              la,
              liveIndexById.get(la.id()),
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset,
              profile)) {
        continue;
      }
      if (!isNewAtom(la)) {
        freeUnownedOriginalSpans(la, freePool, byteOwner);
      }
      ffdSingles.add(la);
    }

    // Also try keeping dirty/resized ADJACENT or CONTIGUOUS_LO_CHAIN groups at their original start.
    List<Group> ffdGroups = new ArrayList<>();
    for (Group g : needsAllocGroups) {
      boolean groupCompacted = false;
      for (String mid : g.members()) {
        if (shouldVacateAtom(atomById.get(mid).atom(), options, compactIntervals)) {
          groupCompacted = true;
          break;
        }
      }
      if (!groupCompacted
          && !groupHasDetached(g, mustRelocate)
          && tryPlaceGroupAtOriginalStart(
              g,
              atomById,
              liveIndexById,
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset,
              profile,
              options,
              warnings)) {
        continue;
      }
      ffdGroups.add(g);
    }

    // 3d. Build FFD queue sorted by (strictest_pool_count, -total_bytes, id).
    List<AllocTask> queue = new ArrayList<>(ffdSingles.size() + ffdGroups.size());
    for (LinkAtom la : ffdSingles) {
      List<Interval> eligible = freePool.resolvePools(la.atom().allowedPools());
      queue.add(
          new AllocTask(
              "a:" + la.id(),
              freePool.countMatchingPools(eligible),
              la.length(),
              la,
              null,
              eligible));
    }
    for (Group g : ffdGroups) {
      List<String> specs = effectiveGroupPoolSpecs(g, atomById);
      List<Interval> eligible = freePool.resolvePools(specs);
      int totalBytes = 0;
      for (String mid : g.members()) {
        totalBytes += atomById.get(mid).length();
      }
      queue.add(
          new AllocTask(
              "g:" + g.id(),
              freePool.countMatchingPools(eligible),
              totalBytes,
              null,
              g,
              eligible));
    }
    queue.sort(
        new Comparator<AllocTask>() {
          @Override
          public int compare(AllocTask a, AllocTask b) {
            int c = Integer.compare(a.poolCount(), b.poolCount());
            if (c != 0) {
              return c;
            }
            c = Integer.compare(b.totalBytes(), a.totalBytes());
            if (c != 0) {
              return c;
            }
            return Hashes.compareUtf8Unsigned(a.sortKey(), b.sortKey());
          }
        });

    List<String> sameBankIds = new ArrayList<>(sameBankPending.keySet());
    Map<String, Boolean> sameBankAnchored = new HashMap<>(sameBankIds.size() * 2 + 1);
    Map<String, Boolean> sameBankLocked = new HashMap<>(sameBankIds.size() * 2 + 1);
    Map<String, Integer> sameBankCandCount = new HashMap<>(sameBankIds.size() * 2 + 1);
    Map<String, Long> sameBankBytes = new HashMap<>(sameBankIds.size() * 2 + 1);
    for (String gid : sameBankIds) {
      Group g = groupById.get(gid);
      List<LinkAtom> pending = sameBankPending.get(gid);
      boolean anchored = pending.size() < g.members().size();
      sameBankAnchored.put(gid, anchored);
      boolean anySramLocked = false;
      for (String mid : g.members()) {
        if (isSramLocked(atomById.get(mid).atom(), options)) {
          anySramLocked = true;
          break;
        }
      }
      boolean canMoveWholeGroup =
          g.relocatable() && !isGroupFixedByMembers(g, atomById) && !anySramLocked;
      long total = 0;
      List<List<Interval>> el = new ArrayList<>(pending.size());
      for (LinkAtom m : pending) {
        total += m.length();
        el.add(resolveMemberPools(g, m, freePool));
      }
      int candCount = freePool.commonCandidateBanks(el).size();
      sameBankBytes.put(gid, total);
      sameBankCandCount.put(gid, candCount);
      sameBankLocked.put(gid, !canMoveWholeGroup || candCount <= 1);
    }
    sameBankIds.sort(
        new Comparator<String>() {
          @Override
          public int compare(String a, String b) {
            boolean lockA = sameBankLocked.get(a);
            boolean lockB = sameBankLocked.get(b);
            if (lockA != lockB) {
              return lockA ? -1 : 1;
            }
            boolean ancA = sameBankAnchored.get(a);
            boolean ancB = sameBankAnchored.get(b);
            if (ancA != ancB) {
              return ancA ? -1 : 1;
            }
            int c = Integer.compare(sameBankCandCount.get(a), sameBankCandCount.get(b));
            if (c != 0) {
              return c;
            }
            c = Long.compare(sameBankBytes.get(b), sameBankBytes.get(a));
            if (c != 0) {
              return c;
            }
            return Hashes.compareUtf8Unsigned(a, b);
          }
        });

    ShuffleContext winningShuffle = null;
    BankClonePlanner.Result cloneOutcome = null;
    BankClonePlanner.ReserveSession baseReserveSession =
        options.callPoliciesByAtom().isEmpty()
            ? null
            : new BankClonePlanner.ReserveSession(
                profile, options, options.callPoliciesByAtom(), liveAtoms, symbols);
    if (baseReserveSession != null) {
      baseReserveSession.seedExistingPlacements(freePool, liveAtoms, placements, liveIndexById);
    }
    if (!options.isShuffling()) {
      placeDynamicUnits(
          queue,
          sameBankIds,
          sameBankLocked,
          sameBankCandCount,
          options.compact(),
          sameBankPending,
          groupById,
          atomById,
          liveIndexById,
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          expanded,
          profile,
          options,
          warnings,
          null,
          baseReserveSession);
      if (!options.callPoliciesByAtom().isEmpty()) {
        List<CallShimRelaxer.ShimRequest> shims =
            collectShimRequests(
                liveAtoms, placements, liveIndexById, symbols, options.callPoliciesByAtom());
        if (!shims.isEmpty()) {
          return new PassOutcome(null, Collections.emptyMap(), shims);
        }
        cloneOutcome =
            runBankClones(
                profile,
                options,
                freePool,
                byteOwner,
                liveAtoms,
                placements,
                symbols,
                baseReserveSession.allocations());
      }
    } else {
      FreeSpacePool basePool = freePool.copy();
      int[] baseOwner = byteOwner.clone();
      PlacementRecord[] basePlacements = placements.clone();
      int baseWarnCount = warnings.size();
      long seed = options.shuffleSeed().longValue();
      int padMin = options.padMin();
      int padMax = options.padMax();
      boolean hasPad = padMin > 0 || padMax > 0;
      AllocationOverflowException lastOverflow = null;
      int attempt = 0;

      for (ShuffleStrategy strategy : ShuffleStrategy.values()) {
        if (!hasPad
            && (strategy == ShuffleStrategy.TIERED_SHUFFLE_SOFT_PAD
                || strategy == ShuffleStrategy.FFD_RANDOM_BUCKET_SOFT_PAD)) {
          continue;
        }
        for (int r = 0; r < strategy.retries; r++) {
          freePool.restoreFrom(basePool);
          System.arraycopy(baseOwner, 0, byteOwner, 0, baseOwner.length);
          System.arraycopy(basePlacements, 0, placements, 0, basePlacements.length);
          while (warnings.size() > baseWarnCount) {
            warnings.remove(warnings.size() - 1);
          }
          SplitMix64 rng = new SplitMix64(seed ^ (attempt * ATTEMPT_SEED_SALT));
          ShuffleContext ctx = new ShuffleContext(rng, strategy, attempt, padMin, padMax);
          List<AllocTask> attemptQueue = buildShuffledQueue(queue, strategy, rng);
          List<String> attemptSameBank =
              buildShuffledSameBank(
                  sameBankIds, sameBankLocked, sameBankCandCount, sameBankBytes, strategy, rng);
          BankClonePlanner.ReserveSession attemptReserve =
              baseReserveSession != null ? baseReserveSession.copy() : null;
          try {
            placeDynamicUnits(
                attemptQueue,
                attemptSameBank,
                sameBankLocked,
                sameBankCandCount,
                strategy.sameBankFirst,
                sameBankPending,
                groupById,
                atomById,
                liveIndexById,
                freePool,
                byteOwner,
                placements,
                liveAtoms,
                activeSharedByOffset,
                expanded,
                profile,
                options,
                warnings,
                ctx,
                attemptReserve);
            if (!options.callPoliciesByAtom().isEmpty()) {
              List<CallShimRelaxer.ShimRequest> shims =
                  collectShimRequests(
                      liveAtoms, placements, liveIndexById, symbols, options.callPoliciesByAtom());
              if (!shims.isEmpty()) {
                return new PassOutcome(null, Collections.emptyMap(), shims);
              }
              cloneOutcome =
                  runBankClones(
                      profile,
                      options,
                      freePool,
                      byteOwner,
                      liveAtoms,
                      placements,
                      symbols,
                      attemptReserve.allocations());
            }
            winningShuffle = ctx;
            break;
          } catch (AllocationOverflowException e) {
            cloneOutcome = null;
            lastOverflow = e;
          }
          attempt++;
        }
        if (winningShuffle != null) {
          break;
        }
      }
      if (winningShuffle == null) {
        String detail = lastOverflow != null ? lastOverflow.getMessage() : "unknown overflow";
        throw new LinkException(
            "Shuffle placement failed after " + attempt + " attempt(s): " + detail);
      }
      if (winningShuffle.strategy != ShuffleStrategy.FULL_SHUFFLE_STRICT_PAD) {
        StringBuilder wb = new StringBuilder();
        wb.append("Shuffle seed ")
            .append(seed)
            .append(" used fallback strategy ")
            .append(winningShuffle.strategy.name())
            .append(" (attempt ")
            .append(winningShuffle.attempt)
            .append(')');
        if (hasPad && winningShuffle.atomsWithReducedGap > 0) {
          wb.append("; ")
              .append(winningShuffle.atomsWithReducedGap)
              .append(" atom(s) placed with reduced gap");
        }
        warnings.add(wb.toString());
      }
    }

    boolean clonesCreated = cloneOutcome != null && cloneOutcome.clonesCreated() > 0;
    if (cloneOutcome != null && clonesCreated) {
      liveAtoms = cloneOutcome.liveAtoms();
      symbols = cloneOutcome.symbols();
      PlacementRecord[] expandedPlacements = new PlacementRecord[liveAtoms.size()];
      for (int i = 0; i < liveAtoms.size(); i++) {
        LinkAtom la = liveAtoms.get(i);
        atomById.put(la.id(), la);
        liveIndexById.put(la.id(), i);
        if (i < placements.length) {
          expandedPlacements[i] = placements[i];
        } else {
          PlacedAtom cpa = cloneOutcome.placedById().get(la.id());
          int ratsLen = cloneOutcome.ratsPayloadByAtomId().getOrDefault(la.id(), 0);
          expandedPlacements[i] = new PlacementRecord(cpa, ratsLen);
        }
      }
      placements = expandedPlacements;
    }

    // Stage 4: Emit ROM bytes & verify coverage.
    byte[] out = new byte[targetSize];
    if (options.isShuffling()) {
      new SplitMix64(options.shuffleSeed().longValue() ^ FILL_SEED_SALT)
          .nextBytes(out, 0, out.length);
    } else {
      Arrays.fill(out, (byte) options.defaultFillByte());
    }

    boolean allClean = !expanded && !options.isShuffling() && !clonesCreated;
    List<PlacedAtom> placedAtoms = new ArrayList<>(allAtoms.size());

    // Emit verbatim reclaimable padding first; retain intact/partial spans in placedAtoms.
    for (LinkAtom pad : reclaimablePads) {
      byte[] padBytes = pad.rawBytesUnsafe();
      int cursor = 0;
      List<Span> remaining = new ArrayList<>();
      int remainingLen = 0;
      for (Span s : pad.atom().spans()) {
        if (!options.isShuffling()) {
          System.arraycopy(padBytes, cursor, out, s.offset(), s.length());
        }
        int segStart = -1;
        for (int i = 0; i < s.length(); i++) {
          int off = s.offset() + i;
          if (byteOwner[off] == OWNER_EMPTY) {
            if (segStart < 0) {
              segStart = off;
            }
          } else if (segStart >= 0) {
            int segLen = off - segStart;
            remaining.add(Span.of(segStart, segLen, defaultBusView(profile, segStart)));
            remainingLen += segLen;
            segStart = -1;
          }
        }
        if (segStart >= 0) {
          int segLen = s.endExclusive() - segStart;
          remaining.add(Span.of(segStart, segLen, defaultBusView(profile, segStart)));
          remainingLen += segLen;
        }
        cursor += s.length();
      }
      if (remainingLen == pad.length() && remainingLen == pad.atom().totalOrigLength()) {
        placedAtoms.add(
            new PlacedAtom(
                pad.id(),
                pad.atom().kind(),
                pad.atom().spans(),
                pad.length(),
                false,
                pad.clean(),
                false,
                false,
                pad.atom().firstSpan().offset()));
        if (!pad.clean()) {
          allClean = false;
        }
      } else {
        allClean = false;
        if (!remaining.isEmpty()) {
          placedAtoms.add(
              new PlacedAtom(
                  pad.id(),
                  pad.atom().kind(),
                  remaining,
                  remainingLen,
                  false,
                  false,
                  false,
                  false,
                  pad.atom().firstSpan().offset()));
        }
      }
    }

    // Track whether a byte inside an active shared_bytes region has already been written by a live atom.
    Map<Integer, Byte> sharedWritten = new HashMap<>();
    Map<String, PlacedAtom> placedById = new HashMap<>(liveAtoms.size() * 2 + 1);
    for (int i = 0; i < liveAtoms.size(); i++) {
      LinkAtom la = liveAtoms.get(i);
      PlacementRecord rec = placements[i];
      if (rec == null) {
        throw new LinkException("Internal linker error: unplaced atom " + la.id());
      }
      PlacedAtom pa = rec.placed();
      placedById.put(la.id(), pa);
      placedAtoms.add(pa);
      if (!pa.clean() || pa.moved() || la.length() != la.atom().totalOrigLength()) {
        allClean = false;
      }
      if (rec.ratsPayloadLength() > 0) {
        writeRatsTag(out, pa.firstOffset() - FreeSpacePool.RATS_HEADER_BYTES, rec.ratsPayloadLength());
        allClean = false;
      }
      byte[] bytes = la.rawBytesUnsafe();
      int cursor = 0;
      for (Span s : pa.spans()) {
        for (int k = 0; k < s.length(); k++) {
          int off = s.offset() + k;
          byte b = bytes[cursor + k];
          if (activeSharedByOffset.containsKey(off)) {
            Byte prev = sharedWritten.putIfAbsent(off, b);
            if (prev != null && prev.byteValue() != b) {
              throw new LinkException(
                  "Active shared_bytes byte diverged at "
                      + HexUtil.formatOffset(off)
                      + " when writing atom "
                      + la.id());
            }
          }
          out[off] = b;
        }
        cursor += s.length();
      }
    }

    // Ensure every original base ROM byte was accounted for (zero uncovered gaps).
    for (int off = 0; off < baseRomSize; off++) {
      if (!origCovered[off] && byteOwner[off] == OWNER_EMPTY) {
        int end = off;
        while (end < baseRomSize && !origCovered[end] && byteOwner[end] == OWNER_EMPTY) {
          end++;
        }
        throw new LinkException(
            "Uncovered ROM gap "
                + HexUtil.formatOffset(off)
                + ".."
                + HexUtil.formatOffset(end - 1));
      }
    }

    // Stage 5: Resolve symbols & patch all relocations.
    for (PlacedAtom pa : placedAtoms) {
      placedById.putIfAbsent(pa.atomId(), pa);
    }
    Map<String, ResolvedSymbol> resolvedSymbols = new TreeMap<>(
        new Comparator<String>() {
          @Override
          public int compare(String a, String b) {
            return Hashes.compareUtf8Unsigned(a, b);
          }
        });
    for (Symbol sym : symbols) {
      PlacedAtom pa = placedById.get(sym.atomId());
      if (pa == null) {
        throw new LinkException(
            "Symbol '" + sym.id() + "' anchored in fully reclaimed atom: " + sym.atomId());
      }
      int fileOff = pa.localToFileOffset(sym.localOffset());
      BusView bv = defaultBusView(profile, fileOff);
      int snes24 = bv.toSnes24(fileOff);
      resolvedSymbols.put(
          sym.id(),
          new ResolvedSymbol(
              sym.id(), sym.atomId(), sym.localOffset(), fileOff, bv, snes24, sym.exported()));
    }

    List<LinkAtom> sortedLive = new ArrayList<>(liveAtoms);
    sortedLive.sort(
        new Comparator<LinkAtom>() {
          @Override
          public int compare(LinkAtom a, LinkAtom b) {
            return Hashes.compareUtf8Unsigned(a.id(), b.id());
          }
        });
    Map<String, List<Integer>> overflowingRel8 = new LinkedHashMap<>();
    for (LinkAtom la : sortedLive) {
      List<Relocation> rels = la.relocations();
      if (rels.isEmpty()) {
        continue;
      }
      PlacedAtom pa = placedById.get(la.id());
      List<Integer> atomOverflows = options.relaxBranches() ? new ArrayList<>() : null;
      for (int rIdx = 0; rIdx < rels.size(); rIdx++) {
        boolean changed =
            RelocationPatcher.patch(
                out, pa, rIdx, rels.get(rIdx), resolvedSymbols, warnings, atomOverflows);
        if (changed) {
          allClean = false;
        }
      }
      if (atomOverflows != null && !atomOverflows.isEmpty()) {
        overflowingRel8.put(la.id(), atomOverflows);
      }
    }
    if (!overflowingRel8.isEmpty()) {
      return new PassOutcome(null, overflowingRel8, Collections.emptyList());
    }

    // Stage 6: Update header on expansion, checksum, SHA-256, .sym/.map.
    int headerOff = profile.headerOffset();
    if (expanded && options.updateHeaderOnExpand() && tier != null) {
      out[headerOff + 0x15] = (byte) tier.mapModeByte();
      out[headerOff + 0x17] = (byte) tier.romSizeCode();
    }
    if (!allClean || expanded || options.forceChecksumUpdate()) {
      RomChecksumUtil.updateChecksum(out, headerOff);
    }
    int computedChecksum = RomImage.computeChecksum(out);
    int storedComp = (out[headerOff + 0x1C] & 0xFF) | ((out[headerOff + 0x1D] & 0xFF) << 8);
    int storedSum = (out[headerOff + 0x1E] & 0xFF) | ((out[headerOff + 0x1F] & 0xFF) << 8);
    boolean checksumValid =
        (storedSum == computedChecksum) && ((storedComp ^ storedSum) == 0xFFFF);

    String sha256 = Hashes.sha256Hex(out);
    boolean identityMatch = baseRomSha256 != null && baseRomSha256.equals(sha256);

    placedAtoms.sort(
        new Comparator<PlacedAtom>() {
          @Override
          public int compare(PlacedAtom a, PlacedAtom b) {
            int c = Integer.compare(a.firstOffset(), b.firstOffset());
            return c != 0 ? c : Hashes.compareUtf8Unsigned(a.atomId(), b.atomId());
          }
        });

    LinkCoverage coverage =
        buildCoverage(
            profile,
            baseRomSize,
            targetSize,
            origOverlapBytes,
            liveAtoms,
            reclaimablePads,
            placedById,
            atomById,
            groupOfAtom,
            sharedNoDetachOwners,
            inputPinReasons,
            options,
            winningShuffle);

    String symText = SymMapFormatter.formatSym(resolvedSymbols.values());
    String mapText =
        SymMapFormatter.formatMap(
            profile,
            tier,
            targetSize,
            allClean,
            expanded,
            storedSum,
            checksumValid,
            sha256,
            freePool,
            placedAtoms,
            warnings,
            coverage);

    LinkResult result =
        new LinkResult(
            out,
            sha256,
            storedSum,
            checksumValid,
            allClean,
            expanded,
            identityMatch,
            placedAtoms,
            resolvedSymbols,
            warnings,
            symText,
            mapText,
            coverage);
    return new PassOutcome(result, Collections.emptyMap(), Collections.emptyList());
  }

  private static List<CallShimRelaxer.ShimRequest> collectShimRequests(
      List<LinkAtom> liveAtoms,
      PlacementRecord[] placements,
      Map<String, Integer> liveIndexById,
      List<Symbol> symbols,
      Map<String, CallTargetPolicy> policies) {
    Map<String, Symbol> symById = null;
    List<CallShimRelaxer.ShimRequest> out = null;
    for (int i = 0; i < liveAtoms.size(); i++) {
      LinkAtom caller = liveAtoms.get(i);
      if (caller.relocations().isEmpty()) {
        continue;
      }
      int callerBank = placements[i].placed().firstOffset() >>> 16;
      List<Relocation> rels = caller.relocations();
      for (int rIdx = 0; rIdx < rels.size(); rIdx++) {
        Relocation r = rels.get(rIdx);
        if ((r.kind() != RelocKind.ABS16 && r.kind() != RelocKind.ABS16_OFFSET)
            || r.targetSymbol() == null
            || (r.expectedBank() == null && !Relocation.VARIANT_SITE_BANK.equals(r.encodingVariant()))) {
          continue;
        }
        if (symById == null) {
          symById = new HashMap<>(symbols.size() * 2 + 1);
          for (Symbol s : symbols) {
            symById.put(s.id(), s);
          }
        }
        Symbol targetSym = symById.get(r.targetSymbol());
        if (targetSym == null) {
          continue;
        }
        String targetAtomId = targetSym.atomId();
        CallTargetPolicy pol = policies.get(targetAtomId);
        if (pol == null || pol.mode() != CallTargetPolicy.Mode.LONG_CALL_SHIM) {
          continue;
        }
        Integer targetIdx = liveIndexById.get(targetAtomId);
        if (targetIdx == null) {
          continue;
        }
        int targetBank = placements[targetIdx].placed().firstOffset() >>> 16;
        if (targetBank != callerBank) {
          if (out == null) {
            out = new ArrayList<>();
          }
          out.add(
              new CallShimRelaxer.ShimRequest(
                  caller.id(), rIdx, targetAtomId, targetSym.id(), r.addend()));
        }
      }
    }
    return out != null ? out : Collections.emptyList();
  }

  private static BankClonePlanner.Result runBankClones(
      GameProfile profile,
      LinkOptions options,
      FreeSpacePool freePool,
      int[] byteOwner,
      List<LinkAtom> liveAtoms,
      PlacementRecord[] placements,
      List<Symbol> symbols,
      Map<BankClonePlanner.BankAtomKey, FreeSpacePool.Allocation> preReserved) {
    List<PlacedAtom> basePlaced = new ArrayList<>(liveAtoms.size());
    Map<String, PlacedAtom> basePlacedById = new HashMap<>(liveAtoms.size() * 2 + 1);
    Map<String, Integer> baseRats = new HashMap<>();
    for (int i = 0; i < liveAtoms.size(); i++) {
      LinkAtom la = liveAtoms.get(i);
      PlacementRecord rec = placements[i];
      if (rec != null) {
        basePlaced.add(rec.placed());
        basePlacedById.put(la.id(), rec.placed());
        if (rec.ratsPayloadLength() > 0) {
          baseRats.put(la.id(), rec.ratsPayloadLength());
        }
      }
    }
    return BankClonePlanner.materializeClones(
        profile,
        options,
        options.callPoliciesByAtom(),
        freePool,
        byteOwner,
        liveAtoms,
        basePlaced,
        basePlacedById,
        symbols,
        baseRats,
        preReserved);
  }

  private record AllocTask(
      String sortKey,
      int poolCount,
      int totalBytes,
      LinkAtom single,
      Group group,
      List<Interval> eligible) {}

  private static void evaluateSharedBytes(
      SharedBytes sb,
      Map<String, LinkAtom> atomById,
      Map<String, Group> groupOfAtom,
      List<SharedBytes> activeShared,
      Set<String> mustRelocate,
      List<String> warnings) {
    List<SharedBytes.Owner> owners = sb.owners();
    List<LinkAtom> ownerAtoms = new ArrayList<>(owners.size());
    for (SharedBytes.Owner o : owners) {
      LinkAtom la = atomById.get(o.atomId());
      if (la == null) {
        throw new LinkException(
            "shared_bytes at "
                + HexUtil.formatOffset(sb.fileOffset())
                + " references unknown atom: "
                + o.atomId());
      }
      ownerAtoms.add(la);
    }

    // Determine if any owner is resized, dirty, out of shared range, or has differing shared bytes.
    boolean anyResized = false;
    boolean anyDirty = false;
    boolean anyOutOfBounds = false;
    boolean bytesDiffer = false;
    byte[] refSlice = null;

    for (int i = 0; i < owners.size(); i++) {
      SharedBytes.Owner o = owners.get(i);
      LinkAtom la = ownerAtoms.get(i);
      if (!la.clean()) {
        anyDirty = true;
      }
      if (la.length() != la.atom().totalOrigLength()) {
        anyResized = true;
      }
      if (o.localOffset() + sb.length() > la.length()) {
        anyOutOfBounds = true;
        bytesDiffer = true;
        continue;
      }
      byte[] raw = la.rawBytesUnsafe();
      if (refSlice == null) {
        refSlice = Arrays.copyOfRange(raw, o.localOffset(), o.localOffset() + sb.length());
      } else {
        for (int k = 0; k < sb.length(); k++) {
          if (raw[o.localOffset() + k] != refSlice[k]) {
            bytesDiffer = true;
            break;
          }
        }
      }
    }

    // Keep shared when clean, unresized, and identical bytes (or dirty same-size with identical bytes
    // when detach_on_edit is false).
    if (!anyDirty && !anyResized && !bytesDiffer) {
      activeShared.add(sb);
      return;
    }
    if (!sb.detachOnEdit()) {
      if (bytesDiffer || anyOutOfBounds) {
        throw new LinkException(
            "shared_bytes at "
                + HexUtil.formatOffset(sb.fileOffset())
                + " diverged with detach_on_edit=false");
      }
      if (anyResized) {
        for (int i = 0; i < owners.size(); i++) {
          LinkAtom la = ownerAtoms.get(i);
          if (la.length() > la.atom().totalOrigLength()) {
            throw new LinkException(
                "shared_bytes owner "
                    + la.id()
                    + " grew at "
                    + HexUtil.formatOffset(sb.fileOffset())
                    + " with detach_on_edit=false");
          }
        }
      }
      activeShared.add(sb);
      return;
    }

    // Detach on edit: pick the keeper (fixed/non-relocatable first, then clean unresized, then ID).
    int keeperIdx = -1;
    int fixedCount = 0;
    for (int i = 0; i < owners.size(); i++) {
      LinkAtom la = ownerAtoms.get(i);
      boolean fixed = isAtomFixed(la.atom(), groupOfAtom);
      if (fixed) {
        fixedCount++;
      }
      if (keeperIdx < 0) {
        keeperIdx = i;
      } else {
        LinkAtom cur = ownerAtoms.get(keeperIdx);
        boolean curFixed = isAtomFixed(cur.atom(), groupOfAtom);
        if (compareKeeperPreference(la, fixed, cur, curFixed) < 0) {
          keeperIdx = i;
        }
      }
    }

    // If an owner shrank so it no longer reaches the shared byte at all, no relocation is needed.
    boolean stillOverlapsIfInPlace = false;
    for (int i = 0; i < owners.size(); i++) {
      if (i == keeperIdx) {
        continue;
      }
      if (owners.get(i).localOffset() < ownerAtoms.get(i).length()
          && owners.get(keeperIdx).localOffset() < ownerAtoms.get(keeperIdx).length()) {
        stillOverlapsIfInPlace = true;
      }
    }
    if (!stillOverlapsIfInPlace) {
      return;
    }

    if (fixedCount > 1) {
      if (!bytesDiffer && !anyResized) {
        activeShared.add(sb);
        return;
      }
      throw new LinkException(
          "Cannot detach shared_bytes at "
              + HexUtil.formatOffset(sb.fileOffset())
              + ": multiple owners are pinned/non-relocatable");
    }

    String keeperId = owners.get(keeperIdx).atomId();
    for (int i = 0; i < owners.size(); i++) {
      if (i == keeperIdx) {
        continue;
      }
      String detachId = owners.get(i).atomId();
      if (owners.get(i).localOffset() < ownerAtoms.get(i).length()) {
        mustRelocate.add(detachId);
        warnings.add(
            "Detached shared_bytes at "
                + HexUtil.formatOffset(sb.fileOffset())
                + ": keeping "
                + keeperId
                + ", relocating "
                + detachId);
      }
    }
  }

  private static int compareKeeperPreference(
      LinkAtom a, boolean aFixed, LinkAtom b, boolean bFixed) {
    if (aFixed != bFixed) {
      return aFixed ? -1 : 1;
    }
    boolean aIntact = a.clean() && a.length() == a.atom().totalOrigLength();
    boolean bIntact = b.clean() && b.length() == b.atom().totalOrigLength();
    if (aIntact != bIntact) {
      return aIntact ? -1 : 1;
    }
    return Hashes.compareUtf8Unsigned(a.id(), b.id());
  }

  private static boolean isNewAtom(LinkAtom la) {
    return la.atom().totalOrigLength() == 0 && la.length() > 0;
  }

  private static boolean origSpansInAllowedPools(LinkAtom la, FreeSpacePool freePool) {
    if (la.atom().allowedPools().isEmpty() || la.atom().spans().isEmpty()) {
      return true;
    }
    List<FreeSpacePool.Interval> intervals = freePool.resolvePools(la.atom().allowedPools());
    if (intervals.isEmpty()) {
      return false;
    }
    for (Span s : la.atom().spans()) {
      if (s.length() == 0) {
        continue;
      }
      boolean covered = false;
      for (FreeSpacePool.Interval iv : intervals) {
        if (s.offset() >= iv.start() && s.endExclusive() <= iv.end()) {
          covered = true;
          break;
        }
      }
      if (!covered) {
        return false;
      }
    }
    return true;
  }

  private static boolean isSingletonFixed(Atom atom) {
    return atom.pinned() || atom.relocatable() == Relocatability.FALSE;
  }

  private static boolean isAtomFixed(Atom atom, Map<String, Group> groupOfAtom) {
    if (atom.pinned() || atom.relocatable() == Relocatability.FALSE) {
      return true;
    }
    if (atom.relocatable() == Relocatability.VIA_GROUP) {
      Group g = groupOfAtom.get(atom.id());
      return g == null || !g.relocatable();
    }
    return false;
  }

  private static boolean isSramLocked(Atom atom, LinkOptions options) {
    return atom.sramReferenced() && !options.allowBreakSrmCompat();
  }

  private static boolean isGroupFixedByMembers(Group g, Map<String, LinkAtom> atomById) {
    for (String mid : g.members()) {
      Atom a = atomById.get(mid).atom();
      if (a.pinned() || a.relocatable() == Relocatability.FALSE) {
        return true;
      }
    }
    return false;
  }

  private static boolean groupHasDetached(Group g, Set<String> mustRelocate) {
    for (String mid : g.members()) {
      if (mustRelocate.contains(mid)) {
        return true;
      }
    }
    return false;
  }

  private static boolean canKeepGroupInPlace(
      Group g,
      Map<String, LinkAtom> atomById,
      Set<String> mustRelocate,
      Set<String> sharedNoDetachOwners,
      LinkOptions options,
      List<Interval> compactIntervals) {
    if (groupHasDetached(g, mustRelocate)) {
      return false;
    }
    boolean anyLocked = false;
    boolean anyVacate = false;
    for (String mid : g.members()) {
      LinkAtom m = atomById.get(mid);
      if (isNewAtom(m) || m.length() != m.atom().totalOrigLength()) {
        return false;
      }
      if (shouldVacateAtom(m.atom(), options, compactIntervals)) {
        anyVacate = true;
      }
      if (isSramLocked(m.atom(), options) || sharedNoDetachOwners.contains(mid)) {
        anyLocked = true;
      }
    }
    return !anyVacate || anyLocked;
  }

  private static boolean shouldVacateAtom(
      Atom atom, LinkOptions options, List<Interval> compactIntervals) {
    if (options.isShuffling()) {
      return true;
    }
    if (!options.compact()) {
      return false;
    }
    if (options.compactPools().isEmpty()) {
      return true;
    }
    for (Span s : atom.spans()) {
      if (s.length() <= 0) {
        continue;
      }
      int sStart = s.offset();
      int sEnd = s.endExclusive();
      for (Interval iv : compactIntervals) {
        if (sStart < iv.end() && sEnd > iv.start()) {
          return true;
        }
      }
    }
    return false;
  }

  private static void placeExactOriginal(
      LinkAtom la,
      int liveIdx,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset) {
    List<Span> spans = la.atom().spans();
    claimSpans(liveIdx, la.id(), spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
    placements[liveIdx] =
        new PlacementRecord(
            new PlacedAtom(
                la.id(),
                la.atom().kind(),
                spans,
                la.length(),
                false,
                la.clean(),
                la.atom().pinned(),
                false,
                la.atom().firstSpan().offset()),
            0);
  }

  private static void placeInPlacePrefix(
      LinkAtom la,
      int liveIdx,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      GameProfile profile) {
    int origLen = la.atom().totalOrigLength();
    if (la.length() == origLen) {
      placeExactOriginal(
          la, liveIdx, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
      return;
    }
    List<Span> kept = new ArrayList<>();
    int rem = la.length();
    if (rem == 0) {
      int off = la.atom().firstSpan().offset();
      kept.add(Span.of(off, 0, defaultBusView(profile, off)));
    }
    for (Span s : la.atom().spans()) {
      if (rem >= s.length()) {
        if (s.length() > 0) {
          kept.add(s);
          rem -= s.length();
        }
      } else if (rem > 0) {
        kept.add(new Span(s.offset(), rem, s.busAddr()));
        freePool.free(s.offset() + rem, s.endExclusive());
        rem = 0;
      } else if (s.length() > 0) {
        freePool.free(s.offset(), s.endExclusive());
      }
    }
    claimSpans(liveIdx, la.id(), kept, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
    placements[liveIdx] =
        new PlacementRecord(
            new PlacedAtom(
                la.id(),
                la.atom().kind(),
                kept,
                la.length(),
                false,
                false,
                la.atom().pinned(),
                false,
                la.atom().firstSpan().offset()),
            0);
  }

  private static void placePinnedSingleton(
      LinkAtom la,
      int liveIdx,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      GameProfile profile) {
    int origLen = la.atom().totalOrigLength();
    if (la.length() <= origLen) {
      placeInPlacePrefix(
          la, liveIdx, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset, profile);
      return;
    }
    if (la.atom().spans().size() == 1) {
      Span orig = la.atom().firstSpan();
      int start = orig.offset();
      int newEnd = start + la.length();
      if (newEnd <= freePool.romSize()
          && FreeSpacePool.satisfiesCrossing(start, la.length(), la.atom().crossing())
          && freePool.isFree(orig.endExclusive(), newEnd)) {
        Span grown = new Span(start, la.length(), orig.busAddr());
        List<Span> spans = Collections.singletonList(grown);
        claimSpans(
            liveIdx, la.id(), spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
        placements[liveIdx] =
            new PlacementRecord(
                new PlacedAtom(
                    la.id(),
                    la.atom().kind(),
                    spans,
                    la.length(),
                    false,
                    false,
                    true,
                    false,
                    start),
                0);
        return;
      }
    }
    throw new LinkException(
        "Pinned/non-relocatable atom "
            + la.id()
            + " grew from "
            + origLen
            + " to "
            + la.length()
            + " bytes without sufficient contiguous reclaimable slack at "
            + HexUtil.formatOffset(la.atom().firstSpan().offset()));
  }

  private static boolean tryGrowSingletonInPlace(
      LinkAtom la,
      int liveIdx,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      GameProfile profile) {
    Span orig = la.atom().firstSpan();
    int start = orig.offset();
    int newEnd = start + la.length();
    if (newEnd > freePool.romSize()) {
      return false;
    }
    if (!FreeSpacePool.satisfiesCrossing(start, la.length(), la.atom().crossing())) {
      return false;
    }
    if (!freePool.isFree(orig.endExclusive(), newEnd)) {
      return false;
    }
    List<Interval> eligible = freePool.resolvePools(la.atom().allowedPools());
    if (!eligible.isEmpty() && !FreeSpacePool.isCovered(eligible, orig.endExclusive(), newEnd)) {
      // Allow growing only within eligible pools if eligible pools are declared.
      return false;
    }
    Span grown = Span.of(start, la.length(), defaultBusView(profile, start));
    List<Span> spans = Collections.singletonList(grown);
    claimSpans(liveIdx, la.id(), spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
    placements[liveIdx] =
        new PlacementRecord(
            new PlacedAtom(
                la.id(),
                la.atom().kind(),
                spans,
                la.length(),
                false,
                false,
                false,
                false,
                start),
            0);
    return true;
  }

  private static void allocateSingleton(
      LinkAtom la,
      int liveIdx,
      List<Interval> eligible,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      boolean expanded,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings,
      ShuffleContext shuffle,
      BankClonePlanner.ReserveSession reserveSession) {
    if (la.atom().relocatable() == Relocatability.VIA_GROUP) {
      throw new LinkException(
          "Atom " + la.id() + " has relocatable=via_group and cannot be relocated standalone");
    }
    if (eligible.isEmpty()) {
      throw new LinkException(
          "No eligible memory pools for atom "
              + la.id()
              + " (allowed_pools="
              + la.atom().allowedPools()
              + ")");
    }
    if (reserveSession != null && reserveSession.hasDeps(la.id())) {
      eligible = reserveSession.filterBanksWithRoom(la, eligible, freePool, placements, liveIndexById);
    }
    boolean isNew = isNewAtom(la);
    int origOffset = isNew ? -1 : la.atom().firstSpan().offset();

    if (la.atom().crossing() == CrossingPolicy.WRAP_LO_HALF) {
      Set<Integer> excl = new HashSet<>(la.atom().excludeHalfbankOffsets());
      ChainAllocation chain =
          shuffle != null
              ? freePool.findRandomContiguousLoChain(
                  Collections.singletonList(la.id()),
                  new int[] {la.length()},
                  Collections.singletonList(excl),
                  eligible,
                  la.atom().alignment(),
                  origOffset,
                  shuffle.rng)
              : freePool.findContiguousLoChain(
                  Collections.singletonList(la.id()),
                  new int[] {la.length()},
                  Collections.singletonList(excl),
                  eligible,
                  la.atom().alignment());
      if (!chain.ok()) {
        throwOutOfSpace(
            shuffle,
            "Out of free space for WRAP_LO_HALF atom "
                + la.id()
                + " ("
                + la.length()
                + " B): "
                + chain.failureReason()
                + expandHint(expanded));
      }
      List<Span> spans = chain.memberSpans().get(0);
      boolean moved = isNew || !spans.equals(la.atom().spans());
      if (moved) {
        checkSramGuard(la.atom(), origOffset, spans.get(0).offset(), options, warnings);
      }
      claimSpans(liveIdx, la.id(), spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
      placements[liveIdx] =
          new PlacementRecord(
              new PlacedAtom(
                  la.id(),
                  la.atom().kind(),
                  spans,
                  la.length(),
                  moved,
                  false,
                  false,
                  false,
                  origOffset),
              0);
      if (reserveSession != null) {
        reserveSession.commitForAtoms(
            Collections.singletonList(la),
            spans.get(0).offset() >>> 16,
            freePool,
            placements,
            liveIndexById);
      }
      return;
    }

    int ratsPrefix =
        (options.emitRatsTags() && la.length() >= 1 && la.length() <= MAX_RATS_PAYLOAD)
            ? FreeSpacePool.RATS_HEADER_BYTES
            : 0;
    Set<Integer> excl =
        la.atom().excludeHalfbankOffsets().isEmpty()
            ? null
            : new HashSet<>(la.atom().excludeHalfbankOffsets());
    RandomAllocation chosen;
    if (shuffle != null) {
      chosen =
          allocateContiguousShuffled(
              freePool,
              la.length(),
              eligible,
              la.atom().alignment(),
              la.atom().crossing(),
              excl,
              ratsPrefix,
              origOffset,
              shuffle);
    } else {
      Allocation alloc =
          freePool.findBestFit(
              la.length(), eligible, la.atom().alignment(), la.atom().crossing(), excl, ratsPrefix);
      chosen =
          alloc == null
              ? null
              : new RandomAllocation(
                  alloc.allocStart(), alloc.allocStart(), alloc.payloadStart(), 0, alloc.totalReserved());
    }
    if (chosen == null) {
      int largest = freePool.largestFree(eligible, la.atom().crossing());
      long totalFree = freePool.totalFree(eligible);
      throwOutOfSpace(
          shuffle,
          "Out of free space for atom "
              + la.id()
              + " (need "
              + la.length()
              + " B"
              + (ratsPrefix > 0 ? " + 8 B RATS" : "")
              + ", pools="
              + la.atom().allowedPools()
              + ", alignment="
              + la.atom().alignment()
              + ", crossing="
              + la.atom().crossing().wireName()
              + ", largest_free="
              + largest
              + " B, total_free="
              + totalFree
              + " B)"
              + expandHint(expanded));
    }
    boolean moved = isNew || chosen.payloadStart() != origOffset || la.atom().spans().size() != 1;
    if (moved) {
      checkSramGuard(la.atom(), origOffset, chosen.payloadStart(), options, warnings);
    }
    if (chosen.gapBytes() > 0) {
      claimGap(chosen.gapStart(), chosen.gapBytes(), freePool, byteOwner);
      shuffle.gapBytesInserted += chosen.gapBytes();
    }
    if (ratsPrefix > 0) {
      claimRats(chosen.allocStart(), freePool, byteOwner);
    }
    Span span = Span.of(chosen.payloadStart(), la.length(), defaultBusView(profile, chosen.payloadStart()));
    List<Span> spans = Collections.singletonList(span);
    claimSpans(liveIdx, la.id(), spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
    placements[liveIdx] =
        new PlacementRecord(
            new PlacedAtom(
                la.id(),
                la.atom().kind(),
                spans,
                la.length(),
                moved,
                false,
                false,
                ratsPrefix > 0,
                origOffset),
            ratsPrefix > 0 ? la.length() : 0);
    if (reserveSession != null) {
      reserveSession.commitForAtoms(
          Collections.singletonList(la),
          chosen.payloadStart() >>> 16,
          freePool,
          placements,
          liveIndexById);
    }
  }

  private static void placeFixedGroup(
      Group g,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      Set<String> mustRelocate,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings) {
    if (groupHasDetached(g, mustRelocate)) {
      throw new LinkException(
          "Cannot detach shared_bytes inside non-relocatable group " + g.id());
    }
    boolean exact = true;
    for (String mid : g.members()) {
      LinkAtom m = atomById.get(mid);
      if (isNewAtom(m) || m.length() != m.atom().totalOrigLength()) {
        exact = false;
        break;
      }
    }
    if (exact) {
      for (String mid : g.members()) {
        placeExactOriginal(
            atomById.get(mid),
            liveIndexById.get(mid),
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset);
      }
      return;
    }
    for (String mid : g.members()) {
      LinkAtom m = atomById.get(mid);
      if (!isNewAtom(m)) {
        freeUnownedOriginalSpans(m, freePool, byteOwner);
      }
    }
    if (!tryPlaceGroupAtOriginalStart(
        g,
        atomById,
        liveIndexById,
        freePool,
        byteOwner,
        placements,
        liveAtoms,
        activeSharedByOffset,
        profile,
        options,
        warnings)) {
      throw new LinkException(
          "Non-relocatable "
              + g.layout().wireName()
              + " group "
              + g.id()
              + " no longer fits at its original offset "
              + HexUtil.formatOffset(atomById.get(g.members().get(0)).atom().firstSpan().offset()));
    }
  }

  private static boolean tryPlaceGroupAtOriginalStart(
      Group g,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings) {
    LinkAtom first = atomById.get(g.members().get(0));
    if (isNewAtom(first)) {
      return false;
    }
    int start = first.atom().firstSpan().offset();
    int n = g.members().size();
    int[] lengths = new int[n];
    int[] aligns = new int[n];
    List<Set<Integer>> excl = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      LinkAtom m = atomById.get(g.members().get(i));
      lengths[i] = m.length();
      aligns[i] = m.atom().alignment();
      excl.add(new HashSet<>(m.atom().excludeHalfbankOffsets()));
    }
    if (g.layout() == GroupLayout.CONTIGUOUS_LO_CHAIN) {
      ChainAllocation attempt =
          freePool.tryContiguousLoChainAt(
              start, g.members(), lengths, excl, null, g.alignment());
      if (!attempt.ok()) {
        if (!g.relocatable()
            && attempt.failureReason() != null
            && attempt.failureReason().contains("excluded half-bank offset")) {
          throw new LinkException(
              "Group " + g.id() + " failed in-place layout: " + attempt.failureReason());
        }
        return false;
      }
      commitChainGroup(
          g,
          attempt.memberSpans(),
          atomById,
          liveIndexById,
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          options,
          warnings);
      return true;
    }
    // ADJACENT
    int total = 0;
    for (int len : lengths) {
      total += len;
    }
    CrossingPolicy crossing = strictestCrossing(g, atomById);
    if (start + total > freePool.romSize()
        || !FreeSpacePool.satisfiesCrossing(start, total, crossing)
        || !FreeSpacePool.matchesAdjacentMembers(start, lengths, aligns, excl)
        || !freePool.isFree(start, start + total)) {
      return false;
    }
    commitAdjacentGroup(
        g,
        start,
        0,
        atomById,
        liveIndexById,
        freePool,
        byteOwner,
        placements,
        liveAtoms,
        activeSharedByOffset,
        profile,
        options,
        warnings);
    return true;
  }

  private static void allocateGroup(
      Group g,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      List<Interval> eligible,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      boolean expanded,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings,
      ShuffleContext shuffle) {
    if (eligible.isEmpty()) {
      throw new LinkException(
          "No eligible memory pools for group "
              + g.id()
              + " (allowed_pools="
              + effectiveGroupPoolSpecs(g, atomById)
              + ")");
    }
    int n = g.members().size();
    int[] lengths = new int[n];
    int[] aligns = new int[n];
    List<Set<Integer>> excl = new ArrayList<>(n);
    int total = 0;
    for (int i = 0; i < n; i++) {
      LinkAtom m = atomById.get(g.members().get(i));
      lengths[i] = m.length();
      aligns[i] = m.atom().alignment();
      excl.add(new HashSet<>(m.atom().excludeHalfbankOffsets()));
      total += m.length();
    }
    LinkAtom firstMember = atomById.get(g.members().get(0));
    int firstOrigOffset = isNewAtom(firstMember) ? -1 : firstMember.atom().firstSpan().offset();
    if (g.layout() == GroupLayout.CONTIGUOUS_LO_CHAIN) {
      if (options.emitRatsTags()) {
        warnings.add(
            "Skipped RATS tag for contiguous_lo_chain group "
                + g.id()
                + " to preserve raw half-bank chain alignment");
      }
      ChainAllocation chain =
          shuffle != null
              ? freePool.findRandomContiguousLoChain(
                  g.members(), lengths, excl, eligible, g.alignment(), firstOrigOffset, shuffle.rng)
              : freePool.findContiguousLoChain(g.members(), lengths, excl, eligible, g.alignment());
      if (!chain.ok()) {
        throwOutOfSpace(
            shuffle,
            "Cannot place contiguous_lo_chain group "
                + g.id()
                + " ("
                + total
                + " B): "
                + chain.failureReason()
                + expandHint(expanded));
      }
      commitChainGroup(
          g,
          chain.memberSpans(),
          atomById,
          liveIndexById,
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          options,
          warnings);
      return;
    }

    // ADJACENT
    CrossingPolicy crossing = strictestCrossing(g, atomById);
    int ratsPrefix =
        (options.emitRatsTags() && total >= 1 && total <= MAX_RATS_PAYLOAD)
            ? FreeSpacePool.RATS_HEADER_BYTES
            : 0;
    RandomAllocation chosen;
    if (shuffle != null) {
      chosen =
          allocateAdjacentShuffled(
              freePool,
              lengths,
              aligns,
              excl,
              eligible,
              g.alignment(),
              crossing,
              ratsPrefix,
              firstOrigOffset,
              shuffle);
    } else {
      Allocation alloc =
          freePool.findBestFitAdjacent(
              lengths, aligns, excl, eligible, g.alignment(), crossing, ratsPrefix);
      chosen =
          alloc == null
              ? null
              : new RandomAllocation(
                  alloc.allocStart(), alloc.allocStart(), alloc.payloadStart(), 0, alloc.totalReserved());
    }
    if (chosen == null) {
      int largest = freePool.largestFree(eligible, crossing);
      throwOutOfSpace(
          shuffle,
          "Out of free space for adjacent group "
              + g.id()
              + " (need "
              + total
              + " B, largest_free="
              + largest
              + " B)"
              + expandHint(expanded));
    }
    if (chosen.gapBytes() > 0) {
      claimGap(chosen.gapStart(), chosen.gapBytes(), freePool, byteOwner);
      shuffle.gapBytesInserted += chosen.gapBytes();
    }
    commitAdjacentGroup(
        g,
        chosen.payloadStart(),
        ratsPrefix > 0 ? total : 0,
        atomById,
        liveIndexById,
        freePool,
        byteOwner,
        placements,
        liveAtoms,
        activeSharedByOffset,
        profile,
        options,
        warnings);
  }

  private static void commitChainGroup(
      Group g,
      List<List<Span>> memberSpans,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      LinkOptions options,
      List<String> warnings) {
    for (int i = 0; i < g.members().size(); i++) {
      String mid = g.members().get(i);
      LinkAtom m = atomById.get(mid);
      List<Span> spans = memberSpans.get(i);
      boolean isNew = isNewAtom(m);
      int origOff = isNew ? -1 : m.atom().firstSpan().offset();
      boolean moved = isNew || !spans.equals(m.atom().spans());
      if (moved) {
        checkSramGuard(m.atom(), origOff, spans.get(0).offset(), options, warnings);
      }
      int idx = liveIndexById.get(mid);
      claimSpans(idx, mid, spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
      placements[idx] =
          new PlacementRecord(
              new PlacedAtom(
                  mid,
                  m.atom().kind(),
                  spans,
                  m.length(),
                  moved,
                  m.clean() && !moved,
                  m.atom().pinned(),
                  false,
                  origOff),
              0);
    }
  }

  private static void commitAdjacentGroup(
      Group g,
      int start,
      int ratsTotalLen,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings) {
    if (ratsTotalLen > 0) {
      claimRats(start - FreeSpacePool.RATS_HEADER_BYTES, freePool, byteOwner);
    }
    int cur = start;
    for (int i = 0; i < g.members().size(); i++) {
      String mid = g.members().get(i);
      LinkAtom m = atomById.get(mid);
      boolean isNew = isNewAtom(m);
      int origOff = isNew ? -1 : m.atom().firstSpan().offset();
      boolean moved = isNew || cur != origOff || m.atom().spans().size() != 1;
      if (moved) {
        checkSramGuard(m.atom(), origOff, cur, options, warnings);
      }
      Span span = Span.of(cur, m.length(), defaultBusView(profile, cur));
      List<Span> spans = Collections.singletonList(span);
      int idx = liveIndexById.get(mid);
      claimSpans(idx, mid, spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
      boolean tagHere = (i == 0 && ratsTotalLen > 0);
      placements[idx] =
          new PlacementRecord(
              new PlacedAtom(
                  mid,
                  m.atom().kind(),
                  spans,
                  m.length(),
                  moved,
                  m.clean() && !moved,
                  m.atom().pinned(),
                  tagHere,
                  origOff),
              tagHere ? ratsTotalLen : 0);
      cur += m.length();
    }
  }

  private static void allocateSameBankGroup(
      Group g,
      List<LinkAtom> pending,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      boolean expanded,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings,
      ShuffleContext shuffle,
      BankClonePlanner.ReserveSession reserveSession) {
    // Identify any bank already anchored by a placed member of this group.
    Integer placedBank = null;
    for (String mid : g.members()) {
      PlacementRecord rec = placements[liveIndexById.get(mid)];
      if (rec != null) {
        int bank = rec.placed().firstOffset() >>> 16;
        if (placedBank == null) {
          placedBank = bank;
        } else if (placedBank != bank) {
          throw new LinkException(
              "same_bank group "
                  + g.id()
                  + " members pinned/placed in different banks: "
                  + HexUtil.formatU8(placedBank)
                  + " vs "
                  + HexUtil.formatU8(bank));
        }
      }
    }
    Integer origBank = placedBank;
    if (origBank == null) {
      LinkAtom first = atomById.get(g.members().get(0));
      if (!isNewAtom(first)) {
        origBank = first.atom().firstSpan().offset() >>> 16;
      }
    }

    boolean anySramLocked = false;
    for (String mid : g.members()) {
      if (isSramLocked(atomById.get(mid).atom(), options)) {
        anySramLocked = true;
        break;
      }
    }
    boolean canMoveWholeGroup =
        g.relocatable() && !isGroupFixedByMembers(g, atomById) && !anySramLocked;

    // When shuffling an unanchored relocatable group, try shuffled candidate banks (other banks
    // first) instead of biasing to origBank.
    boolean tryAnchoredFirst =
        placedBank != null || shuffle == null || !canMoveWholeGroup;
    if (tryAnchoredFirst
        && origBank != null
        && tryPackMembersInBank(
            g,
            pending,
            origBank,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession)) {
      verifySameBank(g, liveIndexById, placements);
      return;
    }

    if (!g.relocatable() || isGroupFixedByMembers(g, atomById)) {
      int need = 0;
      for (LinkAtom pm : pending) {
        need += pm.length();
      }
      long bankFree = origBank != null ? freePool.totalFreeInRange(origBank << 16, (origBank + 1) << 16) : -1L;
      long bankHiFree = origBank != null ? freePool.totalFreeInRange((origBank << 16) + 0x8000, (origBank + 1) << 16) : -1L;
      StringBuilder resInfo = new StringBuilder();
      if (reserveSession != null && origBank != null) {
        for (BankClonePlanner.BankAtomKey bk : reserveSession.allocations().keySet()) {
          if (bk.physBank() == origBank) {
            if (resInfo.length() > 0) resInfo.append(",");
            resInfo.append(bk.origAtomId());
          }
        }
      }
      StringBuilder pendInfo = new StringBuilder();
      for (LinkAtom pm : pending) {
        if (pendInfo.length() > 0) pendInfo.append(";");
        pendInfo.append(pm.id()).append(":").append(pm.length()).append("/").append(pm.atom().totalOrigLength())
            .append(":pin=").append(pm.atom().pinned()).append(":pools=").append(pm.atom().allowedPools());
      }
      long hiLargest = origBank != null ? freePool.largestFree(Collections.singletonList(new FreeSpacePool.Interval((origBank << 16) + 0x8000, (origBank + 1) << 16)), CrossingPolicy.NO_HALF_BANK) : -1L;
      throwOutOfSpace(
          shuffle,
          "Out of free space for same_bank group "
              + g.id()
              + (origBank != null ? " in bank " + HexUtil.formatU8(origBank) : "")
              + " (pending="
              + pending.size()
              + ", need="
              + need
              + "B, bankFree="
              + bankFree
              + "B, bankHiFree="
              + bankHiFree
              + "B, hiLargest="
              + hiLargest
              + "B, reserved="
              + resInfo
              + ", members=[" + pendInfo + "])"
              + expandHint(expanded));
    }

    // Check SRAM lock before lifting already-placed clean members.
    List<LinkAtom> allMembers = new ArrayList<>(g.members().size());
    for (String mid : g.members()) {
      LinkAtom m = atomById.get(mid);
      if (isSramLocked(m.atom(), options)) {
        throw new LinkException(
            "Refusing to relocate sram_referenced same_bank member "
                + mid
                + " without allowBreakSrmCompat");
      }
      allMembers.add(m);
    }

    // Roll back already-placed members of this group so the whole group can move together.
    for (LinkAtom m : allMembers) {
      int idx = liveIndexById.get(m.id());
      PlacementRecord rec = placements[idx];
      if (rec != null) {
        for (Span s : rec.placed().spans()) {
          for (int off = s.offset(); off < s.endExclusive(); off++) {
            if (byteOwner[off] == idx) {
              byteOwner[off] = OWNER_EMPTY;
            }
          }
          freeUnownedSpan(freePool, byteOwner, s.offset(), s.endExclusive());
        }
        placements[idx] = null;
      }
    }

    List<List<Interval>> memberEligible = new ArrayList<>(allMembers.size());
    for (LinkAtom m : allMembers) {
      memberEligible.add(resolveMemberPools(g, m, freePool));
    }
    List<Integer> candidateBanks = new ArrayList<>(freePool.commonCandidateBanks(memberEligible));
    if (shuffle != null && !shuffle.strategy.useBestFit && candidateBanks.size() > 1) {
      if (origBank != null && candidateBanks.remove(origBank)) {
        shuffle.rng.shuffle(candidateBanks);
        candidateBanks.add(origBank);
      } else {
        shuffle.rng.shuffle(candidateBanks);
      }
    } else if (candidateBanks.size() > 1) {
      final boolean sortByFreeDesc =
          options.compact() || (shuffle != null && shuffle.strategy.useBestFit);
      candidateBanks.sort(
          new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
              int pa = freePool.spilloverPriorityForBank(a, memberEligible);
              int pb = freePool.spilloverPriorityForBank(b, memberEligible);
              if (pa != pb) {
                return Integer.compare(pa, pb);
              }
              if (sortByFreeDesc) {
                long fa = freePool.totalFreeInRange(a << 16, (a + 1) << 16);
                long fb = freePool.totalFreeInRange(b << 16, (b + 1) << 16);
                int c = Long.compare(fb, fa);
                if (c != 0) {
                  return c;
                }
              }
              return Integer.compare(a, b);
            }
          });
    }
    for (int bank : candidateBanks) {
      if (tryPackMembersInBank(
          g,
          allMembers,
          bank,
          liveIndexById,
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          profile,
          options,
          warnings,
          shuffle,
          reserveSession)) {
        verifySameBank(g, liveIndexById, placements);
        return;
      }
    }
    throwOutOfSpace(
        shuffle,
        "Out of free space for same_bank group "
            + g.id()
            + " across "
            + candidateBanks.size()
            + " candidate bank(s)"
            + expandHint(expanded));
  }

  private static boolean tryPackMembersInBank(
      Group g,
      List<LinkAtom> members,
      int bankIdx,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings,
      ShuffleContext shuffle,
      BankClonePlanner.ReserveSession reserveSession) {
    List<LinkAtom> ordered = new ArrayList<>(members);
    ordered.sort(
        new Comparator<LinkAtom>() {
          @Override
          public int compare(LinkAtom a, LinkAtom b) {
            int c = Integer.compare(b.length(), a.length());
            return c != 0 ? c : Hashes.compareUtf8Unsigned(a.id(), b.id());
          }
        });
    if (shuffle != null
        && (shuffle.strategy == ShuffleStrategy.FULL_SHUFFLE_STRICT_PAD
            || shuffle.strategy == ShuffleStrategy.TIERED_SHUFFLE_STRICT_PAD
            || shuffle.strategy == ShuffleStrategy.TIERED_SHUFFLE_SOFT_PAD)) {
      shuffle.rng.shuffle(ordered);
    }
    FreeSpacePool trial = freePool.copy();
    List<RandomAllocation> chosen = new ArrayList<>(ordered.size());
    List<Integer> ratsSizes = new ArrayList<>(ordered.size());
    int savedReduced = shuffle != null ? shuffle.atomsWithReducedGap : 0;
    for (LinkAtom m : ordered) {
      List<Interval> eligible = trial.restrictToBank(resolveMemberPools(g, m, trial), bankIdx);
      int ratsPrefix =
          (options.emitRatsTags() && m.length() >= 1 && m.length() <= MAX_RATS_PAYLOAD)
              ? FreeSpacePool.RATS_HEADER_BYTES
              : 0;
      Set<Integer> excl =
          m.atom().excludeHalfbankOffsets().isEmpty()
              ? null
              : new HashSet<>(m.atom().excludeHalfbankOffsets());
      int origOff = isNewAtom(m) ? -1 : m.atom().firstSpan().offset();
      RandomAllocation alloc;
      if (shuffle != null) {
        alloc =
            allocateContiguousShuffled(
                trial,
                m.length(),
                eligible,
                m.atom().alignment(),
                m.atom().crossing(),
                excl,
                ratsPrefix,
                origOff,
                shuffle);
      } else {
        Allocation bf =
            trial.findBestFit(
                m.length(), eligible, m.atom().alignment(), m.atom().crossing(), excl, ratsPrefix);
        alloc =
            bf == null
                ? null
                : new RandomAllocation(
                    bf.allocStart(), bf.allocStart(), bf.payloadStart(), 0, bf.totalReserved());
      }
      if (alloc == null) {
        if (shuffle != null) {
          shuffle.atomsWithReducedGap = savedReduced;
        }
        return false;
      }
      if (alloc.gapBytes() > 0) {
        trial.reserve(alloc.gapStart(), alloc.gapStart() + alloc.gapBytes());
      }
      trial.reserve(alloc.allocStart(), alloc.payloadStart() + m.length());
      chosen.add(alloc);
      ratsSizes.add(ratsPrefix > 0 ? m.length() : 0);
    }
    if (reserveSession != null
        && !reserveSession.tryReserveOnTrial(ordered, bankIdx, trial, placements, liveIndexById)) {
      if (shuffle != null) {
        shuffle.atomsWithReducedGap = savedReduced;
      }
      return false;
    }
    for (int i = 0; i < ordered.size(); i++) {
      LinkAtom m = ordered.get(i);
      RandomAllocation alloc = chosen.get(i);
      int ratsLen = ratsSizes.get(i);
      boolean isNew = isNewAtom(m);
      int origOff = isNew ? -1 : m.atom().firstSpan().offset();
      boolean moved = isNew || alloc.payloadStart() != origOff || m.atom().spans().size() != 1;
      if (moved) {
        checkSramGuard(m.atom(), origOff, alloc.payloadStart(), options, warnings);
      }
      if (alloc.gapBytes() > 0) {
        claimGap(alloc.gapStart(), alloc.gapBytes(), freePool, byteOwner);
        shuffle.gapBytesInserted += alloc.gapBytes();
      }
      if (ratsLen > 0) {
        claimRats(alloc.allocStart(), freePool, byteOwner);
      }
      Span span = Span.of(alloc.payloadStart(), m.length(), defaultBusView(profile, alloc.payloadStart()));
      List<Span> spans = Collections.singletonList(span);
      int idx = liveIndexById.get(m.id());
      claimSpans(idx, m.id(), spans, freePool, byteOwner, placements, liveAtoms, activeSharedByOffset);
      placements[idx] =
          new PlacementRecord(
              new PlacedAtom(
                  m.id(),
                  m.atom().kind(),
                  spans,
                  m.length(),
                  moved,
                  m.clean() && !moved,
                  false,
                  ratsLen > 0,
                  origOff),
              ratsLen);
    }
    if (reserveSession != null) {
      reserveSession.commitForAtoms(ordered, bankIdx, freePool, placements, liveIndexById);
    }
    return true;
  }

  private static void verifySameBank(
      Group g, Map<String, Integer> liveIndexById, PlacementRecord[] placements) {
    Integer bank = null;
    for (String mid : g.members()) {
      PlacementRecord rec = placements[liveIndexById.get(mid)];
      if (rec == null) {
        continue;
      }
      for (Span s : rec.placed().spans()) {
        if (s.length() == 0) {
          continue;
        }
        int bStart = s.offset() >>> 16;
        int bEnd = s.endInclusive() >>> 16;
        if (bStart != bEnd || (bank != null && bank != bStart)) {
          throw new LinkException(
              "same_bank invariant violated for group " + g.id() + " member " + mid);
        }
        bank = bStart;
      }
    }
  }

  private static List<String> effectiveGroupPoolSpecs(Group g, Map<String, LinkAtom> atomById) {
    if (!g.allowedPools().isEmpty()) {
      return g.allowedPools();
    }
    if (!g.members().isEmpty()) {
      return atomById.get(g.members().get(0)).atom().allowedPools();
    }
    return Collections.emptyList();
  }

  private static List<Interval> resolveMemberPools(Group g, LinkAtom m, FreeSpacePool freePool) {
    List<Interval> member = freePool.resolvePools(m.atom().allowedPools());
    List<Interval> group = freePool.resolvePools(g.allowedPools());
    if (member.isEmpty()) {
      return group;
    }
    if (group.isEmpty()) {
      return member;
    }
    return FreeSpacePool.intersect(member, group);
  }

  private static CrossingPolicy strictestCrossing(Group g, Map<String, LinkAtom> atomById) {
    CrossingPolicy best = CrossingPolicy.ANY;
    for (String mid : g.members()) {
      CrossingPolicy c = atomById.get(mid).atom().crossing();
      if (c == CrossingPolicy.NO_HALF_BANK) {
        return CrossingPolicy.NO_HALF_BANK;
      }
      if (c == CrossingPolicy.NO_BANK && best == CrossingPolicy.ANY) {
        best = CrossingPolicy.NO_BANK;
      }
    }
    return best;
  }

  private static void claimGap(int gapStart, int gapBytes, FreeSpacePool freePool, int[] byteOwner) {
    if (gapBytes <= 0) {
      return;
    }
    int end = gapStart + gapBytes;
    freePool.reserve(gapStart, end);
    for (int off = gapStart; off < end; off++) {
      if (byteOwner[off] != OWNER_EMPTY) {
        throw new LinkException(
            "Internal error: random padding gap overlap at " + HexUtil.formatOffset(off));
      }
      byteOwner[off] = OWNER_GAP;
    }
  }

  private static void claimRats(int ratsStart, FreeSpacePool freePool, int[] byteOwner) {
    int end = ratsStart + FreeSpacePool.RATS_HEADER_BYTES;
    freePool.reserve(ratsStart, end);
    for (int off = ratsStart; off < end; off++) {
      if (byteOwner[off] != OWNER_EMPTY) {
        throw new LinkException(
            "Internal error: RATS tag overlap at " + HexUtil.formatOffset(off));
      }
      byteOwner[off] = OWNER_RATS;
    }
  }

  private static void claimSpans(
      int liveIdx,
      String atomId,
      List<Span> spans,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset) {
    int local = 0;
    for (Span s : spans) {
      if (s.endExclusive() > byteOwner.length) {
        throw new LinkException(
            "Atom " + atomId + " span exceeds ROM size " + byteOwner.length);
      }
      freePool.reserve(s.offset(), s.endExclusive());
      for (int i = 0; i < s.length(); i++) {
        int off = s.offset() + i;
        int prev = byteOwner[off];
        if (prev == OWNER_EMPTY || prev == liveIdx) {
          byteOwner[off] = liveIdx;
        } else if (prev == OWNER_RATS) {
          throw new LinkException(
              "Atom " + atomId + " overlaps RATS header at " + HexUtil.formatOffset(off));
        } else if (prev == OWNER_GAP) {
          throw new LinkException(
              "Atom " + atomId + " overlaps random padding gap at " + HexUtil.formatOffset(off));
        } else {
          String prevId = liveAtoms.get(prev).id();
          int prevLocal = findLocalOffset(placements[prev], liveAtoms.get(prev), off);
          if (!isDeclaredShared(
              activeSharedByOffset.get(off), off, prevId, prevLocal, atomId, local + i)) {
            throw new LinkException(
                "Undeclared ROM overlap at "
                    + HexUtil.formatOffset(off)
                    + " between "
                    + prevId
                    + " and "
                    + atomId);
          }
        }
      }
      local += s.length();
    }
  }

  private static int findLocalOffset(PlacementRecord rec, LinkAtom la, int fileOffset) {
    List<Span> spans = rec != null ? rec.placed().spans() : la.atom().spans();
    int local = 0;
    for (Span s : spans) {
      if (fileOffset >= s.offset() && fileOffset < s.endExclusive()) {
        return local + (fileOffset - s.offset());
      }
      local += s.length();
    }
    return -1;
  }

  private static boolean isDeclaredShared(
      List<SharedBytes> list,
      int off,
      String idA,
      int localA,
      String idB,
      int localB) {
    if (list == null) {
      return false;
    }
    for (SharedBytes sb : list) {
      int delta = off - sb.fileOffset();
      boolean hasA = false;
      boolean hasB = false;
      for (SharedBytes.Owner o : sb.owners()) {
        if (o.atomId().equals(idA) && o.localOffset() + delta == localA) {
          hasA = true;
        }
        if (o.atomId().equals(idB) && o.localOffset() + delta == localB) {
          hasB = true;
        }
      }
      if (hasA && hasB) {
        return true;
      }
    }
    return false;
  }

  private static void freeUnownedOriginalSpans(
      LinkAtom la, FreeSpacePool freePool, int[] byteOwner) {
    for (Span s : la.atom().spans()) {
      freeUnownedSpan(freePool, byteOwner, s.offset(), s.endExclusive());
    }
  }

  private static void freeUnownedSpan(
      FreeSpacePool freePool, int[] byteOwner, int start, int end) {
    int segStart = -1;
    for (int off = start; off < end; off++) {
      if (byteOwner[off] == OWNER_EMPTY) {
        if (segStart < 0) {
          segStart = off;
        }
      } else if (segStart >= 0) {
        freePool.free(segStart, off);
        segStart = -1;
      }
    }
    if (segStart >= 0) {
      freePool.free(segStart, end);
    }
  }

  private static void checkSramGuard(
      Atom atom, int origOffset, int newOffset, LinkOptions options, List<String> warnings) {
    if (!atom.sramReferenced()) {
      return;
    }
    if (!options.allowBreakSrmCompat()) {
      throw new LinkException(
          "Refusing to relocate sram_referenced atom "
              + atom.id()
              + " from "
              + (origOffset >= 0 ? HexUtil.formatOffset(origOffset) : "<new>")
              + " to "
              + HexUtil.formatOffset(newOffset)
              + " without allowBreakSrmCompat");
    }
    warnings.add(
        "Relocated sram_referenced atom "
            + atom.id()
            + " from "
            + (origOffset >= 0 ? HexUtil.formatOffset(origOffset) : "<new>")
            + " to "
            + HexUtil.formatOffset(newOffset)
            + " (existing .srm saves may be incompatible)");
  }

  private static void writeRatsTag(byte[] out, int start, int payloadLength) {
    int sizeMinusOne = payloadLength - 1;
    int inv = sizeMinusOne ^ 0xFFFF;
    out[start] = 'S';
    out[start + 1] = 'T';
    out[start + 2] = 'A';
    out[start + 3] = 'R';
    out[start + 4] = (byte) (sizeMinusOne & 0xFF);
    out[start + 5] = (byte) ((sizeMinusOne >>> 8) & 0xFF);
    out[start + 6] = (byte) (inv & 0xFF);
    out[start + 7] = (byte) ((inv >>> 8) & 0xFF);
  }

  private static BusView defaultBusView(GameProfile profile, int fileOffset) {
    if (profile.mapMode() == MapMode.LOROM) {
      return profile.fastRom() ? BusView.LOROM_FAST : BusView.LOROM_SLOW;
    }
    if (fileOffset >= MAX_HIROM_BYTES) {
      return BusView.EX_SLOW;
    }
    return BusView.defaultForFastHiRom(fileOffset);
  }

  private static void placeDynamicUnits(
      List<AllocTask> queue,
      List<String> sameBankIds,
      Map<String, Boolean> sameBankLocked,
      Map<String, Integer> sameBankCandCount,
      boolean sameBankFirst,
      Map<String, List<LinkAtom>> sameBankPending,
      Map<String, Group> groupById,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      boolean expanded,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings,
      ShuffleContext shuffle,
      BankClonePlanner.ReserveSession reserveSession) {
    // Phase 0: Place CLONE_PER_BANK library atoms first so callers know the canonical bank.
    if (reserveSession != null) {
      for (AllocTask task : queue) {
        if (isCloneLibraryTask(task, reserveSession)) {
          executeAllocTask(
              task,
              atomById,
              liveIndexById,
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset,
              expanded,
              profile,
              options,
              warnings,
              shuffle,
              reserveSession);
        }
      }
    }

    // Partition remaining tasks/groups into MRV tiers so flexible multi-pool/multi-bank units can
    // never starve single-pool atoms, bank-locked SAME_BANK groups, or CONTIGUOUS_LO_CHAIN runs.
    List<AllocTask> chains = new ArrayList<>();
    List<AllocTask> lockedQueue = new ArrayList<>();
    List<AllocTask> flexQueue = new ArrayList<>(queue.size());
    for (AllocTask task : queue) {
      if (reserveSession != null && isCloneLibraryTask(task, reserveSession)) {
        continue;
      }
      if (task.group() != null && task.group().layout() == GroupLayout.CONTIGUOUS_LO_CHAIN) {
        chains.add(task);
      } else if (task.poolCount() <= 1) {
        lockedQueue.add(task);
      } else {
        flexQueue.add(task);
      }
    }
    List<String> lockedSameBank = new ArrayList<>();
    List<String> flexSameBank = new ArrayList<>(sameBankIds.size());
    for (String gid : sameBankIds) {
      if (Boolean.TRUE.equals(sameBankLocked.get(gid))) {
        lockedSameBank.add(gid);
      } else {
        flexSameBank.add(gid);
      }
    }

    // Phase 1a: Contiguous :LO chains (must claim consecutive :LO half-banks before :LO+:HI units).
    for (AllocTask task : chains) {
      executeAllocTask(
          task,
          atomById,
          liveIndexById,
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          expanded,
          profile,
          options,
          warnings,
          shuffle,
          reserveSession);
    }

    // Phase 1b: Single-pool tasks and bank-locked SAME_BANK groups (zero alternate pools/banks).
    if (sameBankFirst) {
      for (String gid : lockedSameBank) {
        allocateSameBankGroup(
            groupById.get(gid),
            sameBankPending.get(gid),
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
      for (AllocTask task : lockedQueue) {
        executeAllocTask(
            task,
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
    } else {
      for (AllocTask task : lockedQueue) {
        executeAllocTask(
            task,
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
      for (String gid : lockedSameBank) {
        allocateSameBankGroup(
            groupById.get(gid),
            sameBankPending.get(gid),
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
    }

    // Phase 2: Flexible multi-pool tasks and multi-bank SAME_BANK groups.
    boolean interleaveByPoolCount =
        shuffle == null
            || shuffle.strategy == ShuffleStrategy.FFD_RANDOM_BUCKET_STRICT_PAD
            || shuffle.strategy == ShuffleStrategy.FFD_RANDOM_BUCKET_SOFT_PAD
            || shuffle.strategy == ShuffleStrategy.FFD_BEST_FIT_NO_PAD;
    if (interleaveByPoolCount) {
      int qi = 0;
      int si = 0;
      while (qi < flexQueue.size() || si < flexSameBank.size()) {
        boolean pickSameBank;
        if (qi >= flexQueue.size()) {
          pickSameBank = true;
        } else if (si >= flexSameBank.size()) {
          pickSameBank = false;
        } else {
          int qPools = flexQueue.get(qi).poolCount();
          int sBanks = sameBankCandCount.get(flexSameBank.get(si));
          if (sBanks != qPools) {
            pickSameBank = sBanks < qPools;
          } else {
            pickSameBank = sameBankFirst;
          }
        }
        if (pickSameBank) {
          String gid = flexSameBank.get(si++);
          allocateSameBankGroup(
              groupById.get(gid),
              sameBankPending.get(gid),
              atomById,
              liveIndexById,
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset,
              expanded,
              profile,
              options,
              warnings,
              shuffle,
              reserveSession);
        } else {
          executeAllocTask(
              flexQueue.get(qi++),
              atomById,
              liveIndexById,
              freePool,
              byteOwner,
              placements,
              liveAtoms,
              activeSharedByOffset,
              expanded,
              profile,
              options,
              warnings,
              shuffle,
              reserveSession);
        }
      }
    } else if (sameBankFirst) {
      for (String gid : flexSameBank) {
        allocateSameBankGroup(
            groupById.get(gid),
            sameBankPending.get(gid),
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
      for (AllocTask task : flexQueue) {
        executeAllocTask(
            task,
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
    } else {
      for (AllocTask task : flexQueue) {
        executeAllocTask(
            task,
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
      for (String gid : flexSameBank) {
        allocateSameBankGroup(
            groupById.get(gid),
            sameBankPending.get(gid),
            atomById,
            liveIndexById,
            freePool,
            byteOwner,
            placements,
            liveAtoms,
            activeSharedByOffset,
            expanded,
            profile,
            options,
            warnings,
            shuffle,
            reserveSession);
      }
    }
  }

  private static boolean isCloneLibraryTask(
      AllocTask task, BankClonePlanner.ReserveSession reserveSession) {
    if (task.single() != null) {
      return reserveSession.isLibraryAtom(task.single().id());
    }
    for (String mid : task.group().members()) {
      if (reserveSession.isLibraryAtom(mid)) {
        return true;
      }
    }
    return false;
  }

  private static void executeAllocTask(
      AllocTask task,
      Map<String, LinkAtom> atomById,
      Map<String, Integer> liveIndexById,
      FreeSpacePool freePool,
      int[] byteOwner,
      PlacementRecord[] placements,
      List<LinkAtom> liveAtoms,
      Map<Integer, List<SharedBytes>> activeSharedByOffset,
      boolean expanded,
      GameProfile profile,
      LinkOptions options,
      List<String> warnings,
      ShuffleContext shuffle,
      BankClonePlanner.ReserveSession reserveSession) {
    if (task.single() != null) {
      allocateSingleton(
          task.single(),
          liveIndexById.get(task.single().id()),
          task.eligible(),
          liveIndexById,
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          expanded,
          profile,
          options,
          warnings,
          shuffle,
          reserveSession);
    } else {
      allocateGroup(
          task.group(),
          atomById,
          liveIndexById,
          task.eligible(),
          freePool,
          byteOwner,
          placements,
          liveAtoms,
          activeSharedByOffset,
          expanded,
          profile,
          options,
          warnings,
          shuffle);
    }
  }

  private static List<AllocTask> buildShuffledQueue(
      List<AllocTask> baseFfdQueue, ShuffleStrategy strategy, SplitMix64 rng) {
    List<AllocTask> chains = new ArrayList<>();
    List<AllocTask> locked = new ArrayList<>();
    List<AllocTask> flex = new ArrayList<>(baseFfdQueue.size());
    for (AllocTask t : baseFfdQueue) {
      if (t.group() != null && t.group().layout() == GroupLayout.CONTIGUOUS_LO_CHAIN) {
        chains.add(t);
      } else if (t.poolCount() <= 1) {
        locked.add(t);
      } else {
        flex.add(t);
      }
    }
    rng.shuffle(chains);
    List<AllocTask> out = new ArrayList<>(baseFfdQueue.size());
    out.addAll(chains);
    appendShuffledTasks(out, locked, strategy, rng);
    appendShuffledTasks(out, flex, strategy, rng);
    return out;
  }

  private static void appendShuffledTasks(
      List<AllocTask> out, List<AllocTask> tasks, ShuffleStrategy strategy, SplitMix64 rng) {
    if (tasks.isEmpty()) {
      return;
    }
    switch (strategy) {
      case FULL_SHUFFLE_STRICT_PAD -> {
        rng.shuffle(tasks);
        out.addAll(tasks);
      }
      case TIERED_SHUFFLE_STRICT_PAD, TIERED_SHUFFLE_SOFT_PAD -> {
        List<AllocTask> t0 = new ArrayList<>();
        List<AllocTask> t1 = new ArrayList<>();
        List<AllocTask> t2 = new ArrayList<>();
        List<AllocTask> t3 = new ArrayList<>();
        for (AllocTask t : tasks) {
          int sz = t.totalBytes();
          if (sz >= 12288) {
            t0.add(t);
          } else if (sz >= 4096) {
            t1.add(t);
          } else if (sz >= 1024) {
            t2.add(t);
          } else {
            t3.add(t);
          }
        }
        rng.shuffle(t0);
        rng.shuffle(t1);
        rng.shuffle(t2);
        rng.shuffle(t3);
        out.addAll(t0);
        out.addAll(t1);
        out.addAll(t2);
        out.addAll(t3);
      }
      case FFD_RANDOM_BUCKET_STRICT_PAD, FFD_RANDOM_BUCKET_SOFT_PAD -> {
        // Keep (poolCount asc, totalBytes desc), shuffling equal-(poolCount, totalBytes) runs.
        int i = 0;
        while (i < tasks.size()) {
          int j = i + 1;
          while (j < tasks.size()
              && tasks.get(j).poolCount() == tasks.get(i).poolCount()
              && tasks.get(j).totalBytes() == tasks.get(i).totalBytes()) {
            j++;
          }
          if (j - i > 1) {
            rng.shuffle(tasks.subList(i, j));
          }
          i = j;
        }
        out.addAll(tasks);
      }
      case FFD_BEST_FIT_NO_PAD -> out.addAll(tasks);
    }
  }

  private static List<String> buildShuffledSameBank(
      List<String> baseSameBankIds,
      Map<String, Boolean> sameBankLocked,
      Map<String, Integer> sameBankCandCount,
      Map<String, Long> sameBankBytes,
      ShuffleStrategy strategy,
      SplitMix64 rng) {
    List<String> locked = new ArrayList<>();
    List<String> flex = new ArrayList<>(baseSameBankIds.size());
    for (String gid : baseSameBankIds) {
      if (Boolean.TRUE.equals(sameBankLocked.get(gid))) {
        locked.add(gid);
      } else {
        flex.add(gid);
      }
    }
    switch (strategy) {
      case FULL_SHUFFLE_STRICT_PAD, TIERED_SHUFFLE_STRICT_PAD, TIERED_SHUFFLE_SOFT_PAD -> {
        rng.shuffle(locked);
        rng.shuffle(flex);
      }
      case FFD_RANDOM_BUCKET_STRICT_PAD, FFD_RANDOM_BUCKET_SOFT_PAD -> {
        shuffleEqualSameBankBuckets(locked, sameBankCandCount, sameBankBytes, rng);
        shuffleEqualSameBankBuckets(flex, sameBankCandCount, sameBankBytes, rng);
      }
      case FFD_BEST_FIT_NO_PAD -> {
        // Keep exact deterministic MRV + FFD order.
      }
    }
    List<String> out = new ArrayList<>(baseSameBankIds.size());
    out.addAll(locked);
    out.addAll(flex);
    return out;
  }

  private static void shuffleEqualSameBankBuckets(
      List<String> gids,
      Map<String, Integer> sameBankCandCount,
      Map<String, Long> sameBankBytes,
      SplitMix64 rng) {
    int i = 0;
    while (i < gids.size()) {
      int j = i + 1;
      int ci = sameBankCandCount.get(gids.get(i));
      long bi = sameBankBytes.get(gids.get(i));
      while (j < gids.size()
          && sameBankCandCount.get(gids.get(j)) == ci
          && sameBankBytes.get(gids.get(j)) == bi) {
        j++;
      }
      if (j - i > 1) {
        rng.shuffle(gids.subList(i, j));
      }
      i = j;
    }
  }

  private static RandomAllocation allocateContiguousShuffled(
      FreeSpacePool pool,
      int payloadLength,
      List<Interval> eligible,
      int alignment,
      CrossingPolicy crossing,
      Set<Integer> excl,
      int ratsPrefix,
      int origOffset,
      ShuffleContext shuffle) {
    if (shuffle.strategy.useBestFit) {
      Allocation bf =
          pool.findBestFit(payloadLength, eligible, alignment, crossing, excl, ratsPrefix);
      if (bf == null) {
        return null;
      }
      if (shuffle.hasPad()) {
        shuffle.atomsWithReducedGap++;
      }
      return new RandomAllocation(
          bf.allocStart(), bf.allocStart(), bf.payloadStart(), 0, bf.totalReserved());
    }
    int desiredGap = shuffle.sampleDesiredGap();
    RandomAllocation chosen =
        pool.findRandomFit(
            payloadLength,
            eligible,
            alignment,
            crossing,
            excl,
            ratsPrefix,
            desiredGap,
            origOffset,
            shuffle.strategy.randomizeOffset,
            shuffle.rng);
    if (chosen != null) {
      return chosen;
    }
    if (shuffle.strategy.softPad && desiredGap > 0) {
      chosen =
          pool.findRandomFit(
              payloadLength,
              eligible,
              alignment,
              crossing,
              excl,
              ratsPrefix,
              0,
              origOffset,
              false,
              shuffle.rng);
      if (chosen != null) {
        shuffle.atomsWithReducedGap++;
        return chosen;
      }
    }
    if (shuffle.strategy == ShuffleStrategy.FFD_RANDOM_BUCKET_SOFT_PAD) {
      Allocation bf =
          pool.findBestFit(payloadLength, eligible, alignment, crossing, excl, ratsPrefix);
      if (bf != null) {
        if (desiredGap > 0) {
          shuffle.atomsWithReducedGap++;
        }
        return new RandomAllocation(
            bf.allocStart(), bf.allocStart(), bf.payloadStart(), 0, bf.totalReserved());
      }
    }
    return null;
  }

  private static RandomAllocation allocateAdjacentShuffled(
      FreeSpacePool pool,
      int[] lengths,
      int[] aligns,
      List<Set<Integer>> excl,
      List<Interval> eligible,
      int groupAlignment,
      CrossingPolicy crossing,
      int ratsPrefix,
      int origOffset,
      ShuffleContext shuffle) {
    if (shuffle.strategy.useBestFit) {
      Allocation bf =
          pool.findBestFitAdjacent(
              lengths, aligns, excl, eligible, groupAlignment, crossing, ratsPrefix);
      if (bf == null) {
        return null;
      }
      if (shuffle.hasPad()) {
        shuffle.atomsWithReducedGap++;
      }
      return new RandomAllocation(
          bf.allocStart(), bf.allocStart(), bf.payloadStart(), 0, bf.totalReserved());
    }
    int desiredGap = shuffle.sampleDesiredGap();
    RandomAllocation chosen =
        pool.findRandomFitAdjacent(
            lengths,
            aligns,
            excl,
            eligible,
            groupAlignment,
            crossing,
            ratsPrefix,
            desiredGap,
            origOffset,
            shuffle.strategy.randomizeOffset,
            shuffle.rng);
    if (chosen != null) {
      return chosen;
    }
    if (shuffle.strategy.softPad && desiredGap > 0) {
      chosen =
          pool.findRandomFitAdjacent(
              lengths,
              aligns,
              excl,
              eligible,
              groupAlignment,
              crossing,
              ratsPrefix,
              0,
              origOffset,
              false,
              shuffle.rng);
      if (chosen != null) {
        shuffle.atomsWithReducedGap++;
        return chosen;
      }
    }
    if (shuffle.strategy == ShuffleStrategy.FFD_RANDOM_BUCKET_SOFT_PAD) {
      Allocation bf =
          pool.findBestFitAdjacent(
              lengths, aligns, excl, eligible, groupAlignment, crossing, ratsPrefix);
      if (bf != null) {
        if (desiredGap > 0) {
          shuffle.atomsWithReducedGap++;
        }
        return new RandomAllocation(
            bf.allocStart(), bf.allocStart(), bf.payloadStart(), 0, bf.totalReserved());
      }
    }
    return null;
  }

  private static void throwOutOfSpace(ShuffleContext shuffle, String message) {
    if (shuffle != null) {
      throw new AllocationOverflowException(message);
    }
    throw new LinkException(message);
  }

  private static boolean isEligibleMovable(
      LinkAtom la,
      Map<String, Group> groupOfAtom,
      Map<String, LinkAtom> atomById,
      Set<String> sharedNoDetachOwners,
      LinkOptions options) {
    if (isNewAtom(la)) {
      return true;
    }
    if (isSramLocked(la.atom(), options) || sharedNoDetachOwners.contains(la.id())) {
      return false;
    }
    Group g = groupOfAtom.get(la.id());
    if (g != null) {
      if (g.layout() == GroupLayout.SAME_BANK) {
        return !(la.atom().pinned() || la.atom().relocatable() == Relocatability.FALSE);
      }
      if (!g.relocatable() || isGroupFixedByMembers(g, atomById)) {
        return false;
      }
      for (String mid : g.members()) {
        LinkAtom m = atomById.get(mid);
        if (isSramLocked(m.atom(), options) || sharedNoDetachOwners.contains(mid)) {
          return false;
        }
      }
      return true;
    }
    if (isSingletonFixed(la.atom())) {
      return false;
    }
    return la.atom().relocatable() != Relocatability.VIA_GROUP;
  }

  private static LinkCoverage buildCoverage(
      GameProfile profile,
      int baseRomSize,
      int targetRomSize,
      long sharedOverlapBytes,
      List<LinkAtom> liveAtoms,
      List<LinkAtom> reclaimablePads,
      Map<String, PlacedAtom> placedById,
      Map<String, LinkAtom> atomById,
      Map<String, Group> groupOfAtom,
      Set<String> sharedNoDetachOwners,
      Map<String, String> inputPinReasons,
      LinkOptions options,
      ShuffleContext shuffle) {
    List<SpanMapping> spans = new ArrayList<>(liveAtoms.size() + 16);
    for (LinkAtom la : liveAtoms) {
      PlacedAtom pa = placedById.get(la.id());
      if (pa == null || la.length() == 0) {
        continue;
      }
      appendAtomSpanMappings(profile, la, pa, spans);
    }

    int movedAtoms = 0;
    long movedBytes = 0;
    int unmovedAtoms = 0;
    long unmovedBytes = 0;
    int pinnedAtoms = 0;
    long pinnedBytes = 0;
    int padAtoms = 0;
    long padBytes = 0;

    // key = kind + '\0' + codec + '\0' + pinReason -> [ma, mb, ua, ub, pa, pb, da, db]
    Map<String, long[]> buckets = new HashMap<>();
    Map<String, String[]> bucketKeys = new HashMap<>();

    for (LinkAtom pad : reclaimablePads) {
      long len = pad.atom().totalOrigLength();
      padAtoms++;
      padBytes += len;
      addBreakdown(
          buckets,
          bucketKeys,
          pad.atom().kind(),
          pad.atom().codec(),
          "padding_reclaimable",
          3,
          len);
    }

    for (LinkAtom la : liveAtoms) {
      String kind = la.atom().kind();
      String codec = la.atom().codec();
      if ("PADDING".equals(kind) && "opaque".equals(codec)) {
        long len = la.atom().totalOrigLength();
        padAtoms++;
        padBytes += len;
        addBreakdown(buckets, bucketKeys, kind, codec, "padding_fixed", 3, len);
        continue;
      }
      PlacedAtom pa = placedById.get(la.id());
      long len = la.length();
      boolean movable =
          isEligibleMovable(la, groupOfAtom, atomById, sharedNoDetachOwners, options);
      if (!movable) {
        String reason =
            resolvePinReason(la, groupOfAtom, sharedNoDetachOwners, inputPinReasons, options);
        pinnedAtoms++;
        pinnedBytes += len;
        addBreakdown(buckets, bucketKeys, kind, codec, reason, 2, len);
      } else {
        Group g = groupOfAtom.get(la.id());
        String reason;
        if (g == null) {
          reason = "movable";
        } else if (g.layout() == GroupLayout.SAME_BANK && !g.relocatable()) {
          reason = "movable_same_bank_only";
        } else {
          reason = "movable_group";
        }
        if (pa != null && pa.moved()) {
          movedAtoms++;
          movedBytes += len;
          addBreakdown(buckets, bucketKeys, kind, codec, reason, 0, len);
        } else {
          unmovedAtoms++;
          unmovedBytes += len;
          addBreakdown(buckets, bucketKeys, kind, codec, reason, 1, len);
        }
      }
    }

    List<BreakdownRow> rows = new ArrayList<>(buckets.size());
    for (Map.Entry<String, long[]> e : buckets.entrySet()) {
      String[] k = bucketKeys.get(e.getKey());
      long[] v = e.getValue();
      rows.add(
          new BreakdownRow(
              k[0],
              k[1],
              k[2],
              new CountBytes((int) v[0], v[1]),
              new CountBytes((int) v[2], v[3]),
              new CountBytes((int) v[4], v[5]),
              new CountBytes((int) v[6], v[7])));
    }

    return new LinkCoverage(
        baseRomSize,
        targetRomSize,
        sharedOverlapBytes,
        options.shuffleSeed(),
        options.padMin(),
        options.padMax(),
        shuffle != null ? shuffle.attempt : 0,
        shuffle != null ? shuffle.strategy.name() : null,
        shuffle != null ? shuffle.gapBytesInserted : 0L,
        shuffle != null ? shuffle.atomsWithReducedGap : 0,
        new CountBytes(movedAtoms, movedBytes),
        new CountBytes(unmovedAtoms, unmovedBytes),
        new CountBytes(pinnedAtoms, pinnedBytes),
        new CountBytes(padAtoms, padBytes),
        spans,
        rows);
  }

  private static String resolvePinReason(
      LinkAtom la,
      Map<String, Group> groupOfAtom,
      Set<String> sharedNoDetachOwners,
      Map<String, String> inputPinReasons,
      LinkOptions options) {
    if (isSramLocked(la.atom(), options)) {
      return "sram_referenced";
    }
    if (sharedNoDetachOwners.contains(la.id())) {
      return "shared_bytes_no_detach";
    }
    String explicit = inputPinReasons != null ? inputPinReasons.get(la.id()) : null;
    if (explicit != null && !explicit.isEmpty()) {
      return explicit;
    }
    if (la.atom().relocatable() == Relocatability.VIA_GROUP
        && !groupOfAtom.containsKey(la.id())) {
      return "via_group_ungrouped";
    }
    if (la.atom().pinned()) {
      return "pinned";
    }
    if (la.atom().relocatable() == Relocatability.FALSE) {
      return "relocatable_false";
    }
    return "group_pinned";
  }

  private static void addBreakdown(
      Map<String, long[]> buckets,
      Map<String, String[]> bucketKeys,
      String kind,
      String codec,
      String reason,
      int slot,
      long bytes) {
    String key = kind + '\0' + codec + '\0' + reason;
    long[] v = buckets.get(key);
    if (v == null) {
      v = new long[8];
      buckets.put(key, v);
      bucketKeys.put(key, new String[] {kind, codec, reason});
    }
    v[slot * 2] += 1;
    v[slot * 2 + 1] += bytes;
  }

  private static void appendAtomSpanMappings(
      GameProfile profile, LinkAtom la, PlacedAtom pa, List<SpanMapping> out) {
    List<Span> oldSpans = isNewAtom(la) ? Collections.emptyList() : la.atom().spans();
    List<Span> newSpans = pa.spans();
    int oi = 0;
    int oOff = 0;
    int oRem = 0;
    while (oi < oldSpans.size() && oRem == 0) {
      Span s = oldSpans.get(oi++);
      oOff = s.offset();
      oRem = s.length();
    }
    for (Span ns : newSpans) {
      int nOff = ns.offset();
      int nRem = ns.length();
      while (nRem > 0) {
        if (oRem > 0) {
          int take = Math.min(nRem, oRem);
          out.add(
              new SpanMapping(
                  nOff, oOff, take, defaultBusView(profile, nOff), la.atom().kind(), la.id()));
          nOff += take;
          nRem -= take;
          oOff += take;
          oRem -= take;
          while (oi < oldSpans.size() && oRem == 0) {
            Span s = oldSpans.get(oi++);
            oOff = s.offset();
            oRem = s.length();
          }
        } else {
          out.add(
              new SpanMapping(
                  nOff, -1, nRem, defaultBusView(profile, nOff), la.atom().kind(), la.id()));
          nRem = 0;
        }
      }
    }
  }

  private static String expandHint(boolean expanded) {
    return expanded ? "" : " (never expands silently; pass --expand 4M to add 2 MiB Fast HiROM)";
  }
}
