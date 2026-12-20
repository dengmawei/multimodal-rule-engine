package io.gewu.platform.packages.references.persistence;

import io.gewu.platform.contracts.Identity;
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
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/** RUN 引用和材料用途由包服务单事务写入，持有者结束责任前始终参加原材料排空。 */
public final class MyBatisRunReferenceStore implements RunReferenceStore {
  private static final String PURPOSE = "RUN";
  private final RunReferenceMapper mapper;
  private final InstallationMapper catalog;
  private final AdmissionMapper materials;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final ManifestJsonCodec manifests = new ManifestJsonCodec();

  public MyBatisRunReferenceStore(RunReferenceMapper mapper,InstallationMapper catalog,AdmissionMapper materials,
      TransactionTemplate tx,Clock clock) {
    this.mapper=mapper; this.catalog=catalog; this.materials=materials; this.tx=tx; this.clock=clock;
  }

  @Override
  public RunPackageReference acquire(Scope scope,AuditActor actor,Acquire request,long deadline) {
    new Identity(actor.serviceActor());
    authorized(deadline);
    try {
      return tx.execute(status -> {
        var gate=gate(scope,actor.serviceActor(),request.referenceId());
        authorized(deadline);
        var prior=byRequest(scope,actor,request.requestId());
        if (prior!=null) return replay(prior,actor,request);
        var sameId=mapper.find(scope,request.referenceId());
        if (sameId!=null) return replay(sameId,actor,request);
        if (gate.state().equals("CLOSED")) throw conflict("RUN_REFERENCE_CLOSED");

        // 与图引用及移除一致，先锁原材料，再从锁定后的目录读取本次有效绑定。
        var observed=found(catalog.catalog(scope,request.digest()),"CATALOG_NOT_FOUND");
        var source=found(materials.lock(scope,observed.sourceOperationId()),"OPERATION_NOT_FOUND");
        var installed=found(catalog.lockCatalog(scope,request.digest()),"CATALOG_NOT_FOUND");
        // 同一请求也可能被不同引用 ID 并发提交，第二次使用锁定读取得真正胜出记录。
        var concurrent=mapper.lockRequest(scope,actor.actorId(),request.requestId());
        authorized(deadline);
        if (concurrent!=null) return replay(concurrent,actor,request);
        if (mapper.lockPackage(scope,request.runId(),request.digest())!=null)
          throw conflict("RUN_PACKAGE_REFERENCE_EXISTS");

        if (installed.state()!=PackageState.AVAILABLE) throw conflict("CATALOG_NOT_AVAILABLE");
        if (installed.catalogGeneration()!=request.expectedGeneration()) throw conflict("CATALOG_GENERATION_CONFLICT");
        if (!request.expectedValidationAttemptId().equals(installed.attemptId()))
          throw conflict("CATALOG_VALIDATION_ATTEMPT_CONFLICT");
        if (!Admission.READY.equals(source.phase()) || !source.operationId().equals(installed.sourceOperationId())
            || !source.digest().equals(installed.digest())) throw conflict("MATERIAL_NOT_READY");
        if (materials.removalRequested(scope,source.operationId())!=null) throw conflict("PACKAGE_REMOVAL_REQUESTED");
        var manifest = manifests.read(installed.manifestJson());
        VersionAdmission.requireListed(catalog, installed, manifest);
        if (!request.operatorType().equals(manifest.operatorType()))
          throw conflict("OPERATOR_TYPE_MISMATCH");
        authorized(deadline);

        var row=new RunPackageReference(request.referenceId(),scope.tenantId(),scope.orgId(),scope.spaceId(),
            actor.actorId(),actor.serviceActor(),request.requestId(),request.runId(),request.runSpecFingerprint(),
            installed.digest(),request.operatorType(),installed.catalogGeneration(),installed.operationId(),
            source.operationId(),installed.attemptId(),UUID.randomUUID().toString(),"ACTIVE",null);
        changed(mapper.insert(row));
        changed(materials.acquire(scope,source.operationId(),row.materialUseId(),row.runId(),PURPOSE,row.actorId()));
        audit(scope,actor,row.referenceId(),"RUN_REFERENCE_ACQUIRED",row.runId());
        return row;
      });
    } catch (DuplicateKeyException collision) {
      // 原事务已回滚，只能用同一请求的独立持久事实证明成功。
      authorized(deadline);
      var winner=byRequest(scope,actor,request.requestId());
      if (winner!=null) return replay(winner,actor,request);
      throw conflict("RUN_REFERENCE_REQUEST_CONFLICT");
    }
  }

