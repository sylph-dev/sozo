package sozo.kintsugi.mod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;
import sozo.kintsugi.mod.ModManifest.AddedAtom;
import sozo.kintsugi.mod.ModManifest.ModRequirement;
import sozo.kintsugi.mod.ModManifest.PatchEntry;

/**
 * Shared deterministic mod archive writers, pointer indexing, and block-span utilities used by
 * {@link ModDiffer} and {@link ModSquasher}.
 */
public final class ModDrafter {
  public static final int ZIP_COMPRESSION_LEVEL = 6;
  public static final String DICTIONARIES_PATH = "text/dictionaries.json";
  static final String WHOLE_FILE_KEY = "*";

  private static final Set<String> BANNED_EXTENSIONS =
      Collections.unmodifiableSet(
          new HashSet<>(
              Arrays.asList("sfc", "smc", "fig", "swc", "srm", "state", "kgb", "class", "jar", "dex", "so", "dll", "exe")));

  static final Comparator<String> UTF8_ORDER =
      (a, b) -> Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));

  static final Comparator<PatchEntry> PATCH_ENTRY_ORDER =
      (a, b) -> {
        int c = UTF8_ORDER.compare(a.target(), b.target());
        return c != 0 ? c : UTF8_ORDER.compare(a.file(), b.file());
      };

  private ModDrafter() {}

  /** Output packaging format for drafted/diffed/squashed mods. */
  public enum DraftFormat {
    ZIP("zip"),
    DIR("dir");

    private final String wireName;

    DraftFormat(String wireName) {
      this.wireName = wireName;
    }

    public String wireName() {
      return wireName;
    }

    public static DraftFormat fromWireName(String name) {
      Objects.requireNonNull(name, "format");
      return switch (name.trim().toLowerCase(Locale.ROOT)) {
        case "zip" -> ZIP;
        case "dir" -> DIR;
        default -> throw new IllegalArgumentException("Unknown draft format: " + name);
      };
    }
  }

  static List<ModPackage> resolveBaseMods(
      String selfId,
      ModStack baseStack,
      List<Path> baseModPaths,
      List<ModPackage> baseMods,
      Manifest manifest,
      ModLoader.ContentPolicy policy)
      throws IOException {
    List<ModPackage> out = new ArrayList<>();
    ModLoader.ContentPolicy effPolicy = policy != null ? policy : ModLoader.ContentPolicy.none();
    if (baseStack != null) {
      baseStack.validateAgainst(manifest);
      out.addAll(baseStack.loadMods(effPolicy));
    }
    if (baseModPaths != null) {
      for (Path p : baseModPaths) {
        out.add(ModLoader.load(p, effPolicy));
      }
    }
    if (baseMods != null) {
      for (ModPackage p : baseMods) {
        if (effPolicy.isEnabled()) {
          for (String name : p.filePaths()) {
            effPolicy.checkFile(name, p.readFile(name));
          }
        }
        out.add(p);
      }
    }
    if (selfId != null) {
      for (ModPackage p : out) {
        if (selfId.equals(p.manifest().id())) {
          throw new IllegalArgumentException(
              "Mod \"" + selfId + "\" cannot stack on top of itself");
        }
      }
    }
    return out;
  }

  static List<ModRequirement> mergeAutoRequires(
      String selfId,
      List<ModRequirement> explicit,
      Set<String> autoPredIds,
      Map<String, ModPackage> baseById) {
    Map<String, ModRequirement> byId = new TreeMap<>();
    if (explicit != null) {
      for (ModRequirement r : explicit) {
        if (selfId == null || !selfId.equals(r.id())) {
          byId.put(r.id(), r);
        }
      }
    }
    if (autoPredIds != null) {
      for (String predId : autoPredIds) {
        if ((selfId != null && selfId.equals(predId)) || byId.containsKey(predId)) {
          continue;
        }
        ModPackage pred = baseById != null ? baseById.get(predId) : null;
        String minVer = pred != null ? pred.manifest().version() : null;
        byId.put(predId, new ModRequirement(predId, minVer));
      }
    }
    return byId.isEmpty()
        ? Collections.emptyList()
        : Collections.unmodifiableList(new ArrayList<>(byId.values()));
  }

  static ProjectFileOverlay openValidatedOverlay(Path liftedDir) throws IOException {
    Objects.requireNonNull(liftedDir, "liftedDir");
    Path liftedRoot = liftedDir.toAbsolutePath().normalize();
    if (Files.isSymbolicLink(liftedDir) || Files.isSymbolicLink(liftedRoot)) {
      throw new IOException("Lifted project directory must not be a symbolic link: " + liftedRoot);
    }
    if (!Files.isDirectory(liftedRoot, LinkOption.NOFOLLOW_LINKS)) {
      throw new NoSuchFileException("Lifted project directory not found: " + liftedRoot);
    }
    return new ProjectFileOverlay(liftedRoot);
  }

  static byte[] buildDeterministicZipBytes(Map<String, byte[]> files) throws IOException {
    List<String> sortedPaths = new ArrayList<>(files.keySet());
    sortedPaths.sort(UTF8_ORDER);
    ByteArrayOutputStream baos = new ByteArrayOutputStream(2048);
    long fixedMillis = fixedDosEpochMillis();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      zos.setLevel(ZIP_COMPRESSION_LEVEL);
      for (String relPath : sortedPaths) {
        byte[] data = files.get(relPath);
        ZipEntry entry = new ZipEntry(relPath);
        entry.setMethod(ZipEntry.DEFLATED);
        entry.setTime(fixedMillis);
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
      }
    }
    return baos.toByteArray();
  }

  private static long fixedDosEpochMillis() {
    GregorianCalendar cal = new GregorianCalendar(TimeZone.getDefault(), Locale.ROOT);
    cal.clear();
    cal.set(1980, Calendar.JANUARY, 1, 0, 0, 0);
    return cal.getTimeInMillis();
  }

  static void writeFileAtomic(Path absTarget, byte[] bytes) throws IOException {
    Path parent = absTarget.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path dir = parent != null ? parent : Paths.get(".");
    Path tmp = dir.resolve("." + absTarget.getFileName().toString() + ".tmp-" + UUID.randomUUID());
    boolean committed = false;
    try {
      try (FileChannel ch =
          FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        while (bb.hasRemaining()) {
          ch.write(bb);
        }
        ch.force(true);
      }
      moveReplacing(tmp, absTarget);
      committed = true;
    } finally {
      if (!committed) {
        Files.deleteIfExists(tmp);
      }
    }
  }

  static void writeDirAtomic(Path absTarget, Map<String, byte[]> files) throws IOException {
    Path parent = absTarget.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path dir = parent != null ? parent : Paths.get(".");
    String baseName = absTarget.getFileName().toString();
    Path tmpDir = dir.resolve("." + baseName + ".tmp-" + UUID.randomUUID());
    Path backupDir = null;
    boolean committed = false;
    Files.createDirectory(tmpDir);
    try {
      List<String> sortedPaths = new ArrayList<>(files.keySet());
      sortedPaths.sort(UTF8_ORDER);
      for (String relPath : sortedPaths) {
        Path dest = ProjectPaths.resolveSafe(tmpDir, relPath);
        Path destParent = dest.getParent();
        if (destParent != null) {
          Files.createDirectories(destParent);
        }
        Files.write(dest, files.get(relPath), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      }
      if (Files.exists(absTarget, LinkOption.NOFOLLOW_LINKS)) {
        backupDir = dir.resolve("." + baseName + ".bak-" + UUID.randomUUID());
        moveReplacing(absTarget, backupDir);
      }
      moveReplacing(tmpDir, absTarget);
      committed = true;
    } finally {
      if (!committed) {
        deleteTreeQuietly(tmpDir);
        if (backupDir != null
            && Files.exists(backupDir, LinkOption.NOFOLLOW_LINKS)
            && !Files.exists(absTarget, LinkOption.NOFOLLOW_LINKS)) {
          try {
            moveReplacing(backupDir, absTarget);
          } catch (IOException ignored) {
            // Preserve the original failure exception.
          }
        }
      } else if (backupDir != null) {
        deleteTreeQuietly(backupDir);
      }
    }
  }

  private static void moveReplacing(Path src, Path dst) throws IOException {
    try {
      Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void deleteTreeQuietly(Path root) {
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try {
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                throws IOException {
              Files.deleteIfExists(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                throws IOException {
              Files.deleteIfExists(dir);
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException ignored) {
      // Best-effort temp/backup cleanup.
    }
  }

  static void validateEmittedFile(String relPath, byte[] data) {
    ModLoader.validateRelativeFileName(relPath);
    int dot = relPath.lastIndexOf('.');
    if (dot >= 0 && dot + 1 < relPath.length()) {
      String ext = relPath.substring(dot + 1).toLowerCase(Locale.ROOT);
      if (BANNED_EXTENSIONS.contains(ext)) {
        throw new ModException("Forbidden file extension in drafted mod: " + relPath);
      }
    }
    if (data.length >= 4) {
      int b0 = data[0] & 0xFF;
      int b1 = data[1] & 0xFF;
      int b2 = data[2] & 0xFF;
      int b3 = data[3] & 0xFF;
      if ((b0 == 0x7F && b1 == 'E' && b2 == 'L' && b3 == 'F')
          || (b0 == 'd' && b1 == 'e' && b2 == 'x' && b3 == '\n')
          || (b0 == 'P' && b1 == 'K' && b2 == 0x03 && b3 == 0x04)
          || (b0 == 0xCA && b1 == 0xFE && b2 == 0xBA && b3 == 0xBE)) {
        throw new ModException("Forbidden binary magic in drafted mod: " + relPath);
      }
    }
  }

  static String escapePointerToken(String token) {
    return token.replace("~", "~0").replace("/", "~1");
  }

  static String unescapePointerToken(String tok) {
    if (tok.indexOf('~') < 0) {
      return tok;
    }
    StringBuilder sb = new StringBuilder(tok.length());
    for (int i = 0; i < tok.length(); i++) {
      char c = tok.charAt(i);
      if (c == '~' && i + 1 < tok.length()) {
        char n = tok.charAt(++i);
        if (n == '0') {
          sb.append('~');
          continue;
        }
        if (n == '1') {
          sb.append('/');
          continue;
        }
        sb.append('~').append(n);
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  static String requireTrimmedNonEmpty(String value, String name) {
    Objects.requireNonNull(value, name);
    String trimmed = value.trim();
    if (trimmed.isEmpty() || trimmed.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid " + name + ": \"" + value + "\"");
    }
    return trimmed;
  }

  static List<String> copyStrings(List<String> in) {
    if (in == null || in.isEmpty()) {
      return Collections.emptyList();
    }
    List<String> out = new ArrayList<>(in.size());
    for (String s : in) {
      out.add(Objects.requireNonNull(s, "string element"));
    }
    return Collections.unmodifiableList(out);
  }

  static void putNullableString(JsonObject.Builder b, String key, String value) {
    if (value == null) {
      b.putNull(key);
    } else {
      b.put(key, value);
    }
  }

  static final class WriterIndex {
    private static final WriterIndex EMPTY =
        new WriterIndex(Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());

    private final Map<String, Map<String, Set<String>>> targetWriters;
    private final Map<String, String> addedAtomOwner;
    private final Map<String, String> addedSymbolOwner;

    private WriterIndex(
        Map<String, Map<String, Set<String>>> targetWriters,
        Map<String, String> addedAtomOwner,
        Map<String, String> addedSymbolOwner) {
      this.targetWriters = targetWriters;
      this.addedAtomOwner = addedAtomOwner;
      this.addedSymbolOwner = addedSymbolOwner;
    }

    static WriterIndex empty() {
      return EMPTY;
    }

    boolean isEmpty() {
      return targetWriters.isEmpty() && addedAtomOwner.isEmpty() && addedSymbolOwner.isEmpty();
    }

    static WriterIndex collect(List<ModPackage> orderedMods) {
      if (orderedMods == null || orderedMods.isEmpty()) {
        return EMPTY;
      }
      Map<String, Map<String, Set<String>>> writers = new LinkedHashMap<>();
      Map<String, String> atomOwner = new HashMap<>();
      Map<String, String> symbolOwner = new HashMap<>();

      for (ModPackage mod : orderedMods) {
        String modId = mod.manifest().id();
        for (PatchEntry entry : mod.manifest().patches()) {
          Set<String> touched = touchedKeysForPatch(mod, entry);
          Map<String, Set<String>> byKey =
              writers.computeIfAbsent(entry.target(), k -> new LinkedHashMap<>());
          for (String k : touched) {
            byKey.computeIfAbsent(k, x -> new TreeSet<>()).add(modId);
          }
        }
        for (AddedAtom a : mod.manifest().addAtoms()) {
          atomOwner.put(a.id(), modId);
          for (Symbol s : a.effectiveSymbols()) {
            symbolOwner.put(s.id(), modId);
          }
          if (a.file() != null) {
            writers
                .computeIfAbsent(a.contentRef(), k -> new LinkedHashMap<>())
                .computeIfAbsent(WHOLE_FILE_KEY, x -> new TreeSet<>())
                .add(modId);
          }
        }
      }
      return new WriterIndex(writers, atomOwner, symbolOwner);
    }

    void collectTextLinePredecessors(String catalogPath, String lineId, Set<String> outModIds) {
      Map<String, Set<String>> byKey = targetWriters.get(catalogPath);
      if (byKey == null || byKey.isEmpty()) {
        return;
      }
      String linePtr = "/strings/" + escapePointerToken(lineId);
      for (Map.Entry<String, Set<String>> e : byKey.entrySet()) {
        if (keysOverlap(e.getKey(), linePtr)) {
          outModIds.addAll(e.getValue());
        }
      }
    }

    void collectOverlappingWriters(
        String targetPath, Set<String> newKeys, Set<String> outModIds) {
      Map<String, Set<String>> byKey = targetWriters.get(targetPath);
      if (byKey == null || byKey.isEmpty()) {
        return;
      }
      for (String nk : newKeys) {
        for (Map.Entry<String, Set<String>> e : byKey.entrySet()) {
          if (keysOverlap(e.getKey(), nk)) {
            outModIds.addAll(e.getValue());
          }
        }
      }
    }

    String ownerOfSymbol(String symbolId) {
      return addedSymbolOwner.get(symbolId);
    }

    String ownerOfAtom(String atomId) {
      return addedAtomOwner.get(atomId);
    }

    static boolean keysOverlap(String a, String b) {
      if (WHOLE_FILE_KEY.equals(a) || WHOLE_FILE_KEY.equals(b) || a.equals(b)) {
        return true;
      }
      if (a.isEmpty() || b.isEmpty()) {
        return true;
      }
      return a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    private static Set<String> touchedKeysForPatch(ModPackage mod, PatchEntry entry) {
      byte[] bytes = mod.readFile(entry.file());
      return switch (entry.kind()) {
        case REPLACE_FILE -> Collections.singleton(WHOLE_FILE_KEY);
        case JSON_MERGE -> {
          Set<String> out = new LinkedHashSet<>();
          collectMergePointers(JsonParser.parse(bytes), "", out);
          yield out;
        }
        case JSON_PATCH -> {
          Set<String> out = new LinkedHashSet<>();
          JsonArray ops = JsonParser.parse(bytes).asArray();
          for (int i = 0; i < ops.size(); i++) {
            JsonObject opObj = ops.get(i).asObject();
            String path = opObj.getString("path");
            if (!"test".equals(opObj.getString("op"))) {
              out.add(path);
            }
            if ("move".equals(opObj.getString("op"))) {
              out.add(opObj.getString("from"));
            }
          }
          yield out;
        }
        case RECORD_PATCH -> {
          Set<String> out = new LinkedHashSet<>();
          JsonObject rp = JsonParser.parseObject(bytes);
          if (rp.containsKey("entries")) {
            JsonObject entries = rp.getObject("entries");
            for (Map.Entry<String, JsonValue> e : entries.entries()) {
              String base = "/" + escapePointerToken(e.getKey());
              for (String f : e.getValue().asObject().keys()) {
                out.add(base + "/" + escapePointerToken(f));
              }
            }
          } else if (rp.containsKey("patch") && rp.containsKey("set")) {
            String base = "/" + escapePointerToken(rp.getString("patch"));
            for (String f : rp.getObject("set").keys()) {
              out.add(base + "/" + escapePointerToken(f));
            }
          }
          yield out;
        }
        case KASM_OVERRIDE -> {
          Set<String> out = new LinkedHashSet<>();
          List<KasmBlockSpan> blocks = scanKasmBlocks(new String(bytes, StandardCharsets.UTF_8));
          for (KasmBlockSpan b : blocks) {
            out.add("kasm:" + b.symbol());
          }
          yield out;
        }
      };
    }

    private static void collectMergePointers(JsonValue patch, String ptr, Set<String> out) {
      if (!(patch instanceof JsonObject obj)) {
        out.add(ptr);
        return;
      }
      for (Map.Entry<String, JsonValue> e : obj.entries()) {
        String childPtr = ptr + "/" + escapePointerToken(e.getKey());
        if (e.getValue() instanceof JsonNull) {
          out.add(childPtr);
        } else {
          collectMergePointers(e.getValue(), childPtr, out);
        }
      }
    }
  }

  static String mergeKasmBlocksText(String baseText, String patchText) {
    List<KasmBlockSpan> patchBlocks = scanKasmBlocks(patchText);
    Map<String, KasmBlockSpan> patchBySym = new LinkedHashMap<>();
    for (KasmBlockSpan b : patchBlocks) {
      patchBySym.put(b.symbol(), b);
    }
    List<KasmBlockSpan> baseBlocks = scanKasmBlocks(baseText);
    StringBuilder out = new StringBuilder(baseText.length() + patchText.length());
    Set<String> replaced = new LinkedHashSet<>();
    int cursor = 0;
    for (KasmBlockSpan bb : baseBlocks) {
      KasmBlockSpan replacement = patchBySym.get(bb.symbol());
      if (replacement != null) {
        out.append(baseText, cursor, bb.start());
        out.append(replacement.text());
        cursor = bb.end();
        replaced.add(bb.symbol());
      }
    }
    out.append(baseText, cursor, baseText.length());
    for (KasmBlockSpan pb : patchBlocks) {
      if (!replaced.contains(pb.symbol())) {
        if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
          out.append('\n');
        }
        out.append('\n').append(pb.text()).append('\n');
      }
    }
    return out.toString();
  }

  /** Named top-level script block span inside a structured assembly file. */
  record KasmBlockSpan(String symbol, int start, int end, String text) {}

  static List<KasmBlockSpan> scanKasmBlocks(String text) {
    List<KasmBlockSpan> blocks = new ArrayList<>();
    int n = text.length();
    int i = 0;
    while (i < n) {
      int lineStart = i;
      int lineEnd = text.indexOf('\n', i);
      if (lineEnd < 0) {
        lineEnd = n;
      }
      String line = text.substring(lineStart, lineEnd);
      String trimmed = stripKasmLineComment(line).trim();
      String symbol = parseKasmHeaderSymbol(trimmed);
      if (symbol != null) {
        int bracePos = findKasmOpenBrace(text, lineStart, lineEnd);
        if (bracePos < 0) {
          throw new ModException("script block missing opening '{': " + symbol);
        }
        int closePos = findKasmMatchingBrace(text, bracePos);
        if (closePos < 0) {
          throw new ModException("script block missing closing '}': " + symbol);
        }
        blocks.add(
            new KasmBlockSpan(
                symbol, lineStart, closePos + 1, text.substring(lineStart, closePos + 1)));
        i = closePos + 1;
        while (i < n
            && (text.charAt(i) == ' ' || text.charAt(i) == '\t' || text.charAt(i) == '\r')) {
          i++;
        }
        if (i < n && text.charAt(i) == '\n') {
          i++;
        }
      } else {
        i = lineEnd < n ? lineEnd + 1 : n;
      }
    }
    return blocks;
  }

  private static String parseKasmHeaderSymbol(String trimmed) {
    if (trimmed.isEmpty() || !trimmed.endsWith("{")) {
      return null;
    }
    int sp = 0;
    while (sp < trimmed.length() && trimmed.charAt(sp) != ' ' && trimmed.charAt(sp) != '\t') {
      sp++;
    }
    if (sp == 0 || sp >= trimmed.length()) {
      return null;
    }
    String kw = trimmed.substring(0, sp);
    if (!("entity".equals(kw)
        || "aux".equals(kw)
        || "proc".equals(kw)
        || "data".equals(kw)
        || "raw".equals(kw))) {
      return null;
    }
    String rest = trimmed.substring(sp + 1).trim();
    int end = 0;
    while (end < rest.length()) {
      char c = rest.charAt(end);
      if (c == ' ' || c == '\t' || c == '{') {
        break;
      }
      end++;
    }
    return end > 0 ? rest.substring(0, end) : null;
  }

  private static String stripKasmLineComment(String line) {
    boolean inStr = false;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == '"' && (i == 0 || line.charAt(i - 1) != '\\')) {
        inStr = !inStr;
      } else if (c == ';' && !inStr) {
        return line.substring(0, i);
      }
    }
    return line;
  }

  private static int findKasmOpenBrace(String text, int start, int end) {
    boolean inStr = false;
    for (int i = start; i < end; i++) {
      char c = text.charAt(i);
      if (c == '"' && (i == start || text.charAt(i - 1) != '\\')) {
        inStr = !inStr;
      } else if (!inStr && c == ';') {
        return -1;
      } else if (!inStr && c == '{') {
        return i;
      }
    }
    return -1;
  }

  private static int findKasmMatchingBrace(String text, int openPos) {
    int depth = 0;
    boolean inStr = false;
    boolean inComment = false;
    for (int i = openPos; i < text.length(); i++) {
      char c = text.charAt(i);
      if (inComment) {
        if (c == '\n') {
          inComment = false;
        }
        continue;
      }
      if (c == '"' && (i == openPos || text.charAt(i - 1) != '\\')) {
        inStr = !inStr;
      } else if (!inStr) {
        if (c == ';') {
          inComment = true;
        } else if (c == '{') {
          depth++;
        } else if (c == '}') {
          depth--;
          if (depth == 0) {
            return i;
          }
        }
      }
    }
    return -1;
  }
}
