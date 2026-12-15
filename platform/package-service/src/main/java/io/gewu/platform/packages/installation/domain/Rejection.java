package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.InstallReport;
import java.util.Objects;

/** Internal terminal decision; cleanup remains a separate, retained responsibility. */
public record Rejection(
    String operationId,
    String sourceOperationId,
    String spaceId,
    String attemptId,
    String hostId,
    ValidationBinding binding,
    InstallReport report,
    String code) {
  public Rejection {
    new Identity(operationId);
    new Identity(sourceOperationId);
    new Identity(spaceId);
    new Identity(attemptId);
    new Identity(hostId);
    Objects.requireNonNull(binding);
    Objects.requireNonNull(report);
    if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,63}"))
      throw new IllegalArgumentException("invalid rejection code");
  }
}
