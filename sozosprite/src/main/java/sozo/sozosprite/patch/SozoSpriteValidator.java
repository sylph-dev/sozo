package sozo.sozosprite.patch;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import sozo.sozosprite.ir.SpriteGeometry.Piece;
import sozo.sozosprite.compile.SpriteBudgetAnalyzer;
import sozo.sozosprite.ir.SpriteBudgetReport;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.AnimStepRef;
import sozo.sozosprite.ir.SpriteIr.SpriteAnimation;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.ir.SpriteIr.SpritePackManifest;
import sozo.sozosprite.ir.SpritePatchIr.SpritePatch;

/** SNES validation. Wire bounds and references are checked by Kintsugi's typed constructors. */
public final class SozoSpriteValidator {
  public static final String PALETTE_DIRECTION_MISMATCH = "PALETTE_DIRECTION_MISMATCH";

  private SozoSpriteValidator() {}

  public static void validate(SpritePatch patch) {
    if (!patch.extensionsRequired().isEmpty()) {
      throw new IllegalArgumentException(
          "Unsupported required sprite extensions: " + patch.extensionsRequired());
    }
    if (!"shared".equals(patch.scope())) {
      throw new IllegalArgumentException("Only shared sprite patches can be lowered to SNES");
    }
    for (var frame : patch.framePatches()) {
      attributes(frame.paletteRowOverride(), frame.priorityOverride());
      if (frame.imagePath() != null) {
        var path = Paths.get(frame.imagePath());
        if (path.isAbsolute() || path.normalize().startsWith("..") || frame.imagePath().isEmpty()) {
          throw new IllegalArgumentException("Expected relative patch PNG: " + path);
        }
      }
    }
  }

  private static void attributes(Integer row, Integer priority) {
    if (row != null && (row < 0 || row > 7))
      throw new IllegalArgumentException("Palette row outside 0..7");
    if (priority != null && (priority < 0 || priority > 3))
      throw new IllegalArgumentException("Priority outside 0..3");
  }

  public static void validateMetadata(ActorSprite actor) {
    if (!actor.extensionsRequired().isEmpty()) {
      throw new IllegalArgumentException(
          "Unsupported required sprite extensions: " + actor.extensionsRequired());
    }
    if (actor.canvasWidth() <= 0 || actor.canvasHeight() <= 0)
      throw new IllegalArgumentException("Invalid canvas size");
    for (var e : actor.frames().entrySet()) {
      var f = e.getValue();
      if (!f.id().equals(e.getKey()))
        throw new IllegalArgumentException("Mismatched frame id: " + f.id());
      if (!"manual".equals(f.oamMode())
          && !"auto".equals(f.oamMode())
          && !"passthrough".equals(f.oamMode())) {
        throw new IllegalArgumentException("Unknown OAM mode: " + f.oamMode());
      }
      attributes(f.defaultPaletteRow(), f.defaultPriority());
    }
  }

  public static SpriteBudgetReport validate(ActorSprite actor) {
    validateMetadata(actor);
    return requireFits(SpriteBudgetAnalyzer.analyze(actor));
  }

  public static SpriteBudgetReport requireFits(SpriteBudgetReport report) {
    if (!report.fitsHardware()) throw new IllegalArgumentException(report.toHumanSummary());
    return report;
  }

