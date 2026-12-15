package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.Identity;
import java.util.List;

/** Durable request accepted for one material-use cycle. It is not proof of process termination. */
public record CancellationReceipt(
    String operationId,
    String materialUseId,
    String actorId,
    String requestId,
    long expectedGeneration,
    String reason) {
  public CancellationReceipt {
    for (String value : List.of(operationId, materialUseId, actorId, requestId))
      new Identity(value);
    if (expectedGeneration < 0
        || reason == null
        || reason.isBlank()
        || reason.length() > 512
        || reason.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("bounded cancellation reason and generation required");
  }
}
