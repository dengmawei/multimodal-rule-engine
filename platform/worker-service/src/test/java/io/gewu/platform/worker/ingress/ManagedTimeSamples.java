package io.gewu.platform.worker.ingress;

import static io.gewu.platform.contracts.EventContract.*;
import static io.gewu.platform.contracts.PortContract.*;
import static io.gewu.platform.contracts.RuntimeWindow.*;
import static io.gewu.platform.contracts.ValueType.Primitive.INT32;
import static io.gewu.platform.worker.ingress.BranchTimeline.Action.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.InMemoryJournal;
import io.gewu.platform.worker.commit.PartitionJournal;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.*;
import java.util.*;
import java.util.function.BiFunction;

class ManagedTimeSamples {
  static Identity id(String name) { return new Identity(name); }
  static final Identity A = id("A"), B = id("B"), LEFT = id("left"), RIGHT = id("right");
  static final Identity SLOT = id("hold"), POINT = id("temperature"), VERSION = id("managed-test");
  static final PackageDigest DIGEST = PackageDigest.ofBytes("sample".getBytes(UTF_8));
  static final Partition TARGET = new Partition(id("space"), id("run"), id("v2"), id("compute"), id("p0"));
  static final RuntimeCommit.Partition PARTITION = new RuntimeCommit.Partition(TARGET.spaceId(), TARGET.runScope(),
      TARGET.version(), TARGET.stageId(), TARGET.partitionId());
  static final StreamRef REF = new StreamRef(TARGET.spaceId(), id("source"), id("temperature"),
      new Revision("1"), new Revision("2"));
  static final DataStreamContract STREAM = new DataStreamContract(1, REF,
      List.of(new PointField("properties.temperature", POINT, INT32, "℃")));
  static final Limits LIMITS = new Limits(4, 50, 500000, 120000, 64, 100, 100);
  static final Set<String> AVAILABLE = new HashSet<>(Set.of("KEYED_STATE_V1", "SAMPLING_GROUP_V1"));
  static {
    for (var entry : ManagedProfile.Entry.values())
      for (var clocks : ManagedProfile.Clocks.values())
        AVAILABLE.add(new ManagedProfile(entry, clocks, Set.of(ManagedProfile.Storage.VALUE)).capability());
  }

  static Route route(Identity branchId, Identity key, Mode mode, Policy policy, Identity... nodes) {
    var progress = policy == Policy.STRICT ? ProgressSource.VERIFIED_MARKER : ProgressSource.NONE;
    var branch = new IngressBranch(REF, branchId, key, policy, progress, 0, 120000,
        List.of(new IngressBranch.Input(new IngressBranch.Lane(0, key), List.of(POINT))));
    return new Route(branch, mode, List.of(nodes), time -> {
      long start = Math.floorDiv(time, 10000) * 10000;
      return new RuntimeWindow(2, branchId, start, start + 10000, policy, progress, null, null);
    });
  }

  /** 按真实入口接管、编码、交接。默认使用内存日志，独占 Kafka 专项另传日志会话。 */
  static final class Source implements AutoCloseable {
    final IngressRun run;
    final PartitionJournal journal;
    long now;
    long position;
    long sequence;

    Source(Route... routes) {
      this(1, (plan, permit) -> new InMemoryJournal().open(plan.start(), plan.version(), permit), routes);
    }

