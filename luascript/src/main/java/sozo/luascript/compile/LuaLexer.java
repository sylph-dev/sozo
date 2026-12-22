package sozo.luascript.compile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import sozo.luascript.compile.LuaSourceAst.SourcePos;

/**
 * Zero-dependency lexer for the Lua 5.3 actor script subset, preserving {@code -- @block ...}
 * directives and recognizing legacy emitted block header comments.
 */
public final class LuaLexer {

  /** Token categories emitted by {@link LuaLexer}. */
  public enum TokenKind {
    EOF,
    IDENT,
    INT,
    FLOAT,
    STRING,
    DIRECTIVE,
    BLOCK_HEADER_COMMENT,

    // Keywords (Lua 5.3)
    AND,
    BREAK,
    DO,
    ELSE,
    ELSEIF,
    END,
    FALSE,
    FOR,
    FUNCTION,
    GOTO,
    IF,
    IN,
    LOCAL,
    NIL,
    NOT,
    OR,
    REPEAT,
    RETURN,
    THEN,
    TRUE,
    UNTIL,
    WHILE,

    // Operators and punctuation
    PLUS,
    MINUS,
    STAR,
    SLASH,
    IDIV,
    PERCENT,
    CARET,
    HASH,
    AMP,
    TILDE,
    PIPE,
    SHL,
    SHR,
    EQEQ,
    NE,
    LE,
    GE,
    LT,
    GT,
    EQ,
    LPAREN,
    RPAREN,
    LBRACE,
    RBRACE,
    LBRACKET,
    RBRACKET,
    DCOLON,
    SEMI,
    COLON,
    COMMA,
    DOT,
    CONCAT
  }

  /** Immutable lexical token. */
  public record Token(
      TokenKind kind, String text, long intValue, double floatValue, boolean hex, SourcePos pos) {
    public Token {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(text, "text");
      Objects.requireNonNull(pos, "pos");
    }

    public Token(TokenKind kind, String text, long intValue, boolean hex, SourcePos pos) {
      this(kind, text, intValue, 0.0, hex, pos);
    }

    static Token simple(TokenKind kind, String text, SourcePos pos) {
      return new Token(kind, text, 0L, 0.0, false, pos);
    }

    static Token integer(String text, long value, boolean hex, SourcePos pos) {
      return new Token(TokenKind.INT, text, value, 0.0, hex, pos);
    }

    static Token floatNum(String text, double value, SourcePos pos) {
      return new Token(TokenKind.FLOAT, text, 0L, value, false, pos);
    }
  }

  private static final Map<String, TokenKind> KEYWORDS = createKeywords();

  private final String sourceName;
  private final String source;
  private final int length;
  private int index;
  private int line = 1;
  private int column = 1;

  public LuaLexer(String sourceName, String source) {
    this.sourceName = Objects.requireNonNull(sourceName, "sourceName");
    this.source = Objects.requireNonNull(source, "source");
    this.length = source.length();
    if (this.length > 0 && this.source.charAt(0) == '\uFEFF') {
      this.index = 1;
    }
  }

  public static List<Token> tokenize(String sourceName, String source) {
    return new LuaLexer(sourceName, source).tokenize();
  }

  public static List<Token> tokenize(String source) {
    return tokenize("<input>", source);
  }

  /** Tokenizes the entire source string, terminating with an {@link TokenKind#EOF} token. */
  public List<Token> tokenize() {
    List<Token> tokens = new ArrayList<Token>();
    while (index < length) {
      char c = source.charAt(index);
      if (isWhitespace(c)) {
        skipWhitespace();
        continue;
      }

      if (c == '-' && peekChar(1) == '-') {
        Token commentTok = lexComment();
        if (commentTok != null) {
          tokens.add(commentTok);
        }
        continue;
      }

      SourcePos startPos = new SourcePos(line, column);

      if (c == '"' || c == '\'') {
        tokens.add(lexShortString(startPos));
        continue;
      }

      if (c == '[') {
        int sepLen = matchLongBracketOpen(index);
        if (sepLen >= 0) {
          String value = lexLongBracketContent(sepLen, startPos, "long string");
          tokens.add(Token.simple(TokenKind.STRING, value, startPos));
          continue;
        }
        advanceChar();
        tokens.add(Token.simple(TokenKind.LBRACKET, "[", startPos));
        continue;
      }

      if (isDigit(c)) {
        tokens.add(lexNumber(startPos));
        continue;
      }

      if (isIdentStart(c)) {
        tokens.add(lexIdentOrKeyword(startPos));
        continue;
      }

      tokens.add(lexOperatorOrPunct(startPos));
    }

    tokens.add(Token.simple(TokenKind.EOF, "", new SourcePos(line, column)));
    return Collections.unmodifiableList(tokens);
  }

