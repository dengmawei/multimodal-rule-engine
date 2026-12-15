package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import java.util.*;

/**
 * Child observation only. Process termination and protected material release are supervisor facts.
 */
public record VerificationResult(
    Identity attemptId,
    Identity spaceId,
    PackageDigest packageDigest,
    PackageDigest sdkDigest,
    PackageDigest validationProfileDigest,
    Status status,
    String code,
    int constructedEntries,
    boolean loaderClosed,
    int remainingThreads,
    String javaRuntime,
    Set<String> unverified) {
  public VerificationResult {
    Objects.requireNonNull(attemptId);
    Objects.requireNonNull(spaceId);
    Objects.requireNonNull(packageDigest);
    Objects.requireNonNull(sdkDigest);
    Objects.requireNonNull(validationProfileDigest);
    Objects.requireNonNull(status);
    new Identity(code);
    if (constructedEntries < 0 || constructedEntries > 34 || remainingThreads < 0)
      throw new IllegalArgumentException("invalid observation count");
    Objects.requireNonNull(javaRuntime);
    unverified = Set.copyOf(unverified);
    if (status == Status.PASS
        && (!loaderClosed || remainingThreads != 0 || constructedEntries < 2))
      throw new IllegalArgumentException("pass contradicts observation");
  }

  public enum Status {
    PASS,
    FAIL
  }
}
