package sozo.kintsugi.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.mod.ModDiffer;
import sozo.kintsugi.mod.ModDiffer.DiffRequest;
import sozo.kintsugi.mod.ModDiffer.DiffResult;
import sozo.kintsugi.mod.ModDrafter.DraftFormat;
import sozo.kintsugi.mod.ModException;
import sozo.kintsugi.mod.ModLoader;
import sozo.kintsugi.mod.ModManifest;
import sozo.kintsugi.mod.ModManifest.ModRequirement;
import sozo.kintsugi.mod.ModManifest.PatchKind;
import sozo.kintsugi.mod.ModSquasher;
import sozo.kintsugi.mod.ModSquasher.SquashRequest;
import sozo.kintsugi.mod.ModSquasher.SquashResult;
import sozo.kintsugi.mod.ModStack;
import sozo.kintsugi.rom.RomImage;

/**
 * CLI handler for {@code kintsugi mod <diff|squash> ...}.
 *
 * <p>Accepts either full {@code KintsugiCli} argv ({@code args[0].equals("mod")}) or stripped argv.
 * Returns {@code 0} on success, {@code 1} on fit/validation/I/O failures, and {@code 2} on usage
 * errors.
 */
public final class ModCli {
  private static final String DEFAULT_VERSION = "0.1.0";
  private static final String DIFF_USAGE =
      "Usage: kintsugi mod diff --mod-id <id> [--version <ver>] (-o|--out <path>) "
          + "(--base|--project|--lifted <dir>) --modified <dir> [--stack <stack.json>] "
          + "[--base-mod <mod.zip>]... [--format <zip|dir>] [--patch-kind <json_merge|json_patch>] "
          + "[--target <rom|android>]... [--require <id[@minVer]>]... [--load-after <id>]... "
          + "[--ext <ext>]... [--base-rom <orig.sfc>] [--no-auto-load-after] [--no-auto-requires] "
          + "[--allow-noop] [--json]";
  private static final String SQUASH_USAGE =
      "Usage: kintsugi mod squash --mod-id <id> [--version <ver>] (-o|--out <path>) "
          + "(--project|--lifted <dir>) [--stack <stack.json>] [--mod <mod.zip>]... "
          + "[--format <zip|dir>] [--target <rom|android>]... [--base-rom <orig.sfc>] "
          + "[--allow-noop] [--json]";
  private static final String USAGE =
      "Usage:\n  "
          + DIFF_USAGE.substring("Usage: ".length())
          + "\n  "
          + SQUASH_USAGE.substring("Usage: ".length());

  private ModCli() {}

  public static int run(String[] args, PrintStream out, PrintStream err) {
    if (args == null) {
      err.println(USAGE);
      return 2;
    }
    int start = (args.length > 0 && "mod".equals(args[0])) ? 1 : 0;
    if (start >= args.length) {
      err.println(USAGE);
      return 2;
    }
    String sub = args[start];
    return switch (sub) {
      case "diff" -> runDiff(args, start + 1, out, err);
      case "squash" -> runSquash(args, start + 1, out, err);
      case "help", "-h", "--help" -> {
        out.println(USAGE);
        yield 0;
      }
      default -> {
        err.println("Unknown mod subcommand: " + sub);
        err.println(USAGE);
        yield 2;
      }
    };
  }

