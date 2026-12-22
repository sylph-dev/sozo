package sozo.kintsugi.codec.audio;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import sozo.kintsugi.codec.table.TableBinary;
import sozo.kintsugi.json.JsonArray;
import sozo.kintsugi.json.JsonObject;

/**
 * Lossless codec for contiguous, lower-32-KiB half-bank-wrapping S-DSP BRR sample chains.
 *
 * <p>Records multi-span ROM provenance ({@code offset}, {@code length}, {@code bus_addr}) matching
 * Lifted Format v0, and enforces that 2-byte LE sample length headers do not start at {@code
 * 0x7FFE} or {@code 0x7FFF} ({@link #EXCLUDED_HEADER_HALFBANK_OFFSETS}).
 */
public final class BrrCodec {
  public static final int BRR_BLOCK_BYTES = 9;
  public static final int HALF_BANK_BYTES = 0x8000;
  public static final int CHAIN_ALIGNMENT = 0x10000;
  public static final int RUNTIME_FLAG_LOOPED = 0x01;
  private static final String[] EXCLUDED_HEADER_HALFBANK_OFFSETS = {"0x7ffe", "0x7fff"};

  private BrrCodec() {}

  /** Single contiguous ROM slice belonging to a length-prefixed BRR sample in the ROM chain. */
  public record RomSpan(int offset, int length, String busAddr) {
    public RomSpan {
      if (offset < 0 || length < 1) {
        throw new IllegalArgumentException("Invalid span offset=" + offset + " length=" + length);
      }
      Objects.requireNonNull(busAddr, "busAddr");
    }

    public JsonObject toJson() {
      return JsonObject.builder()
          .singleLine()
          .put("bus_addr", busAddr)
          .put("length", length)
          .put("offset", TableBinary.hex24(offset))
          .build();
    }

    public static RomSpan fromJson(JsonObject o) {
      return new RomSpan(
          TableBinary.parseHex(o.getString("offset"), 0x00FFFFFF, "offset"),
          o.getInt("length"),
          o.getString("bus_addr"));
    }
  }

  /** One lower-32-KiB half-bank output slice ({@code $bank:0000..}) produced by {@link #encodeHalfBanks}. */
  public static final class HalfBankSlice {
    private final int bank;
    private final int startAddr;
    private final byte[] bytes;

    public HalfBankSlice(int bank, int startAddr, byte[] bytes) {
      this.bank = TableBinary.checkByte(bank, "bank");
      this.startAddr = TableBinary.checkU16(startAddr, "startAddr");
      this.bytes = Objects.requireNonNull(bytes, "bytes").clone();
    }

    public int bank() {
      return bank;
    }

    public int startAddr() {
      return startAddr;
    }

    public int romOffset() {
      return ((bank - 0xC0) << 16) | startAddr;
    }

    public byte[] bytes() {
      return bytes.clone();
    }

    public int length() {
      return bytes.length;
    }
  }

  /** Stitched, contiguous BRR sample (raw 9-byte blocks, without its 2-byte LE ROM length header). */
  public static final class BrrSample {
    private final int index;
    private final String id;
    private final byte[] data;
    private final boolean looped;
    private final boolean hasEndBit;
    private final List<RomSpan> spans;

    public BrrSample(
        int index, String id, byte[] data, boolean looped, boolean hasEndBit, List<RomSpan> spans) {
      if (index < 0) {
        throw new IllegalArgumentException("index < 0: " + index);
      }
      this.index = index;
      this.id = Objects.requireNonNull(id, "id");
      this.data = Objects.requireNonNull(data, "data").clone();
      if (this.data.length > 0xFFFF || (this.data.length % BRR_BLOCK_BYTES) != 0) {
        throw new IllegalArgumentException(
            "BRR sample length must be a multiple of 9 <= 65535: " + this.data.length);
      }
      this.looped = looped;
      this.hasEndBit = hasEndBit;
      this.spans = Collections.unmodifiableList(new ArrayList<>(spans));
    }

    public int index() {
      return index;
    }

    public String id() {
      return id;
    }

    public byte[] data() {
      return data.clone();
    }

    public int length() {
      return data.length;
    }

    public boolean looped() {
      return looped;
    }

    public boolean hasEndBit() {
      return hasEndBit;
    }

    public boolean crossesHalfBank() {
      return spans.size() > 1;
    }

    public List<RomSpan> spans() {
      return spans;
    }

