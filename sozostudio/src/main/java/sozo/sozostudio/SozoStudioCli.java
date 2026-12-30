package sozo.sozostudio;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.json.JsonValue;
import sozo.sozostudio.SozoStudioServer.Config;

/**
 * Pure game-agnostic CLI host runner for Sozo Studio Core and game-specific studio launchers.
 */
public final class SozoStudioCli {
  static final String LOCAL_REGIONS_SCHEMA = "sozo-local-regions/1";
  static final String LOCAL_REGIONS_REL = ".sozo/local-regions.json";
  private static final int MAX_LOCAL_REGIONS_BYTES = 256 * 1024;
  private static final Set<String> LOCAL_ROOT_KEYS = Set.of("schema", "primary_region", "regions");
  private static final Set<String> LOCAL_REGION_KEYS =
      Set.of("rom", "sylph_url", "sylph_region", "project_dir");

  private static final String USAGE =
      "Usage: sozostudio --project <dir> [--game <id|auto>] [--port 9998] [--host 127.0.0.1]\n"
          + "                  [--sylph-url http://127.0.0.1:9999 | none]\n"
          + "                  [--sylph-compare-url http://127.0.0.1:9997 | none]\n"
          + "                  [--password <pwd>] [--public-origin https://host[:port]]\n"
          + "                  [--sylph-password <pwd>]\n"
          + "                  [--names <script_names.json>] [--rom <base_rom.sfc>]\n"
          + "                  [--region <id>] [--region-rom <id>=<path>]\n"
          + "                  [--region-sylph-url <id>=<url|none>]\n"
          + "                  [--region-sylph-region <id>=<sylphRegionId>]\n"
          + "                  [--region-project <id>=<dir>]\n"
          + "                  [--kintsugi <dir>]\n"
          + "                  [--plugin-classpath <entries>] [--plugin-class <fqcn>]\n"
          + "                  [--plugin-parent-packages <pkgs>] [--plugin-web-dir <dir>]\n"
          + "                  [--watch-plugin] [--watch-interval-ms <ms>]\n"
          + "\n"
          + "Options:\n"
          + "  --project <dir>                       Sozo mod project root\n"
          + "  --game <id>                           Studio plugin id or 'auto' (default: auto)\n"
          + "  --port <port>                         HTTP listen port (default: 9998; 0 for ephemeral)\n"
          + "  --host <host>                         Bind address (default: 127.0.0.1)\n"
          + "  --password <pwd>                      Incoming Studio login (prefer SOZO_STUDIO_PASSWORD)\n"
          + "  --public-origin <origin>              Approved HTTPS origin; required with password off loopback\n"
          + "  --sylph-url <url>                     Primary Sylph Web URL (A) for /api/sylph/* & /embed/sylph-a/* (default: http://127.0.0.1:9999; 'none' disables)\n"
          + "  --sylph-compare-url <url>             Optional Compare Sylph Web URL (B) for A/B Art-Style Comparator (/api/sylph-b/* & /embed/sylph-b/*)\n"
          + "  --sylph-password <pwd>                Password injected via X-Sylph-Password when proxying to Sylph A/B/regions\n"
          + "  --names <file>                        Optional symbol/script names JSON\n"
          + "  --rom <file>                          Optional primary base ROM path\n"
          + "  --region <id>                         Primary region slug (default: main; lowercase [a-z0-9][a-z0-9_-]{0,31})\n"
          + "  --region-rom <id>=<path>              Repeatable: bind a local BYOR ROM for region <id>\n"
          + "  --region-sylph-url <id>=<url|none>    Repeatable: bind a dedicated Sylph server URL for region <id>\n"
          + "  --region-sylph-region <id>=<sid>      Repeatable: map region <id> to Sylph region <sid> on shared --sylph-url\n"
          + "  --region-project <id>=<dir>           Repeatable: optional secondary lifted project directory for region <id>\n"
          + "  --kintsugi <dir>                      Optional override for ir/kintsugi directory\n"
          + "  --plugin-classpath <entries>          Repeatable: path-separator-delimited JAR/dir entries for isolated plugin hot-reload (or -Dsozo.pluginClasspath)\n"
          + "  --plugin-class <fqcn>                 Optional SozoStudioPlugin FQCN when hot-reloading (default: ServiceLoader discovery; or -Dsozo.pluginClass)\n"
          + "  --plugin-parent-packages <pkgs>       Repeatable: comma-separated extra parent-first package prefixes for plugin hot-reload\n"
          + "  --plugin-web-dir <dir>                Optional directory overriding /plugin/* assets live from disk (or -Dsozo.pluginWebDir)\n"
          + "  --watch-plugin                        Watch --plugin-classpath and auto-reload after changes settle (400 ms debounce)\n"
          + "  --watch-interval-ms <ms>              Plugin watcher poll interval in ms (default: 500, clamped to 100..60000)\n"
          + "  -v, --version                         Print version and exit\n"
          + "  -h, --help                            Print this help and exit\n"
          + "\n"
          + "Optional local-only region overrides (git-ignored) are read from <project>/.sozo/local-regions.json;\n"
          + "explicit CLI flags always take precedence.";

