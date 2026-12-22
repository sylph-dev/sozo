package sozo.kintsugi.res;

import java.io.IOException;

/** Read-only abstraction over a lifted project directory or overlay. */
public interface ProjectFileReader {
  boolean exists(String relPosixPath) throws IOException;

  byte[] read(String relPosixPath) throws IOException;
}
