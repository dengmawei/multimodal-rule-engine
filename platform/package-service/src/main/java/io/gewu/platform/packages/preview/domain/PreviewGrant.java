package io.gewu.platform.packages.preview.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;

/** Internal durable resource authorization. Never contains a bearer or resource credential. */
public record PreviewGrant(
    String grantId, String tenantId, String orgId, String spaceId, String actorId,
    String serviceActor, String requestId, String sessionId, String pageInstanceId,
    String operationId, String sourceOperationId, String digest, long catalogGeneration,
    String materialUseId, String tokenHash, long expiresAtMillis, boolean readOnly, String state) {
  public PreviewGrant {
    for (var id : List.of(grantId, actorId, serviceActor, requestId, sessionId, pageInstanceId,
        operationId, sourceOperationId, materialUseId)) new Identity(id);
    if (!new Scope(tenantId, orgId).spaceId().equals(spaceId))
      throw new IllegalArgumentException("space ownership mismatch");
    new PackageDigest(digest); new PackageDigest(tokenHash);
    if (catalogGeneration < 0 || expiresAtMillis <= 0) throw new IllegalArgumentException("invalid preview bounds");
    if (!Set.of("ACTIVE", "REVOKED", "RELEASED").contains(state)) throw new IllegalArgumentException("invalid preview state");
  }
  public Scope scope() { return new Scope(tenantId, orgId); }
}
