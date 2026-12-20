package io.gewu.platform.packages.references.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;

/** 包服务权威端口；不读写工作台图表，不以租约到期替代持有者的明确释放。 */
public interface GraphReferenceStore {
  record Acquire(String referenceId, String requestId, String graphId, String digest,
                 String operatorType, long expectedGeneration, String planValidationAttempt) {
    public Acquire(String referenceId, String requestId, String graphId, String digest,
        String operatorType, long expectedGeneration) {
      this(referenceId, requestId, graphId, digest, operatorType, expectedGeneration, null);
    }

    // ??????? ID ???????????????????????????
    public PackageReference.Purpose purpose() {
      return planValidationAttempt == null ? PackageReference.Purpose.GRAPH : PackageReference.Purpose.PLAN;
    }

    public Acquire {
      for (String value : List.of(referenceId, requestId, graphId)) new Identity(value);
      if (planValidationAttempt != null) new Identity(planValidationAttempt);
      new PackageDigest(digest); validateType(operatorType);
      if (expectedGeneration < 0) throw new IllegalArgumentException("negative catalog generation");
    }
    public static void validateType(String type) {
      // 与 manifest 公共文本上限一致；先限制长度，再执行命名空间正则，避免超长分段输入耗尽栈。
      if (type == null || type.length() > 1024 || !type.matches("[a-z][a-z0-9_-]*([.][a-z][a-z0-9_-]*)+"))
        throw new IllegalArgumentException("operator type requires namespace");
    }
  }
  record CloseReceipt(String referenceId, String state) {
    public CloseReceipt {
      new Identity(referenceId);
      if (!Set.of("RELEASED", "CLOSED_BEFORE_ACQUIRE").contains(state)) throw new IllegalArgumentException("close proof required");
    }
  }
  GraphPackageReference acquire(Scope scope, AuditActor actor, Acquire request, long authorizationDeadlineMillis);
  GraphPackageReference byRequest(Scope scope, AuditActor actor, String requestId);
  GraphPackageReference get(Scope scope, String serviceActor, String referenceId);
  CloseReceipt close(Scope scope, String serviceActor, String referenceId);
}
