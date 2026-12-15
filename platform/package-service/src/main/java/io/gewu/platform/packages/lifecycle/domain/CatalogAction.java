package io.gewu.platform.packages.lifecycle.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;

/** Package-service control fact, not a plugin/public runtime API. */
public record CatalogAction(String operationId,String tenantId,String orgId,String spaceId,
    String actorId,String serviceActor,String requestId,String digest,String catalogOperationId,
    String action,long expectedGeneration,long acceptedGeneration,String reason,String status) {
  public CatalogAction {
    for(String id:List.of(operationId,actorId,requestId,catalogOperationId))new Identity(id);
    if(serviceActor!=null)new Identity(serviceActor);
    var scope=new Scope(tenantId,orgId);if(!scope.spaceId().equals(spaceId))throw new IllegalArgumentException("scope mismatch");
    new PackageDigest(digest);validateReason(reason);
    if(!"DISABLE".equals(action)||!"SUCCEEDED".equals(status)||expectedGeneration<0
        ||acceptedGeneration!=Math.addExact(expectedGeneration,1))throw new IllegalArgumentException("invalid catalog action");
  }
  public static void validateReason(String reason) {
    if(reason==null||reason.isBlank()||reason.length()>512||reason.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("bounded nonblank reason required");
  }
  @Override public String toString(){return "CatalogAction[operationId="+operationId+",action="+action+",status="+status+"]";}
}
