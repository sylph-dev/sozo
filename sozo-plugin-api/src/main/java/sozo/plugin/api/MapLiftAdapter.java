package sozo.plugin.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Optional capability adapter that lifts game-specific room/map data into Sozo's canonical map IR
 * and lowers modified maps back into ROM-ready bytes.
 */
public interface MapLiftAdapter {

  /** Game-agnostic canonical map/room IR with named tile/collision layers and metatile metadata. */
  record MapIr(
      String mapId,
      String name,
      int widthTiles,
      int heightTiles,
      int tileSizePx,
      Map<String, int[]> layers,
      Map<String, String> metadata) {
    public MapIr {
      Objects.requireNonNull(mapId, "mapId");
      Objects.requireNonNull(name, "name");
      if (widthTiles <= 0 || heightTiles <= 0 || tileSizePx <= 0) {
        throw new IllegalArgumentException("Map dimensions and tileSizePx must be > 0");
      }
      Map<String, int[]> layerCopy = new LinkedHashMap<>();
      if (layers != null) {
        for (Map.Entry<String, int[]> e : layers.entrySet()) {
          layerCopy.put(e.getKey(), e.getValue().clone());
        }
      }
      layers = Collections.unmodifiableMap(layerCopy);
      metadata =
          metadata == null
              ? Collections.emptyMap()
              : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
  }

  /** Lists addressable map IDs in the given headerless ROM. */
  List<String> listMapIds(byte[] headerlessRom);

  /** Lifts a single map from {@code headerlessRom} into canonical {@link MapIr}. */
  MapIr liftMap(byte[] headerlessRom, String mapId);

  /** Lowers a canonical {@link MapIr} back into game-specific binary map bytes. */
  byte[] lowerMap(MapIr mapIr);
}
