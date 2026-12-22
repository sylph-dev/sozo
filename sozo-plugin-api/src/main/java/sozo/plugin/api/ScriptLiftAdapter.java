package sozo.plugin.api;

import java.util.Collection;
import java.util.List;
import sozo.plugin.compiler.GenericBankPartitioner;
import sozo.plugin.compiler.GenericCfg;
import sozo.plugin.compiler.GenericCfgStructurer;

/**
 * Optional capability adapter bridging a game-specific script bytecode/ASM dialect into Sozo's
 * shared compiler optimization core ({@link GenericCfgStructurer} and {@link
 * GenericBankPartitioner}).
 */
public interface ScriptLiftAdapter {

  /** Stable identifier for the game's script dialect (e.g. {@code "custom-vm-65816"}). */
  String scriptDialect();

  /** Lists addressable script IDs in the given headerless ROM. */
  List<String> listScriptIds(byte[] headerlessRom);

  /** Lifts one game-specific script into a game-agnostic {@link GenericCfg}. */
  GenericCfg liftToCfg(byte[] headerlessRom, String scriptId);

  /**
   * Prepares a game-agnostic {@link GenericBankPartitioner.PartitionInput} for the given scripts
   * (with bank pockets, hard {@code SAME_BANK} edges, call edges, and local literals).
   */
  GenericBankPartitioner.PartitionInput preparePartitionInput(
      byte[] headerlessRom, Collection<String> scriptIds);

  /** Convenience pipeline: lifts {@code scriptId} to {@link GenericCfg} and structures it. */
  default GenericCfgStructurer.StructuredCfgResult liftAndStructure(
      byte[] headerlessRom, String scriptId) {
    return GenericCfgStructurer.structure(liftToCfg(headerlessRom, scriptId));
  }

  /** Convenience pipeline: prepares partition input and runs {@link GenericBankPartitioner}. */
  default GenericBankPartitioner.PartitionResult partitionScripts(
      byte[] headerlessRom, Collection<String> scriptIds) {
    return GenericBankPartitioner.partition(preparePartitionInput(headerlessRom, scriptIds));
  }
}
