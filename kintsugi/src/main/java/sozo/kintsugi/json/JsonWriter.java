package sozo.kintsugi.json;

import java.io.Flushable;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Streaming RFC 8259 JSON writer supporting canonical 2-space indentation, compact output, and
 * single-line subtrees for uniform records/arrays.
 *
 * <p>Rejects duplicate object keys, multiple root values, and lone UTF-16 surrogates. Uses only LF
 * line endings and RFC 8785 §3.2.2.2 string escaping.
 */
public final class JsonWriter implements AutoCloseable, Flushable {
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private enum Kind {
    EMPTY_OBJECT,
    NONEMPTY_OBJECT,
    DANGLING_NAME,
    EMPTY_ARRAY,
    NONEMPTY_ARRAY
  }

  private static final class Scope {
    Kind kind;
    final boolean startedSingleLine;
    final Set<String> seenKeys;

    Scope(Kind kind, boolean startedSingleLine, boolean trackKeys) {
      this.kind = kind;
      this.startedSingleLine = startedSingleLine;
      this.seenKeys = trackKeys ? new HashSet<>() : null;
    }
  }

  private final Writer out;
  private final String indent;
  private final boolean pretty;
  private final List<Scope> stack = new ArrayList<>();
  private int singleLineDepth;
  private boolean rootWritten;
  private boolean closed;

  public JsonWriter(Writer out, boolean pretty) {
    this(out, pretty ? "  " : "");
  }

  public JsonWriter(Writer out, String indent) {
    this.out = Objects.requireNonNull(out, "out");
    this.indent = Objects.requireNonNull(indent, "indent");
    this.pretty = !indent.isEmpty();
  }

  public JsonWriter beginObject() throws IOException {
    return openObject(false);
  }

  /** Starts an object whose entire subtree renders on a single line (no embedded newlines). */
  public JsonWriter beginSingleLineObject() throws IOException {
    return openObject(true);
  }

  private JsonWriter openObject(boolean singleLine) throws IOException {
    checkOpen();
    beforeValue();
    if (singleLine) {
      singleLineDepth++;
    }
    stack.add(new Scope(Kind.EMPTY_OBJECT, singleLine, true));
    out.write('{');
    return this;
  }

  public JsonWriter endObject() throws IOException {
    checkOpen();
    Scope top = popScope(Kind.EMPTY_OBJECT, Kind.NONEMPTY_OBJECT, "object");
    if (top.kind == Kind.NONEMPTY_OBJECT && isMultiline()) {
      writeNewlineAndIndent();
    }
    out.write('}');
    if (top.startedSingleLine) {
      singleLineDepth--;
    }
    if (stack.isEmpty()) {
      rootWritten = true;
    }
    return this;
  }

  public JsonWriter beginArray() throws IOException {
    return openArray(false);
  }

  /** Starts an array whose entire subtree renders on a single line (no embedded newlines). */
  public JsonWriter beginSingleLineArray() throws IOException {
    return openArray(true);
  }

  private JsonWriter openArray(boolean singleLine) throws IOException {
    checkOpen();
    beforeValue();
    if (singleLine) {
      singleLineDepth++;
    }
    stack.add(new Scope(Kind.EMPTY_ARRAY, singleLine, false));
    out.write('[');
    return this;
  }

  public JsonWriter endArray() throws IOException {
    checkOpen();
    Scope top = popScope(Kind.EMPTY_ARRAY, Kind.NONEMPTY_ARRAY, "array");
    if (top.kind == Kind.NONEMPTY_ARRAY && isMultiline()) {
      writeNewlineAndIndent();
    }
    out.write(']');
    if (top.startedSingleLine) {
      singleLineDepth--;
    }
    if (stack.isEmpty()) {
      rootWritten = true;
    }
    return this;
  }

