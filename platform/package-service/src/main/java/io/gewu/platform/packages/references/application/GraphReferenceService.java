package io.gewu.platform.packages.references.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.references.domain.*;
import java.time.Clock;
import java.util.*;

/** 已验证用户＋持有服务接纳新引用；服务可以独立结算旧责任，但不能据此替用户新建绑定。 */
public final class GraphReferenceService {
  public record Receipt(String referenceId, String spaceId, String graphId, String packageDigest,
      String operatorType, String catalogGeneration, String catalogOperationId, String sourceOperationId,
      String validationAttemptId, String state) {}
  public record Authorization(String tenantId, String orgId, String spaceId, String actorId,
                              String serviceActor, String validUntilMillis, boolean writable) {}
  private final GraphReferenceStore store;
  private final Clock clock;
  public GraphReferenceService(GraphReferenceStore store, Clock clock) {
    this.store = Objects.requireNonNull(store); this.clock = Objects.requireNonNull(clock);
  }
  private Scope delegated(TestIdentityRealm.Authentication auth, String space) {
    new Identity(space);
    if (auth == null || auth.service() == null || !auth.service().service() || auth.user().service())
      throw new AdmissionException("GRAPH_SERVICE_REQUIRED", 403);
    return auth.require(space, Permission.READ, clock.instant());
  }
  private long deadline(TestIdentityRealm.Authentication auth) {
    return Math.min(auth.user().expiresAt().toEpochMilli(), auth.service().expiresAt().toEpochMilli());
  }
  private Scope serviceScope(TestIdentityRealm.Account service, String space) {
    new Identity(space);
    if (!service.service()) throw AdmissionException.forbidden();
    if (!clock.instant().isBefore(service.expiresAt())) throw new AdmissionException("IDENTITY_EXPIRED", 401);
    return service.grants().entrySet().stream()
        .filter(e -> e.getKey().spaceId().equals(space) && e.getValue().contains(Permission.DELEGATE))
        .map(Map.Entry::getKey).findFirst().orElseThrow(AdmissionException::forbidden);
  }
  public Authorization authorize(TestIdentityRealm.Authentication auth, String space) {
    var scope = delegated(auth, space);
    return new Authorization(scope.tenantId(), scope.orgId(), space, auth.actorId(), auth.serviceActor(),
        Long.toString(deadline(auth)), auth.user().grants().get(scope).contains(Permission.GRAPH_WRITE));
  }

  /** 读取图、使用调试资源、查看调试样本分别裁决。编辑图本身不授予启动调试的权限。 */
  public Authorization authorizeDebug(TestIdentityRealm.Authentication auth, String space, boolean readSamples) {
    var identity = authorize(auth, space);
    auth.require(space, Permission.DEBUG_RUN, clock.instant());
    if (readSamples) auth.require(space, Permission.SAMPLE_RESULT_READ, clock.instant());
    return identity;
  }
  public Receipt acquire(TestIdentityRealm.Authentication auth, String space, GraphReferenceStore.Acquire request) {
    var scope = delegated(auth, space);
    auth.require(space, Permission.GRAPH_WRITE, clock.instant());
    return receipt(store.acquire(scope, new AuditActor(auth.actorId(), auth.serviceActor()), request, deadline(auth)));
  }
  public Receipt byRequest(TestIdentityRealm.Authentication auth, String space, String request) {
    var row = store.byRequest(delegated(auth, space), new AuditActor(auth.actorId(), auth.serviceActor()), request);
    if (row == null) throw new AdmissionException("GRAPH_REFERENCE_NOT_FOUND", 404);
    return receipt(row);
  }
  public Receipt get(TestIdentityRealm.Account service, String space, String id) {
    return receipt(store.get(serviceScope(service, space), service.actorId(), id));
  }
  public GraphReferenceStore.CloseReceipt close(TestIdentityRealm.Account service, String space, String id) {
    return store.close(serviceScope(service, space), service.actorId(), id);
  }
  private static Receipt receipt(GraphPackageReference row) {
    return new Receipt(row.referenceId(), row.spaceId(), row.graphId(), row.digest(), row.operatorType(),
        Long.toString(row.catalogGeneration()), row.catalogOperationId(), row.sourceOperationId(), row.validationAttemptId(), row.state());
  }
}
