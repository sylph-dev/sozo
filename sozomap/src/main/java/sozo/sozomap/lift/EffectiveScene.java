package sozo.sozomap.lift;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonValue;

/**
 * Render-relevant state of a room after following its full (jump-resolved) scene command chain:
 * which layouts / metatile sets feed BG1 and BG2, which BG tile graphics land in VRAM, and which
 * palettes land in BG CGRAM. Commands are applied in stream order (later loads overwrite earlier).
 */
public record EffectiveScene(
    int ppuPreset,
    String bg1LayoutAtom,
    String bg2LayoutAtom,
    List<MetatileLoad> bg1Metatiles,
    List<MetatileLoad> bg2Metatiles,
    List<GfxLoad> gfx,
    List<PaletteLoad> palettes) {

  /** Highest CGRAM column (exclusive) considered part of the BG palette area. */
  public static final int BG_CGRAM_COLORS = 128;

  public EffectiveScene {
    bg1Metatiles = copy(bg1Metatiles);
    bg2Metatiles = copy(bg2Metatiles);
    gfx = copy(gfx);
    palettes = copy(palettes);
  }

  /** {@code load_tiles} with {@code slot_type == 0} (BG character VRAM). */
  public record GfxLoad(String atom, int vramPage, int srcStart512, int srcEnd512) {
    public GfxLoad {
      Objects.requireNonNull(atom, "atom");
    }

    boolean isDefault() {
      return (vramPage == 0 || vramPage == 16)
          && srcStart512 == 0
          && (srcEnd512 == 16 || srcEnd512 == 32);
    }

    String key() {
      return String.format(Locale.ROOT, "g:%s@%d:%d-%d", atom, vramPage, srcStart512, srcEnd512);
    }
  }

  /** {@code load_palette} whose destination overlaps the BG CGRAM area ({@code < 128}). */
  public record PaletteLoad(String atom, int dstCgramCol, int srcStartCol, int srcEndCol) {
    public PaletteLoad {
      Objects.requireNonNull(atom, "atom");
    }

    boolean isDefault() {
      return dstCgramCol == 16 && srcStartCol == 0 && srcEndCol == 112;
    }

    String key() {
      return String.format(
          Locale.ROOT, "p:%s@%d:%d-%d", atom, dstCgramCol, srcStartCol, srcEndCol);
    }
  }

  /** {@code load_metatiles} contributing to one BG layer. */
  public record MetatileLoad(String atom, int srcStart64, int srcEnd64, int dstOff64) {
    public MetatileLoad {
      Objects.requireNonNull(atom, "atom");
    }

    boolean isDefault() {
      return srcStart64 == 0 && srcEnd64 == 32 && dstOff64 == 0;
    }

    String key() {
      return String.format(Locale.ROOT, "m:%s@%d-%d>%d", atom, srcStart64, srcEnd64, dstOff64);
    }
  }

  public boolean hasLayout() {
    return bg1LayoutAtom != null || bg2LayoutAtom != null;
  }

  /** Builds the effective scene from an already jump-resolved command list. */
  public static EffectiveScene fromCommands(List<JsonObject> effectiveCommands) {
    int ppu = -1;
    String bg1Layout = null;
    String bg2Layout = null;
    List<MetatileLoad> mt1 = new ArrayList<>();
    List<MetatileLoad> mt2 = new ArrayList<>();
    List<GfxLoad> gfx = new ArrayList<>();
    List<PaletteLoad> pals = new ArrayList<>();
    for (JsonObject c : effectiveCommands) {
      String op = c.getString("op");
      switch (op) {
        case "set_ppu_preset" -> ppu = c.getInt("preset_id");
        case "load_layout" -> {
          int flags = intOf(c.get("layer_flags"));
          String t = c.getString("target");
          if ((flags & 0x01) != 0) {
            bg1Layout = t;
          }
          if ((flags & 0x02) != 0) {
            bg2Layout = t;
          }
        }
        case "load_metatiles" -> {
          int mask = intOf(c.get("layer_mask"));
          MetatileLoad ml =
              new MetatileLoad(
                  c.getString("target"),
                  c.getInt("src_start_64"),
                  c.getInt("src_end_64"),
                  c.getInt("dst_off_64"));
          if ((mask & 0x01) != 0) {
            replaceOrAppend(mt1, ml);
          }
          if ((mask & 0x02) != 0) {
            replaceOrAppend(mt2, ml);
          }
        }
        case "load_tiles" -> {
          if (c.getInt("slot_type") == 0) {
            gfx.add(
                new GfxLoad(
                    c.getString("target"),
                    c.getInt("vram_page"),
                    c.getInt("src_start_512"),
                    c.getInt("src_end_512")));
          }
        }
        case "load_palette" -> {
          int dst = c.getInt("dst_cgram_col");
          if (dst < BG_CGRAM_COLORS) {
            pals.add(
                new PaletteLoad(
                    c.getString("target"),
                    dst,
                    c.getInt("src_start_col"),
                    c.getInt("src_end_col")));
          }
        }
        default -> {
          // music, sprite packs, direct tilemaps, branches, labels: not part of BG rendering.
        }
      }
    }
    return new EffectiveScene(ppu, bg1Layout, bg2Layout, mt1, mt2, gfx, pals);
  }

  /** Canonical render/tileset identity key for one layer's metatile loads. */
  String tilesetKey(List<MetatileLoad> layerLoads) {
    StringBuilder sb = new StringBuilder();
    for (MetatileLoad m : layerLoads) {
      sb.append(m.key()).append(';');
    }
    for (GfxLoad g : gfx) {
      sb.append(g.key()).append(';');
    }
    for (PaletteLoad p : palettes) {
      sb.append(p.key()).append(';');
    }
    return sb.toString();
  }

  /**
   * Deterministic, order-independent, human-readable tileset id for one layer (e.g. {@code
   * mt_176191__g_0a0000-0a4877__p_1e2c33}). A short FNV-1a hash of the full key is appended only
   * when any load uses non-default ranges/pages, keeping ids unique.
   */
  String tilesetId(List<MetatileLoad> layerLoads) {
    StringBuilder sb = new StringBuilder("mt_");
    boolean nonDefault = false;
    if (layerLoads.isEmpty()) {
      sb.append("none");
    }
    for (int i = 0; i < layerLoads.size(); i++) {
      if (i > 0) {
        sb.append('-');
      }
      sb.append(shortAtom(layerLoads.get(i).atom()));
      nonDefault |= !layerLoads.get(i).isDefault();
    }
    sb.append("__g_");
    if (gfx.isEmpty()) {
      sb.append("none");
    }
    for (int i = 0; i < gfx.size(); i++) {
      if (i > 0) {
        sb.append('-');
      }
      sb.append(shortAtom(gfx.get(i).atom()));
      nonDefault |= !gfx.get(i).isDefault();
    }
    sb.append("__p_");
    if (palettes.isEmpty()) {
      sb.append("none");
    }
    for (int i = 0; i < palettes.size(); i++) {
      if (i > 0) {
        sb.append('-');
      }
      sb.append(shortAtom(palettes.get(i).atom()));
      nonDefault |= !palettes.get(i).isDefault();
    }
    if (nonDefault) {
      sb.append("__h").append(fnv32Hex(tilesetKey(layerLoads)));
    }
    return sb.toString();
  }

  static String shortAtom(String atom) {
    int dot = atom.indexOf('.');
    if (dot > 0) {
      String prefix = atom.substring(0, dot);
      String rest = atom.substring(dot + 1);
      if (prefix.equals("comp_gfx")
          || prefix.equals("comp_tilemap")
          || prefix.equals("comp_level")
          || prefix.equals("pal")) {
        return sanitize(rest);
      }
    }
    return sanitize(atom);
  }

  private static String sanitize(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char ch = s.charAt(i);
      boolean ok =
          (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z')
              || ch == '_';
      sb.append(ok ? Character.toLowerCase(ch) : '-');
    }
    return sb.toString();
  }

  static String fnv32Hex(String s) {
    int h = 0x811C9DC5;
    for (int i = 0; i < s.length(); i++) {
      h ^= s.charAt(i);
      h *= 0x01000193;
    }
    return String.format(Locale.ROOT, "%08x", h);
  }

  private static void replaceOrAppend(List<MetatileLoad> loads, MetatileLoad ml) {
    if (ml.isDefault()) {
      // A full-range load fully overwrites any previous contribution to this layer.
      loads.clear();
    }
    loads.add(ml);
  }

  /** Parses a JSON int or {@code "0x.."} hex string. */
  static int intOf(JsonValue v) {
    if (v == null || v.isNull()) {
      return 0;
    }
    if (v.isInt()) {
      return v.asInt();
    }
    String s = v.asString().trim();
    if (s.startsWith("0x") || s.startsWith("0X")) {
      return (int) Long.parseLong(s.substring(2), 16);
    }
    return Integer.parseInt(s);
  }

  private static <T> List<T> copy(List<T> in) {
    return in == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(in));
  }
}
