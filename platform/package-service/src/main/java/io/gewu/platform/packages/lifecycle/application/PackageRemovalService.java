package io.gewu.platform.packages.lifecycle.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.lifecycle.domain.*;
import java.time.Clock;

/** 管理授权在接纳时固化；后续调度履行原持久责任，查询不触发删除。 */
public final class PackageRemovalService {
  public record Receipt(String operationId,String requestId,String spaceId,String packageDigest,
      String catalogOperationId,String expectedGeneration,String acceptedGeneration,String status,String pendingCode){}
  private final PackageRemovalStore store;private final Clock clock;
  public PackageRemovalService(PackageRemovalStore store,Clock clock){this.store=store;this.clock=clock;}
  public Receipt accept(TestIdentityRealm.Authentication auth,String space,String request,PackageDigest digest,long generation,String reason){
    var scope=auth.require(space,Permission.MANAGE,clock.instant());
    new Identity(request);java.util.Objects.requireNonNull(digest);CatalogAction.validateReason(reason);
    if(generation<0||generation==Long.MAX_VALUE)throw new IllegalArgumentException("invalid generation");
    return receipt(store.accept(scope,new AuditActor(auth.actorId(),auth.serviceActor()),request,digest,generation,reason));
  }
  public Receipt byRequest(TestIdentityRealm.Authentication auth,String space,String request){
    var scope=auth.require(space,Permission.READ,clock.instant());
    new Identity(request);
    var row=store.byRequest(scope,new AuditActor(auth.actorId(),auth.serviceActor()),request);
    if(row==null)throw new AdmissionException("REMOVAL_NOT_FOUND",404);return receipt(row);
  }
  public Receipt get(TestIdentityRealm.Authentication auth,String space,String id){
    var scope=auth.require(space,Permission.MANAGE,clock.instant());new Identity(id);return receipt(store.get(scope,id));
  }
  private Receipt receipt(PackageRemoval row){return new Receipt(row.operationId(),row.requestId(),row.spaceId(),row.digest(),row.catalogOperationId(),
      Long.toString(row.expectedGeneration()),Long.toString(row.acceptedGeneration()),row.status(),row.lastError());}
}
