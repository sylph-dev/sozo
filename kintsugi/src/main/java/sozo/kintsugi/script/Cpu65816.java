package sozo.kintsugi.script;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Complete WDC 65C816 256-opcode specification table with 1-to-1 explicit addressing-mode names
 * so {@code .kasm} never loses encoding width (e.g., {@code lda.abs} vs {@code lda.dp}, {@code
 * jmp.abs} vs {@code bra}).
 *
 * <p>Clean-room standard 65C816 ISA table; zero ROM bytes and zero large numeric array literals.
 */
public final class Cpu65816 {

  /** Standard 65C816 addressing modes paired with explicit {@code .kasm} suffixes. */
  public enum AddrMode {
    IMP(""),
    ACC(""),
    IMM_A(".imm"),
    IMM_X(".imm"),
    IMM8(""),
    IMM16(""),
    DP(".dp"),
    DPX(".dpx"),
    DPY(".dpy"),
    ABS(".abs"),
    ABSX(".absx"),
    ABSY(".absy"),
    LONG(".long"),
    LONGX(".longx"),
    IND(".ind"),
    INDX(".indx"),
    INDY(".indy"),
    INDL(".indl"),
    INDLY(".indly"),
    SR(".sr"),
    SRY(".sry"),
    ABS_IND(".absind"),
    ABS_INDX(".absindx"),
    ABS_INDL(".absindl"),
    REL8(""),
    REL16(""),
    MV(""),
    COP("");

    private final String suffix;

    AddrMode(String suffix) {
      this.suffix = suffix;
    }

    public String suffix() {
      return suffix;
    }

    /** Operand byte count (excluding the 1-byte opcode), or {@code -1} for {@link #COP}. */
    public int operandBytes(boolean m8, boolean x8) {
      return switch (this) {
        case IMP, ACC -> 0;
        case IMM_A -> m8 ? 1 : 2;
        case IMM_X -> x8 ? 1 : 2;
        case IMM8, DP, DPX, DPY, IND, INDX, INDY, INDL, INDLY, SR, SRY, REL8 -> 1;
        case IMM16, ABS, ABSX, ABSY, ABS_IND, ABS_INDX, ABS_INDL, REL16, MV -> 2;
        case LONG, LONGX -> 3;
        case COP -> -1;
      };
    }

    /** True if the instruction prints an immediate operand with a leading {@code #}. */
    public boolean isImmediateHash() {
      return this == IMM_A || this == IMM_X || this == IMM8;
    }

    public boolean isLong24() {
      return this == LONG || this == LONGX;
    }
  }

  /** Static control-flow classification used by CFG lifting and assembler width tracking. */
  public enum Flow {
    CONT,
    COND_BRANCH,
    UNCOND_BRANCH,
    CALL,
    TERM,
    WIDTH_CHANGE
  }

  /** Immutable descriptor for one 65C816 opcode byte {@code 0x00..0xFF}. */
  public record Opcode(int code, String mnemonic, AddrMode mode, String fullName, Flow flow) {
    /** Total instruction byte length including the opcode byte, or {@code -1} for {@code COP}. */
    public int length(boolean m8, boolean x8) {
      int opBytes = mode.operandBytes(m8, x8);
      return opBytes < 0 ? -1 : 1 + opBytes;
    }

    public boolean isTerminator() {
      return flow == Flow.TERM || flow == Flow.UNCOND_BRANCH;
    }
  }

  private static final Opcode[] BY_CODE = new Opcode[256];
  private static final Map<String, Opcode> BY_NAME;

