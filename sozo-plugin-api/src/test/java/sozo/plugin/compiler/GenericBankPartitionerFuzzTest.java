package sozo.plugin.compiler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.Test;
import sozo.plugin.compiler.GenericBankPartitioner.BankPartitionException;
import sozo.plugin.compiler.GenericBankPartitioner.BankSlot;
import sozo.plugin.compiler.GenericBankPartitioner.BlockNode;
import sozo.plugin.compiler.GenericBankPartitioner.CallEdge;
import sozo.plugin.compiler.GenericBankPartitioner.HardEdge;
import sozo.plugin.compiler.GenericBankPartitioner.LiteralBlob;
import sozo.plugin.compiler.GenericBankPartitioner.PartitionInput;
import sozo.plugin.compiler.GenericBankPartitioner.PartitionResult;

public class GenericBankPartitionerFuzzTest {

  @Test
  public void seededFuzzVerifiesAllPartitioningAndSavingsInvariants() {
    Random rng = new Random(0xBA4C_F022L);
    int succeeded = 0;

    for (int trial = 0; trial < 250; trial++) {
      int numBanks = 3 + rng.nextInt(6);
      List<BankSlot> slots = new ArrayList<>(numBanks);
      List<String> allPoolIds = new ArrayList<>(numBanks);
      for (int b = 0; b < numBanks; b++) {
        String pid = "bank_" + b;
        allPoolIds.add(pid);
        int tier = (b == 0) ? GenericBankPartitioner.TIER_RESERVED_TABLE : (b % 2);
        int pocketCount = 1 + rng.nextInt(3);
        List<Integer> pockets = new ArrayList<>(pocketCount);
        for (int p = 0; p < pocketCount; p++) {
          pockets.add(256 + rng.nextInt(1536));
        }
        slots.add(new BankSlot(pid, 0xC0 + b, tier, pockets));
      }

      int numBlocks = 4 + rng.nextInt(16);
      List<BlockNode> blocks = new ArrayList<>(numBlocks);
      int litCounter = 0;
      String[] sharedKeys = new String[] {"STR:A", "STR:B", "STR:C", "STR:D"};
      int[] sharedSizes = new int[] {32, 48, 64, 96};

      for (int i = 0; i < numBlocks; i++) {
        String bid = "blk_" + i;
        int codeBytes = 40 + rng.nextInt(320);
        // Pick a non-empty subset of eligible pools
        List<String> eligible = new ArrayList<>();
        for (String pid : allPoolIds) {
          if (rng.nextDouble() < 0.75) {
            eligible.add(pid);
          }
        }
        if (eligible.isEmpty()) {
          eligible.add(allPoolIds.get(rng.nextInt(numBanks)));
        }
        String pinned = (rng.nextDouble() < 0.1) ? eligible.get(rng.nextInt(eligible.size())) : null;
        boolean helper = rng.nextDouble() < 0.25;

        List<LiteralBlob> lits = new ArrayList<>();
        int litCount = rng.nextInt(3);
        for (int l = 0; l < litCount; l++) {
          int keyIdx = rng.nextInt(sharedKeys.length);
          lits.add(new LiteralBlob("lit_" + (litCounter++), sharedKeys[keyIdx], sharedSizes[keyIdx]));
        }
        blocks.add(new BlockNode(bid, codeBytes, eligible, pinned, helper, lits));
      }

      // Random hard edges (chains/stars/cycles)
      List<HardEdge> hardEdges = new ArrayList<>();
      int hardCount = rng.nextInt(Math.max(1, numBlocks / 2));
      for (int h = 0; h < hardCount; h++) {
        int a = rng.nextInt(numBlocks);
        int b = rng.nextInt(numBlocks);
        if (a != b) {
          hardEdges.add(new HardEdge("blk_" + a, "blk_" + b, "HARD_" + h));
        }
      }

      // Random soft call edges
      List<CallEdge> callEdges = new ArrayList<>();
      int callCount = rng.nextInt(numBlocks);
      for (int c = 0; c < callCount; c++) {
        int caller = rng.nextInt(numBlocks);
        int callee = rng.nextInt(numBlocks);
        if (caller != callee) {
          callEdges.add(new CallEdge("blk_" + caller, "blk_" + callee, 1 + rng.nextInt(4), 1));
        }
      }

      PartitionInput input = new PartitionInput(slots, blocks, hardEdges, callEdges);
      PartitionResult res;
      try {
        res = GenericBankPartitioner.partition(input);
      } catch (BankPartitionException infeasible) {
        continue; // Infeasible random instance cleanly rejected
      }
      succeeded++;

      // 1. Determinism check
      PartitionResult res2 = GenericBankPartitioner.partition(input);
      assertEquals("Non-deterministic placement on trial " + trial, res.assignedPoolByBlock(), res2.assignedPoolByBlock());
      assertEquals(res.totalBytesSaved(), res2.totalBytesSaved());

      // 2. Hard SAME_BANK edges respected
      for (HardEdge he : hardEdges) {
        assertEquals(
            "HardEdge violated on trial " + trial,
            res.assignedPoolByBlock().get(he.blockA()),
            res.assignedPoolByBlock().get(he.blockB()));
      }

      // 3. Pinned and eligible pool constraints respected
      Map<String, BlockNode> blockMap = new HashMap<>();
      for (BlockNode b : blocks) {
        blockMap.put(b.id(), b);
        String assigned = res.assignedPoolByBlock().get(b.id());
        assertTrue("Assigned pool not eligible on trial " + trial, b.eligiblePools().contains(assigned));
        if (b.pinnedPoolId() != null) {
          assertEquals("Pinned pool violated on trial " + trial, b.pinnedPoolId(), assigned);
        }
      }

      // 4. Independent pocket-capacity verification (with same-bank literal dedup)
      Map<String, BankSlot> slotMap = new HashMap<>();
      for (BankSlot s : slots) {
        slotMap.put(s.poolId(), s);
      }
      Map<String, List<Integer>> atomsByPool = new HashMap<>();
      Map<String, Set<String>> seenLitKeysByPool = new HashMap<>();
      for (BlockNode b : blocks) {
        String pool = res.assignedPoolByBlock().get(b.id());
        List<Integer> poolAtoms = atomsByPool.computeIfAbsent(pool, k -> new ArrayList<>());
        if (b.conservativeCodeBytes() > 0) {
          poolAtoms.add(b.conservativeCodeBytes());
        }
        Set<String> seenKeys = seenLitKeysByPool.computeIfAbsent(pool, k -> new HashSet<>());
        for (LiteralBlob lit : b.localLiterals()) {
          if (seenKeys.add(lit.contentKey()) && lit.byteSize() > 0) {
            poolAtoms.add(lit.byteSize());
          }
        }
      }
      for (Map.Entry<String, List<Integer>> e : atomsByPool.entrySet()) {
        assertTrue(
            "Bank pocket overflow in " + e.getKey() + " on trial " + trial,
            fitsInPockets(slotMap.get(e.getKey()), e.getValue()));
      }

      // 5. Ground-truth call-shrinking & literal-dedup accounting check
      Map<String, Set<String>> callerBanksByCallee = new HashMap<>();
      for (CallEdge ce : callEdges) {
        callerBanksByCallee
            .computeIfAbsent(ce.calleeBlockId(), k -> new HashSet<>())
            .add(res.assignedPoolByBlock().get(ce.callerBlockId()));
      }
      int expectedShrunkSites = 0;
      int expectedShrunkBytes = 0;
      for (CallEdge ce : callEdges) {
        String cp = res.assignedPoolByBlock().get(ce.callerBlockId());
        String tp = res.assignedPoolByBlock().get(ce.calleeBlockId());
        BlockNode callee = blockMap.get(ce.calleeBlockId());
        if (cp.equals(tp)
            && callee.shrinkEligibleHelper()
            && callerBanksByCallee.get(ce.calleeBlockId()).size() == 1) {
          expectedShrunkSites += ce.callSites();
          expectedShrunkBytes += ce.callSites() * ce.bytesSavedPerSite();
        }
      }
      assertEquals("shrunkCallSites mismatch on trial " + trial, expectedShrunkSites, res.shrunkCallSites());
      assertEquals("shrunkCallBytesSaved mismatch on trial " + trial, expectedShrunkBytes, res.shrunkCallBytesSaved());

      Map<String, Map<String, Integer>> litCountsByPool = new HashMap<>();
      int expectedDedupCount = 0;
      int expectedDedupBytes = 0;
      for (BlockNode b : blocks) {
        String pool = res.assignedPoolByBlock().get(b.id());
        Map<String, Integer> seen = litCountsByPool.computeIfAbsent(pool, k -> new LinkedHashMap<>());
        for (LiteralBlob lit : b.localLiterals()) {
          if (seen.containsKey(lit.contentKey())) {
            expectedDedupCount++;
            expectedDedupBytes += lit.byteSize();
          } else {
            seen.put(lit.contentKey(), lit.byteSize());
          }
        }
      }
      assertEquals("dedupedLiterals mismatch on trial " + trial, expectedDedupCount, res.dedupedLiterals());
      assertEquals("dedupedLiteralBytesSaved mismatch on trial " + trial, expectedDedupBytes, res.dedupedLiteralBytesSaved());
    }

    assertTrue("Expected >= 150 feasible random partitions, got " + succeeded, succeeded >= 150);
  }

