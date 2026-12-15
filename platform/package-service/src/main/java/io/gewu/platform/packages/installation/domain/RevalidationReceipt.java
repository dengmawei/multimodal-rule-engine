package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.*;
import java.util.*;

/** Immutable acceptance fact, not the current operation state or permission to execute a plugin. */
public record RevalidationReceipt(
    String operationId,
    String actorId,
    String requestId,
    String previousAttemptId,
    long expectedGeneration,
    long acceptedGeneration,
    String materialUseId,
    String profileDigest,
    String sdkDigest,
    String trustPolicyDigest,
    String reason) {
  public RevalidationReceipt {
    for (String id : List.of(operationId, actorId, requestId, previousAttemptId, materialUseId))
      new Identity(id);
    for (String digest : List.of(profileDigest, sdkDigest, trustPolicyDigest))
      new PackageDigest(digest);
    if (expectedGeneration < 0
        || acceptedGeneration <= expectedGeneration
        || acceptedGeneration - expectedGeneration != 1)
      throw new IllegalArgumentException("invalid revalidation generation");
    validateReason(reason);
  }

  public static void validateReason(String reason) {
    if (reason == null
        || reason.isBlank()
        || reason.length() > 512
        || reason.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("bounded explicit revalidation reason required");
  }

  public ValidationBinding binding() {
    return new ValidationBinding(
        new PackageDigest(profileDigest),
        new PackageDigest(sdkDigest),
        new PackageDigest(trustPolicyDigest));
  }
}
