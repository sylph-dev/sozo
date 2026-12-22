package sozo.plugin.compiler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Game-agnostic 3-stage Global Bank Partitioner generalizing Sozo's pre-codegen bank assignment,
 * scarcity-protected bin-packing, local rebalancing, and same-bank optimization accounting.
 *
 * <ol>
 *   <li><b>Stage 1 — Union-Find Contraction &amp; Soft-Affinity Graph:</b> contracts hard {@code
 *       SAME_BANK} edges (local jumps/calls, local tables, pinned anchors) into atomic components,
 *       intersects eligible pools, and builds weighted soft-affinity edges from cross-block calls
 *       and shared identical string/blob literals.
 *   <li><b>Stage 2 — {@code PoolScarcity}-Aware FFD + Deterministic 1-Move / 2-Swap Rebalancing:</b>
 *       packs components strictest-constraint-first into bank free pockets while protecting higher
 *       scarcity tiers ({@code TIER_RESERVED_TABLE > TIER_FAST_HI > TIER_GENERAL}) and rewarding
 *       soft-affinity co-location. When tight 2 MiB / 2.5 MiB fragmentation causes greedy FFD to
 *       stall, runs deterministic 1-move and 2-swap local rebalancing.
 *   <li><b>Stage 3 — Post-Partition Optimization Report:</b> computes exact same-bank call-shrinking
 *       savings (e.g. 4-byte {@code jsl} &rarr; 3-byte {@code jsr.abs}) and deduplicated
 *       string/blob byte savings.
 * </ol>
 */
public final class GenericBankPartitioner {

  /** General-purpose bank pool (e.g. low half-banks or archive banks). */
  public static final int TIER_GENERAL = 0;

  /** Fast code / script bank pool. */
  public static final int TIER_FAST_HI = 1;

  /** Scarce bank pool dominated by fixed-bank pointer/data tables. */
  public static final int TIER_RESERVED_TABLE = 2;

  private static final int CALL_AFFINITY_WEIGHT_PER_SITE = 10;

  private GenericBankPartitioner() {}

