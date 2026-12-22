package sozo.kintsugi.mod;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.Manifest;

/**
 * Validates compatibility of a set of {@link ModPackage}s against a project manifest and target
 * ({@code "rom"} or {@code "android"}), and computes a deterministic topological load order.
 */
public final class ModResolver {
  private ModResolver() {}

  /** Resolved load order plus transitive {@code load_after} precedence query. */
  public static final class ResolvedMods {
    private final List<ModPackage> ordered;
    private final Map<String, Set<String>> transitivePredecessors;
    private final String activeModsHash;

    ResolvedMods(
        List<ModPackage> ordered,
        Map<String, Set<String>> transitivePredecessors,
        String activeModsHash) {
      this.ordered = Collections.unmodifiableList(ordered);
      this.transitivePredecessors = transitivePredecessors;
      this.activeModsHash = activeModsHash;
    }

    public List<ModPackage> ordered() {
      return ordered;
    }

    /** Returns {@code true} if {@code earlierId} is explicitly (transitively) before {@code laterId}. */
    public boolean isOrderedBefore(String earlierId, String laterId) {
      if (earlierId.equals(laterId)) {
        return true;
      }
      Set<String> preds = transitivePredecessors.get(laterId);
      return preds != null && preds.contains(earlierId);
    }

    /** Deterministic SHA-256 over resolved {@code (id, version, contentSha256)} tuples. */
    public String activeModsHash() {
      return activeModsHash;
    }
  }

  public static ResolvedMods resolve(
      List<ModPackage> mods,
      Manifest projectManifest,
      String target,
      Set<String> supportedExtensions) {
    Objects.requireNonNull(mods, "mods");
    Objects.requireNonNull(projectManifest, "projectManifest");
    Objects.requireNonNull(target, "target");
    Set<String> supported =
        supportedExtensions == null ? Collections.emptySet() : supportedExtensions;

    Map<String, ModPackage> byId = new HashMap<>();
    for (ModPackage mod : mods) {
      ModManifest mm = mod.manifest();
      if (byId.put(mm.id(), mod) != null) {
        throw new ModException("Duplicate mod id: " + mm.id());
      }
      if (!mm.namespace().equals(projectManifest.namespace())) {
        throw new ModException(
            "Mod "
                + mm.id()
                + " targets namespace \""
                + mm.namespace()
                + "\", project is \""
                + projectManifest.namespace()
                + "\"");
      }
      if (!mm.baseRomSha256().equals(projectManifest.baseRomSha256())) {
        throw new ModException(
            "Mod "
                + mm.id()
                + " targets base ROM "
                + mm.baseRomSha256()
                + ", project is "
                + projectManifest.baseRomSha256());
      }
      if (!mm.supportsTarget(target)) {
        throw new ModException(
            "Mod " + mm.id() + " does not support target \"" + target + "\" (supports " + mm.targets() + ")");
      }
      for (String ext : mm.extensionsRequired()) {
        if (!supported.contains(ext)) {
          throw new ModException(
              "Mod " + mm.id() + " requires unsupported extension: " + ext);
        }
      }
    }

    for (ModPackage mod : mods) {
      ModManifest mm = mod.manifest();
      String id = mm.id();
      for (ModManifest.ModRequirement req : mm.requires()) {
        if (req.id().equals(id)) {
          throw new ModException("Mod cannot require itself: " + id);
        }
        ModPackage dep = byId.get(req.id());
        if (dep == null) {
          String floor = req.minVersion() != null ? " (>= " + req.minVersion() + ")" : "";
          throw new ModException(
              "Mod \"" + id + "\" requires missing mod \"" + req.id() + "\"" + floor);
        }
        if (req.minVersion() != null) {
          String actualVer = dep.manifest().version();
          int cmp;
          try {
            cmp = compareSemVer(actualVer, req.minVersion());
          } catch (IllegalArgumentException e) {
            throw new ModException(
                "Mod \""
                    + id
                    + "\" requires \""
                    + req.id()
                    + "\" >= "
                    + req.minVersion()
                    + ", but installed version \""
                    + actualVer
                    + "\" is not a valid semantic version",
                e);
          }
          if (cmp < 0) {
            throw new ModException(
                "Mod \""
                    + id
                    + "\" requires \""
                    + req.id()
                    + "\" >= "
                    + req.minVersion()
                    + ", found \""
                    + actualVer
                    + "\"");
          }
        }
      }
    }

    Map<String, Integer> inDegree = new HashMap<>();
    Map<String, List<String>> outgoing = new HashMap<>();
    Map<String, Set<String>> directPreds = new HashMap<>();
    for (String id : byId.keySet()) {
      inDegree.put(id, 0);
      outgoing.put(id, new ArrayList<>());
      directPreds.put(id, new HashSet<>());
    }
    for (ModPackage mod : mods) {
      String id = mod.manifest().id();
      for (String after : mod.manifest().loadAfter()) {
        if (after.equals(id)) {
          throw new ModException("Mod cannot declare load_after on itself: " + id);
        }
        if (byId.containsKey(after) && directPreds.get(id).add(after)) {
          outgoing.get(after).add(id);
          inDegree.put(id, inDegree.get(id) + 1);
        }
      }
      for (ModManifest.ModRequirement req : mod.manifest().requires()) {
        String depId = req.id();
        if (directPreds.get(id).add(depId)) {
          outgoing.get(depId).add(id);
          inDegree.put(id, inDegree.get(id) + 1);
        }
      }
    }

    PriorityQueue<String> ready = new PriorityQueue<>();
    for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
      if (e.getValue() == 0) {
        ready.add(e.getKey());
      }
    }

