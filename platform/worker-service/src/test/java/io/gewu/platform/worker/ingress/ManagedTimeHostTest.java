package io.gewu.platform.worker.ingress;

import static io.gewu.platform.contracts.RuntimeWindow.Domain.*;
import static io.gewu.platform.contracts.RuntimeWindow.Policy.*;
import static io.gewu.platform.worker.host.ManagedTimeHost.Mode.*;
import static io.gewu.platform.sdk.ManagedProfile.Clocks.DUAL;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.sdk.ManagedProfile.Clocks;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ManagedTimeHostTest extends ManagedTimeSamples {
  private static final Route FULL = route(A, A, ORDERED, STRICT, LEFT);
  private static final Route LIVE = route(A, A, ON_RECEIPT, TIMELY, LEFT);

  /** 仅作顺序探针。高温候选 60 秒、恢复 30 秒，状态 0/1/2 分别为候选、已触发、恢复中。 */
  static final Logic HOLD = (context, state, input, timer, out) -> {
    var time = context.managedTime();
    int prior = state.read().present() ? ((Int32Value) state.read().value()).value() : -1;
    if (timer != null) {
      var action = timer.action();
      assertEquals(EVENT_TIME, action.domain());
      assertTrue(context.current().targetWatermark().instant().toEpochMilli() >= action.dueMillis());
      assertEquals(prior, ((Int32Value) timer.payload()).value());
      out.emit("out", value(context.current().businessKey(), action.dueMillis(), prior == 0 ? 1 : 0));
      if (prior == 0) state.update(new Int32Value(1));
      else state.clear();
      return;
    }

    long at = input.eventTime().instant().toEpochMilli();
    if (number(input) > 85 && prior < 0) {
      state.update(new Int32Value(0));
      time.register(SLOT, EVENT_TIME, at + 60000, state.read().value());
    } else if (number(input) <= 80 && prior == 0) {
      time.cancel(SLOT, EVENT_TIME);
      state.clear();
    } else if (number(input) <= 80 && prior == 1) {
      state.update(new Int32Value(2));
      time.register(SLOT, EVENT_TIME, at + 30000, state.read().value());
    }
  };

  private static Result replay(ManagedTimeHost host, Snapshot state, Event... events) {
    Result result = null;
    for (var event : events) {
      result = host.apply(state, event);
      state = result.state();
    }
    return Objects.requireNonNull(result);
  }

  @Test void jumpDoesNotSkipCoolingAndEqualTimeClosesBeforeReplacement() {
    var node = binding(LEFT, DUAL, false, HOLD);
    for (long cooling : List.of(50000L, 60000L)) {
      var source = new Source(FULL);
      var hot = source.sample(A, 0, 0, 90);
      var start = source.progress(40000);
      var cold = source.sample(A, 65000, cooling, 79);
      var end = source.progress(90000);
      try (var host = host(node, FULL); var restarted = host(node, FULL)) {
        var base = replay(host, host.empty(), hot, start).state();
        assertEquals(1, base.timers());
        assertTrue(host.wake(base, 2, 100000).isEmpty());
        var result = replay(host, base, cold, end);
        assertEquals(0, result.state().timers());
        assertEquals(0, result.state().items());
        assertEquals(90000L, result.state().branches().get(A).closedThrough());
        assertEquals(cooling == 50000 ? List.of() : List.of(60000L, 90000L),
            result.outputs().stream().map(e -> e.value().eventTime().instant().toEpochMilli()).toList());
        assertEquals(cooling == 50000 ? List.of() : List.of(1, 0),
            result.outputs().stream().map(e -> number(e.value())).toList());
        assertEquals(result, replay(restarted, base, cold, end));
        assertEquals(result, replay(restarted, restarted.empty(), hot, start, cold, end));
      }
    }
  }

  @Test void eventTimerFiresWithoutNewSampleAndStrictInstantWaitsForAllEqualTimeRecords() {
    var source = new Source(FULL);
    var binding = binding(LEFT, DUAL, true, (c,s,input,timer,out) -> {
      if (timer == null) {
        s.update(input.payload().field("value").value());
        if (number(input) == 90) {
          c.managedTime().register(SLOT, EVENT_TIME, 60000, null);
          c.managedTime().register(id("snapshot"), EVENT_TIME, 60000, null);
        }
      } else {
        out.emit("out", value(c.current().businessKey(), timer.action().dueMillis(),
            ((Int32Value) s.read().value()).value()));
      }
    });
    try (var host = host(binding, FULL)) {
      var first = replay(host, host.empty(), source.sample(A, 0, 0, 90), source.progress(40000),
          source.progress(60000));
      assertEquals(90, number(first.outputs().get(0).value()));
      assertEquals(1, first.state().timers());
      var late = host.apply(first.state(), source.sample(A, 60001, 50000, 0));
      assertEquals(Decision.LATE, late.decision());
      var next = replay(host, late.state(), source.sample(A, 60002, 60000, 75),
          source.sample(A, 60003, 60000, 79), source.progress(60004));
      assertEquals(79, number(next.outputs().get(0).value()));
      assertEquals(0, next.state().timers());
    }
  }

  @Test void sameNamedStateIsVisibleInOrderAndPrivateToNodeAndBusinessKey() {
    var a = route(A, A, ON_RECEIPT, TIMELY, LEFT, RIGHT);
    var b = route(B, B, ON_RECEIPT, TIMELY, LEFT, RIGHT);
    var source = new Source(a,b);
    Logic sum = (c,s,input,timer,out) -> {
      var old = s.read().present() ? ((Int32Value) s.read().value()).value() : 0;
      var next = old + number(input) * (c.nodeId().equals(LEFT) ? 1 : 10);
      s.update(new Int32Value(next));
      out.emit("out", value(c.current().businessKey(), input.eventTime().instant().toEpochMilli(), next));
    };
    var bindings = List.of(binding(LEFT, Clocks.RUNTIME_CLOCK, false, sum),
        binding(RIGHT, Clocks.RUNTIME_CLOCK, true, sum));
    try (var host = new ManagedTimeHost(PARTITION, LIMITS, AVAILABLE, bindings, List.of(a,b))) {
      var base = host.empty();
      var next = base;
      var totals = new ArrayList<Integer>();
      var steps = new ArrayList<PartitionBatch.Step>();
      var processor = host.processor((event, result) -> {
        result.outputs().forEach(e -> totals.add(number(e.value())));
        return step(event);
      });
      for (var event : List.of(source.sample(A, 1, 1, 2), source.sample(B, 2, 2, 7),
          source.sample(A, 3, 3, 3), source.sample(B, 4, 4, 1))) {
        var candidate = processor.apply(next, event);
        next = candidate.state();
        steps.add(candidate.step());
      }

      var batch = new PartitionBatch(permit(), start(), id("attempt"), VERSION, steps);
      source.run.requireAccepted(batch);
      assertEquals(4, batch.reference().result().nextPosition());
      assertEquals(List.of(2, 20, 7, 70, 5, 50, 8, 80), totals);
      assertTrue(base.branches().isEmpty());
      assertEquals(4, next.branches().values().stream().flatMap(s -> s.frames().values().stream())
          .map(f -> f.owner()).distinct().count());
    }
  }

  @Test void reliableCutoffAndTrustedProgressKeepDifferentSetsAndSortOutOfOrderBeforeCalling() {
    var fast = route(B, A, ORDERED, TIMELY, RIGHT);
    var source = new Source(fast, FULL);
    Logic echo = (c,s,input,timer,out) -> {
      if (c.nodeId().equals(RIGHT)) assertNull(c.current().targetWatermark());
      out.emit("out", input);
    };
    var bindings = List.of(binding(LEFT, DUAL, true, echo), binding(RIGHT, Clocks.RUNTIME_CLOCK, false, echo));
    try (var host = new ManagedTimeHost(PARTITION, LIMITS, AVAILABLE, bindings, List.of(fast, FULL))) {
      var timely = replay(host, host.empty(), source.sample(A, 0, 0, 10), source.next(),
          source.sample(A, 9000, 9000, 30), source.next(), source.cutoff(B, 10000));
      assertEquals(List.of(10, 30), timely.outputs().stream().map(e -> number(e.value())).toList());
      var late = host.apply(timely.state(), source.sample(A, 12000, 5000, 20));
      assertEquals(Decision.LATE, late.decision());
      var waiting = host.apply(late.state(), source.next());
      var branch = waiting.state().branches().get(A);
      assertEquals(List.of(0L, 12000L, 9000L), branch.pending().values().stream()
          .map(p -> p.frame().reading().firstReceivedAtMillis()).toList());
      var strict = host.apply(waiting.state(), source.progress(13000));
      assertEquals(List.of(10, 20, 30), strict.outputs().stream().map(e -> number(e.value())).toList());
      assertEquals(0, strict.state().bytes());
    }
  }

  @Test void requiredLaneStallsUntilExplicitIdleThenResumeCannotReopenClosedInput() {
    var a = new IngressBranch.Lane(0, A);
    var b = new IngressBranch.Lane(0, B);
    var branch = new IngressBranch(REF, A, A, STRICT, FULL.branch().progress(), 0, 120000,
        List.of(new IngressBranch.Input(a, List.of(POINT)), new IngressBranch.Input(b, List.of(POINT))));
    var route = new Route(branch, ORDERED, List.of(LEFT), FULL.windows());
    var source = new Source(route);
    try (var host = host(binding(LEFT, DUAL, false, HOLD), route)) {
      var stalled = replay(host, host.empty(), source.sample(A, 0, 0, 90), source.progress(60000)).state();
      assertNull(stalled.branches().get(A).closedThrough());
      assertEquals(1, stalled.items());
      source.run.control(new Control(REF, Action.IDLE, List.of(new Proof(b, 1, 1, null)),
          null, null, null), batch -> {});
      var closed = host.apply(stalled, source.next());
      assertEquals(1, closed.outputs().size());
      source.run.control(new Control(REF, Action.RESUME, List.of(new Proof(b, 2, 1, null)),
          null, null, null), batch -> {});
      var resumed = host.apply(closed.state(), source.next()).state();
      assertEquals(60000L, resumed.branches().get(A).closedThrough());
      assertEquals(Decision.LATE, host.apply(resumed, source.sample(B, 62000, 50000, 79)).decision());
    }
  }

  @Test void markerCannotPublishThroughAnUnboundedCallbackOrOversizedTimerSet() {
    var source = new Source(FULL);
    var first = source.sample(A, 0, 0, 90);
    var marker = source.progress(100);
    for (var expected : List.of("MANAGED_TIMER_LOOP", "MANAGED_CALLBACK_LIMIT", "MANAGED_PARTITION_TIMERS")) {
      var binding = binding(LEFT, DUAL, false, (c,s,input,timer,out) -> {
        long at = timer == null ? 1 : timer.action().dueMillis();
        c.managedTime().register(SLOT, EVENT_TIME, expected.equals("MANAGED_TIMER_LOOP") ? at : at + 1, null);
        if (expected.equals("MANAGED_PARTITION_TIMERS"))
          c.managedTime().register(id("other"), EVENT_TIME, 3, null);
      });
      var limits = new Limits(1, 2, 50000, 10, 1, 5, 2);
      try (var host = new ManagedTimeHost(PARTITION, limits, AVAILABLE, List.of(binding), List.of(FULL))) {
        var state = host.apply(host.empty(), first).state();
        assertEquals(expected, assertThrows(IllegalStateException.class, () -> host.apply(state, marker)).getMessage());
        assertEquals(1, state.items());
        assertNull(state.branches().get(A).closedThrough());
      }
    }
  }

  @Test void earlierTimerAddedAheadOfQueuedWakeCanCancelOriginal() {
    var source = new Source(LIVE);
    var node = binding(LEFT, Clocks.RUNTIME_CLOCK, false, (c,s,input,timer,out) -> {
      if (timer == null) {
        long due = number(input);
        c.managedTime().register(due == 60 ? SLOT : id("earlier"), RUNTIME_CLOCK, due, null);
      } else {
        c.managedTime().cancel(SLOT, RUNTIME_CLOCK);
        out.emit("out", value(c.current().businessKey(), timer.action().dueMillis(), 1));
      }
    });
    try (var host = host(node, LIVE)) {
      var first = host.apply(host.empty(), source.sample(A, 0, 0, 60)).state();
      var queued = host.wake(first, 2, 90).orElseThrow();
      var before = host.apply(first, source.sample(A, 40, 40, 50)).state();
      var fired = host.apply(before, queued);
      assertEquals(List.of(50L), fired.outputs().stream().map(e -> e.value().eventTime().instant().toEpochMilli()).toList());
      assertEquals(0, fired.state().timers());
    }
  }

  private static Logic clockTimer(long delay) {
    return (c,s,input,timer,out) -> {
      if (timer == null) {
        if (number(input) == 0) c.managedTime().cancel(SLOT, RUNTIME_CLOCK);
        else {
          s.update(new Int32Value(number(input)));
          c.managedTime().register(SLOT, RUNTIME_CLOCK, input.eventTime().instant().toEpochMilli() + delay,
              s.read().value());
        }
      } else {
        assertEquals(s.read().value(), timer.payload());
        assertEquals(timer.observedAtMillis(), c.current().processingTime().instant().toEpochMilli());
        out.emit("out", value(c.current().businessKey(), timer.action().dueMillis(),
            ((Int32Value) timer.payload()).value()));
        s.clear();
      }
    };
  }

  @Test void queuedWakeChecksReplacedCancelledAndConsumedGenerations() {
    var source = new Source(LIVE);
    try (var host = host(binding(LEFT, Clocks.RUNTIME_CLOCK, true, clockTimer(50)), LIVE)) {
      var base = host.apply(host.empty(), source.sample(A, 0, 0, 1)).state();
      assertTrue(host.wake(base, 1, 49).isEmpty());
      var original = host.wake(base, 1, 50).orElseThrow();
      var changed = host.apply(base, source.sample(A, 10, 10, 2)).state();
      assertEquals(Decision.SUPERSEDED, host.apply(changed, original).decision());
      var wake = host.wake(changed, 2, 60).orElseThrow();
      var cancelled = host.apply(changed, source.sample(A, 20, 20, 0)).state();
      assertEquals(Decision.SUPERSEDED, host.apply(cancelled, wake).decision());
      assertTrue(host.wake(cancelled, 3, 200).isEmpty());
      var fired = host.apply(changed, wake);
      assertEquals(2, number(fired.outputs().get(0).value()));
      assertEquals(Decision.SUPERSEDED, host.apply(fired.state(), wake).decision());
    }
  }

  @Test void runtimeTimeoutCannotPublishEventProgressOrConsumeEventAction() {
    var source = new Source(FULL);
    var binding = binding(LEFT, DUAL, false, (c,s,input,timer,out) -> {
      if (timer == null) {
        c.managedTime().register(SLOT, EVENT_TIME, 50, null);
        c.managedTime().register(SLOT, RUNTIME_CLOCK, 50, null);
      } else {
        if (timer.action().domain() == RUNTIME_CLOCK) assertNull(c.current().targetWatermark());
        out.emit("out", value(c.current().businessKey(), 50, timer.action().domain() == EVENT_TIME ? 1 : 0));
      }
    });
    try (var host = host(binding, FULL)) {
      var state = replay(host, host.empty(), source.sample(A, 0, 0, 10), source.progress(10)).state();
      var timeout = host.apply(state, host.wake(state, 2, 55).orElseThrow());
      assertEquals(0, number(timeout.outputs().get(0).value()));
      assertEquals(10L, timeout.state().branches().get(A).closedThrough());
      assertEquals(1, timeout.state().timers());
      assertEquals(1, number(host.apply(timeout.state(), source.progress(60)).outputs().get(0).value()));
    }
  }

  @Test void afterRuntimeDecisionEarlierChangeIsLateButEqualTimestampCanReplace() {
    var source = new Source(LIVE);
    try (var host = host(binding(LEFT, Clocks.RUNTIME_CLOCK, false, clockTimer(60)), LIVE)) {
      var base = host.apply(host.empty(), source.sample(A, 0, 0, 1)).state();
      var fired = host.apply(base, host.wake(base, 1, 90).orElseThrow());
      var late = host.apply(fired.state(), source.sample(A, 95, 50, 2));
      assertEquals(Decision.LATE, late.decision());
      assertEquals(0, late.state().timers());
      var replacement = host.apply(late.state(), source.sample(A, 100, 60, 3));
      assertEquals(Decision.ACCEPTED, replacement.decision());
      assertEquals(120, replacement.state().nextClock().action().dueMillis());
    }
  }

  @Test void failureAfterOutputAndTimerChangesLeavesOriginalCandidateReplayable() {
    var source = new Source(FULL);
    var failOnce = new AtomicBoolean(true);
    var node = binding(LEFT, DUAL, false, (c,s,input,timer,out) -> {
      HOLD.accept(c,s,input,timer,out);
      if (timer != null && failOnce.getAndSet(false)) throw new IllegalStateException("probe");
    });
    try (var host = host(node, FULL)) {
      var before = replay(host, host.empty(), source.sample(A, 0, 0, 90), source.progress(10)).state();
      var event = source.progress(60000);
      assertEquals("probe", assertThrows(IllegalStateException.class, () -> host.apply(before, event)).getMessage());
      assertEquals(10L, before.branches().get(A).closedThrough());
      assertEquals(1, before.timers());
      var retry = host.apply(before, event);
      assertEquals(1, retry.outputs().size());
      assertEquals(0, retry.state().timers());
      assertThrows(IllegalArgumentException.class, () -> host.apply(retry.state(), event));
    }
  }

  @Test void branchAndCapacityFailuresNeverAdvance() {
    var node = binding(LEFT, DUAL, false, HOLD);
    assertThrows(IllegalArgumentException.class, () -> host(node, LIVE));
    assertThrows(IllegalArgumentException.class,
        () -> host(node, FULL, route(B, A, ORDERED, STRICT, LEFT)));
    assertThrows(IllegalArgumentException.class, () -> new ManagedTimeHost(PARTITION, LIMITS,
        Set.of("KEYED_STATE_V1"), List.of(node), List.of(FULL)));
    var source = new Source(FULL);
    var first = source.sample(A, 0, 0, 90);
    var second = source.sample(A, 5, 5, 79);
    for (var limits : List.of(new Limits(1, 1, 50000, 20, 10, 5, 2),
        new Limits(1, 2, first.bytes(), 20, 10, 5, 2), new Limits(1, 2, 50000, 4, 10, 5, 2))) {
      try (var host = new ManagedTimeHost(PARTITION, limits, AVAILABLE, List.of(node), List.of(FULL))) {
        var state = host.apply(host.empty(), first).state();
        assertThrows(IllegalStateException.class, () -> host.apply(state, second));
        assertEquals(1, state.items());
        assertNull(state.branches().get(A).closedThrough());
      }
    }
  }

  private static Permit permit() { return new Permit(TARGET, 1, id("grant")); }
  private static Boundary start() { return new Boundary(TARGET, 0, 0, DIGEST); }

  /** 本夹具只对照调度顺序和日志原文。重放从零开始，未替代持久化层的状态编码。 */
  private static PartitionBatch.Step step(Event event) {
    return new PartitionBatch.Step(event.position(), event.kind(), event.trigger(), event.source(),
        List.of(), List.of(), List.of(), List.of());
  }

  @Test void realClockWithNoFurtherInputCommitsTimerAtSamePositionAndReplaysOriginalObservation() throws Exception {
    var source = new Source(LIVE);
    var pool = Executors.newSingleThreadScheduledExecutor();
    var capacity = new PartitionScheduler.Capacity(10, 100000);
    var limits = new PartitionScheduler.Limits(1, 1, 2, 1, capacity, capacity, capacity, Duration.ofMillis(20), true);
    var log = new InMemoryJournal();
    var journal = log.open(start(), VERSION, permit());
    var results = new CopyOnWriteArrayList<Result>();
    var node = binding(LEFT, Clocks.RUNTIME_CLOCK, true, clockTimer(100));
    try (var host = host(node, LIVE); var scheduler = new PartitionScheduler<Snapshot>(limits,
        (s,r,v,t,k) -> TARGET.partitionId())) {
      scheduler.register(permit(), start(), VERSION, host.empty(), new PartitionScheduler.Quota(1, 1, 1),
          host.processor((event,result) -> {
            results.add(result);
            return step(event);
          }), source.run::requireAccepted, journal);
      var clock = host.startClock(scheduler, permit(), pool, Clock.systemUTC(), Duration.ofMillis(5));
      long now = System.currentTimeMillis();
      var sample = source.sample(A, now, now, 27);
      assertEquals(PartitionScheduler.Admission.ACCEPTED, scheduler.offer(permit(), sample));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (scheduler.status(permit()).head().commitSeq() < 2 && System.nanoTime() < deadline) {
        var status = scheduler.status(permit());
        assertNull(status.failure());
        Thread.sleep(5);
      }
      clock.cancel(false);
      var status = scheduler.status(permit());
      assertEquals(2, status.head().commitSeq());
      assertEquals(1, status.head().nextPosition());
      assertEquals(0, status.committed().timers());
      assertEquals(2, results.size());
      var timer = journal.committed(2).steps().get(0);
      assertEquals(PartitionBatch.Kind.TIMER, timer.kind());
      assertEquals(1, timer.position());
      assertEquals(27, number(results.get(1).outputs().get(0).value()));
      var recorded = new Event(timer.position(), timer.kind(), timer.trigger(), timer.source());
      try (var replay = host(node, LIVE)) {
        var result = replay(replay, replay.empty(), sample, recorded);
        assertEquals(results.get(1), result);
        assertEquals(status.committed(), result.state());
        System.out.printf("sample=%d due=%d trigger=%s next=%d wake=%s%n", now, now + 100,
            timer.trigger().itemId().value(), status.head().nextPosition(),
            new String(io.gewu.platform.plan.PartitionUpdate.decode(timer.source()), java.nio.charset.StandardCharsets.UTF_8));
      }
    } finally {
      pool.shutdownNow();
      journal.close();
    }
  }
}
