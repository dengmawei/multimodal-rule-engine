package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.security.Scope;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * One retained verification attempt. Workspace identifiers are logical locators, never plugin
 * paths.
 */
public record InstallationAttempt(
    String operationId,
    String attemptId,
    String tenantId,
    String orgId,
    String spaceId,
    String actorId,
    String hostId,
    String workspaceId,
    String directoryKey,
    String digest,
    String profileDigest,
    String sdkDigest,
    String trustPolicyDigest,
    String materialUseId,
    String phase,
    String outcome,
    String reportJson,
    String manifestJson,
    String inventoryDigest,
    String errorCode,
    boolean resourcesReleased) {
  public InstallationAttempt {
    for (String id : List.of(operationId, attemptId, actorId, hostId, workspaceId, materialUseId))
      new Identity(id);
    if (!new Scope(tenantId, orgId).spaceId().equals(spaceId))
      throw new IllegalArgumentException("attempt scope mismatch");
    if (!directoryKey(operationId, attemptId).equals(directoryKey))
      throw new IllegalArgumentException("attempt locator mismatch");
    for (String value : List.of(digest, profileDigest, sdkDigest, trustPolicyDigest))
      new PackageDigest(value);
    if (inventoryDigest != null) new PackageDigest(inventoryDigest);
    if (!Set.of("PREPARING", "STARTING", "RUNNING", "TERMINATED", "CLEANED").contains(phase)
        || !Set.of("ACTIVE", "SUCCEEDED", "REJECTED").contains(outcome))
      throw new IllegalArgumentException("unknown attempt state");
    boolean terminal = Set.of("TERMINATED", "CLEANED").contains(phase);
    if (terminal == outcome.equals("ACTIVE") || resourcesReleased != phase.equals("CLEANED"))
      throw new IllegalArgumentException("attempt phase/outcome mismatch");
    if (terminal && reportJson == null)
      throw new IllegalArgumentException("terminal report required");
    if (outcome.equals("SUCCEEDED") && (manifestJson == null || inventoryDigest == null))
      throw new IllegalArgumentException("successful attempt requires inventory");
    if (outcome.equals("REJECTED") && errorCode == null)
      throw new IllegalArgumentException("rejection reason required");
  }

  public ValidationBinding binding() {
    return new ValidationBinding(
        new PackageDigest(profileDigest),
        new PackageDigest(sdkDigest),
        new PackageDigest(trustPolicyDigest));
  }

  public static String directoryKey(String operation, String attempt) {
    new Identity(operation);
    new Identity(attempt);
    return "attempt-"
        + PackageDigest.ofBytes((operation + "\0" + attempt).getBytes(StandardCharsets.UTF_8))
            .value()
            .substring(7);
  }
}
