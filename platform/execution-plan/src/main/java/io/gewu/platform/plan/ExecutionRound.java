package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.EventRecordJsonCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 固定一次 Unit 执行的输入和前驱。来源位置、Unit 调度顺序和状态帧序号互不替代。 */
public record ExecutionRound(
    String format, Binding binding, long unitSequence, FrameRef predecessor,
    TimestampValue observedTime, Input input, Timer timer, Control control) {

  static final String FORMAT = "event-time-round-v1";
  static final String RECOVERED_FORMAT = "event-time-round-recovered-v1";
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();

  public ExecutionRound {
    boolean recovered = RECOVERED_FORMAT.equals(format);
    if (!FORMAT.equals(format) && !recovered) {
      throw new IllegalArgumentException("EXECUTION_ROUND_FORMAT_UNSUPPORTED");
    }
    Objects.requireNonNull(binding);
    Objects.requireNonNull(observedTime);
    int payloads = (input == null ? 0 : 1) + (timer == null ? 0 : 1) + (control == null ? 0 : 1);
    if (unitSequence < 1 || payloads != 1) {
      throw new IllegalArgumentException("EXECUTION_ROUND_INVALID");
    }
    if (input != null && input.kind() == Kind.DATA) requireProfilePayload(binding, input.eventPayload());
    if (recovered ? binding.ownerEpoch() < 2 || predecessor == null || !predecessor.sameUnit(binding) || predecessor.belongsTo(binding)
        : predecessor != null && !predecessor.belongsTo(binding)) {
      throw new IllegalArgumentException("EXECUTION_FRAME_PREDECESSOR_MISMATCH");
    }
  }

  public static ExecutionRound input(
      Binding binding, long sequence, FrameRef predecessor, TimestampValue observed, Input input) {
    return new ExecutionRound(FORMAT, binding, sequence, predecessor, observed, input, null, null);
  }

  public static ExecutionRound timer(
      Binding binding, long sequence, FrameRef predecessor, TimestampValue observed, Timer timer) {
    return new ExecutionRound(FORMAT, binding, sequence, predecessor, observed, null, timer, null);
  }

  public static ExecutionRound control(
      Binding binding, long sequence, FrameRef predecessor, TimestampValue observed, Control control) {
    return new ExecutionRound(FORMAT, binding, sequence, predecessor, observed, null, null, control);
  }

  /** 仅在控制面已授予新的提交分支后引用旧分支的原始父帧。历史帧及其摘要不改写。 */
  public static ExecutionRound afterRecovery(Binding binding, long sequence, FrameRef predecessor,
      TimestampValue observed, Input input, Timer timer, Control control) {
    return new ExecutionRound(RECOVERED_FORMAT, binding, sequence, predecessor, observed, input, timer, control);
  }

  public boolean crossesRecoveredBranch() { return RECOVERED_FORMAT.equals(format); }

  public Kind kind() {
    if (input != null) {
      return input.kind();
    }
    return timer != null ? Kind.TIMER : control.kind();
  }

  public Optional<LanePosition> sourcePosition() {
    return input == null ? Optional.empty() : Optional.of(input.position());
  }

  /** 同一业务触发可跨接管重放。授权代次、分支和尝试时间仍单独进入轮次及帧摘要。 */
  public Identity triggerId() {
    List<String> cause;
    if (input != null) {
      cause = List.of(input.deliveryId().value());
    } else if (timer != null) {
      cause = List.of(timer.nodeId().value(), timer.timerName().value(),
          Long.toString(timer.generation()), Long.toString(timer.occurrence()));
    } else {
      cause = List.of(control.causeId().value());
    }
    String encoded = String.join("\n", "execution-trigger-v1", binding.runScope().value(),
        binding.stageId().value(), binding.unitId().value(), kind().name(), String.join("\n", cause));
    var digest = PackageDigest.ofBytes(encoded.getBytes(StandardCharsets.UTF_8));
    return new Identity("trigger-" + digest.value().substring("sha256:".length()));
  }

  public enum Kind {
    DATA, WATERMARK, INPUT_IDLE, INPUT_RESUME, INPUT_END, TIMER,
    WATERMARK_CALLBACK, PUBLISH_WATERMARK, FINALIZE
  }

  public record Binding(
      Identity runId, Identity runScope, Identity stageId, Identity unitId, Identity commitBranchId,
      long ownerEpoch, Identity permitId, PackageDigest runSpecFingerprint, Identity timeProfile) {
    public Binding {
      List.of(runId, runScope, stageId, unitId, commitBranchId, permitId, runSpecFingerprint);
      TimeProfile.require(timeProfile);
      if (ownerEpoch < 1) {
        throw new IllegalArgumentException("EXECUTION_ROUND_OWNER_EPOCH_INVALID");
      }
    }
  }

  public record FrameRef(
      Identity runScope, Identity stageId, Identity unitId, Identity commitBranchId,
      long stateSeq, PackageDigest digest) {
    public FrameRef {
      List.of(runScope, stageId, unitId, commitBranchId, digest);
      if (stateSeq < 1) {
        throw new IllegalArgumentException("EXECUTION_FRAME_SEQUENCE_INVALID");
      }
    }

    boolean belongsTo(Binding binding) {
      return sameUnit(binding) && commitBranchId.equals(binding.commitBranchId());
    }

    public boolean sameUnit(Binding binding) {
      return runScope.equals(binding.runScope()) && stageId.equals(binding.stageId()) && unitId.equals(binding.unitId());
    }
  }

  public record LanePosition(
      Identity sourcePartition, long sourceEpoch, long sourcePosition, Identity laneId, long laneSequence) {
    public LanePosition {
      Objects.requireNonNull(sourcePartition);
      Objects.requireNonNull(laneId);
      if (sourceEpoch < 1 || sourcePosition < 1 || laneSequence < 1) {
        throw new IllegalArgumentException("TIME_INPUT_POSITION_INVALID");
      }
    }
  }

  /** 只有业务数据携带原事件。可靠接管时，水位线和数据各有自己的 Lane 位置。 */
  public record Input(
      Kind kind, LanePosition position, Identity deliveryId, TimestampValue watermark, String eventPayload) {
    public Input {
      List.of(kind, position, deliveryId);
      switch (kind) {
        case DATA -> {
          if (watermark != null || eventPayload == null || eventPayload.isBlank()) {
            throw new IllegalArgumentException("TIME_INPUT_DATA_INVALID");
          }
          requireEventPayload(eventPayload);
        }
        case WATERMARK -> {
          if (eventPayload != null) {
            throw new IllegalArgumentException("TIME_INPUT_CONTROL_WITH_EVENT");
          }
          TimeProfile.POINT_EVENT_TIME_MS_V1.requirePrecision(watermark);
        }
        case INPUT_IDLE, INPUT_RESUME, INPUT_END -> {
          if (watermark != null || eventPayload != null) {
            throw new IllegalArgumentException("TIME_INPUT_CONTROL_PAYLOAD_INVALID");
          }
        }
        default -> throw new IllegalArgumentException("TIME_INPUT_KIND_INVALID");
      }
    }
  }

  static void requireEventPayload(String payload) {
    requireSize(payload);
    var event = EVENTS.decode(payload);
    TimeProfile.POINT_EVENT_TIME_MS_V1.requirePrecision(event.eventTime());
    if (!EVENTS.encode(event).equals(payload)) {
      throw new IllegalArgumentException("TIME_EVENT_PAYLOAD_NOT_CANONICAL");
    }
  }

  static void requireProfilePayload(Binding binding, String payload) {
    // 单点 profile 的原有 APPEND 协议继续拒绝更新。交换 profile 才接纳完整更新记录。
    var profile = TimeProfile.require(binding.timeProfile());
    if (profile == TimeProfile.POINT_EVENT_TIME_MS_V1 || profile == TimeProfile.GRID_ALIGNMENT_EVENT_TIME_MS_V1) {
      profile.requireAppendEvent(payload);
    }
  }

  public record Timer(
      Identity nodeId, Identity timerName, long generation, long occurrence,
      TimestampValue dueTime, String payload) {
    public Timer {
      List.of(nodeId, timerName);
      TimeProfile.POINT_EVENT_TIME_MS_V1.requirePrecision(dueTime);
      if (generation < 1 || occurrence != 1) {
        throw new IllegalArgumentException("EVENT_TIME_TIMER_GENERATION_OR_OCCURRENCE_INVALID");
      }
      requireSize(payload);
    }
  }

  /** causeId 关联触发推进的原责任。本地推进步骤不继承原输入位置。 */
  public record Control(Kind kind, Identity causeId, TimestampValue targetTime, TimestampValue analysisEnd) {
    public Control {
      List.of(kind, causeId);
      var profile = TimeProfile.POINT_EVENT_TIME_MS_V1;
      profile.requirePrecision(targetTime);
      switch (kind) {
        case WATERMARK_CALLBACK, PUBLISH_WATERMARK -> {
          if (analysisEnd != null) {
            throw new IllegalArgumentException("TIME_PROGRESS_BOUND_UNEXPECTED");
          }
        }
        case FINALIZE -> {
          profile.requirePrecision(analysisEnd);
          if (targetTime.instant().isBefore(analysisEnd.instant())) {
            throw new IllegalArgumentException("FINAL_PUBLICATION_PRECEDES_ANALYSIS_END");
          }
        }
        default -> throw new IllegalArgumentException("TIME_PROGRESS_KIND_INVALID");
      }
    }
  }

  static void requireSize(String value) {
    if (value != null && (value.length() > SampleRound.MAX_EVENT_BYTES
        || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
        || value.getBytes(StandardCharsets.UTF_8).length > SampleRound.MAX_EVENT_BYTES)) {
      throw new IllegalArgumentException("EXECUTION_ROUND_PAYLOAD_LIMIT");
    }
  }
}
