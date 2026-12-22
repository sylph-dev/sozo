package sozo.sozostudio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Set;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;
import sozo.kintsugi.json.JsonValue;
import sozo.kintsugi.rom.MapMode;
import sozo.kintsugi.rom.RomImage;

/** Read-only research windows. Never forward caller-selected Sylph tools or operations. */
final class ResearchInspect {
  private final ResearchTools tools;
  private final Path baseRom;

  ResearchInspect(ResearchTools tools, Path baseRom) {
    this.tools = tools;
    this.baseRom = baseRom;
  }

  JsonObject handle(String operation, JsonObject request) throws IOException {
    if (operation.equals("coverage")) {
      request.rejectUnknownKeys(Set.of(), false);
      return coverage();
    }
    boolean watch = operation.equals("watch");
    if (!watch && !operation.equals("inspect")) {
      throw new IllegalArgumentException("Unknown inspection operation");
    }
    request.rejectUnknownKeys(Set.of("space", "address", "length"), false);
    String space = request.getString("space");
    int address = request.getInt("address");
    int length = request.getInt("length");
    if (length < 1 || length > 256 || address < 0 || address > 0xffffff) {
      throw new IllegalArgumentException("Expected a 24-bit address and 1–256 bytes");
    }
    JsonObject.Builder out = JsonObject.builder().put("space", space).put("address", address);
    boolean cpu = space.equals("cpu");
    if (space.equals("wram") || (cpu && address >= 0x7e0000 && address < 0x800000)) {
      int offset = cpu ? address - 0x7e0000 : address;
      if (offset >= 0x20000 || (watch && offset + length > 0x20000)) {
        throw new IllegalArgumentException("Outside WRAM");
      }
      length = Math.min(length, 0x20000 - offset);
      int bus = 0x7e0000 + offset;
      out.put("cpu", bus)
          .put("length", length)
          .put("source", "sylph")
          .put("hex", read("wram", offset, length));
      if (!watch) {
        out.put("lines", JsonArray.empty()).put("disassembly", "").put("ir", "");
        references(out, bus);
      }
      return out.build();
    }
    if (watch || !(cpu || space.equals("rom"))) {
      throw new IllegalArgumentException("Use rom, cpu or wram for inspection; wram for watches");
    }
    return inspectRom(out, cpu, address, length);
  }

  private JsonObject coverage() throws IOException {
    JsonObject map = tools.call("sylph_rom_map", JsonObject.builder().put("op", "get").build());
    JsonObject stats = map.getObject("coverage");
    // Segments are also returned as regions. Avoid duplicating potentially large tables.
    JsonArray.Builder banks = JsonArray.builder();
    for (JsonValue bank : map.getArray("banks")) {
      JsonObject.Builder summary = JsonObject.builder();
      bank.asObject()
          .asMap()
          .forEach((k, v) -> {
            if (!k.equals("segments")) summary.put(k, v);
          });
      banks.add(summary.build());
    }
    return JsonObject.builder()
        .put("mapper", map.getString("mapper"))
        .put("rom_size_bytes", stats.getInt("rom_size_bytes"))
        .put("coverage", stats)
        .put("banks", banks.build())
        .put("regions", map.getArray("regions"))
        .build();
  }

