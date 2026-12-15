package io.gewu.platform.control.domain;

import java.time.Instant;
import java.util.List;

/** 只读事实投影。执行阶段、捕获和资源关闭各有自己的权威来源。 */
public final class TimeRunObservation {
  private TimeRunObservation() {}

  public enum Wait {
    PLAN, SOURCE_REGISTRATION, EXECUTION_GATE, SOURCE_WATERMARK, INPUT, RECOVERY_CONFIRMATION,
    WATERMARK_SETTLEMENT, WINDOW_WATERMARK, CAPTURE, CAPTURE_QUOTA, FINISH, RELEASING,
    TERMINAL, RELEASE_UNPROVEN, DETAIL_UNAVAILABLE
  }

  public record Run(String operationId, String runId, String runScope, String graphId, String graphRevision,
      String runSpecFingerprint, String phase, String reason) {}
  public record Range(String startMillis, String endMillis) {}
  public record Lane(String partition, long admitted, long settled, String watermarkMillis, String mode) {}
  public record Input(String sourceNodeId, String watermarkMillis, long admitted, long settled,
      List<Lane> lanes, List<DiscardCount> discarded, boolean continuous, SourceRetention retention) {}
  public record SourceRetention(long retained, int capacity, boolean backpressured, String reason) {}
  public record DiscardCount(String reason, long count) {}
  public record Window(String nodeId, String dueMillis) {}
  public record Unit(String stageId, String unitId, long committed, long confirmed, boolean watermarkPending,
      String publishedMillis, String pendingMillis, String publicationMillis, boolean finalized,
      List<Window> windows, boolean windowsTruncated) {}
  public record Calculation(Wait waitingFor, long committedFrames, long confirmedFrames, long unitCount,
      boolean detailComplete, List<Unit> units) {}
  public record Capture(Long committedEffects, long capturedEffects, int capacity, boolean quotaBlocked,
      int retainedEffects, Long pendingEffects, long releasedEffects) {}
  public record Release(String gate, String worker, int references, int closedReferences, boolean confirmed) {}
  public record View(Run run, Instant observedAt, Range range, Input input, Calculation calculation,
      Capture capture, Release release) {}

  /** 同一只读快照核对前缀。来源证据缺失时本项未知，运行的其他责任仍可查询。 */
  public static SourceRetention sourceRetention(InputProgress.ContinuousPolicy policy,
      List<InputProgress.Cursor> cursors, List<InputProgress.RetentionLane> journals) {
    try {
      var prefix = InputProgress.retainedPrefix(policy, cursors, journals);
      int capacity = policy.maxRetainedPositions();
      boolean blocked = prefix.retained() >= capacity;
      return new SourceRetention(prefix.retained(), capacity, blocked, blocked ? "TIME_INPUT_RETENTION_QUOTA" : null);
    } catch (RunStartException unavailable) {
      return null;
    }
  }

  public static Wait waitFor(String phase, String gate, boolean sourceRegistered, boolean missingWatermark,
      long awaitingConfirmation, boolean watermarkPending, boolean openWindow,
      Long committedEffects, int captured, int capacity) {
    return waitFor(phase, gate, sourceRegistered, missingWatermark, awaitingConfirmation, watermarkPending, openWindow,
        committedEffects, captured, captured >= capacity);
  }

  public static Wait waitFor(String phase, String gate, boolean sourceRegistered, boolean missingWatermark,
      long awaitingConfirmation, boolean watermarkPending, boolean openWindow,
      Long committedEffects, long captured, boolean capacityReached) {
    if ("STOPPING".equals(phase) || "ABORTING".equals(phase)) return Wait.RELEASING;
    if ("FINISHED_HELD".equals(phase)) return Wait.RELEASE_UNPROVEN;
    if ("COMPLETED".equals(phase) || "STOPPED".equals(phase) || "ABORTED".equals(phase)) return Wait.TERMINAL;
    if ("ACCEPTED".equals(phase)) return Wait.PLAN;
    if (!sourceRegistered) return Wait.SOURCE_REGISTRATION;
    if (!"RUNNING".equals(gate) && !"DRAINING".equals(gate)) return Wait.EXECUTION_GATE;
    if (awaitingConfirmation > 0) return Wait.RECOVERY_CONFIRMATION;
    if (watermarkPending) return Wait.WATERMARK_SETTLEMENT;
    if (committedEffects == null) return Wait.DETAIL_UNAVAILABLE;
    if (committedEffects > captured) return capacityReached ? Wait.CAPTURE_QUOTA : Wait.CAPTURE;
    if (missingWatermark) return Wait.SOURCE_WATERMARK;
    if (openWindow) return Wait.WINDOW_WATERMARK;
    return Wait.INPUT;
  }
}
