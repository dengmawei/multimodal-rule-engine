package io.gewu.platform.packages.lifecycle.domain;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;

/** Every accepted action owns its local audit intent in the catalog transaction. */
public interface CatalogLifecycleStore {
  CatalogAction disable(Scope scope,AuditActor actor,String requestId,PackageDigest digest,long expectedGeneration,String reason);
  CatalogAction byRequest(Scope scope,AuditActor actor,String requestId);
}
