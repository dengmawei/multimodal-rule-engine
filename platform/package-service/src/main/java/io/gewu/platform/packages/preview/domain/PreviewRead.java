package io.gewu.platform.packages.preview.domain;

import io.gewu.platform.contracts.*;
import java.time.Instant;
import java.util.Set;

/** A real source-material read; expiry is deliberately not completion evidence. */
public record PreviewRead(String readId, String grantId, String materialUseId,
    String hostFingerprint, long processId, String processStart, String state) {
  public PreviewRead {
    new Identity(readId); new Identity(grantId); new Identity(materialUseId);
    new Owner(hostFingerprint, processId, processStart);
    if (!Set.of("READING", "ENDED").contains(state)) throw new IllegalArgumentException("invalid read state");
  }
  public Owner owner() { return new Owner(hostFingerprint, processId, processStart); }
  public record Owner(String hostFingerprint, long processId, String processStart) {
    public Owner {
      new PackageDigest(hostFingerprint);
      if (processId <= 0) throw new IllegalArgumentException("process identity required");
      Instant.parse(processStart);
    }
  }
}
