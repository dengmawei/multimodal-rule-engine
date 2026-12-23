package io.gewu.platform.worker.host;

import io.gewu.examples.members.ArchiveTest;
import io.gewu.examples.members.Samples;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.members.Samples.*;
import static io.gewu.examples.members.ArchiveTest.example;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 本地生成并隔离规划 ZIP。测试持有节点、路由及候选快照，不模拟数据库提交成功。 */
class MemberPipelineIT {
  private static final Duration LIMIT = Duration.ofSeconds(30);
  private static final TimestampValue CLOCK = new TimestampValue(0, 0);
  @TempDir Path root;
  private PassiveOperatorLoader.OwnedPreparation owner;
  private final List<Operator> opened = new ArrayList<>();

  @BeforeAll static void build() throws IOException { new ArchiveTest().build(); }

  @BeforeEach void start() throws Exception {
    owner = new PassiveOperatorLoader.OwnedPreparation(Files.createDirectory(root.resolve("operators")));
  }

  @AfterEach void close() throws Exception {
    try (var owned = owner) {
      for (var operator : opened) {
        try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) { operator.close(); }
      }
    }
  }

  private record Loaded(ResolvedNode node, Manifest manifest, OperatorExecutionContext context,
      SamplingGroupOperator operator, Map<String, EventContract> inputs) {
    SamplingGroupRunner runner() {
      return new SamplingGroupRunner(manifest, node, context, operator, inputs);
    }
  }

  private Loaded load(Samples samples, String nodeId, String pkg, String config, InputContracts inputs) throws Exception {
    var resources = Map.of(RELATION, samples.resource);
    var path = Path.of("target/packages", pkg + "-2.0.0.zip");
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    assertEquals(Files.readString(Path.of(path + ".digest")).trim(), digest.value());
    var profile = ValidationProfile.defaults();
    var check = new ValidationContext(id("member-check"), root, () -> false);
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream((SPACE.value() + " " + digest.value()).getBytes(UTF_8)));
    var supplied = new PackageMaterial(pkg, () -> Files.newInputStream(path), digest);
    try (var material = new MaterialPreparer(profile).prepare(supplied, check);
         var zip = new ZipFile(path.toFile())) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      assertEquals(pkg, manifest.packageId());
      assertEquals("2.0.0", manifest.packageVersion());
      var validator = new ControlledEntryValidator(profile, trust, new ProcessSupervisor());
      try (var session = validator.start(SPACE, id("entry"), material,
          Files.createTempDirectory(root, "entry"), LIMIT, check)) {
        var observed = session.query();
        long end = System.nanoTime() + LIMIT.toNanos();
        while (!observed.terminationProven() && System.nanoTime() < end) {
          Thread.sleep(25);
          observed = session.query();
        }
        if (!observed.terminationProven()) session.cancel();
        assertTrue(observed.successful(), observed.toString());
        assertEquals(2, observed.result().constructedEntries());
        assertEquals(digest, observed.result().packageDigest());
        assertEquals(LocalSdkBinding.fingerprint(root), observed.result().sdkDigest());
      }
      var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 100_000);
      var ctx = new ResolveContext(id(nodeId), REV, resources, CAPS);
      if (nodeId.equals("stats") && config.equals(example("set-statistics"))) {
        var forbidden = config.replace("MEAN", "SUM");
        try (var plan = planner.prepare(SPACE, material, ctx, forbidden, Defaults.PRESERVE_MISSING, check)) {
          assertEquals("OK", plan.discover(LIMIT).code());
          var rejected = plan.resolve(inputs, LIMIT);
          assertEquals("NODE_REJECTED", rejected.code());
          assertNull(rejected.resolved());
          assertEquals("SUM_FORBIDDEN/temp", rejected.diagnostics().get(0).message());
        }
      }
      try (var plan = planner.prepare(SPACE, material, ctx, config, Defaults.PRESERVE_MISSING, check)) {
        var discovery = plan.discover(LIMIT);
        assertEquals("OK", discovery.code(), discovery.toString());
        var result = plan.resolve(inputs, LIMIT);
        assertEquals("OK", result.code(), result.toString());
        var node = ResolvedNodeJson.read(ResolvedNodeJson.write(result.resolved()));
        assertEquals(digest, node.packageDigest());
        assertEquals(plan.configFingerprint(), node.configFingerprint());
        var evidence = Files.createDirectories(Path.of("target/member-plans"));
        Files.writeString(evidence.resolve("sdk.txt"), planner.sdkDigest().value());
        Files.writeString(evidence.resolve(samples.snapshot.ref().groupId().value() + "-" + pkg + "-"
            + node.configFingerprint().value().substring(7) + ".json"),
            ResolvedNodeJson.write(node));
        var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owner);
        assertNotSame(getClass().getClassLoader(), factory.getClass().getClassLoader());
        var context = new OperatorExecutionContext(id("member-run"), node, resources);
        try (var scope = new PluginInvocationScope(factory.getClass().getClassLoader())) {
          var op = assertInstanceOf(SamplingGroupOperator.class, factory.create(node, context));
          op.open();
          opened.add(op);
          var contracts = new HashMap<String, EventContract>();
          inputs.byPort().forEach((key, edge) -> contracts.put(key, edge.get(0).contract()));
          return new Loaded(node, manifest, context, op, contracts);
        }
      }
    } catch (MaterialPreparer.Rejected invalid) {
      throw new AssertionError(invalid.result().diagnostics().toString(), invalid);
    }
  }


  @Test void threeUnitsThroughSameArchives() throws Exception {
    var samples = new Samples("G1", 101, 3);
    var digests = new HashMap<String, PackageDigest>();
    for (var field : List.of("temp", "dp", "power")) {
      var join = load(samples, "join", "relation-group", example(field.equals("temp") ? "relation-group" : field + "-group"),
          samples.input(field));
      var stats = load(samples, "stats", "set-statistics", example(field.equals("temp") ? "set-statistics" : field + "-stats"),
          edge(join.node(), "members", "members"));
      for (var loaded : List.of(join, stats)) {
        digests.putIfAbsent(loaded.manifest().packageId(), loaded.node().packageDigest());
        assertEquals(digests.get(loaded.manifest().packageId()), loaded.node().packageDigest());
        assertEquals(Map.of(RELATION, samples.resource.contentDigest()), loaded.node().fixedDependencies());
      }
      assertEquals(2, digests.size());
      var contract = stats.node().outputContracts().get("row");
      String unit = field.equals("dp") ? "MPa" : UNITS.get(field);
      for (var metric : List.of("mean", "min", "max")) assertEquals(unit, contract.fields().get(metric).unit());
      assertEquals(ValueType.Primitive.INT32, contract.fields().get("count").type());
      assertEquals("group", contract.keySemantics().kind());
      assertFalse(contract.fields().containsKey(field));

      var group = join.runner();
      var aggregate = stats.runner();
      var values = field.equals("dp") ? List.of(.7, .8, .75, .85) : List.of(30d, 40d, 35d, 45d);
      Optional<SamplingGroupRunner.Snapshot> previous = Optional.empty();
      for (int i = 0; i < values.size(); i++) {
        var sample = samples.sample("P10" + Math.min(i + 1, 3), field, i * 1000, i * 1000, values.get(i));
        var candidate = group.invoke(sample.sampling(), sample.inputs(), CLOCK, previous);
        previous = Optional.of(candidate.state());
        assertEquals(1, candidate.outputs().size());
        var collection = candidate.outputs().get(0);
        assertEquals("members", collection.portId());
        var event = new InputEvent("members", new EventRecord(id("collection." + i), collection.value(), Map.of()));
        var result = aggregate.invoke(sample.sampling(), List.of(event), CLOCK, Optional.empty());
        assertTrue(result.state().values().isEmpty());
        assertEquals(i < 2 ? 0 : 1, result.outputs().size());
        if (i < 2) continue;
        var row = result.outputs().get(0).value();
        assertEquals(new TextValue("G1"), row.entityKey());
        assertEquals(time(i * 1000), row.eventTime());
        assertEquals(new Int32Value(3), row.payload().field("count").value());
        double sum = values.get(0) + values.get(1) + values.get(i);
        assertEquals(sum / 3, ((Float64Value) row.payload().field("mean").value()).value(), 1e-12);
        if (field.equals("power")) assertEquals(new Float64Value(sum), row.payload().field("sum").value());
      }
    }
  }

  @Test void twoPumpTemperatureReplay() throws Exception {
    var samples = new Samples("G2", 101, 2);
    var join = load(samples, "join", "relation-group", example("relation-group"), samples.input("temp"));
    var stats = load(samples, "stats", "set-statistics", example("set-statistics"), edge(join.node(), "members", "members"));
    var group = join.runner();
    var aggregate = stats.runner();
    Optional<SamplingGroupRunner.Snapshot> state = Optional.empty();
    var means = new ArrayList<PublicValue>();
    // 从历史联验材料读取驱动端温度和原时间。夹具按业务绑定投影设备，不接管历史来源位点。
    var json = JsonMapper.builder().build();
    var history = Path.of("../../docs/point-commission/normal/results.json");
    var records = json.readTree(Files.readString(history)).get("records");
    assertEquals(4, records.size());
    var members = Map.of("D1", "P101", "D2", "P102");
    for (var record : records) {
      var raw = json.readTree(record.get("raw").asString());
      var member = members.get(raw.get("deviceId").asString());
      long at = raw.get("timestamp").asLong();
      var sample = samples.sample(member, "temp", at, at, raw.get("properties").get("de").asDouble());
      var candidate = group.invoke(sample.sampling(), sample.inputs(), CLOCK, state);
      state = Optional.of(candidate.state());
      var set = candidate.outputs().get(0).value();
      var input = new InputEvent("members", new EventRecord(id("members." + record.get("alias").asInt()), set, Map.of()));
      for (var output : aggregate.invoke(sample.sampling(), List.of(input), CLOCK, Optional.empty()).outputs()) {
        assertEquals(new TextValue("G2"), output.value().entityKey());
        means.add(output.value().payload().field("mean").value());
      }
    }
    assertEquals(List.of(new Float64Value(25), new Float64Value(30), new Float64Value(35)), means);
  }

  @Test void fortyMembersExpireAndRecover() throws Exception {
    var samples = new Samples("GB20", 61, 40);
    var join = load(samples, "join", "relation-group", example("dp-group"), samples.input("dp"));
    var stats = load(samples, "stats", "set-statistics", example("dp-stats"), edge(join.node(), "members", "members"));
    var group = join.runner();
    var aggregate = stats.runner();
    class Replay {
      Optional<SamplingGroupRunner.Snapshot> state = Optional.empty();

      void update(String member, long now, long original, double value, int count, Double expectedMean) {
        var sample = samples.sample(member, "dp", now, original, value);
        var candidate = group.invoke(sample.sampling(), sample.inputs(), CLOCK, state);
        state = Optional.of(candidate.state());
        var set = candidate.outputs().get(0).value();
        assertEquals(new Int32Value(40), set.payload().field("expectedCount").value());
        var column = (ListValue) set.payload().field("dp").value();
        assertEquals(40, column.values().size());
        assertEquals(count, column.values().stream().map(ObjectValue.class::cast)
            .filter(row -> row.field("status").value().equals(new TextValue("VALID"))).count());

        var input = new InputEvent("members", new EventRecord(id("members." + member), set, Map.of()));
        var outputs = aggregate.invoke(sample.sampling(), List.of(input), CLOCK, Optional.empty()).outputs();
        assertEquals(expectedMean == null ? 0 : 1, outputs.size());
        if (expectedMean == null) return;
        var row = outputs.get(0).value();
        assertEquals(new TextValue("GB20"), row.entityKey());
        assertEquals(new Float64Value(expectedMean), row.payload().field("mean").value());
      }
    }
    var replay = new Replay();
    replay.update("P061", 0, 0, .70, 1, null);
    for (int i = 62; i <= 100; i++)
      replay.update("P%03d".formatted(i), 12000, 12000, .80, i - 60, i == 100 ? .7975 : null);
    // 两次额外行回调只改变判定时刻，保留 P062 原时间。当前组执行器没有无输入定时轮次。
    replay.update("P062", 14999, 12000, .80, 40, .7975);
    replay.update("P062", 15000, 12000, .80, 39, null);
    replay.update("P061", 16000, 16000, .40, 40, .79);
  }
}
