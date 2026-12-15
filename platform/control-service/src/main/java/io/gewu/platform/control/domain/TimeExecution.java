package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionTimeCodec;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeReplayBase;
import io.gewu.platform.plan.ExecutionRound.FrameRef;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.ExecutionRound.Kind;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 时间执行的权威帧、Unit 前沿与恢复材料。帧存在不等于已确认可交付。 */
public final class TimeExecution {
  public static final int MAX_UNIT_FRAMES = 4096;
  public static final long MAX_UNIT_MATERIAL_BYTES = 16L * 1024 * 1024;

  private TimeExecution() {}

  public record Head(
      String operationId, String stageId, String unitId, String commitBranchId, long stateSeq, long confirmedSeq,
      long materialBytes, String frameDigest, String confirmedDigest, String pendingLaneId,
      String pendingDeliveryId, String completedDeliveryId) {}

  public record Checkpoint(String operationId, String stageId, String unitId, long baseSeq, long ownerEpoch,
      String branchId, long coveredBytes, long reclaimedSeq, String payload, String digest) {}

  public record CheckpointMark(String unitId, long baseSeq, long coveredBytes, long reclaimedSeq) {}
  public record CaptureRelease(long releasedThrough, String checkpointDigest) {}

  public record Cut(String operationId, String payload, String digest) {}

  public record CutPositions(Map<String, Long> settled) {
    public CutPositions { settled = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(settled)); }
  }

  public record EffectProgress(long produced, long captured, long released) {
    public long uncaptured() { return Math.subtractExact(produced, captured); }
  }

  public record CompactRequest(String laneId, long segment, boolean releaseCapturedOutputs) {
    public CompactRequest {
      new Identity(laneId);
      if (segment <= 0) throw new IllegalArgumentException("TIME_INPUT_SEGMENT_INVALID");
    }
  }

  public record RetainedUnit(String unitId, long committed, long confirmed, long checkpoint,
      long physicallyReclaimedThrough, long materialBytes) {}

  /** 单个位置已经与业务帧一起提交，来源发出的连续游标仍可能停在更早的缺口。 */
  public record PositionCompletion(String operationId, String channel, String laneId, long lanePosition,
      String deliveryId, String stageId, String unitId, long stateSequence, String frameDigest) {}

  public record Retention(String runScope, String runSpecFingerprint, InputProgress.RetentionView input,
      List<RetainedUnit> units, EffectProgress effects, boolean deliveryPending) {
    public Retention { units = List.copyOf(units); }
  }

  public record Compaction(Retention retention, long sourceReclaimedThrough, long framesReclaimed,
      long effectsReleased) {}

  public record Material(
      String operationId, String stageId, String unitId, String commitBranchId, long stateSeq, String triggerId,
      String frameDigest, String payload, String progressDeliveryId) {
    public static Material of(String operation, ExecutionFrame candidate, String progressDelivery) {
      var binding = candidate.round().binding();
      String bytes = ExecutionTimeCodec.writeFrame(candidate);
      String digest = PackageDigest.ofBytes(bytes.getBytes(StandardCharsets.UTF_8)).value();
      return new Material(operation, binding.stageId().value(), binding.unitId().value(),
          binding.commitBranchId().value(), candidate.stateSeq(), candidate.round().triggerId().value(),
          digest, bytes, progressDelivery);
    }

    public ExecutionFrame frame() {
      return verify().frame();
    }

    /** 校验规范的原帧字节及索引字段。随后生成的引用继续使用原字节摘要。 */
    public VerifiedFrame verify() {
      ExecutionFrame frame;
      try {
        frame = ExecutionTimeCodec.readFrame(payload);
      } catch (tools.jackson.core.JacksonException | IllegalArgumentException corrupt) {
        throw new RunStartException("TIME_EXECUTION_FRAME_EVIDENCE_MISMATCH", 409);
      }
      var kind = frame.round().kind();
      String cause = kind == Kind.PUBLISH_WATERMARK || kind == Kind.FINALIZE
          ? frame.round().control().causeId().value() : null;
      var binding = frame.round().binding();
      byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
      var digest = PackageDigest.ofBytes(bytes);
      if (!binding.stageId().value().equals(stageId) || !binding.unitId().value().equals(unitId)
          || !binding.commitBranchId().value().equals(commitBranchId) || stateSeq != frame.stateSeq()
          || !frame.round().triggerId().value().equals(triggerId) || !digest.value().equals(frameDigest)
          || !java.util.Objects.equals(progressDeliveryId, cause)) {
        throw new RunStartException("TIME_EXECUTION_FRAME_EVIDENCE_MISMATCH", 409);
      }
      var reference = new FrameRef(binding.runScope(), binding.stageId(), binding.unitId(),
          binding.commitBranchId(), frame.stateSeq(), digest);
      return new VerifiedFrame(frame, reference, bytes.length);
    }

    public int size() { return payload.getBytes(StandardCharsets.UTF_8).length; }
  }

  public record VerifiedFrame(ExecutionFrame frame, FrameRef reference, int size) {}

  public record Receipt(FrameRef frame, boolean recoveryConfirmed) {}

  /** 与一次签发的 Work 摘要绑定。数据库时钟裁决迟到应答，重试使用原触发及新许可。 */
  public record CommitPermit(PackageDigest workDigest, long deadlineMillis) {
    public CommitPermit {
      java.util.Objects.requireNonNull(workDigest);
      if (deadlineMillis < 1) throw new IllegalArgumentException("TIME_EXECUTION_COMMIT_PERMIT_INVALID");
    }

    public void require(TimeExecutionWork work, long nowMillis) {
      if (!workDigest.equals(work.digest())) throw new RunStartException("TIME_EXECUTION_COMMIT_PERMIT_MISMATCH", 409);
      if (nowMillis >= deadlineMillis) throw new RunStartException("TIME_EXECUTION_COMMIT_PERMIT_EXPIRED", 409);
    }
  }

  public record Issued(TimeExecutionWork work, CommitPermit permit, boolean sourceSettled, Confirmation committed) {}

  public record Advance(String state, Binding binding, Receipt receipt) {}
  public record Confirmation(Binding binding, FrameRef frame) {
    public Confirmation {
      java.util.Objects.requireNonNull(binding);
      java.util.Objects.requireNonNull(frame);
    }
  }

  public record Capture(String operationId, String stageId, String unitId, long stateSeq, String frameDigest,
      String effectId, String outputPayload) {}

  public record CaptureKey(String unitId, long stateSeq, String frameDigest, String effectId) {
    public static CaptureKey of(Capture capture) {
      return new CaptureKey(capture.unitId(), capture.stateSeq(), capture.frameDigest(), capture.effectId());
    }
  }

  public record CaptureReceipt(FrameRef frame, int effects) {}

  public record Result(String effectId, String stageId, String unitId, long stateSeq, String eventPayload) {}

  public record Results(String runId, String runScope, String runSpecFingerprint, long totalEffects,
      boolean truncated, List<Result> effects) {
    public Results {
      effects = List.copyOf(effects);
    }
  }

  public record Recovery(List<ExecutionFrame> frames, FrameRef confirmed,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TimeReplayBase replayBase) {
    public Recovery(List<ExecutionFrame> frames, FrameRef confirmed) { this(frames, confirmed, null); }
    public Recovery { frames = List.copyOf(frames); }
  }
}
