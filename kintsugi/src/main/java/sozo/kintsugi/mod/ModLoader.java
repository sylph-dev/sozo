package sozo.kintsugi.mod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.json.JsonParser;

/**
 * Fail-closed loader for sparse IR delta mod packages (directories or {@code .zip} archives).
 *
 * <p>Rejects path traversal, symlinks, duplicate entries, nested archives, executables, ROM files,
 * forbidden binary magic (ELF/DEX/ZIP/PE), zip bombs, and missing/invalid {@code mod.json}.
 * Supports optional R6 base-content checks against banned 8×8 tile hashes and 64-byte base-ROM
 * slices.
 */
public final class ModLoader {
  public static final int MAX_ENTRIES = 20_000;
  public static final long MAX_TOTAL_UNCOMPRESSED = 128L * 1024 * 1024;
  public static final int MAX_MOD_JSON_BYTES = 256 * 1024;
  public static final double MAX_COMPRESSION_RATIO = 100.0;
  public static final String MOD_MANIFEST_NAME = "mod.json";

  private static final Set<String> BANNED_EXTENSIONS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList(
                  "dex", "so", "jar", "class", "apk", "aab", "exe", "dll", "sh", "bat", "zip",
                  "7z", "rar", "tar", "gz", "sfc", "smc", "ips")));

  private ModLoader() {}

  /** Optional R6 base-content infringement check parameters. */
  public static final class ContentPolicy {
    private final Set<String> bannedTileSha256;
    private final Set<String> bannedRomSlice64;

    public ContentPolicy(Set<String> bannedTileSha256, byte[] baseRomBytes) {
      this.bannedTileSha256 =
          bannedTileSha256 == null
              ? Collections.emptySet()
              : Collections.unmodifiableSet(new HashSet<>(bannedTileSha256));
      if (baseRomBytes != null && baseRomBytes.length >= 64) {
        Set<String> slices = new HashSet<>();
        for (int i = 0; i + 64 <= baseRomBytes.length; i += 64) {
          if (!isTrivialSlice(baseRomBytes, i, 64)) {
            slices.add(Hashes.sha256Hex(baseRomBytes, i, 64));
          }
        }
        this.bannedRomSlice64 = Collections.unmodifiableSet(slices);
      } else {
        this.bannedRomSlice64 = Collections.emptySet();
      }
    }

    public static ContentPolicy none() {
      return new ContentPolicy(Collections.emptySet(), null);
    }

    boolean isEnabled() {
      return !bannedTileSha256.isEmpty() || !bannedRomSlice64.isEmpty();
    }

    void checkFile(String name, byte[] data) {
      if (!isEnabled()) {
        return;
      }
      if (!bannedTileSha256.isEmpty() && (name.endsWith(".chr") || name.endsWith(".chr8"))) {
        int stride = name.endsWith(".chr8") ? 64 : 32;
        for (int i = 0; i + stride <= data.length; i += stride) {
          if (bannedTileSha256.contains(Hashes.sha256Hex(data, i, stride))) {
            throw new ModException(
                "Mod contains verbatim base-ROM tile data (R6 violation): " + name);
          }
        }
      }
      if (!bannedRomSlice64.isEmpty() && data.length >= 64) {
        for (int i = 0; i + 64 <= data.length; i++) {
          if (!isTrivialSlice(data, i, 64)
              && bannedRomSlice64.contains(Hashes.sha256Hex(data, i, 64))) {
            throw new ModException(
                "Mod contains verbatim 64-byte base-ROM slice (R6 violation): " + name);
          }
        }
      }
    }

    private static boolean isTrivialSlice(byte[] data, int off, int len) {
      byte first = data[off];
      for (int i = 1; i < len; i++) {
        if (data[off + i] != first) {
          return false;
        }
      }
      return true;
    }
  }

  public static ModPackage load(Path path) throws IOException {
    return load(path, ContentPolicy.none());
  }

  public static ModPackage load(Path path, ContentPolicy policy) throws IOException {
    Objects.requireNonNull(path, "path");
    if (Files.isSymbolicLink(path)) {
      throw new ModException("Mod path must not be a symbolic link: " + path);
    }
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
      return loadDirectory(path, policy);
    }
    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      return loadZip(path, policy);
    }
    throw new IOException("Mod path does not exist: " + path);
  }

  public static ModPackage loadZip(Path zipPath, ContentPolicy policy) throws IOException {
    Objects.requireNonNull(zipPath, "zipPath");
    ContentPolicy pol = policy != null ? policy : ContentPolicy.none();
    if (Files.isSymbolicLink(zipPath)) {
      throw new ModException("Mod ZIP must not be a symbolic link: " + zipPath);
    }

    Map<String, byte[]> files = new LinkedHashMap<>();
    int entryCount = 0;
    long totalUncompressed = 0;
    byte[] buf = new byte[16 * 1024];

    try (InputStream rawIn = Files.newInputStream(zipPath);
        ZipInputStream zis = new ZipInputStream(rawIn)) {
      ZipEntry entry;
      while ((entry = zis.getNextEntry()) != null) {
        entryCount++;
        if (entryCount > MAX_ENTRIES) {
          throw new ModException("Mod ZIP exceeds maximum entry count (" + MAX_ENTRIES + ")");
        }
        String name = entry.getName();
        if (entry.isDirectory()) {
          validateDirectoryName(name);
          long dirBytes = 0;
          int dn;
          while ((dn = zis.read(buf)) != -1) {
            dirBytes += dn;
            if (dirBytes > 4096) {
              throw new ModException("Oversized directory entry in mod ZIP: " + name);
            }
          }
          zis.closeEntry();
          continue;
        }
        validateRelativeFileName(name);
        checkExtension(name);
        if (files.containsKey(name)) {
          throw new ModException("Duplicate entry in mod ZIP: " + name);
        }
        boolean isManifest = MOD_MANIFEST_NAME.equals(name);
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        long entryBytes = 0;
        int n;
        while ((n = zis.read(buf)) != -1) {
          entryBytes += n;
          totalUncompressed += n;
          if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED) {
            throw new ModException("Mod ZIP exceeds maximum uncompressed budget");
          }
          if (isManifest && entryBytes > MAX_MOD_JSON_BYTES) {
            throw new ModException("mod.json exceeds maximum size (" + MAX_MOD_JSON_BYTES + " B)");
          }
          out.write(buf, 0, n);
        }
        zis.closeEntry();

        long compSize = entry.getCompressedSize();
        if (compSize > 0
            && entryBytes > 4096
            && ((double) entryBytes / compSize) > MAX_COMPRESSION_RATIO) {
          throw new ModException("Suspicious compression ratio (>100:1) on entry: " + name);
        }
        byte[] data = out.toByteArray();
        checkBinaryMagic(name, data);
        pol.checkFile(name, data);
        files.put(name, data);
      }
    }

    return buildPackage(files);
  }

  public static ModPackage loadDirectory(Path dirPath, ContentPolicy policy) throws IOException {
    Objects.requireNonNull(dirPath, "dirPath");
    ContentPolicy pol = policy != null ? policy : ContentPolicy.none();
    if (Files.isSymbolicLink(dirPath)) {
      throw new ModException("Mod directory must not be a symbolic link: " + dirPath);
    }
    Path normRoot = dirPath.toAbsolutePath().normalize();
    Map<String, byte[]> files = new LinkedHashMap<>();
    int[] count = new int[1];
    long[] total = new long[1];
    walkDir(normRoot, normRoot, count, total, files, pol);
    return buildPackage(files);
  }

  private static void walkDir(
      Path root,
      Path current,
      int[] count,
      long[] total,
      Map<String, byte[]> files,
      ContentPolicy policy)
      throws IOException {
    List<Path> children = new ArrayList<>();
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(current)) {
      for (Path p : ds) {
        children.add(p);
      }
    }
    Collections.sort(children);
    for (Path p : children) {
      if (Files.isSymbolicLink(p)) {
        throw new ModException("Symbolic links are forbidden inside mod: " + p.getFileName());
      }
      Path norm = p.toAbsolutePath().normalize();
      if (!norm.startsWith(root)) {
        throw new ModException("Mod entry escapes root: " + p);
      }
      if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
        walkDir(root, norm, count, total, files, policy);
      } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
        count[0]++;
        if (count[0] > MAX_ENTRIES) {
          throw new ModException("Mod exceeds maximum entry count (" + MAX_ENTRIES + ")");
        }
        String rel = root.relativize(norm).toString().replace('\\', '/');
        validateRelativeFileName(rel);
        checkExtension(rel);
        long sz = Files.size(norm);
        total[0] += sz;
        if (total[0] > MAX_TOTAL_UNCOMPRESSED) {
          throw new ModException("Mod exceeds maximum uncompressed budget");
        }
        if (MOD_MANIFEST_NAME.equals(rel) && sz > MAX_MOD_JSON_BYTES) {
          throw new ModException("mod.json exceeds maximum size (" + MAX_MOD_JSON_BYTES + " B)");
        }
        byte[] data = Files.readAllBytes(norm);
        checkBinaryMagic(rel, data);
        policy.checkFile(rel, data);
        files.put(rel, data);
      }
    }
  }

  private static ModPackage buildPackage(Map<String, byte[]> files) {
    byte[] manifestBytes = files.get(MOD_MANIFEST_NAME);
    if (manifestBytes == null) {
      throw new ModException("Missing required " + MOD_MANIFEST_NAME);
    }
    ModManifest manifest;
    try {
      manifest = ModManifestJson.fromJson(JsonParser.parseObject(manifestBytes));
    } catch (RuntimeException e) {
      throw new ModException("Invalid mod.json: " + e.getMessage(), e);
    }
    for (ModManifest.PatchEntry p : manifest.patches()) {
      validateRelativeFileName(p.target());
      validateRelativeFileName(p.file());
      if (!files.containsKey(p.file())) {
        throw new ModException(
            "mod.json patch references missing file inside mod: " + p.file());
      }
    }
    for (ModManifest.AddedAtom a : manifest.addAtoms()) {
      validateRelativeFileName(a.contentRef());
      if (a.file() != null) {
        validateRelativeFileName(a.file());
        if (!files.containsKey(a.file())) {
          throw new ModException(
              "mod.json add_atoms entry '"
                  + a.id()
                  + "' references missing file inside mod: "
                  + a.file());
        }
      }
    }
    return new ModPackage(manifest, files);
  }

  private static void validateDirectoryName(String name) {
    String trimmed = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
    if (!trimmed.isEmpty()) {
      validateRelativeFileName(trimmed);
    }
  }

  static void validateRelativeFileName(String name) {
    if (name == null
        || name.isEmpty()
        || name.startsWith("/")
        || name.endsWith("/")
        || name.indexOf('\\') >= 0
        || name.indexOf('\0') >= 0) {
      throw new ModException("Unsafe relative path in mod: " + name);
    }
    for (String seg : name.split("/", -1)) {
      if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
        throw new ModException("Unsafe path segment in mod: " + name);
      }
    }
  }

  private static void checkExtension(String name) {
    int dot = name.lastIndexOf('.');
    if (dot >= 0 && dot + 1 < name.length()) {
      String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
      if (BANNED_EXTENSIONS.contains(ext)) {
        throw new ModException("Forbidden file extension in mod: " + name);
      }
    }
  }

  private static void checkBinaryMagic(String name, byte[] data) {
    if (data.length >= 4) {
      int b0 = data[0] & 0xFF;
      int b1 = data[1] & 0xFF;
      int b2 = data[2] & 0xFF;
      int b3 = data[3] & 0xFF;
      if ((b0 == 0x7F && b1 == 'E' && b2 == 'L' && b3 == 'F')
          || (b0 == 'd' && b1 == 'e' && b2 == 'x' && b3 == '\n')
          || (b0 == 'P' && b1 == 'K' && b2 == 0x03 && b3 == 0x04)
          || (b0 == 0xCA && b1 == 0xFE && b2 == 0xBA && b3 == 0xBE)) {
        throw new ModException("Forbidden executable/archive binary magic in mod: " + name);
      }
    }
    if (data.length >= 2 && data[0] == 'M' && data[1] == 'Z' && !name.endsWith(".kasm")
        && !name.endsWith(".json") && !name.endsWith(".txt") && !name.endsWith(".md")) {
      throw new ModException("Forbidden PE/MZ magic in mod: " + name);
    }
  }
}
