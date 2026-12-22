package sozo.sozostudio.plugin;

import java.util.List;

/**
 * Pure game-agnostic fallback {@link SozoStudioPlugin} shipped in Sozo Studio Core.
 *
 * <p>Provides the shared Palette &amp; Lighting Lab and Embedded Sylph Live Play &amp; A/B
 * Art-Style Comparator for any SNES project even when no game-specific studio plugin JAR is on the
 * classpath.
 */
public final class GenericStudioPlugin implements SozoStudioPlugin {
  private static final List<StudioTabSpec> TABS =
      List.of(
          new StudioTabSpec(
              "palettes",
              "Palette & Lighting Lab",
              "1",
              "15-bit BGR555 swatch editor, saturation/brightness/warmth sliders & live CGRAM poke"),
          new StudioTabSpec(
              "compare",
              "Live Play & A/B Compare",
              "2",
              "Embedded 60 FPS Sylph split-wipe, side-by-side, Tab A/B flip & lockstep input"));

  private static final List<String> BUDGET_NOTES =
      List.of(
          "Sozo Studio Core hosts generic BGR555 Palette Lab and Embedded Sylph Live A/B Art-Style Comparator.",
          "Add a game-specific studio module (via ServiceLoader) for game-specific map, sprite, and script editors.");

  @Override
  public String gameId() {
    return "generic";
  }

  @Override
  public String studioTitle() {
    return "Sozo Studio";
  }

  @Override
  public String subtitle() {
    return "SNES Core Studio";
  }

  @Override
  public String brandAccent() {
    return "#38bdf8";
  }

  @Override
  public List<StudioTabSpec> tabs() {
    return TABS;
  }

  @Override
  public List<PaletteTarget> featuredPalettes() {
    return List.of();
  }

  @Override
  public List<String> budgetNotes() {
    return BUDGET_NOTES;
  }
}
