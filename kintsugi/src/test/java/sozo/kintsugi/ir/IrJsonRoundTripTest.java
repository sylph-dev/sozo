package sozo.kintsugi.ir;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import sozo.kintsugi.json.JsonCanonical;
import sozo.kintsugi.json.JsonException;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonParser;
import sozo.kintsugi.rom.MapMode;

public final class IrJsonRoundTripTest {
  private static final String SHA_A =
      "000000000000000000000000000000000000000000000000000000000000000a";
  private static final String SHA_B =
      "000000000000000000000000000000000000000000000000000000000000000b";
  private static final String SHA_C =
      "000000000000000000000000000000000000000000000000000000000000000c";

  @Test
  public void manifestRoundTripsWithUserFieldsAndRejectsInvalid() {
    JsonObject user = JsonObject.builder().put("user_note", "synthetic").put("user_rev", 2).build();
    Manifest m =
        new Manifest(
            Manifest.FORMAT_V0,
            Manifest.SCHEMA_VERSION_V0,
            "0.1.0-SNAPSHOT",
            "synth-1.0",
            "0.1.0",
            SHA_A,
            0x10000,
            MapMode.HIROM,
            true,
            false,
            false,
            Collections.singletonList("sozo.test.ext_v1"),
            Arrays.asList("sozo.test.ext_v1", "sozo.test.opt_v1"),
            JsonObject.empty(),
            ProjectPaths.RAW_PACK,
            SHA_B,
            SHA_C,
            user);
    String formatted = JsonCanonical.format(IrJson.toJson(m));
    Manifest parsed = IrJson.manifestFromJson(JsonParser.parseObject(formatted));
    assertEquals(m, parsed);
    assertEquals("synthetic", parsed.userFields().getString("user_note"));

    // Nullable raw_cache
    Manifest noCache =
        new Manifest(
            Manifest.FORMAT_V0,
            0,
            "0.1.0",
            "synth-1.0",
            "0.1.0",
            SHA_A,
            0x8000,
            MapMode.LOROM,
            false,
            true,
            false,
            Collections.emptyList(),
            Collections.emptyList(),
            JsonObject.empty(),
            null,
            SHA_B,
            SHA_C,
            JsonObject.empty());
    assertNull(
        IrJson.manifestFromJson(JsonParser.parseObject(JsonCanonical.format(IrJson.toJson(noCache))))
            .rawCache());

    // extensions_required must be subset of extensions_used
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Manifest(
                Manifest.FORMAT_V0,
                0,
                "0.1.0",
                "synth-1.0",
                "0.1.0",
                SHA_A,
                0x8000,
                MapMode.LOROM,
                false,
                false,
                false,
                Collections.singletonList("sozo.missing"),
                Collections.emptyList(),
                JsonObject.empty(),
                null,
                SHA_B,
                SHA_C,
                JsonObject.empty()));

    // Unknown unprefixed key rejected
    JsonObject bad =
        JsonObject.builder().putAll(IrJson.toJson(noCache)).put("typo_field", 1).build();
    assertThrows(JsonException.class, () -> IrJson.manifestFromJson(bad));
  }

  @Test
  public void provenanceSymbolsAndRelocationsRoundTrip() {
    Atom brr =
        Atom.builder("brr.sample_00", "AUDIO_BRR")
            .contentRef("audio/brr/sample_00.brr")
            .codec("brr_adpcm")
            .codecParams(
                JsonObject.builder()
                    .put("has_len_header_le16", true)
                    .put("looped", true)
                    .build())
            .spans(
                Arrays.asList(
                    new Span(0x057F00, 256, "$c5:7f00"), new Span(0x060000, 1006, "$c6:0000")))
            .origRawSha256(SHA_A)
            .origDecodedSha256(SHA_B)
            .rawBlobRef("brr.sample_00")
            .pinned(false)
            .relocatable(Relocatability.VIA_GROUP)
            .allowedPools(Collections.emptyList())
            .alignment(1)
            .crossing(CrossingPolicy.WRAP_LO_HALF)
            .excludeHalfbankOffsets(Arrays.asList(0x7FFE, 0x7FFF))
            .sramReferenced(false)
            .build();
    assertEquals(1262, brr.totalOrigLength());

    Group grp =
        new Group(
            "grp.brr_chain",
            GroupLayout.CONTIGUOUS_LO_CHAIN,
            Collections.singletonList("brr.sample_00"),
            true,
            Collections.singletonList("CONTIG_LO_CHAIN"),
            65536);
    SharedBytes sb =
        new SharedBytes(
            0x0DAFFF,
            1,
            Arrays.asList(
                new SharedBytes.Owner("map_stream.main", 12287),
                new SharedBytes.Owner("gfx.tileset_tail", 0)),
            true);
    Provenance prov =
        new Provenance(
            Collections.singletonList(brr),
            Collections.singletonList(grp),
            Collections.singletonList(sb));
    String provJson = JsonCanonical.format(IrJson.toJson(prov));
    assertTrue(provJson.contains("\"relocatable\": \"via_group\""));
    assertEquals(prov, IrJson.provenanceFromJson(JsonParser.parseObject(provJson)));

    List<Symbol> syms = Collections.singletonList(Symbol.ofAtom("gfx.tileset_harbor", "gfx.0"));
    assertEquals(
        syms, IrJson.symbolsFromJson(JsonParser.parseObject(JsonCanonical.format(IrJson.symbolsToJson(syms)))));

    List<Relocation> relocs =
        Arrays.asList(
            new Relocation(
                "map_stream.main",
                16,
                RelocKind.VIRTUAL_PTR24,
                "gfx.tileset_harbor",
                0,
                BusView.HIROM_FULL,
                null,
                null,
                Relocation.VARIANT_VPTR_DIRECT),
            new Relocation(
                "table.warps",
                4,
                RelocKind.PTR16_SENTINEL,
                null,
                0,
                BusView.FAST_HI,
                0x81,
                0xFFFF,
                null),
            new Relocation(
                "sc.bank84.a",
                12,
                RelocKind.ABS16_OFFSET,
                "sc.bank84.ret",
                -1,
                BusView.FAST_HI,
                0x84,
                null,
                null));
    assertEquals(
        relocs,
        IrJson.relocationsFromJson(
            JsonParser.parseObject(JsonCanonical.format(IrJson.relocationsToJson(relocs)))));
  }


}
