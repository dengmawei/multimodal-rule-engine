package io.gewu.platform.worker.ingress;

import io.gewu.examples.power.ArchiveTest;
import io.gewu.examples.power.PackageTestSupport;
import io.gewu.examples.power.PowerPlanner;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PlanningProcess;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.BranchTimeline.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 用真实分支编码和宿主缓冲，模拟来源证明与提交切点。未连接持久日志。 */
class PowerHostIT {
  private static Identity id(String value) { return new Identity(value); }
  private static final Identity DEVICE = id("P101"), POINT = id("power"), BRANCH = id("power-stream");
  private static final IngressBranch.Lane LANE = new IngressBranch.Lane(0, DEVICE);
  private static final StreamRef REF = new StreamRef(id("plant"), id("source"), POINT,
      new Revision("1"), new Revision("2"));
  private static final DataStreamContract STREAM = new DataStreamContract(1, REF,
      List.of(new PointField("properties.power", POINT, ValueType.Primitive.INT32, "kW")));
  private static final RuntimeCommit.Partition PARTITION = new RuntimeCommit.Partition(REF.spaceId(),
      id("run"), id("v1"), id("node"), id("p0"));
  private static final Limits LIMITS = new Limits(1, 10, 500000, 1800000, 64, 100, 10);
  private static final Key KEY = new Key(STREAM, PackageDigest.ofBytes(new byte[]{1}), id("test"));
  private BranchTimeline timeline;
  private long seq, cursor, marker;
  @TempDir Path temp;

  @Test void complete() throws Exception { run(900000, "27.500000", 1800000); }
  @Test void gap() throws Exception { run(600000, "25.000000", 1500000); }

