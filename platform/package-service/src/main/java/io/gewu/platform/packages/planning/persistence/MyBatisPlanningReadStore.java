package io.gewu.platform.packages.planning.persistence;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.packages.installation.persistence.VersionAdmission;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.planning.PlanningReadStore;
import io.gewu.platform.packages.references.domain.RunPackageReference;
import io.gewu.platform.packages.references.persistence.RunReferenceMapper;
import java.time.Clock;
import java.util.*;
import org.springframework.transaction.support.*;

/** 材料锁先于目录锁，与移除和 GRAPH 用途保持同一顺序。 */
public final class MyBatisPlanningReadStore implements PlanningReadStore {
  private final PlanningReadMapper reads;
  private final AdmissionMapper materials;
  private final InstallationMapper catalog;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final AuditActor releaseActor;

  public MyBatisPlanningReadStore(PlanningReadMapper reads, AdmissionMapper materials,
      InstallationMapper catalog, TransactionTemplate tx, Clock clock, String serviceActor) {
    this.reads = Objects.requireNonNull(reads);
    this.materials = Objects.requireNonNull(materials);
    this.catalog = Objects.requireNonNull(catalog);
    this.tx = Objects.requireNonNull(tx);
    this.clock = Objects.requireNonNull(clock);
    this.releaseActor = AuditActor.user(serviceActor);
  }

  @Override
  public Admitted acquire(Scope scope, AuditActor actor, String id, Binding binding, Owner owner,
      PackageDigest sdkDigest, long deadline) {
    requireIndependentTransaction();
    new Identity(id);
    new Identity(Objects.requireNonNull(actor.serviceActor()));
    authorized(deadline);
    return tx.execute(status -> {
      var observed = catalog.catalog(scope, binding.digest().value());
      if (observed == null) throw new AdmissionException("CATALOG_NOT_FOUND", 404);
      var source = materials.lock(scope, observed.sourceOperationId());
      var installed = catalog.lockCatalog(scope, binding.digest().value());
      authorized(deadline);
      if (installed == null || installed.state() != PackageState.AVAILABLE)
        throw conflict("CATALOG_NOT_AVAILABLE");
      // 第一次目录查询只用于定位材料。代次变化后不混用旧事务快照中的验证证明。
      if (observed.catalogGeneration() != installed.catalogGeneration()
          || binding.catalogGeneration() != installed.catalogGeneration())
        throw conflict("CATALOG_GENERATION_CONFLICT");
      if (source == null || !Admission.READY.equals(source.phase())
          || !source.operationId().equals(installed.sourceOperationId())
          || !installed.digest().equals(source.digest()) || source.objectKey() == null
          || source.byteSize() == null || source.byteSize() <= 0)
        throw conflict("MATERIAL_NOT_READY");
      if (materials.removalRequested(scope, source.operationId()) != null)
        throw conflict("PACKAGE_REMOVAL_REQUESTED");
      if (!installed.sdkDigest().equals(sdkDigest.value())) throw conflict("PLANNING_SDK_MISMATCH");
      var attempt = installed.attemptId() == null ? null
          : catalog.attempt(scope, installed.operationId(), installed.attemptId());
      if (attempt == null || !attempt.outcome().equals("SUCCEEDED")
          || !attempt.digest().equals(installed.digest()) || !attempt.binding().equals(installed.binding())
          || !attempt.manifestJson().equals(installed.manifestJson()))
        throw conflict("PLANNING_VALIDATION_EVIDENCE_MISMATCH");
      var manifest = new ManifestJsonCodec().read(installed.manifestJson());
      VersionAdmission.requireListed(catalog, installed, manifest);
      if (!manifest.operatorType().equals(binding.operatorType()))
        throw conflict("OPERATOR_TYPE_MISMATCH");
      var use = materials.findUse(scope, source.operationId(), installed.catalogUseId());
      if (use == null || use.released() || !use.purpose().equals("CATALOG")
          || !use.holderId().equals(installed.operationId()))
        throw conflict("MATERIAL_PROTECTION_MISSING");
      return protect(scope,actor,id,owner,source,installed.catalogGeneration(),installed.operationId(),
          attempt.attemptId(),attempt.inventoryDigest(),null);
    });
  }

  public record RunRead(Admitted admitted, RunPackageReference reference) {}

