package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.ExecutionRound.FrameRef;
import io.gewu.platform.plan.ExecutionRound.Timer;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 候选一致帧。接收该记录不代表已提交、已恢复确认或已对外派发。 */
public record ExecutionFrame(
    String format, ExecutionRound round, long stateSeq, List<StateChange> stateChanges,
    List<TimerChange> timerChanges, List<LaneProgress> inputProgress, Progress progress,
    List<Emission> outputs) {

  static final String FORMAT = "event-time-frame-v1";

  public ExecutionFrame {
    if (!FORMAT.equals(format)) {
      throw new IllegalArgumentException("EXECUTION_FRAME_FORMAT_UNSUPPORTED");
    }
    Objects.requireNonNull(round);
    long previous = round.predecessor() == null ? 0 : round.predecessor().stateSeq();
    if (previous == Long.MAX_VALUE || stateSeq != previous + 1) {
      throw new IllegalArgumentException("EXECUTION_FRAME_SEQUENCE_INVALID");
    }
    stateChanges = List.copyOf(stateChanges);
    timerChanges = List.copyOf(timerChanges);
    inputProgress = List.copyOf(inputProgress);
    outputs = List.copyOf(outputs);

    var states = new HashSet<StateKey>();
    if (stateChanges.stream().anyMatch(change -> !states.add(change.key()))) {
      throw new IllegalArgumentException("EXECUTION_FRAME_STATE_ADDRESS_DUPLICATE");
    }
    var lanes = new HashSet<Identity>();
    if (inputProgress.stream().anyMatch(lane -> !lanes.add(lane.laneId()))) {
      throw new IllegalArgumentException("EXECUTION_FRAME_LANE_DUPLICATE");
    }
    requireTimerConsumption(round, timerChanges);
    requireOutputOrder(outputs);
    for (var emission : outputs) {
      if (emission.kind() == OutputKind.DATA) {
        ExecutionRound.requireProfilePayload(round.binding(), emission.eventPayload());
      }
    }
  }

  public static ExecutionFrame of(
      ExecutionRound round, long sequence, List<StateChange> stateChanges, List<TimerChange> timerChanges,
      List<LaneProgress> inputProgress, Progress progress, List<Emission> outputs) {
    return new ExecutionFrame(FORMAT, round, sequence, stateChanges, timerChanges, inputProgress, progress, outputs);
  }

  public FrameRef reference() {
    var binding = round.binding();
    return new FrameRef(binding.runScope(), binding.stageId(), binding.unitId(),
        binding.commitBranchId(), stateSeq, PackageDigest.ofBytes(ExecutionTimeCodec.frameBytes(this)));
  }

  private static void requireTimerConsumption(ExecutionRound round, List<TimerChange> changes) {
    var consumed = changes.stream().filter(change -> change.action() == TimerAction.CONSUME).toList();
    if (round.timer() == null ? !consumed.isEmpty()
        : consumed.size() != 1 || !round.timer().equals(consumed.get(0).timer())) {
      throw new IllegalArgumentException("EXECUTION_FRAME_TIMER_CONSUMPTION_MISMATCH");
    }
  }

  private static void requireOutputOrder(List<Emission> outputs) {
    if (outputs.size() > SampleRound.MAX_OUTPUTS) {
      throw new IllegalArgumentException("EXECUTION_FRAME_OUTPUT_LIMIT");
    }
    var effects = new HashSet<Identity>();
    for (int i = 0; i < outputs.size(); i++) {
      var output = outputs.get(i);
      if (!effects.add(output.effectId()) || (output.kind() != OutputKind.DATA && i != outputs.size() - 1)) {
        throw new IllegalArgumentException("EXECUTION_FRAME_OUTPUT_ORDER_INVALID");
      }
    }
  }

  /** 命名空间用声明的公共编码，null 专指节点的默认命名空间。 */
  public record StateKey(Identity nodeId, Identity stateName, String namespace) {
    public StateKey {
      List.of(nodeId, stateName);
      ExecutionRound.requireSize(namespace);
    }
  }

  /** value 为 null 表示删除；公共 NullValue 的编码仍是非 null 文本。 */
  public record StateChange(StateKey key, Identity codecId, Revision format, String value) {
    public StateChange {
      List.of(key, codecId, format);
      ExecutionRound.requireSize(value);
    }
  }

  public enum TimerAction { REGISTER, CANCEL, CONSUME }

  public record TimerChange(TimerAction action, Timer timer) {
    public TimerChange {
      List.of(action, timer);
    }
  }

  /** 序号属于指定依赖修订的 Lane，不能用全局来源位置代替。 */
  public record LaneProgress(Identity laneId, Revision dependencies, long admitted, long settled) {
    public LaneProgress {
      List.of(laneId, dependencies);
      if (settled < 0 || admitted < settled) {
        throw new IllegalArgumentException("EXECUTION_FRAME_INPUT_PROGRESS_INVALID");
      }
    }
  }

  public enum WatermarkStep { NONE, CALLBACK_PENDING, TIMERS_PENDING, PUBLISH_PENDING }

  /** 步骤随帧保存，使恢复能够继续同一次推进及固定的有界收尾。 */
  public record Progress(
      TimestampValue published, TimestampValue pending, WatermarkStep step,
      TimestampValue analysisEnd, TimestampValue publicationTime, boolean finalized) {
    public Progress {
      Objects.requireNonNull(step);
      var profile = TimeProfile.POINT_EVENT_TIME_MS_V1;
      if (published != null) {
        profile.requirePrecision(published);
      }
      if (pending != null) {
        profile.requirePrecision(pending);
      }
      if ((pending == null) != (step == WatermarkStep.NONE)
          || (pending != null && published != null && !pending.instant().isAfter(published.instant()))) {
        throw new IllegalArgumentException("EXECUTION_FRAME_WATERMARK_PROGRESS_INVALID");
      }
      // 已收尾意味着排空完成，不能同时保留尚待执行的水位线步骤。
      if ((analysisEnd == null) != (publicationTime == null)
          || (finalized && (analysisEnd == null || pending != null))) {
        throw new IllegalArgumentException("EXECUTION_FRAME_FINALIZATION_INVALID");
      }
      if (analysisEnd != null) {
        profile.requirePrecision(analysisEnd);
        profile.requirePrecision(publicationTime);
        if (publicationTime.instant().isBefore(analysisEnd.instant())
            || (published != null && !publicationTime.instant().isAfter(published.instant()))) {
          throw new IllegalArgumentException("EXECUTION_FRAME_FINALIZATION_TIME_INVALID");
        }
      }
    }
  }

  public enum OutputKind { DATA, WATERMARK, INPUT_END }

  /** 分派与 ACK 由原 Outbox 责任处理。进度标记排在该帧业务效果之后。 */
  public record Emission(
      Identity effectId, Identity portId, OutputKind kind, TimestampValue watermark, String eventPayload) {
    public Emission {
      List.of(effectId, portId, kind);
      switch (kind) {
        case DATA -> {
          if (watermark != null || eventPayload == null || eventPayload.isBlank()) {
            throw new IllegalArgumentException("EXECUTION_FRAME_DATA_OUTPUT_INVALID");
          }
          ExecutionRound.requireEventPayload(eventPayload);
        }
        case WATERMARK -> {
          TimeProfile.POINT_EVENT_TIME_MS_V1.requirePrecision(watermark);
          if (eventPayload != null) {
            throw new IllegalArgumentException("EXECUTION_FRAME_PROGRESS_PAYLOAD_INVALID");
          }
        }
        case INPUT_END -> {
          if (eventPayload != null || watermark != null) {
            throw new IllegalArgumentException("EXECUTION_FRAME_PROGRESS_PAYLOAD_INVALID");
          }
        }
      }
    }
  }
}