  private static int runDiff(String[] args, int start, PrintStream out, PrintStream err) {
    String modId = null;
    String version = DEFAULT_VERSION;
    String outArg = null;
    String baseArg = null;
    String modifiedArg = null;
    String stackArg = null;
    String baseRomArg = null;
    List<String> baseModArgs = new ArrayList<>();
    DraftFormat format = DraftFormat.ZIP;
    PatchKind patchKind = PatchKind.JSON_MERGE;
    List<String> targets = new ArrayList<>();
    List<ModRequirement> requires = new ArrayList<>();
    List<String> loadAfter = new ArrayList<>();
    List<String> extensionsRequired = new ArrayList<>();
    boolean autoLoadAfter = true;
    boolean autoRequires = true;
    boolean allowNoop = false;
    boolean jsonOut = false;

    for (int i = start; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "-h", "--help" -> {
          out.println(DIFF_USAGE);
          return 0;
        }
        case "--mod-id" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --mod-id");
            return 2;
          }
          modId = args[++i];
        }
        case "--version" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --version");
            return 2;
          }
          version = args[++i];
        }
        case "-o", "--out", "--output" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for " + a);
            return 2;
          }
          outArg = args[++i];
        }
        case "--base", "--project", "--lifted" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for " + a);
            return 2;
          }
          baseArg = args[++i];
        }
        case "--modified" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --modified");
            return 2;
          }
          modifiedArg = args[++i];
        }
        case "--stack" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --stack");
            return 2;
          }
          stackArg = args[++i];
        }
        case "--base-mod" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --base-mod");
            return 2;
          }
          baseModArgs.add(args[++i]);
        }
        case "--format" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --format");
            return 2;
          }
          format = parseFormat(args[++i], err);
          if (format == null) {
            return 2;
          }
        }
        case "--patch-kind" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --patch-kind");
            return 2;
          }
          patchKind = parsePatchKind(args[++i], err);
          if (patchKind == null) {
            return 2;
          }
        }
        case "--target" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --target");
            return 2;
          }
          String t = parseTarget(args[++i], err);
          if (t == null) {
            return 2;
          }
          targets.add(t);
        }
        case "--require" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --require");
            return 2;
          }
          ModRequirement req = parseRequirement(args[++i], err);
          if (req == null) {
            return 2;
          }
          requires.add(req);
        }
        case "--load-after" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --load-after");
            return 2;
          }
          loadAfter.add(args[++i]);
        }
        case "--ext" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --ext");
            return 2;
          }
          extensionsRequired.add(args[++i]);
        }
        case "--base-rom" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --base-rom");
            return 2;
          }
          baseRomArg = args[++i];
        }
        case "--no-auto-load-after" -> autoLoadAfter = false;
        case "--no-auto-requires" -> autoRequires = false;
        case "--allow-noop" -> allowNoop = true;
        case "--json" -> jsonOut = true;
        default -> {
          err.println("Unexpected argument: " + a);
          err.println(DIFF_USAGE);
          return 2;
        }
      }
    }

    if (modId == null
        || modId.trim().isEmpty()
        || outArg == null
        || baseArg == null
        || modifiedArg == null) {
      err.println(
          "Missing required arguments (--mod-id, -o/--out, --base/--project/--lifted, and --modified)");
      err.println(DIFF_USAGE);
      return 2;
    }

    try {
      DiffRequest.Builder req =
          DiffRequest.builder()
              .modId(modId)
              .version(version)
              .baseDir(Paths.get(baseArg))
              .modifiedDir(Paths.get(modifiedArg))
              .outPath(Paths.get(outArg))
              .format(format)
              .jsonPatchKind(patchKind)
              .autoLoadAfter(autoLoadAfter)
              .autoRequires(autoRequires)
              .allowNoop(allowNoop)
              .contentPolicy(loadContentPolicy(baseRomArg));
      if (stackArg != null) {
        req.baseStack(ModStack.load(Paths.get(stackArg)));
      }
      for (int i = 0; i < baseModArgs.size(); i++) {
        req.addBaseModPath(Paths.get(baseModArgs.get(i)));
      }
      if (!targets.isEmpty()) {
        req.targets(targets);
      }
      if (!requires.isEmpty()) {
        req.requires(requires);
      }
      if (!loadAfter.isEmpty()) {
        req.loadAfter(loadAfter);
      }
      if (!extensionsRequired.isEmpty()) {
        req.extensionsRequired(extensionsRequired);
      }

      DiffResult res = ModDiffer.diff(req.build());
      if (jsonOut) {
        out.print(JsonCanonical.format(res.toJson()));
      } else {
        out.println("ok: " + res.ok());
        out.println("mod_id: " + res.modId());
        out.println("version: " + res.version());
        out.println("out_path: " + res.outPath());
        out.println("patch_count: " + res.patchCount());
        out.println("added_atom_count: " + res.addedAtomCount());
        if (res.sha256() != null) {
          out.println("sha256: " + res.sha256());
        }
        if (res.contentSha256() != null) {
          out.println("content_sha256: " + res.contentSha256());
        }
        printWarningsAndErrors(err, res.warnings(), res.errors());
      }
      return res.ok() ? 0 : 1;
    } catch (IOException | RuntimeException e) {
      return reportFailure(out, err, jsonOut, "Error diffing mod: ", e);
    }
  }

  private static int runSquash(String[] args, int start, PrintStream out, PrintStream err) {
    String modId = null;
    String version = DEFAULT_VERSION;
    String outArg = null;
    String projectArg = null;
    String stackArg = null;
    String baseRomArg = null;
    List<String> modArgs = new ArrayList<>();
    DraftFormat format = DraftFormat.ZIP;
    List<String> targets = new ArrayList<>();
    boolean allowNoop = false;
    boolean jsonOut = false;

    for (int i = start; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "-h", "--help" -> {
          out.println(SQUASH_USAGE);
          return 0;
        }
        case "--mod-id" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --mod-id");
            return 2;
          }
          modId = args[++i];
        }
        case "--version" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --version");
            return 2;
          }
          version = args[++i];
        }
        case "-o", "--out", "--output" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for " + a);
            return 2;
          }
          outArg = args[++i];
        }
        case "--project", "--lifted" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for " + a);
            return 2;
          }
          projectArg = args[++i];
        }
        case "--stack" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --stack");
            return 2;
          }
          stackArg = args[++i];
        }
        case "--mod" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --mod");
            return 2;
          }
          modArgs.add(args[++i]);
        }
        case "--format" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --format");
            return 2;
          }
          format = parseFormat(args[++i], err);
          if (format == null) {
            return 2;
          }
        }
        case "--target" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --target");
            return 2;
          }
          String t = parseTarget(args[++i], err);
          if (t == null) {
            return 2;
          }
          targets.add(t);
        }
        case "--base-rom" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --base-rom");
            return 2;
          }
          baseRomArg = args[++i];
        }
        case "--allow-noop" -> allowNoop = true;
        case "--json" -> jsonOut = true;
        default -> {
          err.println("Unexpected argument: " + a);
          err.println(SQUASH_USAGE);
          return 2;
        }
      }
    }

    if (modId == null || modId.trim().isEmpty() || outArg == null || projectArg == null) {
      err.println("Missing required arguments (--mod-id, -o/--out, and --project/--lifted)");
      err.println(SQUASH_USAGE);
      return 2;
    }
    if (stackArg == null && modArgs.isEmpty()) {
      err.println("At least one --stack or --mod is required");
      err.println(SQUASH_USAGE);
      return 2;
    }

    try {
      SquashRequest.Builder req =
          SquashRequest.builder()
              .modId(modId)
              .version(version)
              .liftedDir(Paths.get(projectArg))
              .outPath(Paths.get(outArg))
              .format(format)
              .allowNoop(allowNoop)
              .contentPolicy(loadContentPolicy(baseRomArg));
      if (stackArg != null) {
        req.stack(ModStack.load(Paths.get(stackArg)));
      }
      for (int i = 0; i < modArgs.size(); i++) {
        req.addMod(Paths.get(modArgs.get(i)));
      }
      if (!targets.isEmpty()) {
        req.target(targets.get(0)).targets(targets);
      }

      SquashResult res = ModSquasher.squash(req.build());
      if (jsonOut) {
        out.print(JsonCanonical.format(res.toJson()));
      } else {
        out.println("ok: " + res.ok());
        out.println("mod_id: " + res.modId());
        out.println("version: " + res.version());
        out.println("out_path: " + res.outPath());
        out.println("input_mod_count: " + res.inputModCount());
        out.println("patch_count: " + res.patchCount());
        out.println("added_atom_count: " + res.addedAtomCount());
        if (res.sha256() != null) {
          out.println("sha256: " + res.sha256());
        }
        if (res.contentSha256() != null) {
          out.println("content_sha256: " + res.contentSha256());
        }
        printWarningsAndErrors(err, res.warnings(), res.errors());
      }
      return res.ok() ? 0 : 1;
    } catch (IOException | RuntimeException e) {
      return reportFailure(out, err, jsonOut, "Error squashing mods: ", e);
    }
  }

  private static DraftFormat parseFormat(String raw, PrintStream err) {
    try {
      return DraftFormat.fromWireName(raw);
    } catch (IllegalArgumentException e) {
      err.println(e.getMessage());
      return null;
    }
  }

  private static PatchKind parsePatchKind(String raw, PrintStream err) {
    PatchKind kind;
    try {
      kind = PatchKind.fromWireName(raw);
    } catch (IllegalArgumentException e) {
      err.println(e.getMessage());
      return null;
    }
    if (kind != PatchKind.JSON_MERGE && kind != PatchKind.JSON_PATCH) {
      err.println("Unsupported --patch-kind: " + raw + " (expected json_merge or json_patch)");
      return null;
    }
    return kind;
  }

  private static String parseTarget(String t, PrintStream err) {
    if (!ModManifest.TARGET_ROM.equals(t) && !ModManifest.TARGET_ANDROID.equals(t)) {
      err.println("Invalid --target: " + t + " (expected rom or android)");
      return null;
    }
    return t;
  }

  private static ModRequirement parseRequirement(String spec, PrintStream err) {
    int at = spec.indexOf('@');
    try {
      if (at < 0) {
        return new ModRequirement(spec);
      }
      if (at == 0 || at == spec.length() - 1 || spec.indexOf('@', at + 1) >= 0) {
        err.println("Invalid --require (expected id or id@minVer): " + spec);
        return null;
      }
      return new ModRequirement(spec.substring(0, at), spec.substring(at + 1));
    } catch (IllegalArgumentException | ModException e) {
      err.println("Invalid --require \"" + spec + "\": " + e.getMessage());
      return null;
    }
  }

  private static ModLoader.ContentPolicy loadContentPolicy(String baseRomArg) throws IOException {
    if (baseRomArg == null) {
      return ModLoader.ContentPolicy.none();
    }
    return new ModLoader.ContentPolicy(null, RomImage.load(Paths.get(baseRomArg)).copyBytes());
  }

  private static void printWarningsAndErrors(
      PrintStream err, List<String> warnings, List<String> errors) {
    for (int i = 0; i < warnings.size(); i++) {
      err.println("WARNING: " + warnings.get(i));
    }
    for (int i = 0; i < errors.size(); i++) {
      err.println("ERROR: " + errors.get(i));
    }
  }

  private static int reportFailure(
      PrintStream out, PrintStream err, boolean jsonOut, String prefix, Throwable e) {
    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    if (jsonOut) {
      out.print(
          JsonCanonical.format(JsonObject.builder().put("error", msg).put("ok", false).build()));
    } else {
      err.println(prefix + msg);
    }
    return 1;
  }

}
