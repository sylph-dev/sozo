package sozo.kintsugi.mod;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.ir.Hashes;

/** Immutable validated mod package held in memory (loaded from a {@code .zip} or directory). */
public final class ModPackage {
  private final ModManifest manifest;
  private final Map<String, byte[]> files;
  private final String contentSha256;

  public ModPackage(ModManifest manifest, Map<String, byte[]> files) {
    this.manifest = Objects.requireNonNull(manifest, "manifest");
    Objects.requireNonNull(files, "files");
    List<String> keys = new ArrayList<>(files.keySet());
    keys.sort(
        new Comparator<String>() {
          @Override
          public int compare(String a, String b) {
            return Hashes.compareUtf8Unsigned(a, b);
          }
        });
    Map<String, byte[]> copy = new LinkedHashMap<>();
    MessageDigest md = Hashes.newSha256();
    for (String k : keys) {
      byte[] data = Objects.requireNonNull(files.get(k), "file " + k).clone();
      copy.put(k, data);
      byte[] kb = k.getBytes(StandardCharsets.UTF_8);
      md.update((byte) (kb.length & 0xFF));
      md.update((byte) ((kb.length >>> 8) & 0xFF));
      md.update((byte) ((kb.length >>> 16) & 0xFF));
      md.update((byte) ((kb.length >>> 24) & 0xFF));
      md.update(kb);
      md.update(Hashes.sha256Hex(data).getBytes(StandardCharsets.US_ASCII));
    }
    this.files = Collections.unmodifiableMap(copy);
    this.contentSha256 = Hashes.toHexLower(md.digest());
  }

  public ModManifest manifest() {
    return manifest;
  }

  public boolean hasFile(String relPosixPath) {
    return files.containsKey(relPosixPath);
  }

  /** Returns a defensive copy of the mod-internal file bytes, or throws if missing. */
  public byte[] readFile(String relPosixPath) {
    byte[] data = files.get(relPosixPath);
    if (data == null) {
      throw new ModException("Mod " + manifest.id() + " missing file: " + relPosixPath);
    }
    return data.clone();
  }

  /** Returns sorted mod-internal file paths. */
  public List<String> filePaths() {
    return Collections.unmodifiableList(new ArrayList<>(files.keySet()));
  }

  /** Deterministic SHA-256 digest over all normalized mod entries (sorted by UTF-8 path). */
  public String contentSha256() {
    return contentSha256;
  }
}