  private void skipWhitespace() {
    while (index < length) {
      char c = source.charAt(index);
      if (c == '\r') {
        index++;
        if (index < length && source.charAt(index) == '\n') {
          index++;
        }
        line++;
        column = 1;
      } else if (c == '\n') {
        index++;
        line++;
        column = 1;
      } else if (c == ' ' || c == '\t' || c == '\f' || c == '\u000B') {
        index++;
        column++;
      } else {
        break;
      }
    }
  }

  private Token lexComment() {
    SourcePos startPos = new SourcePos(line, column);
    // Consume "--".
    advanceChar();
    advanceChar();

    if (index < length && source.charAt(index) == '[') {
      int sepLen = matchLongBracketOpen(index);
      if (sepLen >= 0) {
        lexLongBracketContent(sepLen, startPos, "long comment");
        return null;
      }
    }

    int textStart = index;
    while (index < length) {
      char c = source.charAt(index);
      if (c == '\r' || c == '\n') {
        break;
      }
      index++;
      column++;
    }
    String raw = source.substring(textStart, index);
    String trimmed = trimLeadingHorizontalWs(raw);

    if (startsWithDirectiveTag(trimmed)) {
      String rest = trimmed.substring("@block".length()).trim();
      return Token.simple(TokenKind.DIRECTIVE, rest, startPos);
    }

    if (looksLikeLegacyBlockHeaderPrefix(trimmed)) {
      return Token.simple(TokenKind.BLOCK_HEADER_COMMENT, trimmed.trim(), startPos);
    }

    return null;
  }

  private static boolean startsWithDirectiveTag(String s) {
    if (!s.startsWith("@block")) {
      return false;
    }
    int len = "@block".length();
    if (s.length() == len) {
      return true;
    }
    char next = s.charAt(len);
    return next == ' ' || next == '\t';
  }

  private static boolean looksLikeLegacyBlockHeaderPrefix(String s) {
    String[] prefixes = {"entity", "aux", "proc", "data", "raw"};
    for (int i = 0; i < prefixes.length; i++) {
      String p = prefixes[i];
      if (s.startsWith(p) && s.length() > p.length()) {
        char next = s.charAt(p.length());
        if (next == ' ' || next == '\t') {
          return true;
        }
      }
    }
    return false;
  }

  private int matchLongBracketOpen(int pos) {
    if (pos >= length || source.charAt(pos) != '[') {
      return -1;
    }
    int p = pos + 1;
    while (p < length && source.charAt(p) == '=') {
      p++;
    }
    if (p < length && source.charAt(p) == '[') {
      return p - pos - 1;
    }
    return -1;
  }

  private String lexLongBracketContent(int sepLen, SourcePos startPos, String what) {
    // Consume opening [=*[.
    for (int i = 0; i < sepLen + 2; i++) {
      advanceChar();
    }
    // Lua 5.3 drops a single immediately following newline.
    if (index < length) {
      char first = source.charAt(index);
      if (first == '\r' || first == '\n') {
        consumeNewline();
      }
    }

    StringBuilder sb = new StringBuilder();
    while (index < length) {
      char c = source.charAt(index);
      if (c == ']' && matchesLongBracketClose(index, sepLen)) {
        for (int i = 0; i < sepLen + 2; i++) {
          advanceChar();
        }
        return sb.toString();
      }
      if (c == '\r' || c == '\n') {
        consumeNewline();
        sb.append('\n');
      } else {
        sb.append(c);
        advanceChar();
      }
    }
    throw new LuaParseException(sourceName, startPos, "unterminated " + what);
  }