  private JsonObject inspectRom(JsonObject.Builder out, boolean cpu, int address, int length)
      throws IOException {
    int bus;
    int offset;
    String hex = null;
    JsonObject disasm = null;
    if (cpu) {
      // Consult the emulator for mirrors. sylph_read alone treats unmapped CPU addresses as
      // linear file offsets, which would silently show ROM for a hardware register address.
      bus = address;
      length = Math.min(length, 0x10000 - (bus & 0xffff));
      disasm = decode(bus, length);
      offset = fileOffset(disasm);
    } else if (baseRom != null && Files.isRegularFile(baseRom)) {
      RomImage image = RomImage.load(baseRom);
      offset = address;
      length = clippedLength(offset, length, image.sizeBytes());
      hex = HexFormat.of().formatHex(image.slice(offset, length));
      bus = cpuAddress(image.header().mapMode(), offset);
    } else {
      JsonObject map = coverage();
      offset = address;
      length = clippedLength(offset, length, map.getInt("rom_size_bytes"));
      MapMode mode =
          switch (map.getString("mapper")) {
            case "LoROM" -> MapMode.LOROM;
            case "HiROM" -> MapMode.HIROM;
            default -> MapMode.UNKNOWN;
          };
      bus = cpuAddress(mode, offset);
    }
    out.put("length", length).put("rom", offset).put("source", hex == null ? "sylph" : "base");
    if (bus >= 0) out.put("cpu", bus);
    JsonArray.Builder lines = JsonArray.builder();
    StringBuilder assembly = new StringBuilder();
    String ir = "";
    try {
      if (bus < 0) throw new IOException("Unsupported cartridge mapping");
      String live = read("rom", bus, length);
      if (hex == null) hex = live;
      if (!live.equalsIgnoreCase(hex)) {
        throw new IOException("Sylph bytes differ from base ROM; live analysis hidden");
      }
      if (disasm == null) disasm = decode(bus, length);
      if (fileOffset(disasm) != offset) throw new IOException("Sylph ROM mapping differs");
      int count = 0;
      for (JsonValue item : disasm.getArray("lines_meta")) {
        JsonObject line = item.asObject();
        String addr = line.getString("addr");
        int pc = Integer.parseInt(addr.replace(":", ""), 16);
        if (pc < bus || pc >= bus + length || pc >>> 16 != bus >>> 16) break;
        String text = line.getString("text");
        String bytes = line.getString("bytes");
        lines.add(
            JsonObject.builder()
                .put("address", pc)
                .put("bytes", bytes)
                .put("text", text)
                .put("executed", line.getOptionalBool("cdl_executed", false))
                .build());
        assembly.append(addr).append("  ").append(bytes).append("  ").append(text).append('\n');
        count++;
      }
      references(out, bus);
      ir =
          tools
              .call(
                  "sylph_decompile",
                  JsonObject.builder()
                      .put("address", label(bus))
                      .put("max_instructions", Math.max(4, count))
                      .put("snap_to_entry", false)
                      .build())
              .getString("code");
    } catch (IOException unavailable) {
      if (hex == null) throw unavailable;
      out.put("warning", unavailable.getMessage());
    }
    return out.put("hex", hex)
        .put("lines", lines.build())
        .put("disassembly", assembly.toString())
        .put("ir", ir)
        .build();
  }

  private static int clippedLength(int offset, int length, int size) {
    if (offset >= size) throw new IllegalArgumentException("Outside ROM");
    return Math.min(length, size - offset);
  }

  private static int fileOffset(JsonObject disasm) {
    String offset = disasm.getOptionalString("rom_offset");
    if (offset == null) throw new IllegalArgumentException("CPU address is not mapped to ROM");
    return Integer.decode(offset);
  }

  private static int cpuAddress(MapMode mode, int offset) {
    if (mode == MapMode.LOROM && offset < 0x400000) {
      // Prefer low banks to match reset traces, except for banks occupied by WRAM.
      int bank = offset >>> 15;
      return ((bank >= 0x7e ? bank | 0x80 : bank) << 16) | 0x8000 | (offset & 0x7fff);
    }
    if ((mode == MapMode.HIROM || mode == MapMode.EXHIROM) && offset < 0x400000) {
      return 0xc00000 | offset;
    }
    if (mode == MapMode.EXHIROM && offset >= 0x400000 && offset < 0x7e0000) return offset;
    return -1;
  }

  private String read(String region, int address, int length) throws IOException {
    String data =
        tools
            .call(
                "sylph_read",
                JsonObject.builder()
                    .put("region", region)
                    .put("address", address)
                    .put("length", length)
                    .put("format", "hex")
                    .build())
            .getString("data");
    if (data.length() != 2 * length || !data.matches("[0-9a-fA-F]+")) {
      throw new IOException("Incomplete Sylph memory read");
    }
    return data;
  }

  private static String label(int bus) {
    return "$%02X:%04X".formatted(bus >>> 16, bus & 0xffff);
  }

  private JsonObject decode(int bus, int length) throws IOException {
    return tools.call(
        "sylph_disasm",
        JsonObject.builder().put("address", label(bus)).put("count", Math.min(64, length)).build());
  }

  private void references(JsonObject.Builder out, int bus) {
    try {
      out.put(
          "xrefs",
          tools.call("sylph_xrefs", JsonObject.builder().put("address", label(bus)).build()));
    } catch (IOException unavailable) {
      out.put("xrefError", unavailable.getMessage());
    }
  }
}
