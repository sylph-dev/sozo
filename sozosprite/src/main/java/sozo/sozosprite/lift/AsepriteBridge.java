package sozo.sozosprite.lift;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import sozo.kintsugi.codec.png.IndexedPng;
import sozo.sozosprite.ir.SpriteGeometry.Anchor;
import sozo.sozosprite.ir.SpriteGeometry.Footprint;
import sozo.sozosprite.ir.SpriteGeometry.Hurtbox;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.sozosprite.aseprite.AsepriteCodec;
import sozo.sozosprite.aseprite.AsepriteCodec.AseFrame;
import sozo.sozosprite.aseprite.AsepriteCodec.AsepriteDocument;
import sozo.sozosprite.aseprite.AsepriteCodec.Cel;
import sozo.sozosprite.aseprite.AsepriteCodec.Layer;
import sozo.sozosprite.aseprite.AsepriteCodec.Slice;
import sozo.sozosprite.aseprite.AsepriteCodec.SliceKey;
import sozo.sozosprite.aseprite.AsepriteCodec.Tag;
import sozo.sozosprite.ir.SpriteIr.ActorSprite;
import sozo.sozosprite.ir.SpriteIr.AnimStepRef;
import sozo.sozosprite.ir.SpriteIr.SpriteAnimation;
import sozo.sozosprite.ir.SpriteIr.SpriteFrame;
import sozo.sozosprite.ir.SpriteIr.SpritePackManifest;
import sozo.sozosprite.lift.SpriteFrameRenderer.Canvas;

/**
 * Maps an {@link ActorSprite} to/from an indexed {@link AsepriteDocument}.
 *
 * <ul>
 *   <li>Aseprite frames = concatenated animation steps (one tag per animation, tag user data
 *       {@code {"index":N}}), then every frame not used by any animation; repeats are linked cels.
 *   <li>Durations: {@code ms = round(ticks * 1000 / 60)}; exact ticks also kept in cel user data
 *       ({@code {"frame":"f012","ticks":8,"anchor":[x,xHFlip,y,yVFlip]}}).
 *   <li>Layers {@code priority_<p>} hold frames whose {@code defaultPriority == p}.
 *   <li>Slices: {@code anchor} (rect top-left = origin - (anchor.x, anchor.y), pivot at the entity
 *       origin), {@code footprint}, {@code hurtbox} (canvas-space rects), keyed per frame.
 * </ul>
 */
final class AsepriteBridge {
  static final String SLICE_ANCHOR = "anchor";
  static final String SLICE_FOOTPRINT = "footprint";
  static final String SLICE_HURTBOX = "hurtbox";
  static final String LAYER_PREFIX = "priority_";
  static final int ORPHAN_FRAME_MS = 100;

  private AsepriteBridge() {}

  static int msForTicks(int ticks) {
    long ms = Math.round(ticks * 1000.0 / 60.0);
    return (int) Math.max(1, Math.min(0xFFFF, ms));
  }

  static int ticksForMs(int ms) {
    long t = Math.round(ms * 60.0 / 1000.0);
    return (int) Math.max(1, Math.min(0x8000, t));
  }

  // ------------------------------------------------------------------ export

  static byte[] encode(ActorSprite actor, Path actorDir) throws IOException {
    return AsepriteCodec.encode(toDocument(actor, actorDir));
  }