  /** 已有运行按其原验证尝试读取，当前目录被禁用或重验时仍能复原同一绑定。 */
  public RunRead acquireForRun(Scope scope, AuditActor worker, String readId, String referenceId, Owner owner,
      PackageDigest sdkDigest, long deadline, RunReferenceMapper references) {
    requireIndependentTransaction();
    new Identity(readId);
    new Identity(referenceId);
    authorized(deadline);
    return tx.execute(status -> {
      var observed = references.find(scope,referenceId);
      if (observed == null) throw new AdmissionException("RUN_REFERENCE_NOT_FOUND",404);
      var source = materials.lock(scope,observed.sourceOperationId());
      var reference = references.lock(scope,referenceId);
      authorized(deadline);
      if (reference == null || !"ACTIVE".equals(reference.state())) throw conflict("RUN_REFERENCE_INACTIVE");
      if (source == null || !Admission.READY.equals(source.phase()) || !source.operationId().equals(reference.sourceOperationId())
          || !reference.digest().equals(source.digest()) || source.objectKey() == null || source.byteSize() == null || source.byteSize() <= 0)
        throw conflict("MATERIAL_NOT_READY");
      var use = materials.findUse(scope,source.operationId(),reference.materialUseId());
      if (use == null || use.released() || !"RUN".equals(use.purpose()) || !reference.runId().equals(use.holderId())
          || !reference.actorId().equals(use.actorId())) throw conflict("MATERIAL_PROTECTION_MISSING");
      var attempt = catalog.attempt(scope,reference.catalogOperationId(),reference.validationAttemptId());
      if (attempt == null || !"SUCCEEDED".equals(attempt.outcome()) || !reference.digest().equals(attempt.digest())
          || !reference.operatorType().equals(new ManifestJsonCodec().read(attempt.manifestJson()).operatorType()))
        throw conflict("RUN_VALIDATION_EVIDENCE_MISMATCH");

      // 历史验证仍然有效，但取材要求它与本次执行使用的 SDK 制品精确一致。
      if (!sdkDigest.value().equals(attempt.sdkDigest())) throw conflict("RUN_PACKAGE_SDK_MISMATCH");
      var admitted = protect(scope,worker,readId,owner,source,reference.catalogGeneration(),reference.catalogOperationId(),
          attempt.attemptId(),attempt.inventoryDigest(),reference);
      return new RunRead(admitted,reference);
    });
  }

  private Admitted protect(Scope scope, AuditActor actor, String id, Owner owner, Admission source,
      long generation, String catalogOperation, String attempt, String inventory, RunPackageReference parentRun) {
    var row = new Read(id,scope.tenantId(),scope.orgId(),scope.spaceId(),actor.actorId(),actor.serviceActor(),source.digest(),
        generation,catalogOperation,source.operationId(),attempt,inventory,owner.hostFingerprint(),owner.processId(),owner.processStart(),false);
    changed(reads.insert(row));
    if (parentRun==null) {
      changed(materials.acquire(scope,source.operationId(),id,id,"PLANNING",actor.actorId()));
      audit(scope,id,actor,"PLANNING_READ_ACQUIRED",attempt);
    } else {
      // 排空时只允许已有 RUN 派生实际读取。独立的新用途仍使用原通用移除门。
      changed(materials.acquireRunRead(scope,source.operationId(),id,actor.actorId(),parentRun.materialUseId(),
          parentRun.runId(),parentRun.actorId()));
      audit(scope,id,actor,"RUN_READ_ACQUIRED",attempt);
    }
    return new Admitted(row,source);
  }

  @Override
  public void release(Scope scope, String id, Owner owner) {
    requireIndependentTransaction();
    new Identity(id);
    tx.executeWithoutResult(status -> {
      var observed = reads.find(scope, id);
      if (observed == null) {
        // 取当前读，等待原插入事务结束。无行只表示未接纳，不能作为读取已结束的证据。
        if (reads.lock(scope, id) == null) return;
        throw conflict("PLANNING_RELEASE_RETRY");
      }
      if (!observed.owner().equals(owner)) throw new AdmissionException("PLANNING_READ_OWNER_MISMATCH", 403);
      if (observed.released()) return;
      if (materials.lock(scope, observed.sourceOperationId()) == null)
        throw conflict("MATERIAL_PROTECTION_MISSING");
      var row = reads.lock(scope, id);
      if (row == null || !row.owner().equals(owner)) throw conflict("PLANNING_READ_CHANGED");
      if (row.released()) return;
      var use = materials.findUse(scope, row.sourceOperationId(), id);
      if (use == null || use.released() || !Set.of("PLANNING","RUN_READ").contains(use.purpose())
          || !use.holderId().equals(id) || !use.actorId().equals(row.actorId()))
        throw conflict("MATERIAL_PROTECTION_MISSING");
      changed(materials.release(scope, row.sourceOperationId(), id, row.actorId()));
      changed(reads.release(scope, id));
      // 后台由本包服务执行，原用户和委托服务继续由读记录保留。
      audit(scope, id, releaseActor, use.purpose().equals("RUN_READ") ? "RUN_READ_RELEASED" : "PLANNING_READ_RELEASED",
          row.validationAttemptId());
    });
  }

  @Override
  public List<Read> pending(String host, String after, int limit) {
    new PackageDigest(host);
    if (after != null) new Identity(after);
    if (limit < 1 || limit > 256) throw new IllegalArgumentException("PLANNING_READ_PAGE_INVALID");
    return reads.pending(host, after, limit);
  }

  private void audit(Scope scope, String id, AuditActor actor, String event, String detail) {
    changed(materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(), scope.tenantId(),
        scope.orgId(), id, actor.actorId(), actor.serviceActor(), event, detail)));
  }

  private void authorized(long deadline) {
    if (deadline <= clock.millis()) throw new AdmissionException("IDENTITY_EXPIRED", 401);
  }

  private static void requireIndependentTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("PLANNING_READ_REQUIRES_INDEPENDENT_TRANSACTION");
  }

  private static void changed(int affected) {
    if (affected != 1) throw new IllegalStateException("PLANNING_READ_ATOMIC_WRITE_FAILED");
  }

  private static AdmissionException conflict(String code) { return new AdmissionException(code, 409); }
}
