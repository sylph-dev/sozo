package sozo.kintsugi.profile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import sozo.kintsugi.ir.BusView;

/** Structural region entry inside a {@link GameProfile} (zero ROM bytes or free-text content). */
public record RegionDef(
    String id,
    int offset,
    int length,
    String kind,
    boolean reclaimable,
    BusView busView,
    String codec,
    List<String> pools,
    boolean pinned,
    boolean sramReferenced) {
  public RegionDef {
    Objects.requireNonNull(id, "id");
    if (id.isEmpty()) {
      throw new IllegalArgumentException("Empty region id");
    }
    if (offset < 0 || length < 0) {
      throw new IllegalArgumentException("Invalid region span: " + offset + " +" + length);
    }
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(busView, "busView");
    Objects.requireNonNull(codec, "codec");
    List<String> copy = new ArrayList<>();
    if (pools != null) {
      for (String p : pools) {
        copy.add(Objects.requireNonNull(p, "pool"));
      }
    }
    pools = Collections.unmodifiableList(copy);
  }

  public int endExclusive() {
    return offset + length;
  }
}
