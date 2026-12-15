package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.WorkerCommand;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.TimeExecutionWork;
import java.util.List;

/** 固定替代会话、旧权和恢复前沿。持久决定先于网络准备和复放。 */
public final class TimeRecovery {
  private TimeRecovery() {}

  public enum State { FENCED, BLOCKED, ACTIVE, SUPERSEDED }

  public record Request(String recoveryId, long expectedGateRevision, String resumeRunSpecFingerprint) {
    public Request(String recoveryId, long expectedGateRevision) { this(recoveryId, expectedGateRevision, null); }
    public Request {
      new Identity(recoveryId);
      if (expectedGateRevision < 1) throw new IllegalArgumentException("TIME_RECOVERY_REVISION_INVALID");
      if (resumeRunSpecFingerprint != null) new io.gewu.platform.contracts.PackageDigest(resumeRunSpecFingerprint);
    }
  }

  public record Decision(String operationId, String recoveryId, long expectedGateRevision, String basisPayload,
      State state, String failure) {}

  public record Basis(Snapshot prior, WorkerCommand worker, WorkerCommand candidate, List<TimeExecution.Head> heads,
      String inputDigest, boolean resumeStopped, String previousRecoveryId) {
    public Basis { heads = List.copyOf(heads); }
  }

  public record Retirement(String operationId, String commandId, String sessionId, String successorSessionId,
      long gateRevision) {}

  public record Branch(String operationId, String stageId, String unitId, String branchId, String priorBranchId,
      long baseSeq, String baseDigest, long ownerEpoch, String recoveryId) {}

  public record Rehearsal(TimeExecutionWork work, ExecutionFrame expected) {}

  public record Preparation(Decision decision, WorkerCommand candidate, List<Rehearsal> rehearsals) {
    public Preparation { rehearsals = List.copyOf(rehearsals); }
  }

  public record Reply(String recoveryId, String runId, String runScope, State state, String failure,
      String workerId, String sessionId, long gateRevision, List<TimeExecution.Confirmation> pendingCaptures) {
    public Reply { pendingCaptures = List.copyOf(pendingCaptures); }
  }
}