  @Test void powerReadingMaterial() throws Exception {
    var zip = PackageTestSupport.assemble(true);
    var digest = PackageDigest.ofBytes(Files.readAllBytes(zip));
    var source = new PackageMaterial(zip.getFileName().toString(), () -> Files.newInputStream(zip), digest);
    var profile = ValidationProfile.defaults();
    var validation = new ValidationContext(id("verify"), temp, () -> false);
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream(("plant " + digest.value()).getBytes(UTF_8)));
    var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 10000);
    var context = new ResolveContext(PowerPlan.SOURCE, new Revision("1"), Map.of(), Set.of("PORT_DISCOVERY_V1"));
    var deadline = Duration.ofSeconds(20);
    try (var material = new MaterialPreparer(profile).prepare(source, validation);
         var session = planner.prepare(REF.spaceId(), material, context, "{}", Defaults.APPLY_DIRECT_LITERALS, validation)) {
      assertEquals("OK", session.discover(deadline).code());
      var result = session.resolve(new InputContracts(Map.of()), deadline);
      assertEquals("OK", result.code());
      assertEquals(Map.of("out", PowerPlanner.input()), result.resolved().outputContracts());
    }
  }

  private Event event(Candidate next, long offset) {
    next.install().run();
    var frame = next.messages().get(0).frame();
    return new Event(seq - 1, PartitionBatch.Kind.INPUT,
        new ResultDelivery.Trigger(REF.sourceInstanceId(), 0, offset, id("item-" + seq), DEVICE),
        BranchTimeline.encode(frame));
  }

  private Event sample(long at, int power) {
    String raw = """
        {"deviceId":"P101","timestamp":%d,"properties":{"power":%d}}
        """.formatted(at, power);
    long received = 2000000 + seq;
    var read = new Read(new Cursor(KEY, 0, cursor), cursor, raw, received);
    return event(timeline.data(read, ++seq, received), cursor++);
  }

  private Event progress(long at) {
    var proof = new Proof(LANE, ++marker, cursor, at);
    var control = new Control(REF, BranchTimeline.Action.PROGRESS, List.of(proof), null, null, null);
    return event(timeline.control(control, ++seq, 2000000 + seq, Map.of(0, cursor)), seq);
  }

  private List<InputEvent> decode(Frame frame) {
    var pos = frame.reading().report().position();
    var raw = new String(PartitionUpdate.decode(frame.source()), UTF_8);
    var row = new DataStreamJsonCodec().parse(STREAM, pos.partition(), pos.position(), raw).get(0);
    var value = BigDecimal.valueOf(((Int32Value) row.value()).value()).setScale(6);
    var id = SamplingEventJsonCodec.sampleGroupId(frame.sample());
    var payload = new ObjectValue(Map.of("field", new TextValue("power"), "sampleId", new TextValue(id.value()),
        "measured", new BooleanValue(true), "value", new DecimalValue(value)));
    var item = new OutputRecord("instantReading", new TextValue(DEVICE.value()),
        new TimestampValue(Math.floorDiv(row.timestampMillis(), 1000),
            Math.floorMod(row.timestampMillis(), 1000) * 1_000_000), payload,
        new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append());
    return List.of(new InputEvent("in", new EventRecord(id, item, Map.of())));
  }

  // 目录和对象存储不在本用例内。信任只对测试空间和当轮 ZIP 生效，包服务按原 Schema 独立解析。
  private void checkMaterial(ResolvedNode node, Set<String> caps, int ttl) throws Exception {
    var zip = Path.of("target/packages/gewu-power-integral-1.0.0.zip");
    var source = new PackageMaterial(zip.getFileName().toString(), () -> Files.newInputStream(zip), node.packageDigest());
    var profile = ValidationProfile.defaults();
    var validation = new ValidationContext(id("verify"), temp, () -> false);
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream(
        ("plant " + node.packageDigest().value()).getBytes(UTF_8)));
    var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 10000);
    var context = new ResolveContext(node.nodeId(), new Revision("1"), Map.of(), caps);
    var deadline = Duration.ofSeconds(20);
    try (var material = new MaterialPreparer(profile).prepare(source, validation)) {
      assertThrows(PackageNodePlanner.ConfigurationRejected.class, () ->
          planner.prepare(REF.spaceId(), material, context, "{}", Defaults.APPLY_DIRECT_LITERALS, validation));
      var raw = """
          {"direction":"IMPORT","validForMillis":%d}
          """.formatted(ttl);
      try (var session = planner.prepare(REF.spaceId(), material, context, raw, Defaults.APPLY_DIRECT_LITERALS, validation)) {
        assertEquals("OK", session.discover(deadline).code());
        var inputs = new InputContracts(Map.of("in", List.of(
            new InputContracts.Binding(id("edge"), id("input"), "out", PowerPlanner.input()))));
        var result = session.resolve(inputs, deadline);
        assertEquals("OK", result.code());
        assertEquals(node, result.resolved());
      }
    }
  }

  private void run(int ttl, String amount, long covered) throws Exception {
    ArchiveTest.withPackage(temp, ttl, (node, factory, caps) -> {
      checkMaterial(node, caps, ttl);
      var branch = new IngressBranch(REF, BRANCH, DEVICE, Policy.STRICT, ProgressSource.VERIFIED_MARKER, 0, ttl,
          List.of(new IngressBranch.Input(LANE, List.of(POINT))));
      var ingress = new PartitionCommit.Partition(REF.spaceId(), id("run"), id("v1"), id("ingress"), id("read"));
      timeline = new BranchTimeline(Subscription.timed(KEY, ingress, Map.of(0, 0L), PARTITION.stageId(), List.of(branch)));
      var route = new Route(branch, Mode.ORDERED, List.of(node.nodeId()), t -> {
        throw new AssertionError("固定窗由包内冻结参数对齐");
      });
      var binding = new Binding(node, factory, Map.of(), Map.of("in", PowerPlanner.input()),
          this::decode, action -> Phase.CLOSE_INTERVAL, diagnostic -> fail(diagnostic.code()));

      Snapshot checkpoint;
      try (var host = new ManagedTimeHost(PARTITION, LIMITS, caps, List.of(binding), List.of(route))) {
        var state = host.empty();
        // 提早收到窗尾 45，且 10:05 在 10:15 之后到达。无进度时不得发终值。
        for (var event : List.of(sample(0, 60), sample(900000, 30), sample(300000, 90), sample(1800000, 45),
            progress(1200000))) {
          var result = host.apply(state, event);
          assertTrue(result.outputs().isEmpty());
          state = result.state();
        }
        checkpoint = state;
        assertEquals(1, checkpoint.timers());
        assertEquals(1, checkpoint.items());
      }

      try (var host = new ManagedTimeHost(PARTITION, LIMITS, caps, List.of(binding), List.of(route))) {
        var boundary = progress(1800000);
        var result = host.apply(checkpoint, boundary);
        assertEquals(1, result.outputs().size());
        var fields = result.outputs().get(0).value().payload().values();
        assertEquals(new DecimalValue(new BigDecimal(amount)), fields.get("confirmed"));
        assertEquals(covered == 1800000 ? fields.get("confirmed") : NullValue.INSTANCE, fields.get("full"));
        assertEquals(new Int64Value(covered), fields.get("coveredMillis"));
        assertEquals(new TimestampValue(900, 0), fields.get("sampleTime"));
        assertEquals(1, result.state().items());
        assertEquals(result.outputs(), host.apply(checkpoint, boundary).outputs());
        assertThrows(IllegalArgumentException.class, () -> host.apply(result.state(), boundary));
        var late = host.apply(result.state(), sample(1500000, 1000));
        assertEquals(Decision.LATE, late.decision());
        assertTrue(late.outputs().isEmpty());
        var following = host.apply(late.state(), progress(3600000));
        assertEquals(1, following.outputs().size());
        var next = following.outputs().get(0).value().payload().values();
        assertEquals(new TimestampValue(1800, 0), next.get("sampleTime"));
        assertEquals(new Int64Value(ttl), next.get("coveredMillis"));
        assertEquals(new DecimalValue(new BigDecimal(ttl == 900000 ? "11.250000" : "7.500000")), next.get("confirmed"));
      }
    });
  }
}
