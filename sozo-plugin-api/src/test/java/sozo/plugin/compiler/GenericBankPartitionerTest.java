package sozo.plugin.compiler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collections;
import java.util.List;
import org.junit.Test;
import sozo.plugin.compiler.GenericBankPartitioner.BankPartitionException;
import sozo.plugin.compiler.GenericBankPartitioner.BankSlot;
import sozo.plugin.compiler.GenericBankPartitioner.BlockNode;
import sozo.plugin.compiler.GenericBankPartitioner.CallEdge;
import sozo.plugin.compiler.GenericBankPartitioner.HardEdge;
import sozo.plugin.compiler.GenericBankPartitioner.LiteralBlob;
import sozo.plugin.compiler.GenericBankPartitioner.PartitionInput;
import sozo.plugin.compiler.GenericBankPartitioner.PartitionResult;

public class GenericBankPartitionerTest {

  @Test
  public void contractsHardSameBankEdgesAndProtectsScarceTableBank() {
    List<BankSlot> slots =
        List.of(
            BankSlot.singlePocket("bank_81_table", 0x81, GenericBankPartitioner.TIER_RESERVED_TABLE, 4096),
            BankSlot.singlePocket("bank_82_hi", 0x82, GenericBankPartitioner.TIER_FAST_HI, 2048),
            BankSlot.singlePocket("bank_c0_lo", 0xC0, GenericBankPartitioner.TIER_GENERAL, 2048));

    List<String> allPools = List.of("bank_81_table", "bank_82_hi", "bank_c0_lo");
    List<BlockNode> blocks =
        List.of(
            new BlockNode("script_a", 300, allPools, null, false, Collections.emptyList()),
            new BlockNode("table_a", 120, allPools, null, false, Collections.emptyList()));

    PartitionResult res =
        GenericBankPartitioner.partition(
            new PartitionInput(
                slots,
                blocks,
                List.of(new HardEdge("script_a", "table_a", "LOCAL_TABLE")),
                Collections.emptyList()));

    assertEquals(1, res.components().size());
    assertEquals(
        res.assignedPoolByBlock().get("script_a"), res.assignedPoolByBlock().get("table_a"));
    // General tier (0) must be preferred over FAST_HI (1) and RESERVED_TABLE (2).
    assertEquals("bank_c0_lo", res.assignedPoolByBlock().get("script_a"));
  }

  @Test
  public void colocatesSoftAffinityCallersAndDeduplicatesSharedLiterals() {
    List<BankSlot> slots =
        List.of(
            BankSlot.singlePocket("bank_a", 0xD0, GenericBankPartitioner.TIER_FAST_HI, 2048),
            BankSlot.singlePocket("bank_b", 0xD1, GenericBankPartitioner.TIER_FAST_HI, 2048));

    List<String> pools = List.of("bank_a", "bank_b");
    LiteralBlob lit1 = new LiteralBlob("lit_1", "MSG:GREETING", 80);
    LiteralBlob lit2 = new LiteralBlob("lit_2", "MSG:GREETING", 80);

    List<BlockNode> blocks =
        List.of(
            new BlockNode("caller_1", 400, pools, null, false, List.of(lit1)),
            new BlockNode("caller_2", 350, pools, null, false, List.of(lit2)),
            new BlockNode("helper_1", 200, pools, null, true, Collections.emptyList()));

    List<CallEdge> calls =
        List.of(
            new CallEdge("caller_1", "helper_1", 3, 1),
            new CallEdge("caller_2", "helper_1", 2, 1));

    PartitionResult res =
        GenericBankPartitioner.partition(
            new PartitionInput(slots, blocks, Collections.emptyList(), calls));

    String bank = res.assignedPoolByBlock().get("caller_1");
    assertEquals(bank, res.assignedPoolByBlock().get("caller_2"));
    assertEquals(bank, res.assignedPoolByBlock().get("helper_1"));
    assertEquals(5, res.shrunkCallSites());
    assertEquals(5, res.shrunkCallBytesSaved());
    assertEquals(1, res.dedupedLiterals());
    assertEquals(80, res.dedupedLiteralBytesSaved());
    assertEquals("lit_1", res.rewrittenLiteralIds().get("lit_2"));
    assertEquals(85, res.totalBytesSaved());
  }

