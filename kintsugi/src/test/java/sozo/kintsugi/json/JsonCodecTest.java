package sozo.kintsugi.json;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class JsonCodecTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void parsesAndFormatsPrimitives() {
    assertEquals(JsonNull.INSTANCE, JsonParser.parse("null"));
    assertEquals(JsonBool.TRUE, JsonParser.parse("true"));
    assertEquals(JsonBool.FALSE, JsonParser.parse("false"));
    assertEquals(new JsonInt(0), JsonParser.parse("0"));
    assertEquals(new JsonInt(0), JsonParser.parse("-0"));
    assertEquals(new JsonInt(Long.MAX_VALUE), JsonParser.parse("9223372036854775807"));
    assertEquals(new JsonInt(Long.MIN_VALUE), JsonParser.parse("-9223372036854775808"));
    assertEquals(new JsonString("hello"), JsonParser.parse(" \t\r\n\"hello\"\n "));
    assertEquals("null\n", JsonCanonical.format(JsonNull.INSTANCE));
    assertEquals("0\n", JsonCanonical.format(JsonParser.parse("-0")));
    assertEquals("true", JsonCanonical.formatCompact(JsonBool.TRUE));
    assertEquals("{}\n", JsonCanonical.format(JsonObject.empty()));
    assertEquals("[]\n", JsonCanonical.format(JsonArray.empty()));
  }

  @Test
  public void rejectsInvalidSyntaxAndNonCanonicalConstructs() {
    String[] bad = {
      "",
      "   \t\r\n",
      "\uFEFF{}",
      "\"ok\" \uFEFF",
      "{}{}",
      "true false",
      "123true",
      "123,",
      "// comment\n{}",
      "/* comment */ {}",
      "{ /* x */ \"a\": 1}",
      "'single'",
      "{unquoted: 1}",
      "{1: 2}",
      "[1,]",
      "[,]",
      "[,1]",
      "[1,,2]",
      "[1 2]",
      "{\"a\": 1,}",
      "{,\"a\": 1}",
      "{\"a\": 1 \"b\": 2}",
      "{\"a\" 1}",
      "{\"a\"::1}",
      "{\"a\":}",
      "[1:2]",
      "{:1}",
      "[1",
      "{\"a\":1",
      "[}",
      "{]",
      "\"unterminated",
      "\"bad\nline\"",
      "\"bad\ttab\"",
      "\"bad\u0000nul\"",
      "\"\\a\"",
      "\"\\x20\"",
      "\"\\u123\"",
      "\"\\u123g\"",
      "\"\\uD800\"",
      "\"\\uDFFF\"",
      "\"\\uD800a\"",
      "\"\\uD800\\u0041\"",
      "\"\\uDC00\\uD800\"",
      "\"" + '\uD83D' + "\"",
      "0.0",
      "1.5",
      "-0.1",
      "1.",
      ".5",
      "1e0",
      "1E+2",
      "1e-1",
      "00",
      "01",
      "-01",
      "+1",
      "-",
      "-.5",
      "NaN",
      "Infinity",
      "-Infinity",
      "True",
      "NULL",
      "tru",
      "9223372036854775808",
      "-9223372036854775809",
      "{\"a\": 1, \"a\": 2}",
      "{\"\\u0061\": 1, \"a\": 2}",
      "\u000B{}",
      "\u00A0{}",
    };
    for (String input : bad) {
      try {
        JsonValue v = JsonParser.parse(input);
        fail("Expected JsonException for input <" + input + "> but parsed: " + v);
      } catch (JsonException expected) {
        // expected
      }
    }
  }

  @Test
  public void rejectsUtf8BomAndMalformedUtf8Bytes() {
    byte[] bom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'};
    try {
      JsonParser.parse(bom);
      fail("Expected BOM rejection");
    } catch (JsonException expected) {
      assertEquals(1, expected.line());
      assertEquals(1, expected.column());
    }

    byte[] badUtf8 = new byte[] {'"', (byte) 0xFF, (byte) 0xFE, '"'};
    try {
      JsonParser.parse(badUtf8);
      fail("Expected invalid UTF-8 rejection");
    } catch (JsonException expected) {
      // expected
    }
  }

  @Test
  public void rejectsUtf8BomFromReaderAndDoesNotCloseReader() throws IOException {
    AtomicBoolean closed = new AtomicBoolean(false);
    StringReader raw =
        new StringReader("{\"k\": 7}") {
          @Override
          public void close() {
            closed.set(true);
            super.close();
          }
        };
    JsonObject obj = JsonParser.parseObject(raw);
    assertEquals(7, obj.getInt("k"));
    assertFalse(closed.get());

    try {
      JsonParser.parse(new StringReader("\uFEFF1"));
      fail("Expected BOM rejection");
    } catch (JsonException expected) {
      // expected
    }
  }

  @Test
  public void enforcesMaxNestingDepth() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 600; i++) {
      sb.append('[');
    }
    for (int i = 0; i < 600; i++) {
      sb.append(']');
    }
    try {
      JsonParser.parse(sb.toString());
      fail("Expected depth overflow");
    } catch (JsonException expected) {
      // expected
    }
  }

  @Test
  public void handlesEscapesAndSurrogatePairs() {
    String input = "\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0000\\u001F\\uD83D\\uDE00\"";
    JsonString s = (JsonString) JsonParser.parse(input);
    String expected = "\"\\/\b\f\n\r\t\u0000\u001f\uD83D\uDE00";
    assertEquals(expected, s.value());
    // '/' and non-ASCII are NOT escaped; control chars use lowercase backslash-u-00xx
    assertEquals(
        "\"\\\"\\\\/\\b\\f\\n\\r\\t\\u0000\\u001f\uD83D\uDE00\"", JsonCanonical.formatCompact(s));

    // Constructor rejects lone surrogates
    try {
      new JsonString("\uD800");
      fail("Expected lone surrogate rejection");
    } catch (JsonException expectedEx) {
      // expected
    }
  }

  @Test
  public void sortsKeysInUtf16CodeUnitOrderPerRfc8785() {
    // RFC 8785 §3.2.3: U+1F600 (D83D DE00) MUST sort before U+FB33 (FB33) in UTF-16!
    JsonObject obj =
        JsonObject.builder()
            .put("\r", 1)
            .put("1", 2)
            .put("a", 3)
            .put("\u0080", 4)
            .put("\u00f6", 5)
            .put("\ufb33", 6)
            .put("\uD83D\uDE00", 7)
            .build();
    List<String> actual = new ArrayList<>(obj.keys());
    List<String> expected =
        Arrays.asList("\r", "1", "a", "\u0080", "\u00f6", "\uD83D\uDE00", "\ufb33");
    assertEquals(expected, actual);
    assertTrue(JsonCanonical.compareUtf16("\uD83D\uDE00", "\ufb33") < 0);
  }

  @Test
  public void formatsCanonicalPrettySingleLineAndInlineWidth() {
    JsonObject span =
        JsonObject.builder()
            .singleLine()
            .put("offset", "0x000000")
            .put("length", 16)
            .put("bus_addr", "$c0:0000")
            .build();
    JsonObject group =
        JsonObject.builder()
            .singleLine()
            .put("members", JsonArray.ofStrings(Arrays.asList("a", "b")))
            .put("id", "grp.x")
            .build();
    JsonObject root =
        JsonObject.builder()
            .put("spans", JsonArray.builder().add(span).build())
            .put("groups", JsonArray.builder().add(group).build())
            .put("empty_obj", JsonObject.empty())
            .put("empty_arr", JsonArray.empty())
            .put("tags", JsonArray.ofStrings(Arrays.asList("x", "y")).withSingleLine(true))
            .build();

    String expected =
        "{\n"
            + "  \"empty_arr\": [],\n"
            + "  \"empty_obj\": {},\n"
            + "  \"groups\": [\n"
            + "    {\"id\": \"grp.x\", \"members\": [\"a\", \"b\"]}\n"
            + "  ],\n"
            + "  \"spans\": [\n"
            + "    {\"bus_addr\": \"$c0:0000\", \"length\": 16, \"offset\": \"0x000000\"}\n"
            + "  ],\n"
            + "  \"tags\": [\"x\", \"y\"]\n"
            + "}\n";
    String formatted = JsonCanonical.format(root);
    assertEquals(expected, formatted);

    // Formatting hints do not affect equality or hashCode.
    JsonValue reparsed = JsonParser.parse(formatted);
    assertEquals(root, reparsed);
    assertEquals(root.hashCode(), reparsed.hashCode());

    // formatPretty ignores singleLine hints and is idempotent.
    String pretty = JsonCanonical.formatPretty(root);
    assertNotEquals(formatted, pretty);
    assertEquals(pretty, JsonCanonical.formatPretty(JsonParser.parse(pretty)));

    // maxInlineWidth is strictly value-determined and idempotent.
    String inlined = JsonCanonical.format(root, 64);
    assertEquals(inlined, JsonCanonical.format(JsonParser.parse(inlined), 64));
    assertTrue(inlined.contains("{\"bus_addr\": \"$c0:0000\", \"length\": 16, \"offset\": \"0x000000\"}"));
  }

  @Test
  public void enforcesNoCoercionAndTypedAccessors() {
    JsonObject obj =
        JsonObject.builder()
            .put("s", "123")
            .put("n", 123)
            .put("big", 3_000_000_000L)
            .put("b", true)
            .putNull("opt")
            .put("arr", JsonArray.ofStrings(Arrays.asList("one", "two")))
            .put("user_note", "keep")
            .build();

    assertEquals("123", obj.getString("s"));
    assertEquals(123, obj.getInt("n"));
    assertEquals(3_000_000_000L, obj.getLong("big"));
    assertTrue(obj.getBool("b"));
    assertNull(obj.getNullableString("opt"));
    assertNull(obj.getOptionalString("missing"));
    assertEquals(42, obj.getOptionalInt("missing", 42));
    assertEquals(Arrays.asList("one", "two"), obj.getArray("arr").asStringList());

    expectJsonEx(() -> obj.getInt("s"));
    expectJsonEx(() -> obj.getString("n"));
    expectJsonEx(() -> obj.getInt("big"));
    expectJsonEx(() -> obj.getBool("s"));
    expectJsonEx(() -> obj.getNullableString("missing"));
    expectJsonEx(() -> obj.getString("opt"));
    expectJsonEx(() -> obj.getOptionalInt("s", 0));

    HashSet<String> allowed =
        new HashSet<>(Arrays.asList("s", "n", "big", "b", "opt", "arr"));
    obj.rejectUnknownKeys(allowed, true);
    expectJsonEx(() -> obj.rejectUnknownKeys(allowed, false));

    JsonObject.Builder dst = JsonObject.builder().put("id", "x");
    obj.copyUserFieldsTo(dst);
    assertEquals("keep", dst.build().getString("user_note"));
    assertEquals(1, obj.userFields().size());
  }

  @Test
  public void writerRejectsDuplicatesAndMultipleRootsAndStreamsSingleLine() throws IOException {
    StringWriter sw = new StringWriter();
    try (JsonWriter jw = new JsonWriter(sw, true)) {
      jw.beginObject()
          .name("a")
          .beginSingleLineArray()
          .value(1)
          .value(2)
          .endArray()
          .name("b")
          .beginSingleLineObject()
          .name("x")
          .value("y")
          .name("z")
          .nullValue()
          .endObject()
          .endObject()
          .trailingNewline();
    }
    assertEquals("{\n  \"a\": [1, 2],\n  \"b\": {\"x\": \"y\", \"z\": null}\n}\n", sw.toString());

    expectJsonEx(
        () -> {
          try (JsonWriter jw = new JsonWriter(new StringWriter(), false)) {
            jw.beginObject().name("a").value(1).name("a").value(2).endObject();
          } catch (IOException e) {
            throw new RuntimeException(e);
          }
        });

    expectJsonEx(
        () -> {
          try (JsonWriter jw = new JsonWriter(new StringWriter(), false)) {
            jw.value(1).value(2);
          } catch (IOException e) {
            throw new RuntimeException(e);
          }
        });

    expectJsonEx(
        () -> {
          try {
            JsonWriter jw = new JsonWriter(new StringWriter(), false);
            jw.beginArray().value(1);
            jw.close();
          } catch (IOException e) {
            throw new RuntimeException(e);
          }
        });
  }

  @Test
  public void readerSkipValueAndLocations() throws IOException {
    String src = "{\n  \"skip\": {\"nested\": [1, {}, {\"z\": true}]},\n  \"keep\": 99\n}";
    try (JsonReader jr = new JsonReader(new StringReader(src))) {
      jr.beginObject();
      assertEquals("skip", jr.nextName());
      jr.skipValue();
      assertEquals("keep", jr.nextName());
      assertEquals(99, jr.nextInt());
      jr.endObject();
      jr.expectEnd();
    }

    try {
      JsonParser.parse("{\n  \"a\": 1,\n  \"b\": 2.5\n}");
      fail("Expected float rejection");
    } catch (JsonException e) {
      assertEquals(3, e.line());
      assertEquals(8, e.column());
    }
  }

  @Test
  public void writesAndReadsUtf8FileWithoutBom() throws IOException {
    Path file = tmp.getRoot().toPath().resolve("sub/test.json");
    JsonObject obj = JsonObject.builder().put("b", 2).put("a", 1).build();
    JsonCanonical.write(file, obj);
    byte[] bytes = Files.readAllBytes(file);
    assertArrayEquals("{\n  \"a\": 1,\n  \"b\": 2\n}\n".getBytes(StandardCharsets.UTF_8), bytes);
    assertEquals(obj, JsonParser.parseObject(file));
  }

  private static void expectJsonEx(Runnable r) {
    try {
      r.run();
      fail("Expected JsonException");
    } catch (JsonException expected) {
      // expected
    }
  }
}