  private boolean matchesLongBracketClose(int pos, int sepLen) {
    if (pos + sepLen + 1 >= length || source.charAt(pos) != ']') {
      return false;
    }
    for (int i = 1; i <= sepLen; i++) {
      if (source.charAt(pos + i) != '=') {
        return false;
      }
    }
    return source.charAt(pos + sepLen + 1) == ']';
  }

  private Token lexShortString(SourcePos startPos) {
    char quote = advanceChar();
    StringBuilder sb = new StringBuilder();
    while (index < length) {
      char c = source.charAt(index);
      if (c == quote) {
        advanceChar();
        return Token.simple(TokenKind.STRING, sb.toString(), startPos);
      }
      if (c == '\r' || c == '\n') {
        throw new LuaParseException(sourceName, startPos, "unterminated string literal");
      }
      if (c == '\\') {
        SourcePos escPos = new SourcePos(line, column);
        advanceChar();
        if (index >= length) {
          throw new LuaParseException(sourceName, escPos, "unterminated escape sequence");
        }
        char esc = source.charAt(index);
        switch (esc) {
          case '"':
            sb.append('"');
            advanceChar();
            break;
          case '\'':
            sb.append('\'');
            advanceChar();
            break;
          case '\\':
            sb.append('\\');
            advanceChar();
            break;
          case 'n':
            sb.append('\n');
            advanceChar();
            break;
          case 'r':
            sb.append('\r');
            advanceChar();
            break;
          case 't':
            sb.append('\t');
            advanceChar();
            break;
          case 'a':
            sb.append('\u0007');
            advanceChar();
            break;
          case 'b':
            sb.append('\b');
            advanceChar();
            break;
          case 'f':
            sb.append('\f');
            advanceChar();
            break;
          case 'v':
            sb.append('\u000B');
            advanceChar();
            break;
          case 'x':
            advanceChar();
            sb.append(lexHexEscape(escPos));
            break;
          case 'z':
            advanceChar();
            skipWhitespace();
            break;
          case '\r':
          case '\n':
            consumeNewline();
            sb.append('\n');
            break;
          default:
            if (isDigit(esc)) {
              sb.append(lexDecimalEscape(escPos));
            } else {
              throw new LuaParseException(
                  sourceName, escPos, "invalid escape sequence '\\" + esc + "'");
            }
            break;
        }
      } else {
        sb.append(c);
        advanceChar();
      }
    }
    throw new LuaParseException(sourceName, startPos, "unterminated string literal");
  }

  private char lexHexEscape(SourcePos escPos) {
    if (index + 1 >= length) {
      throw new LuaParseException(sourceName, escPos, "hexadecimal escape requires 2 digits");
    }
    int hi = hexDigitValue(source.charAt(index));
    int lo = hexDigitValue(source.charAt(index + 1));
    if (hi < 0 || lo < 0) {
      throw new LuaParseException(sourceName, escPos, "invalid hexadecimal escape sequence");
    }
    advanceChar();
    advanceChar();
    return (char) ((hi << 4) | lo);
  }

  private char lexDecimalEscape(SourcePos escPos) {
    int value = 0;
    int count = 0;
    while (count < 3 && index < length && isDigit(source.charAt(index))) {
      value = value * 10 + (source.charAt(index) - '0');
      advanceChar();
      count++;
    }
    if (value > 255) {
      throw new LuaParseException(
          sourceName, escPos, "decimal escape out of byte range (0..255): \\" + value);
    }
    return (char) value;
  }

