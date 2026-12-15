package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.plan.ExecutionFrame.Progress;
import io.gewu.platform.plan.ExecutionFrame.WatermarkStep;
import io.gewu.platform.plan.TimeProfile;
import java.util.Objects;

/** 从上一持久帧恢复推进阶段；恢复时不重新执行业务回调。 */
final class UnitTimeProgress {
  private UnitTimeProgress() {}

  static Progress begin(Progress current, TimestampValue target) {
    if (current == null) {
      return new Progress(null, target, WatermarkStep.CALLBACK_PENDING, null, null, false);
    }
    if (current.finalized()) throw new IllegalStateException("WORKER_TIME_ALREADY_FINALIZED");
    if (current.pending() != null) {
      if (!current.pending().equals(target)) throw new IllegalStateException("WORKER_WATERMARK_ALREADY_PENDING");
      return current;
    }
    if (Objects.equals(current.published(), target)) return current;
    return new Progress(current.published(), target, WatermarkStep.CALLBACK_PENDING,
        current.analysisEnd(), current.publicationTime(), false);
  }

  static Progress afterCallback(Progress current, TimestampValue target) {
    require(current, target, WatermarkStep.CALLBACK_PENDING);
    return new Progress(current.published(), target, WatermarkStep.TIMERS_PENDING,
        current.analysisEnd(), current.publicationTime(), false);
  }

  static Progress publish(Progress current, TimestampValue target, ManagedTimerService timers) {
    return publish(current, target, timers, null);
  }

  static Progress publish(Progress current, TimestampValue target, ManagedTimerService timers, TimestampValue cutoff) {
    require(current, target, WatermarkStep.TIMERS_PENDING);
    if (timers.nextDue(TimeProfile.POINT_EVENT_TIME_MS_V1.timerBoundary(target, cutoff)).isPresent()) {
      throw new IllegalStateException("WORKER_WATERMARK_TIMERS_PENDING");
    }
    return new Progress(target, null, WatermarkStep.NONE,
        current.analysisEnd(), current.publicationTime(), false);
  }

  private static void require(Progress current, TimestampValue target, WatermarkStep step) {
    if (current == null || current.step() != step || !Objects.equals(current.pending(), target)) {
      throw new IllegalStateException("WORKER_WATERMARK_STEP_STALE");
    }
  }
}
