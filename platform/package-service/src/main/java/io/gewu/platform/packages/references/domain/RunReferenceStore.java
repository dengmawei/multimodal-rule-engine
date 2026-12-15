package io.gewu.platform.packages.references.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.List;

public interface RunReferenceStore {
  record Acquire(String referenceId,String requestId,String runId,String runSpecFingerprint,String digest,
      String operatorType,long expectedGeneration,String expectedValidationAttemptId) {
    public Acquire {
      List.of(referenceId,requestId,runId,expectedValidationAttemptId).forEach(Identity::new);
      new PackageDigest(runSpecFingerprint);
      new PackageDigest(digest);
      GraphReferenceStore.Acquire.validateType(operatorType);
      if (expectedGeneration<0) throw new IllegalArgumentException("negative catalog generation");
    }
  }

  record CloseReceipt(String referenceId,String state) {}

  record ProtectRecovery(String referenceId,String checkpointId,String runId,String runSpecFingerprint) {
    public ProtectRecovery {
      List.of(referenceId,checkpointId,runId).forEach(Identity::new);
      new PackageDigest(runSpecFingerprint);
    }
  }

  record AcquireRecovered(String referenceId,String requestId,String runId,String checkpointId,String runSpecFingerprint) {
    public AcquireRecovered {
      List.of(referenceId,requestId,runId,checkpointId).forEach(Identity::new);
      new PackageDigest(runSpecFingerprint);
    }
  }

  RunPackageReference acquire(Scope scope,AuditActor actor,Acquire request,long authorizationDeadlineMillis);
  RunPackageReference acquireRecovered(Scope scope,AuditActor actor,String recoveryReferenceId,
      AcquireRecovered request,long authorizationDeadlineMillis);
  RunPackageReference getRecovered(Scope scope,String serviceActor,String recoveryReferenceId,String referenceId);
  RunPackageReference byRequest(Scope scope,AuditActor actor,String requestId);
  RunPackageReference get(Scope scope,String serviceActor,String referenceId);
  CloseReceipt close(Scope scope,String serviceActor,String referenceId);
  RecoveryPackageReference protectRecovery(Scope scope,String serviceActor,String parentReferenceId,ProtectRecovery request);
  RecoveryPackageReference getRecovery(Scope scope,String serviceActor,String referenceId);
  RecoveryPackageReference releaseRecovery(Scope scope,String serviceActor,String referenceId);
}
