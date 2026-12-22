package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.HexUtil;
import sozo.kintsugi.profile.ExpansionTier;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.MemoryPool;
import sozo.kintsugi.rom.MapMode;

/** Deterministic formatters for WLA-DX-style {@code .sym} files and human-readable {@code .map} reports. */
final class SymMapFormatter {
  private SymMapFormatter() {}

  /** Formats resolved symbols sorted by {@code (bank, addr16, id)} in WLA-DX {@code [labels]} format. */
  static String formatSym(Collection<ResolvedSymbol> symbols) {
    List<ResolvedSymbol> sorted = new ArrayList<>(symbols);
    sorted.sort(
        new Comparator<ResolvedSymbol>() {
          @Override
          public int compare(ResolvedSymbol a, ResolvedSymbol b) {
            int c = Integer.compare(a.defaultSnes24(), b.defaultSnes24());
            return c != 0 ? c : Hashes.compareUtf8Unsigned(a.id(), b.id());
          }
        });
    StringBuilder sb = new StringBuilder(16 + sorted.size() * 40);
    sb.append("[labels]\n");
    for (ResolvedSymbol sym : sorted) {
      int bank = (sym.defaultSnes24() >>> 16) & 0xFF;
      int addr = sym.defaultSnes24() & 0xFFFF;
      sb.append(String.format(Locale.ROOT, "%02X:%04X %s\n", bank, addr, sym.id()));
    }
    return sb.toString();
  }

  /** Formats a deterministic layout, per-pool slack, and placement report with LF line endings. */
  static String formatMap(
      GameProfile profile,
      ExpansionTier tier,
      int targetSize,
      boolean allClean,
      boolean expanded,
      int checksum,
      boolean checksumValid,
      String sha256,
      FreeSpacePool freePool,
      List<PlacedAtom> placedAtoms,
      List<String> warnings,
      LinkCoverage coverage) {
    MapMode effectiveMode = tier != null ? tier.mapMode() : profile.mapMode();
    String tierName = tier != null ? tier.id() : "base";
    StringBuilder sb = new StringBuilder(1024 + placedAtoms.size() * 72);
    sb.append("; Kintsugi ROM Link Map\n");
    sb.append(
        String.format(
            Locale.ROOT,
            "; profile=%s version=%s size=%d (%s)\n",
            profile.namespace(),
            profile.profileVersion(),
            targetSize,
            HexUtil.formatOffset(targetSize)));
    sb.append(
        String.format(
            Locale.ROOT,
            "; tier=%s map_mode=%s expanded=%s all_clean=%s\n",
            tierName,
            effectiveMode.displayName(),
            expanded,
            allClean));
    sb.append(
        String.format(
            Locale.ROOT,
            "; checksum=0x%04X valid=%s sha256=%s\n",
            checksum & 0xFFFF,
            checksumValid,
            sha256));
    if (coverage != null && coverage.isShuffled()) {
      sb.append(
          String.format(
              Locale.ROOT,
              "; shuffle_seed=%d pad=%d-%d\n",
              coverage.shuffleSeed().longValue(),
              coverage.padMin(),
              coverage.padMax()));
      sb.append(
          String.format(
              Locale.ROOT,
              "; shuffle_strategy=%s attempt=%d gap_bytes=%d reduced_gap_atoms=%d\n",
              coverage.shuffleStrategy() != null ? coverage.shuffleStrategy() : "NONE",
              coverage.shuffleAttempt(),
              coverage.gapBytesInserted(),
              coverage.atomsWithReducedGap()));
    }

    sb.append("\n[pools]\n");
    for (MemoryPool pool : freePool.pools()) {
      int clampedEnd = Math.min(targetSize, pool.fileEnd());
      if (pool.fileStart() >= clampedEnd) {
        continue;
      }
      long size = clampedEnd - pool.fileStart();
      long freeBytes = freePool.totalFreeInRange(pool.fileStart(), clampedEnd);
      long usedBytes = size - freeBytes;
      int largestFree = freePool.largestFreeInRange(pool.fileStart(), clampedEnd);
      sb.append(
          String.format(
              Locale.ROOT,
              "%s %s..%s size=%d used=%d free=%d largest_free=%d tier=%s\n",
              pool.id(),
              HexUtil.formatOffset(pool.fileStart()),
              HexUtil.formatOffset(clampedEnd),
              size,
              usedBytes,
              freeBytes,
              largestFree,
              pool.tier()));
    }

    sb.append("\n[atoms]\n");
    for (PlacedAtom pa : placedAtoms) {
      sb.append(
          String.format(
              Locale.ROOT,
              "%s len=%d spans=%d %s %s",
              HexUtil.formatOffset(pa.firstOffset()),
              pa.length(),
              pa.spans().size(),
              pa.kind(),
              pa.atomId()));
      if (pa.pinned()) {
        sb.append(" [PINNED]");
      }
      if (pa.moved()) {
        if (pa.origOffset() >= 0) {
          sb.append(" [MOVED from ").append(HexUtil.formatOffset(pa.origOffset())).append(']');
        } else {
          sb.append(" [NEW]");
        }
      }
      if (!pa.clean()) {
        sb.append(" [DIRTY]");
      }
      if (pa.hasRatsTag()) {
        sb.append(" [RATS]");
      }
      sb.append('\n');
    }

    if (!warnings.isEmpty()) {
      sb.append("\n[warnings]\n");
      for (String w : warnings) {
        sb.append("; WARN: ").append(w).append('\n');
      }
    }

    if (coverage != null) {
      sb.append('\n');
      coverage.appendSpansSection(sb);
      sb.append('\n');
      coverage.appendCoverageSection(sb);
    }
    return sb.toString();
  }
}
