package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.profile.MemoryPool;

/**
 * Automatic memory-pool scarcity inference derived from pool addressing constraints and pinned /
 * single-pool atoms, protecting scarce fixed-bank table pools (such as {@code $81:HI} / {@code
 * $8C:HI}) and {@code FAST_HI} script banks from lower-constraint data without requiring hand-coded
 * {@code spillover_priority} values in profile JSONs.
 *
 * <p>When a {@link MemoryPool} also declares an explicit {@link MemoryPool#spilloverPriority()},
 * that value is honored as an optional override/floor via {@code Math.max(inferredTier,
 * explicitPriority)}.
 */
public final class PoolScarcity {

  /** General pools (e.g. {@code HIROM_FULL}-only {@code :LO} half-banks and expansion tiers). */
  public static final int TIER_GENERAL = 0;

  /** Base {@code FAST_HI} pools suitable for 65C816 actor scripts and engine code. */
  public static final int TIER_FAST_HI = 1;

  /** Scarce base {@code FAST_HI} pools dominated by fixed-bank pointer/level/data tables. */
  public static final int TIER_RESERVED_TABLE = 2;

  private static final int HEAVY_TABLE_BYTES_THRESHOLD = 1024;
  private static final int COMPACT_TABLE_BYTES_THRESHOLD = 256;
  private static final int HEAVY_POINTER_TABLE_COUNT_THRESHOLD = 8;

  private PoolScarcity() {}

  /** Per-pool scarcity breakdown computed from active {@link MemoryPool}s and {@link Atom}s. */
  public record PoolMetrics(
      String poolId,
      int inferredTier,
      int effectivePriority,
      int fixedTableBytes,
      int pointerTableCount,
      int singlePoolScriptBytes,
      int engineCodeBytes) {
    public PoolMetrics {
      Objects.requireNonNull(poolId, "poolId");
    }
  }

  /** Analyzes every active pool and returns deterministic per-pool scarcity metrics. */
  public static Map<String, PoolMetrics> analyze(
      List<MemoryPool> activePools, List<Atom> atoms) {
    Objects.requireNonNull(activePools, "activePools");
    List<Atom> safeAtoms = atoms != null ? atoms : Collections.emptyList();

    Map<String, MemoryPool> byId = new LinkedHashMap<>(activePools.size() * 2 + 1);
    List<MemoryPool> sortedByOffset = new ArrayList<>(activePools);
    sortedByOffset.sort(
        (a, b) -> {
          int c = Integer.compare(a.fileStart(), b.fileStart());
          return c != 0 ? c : a.id().compareTo(b.id());
        });
    for (MemoryPool p : activePools) {
      byId.put(p.id(), p);
    }

    Map<String, int[]> counters = new HashMap<>(activePools.size() * 2 + 1);
    for (MemoryPool p : activePools) {
      // [0]=fixedTableBytes, [1]=pointerTableCount, [2]=singlePoolScriptBytes, [3]=engineCodeBytes
      counters.put(p.id(), new int[4]);
    }

    for (Atom a : safeAtoms) {
      if (a == null || a.spans().isEmpty()) {
        continue;
      }
      String kind = a.kind();
      if ("PADDING".equals(kind) || "GAP".equals(kind)) {
        continue;
      }
      int origLen = a.totalOrigLength();
      if (origLen <= 0) {
        continue;
      }
      MemoryPool ownerPool = resolveExclusivePool(a, byId, sortedByOffset);
      if (ownerPool == null) {
        continue;
      }
      int[] c = counters.get(ownerPool.id());
      if (c == null) {
        continue;
      }
      String id = a.id();
      boolean isPointerTable =
          "POINTER_TABLE".equals(kind)
              || "TABLE".equals(kind)
              || id.startsWith("ptrtbl.");
      boolean isTableLike =
          isPointerTable
              || "LEVEL_DATA".equals(kind)
              || ("CPU_DATA".equals(kind) && (id.startsWith("table.") || id.startsWith("ptrtbl.")));
      if (isTableLike) {
        c[0] += origLen;
        if (isPointerTable) {
          c[1]++;
        }
      } else if ("SCRIPT_CODE".equals(kind)
          || "SCRIPT_TEXT".equals(kind)
          || "SCRIPT_RAW".equals(kind)) {
        c[2] += origLen;
      } else if ("CODE".equals(kind)) {
        c[3] += origLen;
      }
    }

    Map<String, PoolMetrics> out = new LinkedHashMap<>(activePools.size() * 2 + 1);
    for (MemoryPool p : activePools) {
      int[] c = counters.get(p.id());
      int fixedTableBytes = c[0];
      int pointerTableCount = c[1];
      int singlePoolScriptBytes = c[2];
      int engineCodeBytes = c[3];

      int inferredTier;
      boolean isBase = "base".equalsIgnoreCase(p.tier());
      boolean isFastHi = p.busViews().contains(BusView.FAST_HI);
      if (!isBase || !isFastHi) {
        inferredTier = TIER_GENERAL;
      } else if (fixedTableBytes >= HEAVY_TABLE_BYTES_THRESHOLD
          || pointerTableCount >= HEAVY_POINTER_TABLE_COUNT_THRESHOLD
          || (fixedTableBytes >= COMPACT_TABLE_BYTES_THRESHOLD
              && fixedTableBytes > singlePoolScriptBytes
              && fixedTableBytes > engineCodeBytes)) {
        inferredTier = TIER_RESERVED_TABLE;
      } else {
        inferredTier = TIER_FAST_HI;
      }

      int effective = Math.max(inferredTier, p.spilloverPriority());
      out.put(
          p.id(),
          new PoolMetrics(
              p.id(),
              inferredTier,
              effective,
              fixedTableBytes,
              pointerTableCount,
              singlePoolScriptBytes,
              engineCodeBytes));
    }
    return Collections.unmodifiableMap(out);
  }

