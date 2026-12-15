package io.gewu.platform.workbench.preview.domain;

import io.gewu.platform.contracts.*;
import java.util.*;

/** Workbench-owned lifecycle. No user bearer, resource credential or editor draft is durable here. */
public record PreviewSession(String sessionId, String tenantId, String orgId, String spaceId,
    String actorId, String serviceActor, String requestId, String grantId, String pageInstanceId,
    String nodeId, String digest, long catalogGeneration, long deadlineMillis, boolean readOnly,
    String phase, long revision, String closeReason, String errorCode) {
  public PreviewSession {
    for (var id : List.of(sessionId,tenantId,orgId,spaceId,actorId,serviceActor,requestId,grantId,pageInstanceId,nodeId)) new Identity(id);
    new PackageDigest(digest);
    if (catalogGeneration < 0 || revision < 0 || deadlineMillis <= 0) throw new IllegalArgumentException("invalid session bounds");
    if (!Set.of("PREPARING","ACTIVE","CLOSING","CLOSED").contains(phase)) throw new IllegalArgumentException("invalid session phase");
    for (String code : new String[]{closeReason,errorCode})
      if (code != null && !code.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("invalid reason code");
  }
  public static PreviewSession proposed(PreviewIdentity identity, String request, String digest, long generation, long deadline) {
    return new PreviewSession(id(), identity.tenantId(), identity.orgId(), identity.spaceId(), identity.actorId(),
        identity.serviceActor(), request, id(), id(), id(), digest, generation, Math.min(deadline,identity.validUntilMillis()),
        identity.readOnly(), "PREPARING", 0, null, null);
  }
  private static String id() { return UUID.randomUUID().toString(); }
}