  static AsepriteDocument toDocument(ActorSprite actor, Path actorDir) throws IOException {
    int w = actor.canvasWidth();
    int h = actor.canvasHeight();
    Map<String, byte[]> pixels = new HashMap<>();
    byte[] plte = null;
    for (SpriteFrame f : actor.frames().values()) {
      Path png = f.imagePath() == null ? null : actorDir.resolve(f.imagePath());
      if (png != null && Files.isRegularFile(png)) {
        IndexedPng.Image img = IndexedPng.decode(Files.readAllBytes(png));
        if (img.width() != w || img.height() != h) {
          throw new IllegalArgumentException(
              "frame " + f.id() + " PNG is " + img.width() + "x" + img.height() + ", canvas is " + w + "x" + h);
        }
        pixels.put(f.id(), img.indices());
        if (plte == null) {
          plte = img.paletteRgb();
        }
      } else {
        pixels.put(f.id(), new byte[w * h]);
      }
    }
    if (plte == null) {
      plte = SpriteFrameRenderer.greyPreviewPalette();
    }
    int[] rgba = new int[256];
    for (int i = 1; i < 256; i++) {
      int r = 0;
      int g = 0;
      int b = 0;
      if (i * 3 + 2 < plte.length) {
        r = plte[i * 3] & 0xFF;
        g = plte[i * 3 + 1] & 0xFF;
        b = plte[i * 3 + 2] & 0xFF;
      }
      rgba[i] = (r << 24) | (g << 16) | (b << 8) | 0xFF;
    }
    if (plte.length >= 3) {
      rgba[0] = ((plte[0] & 0xFF) << 24) | ((plte[1] & 0xFF) << 16) | ((plte[2] & 0xFF) << 8);
    }

    TreeSet<Integer> prios = new TreeSet<>();
    for (SpriteFrame f : actor.frames().values()) {
      prios.add(f.defaultPriority());
    }
    if (prios.isEmpty()) {
      prios.add(0);
    }
    List<Layer> layers = new ArrayList<>();
    Map<Integer, Integer> layerOfPrio = new HashMap<>();
    for (int p : prios) {
      layerOfPrio.put(p, layers.size());
      layers.add(Layer.normal(LAYER_PREFIX + p));
    }

    List<String> seqIds = new ArrayList<>();
    List<Integer> seqTicks = new ArrayList<>();
    List<Tag> tags = new ArrayList<>();
    for (SpriteAnimation an : actor.animations()) {
      if (an.steps().isEmpty()) {
        continue;
      }
      int from = seqIds.size();
      for (AnimStepRef s : an.steps()) {
        if (!actor.frames().containsKey(s.frameId())) {
          throw new IllegalArgumentException(
              "animation " + an.name() + " references unknown frame " + s.frameId());
        }
        seqIds.add(s.frameId());
        seqTicks.add(s.ticks());
      }
      tags.add(
          Tag.forward(an.name(), from, seqIds.size() - 1)
              .withUserData(JsonCanonical.formatCompact(JsonObject.builder().put("index", an.index()).build())));
    }
    Set<String> used = new HashSet<>(seqIds);
    for (String id : actor.frames().keySet()) {
      if (!used.contains(id)) {
        seqIds.add(id);
        seqTicks.add(null);
      }
    }

    Map<String, Integer> first = new HashMap<>();
    List<AseFrame> frames = new ArrayList<>();
    List<SliceKey> anchorKeys = new ArrayList<>();
    List<SliceKey> fpKeys = new ArrayList<>();
    List<SliceKey> hbKeys = new ArrayList<>();
    for (int i = 0; i < seqIds.size(); i++) {
      String id = seqIds.get(i);
      Integer ticks = seqTicks.get(i);
      SpriteFrame f = actor.frames().get(id);
      int layer = layerOfPrio.get(f.defaultPriority());
      Cel cel;
      Integer firstIdx = first.get(id);
      if (firstIdx == null) {
        first.put(id, i);
        cel = Cel.image(layer, 0, 0, w, h, pixels.get(id));
      } else {
        cel = Cel.linked(layer, firstIdx);
      }
      Anchor an = f.anchor();
      JsonObject.Builder ud =
          JsonObject.builder()
              .put("anchor", JsonArray.ofInts(an.x(), an.xHFlip(), an.y(), an.yVFlip()))
              .put("frame", id);
      if (ticks != null) {
        ud.put("ticks", ticks);
      }
      cel = cel.withUserData(JsonCanonical.formatCompact(ud.build()));
      frames.add(new AseFrame(ticks != null ? msForTicks(ticks) : ORPHAN_FRAME_MS, List.of(cel)));

      addKey(anchorKeys, SliceKey.pivot(i, actor.originX() - an.x(), actor.originY() - an.y(), 1, 1, an.x(), an.y()));
      Footprint fp = f.footprint();
      addKey(fpKeys, SliceKey.rect(i, actor.originX() + fp.dx(), actor.originY() + fp.dy(), fp.width(), fp.height()));
      Hurtbox hb = f.hurtbox();
      addKey(hbKeys, SliceKey.rect(i, actor.originX() + hb.dx(), actor.originY() + hb.dy(), hb.width(), hb.height()));
    }
    if (frames.isEmpty()) {
      frames.add(new AseFrame(ORPHAN_FRAME_MS, List.of()));
    }
    List<Slice> slices = new ArrayList<>();
    if (!anchorKeys.isEmpty()) {
      slices.add(new Slice(SLICE_ANCHOR, anchorKeys, null));
      slices.add(new Slice(SLICE_FOOTPRINT, fpKeys, null));
      slices.add(new Slice(SLICE_HURTBOX, hbKeys, null));
    }
    return AsepriteDocument.indexed(w, h, 0, rgba, layers, frames, tags, slices);
  }