  /** Convenience helper returning {@code poolId -> effectivePriority} from raw {@link Atom}s. */
  public static Map<String, Integer> inferEffectivePriorities(
      List<MemoryPool> activePools, List<Atom> atoms) {
    Map<String, PoolMetrics> metrics = analyze(activePools, atoms);
    Map<String, Integer> out = new LinkedHashMap<>(metrics.size() * 2 + 1);
    for (Map.Entry<String, PoolMetrics> e : metrics.entrySet()) {
      out.put(e.getKey(), Integer.valueOf(e.getValue().effectivePriority()));
    }
    return Collections.unmodifiableMap(out);
  }

  /** Convenience helper returning {@code poolId -> effectivePriority} from {@link LinkAtom}s. */
  public static Map<String, Integer> inferEffectivePrioritiesFromLinkAtoms(
      List<MemoryPool> activePools, List<LinkAtom> linkAtoms) {
    if (linkAtoms == null || linkAtoms.isEmpty()) {
      return inferEffectivePriorities(activePools, Collections.emptyList());
    }
    List<Atom> atoms = new ArrayList<>(linkAtoms.size());
    for (LinkAtom la : linkAtoms) {
      atoms.add(la.atom());
    }
    return inferEffectivePriorities(activePools, atoms);
  }

  private static MemoryPool resolveExclusivePool(
      Atom a, Map<String, MemoryPool> byId, List<MemoryPool> sortedByOffset) {
    if (a.allowedPools().size() == 1) {
      MemoryPool exact = byId.get(a.allowedPools().get(0));
      if (exact != null) {
        return exact;
      }
    }
    if (!a.pinned() && a.relocatable() != Relocatability.FALSE) {
      return null;
    }
    Span first = a.firstSpan();
    int off = first.offset();
    int lo = 0;
    int hi = sortedByOffset.size() - 1;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      MemoryPool p = sortedByOffset.get(mid);
      if (off < p.fileStart()) {
        hi = mid - 1;
      } else if (off >= p.fileEnd()) {
        lo = mid + 1;
      } else {
        return p;
      }
    }
    return null;
  }
}
