package io.gewu.platform.control.domain;

import io.gewu.platform.plan.WorkerPreparation.IdentityProof;

/** 阶段副本准备凭据来自实际 Worker 会话。Unit 授权由归属记录独立裁决。 */
public record StageReplica(String operationId, String placementId, String stageId, String replicaId, String workerId,
    String sessionId, String sdkDigest, String commandId, String commandDigest, String layoutDigest, State state) {
  public enum State { PREPARING, READY, DRAINING, CLOSED }

  public IdentityProof workerIdentity() {
    return new IdentityProof(workerId, sessionId, sdkDigest);
  }
}
