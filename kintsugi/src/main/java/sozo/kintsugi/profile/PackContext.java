package sozo.kintsugi.profile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.Provenance;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.Symbol;

/** Callback surface passed to {@link RegionCodec} during {@code pack} and {@code verify}. */
public interface PackContext {
  Path projectDir();

  Manifest manifest();

  Provenance provenance();

  /** May be {@code null} when verifying/packing a project whose profile is not registered. */
  GameProfile profile();

  List<Symbol> symbols();

  List<Relocation> relocations();

  /** Reads a file at a validated project-root-relative POSIX path (rejecting symlinks/traversal). */
  byte[] readFile(String relPosixPath) throws IOException;

  /**
   * Resolves the original untouched raw ROM bytes for {@code atom} from {@code .kintsugi/raw.pack}
   * or {@code --base-rom}, throwing if neither source is available or the SHA-256 mismatches.
   */
  byte[] resolveOriginalRawBytes(Atom atom) throws IOException;

  /** Returns {@code true} when {@code --recompress-all} was requested. */
  boolean recompressAll();

  /**
   * Registers a regenerated relocation emitted while encoding a dirty structured atom (M3/M4).
   * Ignored during M0 opaque identity checks.
   */
  void emitRelocation(Relocation relocation);

  /**
   * Per-pack mutable scratch map (e.g., so bank-grouped codecs like {@code .kasm} or multi-atom
   * JSON catalogs parse and assemble each bank/file once per {@code pack} invocation).
   */
  Map<String, Object> scratch();
}
