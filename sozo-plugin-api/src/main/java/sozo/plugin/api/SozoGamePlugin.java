package sozo.plugin.api;

import java.util.List;
import java.util.Optional;

/**
 * Unified Service Provider Interface (SPI) for onboarding a Super Famicom (SNES) game into Sozo.
 *
 * <p>Plugins are discovered via {@link java.util.ServiceLoader} (from the classpath or an external
 * plugin JAR directory via {@link SozoPluginRegistry}). Only {@link #romProfile()} is required;
 * map, sprite, audio, text, and script lifters are returned as {@link Optional} so games can
 * onboard incrementally.
 */
public interface SozoGamePlugin {

  /** Stable, unique plugin ID (e.g. {@code "example_rpg"}, {@code "action_arpg"}). */
  String id();

  /**
   * Resolution priority when multiple providers register the same {@link #id()} on the classpath
   * (higher wins; default {@code 0}, reference stubs use negative priority).
   */
  default int priority() {
    return 0;
  }

  /** Human-readable game title (e.g. {@code "Example Action RPG"}). */
  String displayName();

  /** Supported retail ROM revision tags (e.g. {@code "example-us-1.0"}, {@code "example-jp-1.0"}). */
  List<String> supportedRevisions();

  /**
   * Returns {@code true} if {@code romBytes} matches this game plugin.
   *
   * <p>Implementations must tolerate both headerless ROMs and ROMs with a 512-byte SMC copier
   * header (use {@link RomHeaderUtils#stripSmcHeader(byte[])}).
   */
  boolean matchesRom(byte[] romBytes);

  /** Required ROM profile capability (mapper, default size, memory pools, compression codecs). */
  RomProfileAdapter romProfile();

  /** Optional map/room lifter capability. */
  default Optional<MapLiftAdapter> mapAdapter() {
    return Optional.empty();
  }

  /** Optional sprite/OAM/palette lifter capability. */
  default Optional<SpriteLiftAdapter> spriteAdapter() {
    return Optional.empty();
  }

  /** Optional audio track metadata lifter and SPC/WAV export capability. */
  default Optional<AudioLiftAdapter> audioAdapter() {
    return Optional.empty();
  }

  /** Optional text/font/dictionary encoding capability. */
  default Optional<TextAdapter> textAdapter() {
    return Optional.empty();
  }

  /** Optional script bytecode/ASM lifter &amp; compiler optimization hook. */
  default Optional<ScriptLiftAdapter> scriptAdapter() {
    return Optional.empty();
  }
}
