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
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.eventcount.Samples.GROUP;
import static io.gewu.examples.eventcount.Samples.HOUR;
import static io.gewu.platform.worker.ingress.ManagedTimeSamples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 两段真实受管回调。中间只在测试中交接已核对的告警原文，不能代表生产图已支持自动换约。 */
public final class AlarmHandoffProbe {
  private static final Path ROOT = Path.of("target/probes").toAbsolutePath();
  private static final EventRecordJsonCodec CODEC = new EventRecordJsonCodec();
  private static final JsonMapper JSON = JsonMapper.builder().build();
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
    var target = io.gewu.examples.eventcount.Samples.input();
    var mapped = new EventContract(target.contractId(), target.recordKinds(), target.fields(), original.keySemantics(),
        original.timeSemantics(), original.changeSemantics(), original.qualityCodes());
    var consumer = counter.resolve(id("test-handoff"), mapped, COUNT_CAPS);

    List<Emission> events;
    try (var first = condition.material.load(ROOT); var second = alarm.material.load(ROOT)) {
      var evaluator = condition.material.factory(first).create(upstream, null);
      evaluator.open();
      try {
        var factory = alarm.material.factory(second);
        events = alarms(evaluator, factory, producer, judgments);
        assertEquals(events, alarms(evaluator, factory, producer, judgments));
      } finally {
        evaluator.close();
      }
    }
    verifyPair(events);
    count(counter.material, consumer, original, mapped, events, 1);
    count(counter.material, consumer, original, mapped, events, 2);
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
                                       EventContract judgments) throws Exception {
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
         var host = new ManagedTimeHost(PARTITION, LIMITS, Samples.STRICT, List.of(binding), List.of(route))) {
      var state = host.empty();
      for (var sample : JSON.readTree(Samples.SOURCE.toFile()).get("actions")) {
        long at = sample.get("at").asLong() * 1000;
        if (!sample.has("action")) {
          var temp = sample.get("fields").get("temperature");
          var input = source.sample(A, at, sample.get("sample").asLong() * 1000, temp.isNull() ? -999 : temp.asInt());
          var buffered = host.apply(state, input);
          assertEquals(Decision.BUFFERED, buffered.decision());
          state = buffered.state();
          at++;
        }
        var step = host.apply(state, source.progress(at));
        events.addAll(step.outputs());
        state = step.state();
      }
      // 只有上游也已排空到窗尾，计数分支才可按该进度结算。
      var end = host.apply(state, source.progress(HOUR));
      assertTrue(end.outputs().isEmpty());
      assertEquals(HOUR, end.state().branches().get(route.branch().branchId()).closedThrough());
    }
    return events;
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

  /** 传输位置随重投变化。生产者和范围来自冻结节点及运行，告警业务编号原样传递。 */
  private static InputEvent handoff(Emission emission, Identity transport, EventContract original, EventContract mapped) {
    assertEquals("out", emission.port());
    var owner = emission.owner();
    assertEquals(PARTITION.spaceId(), owner.spaceId());
    assertEquals(PARTITION.runScope(), owner.runScope());
    assertEquals(id("sustained-alarm"), owner.nodeId());
    assertEquals(id("groups"), owner.key().domain());
    assertEquals(GROUP, owner.key().value());
    var event = CODEC.decode(CODEC.encode(new EventRecord(emission.trigger(), emission.value(), Map.of())));
    CODEC.requireContract(event, original);
    var values = event.payload().values();
    assertEquals(new TextValue(GROUP.value()), event.entityKey());
    assertEquals(new TextValue(owner.runScope().value()), values.get("runScope"));
    assertFalse(values.containsKey("objectId"));

    // 机组平均温度只能证明机组发生动作，不能把参与泵或机组键作为触发泵。
    var payload = new ObjectValue(Map.of("producerId", new TextValue(owner.nodeId().value()),
        "scopeId", values.get("runScope"), "groupId", event.entityKey(), "objectId", NullValue.INSTANCE,
        "episodeId", values.get("episodeId"), "eventId", values.get("eventId"),
        "transition", values.get("transition"), "effectiveTime", values.get("effectiveTime")));
    var row = new OutputRecord("business-event", event.entityKey(), event.eventTime(), payload, event.quality(), event.change());
    var input = new EventRecord(transport, row, Map.of("alarmTrigger", event.eventId()));
    CODEC.requireContract(input, mapped);
    return new InputEvent("in", input);
  }

  private static void count(Archives.Material material, ResolvedNode node, EventContract original,
                            EventContract mapped, List<Emission> events, int copies) throws Exception {
    var route = ordered(node, "hourly");
    try (var source = new Source(route); var loader = material.load(ROOT)) {
      var binding = new Binding(node, material.factory(loader), Map.of(), Map.of("in", mapped), frame -> {
        int index = number(decode(frame).get(0).event().value());
        var position = frame.reading().report().position();
        return List.of(handoff(events.get(index), id("delivery-" + position.position()), original, mapped));
      }, action -> Phase.CLOSE_INTERVAL, d -> fail(d.message()));
      try (var host = new ManagedTimeHost(PARTITION, LIMITS, COUNT_CAPS, List.of(binding), List.of(route))) {
        var state = host.empty();
        for (int i = 0; i < events.size(); i++) {
          long at = events.get(i).value().eventTime().instant().toEpochMilli();
          for (int n = 0; n < copies; n++) {
            var applied = host.apply(state, source.sample(A, at + n, at, i));
            assertEquals(Decision.BUFFERED, applied.decision());
            state = applied.state();
          }
          var progress = host.apply(state, source.progress(at + 1));
          assertTrue(progress.outputs().isEmpty());
          state = progress.state();
        }
        var result = host.apply(state, source.progress(HOUR));
        assertEquals(1, result.outputs().size());
        var row = result.outputs().get(0).value();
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
  }
}
