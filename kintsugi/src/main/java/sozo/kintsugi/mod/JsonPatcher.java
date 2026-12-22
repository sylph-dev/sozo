package sozo.kintsugi.mod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonNull;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonValue;

/**
 * Pure-Java, immutable RFC 6902 JSON Patch, RFC 7396 JSON Merge Patch, and keyed {@code PatchSpec}
 * record-patch applier returning touched RFC 6901 JSON Pointers for conflict detection.
 */
public final class JsonPatcher {
  private JsonPatcher() {}

  public record ApplyResult(JsonValue value, Set<String> touchedPointers, List<String> warnings) {
    public ApplyResult {
      touchedPointers = Collections.unmodifiableSet(new LinkedHashSet<>(touchedPointers));
      warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
    }
  }

  /** Applies an RFC 6902 JSON Patch array atomically (returning a new immutable {@link JsonValue}). */
  public static ApplyResult applyRfc6902(JsonValue document, JsonArray operations) {
    Objects.requireNonNull(document, "document");
    Objects.requireNonNull(operations, "operations");
    JsonValue cur = document;
    Set<String> touched = new LinkedHashSet<>();

    for (int i = 0; i < operations.size(); i++) {
      JsonObject opObj = operations.get(i).asObject();
      String op = opObj.getString("op");
      String path = opObj.getString("path");
      List<String> tokens = parsePointer(path);

      switch (op) {
        case "add" -> {
          JsonValue val = opObj.require("value");
          cur = addAt(cur, tokens, 0, val);
          touched.add(path);
        }
        case "remove" -> {
          if (tokens.isEmpty()) {
            throw new ModException("RFC 6902 op #" + i + ": cannot remove document root");
          }
          cur = removeAt(cur, tokens, 0).value;
          touched.add(path);
        }
        case "replace" -> {
          JsonValue val = opObj.require("value");
          cur = replaceAt(cur, tokens, 0, val);
          touched.add(path);
        }
        case "move" -> {
          String from = opObj.getString("from");
          if (isProperPrefix(from, path)) {
            throw new ModException("RFC 6902 op #" + i + ": cannot move value into itself");
          }
          List<String> fromTokens = parsePointer(from);
          Removed removed = removeAt(cur, fromTokens, 0);
          cur = addAt(removed.value, tokens, 0, removed.removed);
          touched.add(from);
          touched.add(path);
        }
        case "copy" -> {
          String from = opObj.getString("from");
          JsonValue copied = getAt(cur, parsePointer(from), 0);
          cur = addAt(cur, tokens, 0, copied);
          touched.add(path);
        }
        case "test" -> {
          JsonValue expected = opObj.require("value");
          JsonValue actual = getAt(cur, tokens, 0);
          if (!expected.equals(actual)) {
            throw new ModException(
                "RFC 6902 test failed at op #" + i + " (" + path + ")");
          }
        }
        default -> throw new ModException("Unknown RFC 6902 op #" + i + ": " + op);
      }
    }
    return new ApplyResult(cur, touched, Collections.emptyList());
  }

  /** Applies an RFC 7396 JSON Merge Patch, warning whenever a patch replaces an entire array. */
  public static ApplyResult applyRfc7396(JsonValue target, JsonValue patch) {
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(patch, "patch");
    Set<String> touched = new LinkedHashSet<>();
    List<String> warnings = new ArrayList<>();
    JsonValue out = mergeInternal(target, patch, "", touched, warnings);
    return new ApplyResult(out, touched, warnings);
  }

  /**
   * Applies a keyed record-level patch (matching {@code PatchSpec}): either {@code {"patch":
   * "<key>", "set": { ... }}} or {@code {"entries": {"<key>": { ... }, ...}}}.
   */
  public static ApplyResult applyRecordPatch(JsonObject target, JsonObject patch) {
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(patch, "patch");
    JsonValue cur = target;
    Set<String> touched = new LinkedHashSet<>();
    if (patch.containsKey("entries")) {
      JsonObject entries = patch.getObject("entries");
      for (Map.Entry<String, JsonValue> e : entries.entries()) {
        cur = applySingleRecordSet(cur.asObject(), e.getKey(), e.getValue().asObject(), touched);
      }
    } else if (patch.containsKey("patch") && patch.containsKey("set")) {
      cur =
          applySingleRecordSet(
              cur.asObject(), patch.getString("patch"), patch.getObject("set"), touched);
    } else {
      throw new ModException("record_patch must contain either {patch, set} or {entries}");
    }
    return new ApplyResult(cur, touched, Collections.emptyList());
  }

