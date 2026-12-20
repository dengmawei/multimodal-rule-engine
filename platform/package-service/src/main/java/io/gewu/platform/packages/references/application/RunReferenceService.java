package io.gewu.platform.packages.references.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.references.domain.*;
import java.time.Clock;
import java.util.Map;

/** 新引用需用户启动授权和受信控制服务。原引用释放由拥有该责任的控制服务结算。 */
public final class RunReferenceService {
  public record Authorization(String tenantId,String orgId,String spaceId,String actorId,String serviceActor,String validUntilMillis) {}
  public record Receipt(String referenceId,String requestId,String spaceId,String runId,String runSpecFingerprint,
      String packageDigest,String operatorType,String catalogGeneration,String catalogOperationId,String sourceOperationId,
      String validationAttemptId,String state) {}
  public record RecoveryReceipt(String referenceId,String checkpointId,String parentReferenceId,String spaceId,String runId,
      String runSpecFingerprint,String packageDigest,String operatorType,String catalogGeneration,String sourceOperationId,
      String validationAttemptId,String state) {}

  private final RunReferenceStore store;
  private final Clock clock;

  public RunReferenceService(RunReferenceStore store,Clock clock) {
    this.store=store; this.clock=clock;
  }

  public Authorization authorize(TestIdentityRealm.Authentication auth,String space) {
    return authorization(auth,delegated(auth,space));
  }

  /** 运行概况只授权到当前组织空间，不授予提交命令、读取原材料或查看载荷的权限。 */
  public Authorization authorizeDebug(TestIdentityRealm.Authentication auth, String space) {
    return authorization(auth, delegated(auth, space, Permission.DEBUG_RUN));
  }

  public Authorization authorizeObservation(TestIdentityRealm.Authentication auth,String space) {
    return authorization(auth,delegated(auth,space,Permission.RUN_VIEW));
  }

  public Authorization authorizeSampleResults(TestIdentityRealm.Authentication auth,String space) {
    return authorization(auth,delegated(auth,space,Permission.SAMPLE_RESULT_READ));
  }

  /** 目录读权包含原始 Kafka 样本。写入另需专门授权，启动运行的权限不能替代。 */
  public Authorization authorizeAcquisition(TestIdentityRealm.Authentication auth, String space, boolean write) {
    var scope = delegated(auth, space, Permission.ACQUISITION_READ);
    if (write && !scope.equals(auth.require(space, Permission.ACQUISITION_WRITE, clock.instant())))
      throw AdmissionException.forbidden();

    return authorization(auth, scope);
  }

  public record AssetAuthorization(Authorization identity, boolean writable) {}

  /** 业务资产按组织空间授权，不向资产用户隐式授予 Kafka 原报文读取权。 */
  public AssetAuthorization authorizeAssets(TestIdentityRealm.Authentication auth, String space) {
    var scope = delegated(auth, space, Permission.ASSET_READ);
    return new AssetAuthorization(authorization(auth, scope),
        auth.user().grants().get(scope).contains(Permission.ASSET_WRITE));
  }

  private static Authorization authorization(TestIdentityRealm.Authentication auth,Scope scope) {
    return new Authorization(scope.tenantId(),scope.orgId(),scope.spaceId(),auth.actorId(),auth.serviceActor(),
        Long.toString(deadline(auth)));
  }

  public Receipt acquire(TestIdentityRealm.Authentication auth,String space,RunReferenceStore.Acquire request) {
    var scope=delegated(auth,space);
    return receipt(store.acquire(scope,new AuditActor(auth.actorId(),auth.serviceActor()),request,deadline(auth)));
  }

  /** 已取得 DEBUG_RUN 的用户只可经受信控制服务保管隔离运行所需的包。 */
  public Receipt acquireDebug(TestIdentityRealm.Authentication auth, String space, RunReferenceStore.Acquire request) {
    var scope = delegated(auth, space, Permission.DEBUG_RUN);
    return receipt(store.acquire(scope, new AuditActor(auth.actorId(), auth.serviceActor()), request, deadline(auth)));
  }

