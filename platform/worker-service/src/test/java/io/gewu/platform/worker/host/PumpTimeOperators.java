package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.PumpTestTimeline;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.util.zip.ZipFile;
import tools.jackson.databind.node.ObjectNode;
import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 只装载原包及规划器。直接驱动候选工作集，不构造已确认交接、许可、日志或提交回执。 */
final class PumpTimeOperators {
  private static final Identity RUN = id("test-timeline");
  private static final EventRecordJsonCodec RECORDS = new EventRecordJsonCodec();
  private final PassiveOperatorLoader.OwnedPreparation owner;
  private final OriginalPumpReports input;
  private final PumpTestTimeline timeline;
  private final Map<Identity, DataStreamContract.Reading> latest = new HashMap<>();
  final List<EventRecord> snapshots = new ArrayList<>();
  final List<EventRecord> conditions = new ArrayList<>();
  final List<OutputRecord> groups = new ArrayList<>();
  private final Stateless reading, capture, condition;
  private final Unit window, equal, alarm;
  private final ManagedCallbacks callbacks;
  private final Operator association;
  private ManagedFrame state;

  PumpTimeOperators(OriginalPumpReports input, PumpTestTimeline timeline, Path root,
                    PassiveOperatorLoader.OwnedPreparation owner) throws Exception {
    this.input = input;
    this.timeline = timeline;
    this.owner = owner;
    var assets = input.temperature;
    var members = new TreeMap<String, PublicValue>();
    assets.members().forEach(m -> members.put(m.value(), new Int32Value(1)));
    var relation = new ResourceSnapshot(id("unit-members"), ResourceSnapshot.Kind.RELATION,
        assets.ref().contentDigest(), new ObjectValue(Map.of("group", new TextValue(assets.ref().groupId().value()),
            "members", new ObjectValue(members))), Set.of("readMembers"));

    var windows = new FixtureCatalog(root, EventGraphFixture.AVAILABLE, "event");
    reading = new Stateless(load(windows, "source", "window-aggregation", "window-reading", "{}", null, null));
    window = load(windows, "window", "window-aggregation", "window-statistics",
        config("window-statistics"), null, "source");
    equal = load(windows, "equal", "window-aggregation", "same-window", config("same-window"), relation, "window");

    var alarms = new FixtureCatalog(root, AlarmGraphFixture.AVAILABLE, "group-temperature-snapshot");
    var forms = JSON.readTree(Files.readString(Path.of("../workbench-service/src/main/resources/graph/scenario-forms.json")))
        .required("ALARM");
    capture = new Stateless(load(alarms, "source", "sustained-alarm", "group-temperature-snapshot", "{}", null, null));
    condition = new Stateless(load(alarms, "condition", "condition-routing", "named-condition",
        forms.get(0).required("config").toString(), null, "source"));
    alarm = load(alarms, "sustained-alarm", "sustained-alarm", "sustained-alarm",
        forms.get(1).required("config").toString(), null, "condition");

    // 同窗关联只接收真实成员输出，直接调用 SDK 单键回调，不冒充跨分区提交。
    callbacks = new ManagedCallbacks(equal.partition(), equal.node(), EventGraphFixture.AVAILABLE,
        equal.spec.resourceSnapshots(), new AssociationHost());
    state = callbacks.empty(new RuntimeCommit.BusinessKey(equal.domain(), assets.ref().groupId()));
    association = open(equal, callbacks.context());
  }

  private String config(String name) throws Exception {
    var path = EXAMPLES.resolve("window-aggregation/package/" + name + ".example.json");
    var config = (ObjectNode) JSON.readTree(Files.readString(path));
    config.put("observedFromMillis", input.base);
    ((ObjectNode) config.required("window")).put("startMillis", Long.toString(input.base))
        .put("endMillis", Long.toString(input.base + 60000));
    return config.toString();
  }