  private static JsonObject applySingleRecordSet(
      JsonObject target, String recordKey, JsonObject setFields, Set<String> touched) {
    JsonValue existing = target.get(recordKey);
    if (existing == null || !existing.isObject()) {
      throw new ModException("record_patch target record not found (or not an object): " + recordKey);
    }
    JsonObject.Builder recBuilder = JsonObject.builder();
    for (Map.Entry<String, JsonValue> e : existing.asObject().entries()) {
      recBuilder.put(e.getKey(), e.getValue());
    }
    String basePtr = "/" + escapeToken(recordKey);
    for (Map.Entry<String, JsonValue> e : setFields.entries()) {
      recBuilder.putOrReplace(e.getKey(), e.getValue());
      touched.add(basePtr + "/" + escapeToken(e.getKey()));
    }
    JsonObject.Builder root = JsonObject.builder();
    for (Map.Entry<String, JsonValue> e : target.entries()) {
      root.put(e.getKey(), e.getValue());
    }
    root.putOrReplace(recordKey, recBuilder.build());
    return root.build();
  }

  private static JsonValue mergeInternal(
      JsonValue target,
      JsonValue patch,
      String pointer,
      Set<String> touched,
      List<String> warnings) {
    if (!(patch instanceof JsonObject patchObj)) {
      if (target instanceof JsonArray || patch instanceof JsonArray) {
        warnings.add("RFC 7396 merge patch replaced entire array at " + (pointer.isEmpty() ? "/" : pointer));
      }
      touched.add(pointer);
      return patch;
    }
    JsonObject baseObj = target instanceof JsonObject o ? o : JsonObject.empty();
    JsonObject.Builder b = JsonObject.builder();
    for (Map.Entry<String, JsonValue> e : baseObj.entries()) {
      b.put(e.getKey(), e.getValue());
    }
    JsonObject resultObj = b.build();
    JsonObject.Builder next = JsonObject.builder();
    for (Map.Entry<String, JsonValue> e : resultObj.entries()) {
      JsonValue pv = patchObj.get(e.getKey());
      if (pv == null) {
        next.put(e.getKey(), e.getValue());
      } else if (pv instanceof JsonNull) {
        touched.add(pointer + "/" + escapeToken(e.getKey()));
        // RFC 7396: null deletes the member.
      } else {
        next.put(
            e.getKey(),
            mergeInternal(
                e.getValue(), pv, pointer + "/" + escapeToken(e.getKey()), touched, warnings));
      }
    }
    for (Map.Entry<String, JsonValue> e : patchObj.entries()) {
      if (!resultObj.containsKey(e.getKey()) && !(e.getValue() instanceof JsonNull)) {
        next.put(
            e.getKey(),
            mergeInternal(
                JsonObject.empty(),
                e.getValue(),
                pointer + "/" + escapeToken(e.getKey()),
                touched,
                warnings));
      }
    }
    return next.build();
  }

  private static JsonValue getAt(JsonValue node, List<String> tokens, int idx) {
    if (idx == tokens.size()) {
      return node;
    }
    String tok = tokens.get(idx);
    if (node instanceof JsonObject obj) {
      JsonValue child = obj.get(tok);
      if (child == null) {
        throw new ModException("JSON Pointer key not found: " + tok);
      }
      return getAt(child, tokens, idx + 1);
    }
    if (node instanceof JsonArray arr) {
      int i = parseArrayIndex(tok, arr.size(), false);
      return getAt(arr.get(i), tokens, idx + 1);
    }
    throw new ModException("Cannot traverse scalar with JSON Pointer token: " + tok);
  }

  private static JsonValue addAt(JsonValue node, List<String> tokens, int idx, JsonValue val) {
    if (idx == tokens.size()) {
      return val;
    }
    String tok = tokens.get(idx);
    boolean last = idx == tokens.size() - 1;
    if (node instanceof JsonObject obj) {
      JsonObject.Builder b = JsonObject.builder();
      for (Map.Entry<String, JsonValue> e : obj.entries()) {
        b.put(e.getKey(), e.getValue());
      }
      if (last) {
        b.putOrReplace(tok, val);
      } else {
        JsonValue child = obj.get(tok);
        if (child == null) {
          throw new ModException("JSON Pointer parent key missing: " + tok);
        }
        b.putOrReplace(tok, addAt(child, tokens, idx + 1, val));
      }
      return b.build();
    }
    if (node instanceof JsonArray arr) {
      JsonArray.Builder b = JsonArray.builder();
      if (last) {
        int pos = "-".equals(tok) ? arr.size() : parseArrayIndex(tok, arr.size(), true);
        for (int i = 0; i < arr.size(); i++) {
          if (i == pos) {
            b.add(val);
          }
          b.add(arr.get(i));
        }
        if (pos == arr.size()) {
          b.add(val);
        }
      } else {
        int pos = parseArrayIndex(tok, arr.size(), false);
        for (int i = 0; i < arr.size(); i++) {
          b.add(i == pos ? addAt(arr.get(i), tokens, idx + 1, val) : arr.get(i));
        }
      }
      return b.build();
    }
    throw new ModException("Cannot add into scalar at token: " + tok);
  }

  private record Removed(JsonValue value, JsonValue removed) {}

