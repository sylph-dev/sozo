package sozo.kintsugi.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.junit.Test;

public final class DteOptimizerTest {

  @Test
  public void preservesControlTagsAndDoesNotCrossBoundaries() {
    List<String> corpus =
        List.of(
            "the[PAGE]the[VAR:00]the{color:0}the",
            "[PAGE][PAGE][PAGE][PAGE]",
            "a[TAG]b a[TAG]b a[TAG]b a[TAG]b a[TAG]b",
            "unclosed [bracket stays literal and the the");

    DteOptimizer.Config cfg =
        DteOptimizer.Config.builder().slotRange(0x80, 16).dictionaryOverheadPerEntry(2).build();
    DteOptimizer.Result res = DteOptimizer.compress(corpus, cfg);

    for (DteOptimizer.Entry e : res.dictionary()) {
      assertFalse("Dictionary must not contain '[': " + e.expansion(), e.expansion().contains("["));
      assertFalse("Dictionary must not contain ']': " + e.expansion(), e.expansion().contains("]"));
      assertFalse("Dictionary must not contain '{': " + e.expansion(), e.expansion().contains("{"));
      assertFalse("Dictionary must not contain 'PAGE': " + e.expansion(), e.expansion().contains("PA"));
    }
    assertEquals(12, res.report().tagCount());
    for (int i = 0; i < corpus.size(); i++) {
      assertEquals(corpus.get(i), DteOptimizer.decompress(res.encoded().get(i), res.dictionary()));
    }
    // Formatting keeps tags intact
    String formatted =
        res.encoded().get(1).format(id -> String.format(Locale.ROOT, "<%02X>", id));
    assertEquals("[PAGE][PAGE][PAGE][PAGE]", formatted);
  }

  @Test
  public void overlappingRunsCountMatchesExactReplacement() {
    List<String> corpus = List.of("aaaa", "aaa", "aaaaa");
    // Non-overlapping "aa": 2 + 1 + 2 = 5
    DteOptimizer.Config cfg =
        DteOptimizer.Config.builder().slotIds(List.of(0x90)).dictionaryOverheadPerEntry(1).build();
    DteOptimizer.Result res = DteOptimizer.compress(corpus, cfg);
    assertEquals(1, res.dictionary().size());
    DteOptimizer.Entry e = res.dictionary().get(0);
    assertEquals(0x90, e.slotId());
    assertEquals("aa", e.expansion());
    assertEquals(5, e.occurrences());
    assertEquals(5, e.grossSavings());
    assertEquals(4, e.netSavings());
    assertEquals(12, res.report().originalUnits());
    assertEquals(7, res.report().compressedBodyUnits());
    assertEquals(4, res.report().netBytesSaved());
  }

  @Test
  public void flatVsTieredCompressionAndReuse() {
    List<String> corpus = List.of("the the the the the the the the there these the ");
    DteOptimizer.Result flat =
        DteOptimizer.compress(
            corpus, DteOptimizer.Config.builder().slotRange(0x80, 16).tiered(false).build());
    for (DteOptimizer.Entry e : flat.dictionary()) {
      assertEquals(2, e.expansion().length());
    }

    DteOptimizer.Result tiered =
        DteOptimizer.compress(
            corpus, DteOptimizer.Config.builder().slotRange(0x80, 16).tiered(true).build());
    assertTrue(
        "Tiered mode should produce expansions longer than 2 chars",
        tiered.dictionary().stream().anyMatch(e -> e.expansion().length() >= 3));
    assertTrue(tiered.report().netBytesSaved() >= flat.report().netBytesSaved());

    // Reusing dictionary on unseen string
    String novel = "the [WAIT] these there!";
    DteOptimizer.CompressedString enc =
        DteOptimizer.compress(novel, tiered.dictionary(), TagDelimiter.DEFAULT);
    assertEquals(novel, DteOptimizer.decompress(enc, tiered.expansionMap()));
  }

  @Test
  public void deterministicTieBreakingAndInvalidConfig() {
    List<String> corpus = List.of("abababab cdcdcdcd");
    DteOptimizer.Config cfg = DteOptimizer.Config.builder().slotRange(0x80, 4).build();
    DteOptimizer.Result r1 = DteOptimizer.compress(corpus, cfg);
    DteOptimizer.Result r2 = DteOptimizer.compress(corpus, cfg);
    assertEquals(r1, r2);
    assertEquals("ab", r1.dictionary().get(0).expansion());

    assertThrows(
        IllegalArgumentException.class,
        () -> DteOptimizer.Config.builder().slotIds(List.of(0x80, 0x80)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            DteOptimizer.decompress(
                new DteOptimizer.CompressedString(
                    List.of(new DteOptimizer.SlotToken(0xFF)), 2, 1, 0),
                List.of()));
  }

  @Test
  public void seededFuzzLosslessRoundTrip() {
    Random rng = new Random(0xD7E0_2026L);
    String alphabet = "aaabbeeeiiiooottthhhsssnnnrrr   .,!é漢字";
    String[] tags = {"[NL]", "[PAGE]", "[VAR:00]", "{color:1}", "[NAME]"};
    for (int trial = 0; trial < 100; trial++) {
      int count = 1 + rng.nextInt(12);
      List<String> corpus = new ArrayList<>(count);
      for (int s = 0; s < count; s++) {
        StringBuilder sb = new StringBuilder();
        int pieces = rng.nextInt(40);
        for (int p = 0; p < pieces; p++) {
          if (rng.nextInt(8) == 0) {
            sb.append(tags[rng.nextInt(tags.length)]);
          } else {
            sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
          }
        }
        corpus.add(sb.toString());
      }
      boolean tiered = (trial % 2) == 0;
      int slots = rng.nextInt(32);
      DteOptimizer.Config cfg =
          DteOptimizer.Config.builder()
              .slotRange(0x80, slots)
              .tiered(tiered)
              .dictionaryOverheadPerEntry(rng.nextInt(4))
              .build();
      DteOptimizer.Result r1 = DteOptimizer.compress(corpus, cfg);
      DteOptimizer.Result r2 = DteOptimizer.compress(corpus, cfg);
      assertEquals(r1, r2);
      assertTrue(r1.report().slotsUsed() <= slots);
      for (int i = 0; i < corpus.size(); i++) {
        assertEquals(corpus.get(i), DteOptimizer.decompress(r1.encoded().get(i), r1.dictionary()));
        // Also verify standalone compress matches decompression
        DteOptimizer.CompressedString re =
            DteOptimizer.compress(corpus.get(i), r1.dictionary(), TagDelimiter.DEFAULT);
        assertEquals(corpus.get(i), DteOptimizer.decompress(re, r1.dictionary()));
      }
    }
  }
}
