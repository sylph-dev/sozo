package sozo.sozostudio;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonString;
import sozo.kintsugi.json.JsonValue;
import sozo.sozostudio.plugin.SozoStudioPlugin;
import sozo.sozostudio.plugin.SozoStudioPlugin.PaletteTarget;

/**
 * Game-agnostic BGR555 palette reader/writer over {@code ir/kintsugi/palettes/pal_*.json}.
 *
 * <p>Featured palette presets (default CGRAM offsets and labels) are supplied by the active {@link
 * SozoStudioPlugin}.
 */
public final class CorePaletteStore {
  private final Path palettesDir;
  private final Supplier<SozoStudioPlugin> studioPluginSupplier;
  private final Object lock = new Object();

  public CorePaletteStore(Path kintsugiDir, SozoStudioPlugin studioPlugin) {
    this(kintsugiDir, () -> Objects.requireNonNull(studioPlugin, "studioPlugin"));
  }

  CorePaletteStore(Path kintsugiDir, Supplier<SozoStudioPlugin> studioPluginSupplier) {
    this.palettesDir = kintsugiDir.resolve("palettes").toAbsolutePath().normalize();
    this.studioPluginSupplier =
        Objects.requireNonNull(studioPluginSupplier, "studioPluginSupplier");
  }

  public record PaletteSummary(
      String id,
      String label,
      boolean featured,
      int colorCount,
      int rowCount,
      int defaultCgramStart,
      int srcStartColor,
      boolean syncExtra,
      String notes) {}

  public record PaletteData(
      String id,
      String label,
      int colorCount,
      int defaultCgramStart,
      int srcStartColor,
      boolean syncExtra,
      String notes,
      List<List<Integer>> rows) {}

  public List<PaletteSummary> listPalettes() throws IOException {
    return listPalettes(studioPluginSupplier.get());
  }

  List<PaletteSummary> listPalettes(SozoStudioPlugin studioPlugin) throws IOException {
    synchronized (lock) {
      if (!Files.isDirectory(palettesDir)) {
        return Collections.emptyList();
      }
      Map<String, PaletteTarget> featuredById = new LinkedHashMap<>();
      for (PaletteTarget pt : studioPlugin.featuredPalettes()) {
        featuredById.put(pt.id(), pt);
      }

      List<Path> files = new ArrayList<>();
      try (DirectoryStream<Path> stream = Files.newDirectoryStream(palettesDir, "pal_*.json")) {
        for (Path p : stream) {
          if (Files.isRegularFile(p)) {
            files.add(p);
          }
        }
      }
      files.sort(Comparator.comparing(p -> p.getFileName().toString()));

      List<PaletteSummary> featuredOut = new ArrayList<>();
      List<PaletteSummary> otherOut = new ArrayList<>();
      for (Path f : files) {
        String fname = f.getFileName().toString();
        String id = fname.substring(0, fname.length() - 5);
        JsonObject obj = JsonParser.parseObject(f);
        JsonArray rowsArr = obj.getArray("colors");
        int colorCount = obj.getInt("color_count");
        PaletteTarget ft = featuredById.get(id);
        PaletteSummary sum =
            new PaletteSummary(
                id,
                ft != null ? ft.label() : id,
                ft != null,
                colorCount,
                rowsArr.size(),
                ft != null ? ft.defaultCgramStart() : (colorCount == 128 ? 128 : 16),
                ft != null ? ft.srcStartColor() : 0,
                ft != null && ft.syncExtra(),
                ft != null ? ft.notes() : "BGR555 palette in ir/kintsugi/palettes/" + fname);
        if (ft != null) {
          featuredOut.add(sum);
        } else {
          otherOut.add(sum);
        }
      }
      List<PaletteSummary> all = new ArrayList<>(featuredOut.size() + otherOut.size());
      all.addAll(featuredOut);
      all.addAll(otherOut);
      return all;
    }
  }

