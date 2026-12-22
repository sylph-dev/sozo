package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import sozo.kintsugi.ir.BusView;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.profile.MemoryPool;

/**
 * Deterministic disjoint-interval free-space allocator over a flat physical SNES ROM address space
 * and a list of declarative {@link MemoryPool}s.
 *
 * <p>Supports logical pool aliases ({@code ANY}, {@code ANY_FAST_HI}, {@code ANY_HIROM_LO}, {@code
 * ANY_HIROM_HALF}, {@code ANY_HIROM_FULL}, {@code ANY_LOROM}, {@code ANY_LOROM_FAST}, {@code
 * CONTIG_LO_CHAIN}, {@code ANY_EXPAND}, {@code EXPAND_4M}) as well as exact/case-insensitive pool
 * IDs from the active {@link sozo.kintsugi.profile.GameProfile}.
 */
final class FreeSpacePool {
  static final int HALF_BANK = 0x8000;
  static final int FULL_BANK = 0x10000;
  static final int RATS_HEADER_BYTES = 8;

  /** Half-open physical ROM interval {@code [start, end)}. */
  record Interval(int start, int end) {
    int length() {
      return end - start;
    }
  }

  /** Result of a contiguous allocation (with optional 8-byte RATS prefix before {@code payloadStart}). */
  record Allocation(int allocStart, int payloadStart, int totalReserved) {}

  /**
   * Result of a randomized contiguous allocation with an optional leading random-filled gap {@code
   * [gapStart, allocStart)} and optional 8-byte RATS prefix {@code [allocStart, payloadStart)}.
   */
  record RandomAllocation(
      int gapStart, int allocStart, int payloadStart, int gapBytes, int totalReserved) {}

  /** Result of a {@code contiguous_lo_chain} placement (either member spans or failure reason). */
  record ChainAllocation(List<List<Span>> memberSpans, String failureReason) {
    boolean ok() {
      return memberSpans != null;
    }
  }

  private final int romSize;
  private final List<MemoryPool> pools;
  private final int[] poolPriorityByIndex;
  private final Map<String, MemoryPool> exactById;
  private final Map<String, MemoryPool> lowerById;
  private final TreeMap<Integer, Integer> free; // start -> endExclusive, disjoint & coalesced

  FreeSpacePool(int romSize, List<MemoryPool> activePools) {
    this(romSize, activePools, null);
  }

  FreeSpacePool(
      int romSize, List<MemoryPool> activePools, Map<String, Integer> effectivePoolPriorities) {
    if (romSize <= 0) {
      throw new IllegalArgumentException("romSize must be > 0: " + romSize);
    }
    this.romSize = romSize;
    List<MemoryPool> sorted = new ArrayList<>(Objects.requireNonNull(activePools, "activePools"));
    sorted.sort(
        new Comparator<MemoryPool>() {
          @Override
          public int compare(MemoryPool a, MemoryPool b) {
            int c = Integer.compare(a.fileStart(), b.fileStart());
            return c != 0 ? c : a.id().compareTo(b.id());
          }
        });
    this.pools = Collections.unmodifiableList(sorted);
    this.poolPriorityByIndex = new int[sorted.size()];
    this.exactById = new HashMap<>(sorted.size() * 2 + 1);
    this.lowerById = new HashMap<>(sorted.size() * 2 + 1);
    for (int i = 0; i < sorted.size(); i++) {
      MemoryPool p = sorted.get(i);
      this.exactById.put(p.id(), p);
      this.lowerById.put(p.id().toLowerCase(Locale.ROOT), p);
      Integer override =
          effectivePoolPriorities != null ? effectivePoolPriorities.get(p.id()) : null;
      this.poolPriorityByIndex[i] =
          override != null ? Math.max(0, override.intValue()) : p.spilloverPriority();
    }
    this.free = new TreeMap<>();
  }

  private FreeSpacePool(FreeSpacePool other) {
    this.romSize = other.romSize;
    this.pools = other.pools;
    this.poolPriorityByIndex = other.poolPriorityByIndex;
    this.exactById = other.exactById;
    this.lowerById = other.lowerById;
    this.free = new TreeMap<>(other.free);
  }

  FreeSpacePool copy() {
    return new FreeSpacePool(this);
  }

  void restoreFrom(FreeSpacePool snapshot) {
    this.free.clear();
    this.free.putAll(snapshot.free);
  }

  int romSize() {
    return romSize;
  }

  List<MemoryPool> pools() {
    return pools;
  }