  @Override
  public RunPackageReference acquireRecovered(Scope scope,AuditActor actor,String recoveryId,AcquireRecovered request,long deadline) {
    new Identity(recoveryId);
    authorized(deadline);
    try {
      return tx.execute(status -> {
        var gate=gate(scope,actor.serviceActor(),request.referenceId());
        var observed=found(mapper.recovery(scope,recoveryId),"RECOVERY_REFERENCE_NOT_FOUND");
        holder(observed.serviceActor(),actor.serviceActor());
        requireRecoveryBinding(observed,request);
        var material=found(materials.lock(scope,observed.sourceOperationId()),"OPERATION_NOT_FOUND");
        var recovery=checkedRecovery(scope,actor.serviceActor(),
            found(mapper.lockRecovery(scope,recoveryId),"RECOVERY_REFERENCE_NOT_FOUND"),true);
        authorized(deadline);
        var prior=mapper.lock(scope,request.referenceId());
        if (prior!=null) return recoveredReplay(scope,actor,recovery,request,prior);
        if ("CLOSED".equals(gate.state())) throw conflict("RUN_REFERENCE_CLOSED");
        if (!"ACTIVE".equals(recovery.state())) throw conflict("RECOVERY_REFERENCE_INACTIVE");
        if (!Admission.READY.equals(material.phase()) || !recovery.digest().equals(material.digest()))
          throw conflict("MATERIAL_NOT_READY");
        var parent=found(mapper.lock(scope,recovery.parentReferenceId()),"RUN_REFERENCE_NOT_FOUND");
        if (!"RELEASED".equals(parent.state())) throw conflict("RECOVERY_ORIGINAL_RUN_ACTIVE");
        if (!recovery.runId().equals(parent.runId()) || !recovery.runSpecFingerprint().equals(parent.runSpecFingerprint())
            || !recovery.sourceOperationId().equals(parent.sourceOperationId()) || !recovery.digest().equals(parent.digest())
            || !recovery.operatorType().equals(parent.operatorType()) || recovery.catalogGeneration()!=parent.catalogGeneration()
            || !recovery.validationAttemptId().equals(parent.validationAttemptId()))
          throw conflict("RUN_RECOVERY_BINDING_MISMATCH");
        if (mapper.lockPackage(scope,request.runId(),recovery.digest())!=null)
          throw conflict("RUN_PACKAGE_REFERENCE_EXISTS");
        authorized(deadline);

        // 原用途与材料清理由同一材料锁裁决。续跑继承精确验证代次，即使当前目录已禁用。
        var row=new RunPackageReference(request.referenceId(),scope.tenantId(),scope.orgId(),scope.spaceId(),actor.actorId(),
            actor.serviceActor(),request.requestId(),request.runId(),recovery.runSpecFingerprint(),recovery.digest(),
            recovery.operatorType(),recovery.catalogGeneration(),parent.catalogOperationId(),recovery.sourceOperationId(),
            recovery.validationAttemptId(),UUID.randomUUID().toString(),"ACTIVE",recovery.referenceId());
        changed(mapper.insert(row));
        if (materials.acquireRunFromRecovery(scope,row.sourceOperationId(),row.materialUseId(),row.runId(),row.actorId(),
            recovery.materialUseId(),recovery.checkpointId(),recovery.actorId())!=1) throw conflict("MATERIAL_PROTECTION_MISSING");
        audit(scope,actor,row.referenceId(),"RUN_REFERENCE_RECOVERED",row.runId());
        return row;
      });
    } catch (DuplicateKeyException collision) {
      authorized(deadline);
      var prior=byRequest(scope,actor,request.requestId());
      if (prior==null) throw conflict("RUN_REFERENCE_REQUEST_CONFLICT");
      var recovery=getRecovery(scope,actor.serviceActor(),recoveryId);
      requireRecoveryBinding(recovery,request);
      return tx.execute(status -> recoveredReplay(scope,actor,recovery,request,
          found(mapper.find(scope,prior.referenceId()),"RUN_REFERENCE_NOT_FOUND")));
    }
  }

