package sozo.kintsugi.json;

import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Strict streaming RFC 8259 JSON pull parser implementing Kintsugi's canonical subset:
 *
 * <ul>
 *   <li>Rejects leading UTF-8 BOM ({@code U+FEFF}), comments, and non-RFC-8259 whitespace.
 *   <li>Rejects trailing/leading/duplicate commas, missing/extra colons, and trailing garbage.
 *   <li>Rejects duplicate object keys (including after Unicode escape decoding).
 *   <li>Rejects fractions, exponents, leading zeros, leading {@code +}, and int64 overflow.
 *   <li>Rejects unescaped control characters ({@code < 0x20}), invalid escapes, and lone surrogates.
 *   <li>Performs zero coercion between strings and integers.
 * </ul>
 */
public final class JsonReader implements AutoCloseable {
  public static final int DEFAULT_MAX_DEPTH = 512;

  public enum Token {
    BEGIN_OBJECT,
    END_OBJECT,
    BEGIN_ARRAY,
    END_ARRAY,
    NAME,
    STRING,
    INT,
    BOOLEAN,
    NULL,
    END_DOCUMENT
  }

  private enum State {
    DOC_START,
    DOC_END,
    ARRAY_FIRST,
    ARRAY_NEXT,
    OBJ_FIRST,
    OBJ_NEXT,
    OBJ_VALUE
  }

  private static final class Frame {
    State state;
    final Set<String> seenKeys;

    Frame(State state, boolean isObject) {
      this.state = state;
      this.seenKeys = isObject ? new HashSet<>() : null;
    }
  }

  private final Reader in;
  private final int maxDepth;
  private final char[] buf = new char[8192];
  private final StringBuilder scratch = new StringBuilder(64);
  private final List<Frame> stack = new ArrayList<>();

  private int bufPos;
  private int bufLen;
  private int line = 1;
  private int column = 1;
  private long offset;
  private int lastLine = 1;
  private int lastColumn = 1;
  private long lastOffset;
  private int pushed = -2;
  private boolean started;
  private boolean closed;

  private Token peeked;
  private String peekedString;
  private long peekedLong;
  private boolean peekedBool;
  private int tokenLine = 1;
  private int tokenColumn = 1;
  private long tokenOffset;

  public JsonReader(Reader in) {
    this(in, DEFAULT_MAX_DEPTH);
  }

  public JsonReader(Reader in, int maxDepth) {
    this.in = Objects.requireNonNull(in, "in");
    if (maxDepth < 1) {
      throw new IllegalArgumentException("maxDepth must be >= 1: " + maxDepth);
    }
    this.maxDepth = maxDepth;
    stack.add(new Frame(State.DOC_START, false));
  }

  public Token peek() throws IOException {
    checkOpen();
    if (peeked == null) {
      advance();
    }
    return peeked;
  }

  public boolean hasNext() throws IOException {
    Token t = peek();
    return t != Token.END_OBJECT && t != Token.END_ARRAY && t != Token.END_DOCUMENT;
  }

  public void beginObject() throws IOException {
    expect(Token.BEGIN_OBJECT);
  }

  public void endObject() throws IOException {
    expect(Token.END_OBJECT);
  }

  public void beginArray() throws IOException {
    expect(Token.BEGIN_ARRAY);
  }

  public void endArray() throws IOException {
    expect(Token.END_ARRAY);
  }

  public String nextName() throws IOException {
    expect(Token.NAME);
    return peekedString;
  }

  public String nextString() throws IOException {
    expect(Token.STRING);
    return peekedString;
  }

  public String nextNullableString() throws IOException {
    if (peek() == Token.NULL) {
      consume();
      return null;
    }
    return nextString();
  }

  public long nextLong() throws IOException {
    expect(Token.INT);
    return peekedLong;
  }

