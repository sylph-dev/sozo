package sozo.sozomap.patch;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.sozomap.ir.MapSceneIr;
import sozo.sozomap.ir.MapSymbolIndex;

/** Shared package-private symbol resolution and formatting helpers for map patching. */
final class PatchSymbols {
  private static final Pattern MAP_HEX_PAT = Pattern.compile("^MAP_([0-9a-fA-F]{2})$");

  private PatchSymbols() {}

  static String nonEmpty(String s) {
    return (s == null || s.isBlank()) ? null : s;
  }

  static int resolveMapId(String token, MapSymbolIndex symbols) {
    if (token == null || token.isBlank()) {
      throw new IllegalArgumentException("Empty map symbol");
    }
    String t = token.trim();
    Matcher m = MAP_HEX_PAT.matcher(t);
    if (m.matches()) {
      return Integer.parseInt(m.group(1), 16) & 0xFF;
    }
    return symbols.resolveMapId(t);
  }

  static int tryResolveMapId(String token, MapSymbolIndex symbols) {
    try {
      return resolveMapId(token, symbols);
    } catch (IllegalArgumentException e) {
      return -1;
    }
  }

  static boolean matchesTargetMap(
      String targetMap, MapSceneIr.RoomMap room, MapSymbolIndex symbols) {
    if (targetMap == null || targetMap.isBlank()) {
      return false;
    }
    String t = targetMap.trim();
    if (t.equalsIgnoreCase(room.symbol()) || t.equalsIgnoreCase(room.slug())) {
      return true;
    }
    int resolved = tryResolveMapId(t, symbols);
    return resolved >= 0 && resolved == room.mapId();
  }

  static String formatTargetMap(MapSceneIr.RoomMap room) {
    String sym = nonEmpty(room.symbol());
    return sym != null ? sym : TableBinary.hex8(room.mapId());
  }

  static String formatWarpDestMap(MapSceneIr.WarpObject w) {
    String sym = nonEmpty(w.destMapSymbol());
    if (sym != null && !MAP_HEX_PAT.matcher(sym.trim()).matches()) {
      return sym;
    }
    return TableBinary.hex8(w.destMapId());
  }

  static String formatActor(MapSceneIr.EntitySpawnObject e) {
    String name = nonEmpty(e.actorName());
    if (name != null) {
      return name;
    }
    String sym = nonEmpty(e.actorSymbol());
    if (sym != null) {
      return sym;
    }
    return TableBinary.hex24(e.scriptSnes24());
  }

  static String formatFlag(MapSceneIr.ChestObject c) {
    String name = nonEmpty(c.flagName());
    return name != null ? name : TableBinary.hex8(c.flagByte());
  }

  static String formatItem(MapSceneIr.ChestObject c) {
    String name = nonEmpty(c.itemName());
    return name != null ? name : TableBinary.hex8(c.itemId());
  }

  static String normalizeLayerName(String layer) {
    return layer == null ? "" : layer.trim().toLowerCase(Locale.ROOT);
  }
}