  private SozoStudioCli() {}

  private static final class MutableRegion {
    final String id;
    Path romPath;
    String sylphUrl;
    boolean sylphUrlSet;
    String sylphRegion;
    Path projectDir;

    MutableRegion(String id) {
      this.id = id;
    }

    RegionBinding toBinding() {
      return new RegionBinding(id, romPath, sylphUrl, sylphRegion, projectDir);
    }
  }

  public static void main(String[] args) {
    int code = run(args, System.out, System.err);
    if (code != 0) {
      System.exit(code);
    }
  }

  public static Config parseArgs(String[] args, PrintStream out) throws UsageException {
    return parseArgs(args, "auto", out);
  }

  public static Config parseArgs(String[] args, String defaultGameId, PrintStream out)
      throws UsageException {
    if (args == null || args.length == 0) {
      throw new UsageException("Missing required --project <dir> option.");
    }
    Path projectDir = null;
    Path kintsugiDir = null;
    Path namesPath = null;
    Path cliBaseRomPath = null;
    String host = SozoStudioServer.DEFAULT_HOST;
    int port = SozoStudioServer.DEFAULT_PORT;
    String sylphUrl = SozoStudioServer.DEFAULT_SYLPH_URL;
    String sylphCompareUrl = null;
    String password = System.getenv("SOZO_STUDIO_PASSWORD");
    String publicOrigin = null;
    String sylphPassword = null;
    String gameId = (defaultGameId == null || defaultGameId.isBlank()) ? "auto" : defaultGameId;
    String cliPrimaryRegion = null;
    Map<String, MutableRegion> cliRegions = new LinkedHashMap<>();
    List<Path> pluginClasspath = new ArrayList<>();
    boolean cliPluginClasspathSet = false;
    String propPluginClasspath = System.getProperty("sozo.pluginClasspath");
    if (propPluginClasspath != null && !propPluginClasspath.isBlank()) {
      try {
        pluginClasspath.addAll(PluginReloadConfig.parseClasspath(propPluginClasspath));
      } catch (IllegalArgumentException e) {
        throw new UsageException("Invalid sozo.pluginClasspath system property: " + e.getMessage());
      }
    }
    String pluginClass = System.getProperty("sozo.pluginClass");
    if (pluginClass != null && pluginClass.isBlank()) {
      pluginClass = null;
    }
    Path pluginWebDir = null;
    String propPluginWebDir = System.getProperty("sozo.pluginWebDir");
    if (propPluginWebDir != null && !propPluginWebDir.isBlank()) {
      try {
        pluginWebDir = Paths.get(propPluginWebDir.trim());
      } catch (IllegalArgumentException e) {
        throw new UsageException("Invalid sozo.pluginWebDir system property: " + e.getMessage());
      }
    }
    List<String> pluginParentPackages = new ArrayList<>();
    boolean watchPlugin = false;
    long watchIntervalMs = PluginReloadConfig.DEFAULT_WATCH_INTERVAL_MS;

    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--project" -> projectDir = Paths.get(nextArg(args, ++i, a));
        case "--kintsugi" -> kintsugiDir = Paths.get(nextArg(args, ++i, a));
        case "--names" -> namesPath = Paths.get(nextArg(args, ++i, a));
        case "--rom" -> cliBaseRomPath = Paths.get(nextArg(args, ++i, a));
        case "--host" -> host = nextArg(args, ++i, a);
        case "--game" -> gameId = nextArg(args, ++i, a);
        case "--port" -> {
          String raw = nextArg(args, ++i, a);
          try {
            port = Integer.parseInt(raw.trim());
          } catch (NumberFormatException e) {
            throw new UsageException("Invalid --port value: " + raw);
          }
          if (port < 0 || port > 65535) {
            throw new UsageException("--port must be in 0..65535, got: " + port);
          }
        }
        case "--sylph-url" -> sylphUrl = nextArg(args, ++i, a);
        case "--sylph-compare-url" -> sylphCompareUrl = nextArg(args, ++i, a);
        case "--password" -> password = nextArg(args, ++i, a);
        case "--public-origin" -> publicOrigin = nextArg(args, ++i, a);
        case "--sylph-password" -> sylphPassword = nextArg(args, ++i, a);
        case "--plugin-classpath" -> {
          String raw = nextArg(args, ++i, a);
          List<Path> parsed;
          try {
            parsed = PluginReloadConfig.parseClasspath(raw);
          } catch (IllegalArgumentException e) {
            throw new UsageException("Invalid --plugin-classpath value: " + e.getMessage());
          }
          if (parsed.isEmpty()) {
            throw new UsageException("--plugin-classpath requires at least one entry");
          }
          if (!cliPluginClasspathSet) {
            pluginClasspath.clear();
            cliPluginClasspathSet = true;
          }
          pluginClasspath.addAll(parsed);
        }
        case "--plugin-class" -> pluginClass = nextArg(args, ++i, a);
        case "--plugin-parent-packages" -> {
          String raw = nextArg(args, ++i, a);
          try {
            pluginParentPackages.addAll(PluginReloadConfig.parsePackageList(raw));
          } catch (IllegalArgumentException e) {
            throw new UsageException("Invalid --plugin-parent-packages value: " + e.getMessage());
          }
        }
        case "--plugin-web-dir" -> {
          String raw = nextArg(args, ++i, a).trim();
          if (raw.isEmpty()) {
            throw new UsageException("--plugin-web-dir requires a non-empty directory");
          }
          try {
            pluginWebDir = Paths.get(raw);
          } catch (IllegalArgumentException e) {
            throw new UsageException("Invalid --plugin-web-dir value: " + e.getMessage());
          }
        }
        case "--watch-plugin" -> watchPlugin = true;
        case "--watch-interval-ms" -> {
          String raw = nextArg(args, ++i, a);
          long parsed;
          try {
            parsed = Long.parseLong(raw.trim());
          } catch (NumberFormatException e) {
            throw new UsageException("Invalid --watch-interval-ms value: " + raw);
          }
          if (parsed <= 0L) {
            throw new UsageException("--watch-interval-ms must be positive, got: " + parsed);
          }
          watchIntervalMs = parsed;
        }
        case "--region" -> {
          String raw = nextArg(args, ++i, a);
          cliPrimaryRegion = validateRegionSlug(raw, a);
        }
        case "--region-rom" -> {
          String[] kv = parseKeyValue(nextArg(args, ++i, a), a);
          String id = validateRegionSlug(kv[0], a);
          if (kv[1].isBlank()) {
            throw new UsageException(a + " requires a non-empty path after '='");
          }
          cliRegions.computeIfAbsent(id, MutableRegion::new).romPath =
              Paths.get(kv[1]).toAbsolutePath().normalize();
        }
        case "--region-sylph-url" -> {
          String[] kv = parseKeyValue(nextArg(args, ++i, a), a);
          String id = validateRegionSlug(kv[0], a);
          MutableRegion mr = cliRegions.computeIfAbsent(id, MutableRegion::new);
          try {
            mr.sylphUrl = Config.normalizeHttpUrl(kv[1], a);
          } catch (IllegalArgumentException e) {
            throw new UsageException(e.getMessage());
          }
          mr.sylphUrlSet = true;
        }
        case "--region-sylph-region" -> {
          String[] kv = parseKeyValue(nextArg(args, ++i, a), a);
          String id = validateRegionSlug(kv[0], a);
          try {
            cliRegions.computeIfAbsent(id, MutableRegion::new).sylphRegion =
                RegionBinding.validateSylphRegion(kv[1].trim());
          } catch (IllegalArgumentException e) {
            throw new UsageException(a + ": " + e.getMessage());
          }
        }
        case "--region-project" -> {
          String[] kv = parseKeyValue(nextArg(args, ++i, a), a);
          String id = validateRegionSlug(kv[0], a);
          if (kv[1].isBlank()) {
            throw new UsageException(a + " requires a non-empty directory after '='");
          }
          cliRegions.computeIfAbsent(id, MutableRegion::new).projectDir =
              Paths.get(kv[1]).toAbsolutePath().normalize();
        }
        case "-h", "--help", "help" -> {
          out.println(USAGE);
          return null;
        }
        case "-v", "--version", "version" -> {
          out.println("sozostudio " + SozoStudioServer.VERSION);
          return null;
        }
        default -> throw new UsageException("Unknown option. See --help for supported flags.");
      }
    }
    if (projectDir == null) {
      throw new UsageException("Missing required --project <dir> option.");
    }
    Path normProject = projectDir.toAbsolutePath().normalize();
    if (!Files.isDirectory(normProject)) {
      throw new UsageException("Project directory does not exist: " + normProject);
    }

    LocalRegionsOverride local = loadLocalRegions(normProject);
    String primaryRegion =
        cliPrimaryRegion != null
            ? cliPrimaryRegion
            : (local.primaryRegion != null ? local.primaryRegion : RegionBinding.DEFAULT_PRIMARY);

    Map<String, MutableRegion> merged = new LinkedHashMap<>();
    for (Map.Entry<String, MutableRegion> entry : local.regions.entrySet()) {
      MutableRegion src = entry.getValue();
      MutableRegion dst = new MutableRegion(src.id);
      dst.romPath = src.romPath;
      dst.sylphUrl = src.sylphUrl;
      dst.sylphUrlSet = src.sylphUrlSet;
      dst.sylphRegion = src.sylphRegion;
      dst.projectDir = src.projectDir;
      merged.put(dst.id, dst);
    }
    for (Map.Entry<String, MutableRegion> entry : cliRegions.entrySet()) {
      MutableRegion src = entry.getValue();
      MutableRegion dst = merged.computeIfAbsent(src.id, MutableRegion::new);
      if (src.romPath != null) {
        dst.romPath = src.romPath;
      }
      if (src.sylphUrlSet) {
        dst.sylphUrl = src.sylphUrl;
        dst.sylphUrlSet = true;
      }
      if (src.sylphRegion != null) {
        dst.sylphRegion = src.sylphRegion;
      }
      if (src.projectDir != null) {
        dst.projectDir = src.projectDir;
      }
    }

    Path finalBaseRom;
    if (cliBaseRomPath != null) {
      finalBaseRom = cliBaseRomPath.toAbsolutePath().normalize();
    } else {
      MutableRegion primaryEntry = merged.get(primaryRegion);
      finalBaseRom = primaryEntry != null ? primaryEntry.romPath : null;
    }
    MutableRegion primaryMerged = merged.get(primaryRegion);
    if (primaryMerged != null && finalBaseRom != null) {
      primaryMerged.romPath = finalBaseRom;
    }

    if (watchPlugin && pluginClasspath.isEmpty()) {
      throw new UsageException("--watch-plugin requires --plugin-classpath");
    }

    Map<String, RegionBinding> finalRegions = new LinkedHashMap<>();
    try {
      for (Map.Entry<String, MutableRegion> entry : merged.entrySet()) {
        finalRegions.put(entry.getKey(), entry.getValue().toBinding());
      }
      PluginReloadConfig pluginReload =
          new PluginReloadConfig(
              pluginClasspath,
              pluginClass,
              pluginWebDir,
              watchPlugin,
              watchIntervalMs,
              pluginParentPackages);
      return new Config(
          normProject,
          kintsugiDir,
          null,
          null,
          null,
          null,
          namesPath,
          finalBaseRom,
          host,
          port,
          sylphUrl,
          gameId,
          sylphCompareUrl,
          sylphPassword,
          password,
          publicOrigin,
          primaryRegion,
          finalRegions,
          pluginReload);
    } catch (IllegalArgumentException e) {
      throw new UsageException(e.getMessage());
    }
  }

  private record LocalRegionsOverride(String primaryRegion, Map<String, MutableRegion> regions) {}

  private static LocalRegionsOverride loadLocalRegions(Path projectDir) throws UsageException {
    Path sozoDir = projectDir.resolve(".sozo");
    Path file = sozoDir.resolve("local-regions.json");
    if (Files.isSymbolicLink(sozoDir)) {
      throw new UsageException(".sozo directory must not be a symbolic link");
    }
    if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
      return new LocalRegionsOverride(null, Map.of());
    }
    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new UsageException(LOCAL_REGIONS_REL + " must be a regular file");
    }
    try {
      long size = Files.size(file);
      if (size > MAX_LOCAL_REGIONS_BYTES) {
        throw new UsageException(
            LOCAL_REGIONS_REL + " exceeds maximum size of " + MAX_LOCAL_REGIONS_BYTES + " bytes");
      }
      JsonObject root = JsonParser.parseObject(file);
      root.rejectUnknownKeys(LOCAL_ROOT_KEYS, false);
      String schema = root.getOptionalString("schema");
      if (schema != null && !LOCAL_REGIONS_SCHEMA.equals(schema)) {
        throw new UsageException("Unsupported " + LOCAL_REGIONS_REL + " schema: " + schema);
      }
      String primary = root.getOptionalString("primary_region");
      if (primary != null && !primary.isBlank()) {
        primary = RegionBinding.validateId(primary.trim());
      } else {
        primary = null;
      }
      Map<String, MutableRegion> map = new LinkedHashMap<>();
      JsonObject regs = root.getOptionalObject("regions");
      if (regs != null) {
        for (Map.Entry<String, JsonValue> entry : regs.entries()) {
          String id = RegionBinding.validateId(entry.getKey());
          if (!entry.getValue().isObject()) {
            throw new UsageException(LOCAL_REGIONS_REL + ": region '" + id + "' must be an object");
          }
          JsonObject ro = entry.getValue().asObject();
          ro.rejectUnknownKeys(LOCAL_REGION_KEYS, false);
          MutableRegion mr = new MutableRegion(id);
          String rom = ro.getOptionalString("rom");
          if (rom != null && !rom.isBlank()) {
            mr.romPath = resolveLocalPath(projectDir, rom);
          }
          if (ro.containsKey("sylph_url") && !(ro.get("sylph_url") instanceof JsonNull)) {
            mr.sylphUrl = Config.normalizeHttpUrl(ro.getString("sylph_url"), "local-regions.sylph_url");
            mr.sylphUrlSet = true;
          }
          String sr = ro.getOptionalString("sylph_region");
          if (sr != null && !sr.isBlank()) {
            mr.sylphRegion = RegionBinding.validateSylphRegion(sr.trim());
          }
          String proj = ro.getOptionalString("project_dir");
          if (proj != null && !proj.isBlank()) {
            mr.projectDir = resolveLocalPath(projectDir, proj);
          }
          map.put(id, mr);
        }
      }
      return new LocalRegionsOverride(primary, map);
    } catch (IOException | JsonException | IllegalArgumentException e) {
      throw new UsageException("Invalid " + LOCAL_REGIONS_REL + ": " + e.getMessage());
    }
  }

  private static Path resolveLocalPath(Path projectDir, String raw) {
    Path p = Paths.get(raw.trim());
    return p.isAbsolute() ? p.normalize() : projectDir.resolve(p).normalize();
  }

  private static String validateRegionSlug(String raw, String flag) throws UsageException {
    try {
      return RegionBinding.validateId(raw == null ? null : raw.trim());
    } catch (IllegalArgumentException e) {
      throw new UsageException(flag + ": " + e.getMessage());
    }
  }

  private static String[] parseKeyValue(String raw, String flag) throws UsageException {
    int eq = raw.indexOf('=');
    if (eq <= 0) {
      throw new UsageException(flag + " expects <id>=<value>");
    }
    return new String[] {raw.substring(0, eq), raw.substring(eq + 1)};
  }

  public static int run(String[] args, PrintStream out, PrintStream err) {
    return runWithDefaultGame("auto", args, out, err);
  }

  public static int runWithDefaultGame(
      String defaultGameId, String[] args, PrintStream out, PrintStream err) {
    Config cfg;
    try {
      cfg = parseArgs(args, defaultGameId, out);
    } catch (UsageException e) {
      err.println("Error: " + e.getMessage());
      err.println(USAGE);
      return 2;
    }
    if (cfg == null) {
      return 0;
    }

    CountDownLatch shutdown = new CountDownLatch(1);
    try (SozoStudioServer server = new SozoStudioServer(cfg)) {
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    server.stop();
                    shutdown.countDown();
                  },
                  "sozostudio-shutdown"));
      server.start();
      CoreStudioHost host = server.host();
      try (ReloadablePluginSlot.Lease lease = host.acquirePluginLease()) {
        out.printf(
            Locale.ROOT,
            "%s (%s) listening at %s/%n",
            lease.plugin().studioTitle(),
            SozoStudioServer.VERSION,
            server.baseUrl());
        out.println("  Project  : " + cfg.projectDir());
        out.println(
            "  Kintsugi : " + cfg.kintsugiDir() + (host.hasKintsugi() ? " (ok)" : " (missing)"));
        lease.session().printStartupSummary(out);
      }
      if (host.pluginReloadSlot().isPresent()) {
        ReloadablePluginSlot.Status st = host.pluginReloadSlot().get().status();
        out.printf(
            Locale.ROOT,
            "  HotReload: enabled (gen %d, class=%s, entries=%d, watch=%s)%n",
            st.generation(),
            st.pluginClass(),
            st.classpathEntriesCount(),
            st.watching() ? ("on/" + cfg.pluginReload().watchIntervalMs() + "ms") : "off");
      }
      if (cfg.pluginReload().isWebDirEnabled()) {
        out.println("  Web Dir  : " + cfg.pluginReload().webDir() + " (overrides /plugin/*)");
      }
      if (cfg.namesPath() != null) {
        out.println("  Names    : " + cfg.namesPath());
      }
      if (cfg.baseRomPath() != null) {
        out.println("  Base ROM : " + cfg.baseRomPath());
      }
      if (cfg.hasMultipleRegions() || !RegionBinding.DEFAULT_PRIMARY.equals(cfg.primaryRegion())) {
        StringBuilder sb = new StringBuilder();
        for (String id : cfg.regionIds()) {
          if (sb.length() > 0) {
            sb.append(", ");
          }
          sb.append(id);
          if (id.equals(cfg.primaryRegion())) {
            sb.append(" (primary)");
          }
          RegionBinding b = cfg.regionBinding(id);
          if (b != null) {
            String mode =
                cfg.hasDedicatedSylph(id)
                    ? "dedicated"
                    : (cfg.sylphUrl() != null ? "shared:" + b.sylphRegion() : "no-sylph");
            sb.append(" [rom=").append(b.romPath() != null ? "yes" : "no");
            sb.append(", sylph=").append(mode);
            if (!id.equals(cfg.primaryRegion()) && b.projectDir() != null) {
              sb.append(", project=yes");
            }
            sb.append(']');
          }
        }
        out.println("  Regions  : " + sb);
      }
      out.println(
          "  Sylph A  : "
              + (cfg.sylphUrl() != null ? cfg.sylphUrl() + " (proxy + embed ready)" : "disabled"));
      if (cfg.sylphCompareUrl() != null) {
        out.println("  Sylph B  : " + cfg.sylphCompareUrl() + " (A/B compare ready)");
      }
      if (cfg.sylphPassword() != null) {
        out.println("  Sylph Pwd: configured (injected via X-Sylph-Password)");
      }
      out.println("Press Ctrl-C to stop.");
      out.flush();
      try {
        shutdown.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return 0;
    } catch (IOException e) {
      err.println("Error: " + e.getMessage());
      return 1;
    }
  }

  private static String nextArg(String[] args, int index, String flag) throws UsageException {
    if (index >= args.length) {
      throw new UsageException("Missing value for " + flag);
    }
    return args[index];
  }

  public static final class UsageException extends Exception {
    private static final long serialVersionUID = 1L;

    public UsageException(String message) {
      super(message);
    }
  }
}
