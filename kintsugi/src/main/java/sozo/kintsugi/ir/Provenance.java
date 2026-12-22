package sozo.kintsugi.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Single authoritative provenance index ({@code provenance.json}) owning all {@link Atom}s, {@link
 * Group}s, and {@link SharedBytes} records for a lifted project.
 */
public record Provenance(List<Atom> atoms, List<Group> groups, List<SharedBytes> sharedBytes) {
  public Provenance {
    atoms = copyList(atoms, "atom");
    groups = copyList(groups, "group");
    sharedBytes = copyList(sharedBytes, "sharedBytes");
  }

  public Map<String, Atom> atomsById() {
    Map<String, Atom> map = new LinkedHashMap<>();
    for (Atom a : atoms) {
      if (map.put(a.id(), a) != null) {
        throw new IllegalStateException("Duplicate atom id in provenance: " + a.id());
      }
    }
    return Collections.unmodifiableMap(map);
  }

  public Atom findAtom(String id) {
    for (Atom a : atoms) {
      if (a.id().equals(id)) {
        return a;
      }
    }
    return null;
  }

  private static <T> List<T> copyList(List<T> in, String label) {
    if (in == null || in.isEmpty()) {
      return Collections.emptyList();
    }
    List<T> copy = new ArrayList<>(in.size());
    for (T item : in) {
      copy.add(Objects.requireNonNull(item, label));
    }
    return Collections.unmodifiableList(copy);
  }
}
