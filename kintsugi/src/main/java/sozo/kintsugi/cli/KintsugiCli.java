package sozo.kintsugi.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import sozo.kintsugi.Kintsugi;
import sozo.kintsugi.bps.BpsCodec;
import sozo.kintsugi.bps.BpsHeader;
import sozo.kintsugi.lift.LiftOptions;
import sozo.kintsugi.lift.LiftResult;
import sozo.kintsugi.lift.ProjectLifter;
import sozo.kintsugi.mod.ModStack;
import sozo.kintsugi.pack.PackOptions;
import sozo.kintsugi.pack.PackResult;
import sozo.kintsugi.pack.ProjectPacker;
import sozo.kintsugi.pack.ProjectVerifier;
import sozo.kintsugi.pack.VerifyOptions;
import sozo.kintsugi.pack.VerifyResult;
import sozo.kintsugi.pack.link.LinkOptions;
import sozo.kintsugi.plugin.KintsugiPluginLoader;
import sozo.kintsugi.profile.CodecRegistry;
import sozo.kintsugi.profile.ProfileRegistry;
import sozo.kintsugi.rom.RomHeader;
import sozo.kintsugi.rom.RomImage;
import sozo.plugin.api.SozoGamePlugin;
import sozo.plugin.api.SozoPluginRegistry;

/** Command-line entry point for Kintsugi. */
public final class KintsugiCli {
  private KintsugiCli() {}

  public static void main(String[] args) {
    int code = run(args, System.out, System.err);
    if (code != 0) {
      System.exit(code);
    }
  }

  /** Runs a CLI invocation and returns the process exit code (0 on success). */
  public static int run(String[] args, PrintStream out, PrintStream err) {
    if (args == null || args.length == 0) {
      printUsage(err);
      return 2;
    }
    String command = args[0];
    return switch (command) {
      case "info" -> runInfo(args, out, err);
      case "plugins" -> runPlugins(args, out, err);
      case "lift" -> runLift(args, out, err);
      case "pack" -> runPack(args, out, err);
      case "verify" -> runVerify(args, out, err);
      case "export-bps" -> runExportBps(args, out, err);
      case "mod" -> ModCli.run(args, out, err);
      case "help", "-h", "--help" -> {
        printUsage(out);
        yield 0;
      }
      case "version", "-v", "--version" -> {
        out.println("kintsugi " + Kintsugi.VERSION);
        yield 0;
      }
      default -> {
        err.println("Unknown command: " + command);
        printUsage(err);
        yield 2;
      }
    };
  }

