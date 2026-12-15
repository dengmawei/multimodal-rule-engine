package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import java.util.List;

/** 有界样本的业务进度快照。各项计数对应自己的持久责任。 */
public final class SampleObservation {
  private SampleObservation() {}

  public enum AttemptTelemetry { NOT_COLLECTED }

  /** 已核验的概况查看权限，生命周期内只用于组织范围的只读投影。 */
  public record Viewer(String tenantId,String orgId,String spaceId,String actorId,String serviceActor,long validUntilMillis) {
    public Viewer {
      for (String id : List.of(tenantId,orgId,spaceId,actorId,serviceActor)) new Identity(id);
      if (validUntilMillis<=0) throw new IllegalArgumentException("START_IDENTITY_EXPIRY_REQUIRED");
    }
  }

  public record Progress(String runId, String runScope, RunStart.Phase phase, String runSpecFingerprint,
      Integer stagedRecords, Integer admittedPosition, int inboxDeliveries, int settledPositions,
      Integer recoveryConfirmedPosition, int capturedPositions, int capturedEffects, String targetId,
      int pendingDeliveries, int unknownDeliveries, int acknowledgedDeliveries, AttemptTelemetry attemptTelemetry) {}
}