  private static void addKey(List<SliceKey> keys, SliceKey k) {
    if (!keys.isEmpty()) {
      SliceKey p = keys.get(keys.size() - 1);
      if (p.x() == k.x() && p.y() == k.y() && p.width() == k.width() && p.height() == k.height()
          && p.hasPivot() == k.hasPivot() && p.pivotX() == k.pivotX() && p.pivotY() == k.pivotY()) {
        return;
      }
    }
    keys.add(k);
  }

  // ------------------------------------------------------------------ import

  private record CelMeta(String frameId, Integer ticks, int[] anchor) {}

  static ActorSprite importInto(ActorSprite actor, Path actorDir, byte[] aseBytes) throws IOException {
    AsepriteDocument doc = AsepriteCodec.decode(aseBytes);
    if (doc.colorDepth() != AsepriteCodec.DEPTH_INDEXED) {
      throw new IllegalArgumentException("Only indexed (8 bpp) .aseprite files can be imported");
    }
    int w = actor.canvasWidth();
    int h = actor.canvasHeight();
    if (doc.width() != w || doc.height() != h) {
      throw new IllegalArgumentException(
          "Aseprite canvas " + doc.width() + "x" + doc.height() + " != actor canvas " + w + "x" + h);
    }
    int n = doc.frames().size();
    CelMeta[] meta = new CelMeta[n];
    byte[][] comp = new byte[n][];
    int[] prio = new int[n];
    for (int fi = 0; fi < n; fi++) {
      meta[fi] = celMeta(doc, fi);
      prio[fi] = -1;
      comp[fi] = composite(doc, fi, prio);
    }

    Set<String> taken = new HashSet<>(actor.frames().keySet());
    String[] fid = new String[n];
    Map<String, Integer> firstAse = new LinkedHashMap<>();
    int[] counter = {0};
    for (int fi = 0; fi < n; fi++) {
      String id = meta[fi].frameId();
      if (id == null || (!actor.frames().containsKey(id) && !firstAse.containsKey(id) && taken.contains(id))) {
        id = null;
      }
      if (id != null && firstAse.containsKey(id) && !Arrays.equals(comp[firstAse.get(id)], comp[fi])) {
        id = null; // an unlinked, separately edited copy becomes a new frame
      }
      if (id == null) {
        id = newFrameId(taken, counter);
      }
      taken.add(id);
      firstAse.putIfAbsent(id, fi);
      fid[fi] = id;
    }

    byte[] plte = previewFromDoc(doc);
    Map<String, SpriteFrame> outFrames = new LinkedHashMap<>();
    SpriteFrame template = actor.frames().isEmpty() ? null : actor.frames().values().iterator().next();
    for (SpriteFrame f : actor.frames().values()) {
      Integer fi = firstAse.get(f.id());
      outFrames.put(f.id(), fi == null ? f : updateFrame(actor, actorDir, f, fi, doc, meta[fi], comp[fi], prio[fi], plte, false));
    }
    for (Map.Entry<String, Integer> e : firstAse.entrySet()) {
      if (outFrames.containsKey(e.getKey())) {
        continue;
      }
      int fi = e.getValue();
      SpriteFrame base =
          new SpriteFrame(
              e.getKey(),
              SpriteWorkspaceIo.FRAMES_DIR + "/" + e.getKey() + ".png",
              null,
              template != null ? template.anchor() : new Anchor(0, 0, 0, 0),
              template != null ? template.footprint() : new Footprint(-8, -16, 1, 1),
              template != null ? template.hurtbox() : new Hurtbox(-8, -16, 16, 16),
              false,
              "auto",
              dominantRow(comp[fi]),
              prio[fi] >= 0 ? prio[fi] : 0,
              List.of());
      outFrames.put(e.getKey(), updateFrame(actor, actorDir, base, fi, doc, meta[fi], comp[fi], prio[fi], plte, true));
    }

    // Animations from tags.
    Map<Integer, SpriteAnimation> anims = new LinkedHashMap<>();
    for (SpriteAnimation a : actor.animations()) {
      anims.put(a.index(), a);
    }
    int nextIndex = nextFreeAnimIndex(actor, actorDir);
    for (Tag t : doc.tags()) {
      Integer index = null;
      if (t.userData() != null) {
        try {
          JsonObject o = JsonParser.parseObject(t.userData());
          if (o.containsKey("index")) {
            index = o.getInt("index");
          }
        } catch (RuntimeException e) {
          index = null;
        }
      }
      if (index == null) {
        for (SpriteAnimation a : actor.animations()) {
          if (a.name().equals(t.name())) {
            index = a.index();
            break;
          }
        }
      }
      if (index == null) {
        index = nextIndex++;
      }
      List<AnimStepRef> steps = new ArrayList<>();
      for (int fi = t.fromFrame(); fi <= t.toFrame() && fi < n; fi++) {
        steps.add(new AnimStepRef(fid[fi], stepTicks(doc.frames().get(fi).durationMs(), meta[fi].ticks())));
      }
      anims.put(index, new SpriteAnimation(t.name(), index, steps));
    }

    Set<String> referenced = new HashSet<>();
    for (SpriteAnimation a : anims.values()) {
      for (AnimStepRef s : a.steps()) {
        referenced.add(s.frameId());
      }
    }
    Map<String, SpriteFrame> finalFrames = new LinkedHashMap<>();
    for (SpriteFrame f : outFrames.values()) {
      boolean orphan = !referenced.contains(f.id());
      finalFrames.put(
          f.id(),
          orphan == f.orphan()
              ? f
              : new SpriteFrame(f.id(), f.imagePath(), f.origCanvasSha256(), f.anchor(), f.footprint(),
                  f.hurtbox(), orphan, f.oamMode(), f.defaultPaletteRow(), f.defaultPriority(), f.oamPieces()));
    }
    return new ActorSprite(
        actor.slug(), actor.symbol(), actor.packId(), actor.spriteSetId(), actor.vramMode(), w, h,
        actor.originX(), actor.originY(), actor.paletteRows(), new ArrayList<>(anims.values()),
        finalFrames, actor.extensionsUsed(), actor.extensionsRequired());
  }