    List<ModPackage> ordered = new ArrayList<>(mods.size());
    while (!ready.isEmpty()) {
      String id = ready.poll();
      ordered.add(byId.get(id));
      for (String next : outgoing.get(id)) {
        int d = inDegree.get(next) - 1;
        inDegree.put(next, d);
        if (d == 0) {
          ready.add(next);
        }
      }
    }
    if (ordered.size() != mods.size()) {
      throw new ModException("Cycle detected in mod load_after / requires declarations");
    }

    Map<String, Set<String>> transPreds = new HashMap<>();
    for (String id : byId.keySet()) {
      Set<String> visited = new HashSet<>();
      Deque<String> q = new ArrayDeque<>(directPreds.get(id));
      while (!q.isEmpty()) {
        String p = q.poll();
        if (visited.add(p)) {
          q.addAll(directPreds.get(p));
        }
      }
      transPreds.put(id, Collections.unmodifiableSet(visited));
    }

    MessageDigest md = Hashes.newSha256();
    for (ModPackage mod : ordered) {
      updateLenPrefixed(md, mod.manifest().id());
      updateLenPrefixed(md, mod.manifest().version());
      updateLenPrefixed(md, mod.contentSha256());
    }
    return new ResolvedMods(ordered, transPreds, Hashes.toHexLower(md.digest()));
  }

  private static void updateLenPrefixed(MessageDigest md, String s) {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    md.update((byte) (b.length & 0xFF));
    md.update((byte) ((b.length >>> 8) & 0xFF));
    md.update((byte) ((b.length >>> 16) & 0xFF));
    md.update((byte) ((b.length >>> 24) & 0xFF));
    md.update(b);
  }

  /** Compares two semantic version strings (supporting {@code MAJOR[.MINOR[.PATCH]][-PRE][+BUILD]}). */
  public static int compareSemVer(String a, String b) {
    return parseSemVer(a).compareTo(parseSemVer(b));
  }

  static SemVer parseSemVer(String raw) {
    Objects.requireNonNull(raw, "version");
    if (raw.isEmpty() || !raw.equals(raw.trim())) {
      throw new IllegalArgumentException("Invalid semantic version: \"" + raw + "\"");
    }
    int plus = raw.indexOf('+');
    String withoutBuild;
    if (plus >= 0) {
      String build = raw.substring(plus + 1);
      if (build.isEmpty()) {
        throw new IllegalArgumentException("Empty build metadata in version: \"" + raw + "\"");
      }
      validateBuildIdentifiers(build, raw);
      withoutBuild = raw.substring(0, plus);
    } else {
      withoutBuild = raw;
    }
    int dash = withoutBuild.indexOf('-');
    String coreStr;
    List<String> pre;
    if (dash >= 0) {
      coreStr = withoutBuild.substring(0, dash);
      String preStr = withoutBuild.substring(dash + 1);
      if (preStr.isEmpty()) {
        throw new IllegalArgumentException("Empty pre-release suffix in version: \"" + raw + "\"");
      }
      pre = parsePrerelease(preStr, raw);
    } else {
      coreStr = withoutBuild;
      pre = Collections.emptyList();
    }
    String[] parts = coreStr.split("\\.", -1);
    if (parts.length < 1 || parts.length > 3) {
      throw new IllegalArgumentException("Invalid version core \"" + coreStr + "\" in \"" + raw + "\"");
    }
    long major = parseNonNegInt(parts[0], raw);
    long minor = parts.length >= 2 ? parseNonNegInt(parts[1], raw) : 0L;
    long patch = parts.length == 3 ? parseNonNegInt(parts[2], raw) : 0L;
    return new SemVer(major, minor, patch, pre);
  }

  private static long parseNonNegInt(String tok, String raw) {
    if (tok.isEmpty()) {
      throw new IllegalArgumentException("Empty numeric segment in version: \"" + raw + "\"");
    }
    for (int i = 0; i < tok.length(); i++) {
      char c = tok.charAt(i);
      if (c < '0' || c > '9') {
        throw new IllegalArgumentException("Invalid numeric segment \"" + tok + "\" in \"" + raw + "\"");
      }
    }
    if (tok.length() > 1 && tok.charAt(0) == '0') {
      throw new IllegalArgumentException("Leading zero in numeric segment \"" + tok + "\" of \"" + raw + "\"");
    }
    try {
      return Long.parseLong(tok);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Numeric segment overflow in \"" + raw + "\"", e);
    }
  }

  private static List<String> parsePrerelease(String preStr, String raw) {
    String[] ids = preStr.split("\\.", -1);
    List<String> out = new ArrayList<>(ids.length);
    for (String id : ids) {
      if (id.isEmpty()) {
        throw new IllegalArgumentException("Empty pre-release identifier in \"" + raw + "\"");
      }
      for (int i = 0; i < id.length(); i++) {
        if (!isIdentChar(id.charAt(i))) {
          throw new IllegalArgumentException(
              "Invalid pre-release character in \"" + id + "\" of \"" + raw + "\"");
        }
      }
      if (isAllDigits(id) && id.length() > 1 && id.charAt(0) == '0') {
        throw new IllegalArgumentException(
            "Leading zero in numeric pre-release identifier \"" + id + "\" of \"" + raw + "\"");
      }
      out.add(id);
    }
    return Collections.unmodifiableList(out);
  }

  private static void validateBuildIdentifiers(String build, String raw) {
    for (String id : build.split("\\.", -1)) {
      if (id.isEmpty()) {
        throw new IllegalArgumentException("Empty build identifier in \"" + raw + "\"");
      }
      for (int i = 0; i < id.length(); i++) {
        if (!isIdentChar(id.charAt(i))) {
          throw new IllegalArgumentException(
              "Invalid build character in \"" + id + "\" of \"" + raw + "\"");
        }
      }
    }
  }

  private static boolean isIdentChar(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '-';
  }

  private static boolean isAllDigits(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return !s.isEmpty();
  }

  record SemVer(long major, long minor, long patch, List<String> prerelease)
      implements Comparable<SemVer> {
    @Override
    public int compareTo(SemVer o) {
      int c = Long.compare(major, o.major);
      if (c != 0) {
        return c;
      }
      c = Long.compare(minor, o.minor);
      if (c != 0) {
        return c;
      }
      c = Long.compare(patch, o.patch);
      if (c != 0) {
        return c;
      }
      boolean p1 = prerelease.isEmpty();
      boolean p2 = o.prerelease.isEmpty();
      if (p1 && p2) {
        return 0;
      }
      if (p1) {
        return 1;
      }
      if (p2) {
        return -1;
      }
      int min = Math.min(prerelease.size(), o.prerelease.size());
      for (int i = 0; i < min; i++) {
        String a = prerelease.get(i);
        String b = o.prerelease.get(i);
        if (a.equals(b)) {
          continue;
        }
        boolean na = isAllDigits(a);
        boolean nb = isAllDigits(b);
        if (na && nb) {
          c = Long.compare(Long.parseLong(a), Long.parseLong(b));
          if (c != 0) {
            return c;
          }
        } else if (na) {
          return -1;
        } else if (nb) {
          return 1;
        } else {
          return a.compareTo(b);
        }
      }
      return Integer.compare(prerelease.size(), o.prerelease.size());
    }
  }
}
