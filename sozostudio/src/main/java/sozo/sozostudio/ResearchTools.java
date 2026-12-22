package sozo.sozostudio;

import java.io.IOException;
import sozo.kintsugi.json.JsonObject;

/** Internal client for the primary Sylph instance. Returns the unwrapped tool result. */
@FunctionalInterface
public interface ResearchTools {
  JsonObject call(String tool, JsonObject args) throws IOException;
}
