package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.plan.ExecutionFrame.TimerAction;
import io.gewu.platform.plan.ExecutionFrame.TimerChange;
import io.gewu.platform.plan.ExecutionRound.Timer;
import io.gewu.platform.plan.TimeProfile;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 每个执行轮次持有独立工作集。候选、消费与代次墓碑由提交帧统一保存。 */
final class ManagedTimerService {
  static final int MAX_TIMER_SLOTS = 256;
  private static final PublicValueJsonCodec VALUES = new PublicValueJsonCodec();
  private static final Comparator<Timer> ORDER =
      Comparator.comparing((Timer timer) -> timer.dueTime().instant())
          .thenComparing(timer -> timer.nodeId().value()).thenComparing(timer -> timer.timerName().value());
  private final Map<Key, Slot> slots;
  private final List<TimerChange> changes = new ArrayList<>();

  ManagedTimerService(Snapshot snapshot) {
    slots = new HashMap<>(snapshot.slots());
  }

  record Key(Identity node, Identity name) {
    static Key of(Timer timer) { return new Key(timer.nodeId(), timer.timerName()); }
  }

  record Slot(Timer timer, boolean active) {}

  record Snapshot(Map<Key, Slot> slots) {
    Snapshot {
      slots = Map.copyOf(slots);
      if (slots.size() > MAX_TIMER_SLOTS
          || slots.entrySet().stream().anyMatch(entry -> !entry.getKey().equals(Key.of(entry.getValue().timer())))) {
        throw new IllegalArgumentException("WORKER_TIMER_SNAPSHOT_INVALID");
      }
    }

    static Snapshot empty() { return new Snapshot(Map.of()); }

    Snapshot apply(List<TimerChange> changes) {
      var work = new ManagedTimerService(this);
      for (var change : changes) work.apply(change);
      return work.snapshot();
    }
  }

  Timer register(Identity node, Identity name, TimestampValue dueTime, PublicValue payload) {
    var key = new Key(node, name);
    var prior = slots.get(key);
    String encoded = payload == null ? null : VALUES.encodeTagged(payload);
    if (prior != null && prior.active() && prior.timer().dueTime().equals(dueTime)
        && Objects.equals(prior.timer().payload(), encoded)) {
      return prior.timer();
    }
    long generation = prior == null ? 1 : Math.incrementExact(prior.timer().generation());
    var timer = new Timer(node, name, generation, 1, dueTime, encoded);
    apply(new TimerChange(TimerAction.REGISTER, timer));
    return timer;
  }

  boolean cancel(Identity node, Identity name) {
    var prior = slots.get(new Key(node, name));
    if (prior == null || !prior.active()) return false;
    apply(new TimerChange(TimerAction.CANCEL, prior.timer()));
    return true;
  }

  Optional<Timer> nextDue(TimestampValue watermark) {
    TimeProfile.POINT_EVENT_TIME_MS_V1.requirePrecision(watermark);
    return slots.values().stream().filter(Slot::active).map(Slot::timer)
        .filter(timer -> !timer.dueTime().instant().isAfter(watermark.instant())).min(ORDER);
  }

  void consume(Timer candidate, TimestampValue watermark) {
    if (!nextDue(watermark).filter(candidate::equals).isPresent()) {
      throw new IllegalStateException("WORKER_TIMER_CANDIDATE_STALE");
    }
    apply(new TimerChange(TimerAction.CONSUME, candidate));
  }

  private void apply(TimerChange change) {
    var timer = change.timer();
    var key = Key.of(timer);
    var previous = slots.get(key);
    if (changes.size() >= MAX_TIMER_SLOTS) throw new IllegalStateException("WORKER_TIMER_CHANGE_LIMIT");
    if (change.action() == TimerAction.REGISTER) {
      if (previous == null && slots.size() >= MAX_TIMER_SLOTS) throw new IllegalStateException("WORKER_TIMER_SLOT_LIMIT");
      long generation = previous == null ? 1 : Math.incrementExact(previous.timer().generation());
      if (generation != timer.generation()) throw new IllegalStateException("WORKER_TIMER_GENERATION_INVALID");
      slots.put(key, new Slot(timer, true));
    } else {
      if (previous == null || !previous.active() || !previous.timer().equals(timer)) {
        throw new IllegalStateException("WORKER_TIMER_CANDIDATE_STALE");
      }
      slots.put(key, new Slot(timer, false));
    }
    changes.add(change);
  }

  Snapshot snapshot() { return new Snapshot(slots); }

  List<TimerChange> changes() { return List.copyOf(changes); }

  static PublicValue payload(Timer timer) {
    return timer.payload() == null ? null : VALUES.decodeTagged(timer.payload());
  }
}
