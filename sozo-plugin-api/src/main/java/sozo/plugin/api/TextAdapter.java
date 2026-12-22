package sozo.plugin.api;

/**
 * Optional capability adapter for game-specific text, font, control-code, and dictionary
 * decoding/encoding.
 */
public interface TextAdapter {

  /** Human-readable name of the game's text/font encoding scheme. */
  String encodingName();

  /** Decodes raw ROM text bytes into Unicode text with game control-code markers. */
  String decode(byte[] encodedBytes);

  /** Encodes Unicode text (with control-code markers) into ROM-ready bytes. */
  byte[] encode(String text);

  /** Returns {@code true} if the game uses a dictionary/DTE compression table for dialogue. */
  default boolean supportsDictionary() {
    return false;
  }
}