  static {
    String[] rows =
        new String[] {
          // 0x00..0x0F
          "brk:IMP8 ora:INDX cop:COP ora:SR tsb:DP ora:DP asl:DP ora:INDL php:IMP ora:IMMA asl:ACC phd:IMP tsb:ABS ora:ABS asl:ABS ora:LONG",
          // 0x10..0x1F
          "bpl:REL8 ora:INDY ora:IND ora:SRY trb:DP ora:DPX asl:DPX ora:INDLY clc:IMP ora:ABSY inc:ACC tcs:IMP trb:ABS ora:ABSX asl:ABSX ora:LONGX",
          // 0x20..0x2F
          "jsr:ABS and:INDX jsl:LONG and:SR bit:DP and:DP rol:DP and:INDL plp:IMP and:IMMA rol:ACC pld:IMP bit:ABS and:ABS rol:ABS and:LONG",
          // 0x30..0x3F
          "bmi:REL8 and:INDY and:IND and:SRY bit:DPX and:DPX rol:DPX and:INDLY sec:IMP and:ABSY dec:ACC tsc:IMP bit:ABSX and:ABSX rol:ABSX and:LONGX",
          // 0x40..0x4F
          "rti:IMP eor:INDX wdm:IMP8 eor:SR mvp:MV eor:DP lsr:DP eor:INDL pha:IMP eor:IMMA lsr:ACC phk:IMP jmp:ABS eor:ABS lsr:ABS eor:LONG",
          // 0x50..0x5F
          "bvc:REL8 eor:INDY eor:IND eor:SRY mvn:MV eor:DPX lsr:DPX eor:INDLY cli:IMP eor:ABSY phy:IMP tcd:IMP jml:LONG eor:ABSX lsr:ABSX eor:LONGX",
          // 0x60..0x6F
          "rts:IMP adc:INDX per:REL16 adc:SR stz:DP adc:DP ror:DP adc:INDL pla:IMP adc:IMMA ror:ACC rtl:IMP jmp:ABSIND adc:ABS ror:ABS adc:LONG",
          // 0x70..0x7F
          "bvs:REL8 adc:INDY adc:IND adc:SRY stz:DPX adc:DPX ror:DPX adc:INDLY sei:IMP adc:ABSY ply:IMP tdc:IMP jmp:ABSINDX adc:ABSX ror:ABSX adc:LONGX",
          // 0x80..0x8F
          "bra:REL8 sta:INDX brl:REL16 sta:SR sty:DP sta:DP stx:DP sta:INDL dey:IMP bit:IMMA txa:IMP phb:IMP sty:ABS sta:ABS stx:ABS sta:LONG",
          // 0x90..0x9F
          "bcc:REL8 sta:INDY sta:IND sta:SRY sty:DPX sta:DPX stx:DPY sta:INDLY tya:IMP sta:ABSY txs:IMP txy:IMP stz:ABS sta:ABSX stz:ABSX sta:LONGX",
          // 0xA0..0xAF
          "ldy:IMMX lda:INDX ldx:IMMX lda:SR ldy:DP lda:DP ldx:DP lda:INDL tay:IMP lda:IMMA tax:IMP plb:IMP ldy:ABS lda:ABS ldx:ABS lda:LONG",
          // 0xB0..0xBF
          "bcs:REL8 lda:INDY lda:IND lda:SRY ldy:DPX lda:DPX ldx:DPY lda:INDLY clv:IMP lda:ABSY tsx:IMP tyx:IMP ldy:ABSX lda:ABSX ldx:ABSY lda:LONGX",
          // 0xC0..0xCF
          "cpy:IMMX cmp:INDX rep:IMP8 cmp:SR cpy:DP cmp:DP dec:DP cmp:INDL iny:IMP cmp:IMMA dex:IMP wai:IMP cpy:ABS cmp:ABS dec:ABS cmp:LONG",
          // 0xD0..0xDF
          "bne:REL8 cmp:INDY cmp:IND cmp:SRY pei:IND cmp:DPX dec:DPX cmp:INDLY cld:IMP cmp:ABSY phx:IMP stp:IMP jml:ABSINDL cmp:ABSX dec:ABSX cmp:LONGX",
          // 0xE0..0xEF
          "cpx:IMMX sbc:INDX sep:IMP8 sbc:SR cpx:DP sbc:DP inc:DP sbc:INDL inx:IMP sbc:IMMA nop:IMP xba:IMP cpx:ABS sbc:ABS inc:ABS sbc:LONG",
          // 0xF0..0xFF
          "beq:REL8 sbc:INDY sbc:IND sbc:SRY pea:IMM16 sbc:DPX inc:DPX sbc:INDLY sed:IMP sbc:ABSY plx:IMP xce:IMP jsr:ABSINDX sbc:ABSX inc:ABSX sbc:LONGX",
        };
    Map<String, Opcode> byName = new HashMap<>(512);
    for (int r = 0; r < 16; r++) {
      String[] entries = rows[r].split(" ");
      if (entries.length != 16) {
        throw new IllegalStateException("Bad 65C816 row " + r);
      }
      for (int c = 0; c < 16; c++) {
        int code = (r << 4) | c;
        String[] parts = entries[c].split(":");
        String mn = parts[0];
        AddrMode mode = parseMode(parts[1]);
        String full = computeFullName(mn, mode);
        Flow flow = computeFlow(code, mn, mode);
        Opcode op = new Opcode(code, mn, mode, full, flow);
        BY_CODE[code] = op;
        if (byName.put(full, op) != null) {
          throw new IllegalStateException("Duplicate 65C816 full name: " + full);
        }
      }
    }
    BY_NAME = Collections.unmodifiableMap(byName);
  }