  public int nextInt() throws IOException {
    long v = nextLong();
    if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
      throw error("JSON integer out of 32-bit signed range: " + v);
    }
    return (int) v;
  }

  public boolean nextBoolean() throws IOException {
    expect(Token.BOOLEAN);
    return peekedBool;
  }

  public void nextNull() throws IOException {
    expect(Token.NULL);
  }

  /** Asserts that no non-whitespace tokens remain after the root value. */
  public void expectEnd() throws IOException {
    expect(Token.END_DOCUMENT);
  }

  /** Skips the next complete JSON value (scalar, array, or object). */
  public void skipValue() throws IOException {
    int depth = 0;
    do {
      Token t = peek();
      switch (t) {
        case BEGIN_OBJECT, BEGIN_ARRAY -> {
          consume();
          depth++;
        }
        case END_OBJECT, END_ARRAY -> {
          if (depth == 0) {
            throw error("Expected JSON value but found " + t);
          }
          consume();
          depth--;
        }
        case NAME, END_DOCUMENT -> throw error("Expected JSON value but found " + t);
        default -> consume();
      }
      if (depth > 0 && peek() == Token.NAME) {
        consume();
      }
    } while (depth > 0);
  }

  /** Reads the next complete JSON value into an immutable {@link JsonValue}. */
  public JsonValue readValue() throws IOException {
    Token t = peek();
    return switch (t) {
      case NULL -> {
        consume();
        yield JsonNull.INSTANCE;
      }
      case BOOLEAN -> {
        boolean b = peekedBool;
        consume();
        yield JsonBool.of(b);
      }
      case INT -> {
        long v = peekedLong;
        consume();
        yield new JsonInt(v);
      }
      case STRING -> {
        String s = peekedString;
        consume();
        yield new JsonString(s);
      }
      case BEGIN_ARRAY -> {
        consume();
        JsonArray.Builder b = JsonArray.builder();
        while (hasNext()) {
          b.add(readValue());
        }
        endArray();
        yield b.build();
      }
      case BEGIN_OBJECT -> {
        consume();
        TreeMap<String, JsonValue> map = new TreeMap<>();
        while (hasNext()) {
          String key = nextName();
          map.put(key, readValue());
        }
        endObject();
        yield JsonObject.fromTrustedSortedMap(map);
      }
      case END_OBJECT, END_ARRAY, NAME, END_DOCUMENT ->
          throw error("Expected JSON value but found " + t);
    };
  }

  /** 1-based line number of the current or most recently peeked token. */
  public int line() {
    return peeked != null ? tokenLine : line;
  }

  /** 1-based column number of the current or most recently peeked token. */
  public int column() {
    return peeked != null ? tokenColumn : column;
  }

  @Override
  public void close() throws IOException {
    if (!closed) {
      closed = true;
      in.close();
    }
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("JsonReader is closed");
    }
  }

  private void expect(Token expected) throws IOException {
    Token actual = peek();
    if (actual != expected) {
      throw error("Expected " + expected + " but found " + actual);
    }
    consume();
  }

  private void consume() {
    peeked = null;
  }

  private void advance() throws IOException {
    if (!started) {
      started = true;
      int first = readChar();
      if (first == 0xFEFF) {
        tokenLine = lastLine;
        tokenColumn = lastColumn;
        tokenOffset = lastOffset;
        throw error("UTF-8 BOM (U+FEFF) is not allowed");
      }
      if (first != -1) {
        pushBack(first);
      }
    }

    Frame top = stack.get(stack.size() - 1);
    switch (top.state) {
      case DOC_START -> {
        int c = nextNonWhitespace();
        if (c == -1) {
          throw errorAtCurrent("Empty JSON input");
        }
        top.state = State.DOC_END;
        readValueToken(c);
      }
      case DOC_END -> {
        int c = nextNonWhitespace();
        if (c == -1) {
          markCurrent();
          peeked = Token.END_DOCUMENT;
          return;
        }
        markLast();
        throw error("Trailing content after JSON value: " + describeChar(c));
      }
      case ARRAY_FIRST -> {
        int c = nextNonWhitespace();
        if (c == -1) {
          throw errorAtCurrent("Unterminated JSON array");
        }
        if (c == ']') {
          markLast();
          stack.remove(stack.size() - 1);
          peeked = Token.END_ARRAY;
          return;
        }
        top.state = State.ARRAY_NEXT;
        readValueToken(c);
      }
      case ARRAY_NEXT -> {
        int c = nextNonWhitespace();
        if (c == -1) {
          throw errorAtCurrent("Unterminated JSON array");
        }
        if (c == ']') {
          markLast();
          stack.remove(stack.size() - 1);
          peeked = Token.END_ARRAY;
          return;
        }
        if (c != ',') {
          markLast();
          throw error("Expected ',' or ']' in array but found " + describeChar(c));
        }
        int next = nextNonWhitespace();
        if (next == -1) {
          throw errorAtCurrent("Unterminated JSON array after ','");
        }
        if (next == ']') {
          markLast();
          throw error("Trailing comma in JSON array");
        }
        readValueToken(next);
      }
      case OBJ_FIRST -> {
        int c = nextNonWhitespace();
        if (c == -1) {
          throw errorAtCurrent("Unterminated JSON object");
        }
        if (c == '}') {
          markLast();
          stack.remove(stack.size() - 1);
          peeked = Token.END_OBJECT;
          return;
        }
        readMemberName(top, c);
      }
      case OBJ_NEXT -> {
        int c = nextNonWhitespace();
        if (c == -1) {
          throw errorAtCurrent("Unterminated JSON object");
        }
        if (c == '}') {
          markLast();
          stack.remove(stack.size() - 1);
          peeked = Token.END_OBJECT;
          return;
        }
        if (c != ',') {
          markLast();
          throw error("Expected ',' or '}' in object but found " + describeChar(c));
        }
        int next = nextNonWhitespace();
        if (next == -1) {
          throw errorAtCurrent("Unterminated JSON object after ','");
        }
        if (next == '}') {
          markLast();
          throw error("Trailing comma in JSON object");
        }
        readMemberName(top, next);
      }
      case OBJ_VALUE -> {
        int colon = nextNonWhitespace();
        if (colon != ':') {
          markLast();
          throw error("Expected ':' after object property name but found " + describeChar(colon));
        }
        int c = nextNonWhitespace();
        if (c == -1) {
          throw errorAtCurrent("Expected JSON value after ':'");
        }
        top.state = State.OBJ_NEXT;
        readValueToken(c);
      }
    }
  }

  private void readMemberName(Frame top, int firstChar) throws IOException {
    if (firstChar != '"') {
      markLast();
      throw error("Expected quoted object property name but found " + describeChar(firstChar));
    }
    markLast();
    String name = readQuotedString();
    if (!top.seenKeys.add(name)) {
      throw error("Duplicate JSON object key: \"" + name + "\"");
    }
    top.state = State.OBJ_VALUE;
    peeked = Token.NAME;
    peekedString = name;
  }

  private void readValueToken(int c) throws IOException {
    markLast();
    switch (c) {
      case '{' -> {
        checkDepth();
        stack.add(new Frame(State.OBJ_FIRST, true));
        peeked = Token.BEGIN_OBJECT;
      }
      case '[' -> {
        checkDepth();
        stack.add(new Frame(State.ARRAY_FIRST, false));
        peeked = Token.BEGIN_ARRAY;
      }
      case '"' -> {
        peekedString = readQuotedString();
        peeked = Token.STRING;
      }
      case 't' -> {
        expectLiteral("rue", "true");
        peekedBool = true;
        peeked = Token.BOOLEAN;
      }
      case 'f' -> {
        expectLiteral("alse", "false");
        peekedBool = false;
        peeked = Token.BOOLEAN;
      }
      case 'n' -> {
        expectLiteral("ull", "null");
        peeked = Token.NULL;
      }
      case '-' -> readIntegerToken(true);
      default -> {
        if (c >= '0' && c <= '9') {
          pushBack(c);
          readIntegerToken(false);
        } else {
          throw error("Unexpected character " + describeChar(c));
        }
      }
    }
  }

  private void checkDepth() {
    if (stack.size() > maxDepth) {
      throw error("JSON nesting depth exceeds maximum (" + maxDepth + ")");
    }
  }

  private void expectLiteral(String tail, String full) throws IOException {
    for (int i = 0; i < tail.length(); i++) {
      int c = readChar();
      if (c != tail.charAt(i)) {
        throw error("Invalid literal (expected '" + full + "')");
      }
    }
  }

  private void readIntegerToken(boolean negative) throws IOException {
    scratch.setLength(0);
    if (negative) {
      scratch.append('-');
    }
    int first = readChar();
    if (first == -1) {
      throw error("Unexpected EOF in integer literal");
    }
    if (first == '0') {
      scratch.append('0');
      int next = readChar();
      if (next >= '0' && next <= '9') {
        throw error("Leading zeros are not allowed in JSON integers");
      }
      if (next == '.' || next == 'e' || next == 'E') {
        throw error("Floating-point numbers and exponents are not allowed");
      }
      if (next != -1) {
        pushBack(next);
      }
    } else if (first >= '1' && first <= '9') {
      scratch.append((char) first);
      while (true) {
        int next = readChar();
        if (next >= '0' && next <= '9') {
          scratch.append((char) next);
        } else if (next == '.' || next == 'e' || next == 'E') {
          throw error("Floating-point numbers and exponents are not allowed");
        } else {
          if (next != -1) {
            pushBack(next);
          }
          break;
        }
      }
    } else {
      throw error("Invalid integer literal after '-'");
    }

    String text = scratch.toString();
    try {
      peekedLong = Long.parseLong(text);
    } catch (NumberFormatException e) {
      throw error("JSON integer out of 64-bit signed range: " + text);
    }
    peeked = Token.INT;
  }

  private String readQuotedString() throws IOException {
    scratch.setLength(0);
    while (true) {
      int c = readChar();
      if (c == -1) {
        throw error("Unterminated JSON string");
      }
      if (c == '"') {
        return scratch.toString();
      }
      char decoded;
      if (c == '\\') {
        int esc = readChar();
        if (esc == -1) {
          throw error("Unterminated escape sequence in JSON string");
        }
        decoded =
            switch (esc) {
              case '"' -> '"';
              case '\\' -> '\\';
              case '/' -> '/';
              case 'b' -> '\b';
              case 'f' -> '\f';
              case 'n' -> '\n';
              case 'r' -> '\r';
              case 't' -> '\t';
              case 'u' -> readHex4();
              default -> throw error("Invalid escape sequence \\" + describeChar(esc));
            };
      } else {
        if (c < 0x20) {
          markLast();
          throw error("Unescaped control character " + describeChar(c) + " in JSON string");
        }
        decoded = (char) c;
      }

      if (Character.isHighSurrogate(decoded)) {
        char low = readFollowingLowSurrogate();
        scratch.append(decoded).append(low);
      } else if (Character.isLowSurrogate(decoded)) {
        throw error("Unpaired low UTF-16 surrogate in JSON string");
      } else {
        scratch.append(decoded);
      }
    }
  }

  private char readFollowingLowSurrogate() throws IOException {
    int c = readChar();
    char low;
    if (c == '\\') {
      int esc = readChar();
      if (esc != 'u') {
        throw error("Unpaired high UTF-16 surrogate in JSON string");
      }
      low = readHex4();
    } else if (c != -1 && c != '"' && c >= 0x20) {
      low = (char) c;
    } else {
      throw error("Unpaired high UTF-16 surrogate in JSON string");
    }
    if (!Character.isLowSurrogate(low)) {
      throw error("Unpaired high UTF-16 surrogate in JSON string");
    }
    return low;
  }

  private char readHex4() throws IOException {
    int code = 0;
    for (int i = 0; i < 4; i++) {
      int c = readChar();
      int d = (c >= 0) ? Character.digit(c, 16) : -1;
      if (d < 0) {
        throw error("Invalid \\uXXXX hex escape in JSON string");
      }
      code = (code << 4) | d;
    }
    return (char) code;
  }

  private int nextNonWhitespace() throws IOException {
    while (true) {
      int c = readChar();
      if (c == -1) {
        return -1;
      }
      if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
        return c;
      }
    }
  }

  private int readChar() throws IOException {
    lastLine = line;
    lastColumn = column;
    lastOffset = offset;
    int c;
    if (pushed != -2) {
      c = pushed;
      pushed = -2;
    } else {
      if (bufPos >= bufLen) {
        int n = in.read(buf, 0, buf.length);
        if (n <= 0) {
          return -1;
        }
        bufLen = n;
        bufPos = 0;
      }
      c = buf[bufPos++];
    }
    offset++;
    if (c == '\n') {
      line++;
      column = 1;
    } else {
      column++;
    }
    return c;
  }

  private void pushBack(int c) {
    if (pushed != -2) {
      throw new IllegalStateException("Pushback buffer full");
    }
    pushed = c;
    line = lastLine;
    column = lastColumn;
    offset = lastOffset;
  }

  private void markLast() {
    tokenLine = lastLine;
    tokenColumn = lastColumn;
    tokenOffset = lastOffset;
  }

  private void markCurrent() {
    tokenLine = line;
    tokenColumn = column;
    tokenOffset = offset;
  }

  private JsonException error(String message) {
    return new JsonException(message, tokenLine, tokenColumn, tokenOffset);
  }

  private JsonException errorAtCurrent(String message) {
    return new JsonException(message, line, column, offset);
  }

  private static String describeChar(int c) {
    if (c == -1) {
      return "EOF";
    }
    if (c >= 0x20 && c <= 0x7E) {
      return "'" + (char) c + "'";
    }
    return String.format(Locale.ROOT, "U+%04X", c);
  }
}
