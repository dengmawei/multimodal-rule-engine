package io.gewu.platform.plan;

import io.gewu.platform.plan.ExecutionFrame.StateChange;
import io.gewu.platform.plan.ExecutionRound.Timer;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 来自已确认帧的恢复基点。旧帧引用和仍可复用的定时器代次随状态一起保留。 */
public record TimeReplayBase(ExecutionFrame anchor, String businessKey, List<StateChange> values, List<TimerCell> timers) {
  public TimeReplayBase {
    Objects.requireNonNull(anchor);
    if (Objects.requireNonNull(businessKey).isBlank()) throw new IllegalArgumentException("TIME_REPLAY_BASE_KEY_REQUIRED");
    values = List.copyOf(values);
    timers = List.copyOf(timers);
    var states = new HashSet<ExecutionFrame.StateKey>();
    var timerNames = new HashSet<List<String>>();
    if (values.size() > 4096 || timers.size() > 256
        || values.stream().anyMatch(value -> value.value() == null || !states.add(value.key()))
        || timers.stream().anyMatch(cell -> !timerNames.add(
            List.of(cell.timer().nodeId().value(), cell.timer().timerName().value())))) {
      throw new IllegalArgumentException("TIME_REPLAY_BASE_CONTENT_INVALID");
    }
    values = values.stream().sorted(Comparator.comparing((StateChange state) -> state.key().nodeId().value())
        .thenComparing(state -> state.key().stateName().value()).thenComparing(state -> state.key().namespace())).toList();
    timers = timers.stream().sorted(Comparator.comparing((TimerCell cell) -> cell.timer().nodeId().value())
        .thenComparing(cell -> cell.timer().timerName().value())).toList();
  }

  public record TimerCell(Timer timer, boolean active) {
    public TimerCell { Objects.requireNonNull(timer); }
  }
}