  @Override
  public RunPackageReference getRecovered(Scope scope,String service,String recoveryId,String referenceId) {
    new Identity(recoveryId);
    return tx.execute(status -> {
      var row=get(scope,service,referenceId);
      if (!recoveryId.equals(row.recoveryReferenceId())) throw conflict("RUN_RECOVERY_BINDING_MISMATCH");
      if ("ACTIVE".equals(row.state())) {
        var use=materials.findUse(scope,row.sourceOperationId(),row.materialUseId());
        if (!activeRunUse(row,use)) throw conflict("MATERIAL_PROTECTION_MISSING");
      }
      return row;
    });
  }

  @Override
  public RunPackageReference byRequest(Scope scope,AuditActor actor,String requestId) {
    new Identity(requestId);
    var row=mapper.byRequest(scope,actor.actorId(),requestId);
    if (row!=null) holder(row.serviceActor(),actor.serviceActor());
    return row;
  }

  @Override
  public RunPackageReference get(Scope scope,String serviceActor,String referenceId) {
    new Identity(referenceId); new Identity(serviceActor);
    var row=found(mapper.find(scope,referenceId),"RUN_REFERENCE_NOT_FOUND");
    holder(row.serviceActor(),serviceActor);
    return row;
  }

  @Override
  public CloseReceipt close(Scope scope,String serviceActor,String referenceId) {
    return tx.execute(status -> {
      var gate=gate(scope,serviceActor,referenceId);
      if (gate.state().equals("OPEN")) {
        changed(mapper.closeGate(scope,serviceActor,referenceId));
        audit(scope,AuditActor.user(serviceActor),referenceId,"RUN_REFERENCE_CLOSE_REQUESTED",referenceId);
      }
      var observed=mapper.find(scope,referenceId);
      if (observed==null) return new CloseReceipt(referenceId,"CLOSED_BEFORE_ACQUIRE");
      holder(observed.serviceActor(),serviceActor);
      if (observed.state().equals("RELEASED")) return new CloseReceipt(referenceId,"RELEASED");
      found(materials.lock(scope,observed.sourceOperationId()),"OPERATION_NOT_FOUND");
      found(catalog.lockCatalog(scope,observed.digest()),"CATALOG_NOT_FOUND");
      var row=found(mapper.lock(scope,referenceId),"RUN_REFERENCE_NOT_FOUND");
      holder(row.serviceActor(),serviceActor);
      var use=materials.findUse(scope,row.sourceOperationId(),row.materialUseId());
      if (!activeRunUse(row,use)) throw conflict("MATERIAL_PROTECTION_MISSING");
      // 关闭只结算记录里的真实 RUN 用途。旧图和其他运行持有的用途不会随本次一起释放。
      changed(materials.release(scope,row.sourceOperationId(),row.materialUseId(),row.actorId()));
      changed(mapper.release(scope,referenceId));
      audit(scope,AuditActor.user(serviceActor),referenceId,"RUN_REFERENCE_RELEASED",row.runId());
      return new CloseReceipt(referenceId,"RELEASED");
    });
  }