    Source(int epoch, BiFunction<Subscription, Permit, PartitionJournal> open, Route... routes) {
      var in = new Partition(TARGET.spaceId(), TARGET.runScope(), TARGET.version(), id("ingress"), id("read"));
      var plan = Subscription.timed(new Key(STREAM, DIGEST, id("live")), in, Map.of(0, 0L),
          TARGET.stageId(), Arrays.stream(routes).map(Route::branch).toList());
      var permit = new Permit(in, epoch, id("permit-" + epoch));
      journal = open.apply(plan, permit);
      run = new IngressRun(plan, (s,r,v,t,k) -> TARGET.partitionId(), (s,p) -> {}, permit,
          journal, (s,p,c) -> {}, new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return Instant.ofEpochMilli(now); }
          });
    }

    Event next() { return run.input(TARGET, position++).orElseThrow(); }

    @Override public void close() { journal.close(); }

    Event sample(Identity device, long at, long time, int temperature) {
      now = at;
      var request = run.request(0);
      String raw = """
          {"deviceId":"%s","timestamp":%d,"properties":{"temperature":%d}}
          """.formatted(device.value(), time, temperature);
      var read = new Read(request.cursor(), request.cursor().from(), raw, now);
      assertTrue(request.commit(read, b -> {}));
      return next();
    }

    Event progress(long time) {
      now = time;
      var proof = new Proof(new IngressBranch.Lane(0, A), ++sequence, run.next().get(0), time);
      run.control(new Control(REF, PROGRESS, List.of(proof), null, null, null), b -> {});
      return next();
    }

    Event cutoff(Identity branch, long time) {
      now = time + 10;
      run.control(new Control(REF, CUTOFF, List.of(), branch, time, time), b -> {});
      return next();
    }
  }

  static OutputRecord value(PublicValue key, long time, int value) {
    var stamp = new TimestampValue(Math.floorDiv(time, 1000), Math.floorMod(time, 1000) * 1000000);
    return new OutputRecord("sample", key, stamp, new ObjectValue(Map.of("value", new Int32Value(value))),
        Quality.unknown(), new RecordChange.Append());
  }

  static int number(OutputRecord record) { return ((Int32Value) record.payload().values().get("value")).value(); }

  static List<InputEvent> decode(Frame frame) {
    var position = frame.reading().report().position();
    var raw = new String(PartitionUpdate.decode(frame.source()), UTF_8);
    var row = new DataStreamJsonCodec().parse(STREAM, position.partition(), position.position(), raw).get(0);
    var value = value(new TextValue(row.deviceId().value()), row.timestampMillis(), ((Int32Value) row.value()).value());
    var event = new EventRecord(SamplingEventJsonCodec.sampleGroupId(frame.sample()), value, Map.of());
    return List.of(new InputEvent("in", event));
  }

  interface Logic {
    void accept(OperatorContext context, StateAccess.ValueState state, OutputRecord input,
                TimerEventV2 timer, OutputCollector out);
  }

  static class Probe implements Operator, TimerAwareV2 {
    private final OperatorContext context;
    private final Logic logic;
    private final StateDescriptor descriptor;
    private StateAccess.ValueState state;

    Probe(OperatorContext context, StateDescriptor descriptor, Logic logic) {
      this.context = context;
      this.descriptor = descriptor;
      this.logic = logic;
    }
    @Override public void open() { state = context.state().value(descriptor); }
    @Override public void close() { state = null; }
    @Override public void onEvent(InputEvent event, OutputCollector out) {
      logic.accept(context, state, event.event().value(), null, out);
    }
    @Override public void onTimerV2(TimerEventV2 timer, OutputCollector out) {
      logic.accept(context, state, null, timer, out);
    }
  }

  static final class GroupProbe extends Probe implements SamplingGroupOperator {
    GroupProbe(OperatorContext context, StateDescriptor descriptor, Logic logic) { super(context, descriptor, logic); }
    @Override public void onEvent(InputEvent event, OutputCollector out) { fail("group only"); }
    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector out) {
      assertEquals(SamplingEventJsonCodec.sampleGroupId(group.sampling()), group.groupId());
      super.onEvent(group.inputs().get(0), out);
    }
  }

  static Binding binding(Identity id, ManagedProfile.Clocks clocks, boolean group, Logic logic) {
    var profile = new ManagedProfile(group ? ManagedProfile.Entry.SAMPLING_GROUP : ManagedProfile.Entry.EVENT,
        clocks, Set.of(ManagedProfile.Storage.VALUE));
    var caps = new HashSet<>(Set.of("KEYED_STATE_V1", profile.capability()));
    if (group) caps.add("SAMPLING_GROUP_V1");
    var key = new KeySemantics("unit", List.of("id"), id("text"));
    var requirements = new NodeRequirements(new NodeRequirements.Partition(id("unit"), key),
        new NodeRequirements.Time(TimeDomain.EVENT_TIME, id("sample-ms"), false, false),
        id("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(ChangeMode.APPEND), id("append"), id("small"));
    var descriptor = new StateDescriptor(id, "latest", StateDescriptor.Kind.VALUE, key, INT32,
        null, null, id("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(64, 1));
    var contract = new EventContract(id("sample"), Set.of("sample"),
        Map.of("value", new EventContract.Field(INT32, true, null, null)), key,
        new TimeSemantics(TimeDomain.EVENT_TIME, "timestamp", 1000000, Map.of()),
        new ChangeSemantics(Set.of(ChangeMode.APPEND), List.of(), false), Set.of("UNKNOWN"));
    var req = new EventRequirement(contract.recordKinds(), contract.changeSemantics().modes(),
        TimeDomain.EVENT_TIME, List.of(), contract.qualityCodes(), false);
    var shape = new PortShape(List.of(
        new PortContract("in", Direction.INPUT, "input", new Cardinality(1, 1), req, OutputRule.NONE, null),
        new PortContract("out", Direction.OUTPUT, "result", new Cardinality(0, 1), req, OutputRule.FIXED, null)));
    var node = new ResolvedNode(id, "test.temperature", DIGEST, new ConfigView(new ObjectValue(Map.of())),
        DIGEST, shape, Map.of("out", contract), List.of(descriptor), requirements, Map.of(), caps, List.of());
    return new Binding(node, (n,c) -> group ? new GroupProbe(c, descriptor, logic) : new Probe(c, descriptor, logic),
        Map.of(), Map.of("in", contract), ManagedTimeSamples::decode,
        a -> a.slot().equals(id("snapshot")) ? Phase.SNAPSHOT : Phase.CLOSE_INTERVAL, d -> fail(d.message()));
  }

  static ManagedTimeHost host(Binding node, Route... plan) {
    return new ManagedTimeHost(PARTITION, LIMITS, AVAILABLE, List.of(node), List.of(plan));
  }
}
