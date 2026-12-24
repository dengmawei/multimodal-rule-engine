package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.InMemoryJournal;
import io.gewu.platform.worker.commit.PointStream;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.publication.PublicationPolicy;
import io.gewu.platform.worker.publication.PublicationPolicy.Status;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 读取本轮实际 ZIP，在独立加载器内执行生产包。时钟、授权资源和上游结果由测试提供。 */
class OutputBranchesIT {
  private static final Path ROOT = Path.of("../operator-examples/result-output");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Partition PART = new Partition(id("demo-output"), id("run"), id("v1"), id("publish"), id("p0"));
  private static final ValueType DECIMAL = new ValueType.DecimalType(8, 2);
  private static final Identity PERIOD = id("period");
  private static final Identity FRESH = id("fresh");
  private final List<OutputBranches.Branch> nodes = new ArrayList<>();
  private final Map<Identity, PublicationPolicy.State> states = new HashMap<>();
  private final List<Step> steps = new ArrayList<>();
  private final List<PartitionUpdate.Output> http = new ArrayList<>();
  private final List<JsonNode> points = new ArrayList<>();
  private final InputContracts.Binding row = edge("ROW", Map.of(
      "delta", new EventContract.Field(new ValueType.NullableType(DECIMAL), true, "MPa", null),
      "remark", new EventContract.Field(ValueType.Primitive.STRING, true, null, null)));
  private PassiveOperatorLoader.OwnedPreparation owned;
  private OperatorFactory factory;
  private PackageDigest digest;
  private OutputBranches branches;
  private long position;
  private Boundary head;