  @Test
  public void oneMoveRebalancerResolvesTightFragmentation() {
    // Bank A has 1000B free, Bank B has 700B free.
    // Block 1 (600B) is eligible for [A, B] -> FFD places it in Bank A (more remaining room: 400B).
    // Block 2 (800B) is eligible ONLY for [A] -> cannot fit in Bank A (only 400B left).
    // Note: FFD sorts by fewest eligible pools first, so to trigger 1-move rebalancing we give
    // Block 1 eligible [A, B] (2 pools) and Block 2 eligible [A, C] where C is already full!
    List<BankSlot> slots =
        List.of(
            BankSlot.singlePocket("bank_a", 0x82, GenericBankPartitioner.TIER_FAST_HI, 1000),
            BankSlot.singlePocket("bank_b", 0x83, GenericBankPartitioner.TIER_FAST_HI, 700),
            BankSlot.singlePocket("bank_c", 0x84, GenericBankPartitioner.TIER_FAST_HI, 500));

    List<BlockNode> blocks =
        List.of(
            new BlockNode("b_filler", 500, List.of("bank_c"), "bank_c", false, Collections.emptyList()),
            new BlockNode("b_medium", 600, List.of("bank_a", "bank_b"), null, false, Collections.emptyList()),
            new BlockNode("b_large", 800, List.of("bank_a", "bank_c"), null, false, Collections.emptyList()));

    // b_large has 2 eligible pools (size 800) so it goes BEFORE b_medium (2 pools, size 600).
    // Wait: to make b_medium go FIRST, make b_medium bigger? No, if b_medium is 600 and b_large is 550:
    // Bank A = 1000, Bank B = 700, Bank C = 500 (filled by b_filler).
    // b_medium (600, [A, B]) goes first -> placed in Bank A (rem 400).
    // b_large (550, [A, C]) goes second -> C has 0, A has 400 -> FFD fails -> 1-move moves b_medium
    // from A to B (rem 100) and places b_large in A (rem 450)!
    List<BlockNode> tightBlocks =
        List.of(
            new BlockNode("b_filler", 500, List.of("bank_c"), "bank_c", false, Collections.emptyList()),
            new BlockNode("b_medium", 600, List.of("bank_a", "bank_b"), null, false, Collections.emptyList()),
            new BlockNode("b_tight", 550, List.of("bank_a", "bank_c"), null, false, Collections.emptyList()));

    PartitionResult res =
        GenericBankPartitioner.partition(
            new PartitionInput(slots, tightBlocks, Collections.emptyList(), Collections.emptyList()));

    assertEquals(1, res.rebalancerMoves());
    assertEquals("bank_b", res.assignedPoolByBlock().get("b_medium"));
    assertEquals("bank_a", res.assignedPoolByBlock().get("b_tight"));
  }

