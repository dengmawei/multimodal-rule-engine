package io.gewu.platform.workbench.preview.domain;

import io.gewu.platform.contracts.Identity;
import java.util.List;

/** Verified upstream projection, constructed by the identity adapter, not bound from browser JSON. */
public record PreviewIdentity(String tenantId, String orgId, String spaceId, String actorId,
    String serviceActor, long validUntilMillis, boolean readOnly) {
  public PreviewIdentity {
    for (var id : List.of(tenantId,orgId,spaceId,actorId,serviceActor)) new Identity(id);
    if (validUntilMillis <= 0) throw new IllegalArgumentException("identity expiry required");
  }
}
