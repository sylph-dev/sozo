package sozo.kintsugi.lift;

import java.io.IOException;
import java.util.Objects;
import sozo.kintsugi.ir.Atom;
import sozo.kintsugi.ir.CrossingPolicy;
import sozo.kintsugi.ir.Hashes;
import sozo.kintsugi.ir.ProjectPaths;
import sozo.kintsugi.ir.Relocatability;
import sozo.kintsugi.ir.Span;
import sozo.kintsugi.profile.LiftContext;
import sozo.kintsugi.profile.PackContext;
import sozo.kintsugi.profile.RegionCodec;
import sozo.kintsugi.profile.RegionDef;

/**
 * Default 1-to-1 codec emitting raw untouched bytes under {@code opaque/<atom_id>.bin} (never
 * duplicated in {@code .kintsugi/raw.pack}).
 */
public final class OpaqueRegionCodec implements RegionCodec {
  public static final String ID = "opaque";
  public static final OpaqueRegionCodec INSTANCE = new OpaqueRegionCodec();

  private OpaqueRegionCodec() {}

  @Override
  public String id() {
    return ID;
  }

  @Override
  public boolean isInjective() {
    return true;
  }

  @Override
  public boolean rawIsContentFile() {
    return true;
  }

  @Override
  public void lift(RegionDef region, LiftContext ctx) throws IOException {
    byte[] raw = ctx.sliceRom(region.offset(), region.length());
    String relPath = ProjectPaths.OPAQUE_DIR + "/" + region.id() + ".bin";
    String sha = Hashes.sha256Hex(raw);
    ctx.writeFile(relPath, raw);
    Atom atom =
        Atom.builder(region.id(), region.kind())
            .contentRef(relPath)
            .codec(ID)
            .singleSpan(Span.of(region.offset(), region.length(), region.busView()))
            .origRawSha256(sha)
            .origDecodedSha256(sha)
            .rawBlobRef(null)
            .pinned(region.pinned())
            .relocatable(Relocatability.FALSE)
            .allowedPools(region.pools())
            .alignment(1)
            .crossing(CrossingPolicy.NO_HALF_BANK)
            .sramReferenced(region.sramReferenced())
            .build();
    ctx.addAtom(atom);
  }

  @Override
  public String canonicalDecodedSha256(Atom atom, PackContext ctx) throws IOException {
    String ref = Objects.requireNonNull(atom.contentRef(), "opaque atom missing contentRef");
    return Hashes.sha256Hex(ctx.readFile(ref));
  }

  @Override
  public byte[] encode(Atom atom, PackContext ctx) throws IOException {
    String ref = Objects.requireNonNull(atom.contentRef(), "opaque atom missing contentRef");
    return ctx.readFile(ref);
  }
}
