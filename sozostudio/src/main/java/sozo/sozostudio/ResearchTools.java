package sozo.sozostudio;

import java.io.IOException;
import sozo.kintsugi.json.JsonObject;

/** Internal client for the attached Sylph instance(s). Returns the unwrapped tool result. */
@FunctionalInterface
public interface ResearchTools {
  JsonObject call(String tool, JsonObject args) throws IOException;

  /** Invokes {@code tool} against the specified region ({@code null} targets the primary region). */
  default JsonObject call(String regionId, String tool, JsonObject args) throws IOException {
    return call(tool, args);
  }
}