  @Test
  public void twoSwapRebalancerResolvesSwapRequiredFragmentation() {
    // Bank A = 1000B, Bank B = 1000B, Bank C = 500B (pinned full).
    // Greedy FFD order (all 2 eligible pools, sorted by size descending):
    // 1. blk_big (700B, [A, B]) -> placed in A (A rem = 300B)
    // 2. blk_mid (600B, [A, B]) -> placed in B (B rem = 400B)
    // 3. blk_small (350B, [A, B]) -> placed in B (B rem = 50B)
    // 4. blk_extra (400B, [A, C]) -> C has 0, A has 300B, B not eligible!
    //    Can 1-move work?
    //    - Moving blk_big (700) from A to B fails (B only has 50 free).
    //    Can 2-swap work?
    //    - Swap blk_big (700 in A) with blk_mid (600 in B):
    //      New A = {blk_mid (600), blk_extra (400)} = 1000 <= 1000!
    //      New B = {blk_small (350), blk_big (700)} = 1050 > 1000 (no).
    //    - Wait: make blk_small = 250B!
    //      Then B has {blk_mid(600), blk_small(250)} = 850 (rem 150).
    //      1-move of blk_big(700) to B fails (150 < 700).
    //      2-swap blk_big(700 in A) <-> blk_mid(600 in B):
    //        New A = {blk_mid(600), blk_extra(400)} = 1000 <= 1000!
    //        New B = {blk_small(250), blk_big(700)} = 950 <= 1000!
    List<BankSlot> slots =
        List.of(
            BankSlot.singlePocket("bank_a", 0x82, GenericBankPartitioner.TIER_FAST_HI, 1000),
            BankSlot.singlePocket("bank_b", 0x83, GenericBankPartitioner.TIER_FAST_HI, 1000),
            BankSlot.singlePocket("bank_c", 0x84, GenericBankPartitioner.TIER_FAST_HI, 500));

    List<BlockNode> blocks =
        List.of(
            new BlockNode("c_pin", 500, List.of("bank_c"), "bank_c", false, Collections.emptyList()),
            new BlockNode("blk_big", 700, List.of("bank_a", "bank_b"), null, false, Collections.emptyList()),
            new BlockNode("blk_mid", 600, List.of("bank_a", "bank_b"), null, false, Collections.emptyList()),
            new BlockNode("blk_small", 250, List.of("bank_a", "bank_b"), null, false, Collections.emptyList()),
            new BlockNode("blk_extra", 400, List.of("bank_a", "bank_c"), null, false, Collections.emptyList()));

    PartitionResult res =
        GenericBankPartitioner.partition(
            new PartitionInput(slots, blocks, Collections.emptyList(), Collections.emptyList()));

    assertEquals(1, res.rebalancerSwaps());
    assertEquals("bank_b", res.assignedPoolByBlock().get("blk_big"));
    assertEquals("bank_a", res.assignedPoolByBlock().get("blk_mid"));
    assertEquals("bank_a", res.assignedPoolByBlock().get("blk_extra"));
    assertEquals("bank_b", res.assignedPoolByBlock().get("blk_small"));
  }

  @Test
  public void throwsActionableExceptionOnConflictingPinsOrOverflow() {
    List<BankSlot> slots =
        List.of(
            BankSlot.singlePocket("bank_a", 0x82, GenericBankPartitioner.TIER_FAST_HI, 256),
            BankSlot.singlePocket("bank_b", 0x83, GenericBankPartitioner.TIER_FAST_HI, 256));

    try {
      GenericBankPartitioner.partition(
          new PartitionInput(
              slots,
              List.of(
                  new BlockNode("x", 64, List.of("bank_a"), "bank_a", false, Collections.emptyList()),
                  new BlockNode("y", 64, List.of("bank_b"), "bank_b", false, Collections.emptyList())),
              List.of(new HardEdge("x", "y", "JSR_ABS")),
              Collections.emptyList()));
      fail("Expected BankPartitionException for conflicting pins");
    } catch (BankPartitionException expected) {
      assertTrue(expected.getMessage().contains("Conflicting pinned pools"));
    }

    try {
      GenericBankPartitioner.partition(
          new PartitionInput(
              slots,
              List.of(
                  new BlockNode("too_big", 512, List.of("bank_a", "bank_b"), null, false, Collections.emptyList())),
              Collections.emptyList(),
              Collections.emptyList()));
      fail("Expected BankPartitionException for capacity overflow");
    } catch (BankPartitionException expected) {
      assertTrue(expected.getMessage().contains("Unable to place component"));
    }
  }
}
