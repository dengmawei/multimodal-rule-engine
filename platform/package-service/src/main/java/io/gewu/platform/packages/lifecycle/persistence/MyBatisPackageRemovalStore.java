package io.gewu.platform.packages.lifecycle.persistence;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.lifecycle.domain.*;
import io.gewu.platform.packages.preview.domain.PreviewGrant;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/** 移除事务权威：原材料→目录→移除记录的固定锁序，审计失败时不允许越过任何删除前置门。 */
public final class MyBatisPackageRemovalStore implements PackageRemovalStore {
  private final PackageRemovalMapper mapper;
  private final InstallationMapper catalog;
  private final AdmissionMapper materials;
  private final TransactionTemplate tx;
  public MyBatisPackageRemovalStore(PackageRemovalMapper mapper,InstallationMapper catalog,AdmissionMapper materials,TransactionTemplate tx){
    this.mapper=mapper;this.catalog=catalog;this.materials=materials;this.tx=tx;
  }
  private static AdmissionException conflict(String code){return new AdmissionException(code,409);}
  private static <T>T found(T value){if(value==null)throw new AdmissionException("REMOVAL_NOT_FOUND",404);return value;}
  private static void changed(int rows){if(rows!=1)throw conflict("REMOVAL_WRITE_CONFLICT");}
  public PackageRemoval get(Scope scope,String id){new Identity(id);return found(mapper.find(scope,id));}
  public PackageRemoval byRequest(Scope scope,AuditActor actor,String request){
    new Identity(request);var row=mapper.byRequest(scope,actor.actorId(),request);
    if(row!=null&&!Objects.equals(row.serviceActor(),actor.serviceActor()))throw new AdmissionException("REMOVAL_HOLDER_MISMATCH",403);
    return row;
  }
  private PackageRemoval replay(PackageRemoval row,PackageDigest digest,long generation,String reason){
    if(!row.digest().equals(digest.value())||row.expectedGeneration()!=generation||!row.reason().equals(reason))throw conflict("REQUEST_CONFLICT");
    return row;
  }
  public PackageRemoval accept(Scope scope,AuditActor actor,String request,PackageDigest digest,long generation,String reason){
    new Identity(request);CatalogAction.validateReason(reason);Objects.requireNonNull(digest);
    if(generation<0||generation==Long.MAX_VALUE)throw new IllegalArgumentException("invalid generation");
    var prior=byRequest(scope,actor,request);if(prior!=null)return replay(prior,digest,generation,reason);
    try{return tx.execute(status->{
      var snapshot=found(catalog.catalog(scope,digest.value()));
      var material=found(materials.lock(scope,snapshot.sourceOperationId()));
      var installed=found(catalog.lockCatalog(scope,digest.value()));
      var repeated=byRequest(scope,actor,request);if(repeated!=null)return replay(repeated,digest,generation,reason);
      if(mapper.byCatalog(scope,installed.operationId())!=null)throw conflict("REMOVAL_ALREADY_REQUESTED");
      if(installed.catalogGeneration()!=generation)throw conflict("CATALOG_GENERATION_CONFLICT");
      if(!Set.of(PackageState.AVAILABLE,PackageState.DISABLED,PackageState.REJECTED).contains(installed.state()))
        throw conflict("VALIDATION_OPERATION_ACTIVE");
      if(!Admission.READY.equals(material.phase())||!material.digest().equals(installed.digest()))throw conflict("MATERIAL_NOT_READY");
      var row=new PackageRemoval(UUID.randomUUID().toString(),scope.tenantId(),scope.orgId(),scope.spaceId(),actor.actorId(),actor.serviceActor(),request,
          digest.value(),installed.operationId(),material.operationId(),generation,generation+1,reason,
          material.objectKey(),material.versionId(),material.etag(),material.byteSize(),"DRAINING",null);
      changed(mapper.insert(row));changed(mapper.fenceCatalog(scope,installed.operationId(),installed.revision()));
      // 撤销的是新增读取授权，READING 行和原持有者用途必须保留到真实关闭。
      mapper.revokePages(scope,installed.operationId());audit(row,"PACKAGE_REMOVAL_ACCEPTED");return row;
    });}catch(DuplicateKeyException collision){
      var winner=byRequest(scope,actor,request);if(winner!=null)return replay(winner,digest,generation,reason);
      throw conflict("REMOVAL_ALREADY_REQUESTED");
    }
  }
  public List<PreviewGrant> pages(PackageRemoval row){return mapper.pages(row.scope(),row.catalogOperationId(),64);}
  public List<PackageRemoval> pending(int limit){if(limit<1||limit>256)throw new IllegalArgumentException("bounded batch required");return mapper.pending(limit);}
  private PackageRemoval lock(Scope scope,String id){
    var snapshot=get(scope,id);var material=found(materials.lock(scope,snapshot.sourceOperationId()));
    var installed=found(catalog.lockCatalog(scope,snapshot.digest()));var row=found(mapper.lock(scope,id));
    if(!installed.operationId().equals(row.catalogOperationId())||!installed.sourceOperationId().equals(row.sourceOperationId())
        ||!Objects.equals(material.objectKey(),row.objectKey())||!Objects.equals(material.versionId(),row.versionId())
        ||!Objects.equals(material.etag(),row.etag())||!Objects.equals(material.byteSize(),row.byteSize())||!row.digest().equals(material.digest()))
      throw conflict("REMOVAL_TARGET_CHANGED");
    return row;
  }
  /** 全历史验证代次及所有原始用途均须结算。完整计数不能用 activeUses 的有界展示列表替代。 */
  public PackageRemoval prepareDelete(Scope scope,String id){return tx.execute(status->{
    var row=lock(scope,id);if(!row.status().equals("DRAINING"))return row;
    var installed=found(catalog.lockCatalog(scope,row.digest()));
    String waiting=mapper.pendingAttempts(scope,row.catalogOperationId())>0?"VALIDATION_RESOURCES_PENDING":
        mapper.pendingPages(scope,row.catalogOperationId())>0?"PREVIEW_RELEASE_PENDING":
        mapper.otherUses(scope,row.sourceOperationId(),installed.catalogUseId())>0?"MATERIAL_REFERENCES_PENDING":null;
    if(waiting!=null){mapper.error(scope,id,waiting);return get(scope,id);}
    if(installed.catalogUseId()!=null){
      var use=materials.findUse(scope,row.sourceOperationId(),installed.catalogUseId());
      if(use==null||use.released()||!use.purpose().equals("CATALOG")||!use.holderId().equals(installed.operationId())
          ||!catalog.catalogOwnerEvidence(scope,installed.operationId(),use.actorId()))throw conflict("MATERIAL_PROTECTION_MISSING");
      // 原持有者来自不可变用途及成功报告；实际管理员保存在移除审计中，不能冒充原安装管理员。
      changed(materials.release(scope,row.sourceOperationId(),use.useId(),use.actorId()));
    }
    if(materials.uses(scope,row.sourceOperationId())!=0)throw conflict("MATERIAL_REFERENCES_PENDING");
    changed(mapper.materialPhase(scope,row.sourceOperationId(),Admission.READY,Admission.CLEANING));
    changed(mapper.catalogPhase(scope,row.catalogOperationId(),"REMOVING"));
    changed(mapper.phase(scope,id,"DRAINING","DELETING"));audit(row,"PACKAGE_DELETE_INTENT");return get(scope,id);
  });}
  /** 只能由删除协调器在精确对象缺失已经核实后调用；提交丢失时仍查询同一操作。 */
  public PackageRemoval complete(Scope scope,String id){return tx.execute(status->{
    var row=lock(scope,id);if(row.status().equals("REMOVED"))return row;
    if(!row.status().equals("DELETING")||materials.uses(scope,row.sourceOperationId())!=0)throw conflict("REMOVAL_NOT_DRAINED");
    changed(mapper.materialPhase(scope,row.sourceOperationId(),Admission.CLEANING,Admission.CLEANED));
    changed(mapper.catalogPhase(scope,row.catalogOperationId(),"REMOVED"));
    changed(mapper.phase(scope,id,"DELETING","REMOVED"));audit(row,"PACKAGE_REMOVED");return get(scope,id);
  });}
  public void pendingFailure(Scope scope,String id){mapper.error(scope,id,"CLEANUP_RESULT_UNKNOWN");}
  private void audit(PackageRemoval row,String event){
    if(materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(),row.tenantId(),row.orgId(),row.operationId(),
        row.actorId(),row.serviceActor(),event,row.catalogOperationId()))!=1)throw new IllegalStateException("AUDIT_NOT_PERSISTED");
  }
}
