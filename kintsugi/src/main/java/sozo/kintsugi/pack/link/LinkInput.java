package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import sozo.kintsugi.ir.Group;
import sozo.kintsugi.ir.SharedBytes;
import sozo.kintsugi.ir.Symbol;
import sozo.kintsugi.profile.GameProfile;

/** Inputs supplied to {@link RomLinker#link(LinkInput)}. */
public record LinkInput(
    GameProfile profile,
    String baseRomSha256,
    List<LinkAtom> atoms,
    List<Group> groups,
    List<SharedBytes> sharedBytes,
    List<Symbol> symbols,
    LinkOptions options,
    Map<String, String> pinReasons) {
  public LinkInput {
    Objects.requireNonNull(profile, "profile");
    atoms = Collections.unmodifiableList(new ArrayList<>(Objects.requireNonNull(atoms, "atoms")));
    groups =
        groups == null
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(groups));
    sharedBytes =
        sharedBytes == null
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(sharedBytes));
    symbols =
        symbols == null
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(symbols));
    options = options == null ? LinkOptions.defaults() : options;
    pinReasons =
        pinReasons == null || pinReasons.isEmpty()
            ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(pinReasons));
  }

  /** Backward-compatible 7-argument constructor with no explicit per-atom pin reasons. */
  public LinkInput(
      GameProfile profile,
      String baseRomSha256,
      List<LinkAtom> atoms,
      List<Group> groups,
      List<SharedBytes> sharedBytes,
      List<Symbol> symbols,
      LinkOptions options) {
    this(profile, baseRomSha256, atoms, groups, sharedBytes, symbols, options, Collections.emptyMap());
  }
}
