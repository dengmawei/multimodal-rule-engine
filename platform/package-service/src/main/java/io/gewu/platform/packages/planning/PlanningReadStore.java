package io.gewu.platform.packages.planning;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import java.time.Instant;
import java.util.*;

/** 只在包服务内部使用。一次读保护一个已安装包的精确原材料。 */
public interface PlanningReadStore {
  record Binding(String operatorType, PackageDigest digest, long catalogGeneration) {
    public Binding {
      Objects.requireNonNull(digest);
      if (operatorType == null || operatorType.isBlank() || operatorType.length() > 1024
          || catalogGeneration < 0) throw new IllegalArgumentException("PLANNING_BINDING_INVALID");
    }
  }

  record Owner(String hostFingerprint, long processId, String processStart) {
    public Owner {
      new PackageDigest(hostFingerprint);
      if (processId <= 0) throw new IllegalArgumentException("PLANNING_OWNER_INVALID");
      Instant.parse(processStart);
    }
  }

  record Read(String readId, String tenantId, String orgId, String spaceId, String actorId,
      String serviceActor, String digest, long catalogGeneration, String catalogOperationId,
      String sourceOperationId, String validationAttemptId, String inventoryDigest,
      String hostFingerprint, long processId, String processStart, boolean released) {
    public Scope scope() { return new Scope(tenantId, orgId); }
    public Owner owner() { return new Owner(hostFingerprint, processId, processStart); }
  }

  record Admitted(Read read, Admission source) {}

  Admitted acquire(Scope scope, AuditActor actor, String readId, Binding binding,
      Owner owner, PackageDigest sdkDigest, long deadlineMillis);

  /** 未接纳或已释放可重入。只有读方能提供流关闭或原进程结束证据。 */
  void release(Scope scope, String readId, Owner owner);

  List<Read> pending(String hostFingerprint, String afterReadId, int limit);
}