  /**
   * Checks a single {@link ActorSprite} for inconsistent primary OAM palette rows across its
   * directional animations or frames (for example, 3 directions on row 4 while 1 direction stays on
   * row 6). Returns non-fatal diagnostic warnings; skips pack-level {@code *_misc} actors.
   */
  public static List<String> checkPaletteConsistency(ActorSprite actor) {
    if (actor == null || isMiscActor(actor.slug())) {
      return Collections.emptyList();
    }
    Map<String, Integer> framePrimaryRow = new LinkedHashMap<>();
    for (SpriteFrame f : actor.frames().values()) {
      int row = primaryPaletteRow(f);
      if (row >= 0) {
        framePrimaryRow.put(f.id(), row);
      }
    }
    if (framePrimaryRow.size() < 2) {
      return Collections.emptyList();
    }

    List<String> warnings = new ArrayList<>();
    Map<Integer, List<String>> animsByRow = new TreeMap<>();
    int visibleAnims = 0;

    for (SpriteAnimation anim : actor.animations()) {
      Map<Integer, Set<String>> stepRows = new TreeMap<>();
      int[] rowCounts = new int[8];
      for (AnimStepRef step : anim.steps()) {
        Integer row = framePrimaryRow.get(step.frameId());
        if (row != null) {
          rowCounts[row]++;
          stepRows.computeIfAbsent(row, k -> new LinkedHashSet<>()).add(step.frameId());
        }
      }
      if (stepRows.isEmpty()) {
        continue;
      }
      visibleAnims++;
      if (stepRows.size() > 1) {
        warnings.add(
            PALETTE_DIRECTION_MISMATCH
                + ": actor '"
                + actor.slug()
                + "' animation '"
                + anim.name()
                + "' (index "
                + anim.index()
                + ") mixes primary palette rows across frames ("
                + formatRowGroups(stepRows)
                + ")");
      }
      int animRow = argMax(rowCounts);
      animsByRow
          .computeIfAbsent(animRow, k -> new ArrayList<>())
          .add(anim.name() + "(" + anim.index() + ")");
    }

    if (visibleAnims >= 2) {
      if (animsByRow.size() > 1) {
        warnings.add(
            PALETTE_DIRECTION_MISMATCH
                + ": actor '"
                + actor.slug()
                + "' has mixed primary palette rows across directions/frames ("
                + formatRowListGroups(animsByRow)
                + ")");
      }
    } else {
      Map<Integer, Set<String>> framesByRow = new TreeMap<>();
      for (SpriteFrame f : actor.frames().values()) {
        if (f.orphan()) {
          continue;
        }
        Integer row = framePrimaryRow.get(f.id());
        if (row != null) {
          framesByRow.computeIfAbsent(row, k -> new LinkedHashSet<>()).add(f.id());
        }
      }
      if (framesByRow.size() > 1) {
        warnings.add(
            PALETTE_DIRECTION_MISMATCH
                + ": actor '"
                + actor.slug()
                + "' has mixed primary palette rows across directions/frames ("
                + formatRowGroups(framesByRow)
                + ")");
      }
    }
    return Collections.unmodifiableList(warnings);
  }

