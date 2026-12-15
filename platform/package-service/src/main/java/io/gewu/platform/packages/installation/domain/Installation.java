package io.gewu.platform.packages.installation.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;

/**
 * Canonical space/digest installation responsibility. No mutable runtime or persistence handles.
 */
public record Installation(
    String operationId,
    String sourceOperationId,
    String uploadId,
    String tenantId,
    String orgId,
    String spaceId,
    String actorId,
    String digest,
    PackageState state,
    String attemptId,
    String ownerHostId,
    String profileDigest,
    String sdkDigest,
    String trustPolicyDigest,
    String materialUseId,
    String catalogUseId,
    long revision,
    long catalogGeneration,
    String reportJson,
    String manifestJson,
    String errorCode) {
  public Installation {
    for (String id : List.of(operationId, sourceOperationId, uploadId, actorId, materialUseId))
      new Identity(id);
    var scope = new Scope(tenantId, orgId);
    if (!scope.spaceId().equals(spaceId))
      throw new IllegalArgumentException("space ownership mismatch");
    new PackageDigest(digest);
    new PackageDigest(profileDigest);
    new PackageDigest(sdkDigest);
    new PackageDigest(trustPolicyDigest);
    Objects.requireNonNull(state);
    if ((attemptId == null) != (ownerHostId == null))
      throw new IllegalArgumentException("attempt and host must be paired");
    if (attemptId != null) {
      new Identity(attemptId);
      new Identity(ownerHostId);
    }
    if (catalogUseId != null) new Identity(catalogUseId);
    if (revision < 0 || catalogGeneration < 0)
      throw new IllegalArgumentException("negative revision");
    if (state == PackageState.VALIDATING && attemptId == null)
      throw new IllegalArgumentException("validation must have durable attempt");
    if (state == PackageState.AVAILABLE
        && (catalogUseId == null || reportJson == null || manifestJson == null))
      throw new IllegalArgumentException("available requires catalog protection and evidence");
  }

  public Scope scope() {
    return new Scope(tenantId, orgId);
  }

  public ValidationBinding binding() {
    return new ValidationBinding(
        new PackageDigest(profileDigest),
        new PackageDigest(sdkDigest),
        new PackageDigest(trustPolicyDigest));
  }
}