  @Test
  public void scarcityProtectionNeverUsesReservedTableBankWhenGeneralBanksSuffice() {
    Random rng = new Random(0x5CA8C171L);
    for (int trial = 0; trial < 50; trial++) {
      List<BankSlot> slots =
          List.of(
              BankSlot.singlePocket("bank_reserved", 0xE7, GenericBankPartitioner.TIER_RESERVED_TABLE, 4096),
              BankSlot.singlePocket("bank_fast_1", 0x82, GenericBankPartitioner.TIER_FAST_HI, 2048),
              BankSlot.singlePocket("bank_fast_2", 0x83, GenericBankPartitioner.TIER_FAST_HI, 2048));
      List<String> all = List.of("bank_reserved", "bank_fast_1", "bank_fast_2");
      List<BlockNode> blocks = new ArrayList<>();
      int budget = 0;
      for (int i = 0; i < 8; i++) {
        int sz = 100 + rng.nextInt(250);
        if (budget + sz > 3200) {
          break;
        }
        budget += sz;
        blocks.add(new BlockNode("b_" + i, sz, all, null, false, Collections.emptyList()));
      }
      PartitionResult res =
          GenericBankPartitioner.partition(
              new PartitionInput(slots, blocks, Collections.emptyList(), Collections.emptyList()));
      assertFalse(
          "Reserved table bank should not be touched on trial " + trial,
          res.usedPools().contains("bank_reserved"));
    }
  }

  private static boolean fitsInPockets(BankSlot slot, List<Integer> atoms) {
    List<Integer> sorted = new ArrayList<>(atoms);
    sorted.sort(Collections.reverseOrder());
    int[] pockets = new int[slot.freePockets().size()];
    for (int i = 0; i < pockets.length; i++) {
      pockets[i] = slot.freePockets().get(i);
    }
    for (int sz : sorted) {
      int best = -1;
      int bestRem = Integer.MAX_VALUE;
      for (int i = 0; i < pockets.length; i++) {
        if (pockets[i] >= sz && (pockets[i] - sz) < bestRem) {
          bestRem = pockets[i] - sz;
          best = i;
        }
      }
      if (best < 0) {
        return false;
      }
      pockets[best] -= sz;
    }
    return true;
  }
}