  /**
   * Checks palette consistency across all actors in a sprite pack, catching both intra-actor
   * directional mismatches and directional sibling animations that live in {@code *_misc} (for
   * example, when a patch recolors down/left/right on a named actor while an unreferenced up
   * direction in {@code *_misc} remains on the original palette row).
   */
  public static List<String> checkPackPaletteConsistency(
      SpritePackManifest pack, List<ActorSprite> actors, Set<String> touchedFrameIds) {
    if (actors == null || actors.isEmpty()) {
      return Collections.emptyList();
    }
    Set<String> touched = touchedFrameIds == null ? Collections.emptySet() : touchedFrameIds;
    List<String> warnings = new ArrayList<>();

    Map<Integer, AnimInfo> animByIndex = new HashMap<>();
    for (ActorSprite actor : actors) {
      warnings.addAll(checkPaletteConsistency(actor));
      Map<String, Integer> frameRow = new HashMap<>();
      Map<String, Set<Integer>> frameTiles = new HashMap<>();
      for (SpriteFrame f : actor.frames().values()) {
        int r = primaryPaletteRow(f);
        if (r >= 0) {
          frameRow.put(f.id(), r);
        }
        Set<Integer> tiles = new HashSet<>();
        for (Piece p : f.oamPieces()) {
          tiles.add(p.tile());
        }
        frameTiles.put(f.id(), tiles);
      }
      for (SpriteAnimation anim : actor.animations()) {
        int[] rowCounts = new int[8];
        int visibleSteps = 0;
        Set<String> fids = new LinkedHashSet<>();
        Set<Integer> tiles = new HashSet<>();
        for (AnimStepRef step : anim.steps()) {
          Integer r = frameRow.get(step.frameId());
          if (r != null) {
            rowCounts[r]++;
            visibleSteps++;
            fids.add(step.frameId());
            tiles.addAll(frameTiles.getOrDefault(step.frameId(), Collections.emptySet()));
          }
        }
        if (visibleSteps > 0) {
          animByIndex.put(
              anim.index(),
              new AnimInfo(
                  actor.slug(),
                  anim.name(),
                  anim.index(),
                  anim.steps().size(),
                  argMax(rowCounts),
                  fids,
                  tiles));
        }
      }
    }

    for (ActorSprite actor : actors) {
      if (isMiscActor(actor.slug())) {
        continue;
      }
      List<AnimInfo> owned = new ArrayList<>();
      boolean actorTouched = false;
      for (SpriteAnimation anim : actor.animations()) {
        AnimInfo info = animByIndex.get(anim.index());
        if (info != null) {
          owned.add(info);
          for (String fid : info.frameIds) {
            if (touched.contains(fid)) {
              actorTouched = true;
            }
          }
        }
      }
      if (owned.size() < 2) {
        continue;
      }
      owned.sort((a, b) -> Integer.compare(a.index, b.index));

      Map<String, List<AnimInfo>> mismatchedByMisc = new LinkedHashMap<>();
      Set<Integer> flaggedGaps = new HashSet<>();
      Set<Integer> actorRowsUsed = new TreeSet<>();

      // Case 1: Strictly bracketed directional gap (e.g. actor owns 50, 52, 53 while 51 is in _misc).
      for (int i = 0; i < owned.size() - 1; i++) {
        AnimInfo lo = owned.get(i);
        AnimInfo hi = owned.get(i + 1);
        int delta = hi.index - lo.index;
        if (delta < 2 || delta > 3 || lo.row != hi.row) {
          continue;
        }
        Set<Integer> pairTiles = new HashSet<>(lo.tiles);
        pairTiles.addAll(hi.tiles);
        for (int gapIdx = lo.index + 1; gapIdx < hi.index; gapIdx++) {
          AnimInfo gap = animByIndex.get(gapIdx);
          if (gap == null || !isMiscActor(gap.ownerSlug) || gap.row == lo.row) {
            continue;
          }
          boolean stepMatch = gap.stepCount == lo.stepCount || gap.stepCount == hi.stepCount;
          if (stepMatch && (actorTouched || sharesTile(pairTiles, gap.tiles))) {
            if (flaggedGaps.add(gapIdx)) {
              actorRowsUsed.add(lo.row);
              mismatchedByMisc.computeIfAbsent(gap.ownerSlug, k -> new ArrayList<>()).add(gap);
            }
          }
        }
      }

      // Case 2: Adjacent 4th direction on a touched 3-direction contiguous run (e.g. [50,51,52] + 53 in _misc).
      if (actorTouched && owned.size() >= 3) {
        for (int i = 0; i + 2 < owned.size(); i++) {
          AnimInfo a0 = owned.get(i);
          AnimInfo a1 = owned.get(i + 1);
          AnimInfo a2 = owned.get(i + 2);
          if (a1.index != a0.index + 1 || a2.index != a0.index + 2) {
            continue;
          }
          if (a0.row != a1.row || a1.row != a2.row) {
            continue;
          }
          if (a0.stepCount != a1.stepCount || a1.stepCount != a2.stepCount) {
            continue;
          }
          Set<Integer> runTiles = new HashSet<>(a0.tiles);
          runTiles.addAll(a1.tiles);
          runTiles.addAll(a2.tiles);
          for (int candIdx : new int[] {a0.index - 1, a2.index + 1}) {
            AnimInfo cand = animByIndex.get(candIdx);
            if (cand == null
                || !isMiscActor(cand.ownerSlug)
                || cand.row == a0.row
                || cand.stepCount != a0.stepCount) {
              continue;
            }
            if (sharesTile(runTiles, cand.tiles) && flaggedGaps.add(candIdx)) {
              actorRowsUsed.add(a0.row);
              mismatchedByMisc.computeIfAbsent(cand.ownerSlug, k -> new ArrayList<>()).add(cand);
            }
          }
        }
      }

      for (Map.Entry<String, List<AnimInfo>> e : mismatchedByMisc.entrySet()) {
        List<String> actorAnimLabels = new ArrayList<>(owned.size());
        for (AnimInfo info : owned) {
          actorAnimLabels.add(info.name + "(" + info.index + ")");
        }
        List<String> miscLabels = new ArrayList<>(e.getValue().size());
        Set<Integer> miscRows = new TreeSet<>();
        for (AnimInfo m : e.getValue()) {
          miscRows.add(m.row);
          miscLabels.add(m.name + "(" + m.index + ": " + String.join(", ", m.frameIds) + ")");
        }
        warnings.add(
            PALETTE_DIRECTION_MISMATCH
                + ": actor '"
                + actor.slug()
                + "' uses palette row "
                + joinInts(actorRowsUsed)
                + " on anims ["
                + String.join(", ", actorAnimLabels)
                + "], while sibling anim(s) ["
                + String.join(", ", miscLabels)
                + "] in '"
                + e.getKey()
                + "' remain on palette row "
                + joinInts(miscRows));
      }
    }
    return Collections.unmodifiableList(warnings);
  }

