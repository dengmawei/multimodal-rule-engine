package io.gewu.platform.packages.references.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;

/** 精确图用途绑定。ACTIVE 只表示引用未释放，不代表当前目录可新增使用或仍获执行许可。 */
public record GraphPackageReference(String referenceId, String tenantId, String orgId, String spaceId,
    String actorId, String serviceActor, String requestId, String graphId, String digest,
    String operatorType, long catalogGeneration, String catalogOperationId, String sourceOperationId,
    String validationAttemptId, String materialUseId, String state, PackageReference.Purpose purpose) {
  public GraphPackageReference {
    for (String value : List.of(referenceId, actorId, serviceActor, requestId, graphId,
        catalogOperationId, sourceOperationId, validationAttemptId, materialUseId)) new Identity(value);
    if (!new Scope(tenantId, orgId).spaceId().equals(spaceId)) throw new IllegalArgumentException("reference scope mismatch");
    new PackageDigest(digest);
    GraphReferenceStore.Acquire.validateType(operatorType);
    if (purpose != PackageReference.Purpose.PLAN && purpose != PackageReference.Purpose.GRAPH)
      throw new IllegalArgumentException("invalid reference purpose");
    if (catalogGeneration < 0 || !Set.of("ACTIVE", "RELEASED").contains(state))
      throw new IllegalArgumentException("invalid graph reference state");
  }
  public Scope scope() { return new Scope(tenantId, orgId); }
  public PackageReference publicReference() {
    return new PackageReference(new Identity(referenceId), new Identity(spaceId), new PackageDigest(digest),
        purpose, purpose.name(), new Identity(graphId), new Revision(Long.toString(catalogGeneration)), null);
  }
}