  private static Removed removeAt(JsonValue node, List<String> tokens, int idx) {
    String tok = tokens.get(idx);
    boolean last = idx == tokens.size() - 1;
    if (node instanceof JsonObject obj) {
      if (!obj.containsKey(tok)) {
        throw new ModException("JSON Pointer key missing for remove: " + tok);
      }
      JsonObject.Builder b = JsonObject.builder();
      JsonValue removed = null;
      for (Map.Entry<String, JsonValue> e : obj.entries()) {
        if (e.getKey().equals(tok)) {
          if (last) {
            removed = e.getValue();
          } else {
            Removed r = removeAt(e.getValue(), tokens, idx + 1);
            b.put(e.getKey(), r.value);
            removed = r.removed;
          }
        } else {
          b.put(e.getKey(), e.getValue());
        }
      }
      return new Removed(b.build(), removed);
    }
    if (node instanceof JsonArray arr) {
      int pos = parseArrayIndex(tok, arr.size(), false);
      JsonArray.Builder b = JsonArray.builder();
      JsonValue removed = null;
      for (int i = 0; i < arr.size(); i++) {
        if (i == pos) {
          if (last) {
            removed = arr.get(i);
          } else {
            Removed r = removeAt(arr.get(i), tokens, idx + 1);
            b.add(r.value);
            removed = r.removed;
          }
        } else {
          b.add(arr.get(i));
        }
      }
      return new Removed(b.build(), removed);
    }
    throw new ModException("Cannot remove from scalar at token: " + tok);
  }

  private static JsonValue replaceAt(JsonValue node, List<String> tokens, int idx, JsonValue val) {
    if (idx == tokens.size()) {
      return val;
    }
    String tok = tokens.get(idx);
    boolean last = idx == tokens.size() - 1;
    if (node instanceof JsonObject obj) {
      if (!obj.containsKey(tok)) {
        throw new ModException("JSON Pointer key missing for replace: " + tok);
      }
      JsonObject.Builder b = JsonObject.builder();
      for (Map.Entry<String, JsonValue> e : obj.entries()) {
        if (e.getKey().equals(tok)) {
          b.put(tok, last ? val : replaceAt(e.getValue(), tokens, idx + 1, val));
        } else {
          b.put(e.getKey(), e.getValue());
        }
      }
      return b.build();
    }
    if (node instanceof JsonArray arr) {
      int pos = parseArrayIndex(tok, arr.size(), false);
      JsonArray.Builder b = JsonArray.builder();
      for (int i = 0; i < arr.size(); i++) {
        b.add(
            i == pos
                ? (last ? val : replaceAt(arr.get(i), tokens, idx + 1, val))
                : arr.get(i));
      }
      return b.build();
    }
    throw new ModException("Cannot replace in scalar at token: " + tok);
  }

  static List<String> parsePointer(String pointer) {
    Objects.requireNonNull(pointer, "pointer");
    if (pointer.isEmpty()) {
      return Collections.emptyList();
    }
    if (pointer.charAt(0) != '/') {
      throw new ModException("Invalid RFC 6901 JSON Pointer (must start with '/'): " + pointer);
    }
    String[] raw = pointer.substring(1).split("/", -1);
    List<String> out = new ArrayList<>(raw.length);
    for (String seg : raw) {
      out.add(unescapeToken(seg));
    }
    return out;
  }

  private static String unescapeToken(String tok) {
    if (tok.indexOf('~') < 0) {
      return tok;
    }
    StringBuilder sb = new StringBuilder(tok.length());
    for (int i = 0; i < tok.length(); i++) {
      char c = tok.charAt(i);
      if (c == '~') {
        if (i + 1 >= tok.length()) {
          throw new ModException("Trailing '~' in JSON Pointer token: " + tok);
        }
        char n = tok.charAt(++i);
        if (n == '0') {
          sb.append('~');
        } else if (n == '1') {
          sb.append('/');
        } else {
          throw new ModException("Invalid JSON Pointer escape '~" + n + "'");
        }
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  private static String escapeToken(String tok) {
    return tok.replace("~", "~0").replace("/", "~1");
  }

  private static int parseArrayIndex(String tok, int size, boolean allowEnd) {
    if (tok.isEmpty() || (tok.length() > 1 && tok.charAt(0) == '0')) {
      throw new ModException("Invalid JSON array index: " + tok);
    }
    int idx = 0;
    for (int i = 0; i < tok.length(); i++) {
      char c = tok.charAt(i);
      if (c < '0' || c > '9') {
        throw new ModException("Invalid JSON array index: " + tok);
      }
      idx = idx * 10 + (c - '0');
      if (idx > size) {
        break;
      }
    }
    int max = allowEnd ? size : size - 1;
    if (idx < 0 || idx > max) {
      throw new ModException("JSON array index out of bounds: " + tok + " (size " + size + ")");
    }
    return idx;
  }

  private static boolean isProperPrefix(String prefix, String full) {
    if (prefix.isEmpty()) {
      return !full.isEmpty();
    }
    return full.startsWith(prefix + "/");
  }
}