  /** Primary OAM palette row ({@code 0..7}) of {@code frame}, or {@code -1} if blank. */
  public static int primaryPaletteRow(SpriteFrame frame) {
    if (frame == null) {
      return -1;
    }
    if (!frame.oamPieces().isEmpty()) {
      int[] counts = new int[8];
      for (Piece p : frame.oamPieces()) {
        counts[p.palette() & 7]++;
      }
      return argMax(counts);
    }
    if ("auto".equals(frame.oamMode())) {
      return frame.defaultPaletteRow() & 7;
    }
    return -1;
  }

  private record AnimInfo(
      String ownerSlug,
      String name,
      int index,
      int stepCount,
      int row,
      Set<String> frameIds,
      Set<Integer> tiles) {}

  private static boolean isMiscActor(String slug) {
    return slug != null && slug.endsWith("_misc");
  }

  private static boolean sharesTile(Set<Integer> a, Set<Integer> b) {
    for (Integer t : a) {
      if (b.contains(t)) {
        return true;
      }
    }
    return false;
  }

  private static int argMax(int[] counts) {
    int best = 0;
    for (int i = 1; i < counts.length; i++) {
      if (counts[i] > counts[best]) {
        best = i;
      }
    }
    return best;
  }

  private static String formatRowGroups(Map<Integer, Set<String>> groups) {
    List<String> parts = new ArrayList<>(groups.size());
    for (Map.Entry<Integer, Set<String>> e : groups.entrySet()) {
      parts.add("row " + e.getKey() + ": [" + String.join(", ", e.getValue()) + "]");
    }
    return String.join("; ", parts);
  }

  private static String formatRowListGroups(Map<Integer, List<String>> groups) {
    List<String> parts = new ArrayList<>(groups.size());
    for (Map.Entry<Integer, List<String>> e : groups.entrySet()) {
      parts.add("row " + e.getKey() + ": [" + String.join(", ", e.getValue()) + "]");
    }
    return String.join("; ", parts);
  }

  private static String joinInts(Set<Integer> values) {
    List<String> parts = new ArrayList<>(values.size());
    for (Integer v : values) {
      parts.add(String.valueOf(v));
    }
    return String.join("/", parts);
  }
}
