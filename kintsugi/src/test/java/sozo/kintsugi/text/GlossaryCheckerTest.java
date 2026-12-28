package sozo.kintsugi.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.Test;

public final class GlossaryCheckerTest {

  @Test
  public void checksGlossaryForbiddenTermsAndTags() {
    GlossaryChecker checker =
        new GlossaryChecker(
            GlossaryChecker.Config.builder()
                .addGlossary(new GlossaryChecker.GlossaryRule("potion", List.of("tonic", "elixir"), false, true))
                .addForbidden(new GlossaryChecker.ForbiddenTerm("badword", false, true, "use approved term"))
                .ignoredTags(Set.of("[NL]", "[PAGE]"))
                .build());

    // Valid entry: layout tag added, preferred synonym used, reordered placeholders ok by default
    List<GlossaryChecker.Issue> clean =
        checker.check(
            new GlossaryChecker.TranslationEntry(
                "msg_01",
                "{color:1}Drink the Potion[VAR:00]{color:0}[VAR:01]",
                "{color:1}[VAR:01] Take the tonic![NL][VAR:00]{color:0}"));
    assertTrue("Expected no issues, got: " + clean, clean.isEmpty());

    // Whole-word guard: "potions" does not trigger "potion", "notbadword" does not trigger "badword"
    assertTrue(
        checker
            .check(new GlossaryChecker.TranslationEntry("msg_02", "potions", "notbadword"))
            .isEmpty());

    // Violations: forbidden term, missing glossary term, missing tag, extra tag
    List<GlossaryChecker.Issue> issues =
        checker.check(
            new GlossaryChecker.TranslationEntry(
                "msg_03",
                "Use potion [VAR:00][VAR:00]",
                "Use BADWORD [VAR:00][EXTRA]"));
    assertEquals(4, issues.size());
    assertEquals(GlossaryChecker.IssueKind.FORBIDDEN_TERM, issues.get(0).kind());
    assertEquals(GlossaryChecker.IssueKind.MISSING_GLOSSARY_TERM, issues.get(1).kind());
    assertEquals(GlossaryChecker.IssueKind.MISSING_TAG, issues.get(2).kind());
    assertEquals(GlossaryChecker.IssueKind.EXTRA_TAG, issues.get(3).kind());
  }

  @Test
  public void optionalStrictTagOrderAndTagStripping() {
    GlossaryChecker strict =
        new GlossaryChecker(
            GlossaryChecker.Config.builder()
                .addForbidden(GlossaryChecker.ForbiddenTerm.of("ab", "must not match across tag"))
                .checkTagOrder(true)
                .build());

    // "a[X]b" should not glue into "ab"
    assertTrue(
        strict.check(new GlossaryChecker.TranslationEntry("e1", "[A][B]", "a[A]b[B]")).isEmpty());

    List<GlossaryChecker.Issue> reordered =
        strict.check(new GlossaryChecker.TranslationEntry("e2", "[A][B]", "[B][A]"));
    assertEquals(1, reordered.size());
    assertEquals(GlossaryChecker.IssueKind.TAG_ORDER_MISMATCH, reordered.get(0).kind());
  }
}