  private static int runPlugins(String[] args, PrintStream out, PrintStream err) {
    Path pluginDir = null;
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      if ("--plugin-dir".equals(a)) {
        if (i + 1 >= args.length) {
          err.println("Missing argument for --plugin-dir");
          return 2;
        }
        pluginDir = Paths.get(args[++i]);
      } else {
        err.println("Usage: kintsugi plugins [--plugin-dir <dir>]");
        return 2;
      }
    }
    try (SozoPluginRegistry registry = KintsugiPluginLoader.load(pluginDir)) {
      for (SozoGamePlugin p : registry.allPlugins()) {
        List<String> caps = new ArrayList<>();
        caps.add("rom");
        if (p.mapAdapter().isPresent()) {
          caps.add("map");
        }
        if (p.spriteAdapter().isPresent()) {
          caps.add("sprite");
        }
        if (p.textAdapter().isPresent()) {
          caps.add("text");
        }
        if (p.scriptAdapter().isPresent()) {
          caps.add("script");
        }
        out.printf(
            Locale.ROOT,
            "%s\t%s\trevisions=%s\tcaps=%s%n",
            p.id(),
            p.displayName(),
            p.supportedRevisions(),
            caps);
      }
      return 0;
    } catch (IOException e) {
      err.println("Error loading plugins: " + e.getMessage());
      return 1;
    }
  }

  private static int runInfo(String[] args, PrintStream out, PrintStream err) {
    String romArg = null;
    Path pluginDir = null;
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      if ("--plugin-dir".equals(a)) {
        if (i + 1 >= args.length) {
          err.println("Missing argument for --plugin-dir");
          return 2;
        }
        pluginDir = Paths.get(args[++i]);
      } else if (a.startsWith("-") || romArg != null) {
        err.println("Usage: kintsugi info <rom> [--plugin-dir <dir>]");
        return 2;
      } else {
        romArg = a;
      }
    }
    if (romArg == null) {
      err.println("Usage: kintsugi info <rom> [--plugin-dir <dir>]");
      return 2;
    }
    Path romPath = Paths.get(romArg);
    RomImage rom;
    try {
      rom = RomImage.load(romPath);
    } catch (IOException | IllegalArgumentException e) {
      err.println("Error loading ROM: " + e.getMessage());
      return 1;
    }
    RomHeader h = rom.header();
    out.println("file: " + romPath);
    out.printf(Locale.ROOT, "size: %d bytes (%d KiB)%n", rom.sizeBytes(), rom.sizeBytes() / 1024);
    out.println(
        "copier_header: " + (rom.hadCopierHeader() ? "512 bytes (stripped)" : "none"));
    out.printf(Locale.ROOT, "header_offset: 0x%06X%n", h.headerOffset());
    out.println("title: " + h.title());
    out.println("map_mode: " + h.formattedMapMode());
    out.printf(Locale.ROOT, "cartridge_type: 0x%02X%n", h.cartridgeType());
    out.printf(
        Locale.ROOT,
        "declared_rom_size: %d bytes (code 0x%02X)%n",
        h.declaredRomSizeBytes(),
        h.romSizeCode());
    out.printf(
        Locale.ROOT,
        "declared_sram_size: %d bytes (code 0x%02X)%n",
        h.declaredSramSizeBytes(),
        h.sramSizeCode());
    out.printf(Locale.ROOT, "country: 0x%02X%n", h.countryCode());
    out.printf(Locale.ROOT, "licensee: 0x%02X%n", h.licenseeCode());
    if (h.hasExtendedHeader()) {
      out.println("maker_code: " + h.makerCode());
      out.println("game_code: " + h.gameCode());
    }
    out.printf(Locale.ROOT, "version: 0x%02X%n", h.version());
    out.printf(
        Locale.ROOT,
        "checksum: 0x%04X (complement 0x%04X, computed 0x%04X, %s)%n",
        h.checksum(),
        h.checksumComplement(),
        rom.computedChecksum(),
        rom.isChecksumValid() ? "valid" : "INVALID");
    out.printf(
        Locale.ROOT,
        "vectors: reset=$%04X cop=$%04X nmi=$%04X irq=$%04X%n",
        h.emulationResetVector(),
        h.nativeCopVector(),
        h.nativeNmiVector(),
        h.nativeIrqVector());
    out.println("sha256: " + rom.sha256());
    try (SozoPluginRegistry registry = KintsugiPluginLoader.load(pluginDir)) {
      Optional<SozoGamePlugin> detected = registry.detect(rom.copyBytes());
      detected.ifPresent(p -> out.println("plugin: " + p.id() + " (" + p.displayName() + ")"));
    } catch (IOException ignored) {
      // Non-fatal in info command.
    }
    return 0;
  }

  private static int runLift(String[] args, PrintStream out, PrintStream err) {
    String romArg = null;
    String outArg = null;
    Path pluginDir = null;
    LiftOptions.Builder opts = LiftOptions.builder();
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "-o", "--output" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for " + a);
            return 2;
          }
          outArg = args[++i];
        }
        case "--profile" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --profile");
            return 2;
          }
          opts.profileNamespace(args[++i]);
        }
        case "--plugin-dir" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --plugin-dir");
            return 2;
          }
          pluginDir = Paths.get(args[++i]);
        }
        case "--no-raw-cache" -> opts.rawCache(false);
        case "--force" -> opts.force(true);
        default -> {
          if (a.startsWith("-") || romArg != null) {
            err.println("Unexpected argument: " + a);
            err.println(
                "Usage: kintsugi lift <rom> -o <project-dir> [--profile <id>] [--plugin-dir <dir>] [--no-raw-cache] [--force]");
            return 2;
          }
          romArg = a;
        }
      }
    }
    if (romArg == null || outArg == null) {
      err.println(
          "Usage: kintsugi lift <rom> -o <project-dir> [--profile <id>] [--plugin-dir <dir>] [--no-raw-cache] [--force]");
      return 2;
    }
    try (SozoPluginRegistry pluginReg = KintsugiPluginLoader.load(pluginDir)) {
      opts.profiles(ProfileRegistry.fromPluginRegistry(pluginReg));
      opts.codecs(CodecRegistry.withPlugins(pluginReg));
      LiftResult res = ProjectLifter.lift(Paths.get(romArg), Paths.get(outArg), opts.build());
      out.println("output: " + res.outputDir());
      out.println("namespace: " + res.manifest().namespace());
      out.println("atoms: " + res.atomCount());
      out.println("files: " + res.fileCount());
      out.println("raw_cache: " + (res.wroteRawCache() ? res.manifest().rawCache() : "none"));
      out.println("file_inventory_sha256: " + res.manifest().fileInventorySha256());
      out.println("base_rom_sha256: " + res.manifest().baseRomSha256());
      return 0;
    } catch (IOException | RuntimeException e) {
      err.println("Error lifting ROM: " + e.getMessage());
      return 1;
    }
  }

  private static int runPack(String[] args, PrintStream out, PrintStream err) {
    String projectArg = null;
    String outArg = null;
    String stackArg = null;
    Path pluginDir = null;
    Long shuffleSeed = null;
    boolean padSpecified = false;
    int padMin = 0;
    int padMax = 0;
    PackOptions.Builder opts = PackOptions.builder();
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "-o", "--output" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for " + a);
            return 2;
          }
          outArg = args[++i];
        }
        case "--plugin-dir" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --plugin-dir");
            return 2;
          }
          pluginDir = Paths.get(args[++i]);
        }
        case "--base-rom" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --base-rom");
            return 2;
          }
          opts.baseRom(Paths.get(args[++i]));
        }
        case "--expand" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --expand");
            return 2;
          }
          opts.expand(args[++i]);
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
          opts.addMod(Paths.get(args[++i]));
        }
        case "--verify" -> opts.verify(true);
        case "--recompress-all" -> opts.recompressAll(true);
        case "--relax-branches" -> opts.relaxBranches(true);
        case "--break-srm-compat" -> opts.breakSrmCompat(true);
        case "--compact" -> opts.compact(true);
        case "--rats" -> opts.emitRatsTags(true);
        case "--no-sym-map" -> opts.emitSymMap(false);
        case "--shuffle-seed" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --shuffle-seed");
            return 2;
          }
          try {
            shuffleSeed = LinkOptions.parseSeed(args[++i]);
          } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println(PACK_USAGE);
            return 2;
          }
        }
        case "--pad" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --pad");
            return 2;
          }
          try {
            int[] bounds = LinkOptions.parsePadSpec(args[++i]);
            padSpecified = true;
            padMin = bounds[0];
            padMax = bounds[1];
          } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println(PACK_USAGE);
            return 2;
          }
        }
        default -> {
          if (a.startsWith("-") || projectArg != null) {
            err.println("Unexpected argument: " + a);
            err.println(PACK_USAGE);
            return 2;
          }
          projectArg = a;
        }
      }
    }
    if (projectArg == null || outArg == null) {
      err.println(PACK_USAGE);
      return 2;
    }
    if (padSpecified && shuffleSeed == null) {
      err.println("--pad requires --shuffle-seed");
      err.println(PACK_USAGE);
      return 2;
    }
    if (shuffleSeed != null) {
      opts.shuffleSeed(shuffleSeed);
      if (padSpecified) {
        opts.randomPad(padMin, padMax);
      }
    }
    try (SozoPluginRegistry pluginReg = KintsugiPluginLoader.load(pluginDir)) {
      opts.profiles(ProfileRegistry.fromPluginRegistry(pluginReg));
      opts.codecs(CodecRegistry.withPlugins(pluginReg));
      if (stackArg != null) {
        opts.modStack(ModStack.load(Paths.get(stackArg)));
      }
      PackResult res = ProjectPacker.pack(Paths.get(projectArg), Paths.get(outArg), opts.build());
      out.println("output: " + res.outputRom());
      out.printf(Locale.ROOT, "size: %d bytes%n", res.sizeBytes());
      out.printf(
          Locale.ROOT,
          "checksum: 0x%04X (%s)%n",
          res.checksum(),
          res.checksumValid() ? "valid" : "INVALID");
      out.println("identity: " + (res.identityMatch() ? "exact" : "modified"));
      out.println("sha256: " + res.sha256());
      if (res.expanded()) {
        out.println("expanded: true");
      }
      if (res.activeModsHash() != null) {
        out.println("active_mods_hash: " + res.activeModsHash());
      }
      if (res.symFile() != null) {
        out.println("sym: " + res.symFile());
      }
      if (res.mapFile() != null) {
        out.println("map: " + res.mapFile());
      }
      if (shuffleSeed != null && res.coverage() != null) {
        out.print(res.coverage().formatCoverageSection());
      }
      for (String w : res.warnings()) {
        err.println("WARNING: " + w);
      }
      return 0;
    } catch (IOException | RuntimeException e) {
      err.println("Error packing project: " + e.getMessage());
      return 1;
    }
  }

  private static final String PACK_USAGE =
      "Usage: kintsugi pack <project-dir> -o <out.sfc> [--base-rom <orig.sfc>] [--verify] "
          + "[--stack <stack.json>] [--mod <mod.zip>...] [--expand <tier>] [--recompress-all] "
          + "[--optimize-text-dicts] [--relax-branches] [--break-srm-compat] [--compact] [--rats] "
          + "[--no-sym-map] [--shuffle-seed <N> [--pad random:<MIN>-<MAX>]]";

  private static final String EXPORT_BPS_USAGE =
      "Usage: kintsugi export-bps <base.sfc> <modded.sfc> -o <mod.bps> [--metadata <text>]";

  private static int runExportBps(String[] args, PrintStream out, PrintStream err) {
    String baseArg = null;
    String moddedArg = null;
    String outArg = null;
    String metadata = "";
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "-o", "--output" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for " + a);
            return 2;
          }
          outArg = args[++i];
        }
        case "--metadata" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --metadata");
            return 2;
          }
          metadata = args[++i];
        }
        default -> {
          if (a.startsWith("-")) {
            err.println("Unexpected argument: " + a);
            err.println(EXPORT_BPS_USAGE);
            return 2;
          }
          if (baseArg == null) {
            baseArg = a;
          } else if (moddedArg == null) {
            moddedArg = a;
          } else {
            err.println("Unexpected argument: " + a);
            err.println(EXPORT_BPS_USAGE);
            return 2;
          }
        }
      }
    }
    if (baseArg == null || moddedArg == null || outArg == null) {
      err.println(EXPORT_BPS_USAGE);
      return 2;
    }
    try {
      Path outPath = Paths.get(outArg).toAbsolutePath().normalize();
      BpsHeader hdr =
          BpsCodec.exportRomPatch(Paths.get(baseArg), Paths.get(moddedArg), outPath, metadata);
      out.println("output: " + outPath);
      out.printf(Locale.ROOT, "size: %d bytes%n", Files.size(outPath));
      out.printf(
          Locale.ROOT,
          "source_size: %d bytes (crc32 0x%08X)%n",
          hdr.sourceSize(),
          hdr.sourceCrc32());
      out.printf(
          Locale.ROOT,
          "target_size: %d bytes (crc32 0x%08X)%n",
          hdr.targetSize(),
          hdr.targetCrc32());
      out.printf(Locale.ROOT, "patch_crc32: 0x%08X%n", hdr.patchCrc32());
      out.printf(
          Locale.ROOT,
          "ops: source_read=%d target_read=%d (%d B) source_copy=%d target_copy=%d%n",
          hdr.sourceReadOps(),
          hdr.targetReadOps(),
          hdr.targetReadBytes(),
          hdr.sourceCopyOps(),
          hdr.targetCopyOps());
      return 0;
    } catch (IOException | RuntimeException e) {
      err.println("Error exporting BPS patch: " + e.getMessage());
      return 1;
    }
  }

  private static int runVerify(String[] args, PrintStream out, PrintStream err) {
    String projectArg = null;
    VerifyOptions.Builder opts = VerifyOptions.builder();
    for (int i = 1; i < args.length; i++) {
      String a = args[i];
      switch (a) {
        case "--rom" -> {
          if (i + 1 >= args.length) {
            err.println("Missing argument for --rom");
            return 2;
          }
          opts.romPath(Paths.get(args[++i]));
        }
        case "--strict" -> opts.strict(true);
        default -> {
          if (a.startsWith("-") || projectArg != null) {
            err.println("Unexpected argument: " + a);
            err.println("Usage: kintsugi verify <project-dir> [--rom <orig.sfc>] [--strict]");
            return 2;
          }
          projectArg = a;
        }
      }
    }
    if (projectArg == null) {
      err.println("Usage: kintsugi verify <project-dir> [--rom <orig.sfc>] [--strict]");
      return 2;
    }
    VerifyResult res = ProjectVerifier.verify(Paths.get(projectArg), opts.build());
    if (res.inventorySha256() != null) {
      out.println("file_inventory_sha256: " + res.inventorySha256());
    }
    if (res.packedRomSha256() != null) {
      out.println("packed_rom_sha256: " + res.packedRomSha256());
    }
    if (!res.ok()) {
      for (String e : res.errors()) {
        err.println("ERROR: " + e);
      }
      return 1;
    }
    out.println("status: OK");
    return 0;
  }

  private static void printUsage(PrintStream stream) {
    stream.println("Usage: kintsugi <command> [args]");
    stream.println();
    stream.println("Commands:");
    stream.println("  info <rom>    Inspect SNES ROM header, checksum, plugin, and SHA-256");
    stream.println("  plugins       List discovered Sozo game plugins ([--plugin-dir <dir>])");
    stream.println(
        "  lift          Lift a ROM into a project directory (-o <dir> [--profile <id>] [--plugin-dir <dir>] [--no-raw-cache] [--force])");
    stream.println(
        "  pack          Pack a lifted project back into a ROM (-o <out.sfc> [--stack <json>] [--mod <zip>...] [--expand 4M] [--recompress-all] [--relax-branches] [--break-srm-compat] [--compact] [--rats] [--no-sym-map] [--shuffle-seed <N> [--pad random:<MIN>-<MAX>]] [--verify])");
    stream.println("  verify        Verify a lifted project ([--rom <orig.sfc>] [--strict])");
    stream.println(
        "  mod           Diff or squash clean-room kintsugi-mod/0 packages (diff | squash)");
    stream.println(
        "  export-bps    Emit a BPS v1 delta patch (<base.sfc> <modded.sfc> -o <mod.bps> [--metadata <text>])");
    stream.println("  version       Print Kintsugi version");
    stream.println("  help          Show this message");
  }
}