  public PaletteData loadPalette(String id) throws IOException {
    return loadPalette(id, studioPluginSupplier.get());
  }

  PaletteData loadPalette(String id, SozoStudioPlugin studioPlugin) throws IOException {
    if (!StudioHttpUtil.isSafeSegment(id) || !id.startsWith("pal_")) {
      return null;
    }
    synchronized (lock) {
      Path file = palettesDir.resolve(id + ".json").normalize();
      if (!file.startsWith(palettesDir) || !Files.isRegularFile(file)) {
        return null;
      }
      JsonObject obj = JsonParser.parseObject(file);
      JsonArray rowsArr = obj.getArray("colors");
      List<List<Integer>> rows = new ArrayList<>(rowsArr.size());
      int total = 0;
      for (int i = 0; i < rowsArr.size(); i++) {
        JsonArray rowArr = rowsArr.get(i).asArray();
        List<Integer> row = new ArrayList<>(rowArr.size());
        for (int j = 0; j < rowArr.size(); j++) {
          row.add(parseBgr555Value(rowArr.get(j)));
          total++;
        }
        rows.add(Collections.unmodifiableList(row));
      }
      PaletteTarget ft = findFeaturedPalette(studioPlugin, id);
      return new PaletteData(
          id,
          ft != null ? ft.label() : id,
          total,
          ft != null ? ft.defaultCgramStart() : (total == 128 ? 128 : 16),
          ft != null ? ft.srcStartColor() : 0,
          ft != null && ft.syncExtra(),
          ft != null ? ft.notes() : "BGR555 palette",
          Collections.unmodifiableList(rows));
    }
  }

  public PaletteData savePalette(String id, List<List<Integer>> newRows) throws IOException {
    return savePalette(id, newRows, studioPluginSupplier.get());
  }

  PaletteData savePalette(
      String id, List<List<Integer>> newRows, SozoStudioPlugin studioPlugin) throws IOException {
    if (!StudioHttpUtil.isSafeSegment(id) || !id.startsWith("pal_")) {
      throw new IllegalArgumentException("Invalid palette id: " + id);
    }
    if (newRows == null || newRows.isEmpty()) {
      throw new IllegalArgumentException("Palette rows must be non-empty");
    }
    synchronized (lock) {
      Path file = palettesDir.resolve(id + ".json").normalize();
      if (!file.startsWith(palettesDir) || !Files.isRegularFile(file)) {
        return null;
      }
      int total = 0;
      JsonArray.Builder rowsJson = JsonArray.builder();
      for (List<Integer> row : newRows) {
        JsonArray.Builder r = JsonArray.builder();
        for (Integer c : row) {
          int v = (c == null ? 0 : c) & 0x7FFF;
          r.add(new JsonString(String.format(Locale.ROOT, "0x%04x", v)));
          total++;
        }
        rowsJson.add(r.build());
      }
      JsonObject out =
          JsonObject.builder()
              .put("color_count", total)
              .put("colors", rowsJson.build())
              .put("encoding", "bgr555")
              .build();
      JsonCanonical.write(file, out);
      return loadPalette(id, studioPlugin);
    }
  }

  private static PaletteTarget findFeaturedPalette(SozoStudioPlugin studioPlugin, String id) {
    for (PaletteTarget pt : studioPlugin.featuredPalettes()) {
      if (pt.id().equals(id)) {
        return pt;
      }
    }
    return null;
  }

  public static int parseBgr555Value(JsonValue v) {
    if (v.isInt()) {
      return v.asInt() & 0x7FFF;
    }
    if (v.isString()) {
      String s = v.asString().trim();
      if (s.startsWith("0x") || s.startsWith("0X")) {
        return Integer.parseInt(s.substring(2), 16) & 0x7FFF;
      }
      return Integer.parseInt(s) & 0x7FFF;
    }
    throw new IllegalArgumentException("Invalid BGR555 color value: " + v);
  }
}
