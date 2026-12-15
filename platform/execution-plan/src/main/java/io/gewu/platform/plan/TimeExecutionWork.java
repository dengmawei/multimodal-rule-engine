package io.gewu.platform.plan;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.plan.ExecutionFrame.LaneProgress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** 受信控制面从持久责任重建的单轮工作；Worker 回传候选帧，提交许可留在控制面。 */
public record TimeExecutionWork(ExecutionRound round, String businessKey, List<ExecutionFrame> history,
    TimestampValue safeTarget, List<LaneProgress> inputProgress, TimestampValue terminalBoundary, TimestampValue timerCutoff,
    @JsonInclude(JsonInclude.Include.NON_NULL) TimeReplayBase replayBase,
    @JsonInclude(JsonInclude.Include.NON_NULL) PrimedPrefix primedPrefix) {
  public TimeExecutionWork(ExecutionRound round, String businessKey, List<ExecutionFrame> history,
      TimestampValue safeTarget, List<LaneProgress> inputProgress, TimestampValue terminalBoundary, TimestampValue timerCutoff) {
    this(round, businessKey, history, safeTarget, inputProgress, terminalBoundary, timerCutoff, null, null);
  }
  public TimeExecutionWork(ExecutionRound round, String businessKey, List<ExecutionFrame> history,
      TimestampValue safeTarget, List<LaneProgress> inputProgress, TimestampValue terminalBoundary, TimestampValue timerCutoff,
      TimeReplayBase replayBase) {
    this(round, businessKey, history, safeTarget, inputProgress, terminalBoundary, timerCutoff, replayBase, null);
  }
  public TimeExecutionWork(ExecutionRound round, String businessKey, List<ExecutionFrame> history,
      TimestampValue safeTarget, List<LaneProgress> inputProgress) {
    this(round, businessKey, history, safeTarget, inputProgress, null, null);
  }

  public TimeExecutionWork {
    Objects.requireNonNull(round);
    Objects.requireNonNull(businessKey);
    history = List.copyOf(history);
    inputProgress = List.copyOf(inputProgress);
    var base = replayBase == null ? null : replayBase.anchor().reference();
    var head = history.isEmpty() ? base : history.get(history.size() - 1).reference();
    if (primedPrefix != null) {
      if (!history.isEmpty() || replayBase != null || !round.crossesRecoveredBranch()) {
        throw new IllegalArgumentException("TIME_WORK_PRIMED_PREFIX_MISMATCH");
      }
      head = primedPrefix.through();
    }
    if (!Objects.equals(head, round.predecessor())) throw new IllegalArgumentException("TIME_WORK_HISTORY_MISMATCH");
    if (replayBase != null) {
      var baseBinding = replayBase.anchor().round().binding();
      var binding = round.binding();
      if (!businessKey.equals(replayBase.businessKey()) || !baseBinding.runScope().equals(binding.runScope())
          || !baseBinding.runId().equals(binding.runId())
          || !baseBinding.stageId().equals(binding.stageId()) || !baseBinding.unitId().equals(binding.unitId())
          || !baseBinding.runSpecFingerprint().equals(binding.runSpecFingerprint())
          || baseBinding.ownerEpoch() > binding.ownerEpoch()
          || (!history.isEmpty() && !base.equals(history.get(0).round().predecessor()))) {
        throw new IllegalArgumentException("TIME_WORK_REPLAY_BASE_MISMATCH");
      }
    }
    if (safeTarget != null) TimeProfile.POINT_EVENT_TIME_MS_V1.requirePrecision(safeTarget);
    if (timerCutoff != null) TimeProfile.POINT_EVENT_TIME_MS_V1.requirePrecision(timerCutoff);
    if (terminalBoundary != null && (round.kind() != ExecutionRound.Kind.INPUT_END || safeTarget == null
        || !terminalBoundary.equals(timerCutoff) || safeTarget.instant().isBefore(terminalBoundary.instant()))) {
      throw new IllegalArgumentException("TIME_WORK_TERMINAL_BOUNDARY_INVALID");
    }
  }

  public PackageDigest digest() {
    return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(StandardCharsets.UTF_8));
  }

  public record PrimedPrefix(Identity migrationId, ExecutionRound.FrameRef through, PackageDigest copyDigest) {
    public PrimedPrefix {
      Objects.requireNonNull(migrationId);
      Objects.requireNonNull(through);
      Objects.requireNonNull(copyDigest);
    }
  }

  public record Dispatch(String commandId, String sessionId, String commandDigest, String layoutDigest,
      TimeExecutionWork work) {
    public Dispatch {
      new Identity(commandId);
      new Identity(sessionId);
      new PackageDigest(commandDigest);
      new PackageDigest(layoutDigest);
      Objects.requireNonNull(work);
    }
  }
}
