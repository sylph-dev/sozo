package sozo.kintsugi.profile;

import java.io.IOException;
import java.util.Objects;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.rom.RomImage;

/**
 * Callback surface passed to {@link RegionCodec} and {@link LiftContributor} during {@code lift}.
 */
public interface LiftContext {
  RomImage rom();

  GameProfile profile();

  /** Writes a deterministic file at a project-root-relative POSIX path. */
  void writeFile(String relPosixPath, byte[] bytes) throws IOException;

  /** Records an untouched raw slice to store in {@code .kintsugi/raw.pack} when enabled. */
  void putRawBlob(String ref, byte[] rawBytes);

  void addAtom(Atom atom);

  void addSymbol(Symbol symbol);

  void addRelocation(Relocation relocation);

  void addGroup(Group group);

  void addSharedBytes(SharedBytes sharedBytes);

  /** Convenience helper slicing {@code [offset, offset + length)} from the input ROM. */
  default byte[] sliceRom(int offset, int length) {
    return Objects.requireNonNull(rom()).slice(offset, length);
  }
}
