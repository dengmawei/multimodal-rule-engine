package io.gewu.platform.packages.lifecycle.domain;

import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;

/** 移除权威记录：对象定位在接纳时固定，状态不代替验证或读取的实际释放证据。 */
public record PackageRemoval(String operationId,String tenantId,String orgId,String spaceId,
    String actorId,String serviceActor,String requestId,String digest,String catalogOperationId,
    String sourceOperationId,long expectedGeneration,long acceptedGeneration,String reason,
    String objectKey,String versionId,String etag,long byteSize,String status,String lastError) {
  public Scope scope(){return new Scope(tenantId,orgId);}
  public AuditActor actor(){return new AuditActor(actorId,serviceActor);}
  @Override public String toString(){return "PackageRemoval[operationId="+operationId+",status="+status+"]";}
}
