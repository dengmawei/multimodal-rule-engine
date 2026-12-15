package io.gewu.platform.packages.admission.domain;

import java.io.*;
import java.nio.file.Path;

public interface ObjectStore {
  record Receipt(String versionId, String etag) {}

  record Stored(InputStream stream, long size, String versionId, String etag)
      implements AutoCloseable {
    public void close() throws IOException {
      stream.close();
    }
  }

  /**
   * Caller must own the sole durable write grant for a new key. Never retry an unknown write.
   * Defensive HEAD rejects existing keys; it is not a substitute for the repository grant.
   */
  Receipt put(String key, Path bytes, long size, String digest) throws IOException;

  Stored open(String key, String versionId) throws IOException;

  void delete(String key, String versionId) throws IOException;

  final class Missing extends IOException {
    public Missing() {
      super("OBJECT_NOT_FOUND");
    }
  }
}
