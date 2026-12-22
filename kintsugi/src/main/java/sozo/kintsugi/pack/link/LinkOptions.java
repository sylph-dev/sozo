package sozo.kintsugi.pack.link;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Configuration options controlling {@link RomLinker} placement, expansion, and verification. */
public final class LinkOptions {
  private final String expandTierId;
  private final boolean allowBreakSrmCompat;
  private final boolean emitRatsTags;
  private final boolean relaxBranches;
  private final boolean compact;
  private final Set<String> compactPools;
  private final int defaultFillByte;
  private final boolean updateHeaderOnExpand;
  private final boolean forceChecksumUpdate;
  private final Long shuffleSeed;
  private final int padMin;
  private final int padMax;
  private final List<CallTargetPolicy> callPolicies;
  private final Map<String, CallTargetPolicy> callPoliciesByAtom;

  private LinkOptions(Builder b) {
    if (b.padMin < 0 || b.padMax < b.padMin) {
      throw new IllegalArgumentException(
          "Invalid random pad range: min=" + b.padMin + " max=" + b.padMax);
    }
    if ((b.padMin > 0 || b.padMax > 0) && b.shuffleSeed == null) {
      throw new IllegalArgumentException("Random padding requires shuffleSeed to be set");
    }
    this.expandTierId = b.expandTierId;
    this.allowBreakSrmCompat = b.allowBreakSrmCompat;
    this.emitRatsTags = b.emitRatsTags;
    this.relaxBranches = b.relaxBranches;
    this.compact = b.compact;
    this.compactPools =
        b.compactPools.isEmpty()
            ? Collections.emptySet()
            : Collections.unmodifiableSet(new LinkedHashSet<>(b.compactPools));
    this.defaultFillByte = b.defaultFillByte;
    this.updateHeaderOnExpand = b.updateHeaderOnExpand;
    this.forceChecksumUpdate = b.forceChecksumUpdate;
    this.shuffleSeed = b.shuffleSeed;
    this.padMin = b.padMin;
    this.padMax = b.padMax;
    if (b.callPolicies.isEmpty()) {
      this.callPolicies = Collections.emptyList();
      this.callPoliciesByAtom = Collections.emptyMap();
    } else {
      Map<String, CallTargetPolicy> byAtom = new LinkedHashMap<>();
      for (CallTargetPolicy p : b.callPolicies) {
        byAtom.put(p.atomId(), p);
      }
      this.callPolicies = Collections.unmodifiableList(new ArrayList<>(byAtom.values()));
      this.callPoliciesByAtom = Collections.unmodifiableMap(byAtom);
    }
  }

  public static LinkOptions defaults() {
    return builder().build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public String expandTierId() {
    return expandTierId;
  }

  public boolean allowBreakSrmCompat() {
    return allowBreakSrmCompat;
  }

  public boolean emitRatsTags() {
    return emitRatsTags;
  }

  public boolean relaxBranches() {
    return relaxBranches;
  }

  public boolean compact() {
    return compact;
  }

  public Set<String> compactPools() {
    return compactPools;
  }

  public int defaultFillByte() {
    return defaultFillByte;
  }

  public boolean updateHeaderOnExpand() {
    return updateHeaderOnExpand;
  }

  public boolean forceChecksumUpdate() {
    return forceChecksumUpdate;
  }

  public Long shuffleSeed() {
    return shuffleSeed;
  }

  public boolean isShuffling() {
    return shuffleSeed != null;
  }

  public int padMin() {
    return padMin;
  }

  public int padMax() {
    return padMax;
  }

  public List<CallTargetPolicy> callPolicies() {
    return callPolicies;
  }

  public Map<String, CallTargetPolicy> callPoliciesByAtom() {
    return callPoliciesByAtom;
  }

  /**
   * Parses a 64-bit shuffle seed from signed base-10 decimal or {@code 0x}/{@code 0X}-prefixed
   * unsigned hexadecimal (up to 16 hex digits).
   */
  public static long parseSeed(String raw) {
    if (raw == null) {
      throw new IllegalArgumentException("Shuffle seed must not be null");
    }
    String s = raw.trim();
    if (s.isEmpty()) {
      throw new IllegalArgumentException("Shuffle seed must not be empty");
    }
    try {
      if (s.length() >= 2 && s.charAt(0) == '0' && (s.charAt(1) == 'x' || s.charAt(1) == 'X')) {
        String hex = s.substring(2);
        if (hex.isEmpty() || hex.charAt(0) == '+' || hex.charAt(0) == '-') {
          throw new IllegalArgumentException("Invalid hex shuffle seed: " + raw);
        }
        return Long.parseUnsignedLong(hex, 16);
      }
      return Long.parseLong(s, 10);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          "Invalid --shuffle-seed value '" + raw + "' (expected decimal or 0x... 64-bit integer)",
          e);
    }
  }