  private Token lexNumber(SourcePos startPos) {
    int startIdx = index;
    char c0 = source.charAt(index);
    if (c0 == '0' && (peekChar(1) == 'x' || peekChar(1) == 'X')) {
      advanceChar();
      advanceChar();
      int digitStart = index;
      while (index < length && isHexDigit(source.charAt(index))) {
        advanceChar();
      }
      if (index == digitStart) {
        throw new LuaParseException(sourceName, startPos, "malformed hexadecimal literal");
      }
      if (index < length && (isIdentPart(source.charAt(index)) || source.charAt(index) == '.')) {
        if (!(source.charAt(index) == '.' && peekChar(1) == '.')) {
          throw new LuaParseException(
              sourceName,
              startPos,
              "malformed hexadecimal literal near '" + source.charAt(index) + "'");
        }
      }
      String digits = source.substring(digitStart, index);
      String raw = source.substring(startIdx, index);
      try {
        long val = Long.parseUnsignedLong(digits, 16);
        return Token.integer(raw, val, true, startPos);
      } catch (NumberFormatException e) {
        throw new LuaParseException(
            sourceName, startPos, "hexadecimal literal overflows 64-bit integer: " + raw, e);
      }
    }

    while (index < length && isDigit(source.charAt(index))) {
      advanceChar();
    }
    if (index < length) {
      char next = source.charAt(index);
      if (next == '.' && peekChar(1) != '.') {
        return lexDecimalFloat(startIdx, startPos);
      }
      if (isIdentStart(next)) {
        throw new LuaParseException(
            sourceName, startPos, "malformed numeric literal near '" + next + "'");
      }
    }
    String raw = source.substring(startIdx, index);
    try {
      long val = Long.parseUnsignedLong(raw, 10);
      return Token.integer(raw, val, false, startPos);
    } catch (NumberFormatException e) {
      throw new LuaParseException(
          sourceName, startPos, "integer literal overflows 64-bit integer: " + raw, e);
    }
  }

  private Token lexDecimalFloat(int startIdx, SourcePos startPos) {
    advanceChar();
    while (index < length && isDigit(source.charAt(index))) {
      advanceChar();
    }
    if (index < length) {
      char next = source.charAt(index);
      if ((next == '.' && peekChar(1) != '.') || isIdentStart(next)) {
        throw new LuaParseException(
            sourceName, startPos, "malformed floating-point literal near '" + next + "'");
      }
    }
    String raw = source.substring(startIdx, index);
    try {
      double val = Double.parseDouble(raw);
      return Token.floatNum(raw, val, startPos);
    } catch (NumberFormatException e) {
      throw new LuaParseException(
          sourceName, startPos, "malformed floating-point literal: " + raw, e);
    }
  }

  private Token lexIdentOrKeyword(SourcePos startPos) {
    int startIdx = index;
    while (index < length && isIdentPart(source.charAt(index))) {
      advanceChar();
    }
    String word = source.substring(startIdx, index);
    TokenKind kw = KEYWORDS.get(word);
    return Token.simple(kw != null ? kw : TokenKind.IDENT, word, startPos);
  }