  private record Unit(ExecutionPlan.NodeSpec spec, OperatorFactory factory) {
    ResolvedNode node() { return spec.resolved(); }
    Identity domain() { return node().requirements().partition().keyDomain(); }
    EventContract out() { return node().outputContracts().get("out"); }
    RuntimeCommit.Partition partition() {
      return new RuntimeCommit.Partition(SPACE, RUN, id("v1"), node().nodeId(), id("p0"));
    }
  }

  private Unit load(FixtureCatalog catalog, String name, String module, String archive, String raw,
                    ResourceSnapshot resource, String upstream) throws Exception {
    var file = EXAMPLES.resolve(module + "/target/packages/" + archive + "-1.0.0.zip");
    catalog.add(name, upstream == null ? Role.SOURCE : Role.OPERATOR, file, raw, resource,
        upstream == null ? Map.of() : Map.of("in", upstream + ".out"), false);
    var spec = catalog.nodes.get(name);
    assertEquals(spec.resolved().packageDigest(), PackageDigest.ofBytes(Files.readAllBytes(file)));
    try (var zip = new ZipFile(file.toFile())) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      assertEquals(spec.resolved().operatorType(), manifest.operatorType());
      return new Unit(spec, PassiveOperatorLoader.factory(zip, manifest.backend(), owner));
    }
  }

  private Operator open(Unit unit, OperatorContext context) throws Exception {
    var loader = unit.factory.getClass().getClassLoader();
    try (var scope = new PluginInvocationScope(loader)) {
      var operator = unit.factory.create(unit.node(), context);
      PassiveOperatorLoader.holdPlugin(operator::close, loader, owner);
      operator.open();
      return operator;
    }
  }

  private final class Stateless {
    final Unit unit;
    final OperatorExecutionContext context;
    final Operator operator;

    Stateless(Unit unit) throws Exception {
      this.unit = unit;
      assertTrue(unit.node().stateDescriptors().isEmpty());
      context = new OperatorExecutionContext(RUN, unit.node());
      operator = open(unit, context);
    }

    EventRecord apply(EventRecord event, long clock) {
      boolean source = unit.spec.role() == Role.SOURCE;
      var rows = new ArrayList<OutputRecord>();
      context.enter(event, new TimestampValue(Math.floorDiv(clock, 1000),
          Math.floorMod(clock, 1000) * 1_000_000), new HashMap<>());
      try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) {
        operator.onEvent(new InputEvent(source ? "connector" : "in", event), (port, row) -> {
          assertEquals("out", port);
          rows.add(row);
        });
      } finally {
        context.exit();
      }
      assertEquals(1, rows.size());
      var value = rows.get(0);
      assertEquals(event.entityKey(), value.entityKey());
      assertEquals(event.eventTime(), value.eventTime());
      assertEquals(event.change(), value.change());
      if (source) assertEquals(event.value(), value);
      var result = source ? event : new EventRecord(
          id(EventStateCodec.digest(List.of(unit.node().packageDigest(), event.eventId())).value()), value, Map.of());
      RECORDS.requireContract(result, unit.out());
      return result;
    }
  }

  Stage windows() {
    return new Stage(window, reading.unit, timeline.windows, EventGraphFixture.AVAILABLE, frame -> {
      var event = TemperatureInput.window(input.temperature, frame, reading.unit.domain());
      return reading.apply(event, frame.recordedAtMillis());
    });
  }

  Stage alarms() {
    return new Stage(alarm, condition.unit, List.of(timeline.alarm), AlarmGraphFixture.AVAILABLE, frame -> {
      var row = TemperatureInput.alarm(input.temperature, frame);
      latest.put(row.deviceId(), row);
      var snapshot = GroupTemperatureSnapshot.capture(input.temperature, latest.values(), row.timestampMillis(),
          frame.reading().validForMillis(), snapshots.size() + 1L);
      var original = capture.apply(snapshot, frame.recordedAtMillis());
      snapshots.add(original);
      var result = condition.apply(original, frame.recordedAtMillis());
      conditions.add(result);
      return result;
    });
  }

  /** 每个阶段从头到尾只建立一次。延迟封口时按逻辑截止排空，不能把记录时钟当事件进度。 */
  final class Stage implements AutoCloseable {
    private final ManagedTimeHost host;
    ManagedTimeHost.Snapshot current;
    final List<OutputRecord> outputs = new ArrayList<>();

    Stage(Unit unit, Unit prior, List<IngressBranch> branches, Set<String> capabilities,
          Function<Frame, EventRecord> decode) {
      var binding = new ManagedTimeHost.Binding(unit.node(), unit.factory, unit.spec.resourceSnapshots(),
          Map.of("in", prior.out()), frame -> List.of(new InputEvent("in", decode.apply(frame))),
          action -> RuntimeWindow.Phase.CLOSE_INTERVAL, d -> { throw new AssertionError(d.code()); });
      var routes = branches.stream().map(branch -> new ManagedTimeHost.Route(branch, ManagedTimeHost.Mode.ORDERED,
          List.of(unit.node().nodeId()), at -> {
            long start = at - Math.floorMod(at - input.base, 60000L);
            return new RuntimeWindow(RuntimeMessage.VERSION, branch.branchId(), start, start + 60000,
                branch.policy(), branch.progress(), null, null);
          })).toList();
      var limits = new ManagedTimeHost.Limits(branches.size(), 32, 524288, 60000, 128, 4096, 1024);
      host = new ManagedTimeHost(unit.partition(), limits, capabilities, List.of(binding), routes);
      current = host.empty();
    }

    List<ManagedTimeHost.Emission> accept(Frame frame) {
      boolean data = frame.action() == Action.DATA;
      long offset = data ? frame.reading().report().position().position() : frame.takeoverSeq();
      var item = data ? SamplingEventJsonCodec.sampleGroupId(frame.sample()) : id("control-" + frame.takeoverSeq());
      var trigger = new ResultDelivery.Trigger(input.stream.ref().sourceInstanceId(), input.partition, offset,
          item, frame.subject());
      var event = new PartitionScheduler.Event(frame.takeoverSeq(), PartitionBatch.Kind.INPUT,
          trigger, PartitionUpdate.encode(EventStateCodec.bytes(frame)));
      var result = host.apply(current, event);
      assertEquals(data ? ManagedTimeHost.Decision.BUFFERED : ManagedTimeHost.Decision.CONTROL, result.decision());
      if (frame.marker() == null) assertTrue(result.outputs().isEmpty());
      current = result.state();
      result.outputs().forEach(row -> {
        assertEquals("out", row.port());
        outputs.add(row.value());
      });
      return result.outputs();
    }

    @Override public void close() { host.close(); }
  }

  void associate(ManagedTimeHost.Emission member, long clock) {
    var event = new EventRecord(member.trigger(), member.value(), Map.of());
    RECORDS.requireContract(event, window.out());
    try (var scope = new PluginInvocationScope(association.getClass().getClassLoader())) {
      state = callbacks.onEvent(state, new ManagedCallbacks.Observation(clock, null, null),
          association, new InputEvent("in", event), (port, value) -> {
            assertEquals("out", port);
            RECORDS.requireContract(new EventRecord(member.trigger(), value, Map.of()), equal.out());
            groups.add(value);
          });
    }
  }

  private static final class AssociationHost implements ManagedCallbacks.Host {
    private final PublicValueJsonCodec codec = new PublicValueJsonCodec();
    @Override public long encodedBytes(PublicValue value, ValueType schema) {
      return (schema == null ? codec.encodeTagged(value) : codec.encodeCanonical(value, schema)).getBytes(UTF_8).length;
    }
    @Override public RuntimeWindow windowFor(long millis, Identity branch) { throw new AssertionError(branch); }
    @Override public void diagnose(Diagnostic diagnostic) { throw new AssertionError(diagnostic.code()); }
  }
}
