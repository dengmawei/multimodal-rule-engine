package io.gewu.platform.packages.lifecycle.application;

import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.lifecycle.domain.PackageRemoval;
import io.gewu.platform.packages.lifecycle.domain.PackageRemovalStore;
import io.gewu.platform.packages.preview.domain.PreviewGrantStore;
import java.io.IOException;
import java.util.Objects;

/** 一次有界推进。无 JVM 内存所有权；重启/重复调度均从同一持久操作接续。 */
public final class PackageRemovalCoordinator {
  private final PackageRemovalStore store;
  private final PreviewGrantStore pages;
  private final ObjectStore objects;
  public PackageRemovalCoordinator(PackageRemovalStore store,PreviewGrantStore pages,ObjectStore objects){this.store=store;this.pages=pages;this.objects=objects;}
  public PackageRemoval advance(Scope scope,String id) throws IOException {
    var row=store.get(scope,id);if(row.status().equals("REMOVED"))return row;
    try {
      if(row.status().equals("DRAINING")){
        for(var page:store.pages(row)){
          try{
            // 已撤销的页面只结算其原持有者用途，不伪造在途读取完成，也不依赖浏览器自行报告成功。
            pages.release(scope,page.grantId(),new AuditActor(page.actorId(),page.serviceActor()));
          }catch(AdmissionException blocked){if(!blocked.code().equals("RESOURCE_READ_ACTIVE"))throw blocked;}
        }
        row=store.prepareDelete(scope,id);if(!row.status().equals("DELETING"))return row;
      }
      if(!absent(row)){
        objects.delete(row.objectKey(),row.versionId());
        if(!absent(row))throw new IOException("OBJECT_DELETE_NOT_CONFIRMED");
      }
      return store.complete(scope,id);
    }catch(IOException|RuntimeException failure){
      try{store.pendingFailure(scope,id);}catch(RuntimeException unavailable){failure.addSuppressed(unavailable);}
      throw failure;
    }
  }
  private boolean absent(PackageRemoval row) throws IOException {
    try(var material=objects.open(row.objectKey(),row.versionId())){
      if(material.size()!=row.byteSize()||!Objects.equals(material.etag(),row.etag())||!Objects.equals(material.versionId(),row.versionId()))
        throw new IOException("REMOVAL_OBJECT_CHANGED");
      return false;
    }catch(ObjectStore.Missing missing){return true;}
  }
}
