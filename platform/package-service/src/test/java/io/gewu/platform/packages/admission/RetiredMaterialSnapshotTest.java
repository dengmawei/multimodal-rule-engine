package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.OperationStatus;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.domain.Admission;
import io.gewu.platform.packages.admission.security.Scope;
import org.junit.jupiter.api.Test;

class RetiredMaterialSnapshotTest {
  @Test void removingSuccessfullyAdmittedMaterialMustNotRewriteAdmissionAsFailure(){
    var scope=new Scope("retired-test","org");String digest=PackageDigest.ofBytes(new byte[]{1}).value();
    for(String phase:new String[]{Admission.CLEANING,Admission.CLEANED}){
      var retired=new Admission("source","upload",scope.tenantId(),scope.orgId(),scope.spaceId(),"u","PACKAGE_UPLOAD","r",digest,1L,
          phase,"attempt","object",digest,1L,null,"etag",4,null);
      assertEquals(OperationStatus.SUCCEEDED,AdmissionService.snapshot(retired).status(),"删除原材料不是否定此前的可靠接纳");
      var failed=new Admission("source","upload",scope.tenantId(),scope.orgId(),scope.spaceId(),"u","PACKAGE_UPLOAD","r",digest,1L,
          phase,"attempt","object",digest,1L,null,"etag",4,"INPUT_INVALID");
      assertEquals(OperationStatus.FAILED,AdmissionService.snapshot(failed).status());
    }
  }
}