  /**
   * Returns the effective scarcity/spillover priority of the pool enclosing {@code offset}, or
   * {@code 0} if no pool matches. Lower priority values are preferred first during allocation so
   * general pools are used before constrained table/script banks.
   */
  int spilloverPriorityAt(int offset) {
    int lo = 0;
    int hi = pools.size() - 1;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      MemoryPool p = pools.get(mid);
      if (offset < p.fileStart()) {
        hi = mid - 1;
      } else if (offset >= p.fileEnd()) {
        lo = mid + 1;
      } else {
        return poolPriorityByIndex[mid];
      }
    }
    return 0;
  }

  /**
   * Returns the lowest effective scarcity/spillover priority among pools overlapping {@code
   * bankIdx} and the union of {@code memberEligible}, or {@code 0} if none. Used to keep SAME_BANK
   * groups out of table-reserved banks ({@code $81:HI}, {@code $8C:HI}) while general/script banks
   * have room.
   */
  int spilloverPriorityForBank(int bankIdx, List<List<Interval>> memberEligible) {
    int bankStart = bankIdx << 16;
    int bankEnd = Math.min(romSize, bankStart + FULL_BANK);
    int best = Integer.MAX_VALUE;
    for (int i = 0; i < pools.size(); i++) {
      MemoryPool p = pools.get(i);
      if (p.fileEnd() <= bankStart || p.fileStart() >= bankEnd) {
        continue;
      }
      boolean used = false;
      for (List<Interval> ivs : memberEligible) {
        if (overlapsAny(ivs, p.fileStart(), p.fileEnd())) {
          used = true;
          break;
        }
      }
      int prio = poolPriorityByIndex[i];
      if (used && prio < best) {
        best = prio;
      }
    }
    return best == Integer.MAX_VALUE ? 0 : best;
  }

  /** Marks {@code [start, end)} as free, coalescing with any touching or overlapping intervals. */
  void free(int start, int end) {
    if (start == end) {
      return;
    }
    checkRange(start, end);
    int newStart = start;
    int newEnd = end;
    Map.Entry<Integer, Integer> floor = free.floorEntry(start);
    if (floor != null && floor.getValue() >= start) {
      newStart = floor.getKey();
      if (floor.getValue() > newEnd) {
        newEnd = floor.getValue();
      }
      free.remove(floor.getKey());
    }
    while (true) {
      Map.Entry<Integer, Integer> next = free.ceilingEntry(newStart);
      if (next == null || next.getKey() > newEnd) {
        break;
      }
      if (next.getValue() > newEnd) {
        newEnd = next.getValue();
      }
      free.remove(next.getKey());
    }
    free.put(newStart, newEnd);
  }

  /** Removes {@code [start, end)} from free intervals (idempotent on already-reserved bytes). */
  void reserve(int start, int end) {
    if (start == end) {
      return;
    }
    checkRange(start, end);
    Map.Entry<Integer, Integer> floor = free.floorEntry(start);
    if (floor != null && floor.getValue() > start) {
      int fStart = floor.getKey();
      int fEnd = floor.getValue();
      free.remove(fStart);
      if (fStart < start) {
        free.put(fStart, start);
      }
      if (fEnd > end) {
        free.put(end, fEnd);
        return;
      }
    }
    while (true) {
      Map.Entry<Integer, Integer> next = free.ceilingEntry(start);
      if (next == null || next.getKey() >= end) {
        break;
      }
      int nStart = next.getKey();
      int nEnd = next.getValue();
      free.remove(nStart);
      if (nEnd > end) {
        free.put(end, nEnd);
        break;
      }
    }
  }

  /** Returns {@code true} if every byte in {@code [start, end)} is currently free. */
  boolean isFree(int start, int end) {
    if (start == end) {
      return true;
    }
    if (start < 0 || end < start || end > romSize) {
      return false;
    }
    Map.Entry<Integer, Integer> floor = free.floorEntry(start);
    return floor != null && floor.getValue() >= end;
  }

  /** Resolves a list of pool IDs / logical aliases into coalesced, sorted physical intervals. */
  List<Interval> resolvePools(List<String> specs) {
    if (specs == null || specs.isEmpty()) {
      return Collections.emptyList();
    }
    List<Interval> raw = new ArrayList<>();
    for (String spec : specs) {
      if (spec == null || spec.isEmpty()) {
        continue;
      }
      MemoryPool exact = exactById.get(spec);
      if (exact != null) {
        addClamped(raw, exact.fileStart(), exact.fileEnd());
        continue;
      }
      String upper = spec.toUpperCase(Locale.ROOT);
      if ("ANY".equals(upper)) {
        for (MemoryPool p : pools) {
          addClamped(raw, p.fileStart(), p.fileEnd());
        }
      } else if ("ANY_FAST_HI".equals(upper)) {
        for (MemoryPool p : pools) {
          if (p.busViews().contains(BusView.FAST_HI)) {
            addHalfBankFiltered(raw, p.fileStart(), p.fileEnd(), true);
          }
        }
      } else if ("ANY_HIROM_LO".equals(upper) || "CONTIG_LO_CHAIN".equals(upper)) {
        for (MemoryPool p : pools) {
          if (p.busViews().contains(BusView.HIROM_FULL)) {
            addHalfBankFiltered(raw, p.fileStart(), p.fileEnd(), false);
          }
        }
      } else if ("ANY_HIROM_HALF".equals(upper)) {
        for (MemoryPool p : pools) {
          if (p.busViews().contains(BusView.HIROM_FULL)
              || p.busViews().contains(BusView.FAST_HI)) {
            addClamped(raw, p.fileStart(), p.fileEnd());
          }
        }
      } else if ("ANY_HIROM_FULL".equals(upper)) {
        for (MemoryPool p : pools) {
          if (p.busViews().contains(BusView.HIROM_FULL)) {
            addClamped(raw, p.fileStart(), p.fileEnd());
          }
        }
      } else if ("ANY_LOROM".equals(upper)) {
        for (MemoryPool p : pools) {
          if (p.busViews().contains(BusView.LOROM_FAST)
              || p.busViews().contains(BusView.LOROM_SLOW)) {
            addClamped(raw, p.fileStart(), p.fileEnd());
          }
        }
      } else if ("ANY_LOROM_FAST".equals(upper)) {
        for (MemoryPool p : pools) {
          if (p.busViews().contains(BusView.LOROM_FAST)) {
            addClamped(raw, p.fileStart(), p.fileEnd());
          }
        }
      } else if ("ANY_EXPAND".equals(upper)) {
        for (MemoryPool p : pools) {
          if (!"base".equalsIgnoreCase(p.tier())) {
            addClamped(raw, p.fileStart(), p.fileEnd());
          }
        }
      } else if ("EXPAND_4M".equals(upper)) {
        for (MemoryPool p : pools) {
          if ("expand_4m".equalsIgnoreCase(p.tier())) {
            addClamped(raw, p.fileStart(), p.fileEnd());
          }
        }
      } else {
        MemoryPool folded = lowerById.get(spec.toLowerCase(Locale.ROOT));
        if (folded != null) {
          addClamped(raw, folded.fileStart(), folded.fileEnd());
        }
      }
    }
    return coalesce(raw);
  }

  /** Counts how many distinct active {@link MemoryPool}s overlap the resolved {@code eligible} set. */
  int countMatchingPools(List<Interval> eligible) {
    if (eligible.isEmpty()) {
      return 0;
    }
    int count = 0;
    for (MemoryPool p : pools) {
      if (overlapsAny(eligible, p.fileStart(), p.fileEnd())) {
        count++;
      }
    }
    return count;
  }

  /** Returns {@code true} if {@code [start, end)} is completely covered by coalesced {@code intervals}. */
  static boolean isCovered(List<Interval> intervals, int start, int end) {
    if (start == end) {
      return true;
    }
    for (Interval iv : intervals) {
      if (iv.start() > start) {
        return false;
      }
      if (iv.end() >= end) {
        return true;
      }
    }
    return false;
  }

  /** Intersects two sorted disjoint interval lists. */
  static List<Interval> intersect(List<Interval> a, List<Interval> b) {
    if (a.isEmpty() || b.isEmpty()) {
      return Collections.emptyList();
    }
    List<Interval> out = new ArrayList<>();
    int i = 0;
    int j = 0;
    while (i < a.size() && j < b.size()) {
      Interval ia = a.get(i);
      Interval ib = b.get(j);
      int s = Math.max(ia.start(), ib.start());
      int e = Math.min(ia.end(), ib.end());
      if (s < e) {
        out.add(new Interval(s, e));
      }
      if (ia.end() < ib.end()) {
        i++;
      } else {
        j++;
      }
    }
    return out;
  }

  /** Restricts {@code eligible} to a single 64 KiB physical bank {@code bankIdx}. */
  List<Interval> restrictToBank(List<Interval> eligible, int bankIdx) {
    int s = bankIdx << 16;
    int e = Math.min(romSize, s + FULL_BANK);
    if (s >= e) {
      return Collections.emptyList();
    }
    return intersect(eligible, Collections.singletonList(new Interval(s, e)));
  }

  /** Returns the current free intervals intersected with {@code eligible}. */
  List<Interval> freeWithin(List<Interval> eligible) {
    if (eligible.isEmpty() || free.isEmpty()) {
      return Collections.emptyList();
    }
    List<Interval> out = new ArrayList<>();
    for (Interval eg : eligible) {
      Map.Entry<Integer, Integer> floor = free.floorEntry(eg.start());
      if (floor != null && floor.getValue() > eg.start()) {
        int s = Math.max(eg.start(), floor.getKey());
        int e = Math.min(eg.end(), floor.getValue());
        if (s < e) {
          out.add(new Interval(s, e));
        }
      }
      NavigableMap<Integer, Integer> tail = free.subMap(eg.start(), false, eg.end(), false);
      for (Map.Entry<Integer, Integer> ent : tail.entrySet()) {
        int s = ent.getKey();
        int e = Math.min(eg.end(), ent.getValue());
        if (s < e) {
          out.add(new Interval(s, e));
        }
      }
    }
    return out;
  }

  long totalFreeInRange(int start, int end) {
    long total = 0;
    for (Interval iv : freeWithin(Collections.singletonList(new Interval(start, end)))) {
      total += iv.length();
    }
    return total;
  }

  int largestFreeInRange(int start, int end) {
    int max = 0;
    for (Interval iv : freeWithin(Collections.singletonList(new Interval(start, end)))) {
      if (iv.length() > max) {
        max = iv.length();
      }
    }
    return max;
  }

  long totalFree(List<Interval> eligible) {
    long total = 0;
    for (Interval iv : freeWithin(eligible)) {
      total += iv.length();
    }
    return total;
  }

  int largestFree(List<Interval> eligible, CrossingPolicy crossing) {
    int max = 0;
    for (Interval iv : splitByCrossing(freeWithin(eligible), crossing)) {
      if (iv.length() > max) {
        max = iv.length();
      }
    }
    return max;
  }

  /** Checks whether {@code [start, start + length)} obeys {@code crossing}. */
  static boolean satisfiesCrossing(int start, int length, CrossingPolicy crossing) {
    if (length <= 1) {
      return true;
    }
    int endIncl = start + length - 1;
    return switch (crossing) {
      case NO_HALF_BANK -> (start >>> 15) == (endIncl >>> 15);
      case NO_BANK -> (start >>> 16) == (endIncl >>> 16);
      case WRAP_LO_HALF -> ((start & 0xFFFF) < HALF_BANK) && ((start >>> 15) == (endIncl >>> 15));
      case ANY -> true;
    };
  }

  /**
   * Attempts best-fit contiguous allocation without modifying pool state; caller must invoke {@link
   * #reserve(int, int)} upon accepting the returned {@link Allocation}.
   */
  Allocation findBestFit(
      int payloadLength,
      List<Interval> eligible,
      int alignment,
      CrossingPolicy crossing,
      Set<Integer> excludedHalfbankOffsets,
      int ratsPrefix) {
    int align = Math.max(1, alignment);
    int total = ratsPrefix + payloadLength;
    List<Interval> buckets = splitByCrossing(freeWithin(eligible), crossing);
    int bestPriority = Integer.MAX_VALUE;
    int bestBucketLen = Integer.MAX_VALUE;
    int bestAllocStart = -1;
    int bestPayloadStart = -1;

    for (Interval bucket : buckets) {
      if (bucket.length() < total) {
        continue;
      }
      int candidatePayload = alignUp(bucket.start() + ratsPrefix, align);
      while (candidatePayload + payloadLength <= bucket.end()) {
        int candidateAlloc = candidatePayload - ratsPrefix;
        boolean excluded =
            excludedHalfbankOffsets != null
                && !excludedHalfbankOffsets.isEmpty()
                && excludedHalfbankOffsets.contains(candidatePayload & 0x7FFF);
        if (!excluded && satisfiesCrossing(candidateAlloc, total, crossing)) {
          int candPriority = spilloverPriorityAt(candidateAlloc);
          if (candPriority < bestPriority
              || (candPriority == bestPriority
                  && (bucket.length() < bestBucketLen
                      || (bucket.length() == bestBucketLen && candidateAlloc < bestAllocStart)))) {
            bestPriority = candPriority;
            bestBucketLen = bucket.length();
            bestAllocStart = candidateAlloc;
            bestPayloadStart = candidatePayload;
          }
          break;
        }
        candidatePayload += align;
      }
    }
    if (bestAllocStart < 0) {
      return null;
    }
    return new Allocation(bestAllocStart, bestPayloadStart, total);
  }

  private record RandomBucketCandidate(
      int bucketStart, int bucketEnd, int firstPayload, int maxPayload, boolean hasMoved) {}

  /**
   * Attempts randomized contiguous allocation without modifying pool state. Samples uniformly among
   * valid free buckets (preferring buckets containing at least one aligned offset different from
   * {@code origOffset}), and when {@code randomizeOffsetInBucket} is true chooses a random aligned
   * payload offset inside the selected bucket.
   */
  RandomAllocation findRandomFit(
      int payloadLength,
      List<Interval> eligible,
      int alignment,
      CrossingPolicy crossing,
      Set<Integer> excludedHalfbankOffsets,
      int ratsPrefix,
      int gapBytes,
      int origOffset,
      boolean randomizeOffsetInBucket,
      SplitMix64 rng) {
    int align = Math.max(1, alignment);
    int gap = Math.max(0, gapBytes);
    long totalLong = (long) gap + ratsPrefix + payloadLength;
    if (totalLong > romSize) {
      return null;
    }
    int total = (int) totalLong;
    boolean hasExcl = excludedHalfbankOffsets != null && !excludedHalfbankOffsets.isEmpty();
    List<Interval> buckets = splitByCrossing(freeWithin(eligible), crossing);
    List<RandomBucketCandidate> movedBuckets = new ArrayList<>();
    List<RandomBucketCandidate> sameBuckets = new ArrayList<>();

    for (Interval bucket : buckets) {
      if (bucket.length() < total) {
        continue;
      }
      int firstPayload = alignUp(bucket.start() + gap + ratsPrefix, align);
      int maxAllowed = bucket.end() - payloadLength;
      if (firstPayload > maxAllowed) {
        continue;
      }
      int maxPayload = firstPayload + ((maxAllowed - firstPayload) / align) * align;
      int steps = ((maxPayload - firstPayload) / align) + 1;
      boolean hasMoved =
          (origOffset < firstPayload)
              || (origOffset > maxPayload)
              || ((origOffset - firstPayload) % align != 0)
              || (steps > 1);
      if (hasExcl) {
        int probe = firstPayload;
        boolean anyValid = false;
        boolean anyMoved = false;
        while (probe <= maxPayload) {
          if (!excludedHalfbankOffsets.contains(probe & 0x7FFF)) {
            anyValid = true;
            if (probe != origOffset) {
              anyMoved = true;
              break;
            }
          }
          probe += align;
        }
        if (!anyValid) {
          continue;
        }
        hasMoved = anyMoved;
      }
      RandomBucketCandidate cand =
          new RandomBucketCandidate(bucket.start(), bucket.end(), firstPayload, maxPayload, hasMoved);
      if (hasMoved) {
        movedBuckets.add(cand);
      } else {
        sameBuckets.add(cand);
      }
    }

    List<RandomBucketCandidate> pool = !movedBuckets.isEmpty() ? movedBuckets : sameBuckets;
    if (pool.isEmpty()) {
      return null;
    }
    RandomBucketCandidate chosen = pool.get(rng.nextInt(pool.size()));
    int payloadStart =
        pickPayloadInBucket(
            chosen,
            align,
            payloadLength,
            ratsPrefix,
            crossing,
            hasExcl ? excludedHalfbankOffsets : null,
            origOffset,
            randomizeOffsetInBucket,
            rng);
    if (payloadStart < 0) {
      return null;
    }
    int allocStart = payloadStart - ratsPrefix;
    int gapStart = allocStart - gap;
    return new RandomAllocation(gapStart, allocStart, payloadStart, gap, total);
  }

  private static int pickPayloadInBucket(
      RandomBucketCandidate cand,
      int align,
      int payloadLength,
      int ratsPrefix,
      CrossingPolicy crossing,
      Set<Integer> excludedHalfbankOffsets,
      int origOffset,
      boolean randomizeOffsetInBucket,
      SplitMix64 rng) {
    int steps = ((cand.maxPayload() - cand.firstPayload()) / align) + 1;
    if (randomizeOffsetInBucket && steps > 1) {
      int fallbackSame = -1;
      int samples = Math.min(steps, 16);
      for (int s = 0; s < samples; s++) {
        int p = cand.firstPayload() + rng.nextInt(steps) * align;
        if (isValidPayload(p, payloadLength, ratsPrefix, crossing, excludedHalfbankOffsets)) {
          if (p != origOffset) {
            return p;
          }
          fallbackSame = p;
        }
      }
      if (fallbackSame >= 0 && !cand.hasMoved()) {
        return fallbackSame;
      }
    }
    int fallback = -1;
    for (int p = cand.firstPayload(); p <= cand.maxPayload(); p += align) {
      if (isValidPayload(p, payloadLength, ratsPrefix, crossing, excludedHalfbankOffsets)) {
        if (p != origOffset) {
          return p;
        }
        if (fallback < 0) {
          fallback = p;
        }
      }
    }
    return fallback;
  }

  private static boolean isValidPayload(
      int payloadStart,
      int payloadLength,
      int ratsPrefix,
      CrossingPolicy crossing,
      Set<Integer> excludedHalfbankOffsets) {
    if (excludedHalfbankOffsets != null
        && excludedHalfbankOffsets.contains(payloadStart & 0x7FFF)) {
      return false;
    }
    return satisfiesCrossing(payloadStart - ratsPrefix, ratsPrefix + payloadLength, crossing);
  }

  /**
   * Finds a best-fit contiguous slot for an {@code ADJACENT} group, checking every member's
   * alignment and excluded half-bank offsets as well as the combined {@code crossing} policy.
   */
  Allocation findBestFitAdjacent(
      int[] memberLengths,
      int[] memberAlignments,
      List<Set<Integer>> memberExcluded,
      List<Interval> eligible,
      int groupAlignment,
      CrossingPolicy crossing,
      int ratsPrefix) {
    int totalPayload = 0;
    for (int len : memberLengths) {
      totalPayload += len;
    }
    int stepAlign = Math.max(1, groupAlignment);
    if (memberAlignments.length > 0 && memberAlignments[0] > 1) {
      stepAlign = lcm(stepAlign, memberAlignments[0]);
    }
    int total = ratsPrefix + totalPayload;
    List<Interval> buckets = splitByCrossing(freeWithin(eligible), crossing);
    int bestPriority = Integer.MAX_VALUE;
    int bestBucketLen = Integer.MAX_VALUE;
    int bestAllocStart = -1;
    int bestPayloadStart = -1;

    for (Interval bucket : buckets) {
      if (bucket.length() < total) {
        continue;
      }
      int base = alignUp(bucket.start() + ratsPrefix, stepAlign);
      while (base + totalPayload <= bucket.end()) {
        int allocStart = base - ratsPrefix;
        if (satisfiesCrossing(allocStart, total, crossing)
            && matchesAdjacentMembers(base, memberLengths, memberAlignments, memberExcluded)) {
          int candPriority = spilloverPriorityAt(allocStart);
          if (candPriority < bestPriority
              || (candPriority == bestPriority
                  && (bucket.length() < bestBucketLen
                      || (bucket.length() == bestBucketLen && allocStart < bestAllocStart)))) {
            bestPriority = candPriority;
            bestBucketLen = bucket.length();
            bestAllocStart = allocStart;
            bestPayloadStart = base;
          }
          break;
        }
        base += stepAlign;
      }
    }
    if (bestAllocStart < 0) {
      return null;
    }
    return new Allocation(bestAllocStart, bestPayloadStart, total);
  }

  /** Randomized counterpart of {@link #findBestFitAdjacent} without modifying pool state. */
  RandomAllocation findRandomFitAdjacent(
      int[] memberLengths,
      int[] memberAlignments,
      List<Set<Integer>> memberExcluded,
      List<Interval> eligible,
      int groupAlignment,
      CrossingPolicy crossing,
      int ratsPrefix,
      int gapBytes,
      int origOffset,
      boolean randomizeOffsetInBucket,
      SplitMix64 rng) {
    int totalPayload = 0;
    for (int len : memberLengths) {
      totalPayload += len;
    }
    int stepAlign = Math.max(1, groupAlignment);
    if (memberAlignments.length > 0 && memberAlignments[0] > 1) {
      stepAlign = lcm(stepAlign, memberAlignments[0]);
    }
    int gap = Math.max(0, gapBytes);
    long totalLong = (long) gap + ratsPrefix + totalPayload;
    if (totalLong > romSize) {
      return null;
    }
    int total = (int) totalLong;
    List<Interval> buckets = splitByCrossing(freeWithin(eligible), crossing);
    List<Integer> movedStarts = new ArrayList<>();
    List<Integer> sameStarts = new ArrayList<>();
    for (Interval bucket : buckets) {
      if (bucket.length() < total) {
        continue;
      }
      int firstBase = alignUp(bucket.start() + gap + ratsPrefix, stepAlign);
      int maxAllowed = bucket.end() - totalPayload;
      if (firstBase > maxAllowed) {
        continue;
      }
      int steps = ((maxAllowed - firstBase) / stepAlign) + 1;
      int chosen = -1;
      int chosenSame = -1;
      if (randomizeOffsetInBucket && steps > 1) {
        int samples = Math.min(steps, 16);
        for (int s = 0; s < samples; s++) {
          int base = firstBase + rng.nextInt(steps) * stepAlign;
          if (satisfiesCrossing(base - ratsPrefix, ratsPrefix + totalPayload, crossing)
              && matchesAdjacentMembers(base, memberLengths, memberAlignments, memberExcluded)) {
            if (base != origOffset) {
              chosen = base;
              break;
            }
            chosenSame = base;
          }
        }
      }
      if (chosen < 0) {
        for (int base = firstBase; base <= maxAllowed; base += stepAlign) {
          if (satisfiesCrossing(base - ratsPrefix, ratsPrefix + totalPayload, crossing)
              && matchesAdjacentMembers(base, memberLengths, memberAlignments, memberExcluded)) {
            if (base != origOffset) {
              chosen = base;
              break;
            }
            if (chosenSame < 0) {
              chosenSame = base;
            }
          }
        }
      }
      if (chosen >= 0) {
        movedStarts.add(chosen);
      } else if (chosenSame >= 0) {
        sameStarts.add(chosenSame);
      }
    }
    List<Integer> pool = !movedStarts.isEmpty() ? movedStarts : sameStarts;
    if (pool.isEmpty()) {
      return null;
    }
    int payloadStart = pool.get(rng.nextInt(pool.size()));
    int allocStart = payloadStart - ratsPrefix;
    int gapStart = allocStart - gap;
    return new RandomAllocation(gapStart, allocStart, payloadStart, gap, total);
  }

  /** Verifies that an {@code ADJACENT} group can sit end-to-end starting at {@code base}. */
  static boolean matchesAdjacentMembers(
      int base,
      int[] memberLengths,
      int[] memberAlignments,
      List<Set<Integer>> memberExcluded) {
    int cur = base;
    for (int i = 0; i < memberLengths.length; i++) {
      int align = Math.max(1, memberAlignments[i]);
      if (cur % align != 0) {
        return false;
      }
      Set<Integer> excl = memberExcluded.get(i);
      if (excl != null && !excl.isEmpty() && excl.contains(cur & 0x7FFF)) {
        return false;
      }
      cur += memberLengths[i];
    }
    return true;
  }

  /**
   * Attempts to lay out a {@code contiguous_lo_chain} starting at exact {@code startOffset} across
   * consecutive {@code :LO} half-banks ({@code $0000..$7FFF}) without modifying pool state.
   */
  ChainAllocation tryContiguousLoChainAt(
      int startOffset,
      List<String> memberIds,
      int[] memberLengths,
      List<Set<Integer>> memberExcluded,
      List<Interval> eligible,
      int groupAlignment) {
    if (startOffset < 0 || startOffset >= romSize) {
      return new ChainAllocation(null, "start offset out of ROM range");
    }
    if ((startOffset & 0xFFFF) >= HALF_BANK) {
      return new ChainAllocation(null, "start offset is not in a :LO half-bank");
    }
    int align = Math.max(1, groupAlignment);
    if (startOffset % align != 0) {
      return new ChainAllocation(null, "start offset fails alignment " + align);
    }
    int curBank = startOffset >>> 16;
    int curOff = startOffset & 0x7FFF;
    List<List<Span>> result = new ArrayList<>(memberLengths.length);
    for (int i = 0; i < memberLengths.length; i++) {
      Set<Integer> excl = memberExcluded.get(i);
      if (excl != null && !excl.isEmpty() && excl.contains(curOff)) {
        return new ChainAllocation(
            null,
            "member "
                + memberIds.get(i)
                + " would start at excluded half-bank offset "
                + HexUtil.formatU16(curOff));
      }
      int rem = memberLengths[i];
      if (rem == 0) {
        int off = (curBank << 16) | curOff;
        result.add(Collections.singletonList(Span.of(off, 0, BusView.HIROM_FULL)));
        continue;
      }
      List<Span> spans = new ArrayList<>();
      while (rem > 0) {
        int physStart = (curBank << 16) | curOff;
        int avail = HALF_BANK - curOff;
        int take = Math.min(rem, avail);
        int physEnd = physStart + take;
        if (physEnd > romSize) {
          return new ChainAllocation(null, "chain overflows end of ROM");
        }
        if (eligible != null && !isCovered(eligible, physStart, physEnd)) {
          return new ChainAllocation(
              null,
              "range "
                  + HexUtil.formatOffset(physStart)
                  + ".."
                  + HexUtil.formatOffset(physEnd)
                  + " is outside allowed :LO pools");
        }
        if (!isFree(physStart, physEnd)) {
          return new ChainAllocation(
              null,
              "range "
                  + HexUtil.formatOffset(physStart)
                  + ".."
                  + HexUtil.formatOffset(physEnd)
                  + " is occupied");
        }
        spans.add(Span.of(physStart, take, BusView.HIROM_FULL));
        rem -= take;
        curOff += take;
        if (curOff == HALF_BANK) {
          curOff = 0;
          curBank++;
        }
      }
      result.add(spans);
    }
    return new ChainAllocation(result, null);
  }

  /**
   * Finds the lowest valid placement for a {@code contiguous_lo_chain} across consecutive free
   * {@code :LO} half-banks within {@code eligible}.
   */
  ChainAllocation findContiguousLoChain(
      List<String> memberIds,
      int[] memberLengths,
      List<Set<Integer>> memberExcluded,
      List<Interval> eligible,
      int groupAlignment) {
    int align = Math.max(1, groupAlignment);
    int totalBanks = (romSize + FULL_BANK - 1) / FULL_BANK;
    String excludedReason = null;
    for (int bank = 0; bank < totalBanks; bank++) {
      int bankLoStart = bank << 16;
      int bankLoEnd = Math.min(romSize, bankLoStart + HALF_BANK);
      int candidate = alignUp(bankLoStart, align);
      while (candidate < bankLoEnd) {
        if (isCovered(eligible, candidate, Math.min(candidate + 1, bankLoEnd))
            && isFree(candidate, Math.min(candidate + 1, bankLoEnd))) {
          ChainAllocation attempt =
              tryContiguousLoChainAt(
                  candidate, memberIds, memberLengths, memberExcluded, eligible, align);
          if (attempt.ok()) {
            return attempt;
          }
          if (excludedReason == null
              && attempt.failureReason() != null
              && attempt.failureReason().contains("excluded half-bank offset")) {
            excludedReason = attempt.failureReason();
          }
        }
        candidate += align;
        if (align >= HALF_BANK) {
          break;
        }
      }
    }
    if (excludedReason != null) {
      return new ChainAllocation(null, excludedReason);
    }
    int totalLen = 0;
    for (int len : memberLengths) {
      totalLen += len;
    }
    return new ChainAllocation(
        null,
        "no consecutive free :LO half-bank run of "
            + totalLen
            + " bytes (alignment "
            + align
            + ") in eligible pools");
  }

  /**
   * Finds a uniformly random valid placement for a {@code contiguous_lo_chain} across consecutive
   * free {@code :LO} half-banks within {@code eligible}, preferring placements whose start differs
   * from {@code origOffset}.
   */
  ChainAllocation findRandomContiguousLoChain(
      List<String> memberIds,
      int[] memberLengths,
      List<Set<Integer>> memberExcluded,
      List<Interval> eligible,
      int groupAlignment,
      int origOffset,
      SplitMix64 rng) {
    int align = Math.max(1, groupAlignment);
    int totalBanks = (romSize + FULL_BANK - 1) / FULL_BANK;
    String excludedReason = null;
    List<ChainAllocation> moved = new ArrayList<>();
    List<ChainAllocation> same = new ArrayList<>();
    for (int bank = 0; bank < totalBanks; bank++) {
      int bankLoStart = bank << 16;
      int bankLoEnd = Math.min(romSize, bankLoStart + HALF_BANK);
      int candidate = alignUp(bankLoStart, align);
      while (candidate < bankLoEnd) {
        if (isCovered(eligible, candidate, Math.min(candidate + 1, bankLoEnd))
            && isFree(candidate, Math.min(candidate + 1, bankLoEnd))) {
          ChainAllocation attempt =
              tryContiguousLoChainAt(
                  candidate, memberIds, memberLengths, memberExcluded, eligible, align);
          if (attempt.ok()) {
            if (candidate != origOffset) {
              moved.add(attempt);
            } else {
              same.add(attempt);
            }
          } else if (excludedReason == null
              && attempt.failureReason() != null
              && attempt.failureReason().contains("excluded half-bank offset")) {
            excludedReason = attempt.failureReason();
          }
        }
        candidate += align;
        if (align >= HALF_BANK) {
          break;
        }
      }
    }
    if (!moved.isEmpty()) {
      return moved.get(rng.nextInt(moved.size()));
    }
    if (!same.isEmpty()) {
      return same.get(rng.nextInt(same.size()));
    }
    if (excludedReason != null) {
      return new ChainAllocation(null, excludedReason);
    }
    int totalLen = 0;
    for (int len : memberLengths) {
      totalLen += len;
    }
    return new ChainAllocation(
        null,
        "no consecutive free :LO half-bank run of "
            + totalLen
            + " bytes (alignment "
            + align
            + ") in eligible pools");
  }

  /** Returns candidate 64 KiB physical bank indices covered by every interval list in {@code lists}. */
  List<Integer> commonCandidateBanks(List<List<Interval>> lists) {
    if (lists.isEmpty()) {
      return Collections.emptyList();
    }
    Set<Integer> common = banksIn(lists.get(0));
    for (int i = 1; i < lists.size() && !common.isEmpty(); i++) {
      common.retainAll(banksIn(lists.get(i)));
    }
    List<Integer> sorted = new ArrayList<>(common);
    Collections.sort(sorted);
    return sorted;
  }

  private static Set<Integer> banksIn(List<Interval> intervals) {
    Set<Integer> banks = new HashSet<>();
    for (Interval iv : intervals) {
      if (iv.length() == 0) {
        continue;
      }
      int first = iv.start() >>> 16;
      int last = (iv.end() - 1) >>> 16;
      for (int b = first; b <= last; b++) {
        banks.add(b);
      }
    }
    return banks;
  }

  private static List<Interval> splitByCrossing(List<Interval> intervals, CrossingPolicy crossing) {
    if (crossing == CrossingPolicy.ANY) {
      return intervals;
    }
    int step =
        (crossing == CrossingPolicy.NO_HALF_BANK || crossing == CrossingPolicy.WRAP_LO_HALF)
            ? HALF_BANK
            : FULL_BANK;
    List<Interval> out = new ArrayList<>(intervals.size());
    for (Interval iv : intervals) {
      int cur = iv.start();
      while (cur < iv.end()) {
        int nextBoundary = ((cur / step) + 1) * step;
        int end = Math.min(iv.end(), nextBoundary);
        if (crossing != CrossingPolicy.WRAP_LO_HALF || (cur & 0xFFFF) < HALF_BANK) {
          out.add(new Interval(cur, end));
        }
        cur = end;
      }
    }
    return out;
  }

  private void addClamped(List<Interval> out, int start, int end) {
    int s = Math.max(0, start);
    int e = Math.min(romSize, end);
    if (s < e) {
      out.add(new Interval(s, e));
    }
  }

  private void addHalfBankFiltered(List<Interval> out, int start, int end, boolean wantHi) {
    int s = Math.max(0, start);
    int e = Math.min(romSize, end);
    int cur = s;
    while (cur < e) {
      int next = ((cur / HALF_BANK) + 1) * HALF_BANK;
      int segEnd = Math.min(e, next);
      boolean isHi = (cur & 0xFFFF) >= HALF_BANK;
      if (isHi == wantHi && cur < segEnd) {
        out.add(new Interval(cur, segEnd));
      }
      cur = segEnd;
    }
  }

  private static List<Interval> coalesce(List<Interval> raw) {
    if (raw.isEmpty()) {
      return Collections.emptyList();
    }
    raw.sort(
        new Comparator<Interval>() {
          @Override
          public int compare(Interval a, Interval b) {
            int c = Integer.compare(a.start(), b.start());
            return c != 0 ? c : Integer.compare(a.end(), b.end());
          }
        });
    List<Interval> out = new ArrayList<>(raw.size());
    int curS = raw.get(0).start();
    int curE = raw.get(0).end();
    for (int i = 1; i < raw.size(); i++) {
      Interval iv = raw.get(i);
      if (iv.start() <= curE) {
        if (iv.end() > curE) {
          curE = iv.end();
        }
      } else {
        out.add(new Interval(curS, curE));
        curS = iv.start();
        curE = iv.end();
      }
    }
    out.add(new Interval(curS, curE));
    return out;
  }

  private static boolean overlapsAny(List<Interval> sorted, int start, int end) {
    for (Interval iv : sorted) {
      if (iv.start() >= end) {
        return false;
      }
      if (iv.end() > start) {
        return true;
      }
    }
    return false;
  }

  static int alignUp(int value, int align) {
    if (align <= 1) {
      return value;
    }
    int rem = value % align;
    return rem == 0 ? value : value + (align - rem);
  }

  static int lcm(int a, int b) {
    if (a <= 1) {
      return Math.max(1, b);
    }
    if (b <= 1) {
      return a;
    }
    int g = gcd(a, b);
    long prod = (long) (a / g) * b;
    if (prod > Integer.MAX_VALUE) {
      throw new LinkException("Alignment LCM overflow: " + a + " and " + b);
    }
    return (int) prod;
  }

  private static int gcd(int a, int b) {
    int x = Math.abs(a);
    int y = Math.abs(b);
    while (y != 0) {
      int t = x % y;
      x = y;
      y = t;
    }
    return x;
  }

  private void checkRange(int start, int end) {
    if (start < 0 || end < start || end > romSize) {
      throw new IllegalArgumentException(
          "Interval [" + start + ", " + end + ") out of bounds for romSize=" + romSize);
    }
  }
}