  /**
   * Parses a {@code --pad} specification of the form {@code random:<MIN>-<MAX>} where {@code 0 <=
   * MIN <= MAX}.
   */
  public static int[] parsePadSpec(String raw) {
    if (raw == null) {
      throw new IllegalArgumentException("Pad spec must not be null");
    }
    String s = raw.trim();
    if (!s.startsWith("random:")) {
      throw new IllegalArgumentException(
          "Invalid --pad syntax '" + raw + "' (expected random:<MIN>-<MAX>)");
    }
    String range = s.substring("random:".length());
    int dash = range.indexOf('-');
    if (dash <= 0 || dash != range.lastIndexOf('-') || dash == range.length() - 1) {
      throw new IllegalArgumentException(
          "Invalid --pad range '" + raw + "' (expected random:<MIN>-<MAX>)");
    }
    String minStr = range.substring(0, dash);
    String maxStr = range.substring(dash + 1);
    if (!isAsciiDigits(minStr) || !isAsciiDigits(maxStr)) {
      throw new IllegalArgumentException(
          "Invalid --pad bounds '" + raw + "' (MIN and MAX must be non-negative integers)");
    }
    int min;
    int max;
    try {
      min = Integer.parseInt(minStr);
      max = Integer.parseInt(maxStr);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid --pad bounds (overflow): " + raw, e);
    }
    if (min < 0 || max < min) {
      throw new IllegalArgumentException(
          "Invalid --pad range '" + raw + "' (require 0 <= MIN <= MAX)");
    }
    return new int[] {min, max};
  }

  private static boolean isAsciiDigits(String s) {
    if (s.isEmpty()) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  public static final class Builder {
    private String expandTierId;
    private boolean allowBreakSrmCompat;
    private boolean emitRatsTags;
    private boolean relaxBranches;
    private boolean compact;
    private final Set<String> compactPools = new LinkedHashSet<>();
    private int defaultFillByte = 0xFF;
    private boolean updateHeaderOnExpand = true;
    private boolean forceChecksumUpdate;
    private Long shuffleSeed;
    private int padMin;
    private int padMax;
    private final List<CallTargetPolicy> callPolicies = new ArrayList<>();

    private Builder() {}

    public Builder expandTierId(String expandTierId) {
      this.expandTierId = expandTierId;
      return this;
    }

    public Builder allowBreakSrmCompat(boolean allow) {
      this.allowBreakSrmCompat = allow;
      return this;
    }

    public Builder emitRatsTags(boolean emit) {
      this.emitRatsTags = emit;
      return this;
    }

    public Builder relaxBranches(boolean relax) {
      this.relaxBranches = relax;
      return this;
    }

    public Builder compact(boolean compact) {
      this.compact = compact;
      return this;
    }

    public Builder compactPools(Set<String> compactPools) {
      this.compactPools.clear();
      if (compactPools != null) {
        for (String p : compactPools) {
          this.compactPools.add(Objects.requireNonNull(p, "pool"));
        }
      }
      return this;
    }

    public Builder defaultFillByte(int fill) {
      if (fill < 0 || fill > 0xFF) {
        throw new IllegalArgumentException("defaultFillByte out of range: " + fill);
      }
      this.defaultFillByte = fill;
      return this;
    }

    public Builder updateHeaderOnExpand(boolean update) {
      this.updateHeaderOnExpand = update;
      return this;
    }

    public Builder forceChecksumUpdate(boolean force) {
      this.forceChecksumUpdate = force;
      return this;
    }

    public Builder shuffleSeed(Long shuffleSeed) {
      this.shuffleSeed = shuffleSeed;
      return this;
    }

    public Builder randomPad(int min, int max) {
      if (min < 0 || max < min) {
        throw new IllegalArgumentException("Invalid random pad range: min=" + min + " max=" + max);
      }
      this.padMin = min;
      this.padMax = max;
      return this;
    }

    public Builder callPolicies(List<CallTargetPolicy> policies) {
      this.callPolicies.clear();
      if (policies != null) {
        for (CallTargetPolicy p : policies) {
          this.callPolicies.add(Objects.requireNonNull(p, "callPolicy"));
        }
      }
      return this;
    }

    public Builder addCallPolicy(CallTargetPolicy policy) {
      this.callPolicies.add(Objects.requireNonNull(policy, "policy"));
      return this;
    }

    public LinkOptions build() {
      return new LinkOptions(this);
    }
  }
}
