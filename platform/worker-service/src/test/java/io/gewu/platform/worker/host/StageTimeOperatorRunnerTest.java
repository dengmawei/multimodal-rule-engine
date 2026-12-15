package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionFrame.OutputKind;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.ExecutionRound.*;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StageTimeOperatorRunnerTest {
  private static final Identity SCOPE = id("wp10-scope");
  private static final Identity GROUPS = id("groups");
  private static final Identity PROFILE = id("stage-exchange-event-time-ms-v1");
  private static final TextValue G1 = new TextValue("G1");
  private static final TextValue G2 = new TextValue("G2");
  private static final TimestampValue TIME = new TimestampValue(60, 0);
  private static final TimestampValue SUCCESSOR = new TimestampValue(60, 1_000_000);
  private static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{30});
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  private static final EventContract.KeySemantics KEYS =
      new EventContract.KeySemantics("group", List.of("entityKey"), id("group-key"));
  private static final EventContract APPEND = contract(EventContract.ChangeMode.APPEND);
  private static final EventContract UPSERT = contract(EventContract.ChangeMode.UPSERT);
  private static final StateDescriptor COUNT = new StateDescriptor(id("association"), "count",
      StateDescriptor.Kind.VALUE, KEYS, ValueType.Primitive.INT64, null, null, SampleState.CODEC_ID,
      new Revision("1"), StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(128, 1));

  @Test void aFusedTailConsumesFullUpdatesWhileIndependentStageAndKeyCanRestoreTheirOwnFrames() throws Exception {
    var snapshot = new ResourceSnapshot(id("rel-a"), ResourceSnapshot.Kind.RELATION, DIGEST,
        new ObjectValue(Map.of("group", G1)), Set.of("read"));
    var association = node("association", Map.of("updates", UPSERT, "invalid", APPEND), List.of(COUNT));
    var condition = node("condition", Map.of("changes", UPSERT), List.of());
    var alarm = node("alarm", Map.of("notices", APPEND), List.of());
    var binding = binding("association-stage", G1);
    var secondKey = binding("association-stage", G2);
    var alarmBinding = binding("alarm-stage", G1);
    var stage = List.of(
        new TimeOperatorRunner.OperatorBinding(association, id("measurements"), APPEND, id("updates"),
            Map.of(snapshot.resourceId(), snapshot), (ignored, context) -> operator((input, output) -> {
              assertEquals(Map.of(snapshot.resourceId(), snapshot), context.resources());
              assertEquals("measurements", input.inputPortId());
              if (input.event().payload().values().get("known").equals(new BooleanValue(false))) {
                output.emit("invalid", input.event().value());
                return;
              }
              var state = context.state().value(COUNT);
              var prior = state.read();
              long revision = prior.present() ? ((Int64Value) prior.value()).value() + 1 : 1;
              state.update(new Int64Value(revision));
              output.emit("updates", record(input.event().entityKey(), true,
                  new RecordChange.Upsert(id(((TextValue) input.event().entityKey()).value()),
                      new Revision(Long.toString(revision)))).value());
            })),
        new TimeOperatorRunner.OperatorBinding(condition, id("updates-in"), UPSERT, id("changes"), Map.of(),
            (ignored, context) -> operator((input, output) -> {
              assertEquals("updates-in", input.inputPortId());
              assertEquals(Map.of(), context.resources());
              output.emit("changes", input.event().value());
            })));
    var alarmStage = List.of(new TimeOperatorRunner.OperatorBinding(alarm, id("condition-in"), UPSERT, id("notices"),
        Map.of(), (ignored, context) -> operator((input, output) -> output.emit("notices",
            record(context.current().businessKey(), true, new RecordChange.Append()).value()))));
    try (var runner = new TimeOperatorRunner(SCOPE, GROUPS, stage);
        var recovered = new TimeOperatorRunner(SCOPE, GROUPS, stage);
        var alarmRunner = new TimeOperatorRunner(SCOPE, GROUPS, alarmStage)) {
      runner.open();
      recovered.open();
      alarmRunner.open();
      var empty = TimeOperatorRunner.Snapshot.empty();
      var input = data(binding, 1, null, record(G1, true, new RecordChange.Append()));
      var first = runner.execute(binding, G1, input, empty, null, List.of());
      assertEquals(List.of(id("changes")), first.outputs().stream().map(row -> row.portId()).toList());
      assertEquals(new Revision("1"), update(first.outputs().get(0).eventPayload()).revision());
      assertEquals(id("association"), first.stateChanges().get(0).key().nodeId());
      assertEquals(first, recovered.execute(binding, G1, input, empty, null, List.of()));

      var second = recovered.execute(binding, G1, data(binding, 2, first.reference(),
          record(G1, true, new RecordChange.Append())), recovered.restore(List.of(first)), null, List.of());
      assertEquals(new Revision("2"), update(second.outputs().get(0).eventPayload()).revision());
      var independent = runner.execute(secondKey, G2, data(secondKey, 1, null,
          record(G2, true, new RecordChange.Append())), empty, null, List.of());
      assertEquals(new Revision("1"), update(independent.outputs().get(0).eventPayload()).revision());

      var invalid = recovered.execute(binding, G1, data(binding, 3, second.reference(),
          record(G1, false, new RecordChange.Append())), recovered.restore(List.of(first, second)), null, List.of());
      assertEquals(id("invalid"), invalid.outputs().get(0).portId());
      assertTrue(invalid.stateChanges().isEmpty());
      assertEquals(OutputKind.DATA, invalid.outputs().get(0).kind());

      var alarmInput = data(alarmBinding, 1, null, EVENTS.decode(first.outputs().get(0).eventPayload()));
      var delivered = alarmRunner.execute(alarmBinding, G1, alarmInput, empty, null, List.of());
      assertEquals(id("notices"), delivered.outputs().get(0).portId());
      assertInstanceOf(RecordChange.Append.class, EVENTS.decode(delivered.outputs().get(0).eventPayload()).change());
      var inconsistent = new EventRecord(id("bad-timeline"), new OutputRecord("result", G1, TIME,
          new ObjectValue(Map.of("groupId", G1, "known", new BooleanValue(true), "effectiveTime", SUCCESSOR)),
          record(G1, true, new RecordChange.Append()).quality(), new RecordChange.Upsert(id("G1"), new Revision("1"))),
          Map.of());
      assertThrows(IllegalArgumentException.class, () -> alarmRunner.execute(alarmBinding, G1,
          data(alarmBinding, 1, null, inconsistent), empty, null, List.of()));
      assertThrows(IllegalStateException.class, () -> alarmRunner.restore(List.of(first)));
    }
  }

  @Test void anEventAtThePublishedBoundarySettlesByTimerBeforeTheNextWatermark() {
    var association = node("association", Map.of("updates", UPSERT), List.of(COUNT), Set.of("EVENT_TIME_TIMER_V1"));
    var spec = new TimeOperatorRunner.OperatorBinding(association, id("reading"), APPEND, id("updates"), Map.of(),
        (ignored, context) -> new AssociationTimer(context));
    var binding = binding("association-stage", G1);

    try (var original = new TimeOperatorRunner(SCOPE, GROUPS, List.of(spec));
        var recovered = new TimeOperatorRunner(SCOPE, GROUPS, List.of(spec))) {
      original.open();
      recovered.open();
      var history = new java.util.ArrayList<ExecutionFrame>();
      var firstWatermark = watermark(binding, 1, null, TIME);
      history.add(original.execute(binding, G1, firstWatermark, original.restore(history), TIME, List.of()));
      history.add(original.execute(binding, G1, progress(binding, history, Kind.WATERMARK_CALLBACK, TIME),
          original.restore(history), null, List.of()));
      history.add(original.execute(binding, G1, progress(binding, history, Kind.PUBLISH_WATERMARK, TIME),
          original.restore(history), null, List.of()));

      var data = data(binding, 4, history.get(2).reference(), record(G1, true, new RecordChange.Append()));
      var registered = original.execute(binding, G1, data, original.restore(history), null, List.of());
      history.add(registered);
      assertEquals(SUCCESSOR, registered.timerChanges().get(0).timer().dueTime());
      assertTrue(registered.outputs().isEmpty());

      var secondWatermark = watermark(binding, 5, registered.reference(), SUCCESSOR);
      history.add(original.execute(binding, G1, secondWatermark, original.restore(history), SUCCESSOR, List.of()));
      history.add(original.execute(binding, G1, progress(binding, history, Kind.WATERMARK_CALLBACK, SUCCESSOR),
          original.restore(history), null, List.of()));
      var uncommitted = progress(binding, history, Kind.PUBLISH_WATERMARK, SUCCESSOR);
      assertThrows(IllegalStateException.class, () ->
          recovered.execute(binding, G1, uncommitted, recovered.restore(history), null, List.of()));

      var timer = ExecutionRound.timer(binding, 7, history.get(5).reference(), SUCCESSOR,
          registered.timerChanges().get(0).timer());
      var fired = recovered.execute(binding, G1, timer, recovered.restore(history), null, List.of());
      assertEquals(fired, original.execute(binding, G1, timer, original.restore(history), null, List.of()));
      assertEquals(TIME, EVENTS.decode(fired.outputs().get(0).eventPayload()).eventTime());
      assertEquals(new Revision("1"), update(fired.outputs().get(0).eventPayload()).revision());
      assertTrue(fired.round().sourcePosition().isEmpty());
      history.add(fired);

      var published = recovered.execute(binding, G1, progress(binding, history, Kind.PUBLISH_WATERMARK, SUCCESSOR),
          recovered.restore(history), null, List.of());
      assertEquals(OutputKind.WATERMARK, published.outputs().get(0).kind());
      assertEquals(SUCCESSOR, published.progress().published());
    }
  }

  private static RecordChange.Upsert update(String payload) {
    return assertInstanceOf(RecordChange.Upsert.class, EVENTS.decode(payload).change());
  }

  private static ResolvedNode node(String name, Map<String, EventContract> outputs, List<StateDescriptor> state) {
    return node(name, outputs, state, Set.of());
  }

  private static ResolvedNode node(String name, Map<String, EventContract> outputs, List<StateDescriptor> state,
      Set<String> capabilities) {
    var requirements = new NodeRequirements(new NodeRequirements.Partition(GROUPS, KEYS),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, PROFILE, false, false), id("ordered"),
        NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND, EventContract.ChangeMode.UPSERT),
        id("append"), id("default"));
    var ports = outputs.entrySet().stream().map(entry -> new PortContract(entry.getKey(), PortContract.Direction.OUTPUT,
        "output", new PortContract.Cardinality(0, 1),
        new PortContract.EventRequirement(Set.of("result"), entry.getValue().changeSemantics().modes(),
            EventContract.TimeDomain.EVENT_TIME, List.of(), Set.of("GOOD"), false), PortContract.OutputRule.RESOLVED, null))
        .toList();
    return new ResolvedNode(id(name), "test." + name, DIGEST, new ConfigView(new ObjectValue(Map.of())), DIGEST,
        new PortShape(ports), outputs, state, requirements, Map.of(), capabilities, List.of());
  }

  private static EventContract contract(EventContract.ChangeMode mode) {
    return new EventContract(id("training-observation"), Set.of("result"),
        Map.of("known", new EventContract.Field(ValueType.Primitive.BOOLEAN, true, null, null),
            "groupId", new EventContract.Field(ValueType.Primitive.STRING, true, null, null),
            "effectiveTime", new EventContract.Field(ValueType.Primitive.TIMESTAMP, true, null, null)), KEYS,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(mode), mode == EventContract.ChangeMode.UPSERT
            ? List.of("groupId") : List.of(), true), Set.of("GOOD"));
  }

  private static Binding binding(String stage, TextValue key) {
    var unit = InitialUnitPreparation.Unit.keyedUnitId(SCOPE.value(), stage, GROUPS.value(),
        SampleState.key(GROUPS.value(), key));
    return new Binding(id("run"), SCOPE, id(stage), id(unit), id("branch"), 1, id("permit"), DIGEST, PROFILE);
  }

  private static ExecutionRound data(Binding binding, long sequence, FrameRef previous, EventRecord event) {
    var position = new LanePosition(id("partition"), 1, sequence, id("lane"), sequence);
    return ExecutionRound.input(binding, sequence, previous, TIME,
        new Input(Kind.DATA, position, id("delivery-" + sequence), null, EVENTS.encode(event)));
  }

  private static ExecutionRound watermark(Binding binding, long sequence, FrameRef previous, TimestampValue time) {
    var position = new LanePosition(id("partition"), 1, sequence, id("lane"), sequence);
    return ExecutionRound.input(binding, sequence, previous, time,
        new Input(Kind.WATERMARK, position, id("watermark-" + sequence), time, null));
  }

  private static ExecutionRound progress(Binding binding, List<ExecutionFrame> history, Kind kind,
      TimestampValue target) {
    var previous = history.get(history.size() - 1).reference();
    return ExecutionRound.control(binding, previous.stateSeq() + 1, previous, target,
        new Control(kind, id("progress-" + previous.stateSeq()), target, null));
  }

  private static EventRecord record(PublicValue key, boolean known, RecordChange change) {
    return new EventRecord(id("original"), new OutputRecord("result", key, TIME,
        new ObjectValue(Map.of("known", new BooleanValue(known), "groupId", key, "effectiveTime", TIME)),
        new Quality(Set.of("GOOD"), null, List.of()), change),
        Map.of());
  }

  private static Operator operator(java.util.function.BiConsumer<InputEvent, OutputCollector> callback) {
    return new Operator() {
      @Override public void open() {}
      @Override public void onEvent(InputEvent event, OutputCollector collector) { callback.accept(event, collector); }
      @Override public void close() {}
    };
  }

  private static Identity id(String value) {
    return new Identity(value);
  }

  private record AssociationTimer(OperatorContext context) implements Operator, TimerAware {
    @Override public void open() {}

    @Override public void onEvent(InputEvent event, OutputCollector output) {
      context.state().value(COUNT).update(new Int64Value(1));
      context.timers().register(id("timeline-tick"), SUCCESSOR, NullValue.INSTANCE);
    }

    @Override public void onTimer(TimerEvent timer, OutputCollector output) {
      var value = (Int64Value) context.state().value(COUNT).read().value();
      output.emit("updates", record(context.current().businessKey(), true,
          new RecordChange.Upsert(id("G1"), new Revision(Long.toString(value.value())))).value());
    }

    @Override public void close() {}
  }
}
