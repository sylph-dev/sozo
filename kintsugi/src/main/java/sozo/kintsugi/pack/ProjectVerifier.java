package sozo.kintsugi.pack;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.IrJson;
import sozo.kintsugi.ir.Manifest;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.Provenance;
import sozo.kintsugi.ir.Relocation;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.lift.InventoryHasher;
import sozo.kintsugi.profile.GameProfile;
import sozo.kintsugi.profile.RegionDef;
import sozo.kintsugi.rom.RomImage;

/** Validates a lifted project directory and optionally checks byte-exact ROM round-trip. */
public final class ProjectVerifier {
  private ProjectVerifier() {}

  public static VerifyResult verify(Path projectDir, VerifyOptions options) {
    Objects.requireNonNull(projectDir, "projectDir");
    VerifyOptions opts = options != null ? options : VerifyOptions.defaults();
    List<String> errors = new ArrayList<>();

    Path absDir = projectDir.toAbsolutePath().normalize();
    if (!Files.isDirectory(absDir) || Files.isSymbolicLink(absDir)) {
      errors.add("Project directory does not exist (or is a symlink): " + absDir);
      return VerifyResult.failure(errors);
    }

    Manifest manifest;
    Provenance provenance;
    List<Symbol> symbols;
    List<Relocation> relocations;
    try {
      manifest =
          IrJson.manifestFromJson(
              JsonParser.parseObject(ProjectPaths.resolveSafe(absDir, ProjectPaths.MANIFEST)));
      provenance =
          IrJson.provenanceFromJson(
              JsonParser.parseObject(ProjectPaths.resolveSafe(absDir, ProjectPaths.PROVENANCE)));
      symbols =
          IrJson.symbolsFromJson(
              JsonParser.parseObject(ProjectPaths.resolveSafe(absDir, ProjectPaths.SYMBOLS)));
      relocations =
          IrJson.relocationsFromJson(
              JsonParser.parseObject(ProjectPaths.resolveSafe(absDir, ProjectPaths.RELOCATIONS)));
    } catch (IOException | RuntimeException e) {
      errors.add("Failed to parse project metadata: " + e.getMessage());
      return VerifyResult.failure(errors);
    }

    Set<String> atomIds = new HashSet<>();
    for (Atom a : provenance.atoms()) {
      if (!atomIds.add(a.id())) {
        errors.add("Duplicate atom id: " + a.id());
      }
      if (a.contentRef() != null) {
        try {
          Path ref = ProjectPaths.resolveSafe(absDir, a.contentRef());
          if (!Files.isRegularFile(ref)) {
            errors.add("Missing content_ref for atom " + a.id() + ": " + a.contentRef());
          } else {
            ProjectPaths.checkNoSymlinkEscape(absDir, ref);
          }
        } catch (IOException | RuntimeException e) {
          errors.add("Invalid content_ref for atom " + a.id() + ": " + e.getMessage());
        }
      }
    }

    Set<String> symIds = new HashSet<>();
    for (Symbol s : symbols) {
      if (!symIds.add(s.id())) {
        errors.add("Duplicate symbol id: " + s.id());
      }
      if (!atomIds.contains(s.atomId())) {
        errors.add("Symbol " + s.id() + " references unknown atom: " + s.atomId());
      }
    }

    GameProfile profile =
        opts.explicitProfile() != null
            ? opts.explicitProfile()
            : opts.profiles().find(manifest.namespace());
    Set<String> regionIds = new HashSet<>();
    if (profile != null) {
      for (RegionDef r : profile.regions()) {
        regionIds.add(r.id());
      }
    }

    Set<String> groupIds = new HashSet<>();
    for (Group g : provenance.groups()) {
      if (!groupIds.add(g.id())) {
        errors.add("Duplicate group id: " + g.id());
      }
      for (String member : g.members()) {
        if (!atomIds.contains(member)) {
          errors.add("Group " + g.id() + " references unknown atom: " + member);
        }
      }
    }

    for (SharedBytes sb : provenance.sharedBytes()) {
      for (SharedBytes.Owner owner : sb.owners()) {
        if (!atomIds.contains(owner.atomId())) {
          errors.add(
              "shared_bytes at " + sb.fileOffset() + " references unknown atom: " + owner.atomId());
        }
      }
    }

    for (Relocation rel : relocations) {
      if (!atomIds.contains(rel.atomId())) {
        errors.add("Relocation at unknown atom: " + rel.atomId());
      }
      String target = rel.targetSymbol();
      if (target != null
          && !symIds.contains(target)
          && !atomIds.contains(target)
          && !regionIds.contains(target)) {
        errors.add(
            "Relocation at "
                + rel.atomId()
                + "+"
                + rel.siteOffset()
                + " references unknown symbol: "
                + target);
      }
    }

    String inventorySha = null;
    if (opts.strict()) {
      try {
        inventorySha = InventoryHasher.hashDirectory(absDir);
        if (!inventorySha.equals(manifest.fileInventorySha256())) {
          errors.add(
              "file_inventory_sha256 mismatch (project modified or corrupt): expected "
                  + manifest.fileInventorySha256()
                  + ", got "
                  + inventorySha);
        }
      } catch (IOException e) {
        errors.add("Failed hashing project directory: " + e.getMessage());
      }
    }

    if (!errors.isEmpty()) {
      return new VerifyResult(false, errors, inventorySha, null, false);
    }

    // Attempt full in-memory pack when --rom is supplied, --strict is set, or raw pack exists.
    boolean hasRawCache =
        manifest.rawCache() != null
            && Files.isRegularFile(ProjectPaths.resolveSafe(absDir, manifest.rawCache()));
    boolean shouldPack = opts.romPath() != null || opts.strict() || hasRawCache;
    String packedSha = null;
    boolean allClean = false;

    if (shouldPack) {
      try {
        PackOptions.Builder pb =
            PackOptions.builder()
                .baseRom(opts.romPath())
                .verify(true)
                .profiles(opts.profiles())
                .codecs(opts.codecs());
        if (opts.explicitProfile() != null) {
          pb.explicitProfile(opts.explicitProfile());
        }
        ProjectPacker.PackedImage packed = ProjectPacker.packToBytes(absDir, pb.build());
        packedSha = packed.sha256();
        allClean = packed.allClean();
        if (opts.strict() && !packed.identityMatch()) {
          errors.add(
              "Strict verify requires byte-exact identity round-trip: expected "
                  + manifest.baseRomSha256()
                  + ", got "
                  + packedSha);
        }
        if (opts.romPath() != null) {
          RomImage expectedRom = RomImage.load(opts.romPath());
          if (!packedSha.equals(expectedRom.sha256()) && packed.allClean()) {
            errors.add(
                "Packed ROM SHA-256 differs from --rom: expected "
                    + expectedRom.sha256()
                    + ", got "
                    + packedSha);
          }
        }
      } catch (IOException | RuntimeException e) {
        errors.add("Pack verification failed: " + e.getMessage());
      }
    }

    return new VerifyResult(errors.isEmpty(), errors, inventorySha, packedSha, allClean);
  }
}
