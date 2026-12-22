package sozo.sozosprite.compile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import sozo.sozosprite.lift.SpriteWorkspaceIo;

/** Deterministic LuaLS metadata. Numeric animation slots are pack-global, never actor-local. */
public final class LuaSpriteStubExporter {
  private LuaSpriteStubExporter() {}

  public static void export(Path spritesDir, Path out) throws IOException {
    Map<String, String> sets = new TreeMap<>();
    Map<String, Integer> animations = new TreeMap<>();
    for (Path path : SpriteWorkspace.manifests(spritesDir)) {
      var pack = SpriteWorkspaceIo.loadPack(path);
      if (!pack.spriteSetId().matches("sprite\\.[0-9a-fA-F]{6}"))
        throw new IOException("Invalid sprite ID");
      sets.put(symbol(pack.id()), pack.spriteSetId());
      for (String slug : pack.memberActorSlugs()) {
        var actor =
            SpriteWorkspaceIo.loadActor(SpriteWorkspace.input(spritesDir.resolve("actors"), slug));
        for (var anim : actor.animations()) {
          String name = symbol(actor.symbol()) + "_" + symbol(anim.name());
          if (animations.put(name, anim.index()) != null)
            throw new IOException("Duplicate Lua animation: " + name);
        }
      }
    }
    StringBuilder text = new StringBuilder("---@meta\n\n---@enum SPRITES\nSPRITES = {\n");
    sets.forEach((key, value) ->
        text.append("  ").append(key).append(" = \"").append(value).append("\",\n"));
    text.append("}\n\n---@enum ANIM\nANIM = {\n");
    animations.forEach(
        (key, value) -> text.append("  ").append(key).append(" = ").append(value).append(",\n"));
    text.append("}\n");
    Files.createDirectories(out.toAbsolutePath().getParent());
    Files.write(out, text.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static String symbol(String name) {
    String value = name.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]+", "_");
    return value.isEmpty() || Character.isDigit(value.charAt(0)) ? "_" + value : value;
  }
}