  @Override
  public RecoveryPackageReference protectRecovery(Scope scope,String service,String parentId,ProtectRecovery request) {
    new Identity(service);
    new Identity(parentId);
    try {
      return tx.execute(status -> {
        var observed=found(mapper.find(scope,parentId),"RUN_REFERENCE_NOT_FOUND");
        holder(observed.serviceActor(),service);
        if (!observed.runId().equals(request.runId()) || !observed.runSpecFingerprint().equals(request.runSpecFingerprint()))
          throw conflict("RECOVERY_PARENT_BINDING_MISMATCH");
        // 用同一材料锁与 RUN 释放、包移除裁决。即使目录正在排空，尚有效的父用途仍可交接保护。
        var material=found(materials.lock(scope,observed.sourceOperationId()),"OPERATION_NOT_FOUND");
        var prior=mapper.lockRecovery(scope,request.referenceId());
        if (prior!=null) return recoveryReplay(parentId,request,checkedRecovery(scope,service,prior,true));
        var parent=found(mapper.lock(scope,parentId),"RUN_REFERENCE_NOT_FOUND");
        if (!"ACTIVE".equals(parent.state())) throw conflict("RUN_REFERENCE_INACTIVE");
        if (!Admission.READY.equals(material.phase()) || !parent.digest().equals(material.digest()))
          throw conflict("MATERIAL_NOT_READY");
        var row=new RecoveryPackageReference(request.referenceId(),scope.tenantId(),scope.orgId(),scope.spaceId(),
            parent.actorId(),service,request.checkpointId(),parent.referenceId(),parent.runId(),parent.runSpecFingerprint(),
            parent.digest(),parent.operatorType(),parent.catalogGeneration(),parent.sourceOperationId(),
            parent.validationAttemptId(),UUID.randomUUID().toString(),"ACTIVE");
        if (materials.acquireRecovery(scope,row.sourceOperationId(),row.materialUseId(),row.checkpointId(),
            parent.materialUseId(),parent.runId(),parent.actorId())!=1) throw conflict("MATERIAL_PROTECTION_MISSING");
        changed(mapper.insertRecovery(row));
        audit(scope,new AuditActor(parent.actorId(),service),row.referenceId(),"RECOVERY_REFERENCE_ACQUIRED",row.checkpointId());
        return row;
      });
    } catch (DuplicateKeyException other) {
      try {
        return recoveryReplay(parentId,request,getRecovery(scope,service,request.referenceId()));
      } catch (AdmissionException missing) {
        if (!"RECOVERY_REFERENCE_NOT_FOUND".equals(missing.code())) throw missing;
        throw conflict("RECOVERY_REFERENCE_REQUEST_CONFLICT");
      }
    }
  }

  @Override
  public RecoveryPackageReference getRecovery(Scope scope,String service,String id) {
    new Identity(service);
    new Identity(id);
    return tx.execute(status -> checkedRecovery(scope,service,found(mapper.recovery(scope,id),"RECOVERY_REFERENCE_NOT_FOUND"),false));
  }

  @Override
  public RecoveryPackageReference releaseRecovery(Scope scope,String service,String id) {
    new Identity(service);
    new Identity(id);
    return tx.execute(status -> {
      var observed=found(mapper.recovery(scope,id),"RECOVERY_REFERENCE_NOT_FOUND");
      holder(observed.serviceActor(),service);
      if ("RELEASED".equals(observed.state())) return observed;
      found(materials.lock(scope,observed.sourceOperationId()),"OPERATION_NOT_FOUND");
      var row=checkedRecovery(scope,service,found(mapper.lockRecovery(scope,id),"RECOVERY_REFERENCE_NOT_FOUND"),true);
      if ("RELEASED".equals(row.state())) return row;
      // 放弃检查点只解除独立恢复用途，包目录和其他用途由各自的责任方处理。
      changed(materials.release(scope,row.sourceOperationId(),row.materialUseId(),row.actorId()));
      changed(mapper.releaseRecovery(scope,id));
      audit(scope,AuditActor.user(service),id,"RECOVERY_REFERENCE_RELEASED",row.checkpointId());
      return found(mapper.lockRecovery(scope,id),"RECOVERY_REFERENCE_NOT_FOUND");
    });
  }

  private RecoveryPackageReference recoveryReplay(String parentId,ProtectRecovery request,RecoveryPackageReference row) {
    if (!row.parentReferenceId().equals(parentId) || !row.checkpointId().equals(request.checkpointId())
        || !row.runId().equals(request.runId()) || !row.runSpecFingerprint().equals(request.runSpecFingerprint()))
      throw conflict("RECOVERY_REFERENCE_REQUEST_CONFLICT");
    return row;
  }

