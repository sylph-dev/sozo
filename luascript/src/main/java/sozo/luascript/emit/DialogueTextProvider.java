package sozo.luascript.emit;

/**
 * Clean-room callback that resolves a Kintsugi dialogue symbol (e.g. {@code str.bank84.s80ff}) to
 * its dictionary-expanded markup string for inline {@code say(...)} / {@code say_raw(...)}
 * emission in {@link LuaEmitOptions.Mode#DSL} mode.
 *
 * <p>Implementations load strings from a user-supplied lifted project at runtime; no game text is
 * ever embedded in {@code sozo.luascript}.
 */
public interface DialogueTextProvider {
  DialogueTextProvider NONE = symbol -> null;

  /**
   * Returns the Kintsugi markup string with {@code {dict0:n}}/{@code {dict1:n}}/{@code {dict2:n}}
   * tokens expanded to plain text/markup, or {@code null} if {@code symbol} is unavailable.
   */
  String expandedMarkup(String symbol);
}