  @BeforeEach void load(@TempDir Path root) throws Exception {
    var archive = ROOT.resolve("target/result-output.zip");
    digest = PackageDigest.ofBytes(Files.readAllBytes(archive));
    head = new Boundary(PART, 0, 0, digest);
    owned = new PassiveOperatorLoader.OwnedPreparation(Files.createDirectory(root.resolve("output")));
    try (var zip = new ZipFile(archive.toFile())) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      assertEquals("gewu-result-output", manifest.packageId());
      assertEquals("1.0.0", manifest.packageVersion());
      factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owned);
      assertEquals(manifest.backend().plannerClass(), factory.getClass().getName());
    }
  }

  @AfterEach void close() throws Exception {
    try (var resources = owned) {
      for (var node : nodes) node.sink().close();
    }
  }

  private static Identity id(String name) { return new Identity(name); }

  private static InputContracts.Binding edge(String kind, Map<String, EventContract.Field> fields) {
    var contract = new EventContract(id("sample"), Set.of(kind), fields,
        new EventContract.KeySemantics("pump", List.of("entityKey"), id("text")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false),
        Set.of("ORIGINAL_VALID"));
    return new InputContracts.Binding(id("edge"), id("calculate"), "difference", contract);
  }

  private void add(InputContracts.Binding input, String node, String config, String description) throws Exception {
    var codec = new ConfigurationJsonCodec();
    var document = codec.canonicalize(config);
    var view = new ConfigView(document.value());
    var target = id(((TextValue) view.field("target").value()).value());
    var resource = codec.canonicalize(description);
    var binding = new ResourceSnapshot(target, ResourceSnapshot.Kind.EXTERNAL_RESOURCE, resource.fingerprint(),
        resource.value(), Set.of(node.equals("point") ? "point.write" : "result.publish"));
    var context = new ResolveContext(id(node), new Revision("1"), Map.of(target, binding),
        Set.of("PORT_DISCOVERY_V1"), new ResolveContext.Binding(digest, "gewu.result.publish", document.fingerprint()));
    var planner = (OperatorPlanner) factory;
    assertTrue(planner.validateConfig(view).valid());
    var resolved = planner.resolve(context, view, new InputContracts(Map.of("result", List.of(input))));
    String frozen = ResolvedNodeJson.writeStageExchange(new ResolvedNodeJson.StageExchangeNode(resolved, context.resources()));
    var restored = ResolvedNodeJson.readStageExchange(frozen);
    assertEquals(resolved, restored.resolved());
    assertEquals(digest, restored.resolved().packageDigest());
    var name = input.upstreamPortId().equals("row") ? "derived-" + node : node;
    Files.writeString(Files.createDirectories(Path.of("target/output-plans")).resolve(name + ".json"), frozen);

    var host = new OperatorExecutionContext(PART.runScope(), restored.resolved(), restored.resources());
    var sink = (ReceiptOutput) factory.create(restored.resolved(), host);
    sink.open();
    nodes.add(new OutputBranches.Branch(resolved, binding, sink));
  }

  private void start(InputContracts.Binding edge) {
    branches = new OutputBranches(PART, edge, nodes);
    for (var node : nodes) states.put(node.node().nodeId(), branches.policy(node.node().nodeId()).initial());
  }

  private void rows() throws Exception {
    for (var target : JSON.readTree(Files.readString(ROOT.resolve("examples/targets.json"))))
      add(row, target.get("node").stringValue(), target.get("config").toString(), target.get("resource").toString());
    start(row);
  }

  private static Result result(int offset) {
    var trigger = new Trigger(id("demo-source"), 0, offset, id("sample-" + offset), id("P101"));
    return new Result(PART.spaceId(), PART.runScope(), id("calculate"), trigger, id("difference"), 0);
  }

  private static EventRecord event(int offset, int seconds, String kind, ObjectValue fields) {
    return new EventRecord(result(offset).outputId(), new OutputRecord(kind, new TextValue("P101"),
        new TimestampValue(seconds, 0), fields, new Quality(Set.of("ORIGINAL_VALID"), null, List.of()),
        new RecordChange.Append()), Map.of());
  }

  private static EventRecord reading(int offset, int second, String value) {
    return event(offset, second, "ROW", new ObjectValue(Map.of(
        "delta", value == null ? NullValue.INSTANCE : new DecimalValue(new BigDecimal(value)),
        "remark", new TextValue("observation-" + offset))));
  }

  private OutputBranches.Candidate input(int offset, EventRecord event, long clock) {
    var candidate = branches.accept(states, result(offset), event, clock);
    if (candidate.changes().isEmpty()) return candidate;
    capture(new Step(position++, Kind.INPUT, result(offset).trigger(),
        PartitionUpdate.encode(new EventRecordJsonCodec().encode(event).getBytes(UTF_8)),
        candidate.changes(), candidate.points(), List.of(), candidate.deliveries()));
    return candidate;
  }

  private PublicationPolicy.Decision tick(Identity node, int second) {
    var policy = branches.policy(node);
    long time = second * 1000L;
    var decision = policy.tick(states.get(node), time);
    if (!decision.changes().isEmpty())
      capture(new Step(position, Kind.TIMER, policy.timer(time), PartitionUpdate.encode(Long.toString(time).getBytes(UTF_8)),
          decision.changes(), decision.points(), List.of(), decision.deliveries()));
    return decision;
  }

  /** 模拟每步提交成功后从变更恢复。分区批次做真实契约校验与编解码，不连接 Kafka。 */
  private void capture(Step step) {
    steps.add(step);
    var batch = new PartitionBatch(new Permit(PART, 1, id("permit")),
        head, id("attempt-" + steps.size()), id("publication-v1"), List.of(step));
    var copy = WorkerPreparationCodec.read(WorkerPreparationCodec.write(batch).getBytes(UTF_8), PartitionBatch.class);
    assertEquals(batch.reference(), copy.reference());
    head = copy.reference().result();
    var restored = copy.steps().get(0);
    for (var change : restored.changes())
      states.put(change.node(), branches.policy(change.node()).restore(change));
    http.addAll(restored.deliveries());
    for (var point : restored.points()) points.add(JSON.readTree(PartitionUpdate.decode(point.payload())));
  }

  private static JsonNode body(PartitionUpdate.Output output) {
    return JSON.readTree(PartitionUpdate.decode(output.payload()));
  }

  private List<String> values(String target) {
    return http.stream().filter(out -> out.delivery().target().targetId().value().equals("demo-" + target))
        .map(out -> body(out).at("/fields/dp").stringValue()).toList();
  }

  @Test void pressureClockAndFrozenResponsibilities() throws Exception {
    rows();
    assertEquals(Status.NO_VALUE, tick(PERIOD, 0).status());
    assertTrue(http.isEmpty());
    input(2, reading(2, 1, "0.65"), 1000);
    input(4, reading(4, 3, "0.80"), 3000);
    input(5, reading(5, 4, "0.75"), 4000);
    assertTrue(input(5, reading(5, 4, "0.75"), 4000).changes().isEmpty());
    assertThrows(IllegalArgumentException.class, () -> input(5, reading(5, 4, "0.76"), 4000));
    var first = tick(PERIOD, 5).deliveries().get(0);
    assertEquals(Status.DUPLICATE, tick(PERIOD, 5).status());
    tick(FRESH, 5);
    input(6, reading(6, 6, "0.75"), 6000);
    input(7, reading(7, 8, "0.85"), 8000);
    var second = tick(PERIOD, 10).deliveries().get(0);
    tick(FRESH, 10);

    assertEquals(List.of("0.65", "0.80", "0.75", "0.75", "0.85"), values("each"));
    assertEquals(List.of("0.65", "0.80", "0.75", "0.85"), values("change"));
    assertEquals(List.of("0.75", "0.85"), values("period"));
    assertEquals(values("each"), points.stream().map(p -> p.at("/fields/dp").stringValue()).toList());
    assertEquals(5, points.stream().map(p -> p.get("updateId")).distinct().count());
    assertEquals(4, body(first).at("/eventTime/epochSeconds").intValue());
    assertEquals(5000, body(first).get("plannedAt").intValue());
    assertEquals(8, body(second).at("/eventTime/epochSeconds").intValue());
    assertEquals(10000, body(second).get("plannedAt").intValue());
    assertEquals("MPa", body(first).at("/units/dp").stringValue());
    assertEquals(result(5).outputId().value(), body(first).get("outputId").stringValue());
    assertEquals(http.get(0).delivery().result(), http.get(1).delivery().result());
    assertNotEquals(http.get(0).delivery().effectId(), http.get(1).delivery().effectId());

    var repeated = tick(PERIOD, 15).deliveries().get(0);
    assertEquals(8, body(repeated).at("/eventTime/epochSeconds").intValue());
    assertEquals(15000, body(repeated).get("plannedAt").intValue());
    assertNotEquals(second.delivery().effectId(), repeated.delivery().effectId());
    assertEquals(Status.NO_NEW_RESULT, tick(FRESH, 15).status());
    assertEquals(5, points.size());
    assertEquals("0.75", body(first).at("/fields/dp").stringValue());
    assertThrows(IllegalArgumentException.class, () -> new PartitionUpdate.Output(first.delivery(), second.payload()));
    assertThrows(IllegalArgumentException.class, () -> branches.policy(PERIOD).tick(states.get(FRESH), 20000));
    assertThrows(IllegalArgumentException.class, () -> branches.policy(PERIOD).tick(states.get(PERIOD), 15500));
    Files.writeString(Path.of("target/output-plans/clock.json"), WorkerPreparationCodec.write(steps));
  }

  @Test void invalidationCancelsOnlyAffectedValues() throws Exception {
    rows();
    input(2, reading(2, 1, "0.65"), 1000);
    var expired = branches.policy(PERIOD).invalidate(states.get(PERIOD), result(3), new TimestampValue(2, 0), 2000);
    states.put(PERIOD, expired.state());
    assertEquals(Status.NO_VALUE, tick(PERIOD, 5).status());
    assertEquals(Status.PUBLISHED, tick(FRESH, 5).status());
    input(4, reading(4, 6, null), 6000);
    input(5, reading(5, 7, null), 7000);
    assertEquals(Status.NO_VALUE, tick(FRESH, 10).status());
    assertEquals(2, points.size());
    assertEquals("INVALIDATED", points.get(1).get("kind").stringValue());
    assertFalse(points.get(1).has("fields"));
    input(6, reading(6, 11, "0.65"), 11000);
    assertEquals(List.of("0.65", "0.65"), values("change"));
    assertThrows(IllegalArgumentException.class, () -> tick(PERIOD, 0));
  }

  @Test void pointStreamConsumesPackageOutputAndActualInvalidationCause() throws Exception {
    rows();
    var owner = new Permit(PART, 1, id("permit"));
    var version = id("publication-v1");
    var point = new MultiRoleSnapshot.BusinessPointKey(PART.spaceId(), id("P101"), id("dp"));
    var inlet = new MultiRoleSnapshot.BusinessPointKey(PART.spaceId(), id("P101"), id("inlet"));
    var binding = new PointStream.Binding(id("demo-point"), point, new Revision("7"),
        id("point"), "dp", 15000, Set.of(inlet));
    try (var journal = new InMemoryJournal().open(head, version, owner)) {
      var stream = journal.trackPoints(owner, List.of(binding), new PointStream.Access() {
        public void requireWrite(Permit permit, PointStream.Binding b) { assertEquals(binding, b); }
        public void requireRead(Permit permit, PointStream.Binding b, Identity id) { assertEquals(binding, b); }
      });
      input(2, reading(2, 1, "0.65"), 1000);
      var invalid = branches.policy(id("point")).invalidate(states.get(id("point")), result(3),
          new TimestampValue(3, 0), 3000, id("SOURCE_DOWN"), inlet);
      capture(new Step(position++, Kind.INPUT, result(3).trigger(), PartitionUpdate.encode(new byte[0]),
          invalid.changes(), invalid.points(), List.of(), List.of()));
      var batch = journal.preparePoints(new PartitionBatch(owner, journal.head(), id("both"), version, steps));
      journal.submit(batch);
      var events = stream.read(point, id("reader"), journal.head(), 0, 10).events();
      assertEquals(2, events.size());
      assertEquals("0.65", events.get(0).value());
      assertEquals("SOURCE_DOWN", events.get(1).invalidReason());
      assertEquals(inlet, events.get(1).cause());
      assertEquals(events.get(0).sampleTime(), events.get(1).sampleTime());
      assertEquals(steps.get(0).deliveries(), batch.steps().get(0).deliveries());
      assertTrue(batch.steps().get(1).deliveries().isEmpty());
    }
  }

  @Test void rejectForeignInputOrIntentBeforeChangingState() throws Exception {
    rows();
    var policy = branches.policy(PERIOD);
    var state = policy.initial();
    var event = reading(2, 1, "0.65");
    var foreign = new Result(id("foreign"), PART.runScope(), id("calculate"),
        result(2).trigger(), id("difference"), 0);
    assertEquals("OUTPUT_RESULT_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> policy.accept(state, foreign, event, 1000, () -> fail("foreign event reached sink"))).getMessage());
    assertEquals("OUTPUT_INTENT_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> policy.accept(state, result(2), event, 1000,
            () -> new ReceiptOutput.Intent(PART.version(), id("other"), new Revision("7"), event))).getMessage());
    assertEquals(Status.NO_VALUE, policy.tick(state, 5000).status());
    assertThrows(IllegalArgumentException.class, () -> new OutputBranches(PART, row,
        List.of(nodes.get(0), nodes.get(0))));
  }

  @Test void derivedRowKeepsBothFieldAndResultTimes() throws Exception {
    var times = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
        "field", new ValueType.FieldSpec(ValueType.Primitive.STRING, true),
        "at", new ValueType.FieldSpec(ValueType.Primitive.TIMESTAMP, true))));
    var fields = Map.of(
        "dp", new EventContract.Field(new ValueType.NullableType(ValueType.Primitive.FLOAT64), true, "MPa", null),
        "fieldTimes", new EventContract.Field(times, true, null, null));
    var source = new InputContracts.Binding(id("edge"), id("calculate"), "row",
        new EventContract(id("row"), Set.of("ROW"), fields,
            new EventContract.KeySemantics("asset", List.of("entityKey"), id("text")),
            new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
            new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false),
            Set.of("DERIVED", "ORIGINAL_VALID")));
    for (var target : JSON.readTree(Files.readString(ROOT.resolve("examples/targets.json")))) {
      String node = target.get("node").stringValue();
      if (!Set.of("point", "period").contains(node)) continue;
      add(source, node, target.get("config").toString().replace("difference", "row")
              .replace("delta", "dp").replace("DECIMAL:8:2", "FLOAT64"),
          target.get("resource").toString().replace("DECIMAL:8:2", "FLOAT64"));
    }
    start(source);
    var result = new Result(PART.spaceId(), PART.runScope(), id("calculate"), result(2).trigger(), id("row"), 0);
    var original = new ObjectValue(Map.of("field", new TextValue("dp"), "at", new TimestampValue(2, 0)));
    var payload = new ObjectValue(Map.of("dp", new Float64Value(0.70), "fieldTimes", new ListValue(List.of(original))));
    var event = new EventRecord(result.outputId(), new OutputRecord("ROW", new TextValue("P101"),
        new TimestampValue(4, 0), payload, new Quality(Set.of("DERIVED"), null, List.of()),
        new RecordChange.Append()), Map.of());
    var candidate = branches.accept(states, result, event, 4000);
    var point = JSON.readTree(PartitionUpdate.decode(candidate.points().get(0).payload()));
    assertEquals(2, point.at("/eventTime/epochSeconds").intValue());
    assertEquals(4, point.at("/resultTime/epochSeconds").intValue());
    var policy = branches.policy(PERIOD);
    var restored = policy.restore(candidate.decisions().get(PERIOD).changes().get(0));
    var body = body(policy.tick(restored, 5000).deliveries().get(0));
    assertEquals(4, body.at("/eventTime/epochSeconds").intValue());
    assertEquals(2, body.at("/fieldTimes/dp/epochSeconds").intValue());
    assertEquals(0.70, body.at("/fields/dp").doubleValue());
  }

  @Test void unresolvedAttemptCannotReplaceOrRecomputePayload() throws Exception {
    rows();
    var candidate = input(2, reading(2, 1, "0.65"), 1000);
    var output = candidate.deliveries().get(0);
    var delivery = output.delivery();
    var writer = new Permit(PART, 1, id("permit"));
    var start = new Boundary(PART, 0, 0, digest);
    var source = steps.get(0).source();
    var input = new Input(0, 1, result(2).trigger(), PackageDigest.ofBytes(PartitionUpdate.decode(source)));
    var delta = PartitionUpdate.encode(WorkerPreparationCodec.write(candidate.changes()).getBytes(UTF_8));
    var frame = new PartitionUpdate(input, source, delta,
        candidate.deliveries()).prepare(writer, start).frame();
    var authority = new Authority(frame.reference(), writer);
    var proof = new Confirmation(frame.reference(), frame.reference());
    var bytes = PartitionUpdate.decode(output.payload());
    var unknown = frame.reserveDelivery(authority, writer, proof, delivery.pending(), bytes);
    assertEquals(unknown, unknown.reconcile(new Inquiry(unknown.attempt(), Finding.UNKNOWN, null)));
    assertThrows(IllegalStateException.class, () -> frame.reserveDelivery(authority, writer, proof, unknown, bytes));
    var pending = unknown.reconcile(new Inquiry(unknown.attempt(), Finding.NOT_APPLIED, null));
    assertThrows(IllegalArgumentException.class, () -> frame.reserveDelivery(authority, writer, proof,
        pending, PartitionUpdate.decode(candidate.deliveries().get(1).payload())));
    var retry = frame.reserveDelivery(authority, writer, proof, pending, bytes);
    assertEquals(unknown.attempt().effectId(), retry.attempt().effectId());
    assertNotEquals(unknown.attempt().attemptId(), retry.attempt().attemptId());
    assertEquals(1, points.size());
  }

  private static final String SPEC = """
      {"type":"MEMBERS","columns":[{"name":"point","type":"STRING"},{"name":"pressure","type":"DECIMAL:8:2"}]}
      """;
  private final InputContracts.Binding collection = edge("COLLECTION", Map.of("members",
      new EventContract.Field(new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
          "point", new ValueType.FieldSpec(ValueType.Primitive.STRING, true),
          "pressure", new ValueType.FieldSpec(DECIMAL, true)))), true, null, null)));

  private void array(String name, int count, int bytes, int interval, boolean supported) throws Exception {
    var config = """
        {"sourceNode":"calculate","sourcePort":"difference","ruleVersion":"v1","structure":"COLLECTION",
         "target":"%s","kind":"HTTP","bindingRevision":"1","publish":"EVERY_RESULT",
         "fields":[{"source":"members","name":"readings","spec":%s}]}
        """.formatted(name, SPEC);
    var resource = """
        {"spaceId":"demo-output","objectId":"P101","bindingRevision":"1","kind":"HTTP",
         "fields":{"readings":%s},"acceptsMembers":%s,"maxMembers":%d,"maxBytes":%d,"minIntervalMillis":%d}
        """.formatted(SPEC, supported, count, bytes, interval);
    add(collection, name, config, resource);
  }

  private EventRecord pair(int offset) {
    var members = new ArrayList<PublicValue>();
    for (var name : List.of("入口", "出口"))
      members.add(new ObjectValue(Map.of("point", new TextValue(name),
          "pressure", new DecimalValue(new BigDecimal("1.20")))));
    return event(offset, offset, "COLLECTION", new ObjectValue(Map.of("members", new ListValue(members))));
  }

  @Test void collectionLimitsRejectWholePayloadAndLeaveOtherTargetsIndependent() throws Exception {
    assertEquals("OUTPUT_ARRAY_UNSUPPORTED", assertThrows(IllegalArgumentException.class,
        () -> array("unauthorized", 2, 500, 100, false)).getMessage());
    array("limited", 1, 500, 100, true);
    array("small", 2, 150, 100, true);
    array("slow", 2, 500, 2000, true);
    array("allowed", 2, 500, 1000, true);
    start(collection);
    var first = input(1, pair(1), 1000);
    assertEquals(Status.MEMBER_LIMIT, first.decisions().get(id("limited")).status());
    assertEquals(Status.BYTE_LIMIT, first.decisions().get(id("small")).status());
    assertEquals(2, first.deliveries().size());

    var next = input(2, pair(2), 2000);
    assertEquals(Status.RATE_LIMIT, next.decisions().get(id("slow")).status());
    assertEquals(1, next.deliveries().size());
    var intact = next.deliveries().get(0);
    assertEquals(id("allowed"), intact.delivery().target().targetId());
    assertEquals(2, body(intact).at("/fields/readings").size());
    assertEquals("出口", body(intact).at("/fields/readings/1/point").stringValue());
    assertEquals(2, input(3, pair(3), 3000).deliveries().size());
    assertTrue(points.isEmpty());
  }
}