  public JsonWriter name(String name) throws IOException {
    checkOpen();
    Objects.requireNonNull(name, "name");
    JsonString.validateScalarValues(name);
    if (stack.isEmpty()) {
      throw new JsonException("Cannot write property name outside an object");
    }
    Scope top = stack.get(stack.size() - 1);
    if (top.kind == Kind.NONEMPTY_OBJECT) {
      out.write(',');
      if (isSingleLinePretty()) {
        out.write(' ');
      }
    } else if (top.kind != Kind.EMPTY_OBJECT) {
      throw new JsonException("Cannot write property name in state " + top.kind);
    }
    if (!top.seenKeys.add(name)) {
      throw new JsonException("Duplicate JSON object key: \"" + name + "\"");
    }
    if (isMultiline()) {
      writeNewlineAndIndent();
    }
    writeEscapedString(out, name);
    out.write(pretty ? ": " : ":");
    top.kind = Kind.DANGLING_NAME;
    return this;
  }

  public JsonWriter value(String value) throws IOException {
    if (value == null) {
      return nullValue();
    }
    checkOpen();
    JsonString.validateScalarValues(value);
    beforeValue();
    writeEscapedString(out, value);
    afterScalar();
    return this;
  }

  public JsonWriter value(long value) throws IOException {
    checkOpen();
    beforeValue();
    out.write(Long.toString(value));
    afterScalar();
    return this;
  }

  public JsonWriter value(boolean value) throws IOException {
    checkOpen();
    beforeValue();
    out.write(value ? "true" : "false");
    afterScalar();
    return this;
  }

  public JsonWriter nullValue() throws IOException {
    checkOpen();
    beforeValue();
    out.write("null");
    afterScalar();
    return this;
  }

  /** Writes {@code value} recursively in UTF-16 sorted key order, honoring single-line hints. */
  public JsonWriter value(JsonValue value) throws IOException {
    return writeValue(value, true, 0);
  }

  JsonWriter writeValue(JsonValue value, boolean honorHints, int maxInlineWidth)
      throws IOException {
    if (value == null || value instanceof JsonNull) {
      return nullValue();
    }
    if (value instanceof JsonBool b) {
      return value(b.value());
    }
    if (value instanceof JsonInt i) {
      return value(i.value());
    }
    if (value instanceof JsonString s) {
      return value(s.value());
    }
    if (value instanceof JsonArray a) {
      boolean inline = shouldInlineArray(a, honorHints, maxInlineWidth);
      openArray(inline);
      for (int i = 0; i < a.size(); i++) {
        writeValue(a.get(i), honorHints, maxInlineWidth);
      }
      return endArray();
    }
    JsonObject o = (JsonObject) value;
    boolean inline = shouldInlineObject(o, honorHints, maxInlineWidth);
    openObject(inline);
    for (Map.Entry<String, JsonValue> e : o.entries()) {
      name(e.getKey());
      writeValue(e.getValue(), honorHints, maxInlineWidth);
    }
    return endObject();
  }

  private boolean shouldInlineArray(JsonArray a, boolean honorHints, int maxInlineWidth) {
    if (singleLineDepth > 0 || !pretty || a.isEmpty()) {
      return false;
    }
    if (honorHints && a.preferSingleLine()) {
      return true;
    }
    if (maxInlineWidth > 0 && a.isFlat()) {
      return measureSingleLine(a, maxInlineWidth) <= maxInlineWidth;
    }
    return false;
  }

  private boolean shouldInlineObject(JsonObject o, boolean honorHints, int maxInlineWidth) {
    if (singleLineDepth > 0 || !pretty || o.isEmpty()) {
      return false;
    }
    if (honorHints && o.preferSingleLine()) {
      return true;
    }
    if (maxInlineWidth > 0 && o.isFlat()) {
      return measureSingleLine(o, maxInlineWidth) <= maxInlineWidth;
    }
    return false;
  }