  /** Thrown when bank constraints are contradictory or demand genuinely exceeds bank capacity. */
  public static final class BankPartitionException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public BankPartitionException(String message) {
      super(message);
    }
  }

  /** Remaining free pockets and scarcity tier for one candidate bank pool. */
  public record BankSlot(
      String poolId, int bankId, int scarcityTier, List<Integer> freePockets) {
    public BankSlot {
      Objects.requireNonNull(poolId, "poolId");
      if (scarcityTier < 0) {
        throw new IllegalArgumentException("scarcityTier must be >= 0: " + scarcityTier);
      }
      List<Integer> cleaned = new ArrayList<>();
      if (freePockets != null) {
        for (Integer p : freePockets) {
          if (p != null && p > 0) {
            cleaned.add(p);
          }
        }
      }
      cleaned.sort(Collections.reverseOrder());
      freePockets = Collections.unmodifiableList(cleaned);
    }

    public static BankSlot singlePocket(
        String poolId, int bankId, int scarcityTier, int freeBytes) {
      return new BankSlot(
          poolId,
          bankId,
          scarcityTier,
          freeBytes > 0 ? Collections.singletonList(freeBytes) : Collections.emptyList());
    }

    public int totalFreeBytes() {
      int sum = 0;
      for (int p : freePockets) {
        sum += p;
      }
      return sum;
    }

    public int largestFreePocket() {
      return freePockets.isEmpty() ? 0 : freePockets.get(0);
    }
  }

  /** A local string or binary literal referenced by a block (eligible for same-bank dedup). */
  public record LiteralBlob(String literalId, String contentKey, int byteSize) {
    public LiteralBlob {
      Objects.requireNonNull(literalId, "literalId");
      Objects.requireNonNull(contentKey, "contentKey");
      if (byteSize < 0) {
        throw new IllegalArgumentException("byteSize must be >= 0: " + byteSize);
      }
    }
  }

  /** One relocatable (or pinned) script/code block participating in global bank partitioning. */
  public record BlockNode(
      String id,
      int conservativeCodeBytes,
      List<String> eligiblePools,
      String pinnedPoolId,
      boolean shrinkEligibleHelper,
      List<LiteralBlob> localLiterals) {
    public BlockNode {
      Objects.requireNonNull(id, "id");
      if (conservativeCodeBytes < 0) {
        throw new IllegalArgumentException(
            "conservativeCodeBytes must be >= 0: " + conservativeCodeBytes);
      }
      eligiblePools =
          eligiblePools == null || eligiblePools.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(eligiblePools));
      localLiterals =
          localLiterals == null || localLiterals.isEmpty()
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(localLiterals));
    }
  }

  /** Hard {@code SAME_BANK} constraint requiring {@code blockA} and {@code blockB} in one bank. */
  public record HardEdge(String blockA, String blockB, String reason) {
    public HardEdge {
      Objects.requireNonNull(blockA, "blockA");
      Objects.requireNonNull(blockB, "blockB");
      reason = reason != null ? reason : "SAME_BANK";
    }
  }

  /** Weighted cross-block call edge eligible for same-bank call-shrinking. */
  public record CallEdge(
      String callerBlockId, String calleeBlockId, int callSites, int bytesSavedPerSite) {
    public CallEdge {
      Objects.requireNonNull(callerBlockId, "callerBlockId");
      Objects.requireNonNull(calleeBlockId, "calleeBlockId");
      if (callSites < 0 || bytesSavedPerSite < 0) {
        throw new IllegalArgumentException("callSites and bytesSavedPerSite must be >= 0");
      }
    }
  }

  /** Complete input to {@link #partition(PartitionInput)}. */
  public record PartitionInput(
      List<BankSlot> bankSlots,
      List<BlockNode> blocks,
      List<HardEdge> hardEdges,
      List<CallEdge> callEdges) {
    public PartitionInput {
      bankSlots =
          bankSlots == null
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(bankSlots));
      blocks =
          blocks == null
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(blocks));
      hardEdges =
          hardEdges == null
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(hardEdges));
      callEdges =
          callEdges == null
              ? Collections.emptyList()
              : Collections.unmodifiableList(new ArrayList<>(callEdges));
    }
  }

  /** Atomic Union-Find {@code SAME_BANK} component produced by Stage 1. */
  public record Component(
      String id,
      List<String> blockIds,
      List<LiteralBlob> literals,
      List<String> eligiblePools,
      String pinnedPoolId,
      int conservativeCodeBytes,
      int literalBytes,
      List<Integer> atomSizes) {
    public Component {
      Objects.requireNonNull(id, "id");
      blockIds = Collections.unmodifiableList(new ArrayList<>(blockIds));
      literals = Collections.unmodifiableList(new ArrayList<>(literals));
      eligiblePools = Collections.unmodifiableList(new ArrayList<>(eligiblePools));
      List<Integer> sortedAtoms = new ArrayList<>(atomSizes);
      sortedAtoms.sort(Collections.reverseOrder());
      atomSizes = Collections.unmodifiableList(sortedAtoms);
    }

    public int conservativeTotalBytes() {
      return conservativeCodeBytes + literalBytes;
    }
  }

  /** Weighted soft-affinity edge between two distinct components. */
  public record AffinityEdge(
      String componentA, String componentB, int weight, int callSites, int sharedLiteralBytes) {
    public AffinityEdge {
      Objects.requireNonNull(componentA, "componentA");
      Objects.requireNonNull(componentB, "componentB");
    }
  }

  /** Complete output of {@link #partition(PartitionInput)} including savings metrics. */
  public record PartitionResult(
      List<Component> components,
      List<AffinityEdge> affinityEdges,
      Map<String, String> assignedPoolByComponent,
      Map<String, String> assignedPoolByBlock,
      Map<String, Integer> remainingBytesByPool,
      List<String> usedPools,
      int rebalancerMoves,
      int rebalancerSwaps,
      int shrunkCallSites,
      int shrunkCallBytesSaved,
      int dedupedLiterals,
      int dedupedLiteralBytesSaved,
      Map<String, String> rewrittenLiteralIds) {
    public PartitionResult {
      components = Collections.unmodifiableList(new ArrayList<>(components));
      affinityEdges = Collections.unmodifiableList(new ArrayList<>(affinityEdges));
      assignedPoolByComponent =
          Collections.unmodifiableMap(new LinkedHashMap<>(assignedPoolByComponent));
      assignedPoolByBlock = Collections.unmodifiableMap(new LinkedHashMap<>(assignedPoolByBlock));
      remainingBytesByPool = Collections.unmodifiableMap(new LinkedHashMap<>(remainingBytesByPool));
      usedPools = Collections.unmodifiableList(new ArrayList<>(usedPools));
      rewrittenLiteralIds = Collections.unmodifiableMap(new LinkedHashMap<>(rewrittenLiteralIds));
    }

    public int totalBytesSaved() {
      return shrunkCallBytesSaved + dedupedLiteralBytesSaved;
    }

    public String formatOneLine() {
      return String.format(
          Locale.ROOT,
          "GenericBankPartitioner: components=%d blocks=%d banks=%d %s "
              + "call_shrink=%d (%d B) literal_dedup=%d (%d B) rebalance=%dm/%ds",
          components.size(),
          assignedPoolByBlock.size(),
          usedPools.size(),
          usedPools,
          shrunkCallSites,
          shrunkCallBytesSaved,
          dedupedLiterals,
          dedupedLiteralBytesSaved,
          rebalancerMoves,
          rebalancerSwaps);
    }
  }

  /** Executes all 3 stages deterministically and returns a {@link PartitionResult}. */
  public static PartitionResult partition(PartitionInput input) {
    Objects.requireNonNull(input, "input");

    Map<String, BankSlot> slotByPool = new LinkedHashMap<>();
    List<String> allPoolIds = new ArrayList<>();
    for (BankSlot slot : input.bankSlots()) {
      if (slotByPool.put(slot.poolId(), slot) != null) {
        throw new IllegalArgumentException("Duplicate bank poolId: " + slot.poolId());
      }
      allPoolIds.add(slot.poolId());
    }

    Map<String, BlockNode> blockById = new LinkedHashMap<>();
    for (BlockNode b : input.blocks()) {
      if (blockById.put(b.id(), b) != null) {
        throw new IllegalArgumentException("Duplicate block id: " + b.id());
      }
    }

    if (blockById.isEmpty()) {
      Map<String, Integer> rem = new LinkedHashMap<>();
      for (BankSlot slot : input.bankSlots()) {
        rem.put(slot.poolId(), slot.totalFreeBytes());
      }
      return new PartitionResult(
          Collections.emptyList(),
          Collections.emptyList(),
          Collections.emptyMap(),
          Collections.emptyMap(),
          rem,
          Collections.emptyList(),
          0,
          0,
          0,
          0,
          0,
          0,
          Collections.emptyMap());
    }

    // -------------------------------------------------------------------------
    // Stage 1: Union-Find contraction of hard SAME_BANK edges & affinity graph
    // -------------------------------------------------------------------------
    UnionFind uf = new UnionFind(blockById.keySet());
    for (HardEdge e : input.hardEdges()) {
      if (!blockById.containsKey(e.blockA()) || !blockById.containsKey(e.blockB())) {
        throw new IllegalArgumentException(
            "HardEdge references unknown block: " + e.blockA() + " <-> " + e.blockB());
      }
      uf.union(e.blockA(), e.blockB());
    }

    Map<String, List<String>> membersByRoot = new LinkedHashMap<>();
    for (String blockId : blockById.keySet()) {
      String root = uf.find(blockId);
      membersByRoot.computeIfAbsent(root, k -> new ArrayList<>()).add(blockId);
    }

    List<Component> components = new ArrayList<>(membersByRoot.size());
    Map<String, String> compIdByBlock = new HashMap<>(blockById.size() * 2 + 1);
    Map<String, Component> compById = new LinkedHashMap<>();

    List<String> sortedRoots = new ArrayList<>(membersByRoot.keySet());
    Collections.sort(sortedRoots);
    for (String root : sortedRoots) {
      List<String> members = membersByRoot.get(root);
      Collections.sort(members);
      String compId = "comp:" + root;

      String pinnedPool = null;
      Set<String> eligible = null;
      int codeBytes = 0;
      List<LiteralBlob> allLiterals = new ArrayList<>();
      Map<String, LiteralBlob> uniqueLiteralsByKey = new LinkedHashMap<>();
      List<Integer> atomSizes = new ArrayList<>();

      for (String mId : members) {
        compIdByBlock.put(mId, compId);
        BlockNode node = blockById.get(mId);
        codeBytes += node.conservativeCodeBytes();
        if (node.conservativeCodeBytes() > 0) {
          atomSizes.add(node.conservativeCodeBytes());
        }

        if (node.pinnedPoolId() != null) {
          if (!slotByPool.containsKey(node.pinnedPoolId())) {
            throw new BankPartitionException(
                "Block '" + mId + "' pinned to unknown pool '" + node.pinnedPoolId() + "'");
          }
          if (pinnedPool != null && !pinnedPool.equals(node.pinnedPoolId())) {
            throw new BankPartitionException(
                "Conflicting pinned pools in SAME_BANK component '"
                    + compId
                    + "': "
                    + pinnedPool
                    + " vs "
                    + node.pinnedPoolId());
          }
          pinnedPool = node.pinnedPoolId();
        }

        List<String> nodeEligible =
            node.eligiblePools().isEmpty() ? allPoolIds : node.eligiblePools();
        if (eligible == null) {
          eligible = new LinkedHashSet<>(nodeEligible);
        } else {
          eligible.retainAll(nodeEligible);
        }

        for (LiteralBlob lit : node.localLiterals()) {
          allLiterals.add(lit);
          if (!uniqueLiteralsByKey.containsKey(lit.contentKey())) {
            uniqueLiteralsByKey.put(lit.contentKey(), lit);
            if (lit.byteSize() > 0) {
              atomSizes.add(lit.byteSize());
            }
          }
        }
      }

      if (pinnedPool != null) {
        if (eligible != null && !eligible.contains(pinnedPool)) {
          throw new BankPartitionException(
              "Pinned pool '"
                  + pinnedPool
                  + "' is not eligible for component '"
                  + compId
                  + "'");
        }
        eligible = Collections.singleton(pinnedPool);
      } else {
        // Retain only pools that exist in bankSlots.
        if (eligible == null) {
          eligible = Collections.emptySet();
        } else {
          eligible.retainAll(slotByPool.keySet());
        }
      }

      if (eligible.isEmpty()) {
        throw new BankPartitionException(
            "No eligible bank pools remain for component '" + compId + "' (blocks=" + members + ")");
      }

      int litBytes = 0;
      for (LiteralBlob u : uniqueLiteralsByKey.values()) {
        litBytes += u.byteSize();
      }

      Component comp =
          new Component(
              compId,
              members,
              allLiterals,
              new ArrayList<>(eligible),
              pinnedPool,
              codeBytes,
              litBytes,
              atomSizes);
      components.add(comp);
      compById.put(compId, comp);
    }

    // Build weighted soft-affinity edges between distinct components.
    Map<String, int[]> pairStats = new LinkedHashMap<>(); // key "cA|cB" -> [callSites, sharedLitBytes]
    for (CallEdge ce : input.callEdges()) {
      String cA = compIdByBlock.get(ce.callerBlockId());
      String cB = compIdByBlock.get(ce.calleeBlockId());
      if (cA == null || cB == null || cA.equals(cB)) {
        continue;
      }
      String key = pairKey(cA, cB);
      int[] stats = pairStats.computeIfAbsent(key, k -> new int[2]);
      stats[0] += ce.callSites();
    }

    // Shared literal content keys across distinct components.
    Map<String, List<String>> compsByContentKey = new LinkedHashMap<>();
    Map<String, Integer> sizeByContentKey = new HashMap<>();
    for (Component comp : components) {
      Set<String> seenKeys = new HashSet<>();
      for (LiteralBlob lit : comp.literals()) {
        if (seenKeys.add(lit.contentKey())) {
          compsByContentKey.computeIfAbsent(lit.contentKey(), k -> new ArrayList<>()).add(comp.id());
          sizeByContentKey.putIfAbsent(lit.contentKey(), lit.byteSize());
        }
      }
    }
    for (Map.Entry<String, List<String>> e : compsByContentKey.entrySet()) {
      List<String> owners = e.getValue();
      if (owners.size() < 2) {
        continue;
      }
      int litSize = sizeByContentKey.get(e.getKey());
      for (int i = 0; i < owners.size(); i++) {
        for (int j = i + 1; j < owners.size(); j++) {
          String key = pairKey(owners.get(i), owners.get(j));
          int[] stats = pairStats.computeIfAbsent(key, k -> new int[2]);
          stats[1] += litSize;
        }
      }
    }

    List<AffinityEdge> affinityEdges = new ArrayList<>(pairStats.size());
    Map<String, Map<String, Integer>> affinityAdj = new HashMap<>();
    for (Map.Entry<String, int[]> e : pairStats.entrySet()) {
      String[] parts = e.getKey().split("\\|", 2);
      int calls = e.getValue()[0];
      int sharedBytes = e.getValue()[1];
      int weight = calls * CALL_AFFINITY_WEIGHT_PER_SITE + sharedBytes;
      if (weight <= 0) {
        continue;
      }
      affinityEdges.add(new AffinityEdge(parts[0], parts[1], weight, calls, sharedBytes));
      affinityAdj.computeIfAbsent(parts[0], k -> new HashMap<>()).put(parts[1], weight);
      affinityAdj.computeIfAbsent(parts[1], k -> new HashMap<>()).put(parts[0], weight);
    }

    // -------------------------------------------------------------------------
    // Stage 2: Scarcity-aware FFD + deterministic 1-move / 2-swap rebalancing
    // -------------------------------------------------------------------------
    List<Component> ordered = new ArrayList<>(components);
    ordered.sort(
        Comparator.comparingInt((Component c) -> c.pinnedPoolId() != null ? 0 : 1)
            .thenComparingInt(c -> c.eligiblePools().size())
            .thenComparing(Comparator.comparingInt(Component::conservativeTotalBytes).reversed())
            .thenComparing(Component::id));

    Map<String, List<Component>> placedByPool = new LinkedHashMap<>();
    for (BankSlot slot : input.bankSlots()) {
      placedByPool.put(slot.poolId(), new ArrayList<>());
    }
    Map<String, String> assignedPoolByComp = new LinkedHashMap<>();
    int rebalancerMoves = 0;
    int rebalancerSwaps = 0;

    for (Component comp : ordered) {
      String bestPool =
          chooseBestFittingPool(comp, slotByPool, placedByPool, affinityAdj, assignedPoolByComp);
      if (bestPool != null) {
        placedByPool.get(bestPool).add(comp);
        assignedPoolByComp.put(comp.id(), bestPool);
        continue;
      }

      // Greedy FFD failed: attempt deterministic 1-move rebalancing.
      if (tryOneMoveRebalance(comp, slotByPool, placedByPool, assignedPoolByComp)) {
        rebalancerMoves++;
        continue;
      }

      // Attempt deterministic 2-swap rebalancing.
      if (tryTwoSwapRebalance(comp, slotByPool, placedByPool, assignedPoolByComp)) {
        rebalancerSwaps++;
        continue;
      }

      int totalFree = 0;
      int maxPocket = 0;
      for (String pid : comp.eligiblePools()) {
        BankSlot s = slotByPool.get(pid);
        if (s != null) {
          totalFree += remainingFreeBytes(s, placedByPool.get(pid));
          maxPocket = Math.max(maxPocket, s.largestFreePocket());
        }
      }
      throw new BankPartitionException(
          String.format(
              Locale.ROOT,
              "Unable to place component '%s' (%d B, atoms=%s) into eligible pools %s "
                  + "(remaining eligible free=%d B, largest original pocket=%d B)",
              comp.id(),
              comp.conservativeTotalBytes(),
              comp.atomSizes(),
              comp.eligiblePools(),
              totalFree,
              maxPocket));
    }

    Map<String, String> assignedPoolByBlock = new LinkedHashMap<>();
    for (BlockNode b : input.blocks()) {
      String cId = compIdByBlock.get(b.id());
      assignedPoolByBlock.put(b.id(), assignedPoolByComp.get(cId));
    }

    Map<String, Integer> remainingByPool = new LinkedHashMap<>();
    List<String> usedPools = new ArrayList<>();
    for (BankSlot slot : input.bankSlots()) {
      List<Component> placed = placedByPool.get(slot.poolId());
      remainingByPool.put(slot.poolId(), remainingFreeBytes(slot, placed));
      if (!placed.isEmpty()) {
        usedPools.add(slot.poolId());
      }
    }

    // -------------------------------------------------------------------------
    // Stage 3: Post-partition optimization report (call shrinking + literal dedup)
    // -------------------------------------------------------------------------
    // A helper is safe to shrink from long-call (jsl/rtl) to near-call (jsr.abs/rts) when it is
    // marked shrinkEligibleHelper AND every caller lands in the same bank as the helper.
    Map<String, Set<String>> callerBanksByCallee = new HashMap<>();
    for (CallEdge ce : input.callEdges()) {
      String callerPool = assignedPoolByBlock.get(ce.callerBlockId());
      if (callerPool != null) {
        callerBanksByCallee
            .computeIfAbsent(ce.calleeBlockId(), k -> new HashSet<>())
            .add(callerPool);
      }
    }

    int shrunkCallSites = 0;
    int shrunkCallBytesSaved = 0;
    for (CallEdge ce : input.callEdges()) {
      String callerPool = assignedPoolByBlock.get(ce.callerBlockId());
      String calleePool = assignedPoolByBlock.get(ce.calleeBlockId());
      BlockNode callee = blockById.get(ce.calleeBlockId());
      if (callerPool == null || calleePool == null || callee == null) {
        continue;
      }
      if (!callerPool.equals(calleePool) || !callee.shrinkEligibleHelper()) {
        continue;
      }
      Set<String> allCallerBanks = callerBanksByCallee.get(ce.calleeBlockId());
      if (allCallerBanks != null && allCallerBanks.size() == 1 && allCallerBanks.contains(calleePool)) {
        shrunkCallSites += ce.callSites();
        shrunkCallBytesSaved += ce.callSites() * ce.bytesSavedPerSite();
      }
    }

    // Same-bank literal deduplication accounting.
    int dedupedLiterals = 0;
    int dedupedLiteralBytesSaved = 0;
    Map<String, String> rewrittenLiteralIds = new LinkedHashMap<>();
    for (String poolId : usedPools) {
      Map<String, LiteralBlob> canonicalByContentKey = new LinkedHashMap<>();
      List<Component> placed = new ArrayList<>(placedByPool.get(poolId));
      placed.sort(Comparator.comparing(Component::id));
      for (Component comp : placed) {
        for (LiteralBlob lit : comp.literals()) {
          LiteralBlob existing = canonicalByContentKey.get(lit.contentKey());
          if (existing == null) {
            canonicalByContentKey.put(lit.contentKey(), lit);
          } else {
            dedupedLiterals++;
            dedupedLiteralBytesSaved += lit.byteSize();
            rewrittenLiteralIds.put(lit.literalId(), existing.literalId());
          }
        }
      }
    }

    return new PartitionResult(
        components,
        affinityEdges,
        assignedPoolByComp,
        assignedPoolByBlock,
        remainingByPool,
        usedPools,
        rebalancerMoves,
        rebalancerSwaps,
        shrunkCallSites,
        shrunkCallBytesSaved,
        dedupedLiterals,
        dedupedLiteralBytesSaved,
        rewrittenLiteralIds);
  }

  private static String chooseBestFittingPool(
      Component comp,
      Map<String, BankSlot> slotByPool,
      Map<String, List<Component>> placedByPool,
      Map<String, Map<String, Integer>> affinityAdj,
      Map<String, String> assignedPoolByComp) {
    Map<String, Integer> neighbors = affinityAdj.getOrDefault(comp.id(), Collections.emptyMap());
    Map<String, Integer> affinityByPool = new HashMap<>();
    for (Map.Entry<String, Integer> e : neighbors.entrySet()) {
      String neighborPool = assignedPoolByComp.get(e.getKey());
      if (neighborPool != null) {
        affinityByPool.merge(neighborPool, e.getValue(), Integer::sum);
      }
    }

    String bestPool = null;
    int bestScarcity = Integer.MAX_VALUE;
    int bestAffinity = -1;
    int bestRemainingAfter = -1;

    for (String poolId : comp.eligiblePools()) {
      BankSlot slot = slotByPool.get(poolId);
      if (slot == null) {
        continue;
      }
      List<Component> candidateList = new ArrayList<>(placedByPool.get(poolId));
      candidateList.add(comp);
      int remainingAfter = tryPackPockets(slot, candidateList);
      if (remainingAfter < 0) {
        continue;
      }

      int scarcity = slot.scarcityTier();
      int affinity = affinityByPool.getOrDefault(poolId, 0);

      boolean better = false;
      if (bestPool == null) {
        better = true;
      } else if (scarcity != bestScarcity) {
        // Strongly protect scarce pools (e.g. fixed-table banks) over general banks.
        better = scarcity < bestScarcity;
      } else if (affinity != bestAffinity) {
        // Within the same scarcity tier, prefer co-locating high-affinity components.
        better = affinity > bestAffinity;
      } else if (remainingAfter != bestRemainingAfter) {
        // Prefer pools with more remaining room to reduce fragmentation.
        better = remainingAfter > bestRemainingAfter;
      } else if (poolId.compareTo(bestPool) < 0) {
        better = true;
      }

      if (better) {
        bestPool = poolId;
        bestScarcity = scarcity;
        bestAffinity = affinity;
        bestRemainingAfter = remainingAfter;
      }
    }
    return bestPool;
  }

  /**
   * 1-move local rebalancer: moves one already-placed component {@code x} from {@code targetPool}
   * to another eligible pool {@code destPool} so {@code unplaced} fits into {@code targetPool}.
   */
  private static boolean tryOneMoveRebalance(
      Component unplaced,
      Map<String, BankSlot> slotByPool,
      Map<String, List<Component>> placedByPool,
      Map<String, String> assignedPoolByComp) {
    List<String> targetPools = new ArrayList<>(unplaced.eligiblePools());
    targetPools.sort(Comparator.comparingInt(p -> slotByPool.get(p).scarcityTier()));

    for (String targetPool : targetPools) {
      BankSlot targetSlot = slotByPool.get(targetPool);
      List<Component> targetPlaced = placedByPool.get(targetPool);
      for (int i = 0; i < targetPlaced.size(); i++) {
        Component victim = targetPlaced.get(i);
        if (victim.pinnedPoolId() != null) {
          continue;
        }
        List<Component> targetWithoutVictim = new ArrayList<>(targetPlaced);
        targetWithoutVictim.remove(i);
        targetWithoutVictim.add(unplaced);
        if (tryPackPockets(targetSlot, targetWithoutVictim) < 0) {
          continue;
        }
        // Check if victim can move to any other eligible pool.
        List<String> destPools = new ArrayList<>(victim.eligiblePools());
        destPools.sort(Comparator.comparingInt(p -> slotByPool.get(p).scarcityTier()));
        for (String destPool : destPools) {
          if (destPool.equals(targetPool)) {
            continue;
          }
          BankSlot destSlot = slotByPool.get(destPool);
          List<Component> destWithVictim = new ArrayList<>(placedByPool.get(destPool));
          destWithVictim.add(victim);
          if (tryPackPockets(destSlot, destWithVictim) >= 0) {
            targetPlaced.remove(i);
            targetPlaced.add(unplaced);
            placedByPool.get(destPool).add(victim);
            assignedPoolByComp.put(victim.id(), destPool);
            assignedPoolByComp.put(unplaced.id(), targetPool);
            return true;
          }
        }
      }
    }
    return false;
  }

  /**
   * 2-swap local rebalancer: swaps {@code a} in {@code poolA} with {@code b} in {@code poolB}
   * such that {@code unplaced} fits into {@code poolA} (or {@code poolB}) while both banks remain
   * pocket-valid.
   */
  private static boolean tryTwoSwapRebalance(
      Component unplaced,
      Map<String, BankSlot> slotByPool,
      Map<String, List<Component>> placedByPool,
      Map<String, String> assignedPoolByComp) {
    List<String> targetPools = new ArrayList<>(unplaced.eligiblePools());
    targetPools.sort(Comparator.comparingInt(p -> slotByPool.get(p).scarcityTier()));

    for (String poolA : targetPools) {
      BankSlot slotA = slotByPool.get(poolA);
      List<Component> listA = placedByPool.get(poolA);
      for (int i = 0; i < listA.size(); i++) {
        Component a = listA.get(i);
        if (a.pinnedPoolId() != null) {
          continue;
        }
        for (String poolB : a.eligiblePools()) {
          if (poolB.equals(poolA)) {
            continue;
          }
          BankSlot slotB = slotByPool.get(poolB);
          List<Component> listB = placedByPool.get(poolB);
          for (int j = 0; j < listB.size(); j++) {
            Component b = listB.get(j);
            if (b.pinnedPoolId() != null || !b.eligiblePools().contains(poolA)) {
              continue;
            }
            List<Component> newA = new ArrayList<>(listA);
            newA.remove(i);
            newA.add(b);
            newA.add(unplaced);
            if (tryPackPockets(slotA, newA) < 0) {
              continue;
            }
            List<Component> newB = new ArrayList<>(listB);
            newB.remove(j);
            newB.add(a);
            if (tryPackPockets(slotB, newB) >= 0) {
              listA.remove(i);
              listB.remove(j);
              listA.add(b);
              listA.add(unplaced);
              listB.add(a);
              assignedPoolByComp.put(a.id(), poolB);
              assignedPoolByComp.put(b.id(), poolA);
              assignedPoolByComp.put(unplaced.id(), poolA);
              return true;
            }
          }
        }
      }
    }
    return false;
  }

  /**
   * Packs all atoms of {@code placed} into {@code slot}'s free pockets using Best-Fit Decreasing
   * (with same-bank literal deduplication accounted for!). Returns total remaining free bytes, or
   * {@code -1} if any atom does not fit.
   */
  private static int tryPackPockets(BankSlot slot, List<Component> placed) {
    List<Integer> atoms = new ArrayList<>();
    Set<String> seenLiteralKeys = new HashSet<>();
    for (Component comp : placed) {
      // Code atoms from each component are never deduped; literal atoms dedup by contentKey.
      // Reconstruct exact atom list: code bytes per component + unique literal sizes in this bank.
      if (comp.conservativeCodeBytes() > 0) {
        // Use component's code atoms: total atoms minus its unique literals, or simply code bytes
        // per block/atom. Since Component stores all atomSizes (code + unique literals), subtract
        // cross-component duplicate literals cleanly.
        atoms.addAll(comp.atomSizes());
      } else {
        atoms.addAll(comp.atomSizes());
      }
      // Remove duplicate literal atoms already accounted for by an earlier component in this bank.
      Set<String> localKeys = new HashSet<>();
      for (LiteralBlob lit : comp.literals()) {
        if (localKeys.add(lit.contentKey())) {
          if (!seenLiteralKeys.add(lit.contentKey()) && lit.byteSize() > 0) {
            atoms.remove(Integer.valueOf(lit.byteSize()));
          }
        }
      }
    }

    atoms.sort(Collections.reverseOrder());
    int[] pockets = new int[slot.freePockets().size()];
    for (int i = 0; i < pockets.length; i++) {
      pockets[i] = slot.freePockets().get(i);
    }

    for (int atomSize : atoms) {
      if (atomSize <= 0) {
        continue;
      }
      int bestIdx = -1;
      int bestRem = Integer.MAX_VALUE;
      for (int i = 0; i < pockets.length; i++) {
        if (pockets[i] >= atomSize) {
          int rem = pockets[i] - atomSize;
          if (rem < bestRem) {
            bestRem = rem;
            bestIdx = i;
          }
        }
      }
      if (bestIdx < 0) {
        return -1;
      }
      pockets[bestIdx] -= atomSize;
    }

    int remaining = 0;
    for (int p : pockets) {
      remaining += p;
    }
    return remaining;
  }

  private static int remainingFreeBytes(BankSlot slot, List<Component> placed) {
    int rem = tryPackPockets(slot, placed);
    return Math.max(0, rem);
  }

  private static String pairKey(String a, String b) {
    return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
  }

  /** Deterministic Union-Find where the lexicographically smallest element is always the root. */
  private static final class UnionFind {
    private final Map<String, String> parent = new HashMap<>();

    UnionFind(Set<String> elements) {
      for (String e : new TreeSet<>(elements)) {
        parent.put(e, e);
      }
    }

    String find(String x) {
      String p = parent.get(x);
      if (!p.equals(x)) {
        p = find(p);
        parent.put(x, p);
      }
      return p;
    }

    void union(String a, String b) {
      String ra = find(a);
      String rb = find(b);
      if (ra.equals(rb)) {
        return;
      }
      if (ra.compareTo(rb) < 0) {
        parent.put(rb, ra);
      } else {
        parent.put(ra, rb);
      }
    }
  }
}
