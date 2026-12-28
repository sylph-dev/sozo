package sozo.kintsugi.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.Set;
import org.junit.Test;

public final class VwfTextFitterTest {

  private static VwfTextFitter.Config.Builder baseConfig() {
    Map<Integer, Integer> widths =
        Map.of(
            (int) 'i', 2,
            (int) 'l', 2,
            (int) ' ', 4,
            (int) 'W', 10,
            (int) 'm', 9);
    return VwfTextFitter.Config.builder()
        .glyphWidths(widths, 6)
        .maxLineWidthPx(36)
        .maxLinesPerPage(2);
  }

  @Test
  public void wrapsVariableWidthWordsAndIgnoresZeroWidthTags() {
    VwfTextFitter fitter = new VwfTextFitter(baseConfig().build());
    // "ill" = 6px, space = 4px, "{color:1}cat{color:0}" = 18px -> 28px <= 36px
    // "Wmm" = 28px -> wraps to line 2
    // "hi" = 8px -> 28 + 4 + 8 = 40px > 36px -> wraps to page 2 line 1
    String text = "ill {color:1}cat{color:0} Wmm hi";
    VwfTextFitter.FitResult res = fitter.fitOrThrow(text);
    assertTrue(res.fits());
    assertEquals(2, res.pages().size());
    assertEquals(2, res.pages().get(0).lines().size());
    assertEquals("ill {color:1}cat{color:0}", res.pages().get(0).lines().get(0).text());
    assertEquals(28, res.pages().get(0).lines().get(0).widthPx());
    assertEquals("Wmm", res.pages().get(0).lines().get(1).text());
    assertEquals(28, res.pages().get(0).lines().get(1).widthPx());
    assertEquals(1, res.pages().get(1).lines().size());
    assertEquals("hi", res.pages().get(1).lines().get(0).text());
    assertEquals(8, res.pages().get(1).lines().get(0).widthPx());
    assertEquals(28, res.widestLinePx());
    assertEquals(2, res.maxLinesUsed());
  }

  @Test
  public void supportsExplicitLineAndPageBreaksAndTagWidths() {
    VwfTextFitter fitter =
        new VwfTextFitter(
            baseConfig()
                .lineBreakTags(Set.of("[NL]"))
                .pageBreakTags(Set.of("[PAGE]"))
                .tagWidthsPx(Map.of("[NAME]", 24))
                .build());
    assertEquals(24 + 6, fitter.measurePx("[NAME]!"));

    VwfTextFitter.FitResult res = fitter.fit("a[NL]b[PAGE]c\r\nd[NL]");
    assertTrue(res.fits());
    assertEquals(2, res.pages().size());
    assertEquals("a", res.pages().get(0).lines().get(0).text());
    assertEquals("b", res.pages().get(0).lines().get(1).text());
    assertEquals("c", res.pages().get(1).lines().get(0).text());
    assertEquals("d", res.pages().get(1).lines().get(1).text());
  }

  @Test
  public void reportsLineWidthAndPageCountOverflows() {
    VwfTextFitter fitter = new VwfTextFitter(baseConfig().maxPages(1).build());
    // "WWWW" = 40px > 36px, plus 2 extra forced lines -> 2 pages > 1
    VwfTextFitter.FitResult res = fitter.fit("WWWW\na\nb");
    assertFalse(res.fits());
    assertEquals(2, res.overflows().size());
    assertEquals(VwfTextFitter.OverflowKind.LINE_WIDTH, res.overflows().get(0).kind());
    assertEquals(40, res.overflows().get(0).actual());
    assertEquals(36, res.overflows().get(0).limit());
    assertEquals(VwfTextFitter.OverflowKind.PAGE_COUNT, res.overflows().get(1).kind());
    assertEquals(2, res.overflows().get(1).actual());
    assertThrows(VwfTextFitter.OverflowException.class, () -> fitter.fitOrThrow("WWWW"));
  }

  @Test
  public void rejectsNegativeGlyphWidthAndHandlesEmpty() {
    VwfTextFitter fitter =
        new VwfTextFitter(VwfTextFitter.Config.builder().glyphWidth(cp -> -1).build());
    assertThrows(IllegalArgumentException.class, () -> fitter.fit("a"));

    VwfTextFitter ok = new VwfTextFitter(baseConfig().build());
    VwfTextFitter.FitResult empty = ok.fit("");
    assertTrue(empty.fits());
    assertEquals(1, empty.pages().size());
    assertEquals("", empty.pages().get(0).lines().get(0).text());
  }
}
