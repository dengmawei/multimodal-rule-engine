package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.InstallReport;
import io.gewu.platform.packages.materials.PackageInventory;
import java.util.Objects;

/** Internal persistence command. Never accepted from an HTTP client or plugin. */
public record Registration(
    String operationId,
    String sourceOperationId,
    String spaceId,
    String attemptId,
    String hostId,
    ValidationBinding binding,
    InstallReport report,
    Manifest manifest,
    PackageInventory inventory) {
  public Registration {
    new Identity(operationId);
    new Identity(sourceOperationId);
    new Identity(spaceId);
    new Identity(attemptId);
    new Identity(hostId);
    Objects.requireNonNull(binding);
    Objects.requireNonNull(report);
    Objects.requireNonNull(manifest);
    Objects.requireNonNull(inventory);
    if (!manifest.equals(inventory.manifest())
        || !report.packageDigest().equals(inventory.packageDigest()))
      throw new IllegalArgumentException("registration inventory binding mismatch");
  }
}
