package io.gewu.platform.packages.lifecycle.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.installation.domain.VersionDecision;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.lifecycle.domain.*;
import java.time.Clock;
import java.util.Objects;

public final class CatalogLifecycleService {
  public record Receipt(String operationId,String spaceId,String requestId,String packageDigest,
      String action,String status,String expectedGeneration,String acceptedGeneration) {}
  private final CatalogLifecycleStore store;
  private final Clock clock;
  public CatalogLifecycleService(CatalogLifecycleStore store,Clock clock){this.store=Objects.requireNonNull(store);this.clock=Objects.requireNonNull(clock);}
  public record VersionReceipt(String actorId, String requestId, String operatorType, String digest,
      String catalogGeneration, String validationAttemptId, VersionDecision.Action action, String reason) {}

  /** 只有空间管理员可审核；按原请求重试返回初始决定，避免超时后重复改变推荐版。 */
  public VersionReceipt decide(TestIdentityRealm.Authentication auth, String space, String request, PackageDigest digest,
      long generation, VersionDecision.Action action, String reason) {
    var scope = auth.require(space, Permission.MANAGE, clock.instant());

    CatalogAction.validateReason(reason);
    var decision = store.decide(scope, new AuditActor(auth.actorId(), auth.serviceActor()), request, digest,
        generation, Objects.requireNonNull(action), reason);

    return new VersionReceipt(decision.actorId(), decision.requestId(), decision.operatorType(), decision.digest(),
        Long.toString(decision.catalogGeneration()), decision.validationAttemptId(), decision.action(), decision.reason());
  }

  public Receipt disable(TestIdentityRealm.Authentication auth,String space,String request,PackageDigest digest,long generation,String reason) {
    var scope=auth.require(space,Permission.MANAGE,clock.instant());new Identity(request);Objects.requireNonNull(digest);
    if(generation<0||generation==Long.MAX_VALUE)throw new IllegalArgumentException("invalid generation");
    CatalogAction.validateReason(reason);
    return receipt(store.disable(scope,new AuditActor(auth.actorId(),auth.serviceActor()),request,digest,generation,reason));
  }
  public Receipt byRequest(TestIdentityRealm.Authentication auth,String space,String request) {
    var scope=auth.require(space,Permission.READ,clock.instant());new Identity(request);
    var row=store.byRequest(scope,new AuditActor(auth.actorId(),auth.serviceActor()),request);
    if(row==null)throw new AdmissionException("CATALOG_ACTION_NOT_FOUND",404);
    return receipt(row);
  }
  private Receipt receipt(CatalogAction row){return new Receipt(row.operationId(),row.spaceId(),row.requestId(),row.digest(),
      row.action(),row.status(),Long.toString(row.expectedGeneration()),Long.toString(row.acceptedGeneration()));}
}
