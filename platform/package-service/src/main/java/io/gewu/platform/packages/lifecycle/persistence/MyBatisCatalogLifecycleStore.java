package io.gewu.platform.packages.lifecycle.persistence;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.packages.installation.domain.VersionDecision;
import io.gewu.platform.packages.installation.persistence.VersionAdmission;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.lifecycle.domain.*;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/** Package-owned single transaction: material, catalog, previews, action and minimum audit. */
public final class MyBatisCatalogLifecycleStore implements CatalogLifecycleStore {
  private final CatalogLifecycleMapper mapper;private final InstallationMapper catalog;
  private final AdmissionMapper materials;private final TransactionTemplate tx;
  /** ?????????????????????????????????????????? */
  public VersionDecision decide(Scope scope, AuditActor actor, String request, PackageDigest digest,
      long generation, VersionDecision.Action action, String reason) {
    new Identity(request);
    CatalogAction.validateReason(reason);
    return tx.execute(status -> {
      var observed = catalog.catalog(scope, digest.value());
      if (observed == null) throw new AdmissionException("CATALOG_NOT_FOUND", 404);
      var source = materials.lock(scope, observed.sourceOperationId());
      var row = catalog.lockCatalog(scope, digest.value());

      var prior = catalog.decision(scope, actor.actorId(), request);
      if (prior != null) {
        if (!Objects.equals(actor.serviceActor(), prior.serviceActor()) || action != prior.action()
            || !digest.value().equals(prior.digest()) || prior.catalogGeneration() != generation
            || !reason.equals(prior.reason())) throw conflict("VERSION_REQUEST_CONFLICT");
        return prior;
      }
      if (row == null || row.state() != PackageState.AVAILABLE || row.catalogGeneration() != generation)
        throw conflict("CATALOG_NOT_AVAILABLE");
      if (source == null || !Admission.READY.equals(source.phase()) || !row.digest().equals(source.digest())
          || !row.sourceOperationId().equals(source.operationId())
          || materials.removalRequested(scope, source.operationId()) != null)
        throw conflict("MATERIAL_NOT_READY");

      var manifest = new ManifestJsonCodec().read(row.manifestJson());
      if (!VersionDecision.matches(manifest)) throw conflict("VERSION_TYPE_MISMATCH");
      VersionAdmission.requireEvidence(catalog, row);
      var current = catalog.lockListing(scope, row);
      if (action == VersionDecision.Action.LIST ? current != null : !"LIST".equals(current))
        throw conflict("VERSION_TRANSITION_CONFLICT");

      var decision = new VersionDecision(actor.actorId(), actor.serviceActor(), request, manifest.operatorType(),
          row.digest(), generation, row.attemptId(), action, reason);
      if (catalog.recordDecision(scope, decision) != 1) throw conflict("VERSION_WRITE_CONFLICT");
      if (materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(), scope.tenantId(), scope.orgId(),
          row.operationId(), actor.actorId(), actor.serviceActor(), "VERSION_" + action.name(), request)) != 1)
        throw new IllegalStateException("AUDIT_NOT_PERSISTED");
      return decision;
    });
  }

  public MyBatisCatalogLifecycleStore(CatalogLifecycleMapper mapper,InstallationMapper catalog,AdmissionMapper materials,TransactionTemplate tx){
    this.mapper=Objects.requireNonNull(mapper);this.catalog=Objects.requireNonNull(catalog);this.materials=Objects.requireNonNull(materials);this.tx=Objects.requireNonNull(tx);
  }
  private static AdmissionException conflict(String code){return new AdmissionException(code,409);}
  /** 查询原用户和服务持有者的请求收据；已提交后应答丢失时，调用方据此恢复确定结果。 */
  public CatalogAction byRequest(Scope scope,AuditActor actor,String request){
    new Identity(request);var row=mapper.byRequest(scope,actor.actorId(),request);
    if(row!=null&&!Objects.equals(row.serviceActor(),actor.serviceActor()))throw new AdmissionException("CATALOG_ACTION_HOLDER_MISMATCH",403);
    return row;
  }
  private CatalogAction replay(CatalogAction row,PackageDigest digest,long expected,String reason){
    if(!row.digest().equals(digest.value())||row.expectedGeneration()!=expected||!row.reason().equals(reason))throw conflict("REQUEST_CONFLICT");
    return row;
  }
  /** 禁用按目录代次裁决：目录状态、已有页面只读、操作收据与审计同事务。禁用不等于撤销读取或删除原包。 */
  public CatalogAction disable(Scope scope,AuditActor actor,String request,PackageDigest digest,long expected,String reason){
    Objects.requireNonNull(scope);Objects.requireNonNull(actor);Objects.requireNonNull(digest);new Identity(request);CatalogAction.validateReason(reason);
    if(expected<0||expected==Long.MAX_VALUE)throw new IllegalArgumentException("invalid generation");
    var prior=byRequest(scope,actor,request);if(prior!=null)return replay(prior,digest,expected,reason);
    try{return tx.execute(status->{
      var snapshot=catalog.catalog(scope,digest.value());if(snapshot==null)throw new AdmissionException("CATALOG_NOT_FOUND",404);
      var material=materials.lock(scope,snapshot.sourceOperationId());if(material==null)throw new AdmissionException("OPERATION_NOT_FOUND",404);
      var installed=catalog.lockCatalog(scope,digest.value());if(installed==null)throw new AdmissionException("CATALOG_NOT_FOUND",404);
      // Current locking lookup after serialization; a pre-lock repeatable-read snapshot is insufficient.
      var repeated=byRequest(scope,actor,request);if(repeated!=null)return replay(repeated,digest,expected,reason);
      if(installed.catalogGeneration()!=expected)throw conflict("CATALOG_GENERATION_CONFLICT");
      if(installed.state()!=PackageState.AVAILABLE)throw conflict("CATALOG_NOT_AVAILABLE");
      if(!installed.sourceOperationId().equals(material.operationId())||!installed.digest().equals(material.digest())||!Admission.READY.equals(material.phase()))
        throw conflict("MATERIAL_NOT_READY");
      var result=new CatalogAction(UUID.randomUUID().toString(),scope.tenantId(),scope.orgId(),scope.spaceId(),actor.actorId(),actor.serviceActor(),request,
          digest.value(),installed.operationId(),"DISABLE",expected,expected+1,reason,"SUCCEEDED");
      if(mapper.disableCatalog(scope,installed.operationId(),installed.revision())!=1)throw conflict("CATALOG_WRITE_CONFLICT");
      mapper.makePreviewsReadOnly(scope,installed.operationId());
      if(mapper.insert(result)!=1)throw conflict("CATALOG_ACTION_WRITE_CONFLICT");
      if(materials.audit(new AdmissionStore.AuditEvent(UUID.randomUUID().toString(),scope.tenantId(),scope.orgId(),result.operationId(),
          actor.actorId(),actor.serviceActor(),"CATALOG_DISABLED",installed.operationId()))!=1)throw new IllegalStateException("AUDIT_NOT_PERSISTED");
      return result;
    });}catch(DuplicateKeyException collision){
      var winner=byRequest(scope,actor,request);if(winner!=null)return replay(winner,digest,expected,reason);
      throw conflict("CATALOG_ACTION_WRITE_CONFLICT");
    }
  }
}
