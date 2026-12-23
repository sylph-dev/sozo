package sozo.sozostudio;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import sozo.sozostudio.SozoStudioServer.Config;

/**
 * Pure game-agnostic CLI host runner for Sozo Studio Core and game-specific studio launchers.
 */
public final class SozoStudioCli {
  private static final String USAGE =
      "Usage: sozostudio --project <dir> [--game <id|auto>] [--port 9998] [--host 127.0.0.1]\n"
          + "                  [--sylph-url http://127.0.0.1:9999 | none]\n"
          + "                  [--sylph-compare-url http://127.0.0.1:9997 | none]\n"
          + "                  [--password <pwd>] [--public-origin https://host[:port]]\n"
          + "                  [--sylph-password <pwd>]\n"
          + "                  [--names <script_names.json>] [--rom <base_rom.sfc>]\n"
          + "                  [--kintsugi <dir>]\n"
          + "\n"
          + "Options:\n"
          + "  --project <dir>            Sozo mod project root\n"
          + "  --game <id>                Studio plugin id or 'auto' (default: auto)\n"
          + "  --port <port>              HTTP listen port (default: 9998; 0 for ephemeral)\n"
          + "  --host <host>              Bind address (default: 127.0.0.1)\n"
          + "  --password <pwd>           Incoming Studio login (prefer SOZO_STUDIO_PASSWORD)\n"
          + "  --public-origin <origin>   Approved HTTPS origin; required with password off loopback\n"
          + "  --sylph-url <url>          Primary Sylph Web URL (A) for /api/sylph/* & /embed/sylph-a/* (default: http://127.0.0.1:9999; 'none' disables)\n"
          + "  --sylph-compare-url <url>  Optional Compare Sylph Web URL (B) for A/B Art-Style Comparator (/api/sylph-b/* & /embed/sylph-b/*)\n"
          + "  --sylph-password <pwd>     Password injected via X-Sylph-Password when proxying to Sylph A/B\n"
          + "  --names <file>             Optional symbol/script names JSON\n"
          + "  --rom <file>               Optional base ROM path\n"
          + "  --kintsugi <dir>           Optional override for ir/kintsugi directory\n"
          + "  -v, --version              Print version and exit\n"
          + "  -h, --help                 Print this help and exit";

  private SozoStudioCli() {}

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
    Path baseRomPath = null;
    String host = SozoStudioServer.DEFAULT_HOST;
    int port = SozoStudioServer.DEFAULT_PORT;
    String sylphUrl = SozoStudioServer.DEFAULT_SYLPH_URL;
    String sylphCompareUrl = null;
    String password = System.getenv("SOZO_STUDIO_PASSWORD");
    String publicOrigin = null;
    String sylphPassword = null;
    String gameId = (defaultGameId == null || defaultGameId.isBlank()) ? "auto" : defaultGameId;

    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--project" -> projectDir = Paths.get(nextArg(args, ++i, a));
        case "--kintsugi" -> kintsugiDir = Paths.get(nextArg(args, ++i, a));
        case "--names" -> namesPath = Paths.get(nextArg(args, ++i, a));
        case "--rom" -> baseRomPath = Paths.get(nextArg(args, ++i, a));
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
    try {
      return new Config(
          normProject,
          kintsugiDir,
          null,
          null,
          null,
          null,
          namesPath,
          baseRomPath,
          host,
          port,
          sylphUrl,
          gameId,
          sylphCompareUrl,
          sylphPassword,
          password,
          publicOrigin);
    } catch (IllegalArgumentException e) {
      throw new UsageException(e.getMessage());
    }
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
      out.printf(
          Locale.ROOT,
          "%s (%s) listening at %s/%n",
          host.studioPlugin().studioTitle(),
          SozoStudioServer.VERSION,
          server.baseUrl());
      out.println("  Project  : " + cfg.projectDir());
      out.println(
          "  Kintsugi : " + cfg.kintsugiDir() + (host.hasKintsugi() ? " (ok)" : " (missing)"));
      host.session().printStartupSummary(out);
      if (cfg.namesPath() != null) {
        out.println("  Names    : " + cfg.namesPath());
      }
      if (cfg.baseRomPath() != null) {
        out.println("  Base ROM : " + cfg.baseRomPath());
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
