package sozo.luascript.emit;

import java.util.List;

/**
 * Clean-room callback that resolves a palette atom symbol (e.g. {@code pal.1f3333}) to BGR555
 * 16-color rows during DSL emission.
 *
 * <p>Implementations read {@code palettes/pal_*.json} from a user-supplied lifted project at
 * runtime; no game palette data is ever embedded in {@code sozo.luascript}.
 */
public interface PaletteDataProvider {
  PaletteDataProvider NONE = symbol -> null;

  /**
   * Returns 16-color BGR555 rows for {@code symbol} (e.g. {@code pal.1f3333}), or {@code null} if
   * unavailable.
   */
  List<int[]> paletteRows(String symbol);
}
