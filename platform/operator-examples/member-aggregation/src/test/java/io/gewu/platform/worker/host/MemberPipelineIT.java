package io.gewu.platform.worker.host;

import io.gewu.examples.members.ArchiveTest;
import io.gewu.examples.members.MemberImplementation;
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
    return load(samples, nodeId, pkg, "2.0.0", config, inputs);
  }

  private Loaded load(Samples samples, String nodeId, String pkg, String version, String config,
      InputContracts inputs) throws Exception {
    var resources = Map.of(RELATION, samples.resource);
    var path = Path.of("target/packages", pkg + "-" + version + ".zip");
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
      assertEquals(version, manifest.packageVersion());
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
        Files.writeString(evidence.resolve(samples.snapshot.ref().groupId().value() + "-" + pkg + "-" + version + "-"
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


  private record Pair(MemberImplementation nodes, SamplingGroupRunner join, SamplingGroupRunner stats) {
    Step invoke(SamplingGroup sample, Step previous) {
      var changes = join.invoke(sample.sampling(), sample.inputs(), CLOCK,
          Optional.ofNullable(previous).map(Step::relation));
      assertEquals(1, changes.outputs().size());
      var set = changes.outputs().get(0).value();
      var event = new InputEvent("members", new EventRecord(sample.groupId(), set, Map.of()));
      var row = stats.invoke(sample.sampling(), List.of(event), CLOCK, Optional.ofNullable(previous).map(Step::totals));
      return new Step(changes.state(), row.state(), row.outputs());
    }
  }

  private record Step(SamplingGroupRunner.Snapshot relation, SamplingGroupRunner.Snapshot totals,
      List<SamplingGroupRunner.Emission> outputs) {
    int bytes() {
      return java.util.stream.Stream.concat(relation.values().values().stream(), totals.values().values().stream())
          .mapToInt(value -> value.getBytes(UTF_8).length).sum();
    }
  }

  private Pair pair(Samples samples, String version) throws Exception {
    var join = load(samples, "join", "relation-group", version, example("relation-group"), samples.input("temp"));
    var stats = load(samples, "stats", "set-statistics", version, example("mean-count"),
        edge(join.node(), "members", "members"));
    if (version.equals("3.0.0")) {
      assertEquals(CAPS, join.node().requiredCapabilities());
      assertEquals(CAPS, stats.node().requiredCapabilities());
      assertEquals(2, join.node().stateDescriptors().size());
      assertEquals(1, stats.node().stateDescriptors().size());
    }
    return new Pair(new MemberImplementation(join.node(), stats.node()), join.runner(), stats.runner());
  }

  @Test void exactPairRecoveryAndHotKey() throws Exception {
    var samples = new Samples("Hot", 1, 40);
    var full = pair(samples, "2.0.0");
    var delta = pair(samples, "3.0.0");
    Step reference = null;
    Step actual = null;
    for (int i = 1; i <= 40; i++) {
      var sample = samples.sample("P%03d".formatted(i), "temp", i == 1 ? 0 : 1000, 0, 30d);
      reference = full.invoke(sample, reference);
      actual = delta.invoke(sample, actual);
      assertEquals(reference.outputs(), actual.outputs());
      assertEquals(i == 40 ? 1 : 0, actual.outputs().size());
    }

    var next = samples.sample("P002", "temp", 15000, 15000, 30d);
    Step committed = actual;
    Step oldFormat = reference;
    assertEquals("SAMPLING_SNAPSHOT_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> delta.invoke(next, oldFormat)).getMessage());
    assertEquals("CHANGES_DISCONTINUITY", assertThrows(IllegalArgumentException.class,
        () -> delta.invoke(next, new Step(committed.relation(), null, List.of()))).getMessage());
    reference = full.invoke(next, reference);
    actual = delta.invoke(next, committed);
    assertTrue(actual.outputs().isEmpty());
    assertEquals(reference.outputs(), actual.outputs());
    // 重开精确包，从两节点同一提交恢复，重算未提交候选不应重复扣减。
    var restored = pair(samples, "3.0.0");
    assertEquals(actual, restored.invoke(next, committed));
    var recovery = samples.sample("P001", "temp", 15001, 15001, 10d);
    reference = full.invoke(recovery, reference);
    actual = restored.invoke(recovery, actual);
    assertEquals(reference.outputs(), actual.outputs());
    assertEquals(new Float64Value(29.5), actual.outputs().get(0).value().payload().field("mean").value());

    // 固定 40 人单键，交替先后顺序。只计真实 runner 回调与状态编解码，样本准备和核对不计。
    var time = new long[2][512];
    var cpu = java.lang.management.ManagementFactory.getThreadMXBean();
    var nanos = new long[2];
    var pairs = List.of(full, restored);
    var state = new Step[] {reference, actual};
    for (int i = -128; i < time[0].length; i++) {
      var sample = samples.sample("P%03d".formatted(1 + Math.floorMod(i, 40)), "temp", 15200 + i, 0,
          20d + Math.floorMod(i, 11));
      for (int order = 0; order < 2; order++) {
        int index = (i + order) & 1;
        long begin = cpu.getCurrentThreadCpuTime();
        long start = System.nanoTime();
        state[index] = pairs.get(index).invoke(sample, state[index]);
        long duration = System.nanoTime() - start;
        if (i >= 0) {
          time[index][i] = duration;
          nanos[index] += cpu.getCurrentThreadCpuTime() - begin;
        }
      }
      assertEquals(1, state[0].outputs().size());
      assertEquals(state[0].outputs(), state[1].outputs(), sample.groupId().value());
    }
    for (int i = 0; i < 2; i++) {
      Arrays.sort(time[i]);
      System.out.printf("hot=%s samples=512 stateBytes=%d cpuNs=%d medianNs=%d p99Ns=%d%n",
          i == 0 ? "full" : "incremental", state[i].bytes(), nanos[i], time[i][255], time[i][506]);
    }
    var candidate = Optional.of(delta.nodes());
    var onlyStats = List.of(id("stats"));
    assertSame(full.nodes(), full.nodes().select(onlyStats, Optional.empty(), 16384));
    assertSame(full.nodes(), full.nodes().select(List.of(id("stats"), id("detail")), candidate, 16384));
    assertSame(full.nodes(), full.nodes().select(onlyStats, Optional.of(full.nodes()), 16384));
    assertSame(delta.nodes(), full.nodes().select(onlyStats, candidate, 16384));
    assertEquals("MEMBER_STATE_BUDGET", assertThrows(IllegalArgumentException.class,
        () -> full.nodes().select(onlyStats, candidate, 100)).getMessage());
  }

  @Test void exactTemperatureFixture() throws Exception {
    var samples = new Samples("U01", 101, 2);
    var full = pair(samples, "2.0.0");
    var delta = pair(samples, "3.0.0");
    Step reference = null;
    Step actual = null;
    var fixture = Path.of("../../build-support/local-integration/pump-samples/v2/unit-temperature-on-time.json");
    var means = new ArrayList<PublicValue>();
    for (var action : JsonMapper.builder().build().readTree(Files.readString(fixture)).get("actions")) {
      if (!action.has("sample")) continue;
      var member = Map.of("D1", "P101", "D2", "P102").get(action.get("local").get(0).asString());
      long time = action.get("sample").asLong() * 1000;
      var sample = samples.sample(member, "temp", time, time, action.get("fields").get("temperature").asDouble());
      reference = full.invoke(sample, reference);
      actual = delta.invoke(sample, actual);
      assertEquals(reference.outputs(), actual.outputs());
      for (var output : actual.outputs()) means.add(output.value().payload().field("mean").value());
    }
    assertEquals(List.of(new Float64Value(25), new Float64Value(30), new Float64Value(35)), means);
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