    public JsonObject metadataToJson(String fileRelPath) {
      JsonArray.Builder sArr = JsonArray.builder();
      for (int i = 0; i < spans.size(); i++) {
        sArr.add(spans.get(i).toJson());
      }
      JsonObject.Builder b =
          JsonObject.builder()
              .put("byte_length", data.length)
              .put("file", fileRelPath)
              .put("has_end_bit", hasEndBit)
              .put("id", id)
              .put("index", index)
              .put("looped", looped)
              .put("spans", sArr.build());
      return b.build();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof BrrSample other)) {
        return false;
      }
      return index == other.index
          && id.equals(other.id)
          && Arrays.equals(data, other.data)
          && looped == other.looped
          && hasEndBit == other.hasEndBit
          && spans.equals(other.spans);
    }

    @Override
    public int hashCode() {
      int h = index;
      h = 31 * h + id.hashCode();
      h = 31 * h + Arrays.hashCode(data);
      h = 31 * h + Boolean.hashCode(looped);
      h = 31 * h + Boolean.hashCode(hasEndBit);
      return 31 * h + spans.hashCode();
    }
  }

  public record BrrChain(int startBank, int startAddr, List<BrrSample> samples) {
    public BrrChain {
      TableBinary.checkByte(startBank, "startBank");
      if (startBank < 0xC0) {
        throw new IllegalArgumentException("BRR chain startBank must be >= 0xC0: " + startBank);
      }
      if (startAddr < 0 || startAddr >= HALF_BANK_BYTES) {
        throw new IllegalArgumentException("BRR chain startAddr must be < 0x8000: " + startAddr);
      }
      samples = Collections.unmodifiableList(new ArrayList<>(samples));
    }

    public int totalRomBytes() {
      int sum = 0;
      for (int i = 0; i < samples.size(); i++) {
        sum += 2 + samples.get(i).length();
      }
      return sum;
    }

    public JsonObject groupConstraintJson() {
      JsonArray.Builder members = JsonArray.builder().singleLine();
      for (int i = 0; i < samples.size(); i++) {
        members.add(samples.get(i).id());
      }
      return JsonObject.builder()
          .put("alignment", CHAIN_ALIGNMENT)
          .put("crossing", "WRAP_LO_HALF")
          .put("exclude_header_halfbank_offsets", excludedOffsetsJson())
          .put("layout", "contiguous_lo_chain")
          .put("members", members.build())
          .put("start_addr", TableBinary.hex16(startAddr))
          .put("start_bank", TableBinary.hex8(startBank))
          .build();
    }
  }

  public static JsonArray excludedOffsetsJson() {
    return JsonArray.ofStrings(Arrays.asList(EXCLUDED_HEADER_HALFBANK_OFFSETS))
        .withSingleLine(true);
  }

  /** Returns {@code true} if the final 9-byte BRR block has its loop flag (bit 1) set. */
  public static boolean isLooped(byte[] brrData) {
    if (brrData.length < BRR_BLOCK_BYTES) {
      return false;
    }
    return (brrData[brrData.length - BRR_BLOCK_BYTES] & 0x02) != 0;
  }

  /** Returns {@code true} if the final 9-byte BRR block has its end flag (bit 0) set. */
  public static boolean hasEndBit(byte[] brrData) {
    if (brrData.length < BRR_BLOCK_BYTES) {
      return false;
    }
    return (brrData[brrData.length - BRR_BLOCK_BYTES] & 0x01) != 0;
  }

  public static BrrChain decodeFromRom(
      byte[] rom, int startBank, int startAddr, int sampleCount) {
    Objects.requireNonNull(rom, "rom");
    if (startBank < 0xC0 || startBank > 0xFF) {
      throw new IllegalArgumentException("startBank out of HiROM range: " + startBank);
    }
    if (startAddr < 0 || startAddr >= HALF_BANK_BYTES) {
      throw new IllegalArgumentException("startAddr out of :LO half-bank: " + startAddr);
    }

    int bank = startBank;
    int addr = startAddr;
    List<BrrSample> samples = new ArrayList<>(sampleCount);

    for (int idx = 0; idx < sampleCount; idx++) {
      if (addr >= HALF_BANK_BYTES - 2) {
        throw new IllegalArgumentException(
            "BRR sample "
                + idx
                + " 2-byte header starts at excluded offset "
                + TableBinary.hex16(addr));
      }
      int hdrBank = bank;
      int hdrAddr = addr;
      int lo = readLo(rom, bank, addr);
      addr++;
      int hi = readLo(rom, bank, addr);
      addr++;
      if (addr == HALF_BANK_BYTES) {
        addr = 0;
        bank++;
      }
      int len = lo | (hi << 8);
      if ((len % BRR_BLOCK_BYTES) != 0) {
        throw new IllegalArgumentException(
            "BRR sample " + idx + " length " + len + " is not a multiple of 9");
      }

      List<RomSpan> spans = new ArrayList<>(2);
      int totalLen = 2 + len;
      int firstChunk = Math.min(totalLen, HALF_BANK_BYTES - hdrAddr);
      spans.add(
          new RomSpan(
              ((hdrBank - 0xC0) << 16) | hdrAddr,
              firstChunk,
              TableBinary.busAddr(hdrBank, hdrAddr)));
      int remainingSpan = totalLen - firstChunk;
      int spanBank = hdrBank + 1;
      while (remainingSpan > 0) {
        int chunk = Math.min(remainingSpan, HALF_BANK_BYTES);
        spans.add(
            new RomSpan(((spanBank - 0xC0) << 16), chunk, TableBinary.busAddr(spanBank, 0)));
        remainingSpan -= chunk;
        spanBank++;
      }

      byte[] data = new byte[len];
      int outPos = 0;
      while (outPos < len) {
        int chunk = Math.min(len - outPos, HALF_BANK_BYTES - addr);
        int romOff = ((bank - 0xC0) << 16) | addr;
        TableBinary.checkRange(rom, romOff, chunk, "brr sample " + idx);
        System.arraycopy(rom, romOff, data, outPos, chunk);
        outPos += chunk;
        addr += chunk;
        if (addr == HALF_BANK_BYTES) {
          addr = 0;
          bank++;
        }
      }

      String id = String.format(Locale.ROOT, "brr.sample_%02d", idx);
      samples.add(new BrrSample(idx, id, data, isLooped(data), hasEndBit(data), spans));
    }

    return new BrrChain(startBank, startAddr, samples);
  }

  /**
   * Encodes {@code chain} into lower-32-KiB half-bank slices, throwing if any sample's 2-byte LE
   * length header would start at {@code 0x7FFE} or {@code 0x7FFF}.
   */
  public static List<HalfBankSlice> encodeHalfBanks(BrrChain chain) {
    Objects.requireNonNull(chain, "chain");
    List<HalfBankSlice> slices = new ArrayList<>();
    int bank = chain.startBank();
    int sliceStartAddr = chain.startAddr();
    int addr = sliceStartAddr;
    ByteArrayOutputStream cur = new ByteArrayOutputStream(HALF_BANK_BYTES);

    List<BrrSample> samples = chain.samples();
    for (int i = 0; i < samples.size(); i++) {
      BrrSample s = samples.get(i);
      if (addr >= HALF_BANK_BYTES - 2) {
        throw new IllegalArgumentException(
            "BRR sample "
                + s.id()
                + " 2-byte header would land at excluded offset "
                + TableBinary.hex16(addr));
      }
      byte[] payload = s.data();
      int len = payload.length;
      cur.write(len & 0xFF);
      cur.write((len >>> 8) & 0xFF);
      addr += 2;
      if (addr == HALF_BANK_BYTES) {
        slices.add(new HalfBankSlice(bank, sliceStartAddr, cur.toByteArray()));
        bank++;
        sliceStartAddr = 0;
        addr = 0;
        cur.reset();
      }
      int pos = 0;
      while (pos < len) {
        int chunk = Math.min(len - pos, HALF_BANK_BYTES - addr);
        cur.write(payload, pos, chunk);
        pos += chunk;
        addr += chunk;
        if (addr == HALF_BANK_BYTES) {
          slices.add(new HalfBankSlice(bank, sliceStartAddr, cur.toByteArray()));
          bank++;
          sliceStartAddr = 0;
          addr = 0;
          cur.reset();
        }
      }
    }
    if (cur.size() > 0) {
      slices.add(new HalfBankSlice(bank, sliceStartAddr, cur.toByteArray()));
    }
    return Collections.unmodifiableList(slices);
  }

  /** Encodes the contiguous 2-byte-length-prefixed BRR stream (matching {@code brr_pack.bin}). */
  public static byte[] encodeContiguousPack(BrrChain chain) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(chain.totalRomBytes());
    for (int i = 0; i < chain.samples().size(); i++) {
      byte[] d = chain.samples().get(i).data();
      TableBinary.writeU16le(out, d.length);
      out.write(d, 0, d.length);
    }
    return out.toByteArray();
  }

  /**
   * Encodes the single deduplicated `.kgb` runtime blob ({@code audio/brr.bin}): 8 B header ({@code
   * u32 count, u32 reserved}) + {@code count × 12 B} entries ({@code u32 off, u32 len, u32 flags},
   * {@code off} relative to {@code 8 + count * 12}) + concatenated raw BRR payloads.
   */
  public static byte[] encodeRuntimeBlob(BrrChain chain) {
    List<BrrSample> samples = chain.samples();
    int count = samples.size();
    int payloadBytes = 0;
    for (int i = 0; i < count; i++) {
      payloadBytes += samples.get(i).length();
    }
    int tableBytes = 8 + count * 12;
    byte[] out = new byte[tableBytes + payloadBytes];
    ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
    bb.putInt(count);
    bb.putInt(0);
    int cursor = 0;
    for (int i = 0; i < count; i++) {
      BrrSample s = samples.get(i);
      bb.putInt(cursor);
      bb.putInt(s.length());
      bb.putInt(s.looped() ? RUNTIME_FLAG_LOOPED : 0);
      byte[] d = s.data();
      System.arraycopy(d, 0, out, tableBytes + cursor, d.length);
      cursor += d.length;
    }
    return out;
  }

  private static int readLo(byte[] rom, int bank, int addr) {
    int off = ((bank - 0xC0) << 16) | addr;
    TableBinary.checkRange(rom, off, 1, "brr header");
    return rom[off] & 0xFF;
  }
}
