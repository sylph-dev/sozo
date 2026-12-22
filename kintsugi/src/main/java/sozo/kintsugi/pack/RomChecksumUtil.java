package sozo.kintsugi.pack;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import sozo.kintsugi.rom.RomImage;

/** SNES header checksum update and atomic file-write helpers. */
public final class RomChecksumUtil {
  private RomChecksumUtil() {}

  /**
   * Neutralizes the complement/checksum pair at {@code headerOffset + 0x1C..0x1F}, computes the
   * mirrored 16-bit SNES byte sum, and writes {@code complement = checksum ^ 0xFFFF} and {@code
   * checksum} in little-endian order.
   */
  public static int updateChecksum(byte[] headerlessRom, int headerOffset) {
    Objects.requireNonNull(headerlessRom, "headerlessRom");
    if (headerOffset < 0 || headerOffset + 0x20 > headerlessRom.length) {
      throw new IllegalArgumentException(
          "Header offset out of bounds: " + headerOffset + " for len " + headerlessRom.length);
    }
    writeU16Le(headerlessRom, headerOffset + 0x1C, 0xFFFF);
    writeU16Le(headerlessRom, headerOffset + 0x1E, 0x0000);
    int checksum = RomImage.computeChecksum(headerlessRom);
    writeU16Le(headerlessRom, headerOffset + 0x1C, checksum ^ 0xFFFF);
    writeU16Le(headerlessRom, headerOffset + 0x1E, checksum);
    return checksum;
  }

  /** Writes {@code data} to {@code target} via sibling temp file, {@code fsync}, and atomic move. */
  public static void writeAtomically(Path target, byte[] data) throws IOException {
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(data, "data");
    Path abs = target.toAbsolutePath().normalize();
    Path parent = abs.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path tmp =
        (parent != null ? parent : Paths.get(".")).resolve(abs.getFileName().toString() + ".tmp");
    try {
      try (FileChannel ch =
          FileChannel.open(
              tmp,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE)) {
        ByteBuffer bb = ByteBuffer.wrap(data);
        while (bb.hasRemaining()) {
          ch.write(bb);
        }
        ch.force(true);
      }
      try {
        Files.move(tmp, abs, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException ex) {
      Files.deleteIfExists(tmp);
      throw ex;
    }
  }

  private static void writeU16Le(byte[] dst, int off, int value) {
    dst[off] = (byte) (value & 0xFF);
    dst[off + 1] = (byte) ((value >>> 8) & 0xFF);
  }
}