  private RecoveryPackageReference checkedRecovery(Scope scope,String service,RecoveryPackageReference row,boolean locked) {
    holder(row.serviceActor(),service);
    if ("ACTIVE".equals(row.state())) {
      // 取得材料锁后使用当前读，避免并发重试读取等待锁之前的用途快照。
      var use=locked ? materials.lockUse(scope,row.sourceOperationId(),row.materialUseId())
          : materials.findUse(scope,row.sourceOperationId(),row.materialUseId());
      if (use==null || use.released() || !"RECOVERY".equals(use.purpose()) || !row.checkpointId().equals(use.holderId())
          || !row.actorId().equals(use.actorId())) throw conflict("MATERIAL_PROTECTION_MISSING");
    }
    return row;
  }

  private RunReferenceMapper.Gate gate(Scope scope,String service,String id) {
    new Identity(service); new Identity(id);
    mapper.ensureGate(scope,service,id);
    var gate=found(mapper.lockGate(scope,id),"RUN_REFERENCE_NOT_FOUND");
    holder(gate.serviceActor(),service);
    return gate;
  }

  private static RunPackageReference replay(RunPackageReference row,AuditActor actor,Acquire request) {
    holder(row.serviceActor(),actor.serviceActor());
    if (row.recoveryReferenceId()!=null || !row.actorId().equals(actor.actorId()) || !row.referenceId().equals(request.referenceId())
        || !row.requestId().equals(request.requestId()) || !row.runId().equals(request.runId())
        || !row.runSpecFingerprint().equals(request.runSpecFingerprint()) || !row.digest().equals(request.digest())
        || !row.operatorType().equals(request.operatorType()) || row.catalogGeneration()!=request.expectedGeneration()
        || !row.validationAttemptId().equals(request.expectedValidationAttemptId()))
      throw conflict("RUN_REFERENCE_REQUEST_CONFLICT");
    return row;
  }

  private static void requireRecoveryBinding(RecoveryPackageReference recovery,AcquireRecovered request) {
    if (!recovery.checkpointId().equals(request.checkpointId()) || !recovery.runSpecFingerprint().equals(request.runSpecFingerprint())
        || recovery.runId().equals(request.runId())) throw conflict("RUN_RECOVERY_BINDING_MISMATCH");
  }

  private RunPackageReference recoveredReplay(Scope scope,AuditActor actor,RecoveryPackageReference recovery,
      AcquireRecovered request,RunPackageReference prior) {
    holder(prior.serviceActor(),actor.serviceActor());
    if (!prior.actorId().equals(actor.actorId()) || !prior.referenceId().equals(request.referenceId())
        || !prior.requestId().equals(request.requestId()) || !prior.runId().equals(request.runId())
        || !recovery.referenceId().equals(prior.recoveryReferenceId())
        || !prior.runSpecFingerprint().equals(request.runSpecFingerprint())) throw conflict("RUN_REFERENCE_REQUEST_CONFLICT");
    if ("ACTIVE".equals(prior.state())
        && !activeRunUse(prior,materials.lockUse(scope,prior.sourceOperationId(),prior.materialUseId())))
      throw conflict("MATERIAL_PROTECTION_MISSING");
    return prior;
  }

  private static boolean activeRunUse(RunPackageReference row,AdmissionStore.MaterialUse use) {
    return use!=null && !use.released() && PURPOSE.equals(use.purpose()) && row.runId().equals(use.holderId())
        && row.actorId().equals(use.actorId());
  }

  private void authorized(long deadline) {
    if (clock.millis()>=deadline) throw new AdmissionException("IDENTITY_EXPIRED",401);
  }

  private void audit(Scope scope,AuditActor actor,String reference,String event,String detail) {
    changed(materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(),scope.tenantId(),scope.orgId(),
        reference,actor.actorId(),actor.serviceActor(),event,detail)));
  }

  private static void holder(String actual,String expected) {
    if (!actual.equals(expected)) throw new AdmissionException("RUN_REFERENCE_HOLDER_MISMATCH",403);
  }

  private static AdmissionException conflict(String code) { return new AdmissionException(code,409); }

  private static <T> T found(T row,String code) {
    if (row==null) throw new AdmissionException(code,404);
    return row;
  }

  private static void changed(int rows) {
    if (rows!=1) throw new IllegalStateException("RUN_REFERENCE_ATOMIC_WRITE_FAILED");
  }
}