  private static int measureSingleLine(JsonValue v, int limit) {
    if (v instanceof JsonNull) {
      return 4;
    }
    if (v instanceof JsonBool b) {
      return b.value() ? 4 : 5;
    }
    if (v instanceof JsonInt i) {
      return Long.toString(i.value()).length();
    }
    if (v instanceof JsonString s) {
      return measureEscapedString(s.value(), limit);
    }
    if (v instanceof JsonArray a) {
      int total = 2;
      for (int i = 0; i < a.size(); i++) {
        if (i > 0) {
          total += 2; // ", "
        }
        total += measureSingleLine(a.get(i), limit - total);
        if (total > limit) {
          return total;
        }
      }
      return total;
    }
    JsonObject o = (JsonObject) v;
    int total = 2;
    boolean first = true;
    for (Map.Entry<String, JsonValue> e : o.entries()) {
      if (!first) {
        total += 2; // ", "
      }
      first = false;
      total += measureEscapedString(e.getKey(), limit - total) + 2; // ": "
      total += measureSingleLine(e.getValue(), limit - total);
      if (total > limit) {
        return total;
      }
    }
    return total;
  }

  private static int measureEscapedString(String s, int limit) {
    int total = 2;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"' || c == '\\' || c == '\b' || c == '\f' || c == '\n' || c == '\r' || c == '\t') {
        total += 2;
      } else if (c < 0x20) {
        total += 6;
      } else {
        total += 1;
      }
      if (total > limit) {
        return total;
      }
    }
    return total;
  }

  /** Writes a raw LF character (typically once after completing the root value). */
  public JsonWriter trailingNewline() throws IOException {
    checkOpen();
    if (!stack.isEmpty() || !rootWritten) {
      throw new JsonException("Trailing newline is only valid after a complete root value");
    }
    out.write('\n');
    return this;
  }

  @Override
  public void flush() throws IOException {
    checkOpen();
    out.flush();
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try {
      out.close();
    } finally {
      if (!stack.isEmpty()) {
        throw new JsonException("Incomplete JSON document on close (depth=" + stack.size() + ")");
      }
    }
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("JsonWriter is closed");
    }
  }

  private boolean isMultiline() {
    return pretty && singleLineDepth == 0;
  }

  private boolean isSingleLinePretty() {
    return pretty && singleLineDepth > 0;
  }

  private void beforeValue() throws IOException {
    if (stack.isEmpty()) {
      if (rootWritten) {
        throw new JsonException("JSON document must contain only a single root value");
      }
      return;
    }
    Scope top = stack.get(stack.size() - 1);
    switch (top.kind) {
      case EMPTY_ARRAY -> {
        top.kind = Kind.NONEMPTY_ARRAY;
        if (isMultiline()) {
          writeNewlineAndIndent();
        }
      }
      case NONEMPTY_ARRAY -> {
        out.write(',');
        if (isMultiline()) {
          writeNewlineAndIndent();
        } else if (pretty) {
          out.write(' ');
        }
      }
      case DANGLING_NAME -> top.kind = Kind.NONEMPTY_OBJECT;
      default -> throw new JsonException("Expected property name before value in " + top.kind);
    }
  }

  private void afterScalar() {
    if (stack.isEmpty()) {
      rootWritten = true;
    }
  }

  private Scope popScope(Kind empty, Kind nonEmpty, String label) {
    if (stack.isEmpty()) {
      throw new JsonException("No open JSON " + label + " to close");
    }
    Scope top = stack.remove(stack.size() - 1);
    if (top.kind != empty && top.kind != nonEmpty) {
      throw new JsonException("Cannot close JSON " + label + " in state " + top.kind);
    }
    return top;
  }

  private void writeNewlineAndIndent() throws IOException {
    out.write('\n');
    for (int i = 0; i < stack.size(); i++) {
      out.write(indent);
    }
  }

  static void writeEscapedString(Writer out, String s) throws IOException {
    out.write('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.write("\\\"");
        case '\\' -> out.write("\\\\");
        case '\b' -> out.write("\\b");
        case '\f' -> out.write("\\f");
        case '\n' -> out.write("\\n");
        case '\r' -> out.write("\\r");
        case '\t' -> out.write("\\t");
        default -> {
          if (c < 0x20) {
            out.write("\\u00");
            out.write(HEX[(c >>> 4) & 0xF]);
            out.write(HEX[c & 0xF]);
          } else {
            out.write(c);
          }
        }
      }
    }
    out.write('"');
  }
}