  private static int stepTicks(int ms, Integer udTicks) {
    if (udTicks != null && udTicks >= 1 && msForTicks(udTicks) == ms) {
      return udTicks;
    }
    return ticksForMs(ms);
  }

  private static SpriteFrame updateFrame(
      ActorSprite actor, Path actorDir, SpriteFrame f, int fi, AsepriteDocument doc, CelMeta meta,
      byte[] pixels, int prio, byte[] plte, boolean isNew) throws IOException {
    int w = actor.canvasWidth();
    int h = actor.canvasHeight();
    String sha = SpriteFrameRenderer.canvasSha256(w, h, pixels);
    String imagePath = f.imagePath() != null ? f.imagePath() : SpriteWorkspaceIo.FRAMES_DIR + "/" + f.id() + ".png";
    Path png = actorDir.resolve(imagePath);
    String currentSha = null;
    if (Files.isRegularFile(png)) {
      IndexedPng.Image img = IndexedPng.decode(Files.readAllBytes(png));
      if (img.width() == w && img.height() == h) {
        currentSha = SpriteFrameRenderer.canvasSha256(w, h, img.indices());
      }
    }
    boolean pixelsChanged = !sha.equals(currentSha);
    if (pixelsChanged) {
      Files.createDirectories(png.toAbsolutePath().normalize().getParent());
      Files.write(png, SpriteFrameRenderer.encodePng(new Canvas(w, h, actor.originX(), actor.originY(), pixels), plte));
    }
    String mode = f.oamMode();
    if (!isNew) {
      boolean matchesOrig = sha.equals(f.origCanvasSha256());
      if (matchesOrig && "auto".equals(mode)) {
        mode = "passthrough";
      } else if (!matchesOrig && "passthrough".equals(mode)) {
        mode = "auto";
      }
    }

    Anchor anchor = f.anchor();
    int[] ua = meta.anchor();
    int axh = ua != null ? ua[1] : anchor.xHFlip();
    int ayv = ua != null ? ua[3] : anchor.yVFlip();
    int ax = ua != null ? ua[0] : anchor.x();
    int ay = ua != null ? ua[2] : anchor.y();
    SliceKey ak = keyAt(doc, SLICE_ANCHOR, fi);
    if (ak != null) {
      ax = actor.originX() - ak.x();
      ay = actor.originY() - ak.y();
    }
    anchor = new Anchor(ax, axh, ay, ayv);
    Footprint fp = f.footprint();
    SliceKey fk = keyAt(doc, SLICE_FOOTPRINT, fi);
    if (fk != null) {
      fp = new Footprint(fk.x() - actor.originX(), fk.y() - actor.originY(), fk.width(), fk.height());
    }
    Hurtbox hb = f.hurtbox();
    SliceKey hk = keyAt(doc, SLICE_HURTBOX, fi);
    if (hk != null) {
      hb = new Hurtbox(hk.x() - actor.originX(), hk.y() - actor.originY(), hk.width(), hk.height());
    }
    int row = pixelsChanged && !"passthrough".equals(mode) ? dominantRow(pixels) : f.defaultPaletteRow();
    int priority = prio >= 0 ? prio : f.defaultPriority();
    return new SpriteFrame(f.id(), imagePath, f.origCanvasSha256(), anchor, fp, hb, f.orphan(), mode, row, priority, f.oamPieces());
  }