  private Token lexOperatorOrPunct(SourcePos startPos) {
    char c = advanceChar();
    char n = index < length ? source.charAt(index) : '\0';
    switch (c) {
      case '+':
        return Token.simple(TokenKind.PLUS, "+", startPos);
      case '-':
        return Token.simple(TokenKind.MINUS, "-", startPos);
      case '*':
        return Token.simple(TokenKind.STAR, "*", startPos);
      case '/':
        if (n == '/') {
          advanceChar();
          return Token.simple(TokenKind.IDIV, "//", startPos);
        }
        return Token.simple(TokenKind.SLASH, "/", startPos);
      case '%':
        return Token.simple(TokenKind.PERCENT, "%", startPos);
      case '^':
        return Token.simple(TokenKind.CARET, "^", startPos);
      case '#':
        return Token.simple(TokenKind.HASH, "#", startPos);
      case '&':
        return Token.simple(TokenKind.AMP, "&", startPos);
      case '|':
        return Token.simple(TokenKind.PIPE, "|", startPos);
      case '~':
        if (n == '=') {
          advanceChar();
          return Token.simple(TokenKind.NE, "~=", startPos);
        }
        return Token.simple(TokenKind.TILDE, "~", startPos);
      case '<':
        if (n == '<') {
          advanceChar();
          return Token.simple(TokenKind.SHL, "<<", startPos);
        }
        if (n == '=') {
          advanceChar();
          return Token.simple(TokenKind.LE, "<=", startPos);
        }
        return Token.simple(TokenKind.LT, "<", startPos);
      case '>':
        if (n == '>') {
          advanceChar();
          return Token.simple(TokenKind.SHR, ">>", startPos);
        }
        if (n == '=') {
          advanceChar();
          return Token.simple(TokenKind.GE, ">=", startPos);
        }
        return Token.simple(TokenKind.GT, ">", startPos);
      case '=':
        if (n == '=') {
          advanceChar();
          return Token.simple(TokenKind.EQEQ, "==", startPos);
        }
        return Token.simple(TokenKind.EQ, "=", startPos);
      case '(':
        return Token.simple(TokenKind.LPAREN, "(", startPos);
      case ')':
        return Token.simple(TokenKind.RPAREN, ")", startPos);
      case '{':
        return Token.simple(TokenKind.LBRACE, "{", startPos);
      case '}':
        return Token.simple(TokenKind.RBRACE, "}", startPos);
      case ']':
        return Token.simple(TokenKind.RBRACKET, "]", startPos);
      case ':':
        if (n == ':') {
          advanceChar();
          return Token.simple(TokenKind.DCOLON, "::", startPos);
        }
        return Token.simple(TokenKind.COLON, ":", startPos);
      case ';':
        return Token.simple(TokenKind.SEMI, ";", startPos);
      case ',':
        return Token.simple(TokenKind.COMMA, ",", startPos);
      case '.':
        if (n == '.') {
          advanceChar();
          if (index < length && source.charAt(index) == '.') {
            throw new LuaParseException(
                sourceName, startPos, "vararg '...' is not supported in actor subset");
          }
          return Token.simple(TokenKind.CONCAT, "..", startPos);
        }
        if (isDigit(n)) {
          return lexDecimalFloat(index - 1, startPos);
        }
        return Token.simple(TokenKind.DOT, ".", startPos);
      default:
        throw new LuaParseException(
            sourceName, startPos, String.format("unexpected character '%c' (0x%02X)", c, (int) c));
    }
  }

  private char peekChar(int offset) {
    int p = index + offset;
    return p < length ? source.charAt(p) : '\0';
  }

  private char advanceChar() {
    char c = source.charAt(index++);
    column++;
    return c;
  }

  private void consumeNewline() {
    char c = source.charAt(index++);
    if (c == '\r' && index < length && source.charAt(index) == '\n') {
      index++;
    }
    line++;
    column = 1;
  }

  private static String trimLeadingHorizontalWs(String s) {
    int i = 0;
    while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) {
      i++;
    }
    return i == 0 ? s : s.substring(i);
  }

  private static boolean isWhitespace(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\f' || c == '\u000B';
  }

  private static boolean isDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isHexDigit(char c) {
    return hexDigitValue(c) >= 0;
  }

  private static int hexDigitValue(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
      return 10 + (c - 'a');
    }
    if (c >= 'A' && c <= 'F') {
      return 10 + (c - 'A');
    }
    return -1;
  }

  private static boolean isIdentStart(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
  }

  private static boolean isIdentPart(char c) {
    return isIdentStart(c) || isDigit(c);
  }

  private static Map<String, TokenKind> createKeywords() {
    Map<String, TokenKind> kw = new HashMap<String, TokenKind>();
    kw.put("and", TokenKind.AND);
    kw.put("break", TokenKind.BREAK);
    kw.put("do", TokenKind.DO);
    kw.put("else", TokenKind.ELSE);
    kw.put("elseif", TokenKind.ELSEIF);
    kw.put("end", TokenKind.END);
    kw.put("false", TokenKind.FALSE);
    kw.put("for", TokenKind.FOR);
    kw.put("function", TokenKind.FUNCTION);
    kw.put("goto", TokenKind.GOTO);
    kw.put("if", TokenKind.IF);
    kw.put("in", TokenKind.IN);
    kw.put("local", TokenKind.LOCAL);
    kw.put("nil", TokenKind.NIL);
    kw.put("not", TokenKind.NOT);
    kw.put("or", TokenKind.OR);
    kw.put("repeat", TokenKind.REPEAT);
    kw.put("return", TokenKind.RETURN);
    kw.put("then", TokenKind.THEN);
    kw.put("true", TokenKind.TRUE);
    kw.put("until", TokenKind.UNTIL);
    kw.put("while", TokenKind.WHILE);
    return Collections.unmodifiableMap(kw);
  }
}
