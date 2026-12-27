package io.gewu.platform.worker.ingress;

import io.gewu.examples.alarm.Archives;
import io.gewu.examples.alarm.Samples;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PlanningProcess;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.UnaryOperator;
import io.gewu.examples.eventcount.AdmissionCheck;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.eventcount.Samples.GROUP;
import static io.gewu.examples.eventcount.Samples.HOUR;
import static io.gewu.platform.worker.ingress.ManagedTimeSamples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 三段受管回调。边只交接原始输出，端口转换由独立映射包完成。 */
public final class AlarmHandoffProbe {
  private static final Path ROOT = Path.of("target/probes").toAbsolutePath();
  private static final EventRecordJsonCodec CODEC = new EventRecordJsonCodec();
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Set<String> MAPPING_CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME");
  private static final Set<String> COUNT_CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP");

  private record ExactPackage(Path zip, Archives.Material material) {
    String example() { return material.manifest().annotations().get("gewu:example"); }

    static ExactPackage read(String module, String name, String hash) throws Exception {
      var zip = Path.of("..", module, "target/packages", name + "-1.0.0.zip");
      var material = Archives.read(zip);
      assertEquals("sha256:" + hash, material.digest().value());
      assertEquals(name, material.manifest().packageId());
      System.out.println(name + " " + material.digest().value());
      return new ExactPackage(zip, material);
    }

    PlanningWire.Response plan(String config, Identity upstream, EventContract input, Set<String> caps)
        throws Exception {
      var space = PARTITION.spaceId();
      var digest = material.digest();
      var trust = TrustedPluginPolicy.read(new ByteArrayInputStream((space.value() + " " + digest.value()).getBytes(UTF_8)));
      var profile = ValidationProfile.defaults();
      var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 10000);
      var name = material.manifest().packageId();
      var validation = new ValidationContext(id(name), ROOT, () -> false);
      var context = new ResolveContext(id(name), new Revision("1"), Map.of(), caps);
      var limit = Duration.ofSeconds(30);
      try (var prepared = new MaterialPreparer(profile).prepare(
               new PackageMaterial(name, () -> Files.newInputStream(zip), digest), validation);
           var session = planner.prepare(space, prepared, context, config, Defaults.APPLY_DIRECT_LITERALS, validation)) {
        var discovered = session.discover(limit);
        assertEquals("OK", discovered.code(), discovered::toString);
        var edges = new InputContracts(Map.of("in", List.of(new InputContracts.Binding(id("edge"), upstream, "out", input))));
        return session.resolve(edges, limit);
      }
    }