  private static SliceKey keyAt(AsepriteDocument doc, String name, int fi) {
    Slice s = doc.findSlice(name);
    return s == null ? null : s.keyAt(fi);
  }

  private static CelMeta celMeta(AsepriteDocument doc, int fi) {
    for (Cel c : doc.frames().get(fi).cels()) {
      if (c.userData() == null) {
        continue;
      }
      try {
        JsonObject o = JsonParser.parseObject(c.userData());
        String id = o.getOptionalString("frame");
        Integer ticks = o.containsKey("ticks") ? o.getInt("ticks") : null;
        int[] anchor = null;
        JsonArray aa = o.getOptionalArray("anchor");
        if (aa != null && aa.size() == 4) {
          anchor = new int[] {aa.get(0).asInt(), aa.get(1).asInt(), aa.get(2).asInt(), aa.get(3).asInt()};
        }
        return new CelMeta(id, ticks, anchor);
      } catch (RuntimeException e) {
        // non-Sozo user data; ignore
      }
    }
    return new CelMeta(null, null, null);
  }

  /** Flattens visible image layers (top-most wins) into canvas indices; records priority. */
  private static byte[] composite(AsepriteDocument doc, int fi, int[] prioOut) {
    int w = doc.width();
    int h = doc.height();
    byte[] out = new byte[w * h];
    int transparent = doc.transparentIndex();
    for (int li = doc.layers().size() - 1; li >= 0; li--) {
      Layer layer = doc.layers().get(li);
      if ((layer.flags() & AsepriteCodec.LAYER_FLAG_VISIBLE) == 0 || layer.type() != 0) {
        continue;
      }
      Cel c = doc.resolveCel(fi, li);
      if (c == null || c.pixels() == null) {
        continue;
      }
      boolean contributed = false;
      for (int y = 0; y < c.height(); y++) {
        int cy = c.y() + y;
        if (cy < 0 || cy >= h) {
          continue;
        }
        for (int x = 0; x < c.width(); x++) {
          int cx = c.x() + x;
          if (cx < 0 || cx >= w) {
            continue;
          }
          int v = c.pixels()[y * c.width() + x] & 0xFF;
          if (v == transparent || (v & 0x0F) == 0) {
            continue;
          }
          if (v > 127) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                "frame %d layer %s pixel (%d,%d) uses index %d > 127 (OBJ rows 0..7 only)",
                fi, layer.name(), cx, cy, v));
          }
          int d = cy * w + cx;
          if (out[d] == 0) {
            out[d] = (byte) v;
            contributed = true;
          }
        }
      }
      if (contributed && prioOut[fi] < 0) {
        prioOut[fi] = parsePriority(layer.name());
      }
    }
    return out;
  }

  private static int parsePriority(String layerName) {
    if (layerName.startsWith(LAYER_PREFIX)) {
      try {
        int p = Integer.parseInt(layerName.substring(LAYER_PREFIX.length()).trim());
        if (p >= 0 && p <= 3) {
          return p;
        }
      } catch (NumberFormatException e) {
        return -1;
      }
    }
    return -1;
  }

  private static int dominantRow(byte[] pixels) {
    int[] counts = new int[8];
    for (byte b : pixels) {
      int v = b & 0xFF;
      if (v != 0 && v < 128) {
        counts[v >>> 4]++;
      }
    }
    int best = 0;
    for (int i = 1; i < 8; i++) {
      if (counts[i] > counts[best]) {
        best = i;
      }
    }
    return best;
  }

  private static byte[] previewFromDoc(AsepriteDocument doc) {
    int[] pal = doc.paletteRgba();
    byte[] rgb = new byte[SpriteFrameRenderer.PREVIEW_COLORS * 3];
    for (int i = 0; i < SpriteFrameRenderer.PREVIEW_COLORS && i < pal.length; i++) {
      rgb[i * 3] = (byte) (pal[i] >>> 24);
      rgb[i * 3 + 1] = (byte) (pal[i] >>> 16);
      rgb[i * 3 + 2] = (byte) (pal[i] >>> 8);
    }
    return rgb;
  }

  private static String newFrameId(Set<String> taken, int[] counter) {
    while (true) {
      String id = String.format(Locale.ROOT, "n%03d", counter[0]++);
      if (!taken.contains(id)) {
        return id;
      }
    }
  }

  /** Next animation index unused across the whole pack (falls back to actor-local). */
  private static int nextFreeAnimIndex(ActorSprite actor, Path actorDir) {
    int max = -1;
    for (SpriteAnimation a : actor.animations()) {
      max = Math.max(max, a.index());
    }
    try {
      Path actorsDir = actorDir.toAbsolutePath().normalize().getParent();
      Path spritesDir = actorsDir == null ? null : actorsDir.getParent();
      if (spritesDir != null) {
        Path packFile = spritesDir.resolve(SpriteWorkspaceIo.PACKS_DIR).resolve(actor.packId() + ".pack.json");
        if (Files.isRegularFile(packFile)) {
          SpritePackManifest pack = SpriteWorkspaceIo.loadPack(packFile);
          for (String slug : pack.memberActorSlugs()) {
            if (slug.equals(actor.slug())) {
              continue;
            }
            Path other = spritesDir.resolve(SpriteWorkspaceIo.ACTORS_DIR).resolve(slug);
            if (Files.isRegularFile(other.resolve(SpriteWorkspaceIo.ACTOR_FILE))) {
              for (SpriteAnimation a : SpriteWorkspaceIo.loadActor(other).animations()) {
                max = Math.max(max, a.index());
              }
            }
          }
        }
      }
    } catch (IOException | RuntimeException e) {
      // actor-local fallback
    }
    return max + 1;
  }
}
