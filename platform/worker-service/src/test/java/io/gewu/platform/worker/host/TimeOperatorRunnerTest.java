package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionFrame.StateChange;
import io.gewu.platform.plan.ExecutionFrame.StateKey;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.ExecutionRound.*;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TimeOperatorRunnerTest {
  private static final TimestampValue DUE = new TimestampValue(60, 0);
  private static final Identity SCOPE = new Identity("scope");
  private static final Identity NODE_ID = new Identity("statistics");
  private static final Identity KEY_DOMAIN = new Identity("device");
  private static final Identity TIMER = new Identity("window-60");
  private static final TextValue D1 = new TextValue("D1");
  private static final TextValue D2 = new TextValue("D2");
  private static final PackageDigest PLAN = PackageDigest.ofBytes(new byte[]{1});
  private static final EventContract.KeySemantics KEYS =
      new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));
  private static final EventContract EVENT = new EventContract(new Identity("reading"), Set.of("measurement"),
      Map.of(), KEYS, new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
      new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false), Set.of("GOOD"));
  private static final StateDescriptor COUNT = new StateDescriptor(NODE_ID, "count", StateDescriptor.Kind.VALUE, KEYS,
      ValueType.Primitive.INT64, null, ValueType.Primitive.STRING, SampleState.CODEC_ID, new Revision("1"),
      StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(128, 1));

  @Test void callbackFailureDiscardsNamespaceTimerAndOutputChangesAndRetryUsesOriginalMaterial() throws Exception {
    var fixture = new Fixture();
    try (var runner = fixture.runner()) {
      var binding = binding(D1);
      var input = round(binding, D1, 1, null);
      fixture.fail = true;
      assertThrows(IllegalStateException.class, () -> runner.execute(binding, D1, input,
          TimeOperatorRunner.Snapshot.empty(), null, List.of()));
      fixture.fail = false;
      var candidate = runner.execute(binding, D1, input, TimeOperatorRunner.Snapshot.empty(), null, List.of());
      assertEquals(2, candidate.stateChanges().size());
      assertTrue(candidate.stateChanges().stream().anyMatch(change -> change.key().namespace().equals("\"first\"")
          && change.value().equals("\"1\"")));
      assertEquals(1, candidate.timerChanges().size());
      assertEquals(1, candidate.outputs().size());
      assertThrows(IllegalStateException.class, fixture.retained::read);
      var other = binding(D2);
      var independent = runner.execute(other, D2, round(other, D2, 1, null),
          TimeOperatorRunner.Snapshot.empty(), null, List.of());
      assertEquals(candidate.stateChanges(), independent.stateChanges());
      assertNotEquals(candidate.outputs().get(0).effectId(), independent.outputs().get(0).effectId());
      assertThrows(IllegalArgumentException.class, () -> runner.execute(binding, D2, input,
          TimeOperatorRunner.Snapshot.empty(), null, List.of()));
    }
  }

  @Test void restoredWatermarkCallbackCompletesWithATimerFrameWithoutSourcePosition() throws Exception {
    var fixture = new Fixture();
    try (var runner = fixture.runner()) {
      var binding = binding(D1);
      var first = runner.execute(binding, D1, round(binding, D1, 1, null),
          TimeOperatorRunner.Snapshot.empty(), null, List.of());
      var snapshot = TimeOperatorRunner.Snapshot.empty().apply(first);
      var p = new LanePosition(new Identity("p0"), 1, 2, new Identity("lane"), 2);
      var id = new Identity("watermark-60");
      var watermark = ExecutionRound.input(binding, 2, first.reference(), DUE,
          new Input(Kind.WATERMARK, p, id, DUE, null));
      var begin = runner.execute(binding, D1, watermark, snapshot, DUE, List.of());
      snapshot = snapshot.apply(begin);
      var callback = ExecutionRound.control(binding, 3, begin.reference(), DUE,
          new Control(Kind.WATERMARK_CALLBACK, id, DUE, null));
      var completed = runner.execute(binding, D1, callback, snapshot, null, List.of());
      snapshot = TimeOperatorRunner.Snapshot.empty().apply(first).apply(begin).apply(completed);
      var timer = first.timerChanges().get(0).timer();
      var fire = ExecutionRound.timer(binding, 4, completed.reference(), DUE, timer);
      var triggered = runner.execute(binding, D1, fire, snapshot, null, List.of());
      assertEquals(1, fixture.watermarkCallbacks);
      assertTrue(triggered.round().sourcePosition().isEmpty());
      assertEquals(1, triggered.outputs().size());
      assertEquals(1, triggered.timerChanges().size());
      assertTrue(triggered.stateChanges().stream().allMatch(change -> change.value() == null));
    }
  }

  @Test void targetWorkerInstallsAndUsesTheConfirmedPrefixWithoutExecutingOldCallbacks() throws Exception {
    var oldFixture = new Fixture();
    var targetFixture = new Fixture();
    targetFixture.expectedInitialCount = 1;
    var old = binding(D1);
    var stage = old.stageId().value();
    var planPayload = "{}";
    var planDigest = SampleRound.hash(planPayload);
    var spec = WorkerPreparation.fingerprint("graph", "1", planDigest);
    var run = new WorkerPreparation.Command("target-command", "worker-b", "session-b", "space", "run",
        old.runScope().value(), "graph", "1", spec, planDigest, planPayload,
        List.of(new WorkerPreparation.Binding("reference", planDigest, "1", "attempt")), null, stage);
    var source = new Binding(old.runId(), old.runScope(), old.stageId(), old.unitId(), old.commitBranchId(),
        old.ownerEpoch(), old.permitId(), new PackageDigest(spec), old.timeProfile());
    var targetStage = InitialUnitPreparation.Unit.singleton(run.runScope(), run.runId(), stage, "OPERATOR", "worker-b", "session-b");
    var layout = new InitialUnitPreparation.Layout(List.of(targetStage), List.of(), planDigest);
    var businessKey = new io.gewu.platform.json.PublicValueJsonCodec().encodeTagged(D1);
    try (var oldRunner = oldFixture.runner(); var targetRunner = targetFixture.runner();
        var prepared = new PreparedTimeRun(run, Map.of(stage, targetRunner), () -> {})) {
      var first = oldRunner.execute(source, D1, round(source, D1, 1, null),
          TimeOperatorRunner.Snapshot.empty(), null, List.of());
      var copy = new TimeUnitPreparation.Copy(new Identity("migration"), source, businessKey, null, null,
          List.of(first), first.reference(), 1L);
      var request = new TimeUnitPreparation.Dispatch(run.commandId(), run.sessionId(), run.digest(), layout.digest(), copy);
      var ready = prepared.install(request, layout);
      assertEquals(first.reference(), ready.through());
      assertEquals(ready, prepared.install(request, layout));
      assertNull(targetFixture.retained, "安装前缀期间未调用目标的业务 onEvent");
      var replacementCopy = new TimeUnitPreparation.Copy(new Identity("replacement"), source, businessKey, null, null,
          List.of(first), first.reference(), 3L);
      var replacement = prepared.install(new TimeUnitPreparation.Dispatch(run.commandId(), run.sessionId(), run.digest(),
          layout.digest(), replacementCopy), layout);
      assertEquals("WORKER_TIME_COPY_FRONTIER_CHANGED",
          assertThrows(IllegalStateException.class, () -> prepared.install(request, layout)).getMessage());

      var successor = new Binding(source.runId(), source.runScope(), source.stageId(), source.unitId(),
          new Identity("new-branch"), 2, new Identity("new-permit"), source.runSpecFingerprint(), source.timeProfile());
      var input = round(source, D1, 2, first.reference());
      var next = ExecutionRound.afterRecovery(successor, 2, first.reference(), input.observedTime(), input.input(), null, null);
      var prefix = new TimeExecutionWork.PrimedPrefix(replacementCopy.migrationId(), replacement.through(), replacement.copyDigest());
      var work = new TimeExecutionWork(next, businessKey, List.of(), null, List.of(), null, null, null, prefix);
      var frame = prepared.execute(new TimeExecutionWork.Dispatch(run.commandId(), run.sessionId(), run.digest(),
          layout.digest(), work), layout);
      assertTrue(frame.stateChanges().stream().anyMatch(change -> "\"2\"".equals(change.value())));
    }
  }

  @Test void failedCloseFencesCallbacksAndRetryCompletesTheOriginalRelease() {
    var fixture = new Fixture();
    fixture.failFirstClose = true;
    var runner = fixture.runner();
    assertThrows(IllegalStateException.class, runner::close);
    var owner = binding(D1);
    assertThrows(IllegalStateException.class, () -> runner.execute(owner, D1, round(owner, D1, 1, null),
        TimeOperatorRunner.Snapshot.empty(), null, List.of()));
    runner.close();
    runner.close();
    assertEquals(2, fixture.closeCalls);
  }

  @Test void legacyNamespaceIsUpdatedAndClearedWithoutRewritingOldFrame() {
    var schema = new ValueType.ObjectType(Map.of("a", new ValueType.FieldSpec(ValueType.Primitive.INT32, true),
        "b", new ValueType.FieldSpec(ValueType.Primitive.INT32, true)));
    var descriptor = new StateDescriptor(NODE_ID, "count", StateDescriptor.Kind.VALUE, KEYS, ValueType.Primitive.INT64,
        null, schema, SampleState.CODEC_ID, new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(128, 1));
    var name = new Identity("count");
    var oldKey = new StateKey(NODE_ID, name, "{\"b\":2,\"a\":1}");
    var newKey = new StateKey(NODE_ID, name, "{\"a\":1,\"b\":2}");
    var oldChange = new StateChange(oldKey, descriptor.codecId(), descriptor.stateFormatVersion(), "\"18\"");
    var newChange = new StateChange(newKey, descriptor.codecId(), descriptor.stateFormatVersion(), "\"22\"");
    var clear = new StateChange(newKey, descriptor.codecId(), descriptor.stateFormatVersion(), null);
    var owner = binding(D1);
    var first = ExecutionFrame.of(round(owner, D1, 1, null), 1, List.of(oldChange), List.of(), List.of(), null, List.of());
    var second = ExecutionFrame.of(round(owner, D1, 2, first.reference()), 2, List.of(newChange), List.of(), List.of(), null, List.of());
    var third = ExecutionFrame.of(round(owner, D1, 3, second.reference()), 3, List.of(clear), List.of(), List.of(), null, List.of());
    String oldBytes = WorkerPreparationCodec.write(first);
    try (var runner = new Fixture().runner(descriptor)) {
      assertEquals(Map.of(newKey, oldChange), runner.restore(List.of(first)).values());
      assertEquals(Map.of(newKey, newChange), runner.restore(List.of(first, second)).values());
      assertTrue(runner.restore(List.of(first, second, third)).values().isEmpty());
      var ambiguous = ExecutionFrame.of(first.round(), 1, List.of(oldChange, newChange), List.of(), List.of(), null, List.of());
      assertThrows(IllegalStateException.class, () -> runner.restore(List.of(ambiguous)));
    }
    assertEquals(oldBytes, WorkerPreparationCodec.write(first));
    assertEquals(first.reference(), second.round().predecessor());
  }

  private static Binding binding(TextValue key) {
    var stage = new Identity("stage");
    var unit = InitialUnitPreparation.Unit.keyed("scope", "run", stage.value(), "OPERATOR", "worker", "session",
        KEY_DOMAIN.value(), SampleState.key(KEY_DOMAIN.value(), key));
    return new Binding(new Identity("run"), SCOPE, stage, new Identity(unit.unitId()), new Identity("branch"),
        1, new Identity("permit"), PLAN, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1);
  }

  private static ExecutionRound round(Binding binding, TextValue key, long order, FrameRef previous) {
    var wire = new AppendEventJsonCodec().encode(new EventRecord(new Identity("e-" + key.value()),
        new OutputRecord("measurement", key, new TimestampValue(10, 0), new ObjectValue(Map.of()), good(),
            new RecordChange.Append()), Map.of()));
    var p = new LanePosition(new Identity("p0"), 1, order, new Identity("lane"), order);
    return ExecutionRound.input(binding, order, previous, DUE,
        new Input(Kind.DATA, p, new Identity("data-" + key.value()), null, wire));
  }

  private static Quality good() { return new Quality(Set.of("GOOD"), null, List.of()); }

  private static final class Fixture {
    boolean fail;
    boolean failFirstClose;
    int closeCalls;
    int watermarkCallbacks;
    long expectedInitialCount;
    StateAccess.ValueState retained;

    TimeOperatorRunner runner() {
      return runner(COUNT);
    }

    TimeOperatorRunner runner(StateDescriptor descriptor) {
      var requirements = new NodeRequirements(new NodeRequirements.Partition(KEY_DOMAIN, KEYS),
          new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1,
              false, false), new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND),
          new Identity("append"), new Identity("default"));
      var contract = new PortContract.EventRequirement(Set.of("measurement"), Set.of(EventContract.ChangeMode.APPEND),
          EventContract.TimeDomain.EVENT_TIME, List.of(), Set.of("GOOD"), false);
      var ports = new PortShape(List.of(new PortContract("out", PortContract.Direction.OUTPUT, "result",
          new PortContract.Cardinality(0, 1), contract, PortContract.OutputRule.RESOLVED, null)));
      var node = new ResolvedNode(NODE_ID, "test.statistics", PLAN, new ConfigView(new ObjectValue(Map.of())), PLAN,
          ports, Map.of("out", EVENT), List.of(descriptor), requirements, Map.of(),
          Set.of("EVENT_TIME_TIMER_V1", "WATERMARK_AWARE_V1", "NAMESPACED_VALUE_STATE_V1"), List.of());
      return new TimeOperatorRunner(SCOPE, node, "in", EVENT, (ignored, context) -> new Counter(context));
    }

    private final class Counter implements Operator, TimerAware, WatermarkAware {
      private final OperatorContext context;
      Counter(OperatorContext context) { this.context = context; }

      public void open() {}
      public void close() {
        if (++closeCalls == 1 && failFirstClose) throw new IllegalStateException("first close failed");
      }

      public void onEvent(InputEvent input, OutputCollector output) {
        var state = context.state().value(COUNT);
        var first = state.inNamespace(new TextValue("first"));
        var other = state.inNamespace(new TextValue("other"));
        var before = first.read();
        if (expectedInitialCount == 0) assertFalse(before.present());
        else assertEquals(new Int64Value(expectedInitialCount), before.value());
        first.update(new Int64Value(expectedInitialCount + 1));
        other.update(new Int64Value(5));
        retained = first;
        context.timers().register(TIMER, DUE, PublicValue.NullValue.INSTANCE);
        output.emit("out", input.event().value());
        if (fail) throw new IllegalStateException("test callback failure");
      }

      public void onTimer(TimerEvent timer, OutputCollector output) {
        assertEquals(OperatorContext.Kind.TIMER, context.current().kind());
        assertEquals(PublicValue.NullValue.INSTANCE, timer.payload());
        var state = context.state().value(COUNT);
        var first = state.inNamespace(new TextValue("first"));
        assertEquals(new Int64Value(1), first.read().value());
        first.clear();
        output.emit("out", new OutputRecord("measurement", context.current().businessKey(), DUE,
            new ObjectValue(Map.of()), good(), new RecordChange.Append()));
      }

      public void onWatermark(WatermarkEvent watermark, OutputCollector output) { watermarkCallbacks++; }
    }
  }
}
