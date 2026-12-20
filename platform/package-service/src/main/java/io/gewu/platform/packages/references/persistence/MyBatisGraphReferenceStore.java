package io.gewu.platform.packages.references.persistence;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.packages.installation.persistence.VersionAdmission;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.references.domain.*;
import java.time.Clock;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 包服务单事务权威：关闭门 → 原材料 → 目录 → 引用。与移除共享材料/目录锁顺序。
 * 原引用在禁用/重验之后仍是历史事实；只有首次获取才按当前目录代次及 AVAILABLE 准入。
 */
public final class MyBatisGraphReferenceStore implements GraphReferenceStore {
  private final GraphReferenceMapper mapper;
  private final InstallationMapper catalog;
  private final AdmissionMapper materials;
  private final TransactionTemplate tx;
  private final Clock clock;
  public MyBatisGraphReferenceStore(GraphReferenceMapper mapper, InstallationMapper catalog,
      AdmissionMapper materials, TransactionTemplate tx, Clock clock) {
    this.mapper = Objects.requireNonNull(mapper); this.catalog = Objects.requireNonNull(catalog);
    this.materials = Objects.requireNonNull(materials); this.tx = Objects.requireNonNull(tx); this.clock = Objects.requireNonNull(clock);
  }
  private static AdmissionException conflict(String code) { return new AdmissionException(code, 409); }
  private static <T> T found(T row, String code) {
    if (row == null) throw new AdmissionException(code, 404); return row;
  }
  private static void changed(int rows) {
    if (rows != 1) throw new IllegalStateException("GRAPH_REFERENCE_ATOMIC_WRITE_FAILED");
  }
  private static void holder(GraphPackageReference row, String service) {
    if (!row.serviceActor().equals(service)) throw new AdmissionException("GRAPH_REFERENCE_HOLDER_MISMATCH", 403);
  }
  private void authorized(long deadline) {
    if (deadline <= clock.millis()) throw new AdmissionException("IDENTITY_EXPIRED", 401);
  }
  private GraphReferenceMapper.Gate gate(Scope scope, String service, String id) {
    new Identity(service); new Identity(id);
    mapper.ensureGate(scope, service, id);
    var row = found(mapper.lockGate(scope, id), "GRAPH_REFERENCE_NOT_FOUND");
    if (!row.serviceActor().equals(service)) throw new AdmissionException("GRAPH_REFERENCE_HOLDER_MISMATCH", 403);
    return row;
  }
  private GraphPackageReference replay(GraphPackageReference row, AuditActor actor, Acquire request) {
    holder(row, actor.serviceActor());
    if (!row.actorId().equals(actor.actorId())) throw new AdmissionException("GRAPH_REFERENCE_HOLDER_MISMATCH", 403);
    if (!row.referenceId().equals(request.referenceId()) || !row.requestId().equals(request.requestId())
        || request.purpose() != row.purpose()
        || (request.planValidationAttempt() != null && !request.planValidationAttempt().equals(row.validationAttemptId()))
        || !row.graphId().equals(request.graphId()) || !row.digest().equals(request.digest())
        || !row.operatorType().equals(request.operatorType()) || row.catalogGeneration() != request.expectedGeneration())
      throw conflict("GRAPH_REFERENCE_REQUEST_CONFLICT");
    return row;
  }
  private void audit(Scope scope, String id, AuditActor actor, String event, String detail) {
    changed(materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(), scope.tenantId(), scope.orgId(),
        id, actor.actorId(), actor.serviceActor(), event, detail)));
  }
  public GraphPackageReference acquire(Scope scope, AuditActor actor, Acquire request, long deadline) {
    Objects.requireNonNull(scope); Objects.requireNonNull(actor); Objects.requireNonNull(request);
    new Identity(Objects.requireNonNull(actor.serviceActor())); authorized(deadline);
    try {
      return tx.execute(status -> {
        var gate = gate(scope, actor.serviceActor(), request.referenceId());
        authorized(deadline);
        // 在 gate 锁后开始一致性读取，关闭同 refId 的操作不能并发覆盖此处的原结果。
        var prior = byRequest(scope, actor, request.requestId());
        if (prior != null) return replay(prior, actor, request);
        var sameId = mapper.find(scope, request.referenceId());
        if (sameId != null) return replay(sameId, actor, request);
        if (gate.state().equals("CLOSED")) throw conflict("GRAPH_REFERENCE_CLOSED");
        var observed = found(catalog.catalog(scope, request.digest()), "CATALOG_NOT_FOUND");
        var source = found(materials.lock(scope, observed.sourceOperationId()), "OPERATION_NOT_FOUND");
        var installed = found(catalog.lockCatalog(scope, request.digest()), "CATALOG_NOT_FOUND");
        // 不同 refId 竞争同 requestId 时，锁材料后的当前读不能使用先前 RR 快照。
        var concurrent = mapper.lockRequest(scope, actor.actorId(), request.requestId());
        authorized(deadline);
        if (concurrent != null) return replay(concurrent, actor, request);
        if (installed.state() != PackageState.AVAILABLE) throw conflict("CATALOG_NOT_AVAILABLE");
        if (installed.catalogGeneration() != request.expectedGeneration()) throw conflict("CATALOG_GENERATION_CONFLICT");
        if (!Admission.READY.equals(source.phase()) || !source.operationId().equals(installed.sourceOperationId())
            || !source.digest().equals(installed.digest())) throw conflict("MATERIAL_NOT_READY");
        if (materials.removalRequested(scope, source.operationId()) != null) throw conflict("PACKAGE_REMOVAL_REQUESTED");
        var manifest = new ManifestJsonCodec().read(installed.manifestJson());
        if (!manifest.operatorType().equals(request.operatorType())) throw conflict("OPERATOR_TYPE_MISMATCH");
        if (request.planValidationAttempt() != null && !request.planValidationAttempt().equals(installed.attemptId()))
          throw conflict("CATALOG_VALIDATION_ATTEMPT_CONFLICT");
        VersionAdmission.requireListed(catalog, installed, manifest);
        authorized(deadline);
        var row = new GraphPackageReference(request.referenceId(), scope.tenantId(), scope.orgId(), scope.spaceId(),
            actor.actorId(), actor.serviceActor(), request.requestId(), request.graphId(), installed.digest(), manifest.operatorType(),
            installed.catalogGeneration(), installed.operationId(), source.operationId(), installed.attemptId(), UUID.randomUUID().toString(), "ACTIVE", request.purpose());
        changed(mapper.insert(row));
        changed(materials.acquire(scope, source.operationId(), row.materialUseId(), row.graphId(), row.purpose().name(), row.actorId()));
        audit(scope, row.referenceId(), actor, row.purpose() + "_REFERENCE_ACQUIRED", row.graphId());
        return row;
      });
    } catch (DuplicateKeyException collision) {
      // 只在原事务回滚后查询赢家；不能把不同内容或不同 holder 的唯一键碰撞当成幂等成功。
      authorized(deadline);
      var prior = byRequest(scope, actor, request.requestId());
      if (prior != null) return replay(prior, actor, request);
      throw conflict("GRAPH_REFERENCE_REQUEST_CONFLICT");
    }
  }
  public GraphPackageReference byRequest(Scope scope, AuditActor actor, String request) {
    new Identity(request); new Identity(Objects.requireNonNull(actor.serviceActor()));
    var row = mapper.byRequest(scope, actor.actorId(), request);
    if (row != null) holder(row, actor.serviceActor());
    return row;
  }
  public GraphPackageReference get(Scope scope, String service, String id) {
    new Identity(id); new Identity(service);
    var row = found(mapper.find(scope, id), "GRAPH_REFERENCE_NOT_FOUND"); holder(row, service); return row;
  }
  public CloseReceipt close(Scope scope, String service, String id) {
    return tx.execute(status -> {
      var gate = gate(scope, service, id);
      if (!gate.state().equals("CLOSED")) {
        changed(mapper.closeGate(scope, service, id));
        // 实际释放者是服务，原用户即使已经退出也不能阻止既有责任清理。
        audit(scope, id, AuditActor.user(service), "GRAPH_REFERENCE_CLOSE_REQUESTED", id);
      }
      var observed = mapper.find(scope, id);
      if (observed == null) return new CloseReceipt(id, "CLOSED_BEFORE_ACQUIRE");
      holder(observed, service);
      if (observed.state().equals("RELEASED")) return new CloseReceipt(id, "RELEASED");
      found(materials.lock(scope, observed.sourceOperationId()), "OPERATION_NOT_FOUND");
      found(catalog.lockCatalog(scope, observed.digest()), "CATALOG_NOT_FOUND");
      var row = found(mapper.lock(scope, id), "GRAPH_REFERENCE_NOT_FOUND"); holder(row, service);
      var use = materials.findUse(scope, row.sourceOperationId(), row.materialUseId());
      if (use == null || use.released() || !use.purpose().equals(row.purpose().name()) || !use.holderId().equals(row.graphId())
          || !use.actorId().equals(row.actorId())) throw conflict("MATERIAL_PROTECTION_MISSING");
      changed(materials.release(scope, row.sourceOperationId(), row.materialUseId(), row.actorId()));
      changed(mapper.release(scope, id));
      audit(scope, id, AuditActor.user(service), row.purpose() + "_REFERENCE_RELEASED", row.graphId());
      return new CloseReceipt(id, "RELEASED");
    });
  }
}