  public Receipt acquireRecovered(TestIdentityRealm.Authentication auth,String space,String recoveryReference,
      RunReferenceStore.AcquireRecovered request) {
    var scope=delegated(auth,space);
    return receipt(store.acquireRecovered(scope,new AuditActor(auth.actorId(),auth.serviceActor()),recoveryReference,
        request,deadline(auth)));
  }

  public Receipt getRecovered(TestIdentityRealm.Account service,String space,String recoveryReference,String reference) {
    return receipt(store.getRecovered(serviceScope(service,space),service.actorId(),recoveryReference,reference));
  }

  public Receipt query(TestIdentityRealm.Authentication auth,String space,String request) {
    var scope=delegated(auth,space);
    var row=store.byRequest(scope,new AuditActor(auth.actorId(),auth.serviceActor()),request);
    if (row==null) throw new AdmissionException("RUN_REFERENCE_NOT_FOUND",404);
    return receipt(row);
  }

  public Receipt get(TestIdentityRealm.Account service,String space,String reference) {
    return receipt(store.get(serviceScope(service,space),service.actorId(),reference));
  }

  public RunReferenceStore.CloseReceipt close(TestIdentityRealm.Account service,String space,String reference) {
    return store.close(serviceScope(service,space),service.actorId(),reference);
  }

  public RecoveryReceipt protectRecovery(TestIdentityRealm.Account service,String space,String parent,
      RunReferenceStore.ProtectRecovery request) {
    return recovery(store.protectRecovery(serviceScope(service,space),service.actorId(),parent,request));
  }

  public RecoveryReceipt getRecovery(TestIdentityRealm.Account service,String space,String reference) {
    return recovery(store.getRecovery(serviceScope(service,space),service.actorId(),reference));
  }

  public RecoveryReceipt releaseRecovery(TestIdentityRealm.Account service,String space,String reference) {
    return recovery(store.releaseRecovery(serviceScope(service,space),service.actorId(),reference));
  }

  private static RecoveryReceipt recovery(RecoveryPackageReference row) {
    return new RecoveryReceipt(row.referenceId(),row.checkpointId(),row.parentReferenceId(),row.spaceId(),row.runId(),
        row.runSpecFingerprint(),row.digest(),row.operatorType(),Long.toString(row.catalogGeneration()),row.sourceOperationId(),
        row.validationAttemptId(),row.state());
  }

  private Scope delegated(TestIdentityRealm.Authentication auth,String space) {
    return delegated(auth,space,Permission.RUN_START);
  }

  private Scope delegated(TestIdentityRealm.Authentication auth,String space,Permission permission) {
    if (auth==null || auth.service()==null || !auth.service().service() || auth.user().service())
      throw AdmissionException.forbidden();
    var scope=serviceScope(auth.service(),space);
    var now=clock.instant();
    if (!scope.equals(auth.require(space,Permission.READ,now)) || !scope.equals(auth.require(space,permission,now)))
      throw AdmissionException.forbidden();
    return scope;
  }

  private Scope serviceScope(TestIdentityRealm.Account service,String space) {
    new Identity(space);
    if (!service.service()) throw AdmissionException.forbidden();
    if (!clock.instant().isBefore(service.expiresAt())) throw new AdmissionException("IDENTITY_EXPIRED",401);
    return service.grants().entrySet().stream()
        .filter(entry -> entry.getKey().spaceId().equals(space) && entry.getValue().contains(Permission.DELEGATE)
            && entry.getValue().contains(Permission.RUN_CONTROL))
        .map(Map.Entry::getKey).findFirst().orElseThrow(AdmissionException::forbidden);
  }

  private static long deadline(TestIdentityRealm.Authentication auth) {
    return Math.min(auth.user().expiresAt().toEpochMilli(),auth.service().expiresAt().toEpochMilli());
  }

  private static Receipt receipt(RunPackageReference row) {
    return new Receipt(row.referenceId(),row.requestId(),row.spaceId(),row.runId(),row.runSpecFingerprint(),row.digest(),
        row.operatorType(),Long.toString(row.catalogGeneration()),row.catalogOperationId(),row.sourceOperationId(),
        row.validationAttemptId(),row.state());
  }
}