    ResolvedNode resolve(Identity upstream, EventContract input, Set<String> caps) throws Exception {
      var result = plan(example(), upstream, input, caps);
      assertEquals("OK", result.code(), result::toString);
      assertEquals(material.digest(), result.resolved().packageDigest());
      assertEquals(caps, result.resolved().requiredCapabilities());
      return result.resolved();
    }
  }

  public static void main(String[] args) throws Exception {
    var condition = ExactPackage.read("condition-routing", "named-condition",
        "d4d70c753b9fbe597a5ec6efaa1745fc7b2e3334eb5607d9b84114ab7bc00d75");
    var alarm = ExactPackage.read("sustained-alarm", "sustained-alarm",
        "736ca4ef64ba0e7ad5ff1a89d056995f29f51ace1bdb23e2f69b1834b1f4a4c2");
    var bridge = ExactPackage.read("event-count", "alarm-event-mapping",
        "1d6fda173cf7f4232f6482b820ed0c9d00ca6a5b17817c3ac1d90efc3174111d");
    var counter = ExactPackage.read("event-count", "event-count",
        "3907cce89b5abc3b0ff137cedf626dad7ed18e13272685cebcb087cd99fb0b08");
    var upstream = condition.resolve(id("temperature"), Samples.snapshot(), Samples.CONDITIONS);
    var judgments = upstream.outputContracts().get("out");
    var producer = alarm.resolve(upstream.nodeId(), judgments, Samples.STRICT);
    var original = producer.outputContracts().get("out");

    var direct = counter.plan(counter.example(), producer.nodeId(), original, COUNT_CAPS);
    assertEquals("INPUT_EVENT_INCOMPATIBLE", direct.code());
    assertNull(direct.resolved());
    System.out.println("alarm-event -> business-event direct=" + direct.code());
    var wrong = bridge.plan(bridge.example(), id("another-alarm"), original, MAPPING_CAPS);
    assertNull(wrong.resolved());
    assertEquals("NODE_REJECTED", wrong.code(), wrong::toString);
    assertTrue(wrong.diagnostics().stream().anyMatch(d -> "/sourceNodeId".equals(d.location().jsonPointer())), wrong::toString);
    System.out.println("wrong upstream=" + wrong.code() + " /sourceNodeId");
    var mapper = bridge.resolve(producer.nodeId(), original, MAPPING_CAPS);
    var raw = (tools.jackson.databind.node.ObjectNode) JSON.readTree(counter.example());
    ((tools.jackson.databind.node.ObjectNode) raw.get("window")).put("startMillis", "0").put("endMillis", Long.toString(HOUR));
    var config = new ConfigurationJsonCodec().canonicalize(raw.toString()).json();
    var counted = counter.plan(config, mapper.nodeId(), mapper.outputContracts().get("out"), COUNT_CAPS);
    assertEquals("OK", counted.code(), counted::toString);
    var consumer = counted.resolved();
    assertEquals(counter.material.digest(), consumer.packageDigest());
    assertEquals(COUNT_CAPS, consumer.requiredCapabilities());
    var plan = AdmissionCheck.verifyChain(PARTITION.spaceId(), Samples.snapshot(), List.of(upstream, producer, mapper, consumer),
        List.of(condition.example(), alarm.example(), bridge.example(), config));
    System.out.println("admission=OK named-condition -> sustained-alarm -> alarm-event-mapping -> event-count");

    List<Emission> events;
    try (var first = condition.material.load(ROOT); var second = alarm.material.load(ROOT);
         var actions = new CommittedRoute(plan, producer, mapper, ordered(mapper, "hourly"));
         var mapped = new CommittedRoute(plan, mapper, consumer, ordered(consumer, "hourly"))) {
      var evaluator = condition.material.factory(first).create(upstream, null);
      evaluator.open();
      try {
        var factory = alarm.material.factory(second);
        events = alarms(evaluator, factory, producer, judgments, null);
        assertEquals(events, alarms(evaluator, factory, producer, judgments, null));
        var actual = alarms(evaluator, factory, producer, judgments, actions);
        verifyPair(actual);
        var conversions = consume(bridge.material, mapper, producer, actions, mapped);
        verifyMapping(actual, conversions, producer);
        var finalRows = consume(counter.material, consumer, mapper, mapped, null);
        assertEquals(1, finalRows.size());
        verifyCount(consumer, finalRows.get(0).value(), 1);
        System.out.println("ORIGINAL confirmed chain completed");
      } finally {
        evaluator.close();
      }
    }
    verifyPair(events);
    assertEquals("HANDOFF_OWNER", assertThrows(IllegalArgumentException.class,
        () -> relay(events.get(0), mapper, id("wrong"))).getMessage());
    rejectInvalid(bridge.material, mapper, producer, events.get(0));
    // 外部解码器即便自填完全正确的两个字段，宿主也须在调用映射包前拒绝。
    var forged = assertThrows(IllegalArgumentException.class,
        () -> deliver(bridge.material, mapper, producer, events, UnaryOperator.identity(), true));
    assertEquals("MANAGED_UNTRUSTED_SOURCE", forged.getMessage());
    System.out.println("external exact trace=" + forged.getMessage());
    for (int copies : List.of(1, 2)) {
      var sent = new ArrayList<Emission>();
      for (var event : events) sent.addAll(Collections.nCopies(copies, event));
      var mapped = deliver(bridge.material, mapper, producer, sent, UnaryOperator.identity());
      verifyMapping(sent, mapped, producer);
      var results = deliver(counter.material, consumer, mapper, mapped, UnaryOperator.identity());
      assertEquals(1, results.size());
      verifyCount(consumer, results.get(0).value(), copies);
    }
  }

  private static Route ordered(ResolvedNode node, String name) {
    var branch = new IngressBranch(REF, id(name), GROUP, Policy.STRICT, ProgressSource.VERIFIED_MARKER,
        0, 120000, List.of(new IngressBranch.Input(new IngressBranch.Lane(0, A), List.of(POINT))));
    return new Route(branch, Mode.ORDERED, List.of(node.nodeId()), time -> {
      long start = Math.floorDiv(time, HOUR) * HOUR;
      return new RuntimeWindow(2, branch.branchId(), start, start + HOUR, branch.policy(), branch.progress(), null, null);
    });
  }

  private static List<Emission> alarms(Operator evaluator, OperatorFactory factory, ResolvedNode plan,
                                       EventContract judgments, CommittedRoute downstream) throws Exception {
    var route = ordered(plan, "temperature");
    var binding = new Binding(plan, factory, Map.of(), Map.of("in", judgments), frame -> {
      var row = decode(frame).get(0).event().value();
      long at = row.eventTime().epochSeconds();
      int temperature = number(row);
      // 沿用持续告警夹具的有效期、固定成员与缺测编码，缺测在判断前还原。
      var reading = Samples.reading(GROUP.value(), at, temperature == -999 ? null : temperature,
          frame.reading().report().position().position() + 1, at + 120, "D1.D2");
      return List.of(Samples.evaluate(evaluator, reading));
    }, action -> Phase.CLOSE_INTERVAL, d -> fail(d.message()));

    var events = new ArrayList<Emission>();
    try (var source = new Source(route);
         var host = new ManagedTimeHost(downstream == null ? PARTITION : CommittedRoute.partition(plan),
             LIMITS, Samples.STRICT, List.of(binding), List.of(route))) {
      var state = host.empty();
      for (var sample : JSON.readTree(Samples.SOURCE.toFile()).get("actions")) {
        long at = sample.get("at").asLong() * 1000;
        if (!sample.has("action")) {
          var temp = sample.get("fields").get("temperature");
          var input = source.sample(A, at, sample.get("sample").asLong() * 1000, temp.isNull() ? -999 : temp.asInt());
          var buffered = host.apply(state, input);
          if (downstream != null) downstream.commit(input, buffered);
          assertEquals(Decision.BUFFERED, buffered.decision());
          state = buffered.state();
          at++;
        }
        var marker = source.progress(at);
        var step = host.apply(state, marker);
        if (downstream != null) downstream.commit(marker, step);
        events.addAll(step.outputs());
        state = step.state();
      }
      // 只有上游也已排空到窗尾，计数分支才可按该进度结算。
      var last = source.progress(HOUR);
      var end = host.apply(state, last);
      if (downstream != null) downstream.commit(last, end);
      assertTrue(end.outputs().isEmpty());
      assertEquals(HOUR, end.state().branches().get(route.branch().branchId()).closedThrough());
    }
    return events;
  }

  /** 每次收到动作后重开接管日志、加载器与宿主，用同一快照排空严格缓冲。 */
  private static List<Emission> consume(Archives.Material material, ResolvedNode node, ResolvedNode upstream,
                                        CommittedRoute source, CommittedRoute downstream) throws Exception {
    var route = ordered(node, "hourly");
    var results = new ArrayList<Emission>();
    var input = Map.of("in", upstream.outputContracts().get("out"));
    Snapshot state = null;
    int restarts = 0;
    while (source.hasNext()) {
      if (state != null) {
        source.reopen();
        restarts++;
      }
      try (var loader = material.load(ROOT)) {
        var binding = new Binding(node, material.factory(loader), Map.of(), input, source.decoder(),
            action -> Phase.CLOSE_INTERVAL, d -> fail(d.message()));
        try (var host = new ManagedTimeHost(CommittedRoute.partition(node), LIMITS, node.requiredCapabilities(),
            List.of(binding), List.of(route))) {
          if (state == null) state = host.empty();
          while (source.hasNext()) {
            var event = source.next();
            var result = host.apply(state, event);
            if (downstream != null) downstream.commit(event, result);
            state = result.state();
            results.addAll(result.outputs());
            if (result.decision() == Decision.BUFFERED) {
              assertTrue(result.outputs().isEmpty());
              break;
            }
            if (downstream == null && !result.outputs().isEmpty())
              assertEquals(HOUR, state.branches().get(route.branch().branchId()).closedThrough());
          }
        }
      }
    }
    assertEquals(2, restarts);
    assertEquals(HOUR, state.branches().get(route.branch().branchId()).closedThrough());
    return results;
  }

  private static void verifyPair(List<Emission> events) throws Exception {
    assertEquals(2, events.size());
    var expected = Files.readAllLines(Path.of("../sustained-alarm/package/events.csv"));
    assertEquals(3, expected.size());
    for (int i = 0; i < 2; i++) {
      var record = events.get(i).value();
      var values = record.payload().values();
      assertEquals(new TimestampValue(i == 0 ? 110 : 200, 0), record.eventTime());
      assertEquals(record.eventTime(), values.get("effectiveTime"));
      var row = new ArrayList<String>();
      for (String key : expected.get(0).split(",")) {
        var field = values.get(key);
        row.add(field instanceof TextValue t ? t.value() : Long.toString(((TimestampValue) field).epochSeconds()));
      }
      assertEquals(expected.get(i + 1), String.join(",", row));
      System.out.println("U01 " + String.join(",", row));
    }
    var first = events.get(0).value().payload().values();
    var last = events.get(1).value().payload().values();
    assertEquals(first.get("episodeId"), last.get("episodeId"));
    assertNotEquals(first.get("eventId"), last.get("eventId"));
  }

  /** 只按冻结边检查并传输原文，来源取自实际输出所有者，禁止沿用外来 trace。 */
  private static InputEvent relay(Emission emission, ResolvedNode upstream, Identity transport) {
    var owner = emission.owner();
    if (!PARTITION.spaceId().equals(owner.spaceId()) || !PARTITION.runScope().equals(owner.runScope())
        || !PARTITION.stageId().equals(owner.stageId()) || !upstream.nodeId().equals(owner.nodeId())
        || !upstream.requirements().partition().keyDomain().equals(owner.key().domain())
        || !GROUP.equals(owner.key().value()) || !"out".equals(emission.port())
        || !new TextValue(owner.key().value().value()).equals(emission.value().entityKey()))
      throw new IllegalArgumentException("HANDOFF_OWNER");

    var trace = Map.of("sourceNodeId", owner.nodeId(), "sourcePortId", id(emission.port()));
    var event = CODEC.decode(CODEC.encode(new EventRecord(transport, emission.value(), trace)));
    CODEC.requireContract(event, upstream.outputContracts().get(emission.port()));
    return new InputEvent("in", event);
  }

  /** 仅用于隔离测试。在包入口注入原有正反例，独立检验包对来源和动作的判断。正式接管不用该适配器。 */
  private record Isolated(Operator operator, Map<Identity, InputEvent> samples) implements Operator, TimerAwareV2 {
    @Override public void open() { operator.open(); }
    @Override public void close() { operator.close(); }
    @Override public void onTimerV2(TimerEventV2 timer, OutputCollector output) {
      ((TimerAwareV2) operator).onTimerV2(timer, output);
    }
    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var sample = samples.remove(input.event().eventId());
      assertEquals(input.event().value(), sample.event().value());
      operator.onEvent(sample, output);
    }
  }

  private static List<Emission> deliver(Archives.Material material, ResolvedNode node, ResolvedNode upstream,
                                        List<Emission> events, UnaryOperator<InputEvent> fault) throws Exception {
    return deliver(material, node, upstream, events, fault, false);
  }

  /** 位置按次分配。每组同刻输入后重建宿主和包加载器，用提交候选快照续算下一组。 */
  private static List<Emission> deliver(Archives.Material material, ResolvedNode node, ResolvedNode upstream,
                                        List<Emission> events, UnaryOperator<InputEvent> fault,
                                        boolean external) throws Exception {
    var route = ordered(node, "hourly");
    var results = new ArrayList<Emission>();
    Snapshot state = null;
    try (var source = new Source(route)) {
      for (int i = 0; i < events.size();) {
        try (var loader = material.load(ROOT)) {
          var input = Map.of("in", upstream.outputContracts().get("out"));
          var samples = new HashMap<Identity, InputEvent>();
          var factory = material.factory(loader);
          OperatorFactory isolated = (n, context) -> new Isolated(factory.create(n, context), samples);
          var binding = new Binding(node, external ? factory : isolated, Map.of(), input, frame -> {
            int index = number(decode(frame).get(0).event().value());
            var position = frame.reading().report().position();
            var transport = id("delivery-" + position.position());
            var sample = fault.apply(relay(events.get(index), upstream, transport));
            if (external) return List.of(sample);
            assertNull(samples.put(transport, sample));
            return List.of(new InputEvent("in", new EventRecord(transport, sample.event().value(), Map.of())));
          }, action -> Phase.CLOSE_INTERVAL, d -> fail(d.message()));
          try (var host = new ManagedTimeHost(PARTITION, LIMITS, node.requiredCapabilities(),
              List.of(binding), List.of(route))) {
            if (state == null) state = host.empty();
            long at = events.get(i).value().eventTime().instant().toEpochMilli();
            long arrival = at;
            while (i < events.size() && at == events.get(i).value().eventTime().instant().toEpochMilli()) {
              var applied = host.apply(state, source.sample(A, arrival++, at, i++));
              assertEquals(Decision.BUFFERED, applied.decision());
              assertTrue(applied.outputs().isEmpty());
              state = applied.state();
            }
            var progress = host.apply(state, source.progress(at + 1));
            state = progress.state();
            if (node.requiredCapabilities().equals(COUNT_CAPS)) assertTrue(progress.outputs().isEmpty());
            results.addAll(progress.outputs());
            if (i == events.size()) {
              var end = host.apply(state, source.progress(HOUR));
              assertEquals(HOUR, end.state().branches().get(route.branch().branchId()).closedThrough());
              results.addAll(end.outputs());
            }
          }
        }
      }
    }
    return results;
  }

  private static void verifyMapping(List<Emission> alarms, List<Emission> mapped, ResolvedNode producer) {
    assertEquals(alarms.size(), mapped.size());
    for (int i = 0; i < alarms.size(); i++) {
      var before = alarms.get(i).value();
      var after = mapped.get(i).value();
      var values = after.payload().values();
      assertEquals("business-event", after.recordKind());
      assertEquals(before.entityKey(), after.entityKey());
      assertEquals(before.eventTime(), after.eventTime());
      assertEquals(before.change(), after.change());
      assertEquals(before.quality(), after.quality());
      before.payload().values().forEach((k, v) -> assertEquals(v, values.get(k), k));
      assertEquals(before.entityKey(), values.get("groupId"));
      assertEquals(new TextValue(producer.nodeId().value()), values.get("producerId"));
      assertEquals(new TextValue(PARTITION.runScope().value()), values.get("scopeId"));
      assertEquals(NullValue.INSTANCE, values.get("objectId"));
    }
    System.out.println("mapped=" + mapped.size() + " all alarm fields preserved, time=110/200, DERIVED, group=U01, objectId=null");
  }

  private static void rejectInvalid(Archives.Material material, ResolvedNode mapper, ResolvedNode producer,
                                    Emission original) throws Exception {
    for (var trace : List.of(Map.<String, Identity>of(),
        Map.of("sourceNodeId", id("other"), "sourcePortId", id("out")),
        Map.of("sourceNodeId", producer.nodeId(), "sourcePortId", id("other")))) {
      var failure = assertThrows(IllegalArgumentException.class, () ->
          deliver(material, mapper, producer, List.of(original), in -> new InputEvent(in.inputPortId(),
              new EventRecord(in.event().eventId(), in.event().value(), trace))));
      assertEquals("ALARM_MAPPING_SOURCE", failure.getMessage());
    }
    System.out.println("wrong owner=HANDOFF_OWNER, absent source/wrong node/wrong port=ALARM_MAPPING_SOURCE");
    var record = original.value();
    var cases = Map.of("transition", "TRANSITION", "runScope", "SCOPE", "definitionVersion", "DEFINITION/definitionVersion",
        "eventId", "EVENT", "evidenceId", "QUALITY", "effectiveTime", "TIME", "evidenceTime", "TIME");
    for (var name : new TreeSet<>(cases.keySet())) {
      var values = new TreeMap<>(record.payload().values());
      values.put(name, values.get(name) instanceof TimestampValue ? new TimestampValue(111, 0) : new TextValue("wrong"));
      var corrupt = new OutputRecord(record.recordKind(), record.entityKey(), record.eventTime(),
          new ObjectValue(values), record.quality(), record.change());
      var invalid = new Emission(original.owner(), original.trigger(), original.port(), corrupt);
      var error = assertThrows(IllegalArgumentException.class,
          () -> deliver(material, mapper, producer, List.of(invalid), UnaryOperator.identity()));
      assertEquals("ALARM_MAPPING_" + cases.get(name), error.getMessage());
      System.out.println(name + "=" + error.getMessage());
    }
  }

  private static void verifyCount(ResolvedNode node, OutputRecord row, int copies) {
    var values = row.payload().values();
    assertEquals(new TextValue("U01"), row.entityKey());
    assertEquals(new TextValue("FINAL"), values.get("phase"));
    assertEquals(new Int64Value(0), values.get("startMillis"));
    assertEquals(new Int64Value(HOUR), values.get("endMillis"));
    assertEquals(new Int64Value(2L * copies), values.get("inputs"));
    assertEquals(new Int64Value(2L * (copies - 1)), values.get("duplicates"));
    assertEquals(new Int64Value(0), values.get("conflicts"));
    assertEquals(new Int64Value(2), values.get("unique"));
    assertEquals(new Int64Value(2), values.get("transitions"));
    for (String key : List.of("triggers", "recoveries")) {
      assertEquals(new Int64Value(1), values.get(key));
      assertEquals(new TextValue("COMPLETE"), values.get(key + "Status"));
    }
    assertEquals(NullValue.INSTANCE, values.get("pumps"));
    assertEquals(new TextValue("MISSING_OBJECT"), values.get("pumpsStatus"));
    assertEquals(Set.of("UNKNOWN"), row.quality().flags());
    var fields = new TreeMap<String, ValueType.FieldSpec>();
    node.outputContracts().get("out").fields().forEach((name, field) ->
        fields.put(name, new ValueType.FieldSpec(field.type(), field.required())));
    var json = new PublicValueJsonCodec().encodeCanonical(row.payload(), new ValueType.ObjectType(fields));
    System.out.println("copies=" + copies + " quality=" + row.quality().flags() + " " + json);
  }
}