  private Cpu65816() {}

  private static AddrMode parseMode(String tag) {
    return switch (tag) {
      case "IMP" -> AddrMode.IMP;
      case "ACC" -> AddrMode.ACC;
      case "IMMA" -> AddrMode.IMM_A;
      case "IMMX" -> AddrMode.IMM_X;
      case "IMP8" -> AddrMode.IMM8;
      case "IMM16" -> AddrMode.IMM16;
      case "DP" -> AddrMode.DP;
      case "DPX" -> AddrMode.DPX;
      case "DPY" -> AddrMode.DPY;
      case "ABS" -> AddrMode.ABS;
      case "ABSX" -> AddrMode.ABSX;
      case "ABSY" -> AddrMode.ABSY;
      case "LONG" -> AddrMode.LONG;
      case "LONGX" -> AddrMode.LONGX;
      case "IND" -> AddrMode.IND;
      case "INDX" -> AddrMode.INDX;
      case "INDY" -> AddrMode.INDY;
      case "INDL" -> AddrMode.INDL;
      case "INDLY" -> AddrMode.INDLY;
      case "SR" -> AddrMode.SR;
      case "SRY" -> AddrMode.SRY;
      case "ABSIND" -> AddrMode.ABS_IND;
      case "ABSINDX" -> AddrMode.ABS_INDX;
      case "ABSINDL" -> AddrMode.ABS_INDL;
      case "REL8" -> AddrMode.REL8;
      case "REL16" -> AddrMode.REL16;
      case "MV" -> AddrMode.MV;
      case "COP" -> AddrMode.COP;
      default -> throw new IllegalStateException("Unknown mode tag: " + tag);
    };
  }

  private static String computeFullName(String mn, AddrMode mode) {
    if (("jsl".equals(mn) || "jml".equals(mn)) && mode == AddrMode.LONG) {
      return mn;
    }
    if ("pei".equals(mn) && mode == AddrMode.IND) {
      return mn;
    }
    return mn + mode.suffix();
  }

  private static Flow computeFlow(int code, String mn, AddrMode mode) {
    if (code == 0xC2 || code == 0xE2) {
      return Flow.WIDTH_CHANGE;
    }
    if (code == 0x20 || code == 0x22 || code == 0xFC) {
      return Flow.CALL;
    }
    if (code == 0x4C || code == 0x5C || code == 0x6C || code == 0x7C || code == 0xDC || code == 0x80 || code == 0x82) {
      return Flow.UNCOND_BRANCH;
    }
    if (code == 0x60 || code == 0x6B || code == 0x40 || code == 0x00 || code == 0xDB) {
      return Flow.TERM;
    }
    if (mode == AddrMode.REL8 && !"bra".equals(mn)) {
      return Flow.COND_BRANCH;
    }
    return Flow.CONT;
  }

  /** Returns the opcode descriptor for {@code opcode & 0xFF}. */
  public static Opcode byCode(int opcode) {
    if (opcode < 0 || opcode > 0xFF) {
      throw new IllegalArgumentException("Opcode out of range: " + opcode);
    }
    return BY_CODE[opcode];
  }

  /** Looks up an opcode descriptor by its canonical lowercase {@code .kasm} name, or {@code null}. */
  public static Opcode byFullName(String fullName) {
    Objects.requireNonNull(fullName, "fullName");
    return BY_NAME.get(fullName);
  }

  /** Returns the inverted opcode for a 65C816 conditional 8-bit branch (for branch relaxation). */
  public static int invertCondBranch(int opcode) {
    return switch (opcode) {
      case 0x10 -> 0x30; // bpl <-> bmi
      case 0x30 -> 0x10;
      case 0x50 -> 0x70; // bvc <-> bvs
      case 0x70 -> 0x50;
      case 0x90 -> 0xB0; // bcc <-> bcs
      case 0xB0 -> 0x90;
      case 0xD0 -> 0xF0; // bne <-> beq
      case 0xF0 -> 0xD0;
      default -> throw new IllegalArgumentException("Not a conditional branch opcode: " + opcode);
    };
  }
}
