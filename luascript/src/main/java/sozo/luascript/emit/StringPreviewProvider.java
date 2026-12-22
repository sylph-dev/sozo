package sozo.luascript.emit;

/**
 * Clean-room callback that resolves a dialogue symbol (e.g. {@code str.bank9f.s8012}) to a short
 * single-line preview comment during readable Lua emission.
 *
 * <p>Implementations read dialogue from a user-supplied lifted project at runtime; no game text is
 * ever embedded in {@code sozo.luascript}.
 */
public interface StringPreviewProvider {
  StringPreviewProvider NONE = symbol -> null;

  /** Returns a short preview string for {@code symbol}, or {@code null} if unavailable. */
  String preview(String symbol);
}
