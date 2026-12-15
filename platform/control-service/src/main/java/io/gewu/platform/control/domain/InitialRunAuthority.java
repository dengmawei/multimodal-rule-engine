package io.gewu.platform.control.domain;

import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.WorkerCommand;
import io.gewu.platform.plan.ExecutionRound.Binding;
import java.util.List;

/** 运行门和 Unit 归属独立持久化。数据面同时核对归属、授权与父前缀。 */
public final class InitialRunAuthority {
  private InitialRunAuthority() {}

  public record Gate(String operationId,String runId,String runScope,String decisionId,String commandId,String workerId,
      String sessionId,String layoutDigest,String mode,long revision) {
    public static final String PREPARING = "PREPARING";
    public static final String RUNNING = "RUNNING";
    public static final String RECOVERING = "RECOVERING";
    public static final String PAUSING = "PAUSING";
    public static final String PAUSED = "PAUSED";
    public static final String DRAINING = "DRAINING";
    public static final String CLOSED = "CLOSED";

    public boolean usesInitialWorker(Assignment owner) {
      return workerId.equals(owner.workerId()) && sessionId.equals(owner.sessionId());
    }
  }

  public record Assignment(String operationId,String stageId,String unitId,String replicaId,String workerId,String sessionId,
      String permitId,long ownerEpoch,long assignmentRevision,String commitBranchId,String state) {
    public static final String ARMED = "ARMED";
    public static final String REVOKED = "REVOKED";
  }

  public record DispatchRoute(Gate gate, Assignment owner, WorkerCommand initialCommand) {}

  public record Snapshot(Gate gate,List<Assignment> assignments) {
    public Snapshot { assignments = List.copyOf(assignments); }

    /** 外部调用前与写入候选帧时使用相同的 Unit 核对，运行门只说明该范围是否允许执行。 */
    public Assignment requireArmedUnit(Row run, Binding binding) {
      if (gate == null || (!Gate.RUNNING.equals(gate.mode()) && !Gate.DRAINING.equals(gate.mode()))
          || !run.operationId().equals(gate.operationId()) || !run.runId().equals(gate.runId())
          || !run.runScope().equals(gate.runScope()) || !run.runId().equals(binding.runId().value())
          || !run.runScope().equals(binding.runScope().value())
          || !run.runSpecFingerprint().equals(binding.runSpecFingerprint().value())) {
        throw stale();
      }

      return assignments.stream().filter(owner ->
          run.operationId().equals(owner.operationId()) && owner.stageId().equals(binding.stageId().value())
              && owner.unitId().equals(binding.unitId().value()) && Assignment.ARMED.equals(owner.state())
              && owner.ownerEpoch() == binding.ownerEpoch() && owner.permitId().equals(binding.permitId().value())
              && owner.commitBranchId().equals(binding.commitBranchId().value()))
          .findFirst().orElseThrow(Snapshot::stale);
    }

    private static RunStartException stale() {
      return new RunStartException("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", 409);
    }
  }
}
