package io.gewu.platform.worker.host;

import io.gewu.examples.fields.ArchiveTest;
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
import static io.gewu.examples.fields.Samples.*;
import static io.gewu.examples.fields.ArchiveTest.example;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 本地生成并隔离规划 ZIP。测试持有节点、路由及候选快照，不模拟数据库提交成功。 */
class FieldPipelineIT {
  private static final Duration LIMIT = Duration.ofSeconds(30);
  private static final TimestampValue CLOCK = new TimestampValue(0, 0);
  private static final Map<String, String> PRESSURE = Map.of("inlet", "inlet", "outlet", "outlet");
  private final MultiRoleSnapshot snapshot = snapshot(75);
  private final Map<Identity, ResourceSnapshot> resources = Map.of(GROUP, resource(snapshot));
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

    // 源节点没有画布入边，由本测试扮演已授权的连接器，直接调用隔离包并校验所有输出。
    List<InputEvent> source(SamplingGroup group) {
      var results = new ArrayList<InputEvent>();
      context.enterKeyed(group.businessKey(), CLOCK, new HashMap<>());
      try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) {
        operator.onSamplingGroup(group, (role, value) -> {
          var event = new EventRecord(id("mapped." + role), value, Map.of());
          new EventRecordJsonCodec().requireContract(event, node.outputContracts().get(role));
          results.add(new InputEvent(role, event));
        });
        return results;
      } finally {
        context.exit();
      }
    }
  }

  private Loaded load(String nodeId, String pkg, String config, InputContracts inputs) throws Exception {
    var path = Path.of("target/packages", pkg + "-2.0.0.zip");
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    assertEquals(Files.readString(Path.of(path + ".digest")).trim(), digest.value());
    var profile = ValidationProfile.defaults();
    var check = new ValidationContext(id("field-check"), root, () -> false);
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
      if (nodeId.equals("load")) {
        var bad = new ResolveContext(id(nodeId), REV, Map.of(GROUP, resource(snapshot(0))), CAPS);
        try (var plan = planner.prepare(SPACE, material, bad, config, Defaults.PRESERVE_MISSING, check)) {
          assertEquals("OK", plan.discover(LIMIT).code());
          var rejected = plan.resolve(inputs, LIMIT);
          assertEquals("NODE_REJECTED", rejected.code());
          assertNull(rejected.resolved());
          assertEquals("FIXED_DIVISOR/P101/load", rejected.diagnostics().get(0).message());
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
        var evidence = Files.createDirectories(Path.of("target/field-plans"));
        Files.writeString(evidence.resolve("sdk.txt"), planner.sdkDigest().value());
        Files.writeString(evidence.resolve(pkg + "-" + node.configFingerprint().value().substring(7) + ".json"),
            ResolvedNodeJson.write(node));
        var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owner);
        assertNotSame(getClass().getClassLoader(), factory.getClass().getClassLoader());
        var context = new OperatorExecutionContext(id("field-run"), node, resources);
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

  private static OutputRecord calculate(SamplingGroupRunner runner, SamplingGroup group, OutputRecord row) {
    var input = new InputEvent("input", new EventRecord(id("calculation-input"), row, Map.of()));
    var candidate = runner.invoke(group.sampling(), List.of(input), CLOCK, Optional.empty());
    assertEquals(1, candidate.outputs().size());
    assertTrue(candidate.state().values().isEmpty());
    var result = candidate.outputs().get(0).value();
    assertEquals(group.businessKey(), result.entityKey());
    assertEquals(new TextValue(group.groupId().value()), result.payload().field("sampleGroup").value());
    return result;
  }

  @Test void pressureAndRestoredState() throws Exception {
    var source = load("source", "asset-input", example("asset-input"), new InputContracts(Map.of()));
    var joinEdges = edges(source.node(), PRESSURE);
    var join = load("join", "same-asset", example("same-asset"), joinEdges);
    var calc = load("calc", "field-arithmetic", example("field-arithmetic"), edges(join.node(), Map.of("input", "row")));
    var contract = calc.node().outputContracts().get("row");
    assertEquals("MPa", contract.fields().get("dp").unit());
    assertEquals("MPa", contract.fields().get("mid").unit());
    assertEquals("1", contract.fields().get("ratio").unit());
    assertEquals(join.node().outputContracts().get("row").fields().get("outlet"), contract.fields().get("outlet"));
    var runner = join.runner();
    var arithmetic = calc.runner();
    var states = new HashMap<TextValue, SamplingGroupRunner.Snapshot>();
    class Replay {
      long offset;
      OutputRecord apply(String pump, long time, Map<String, Double> values, Double expected) {
        var group = sample(snapshot, pump, ++offset, time, values);
        var inputs = source.source(group);
        var previous = Optional.ofNullable(states.get(group.businessKey()));
        if (inputs.size() == 2)
          assertThrows(IllegalArgumentException.class,
              () -> runner.invoke(group.sampling(), List.of(inputs.get(0)), CLOCK, previous));
        var candidate = runner.invoke(group.sampling(), inputs, CLOCK, previous);
        states.put(group.businessKey(), candidate.state());
        assertEquals(expected == null ? 0 : 1, candidate.outputs().size());
        if (expected == null) return null;
        var result = calculate(arithmetic, group, candidate.outputs().get(0).value());
        assertEquals(new Float64Value(expected), result.payload().field("dp").value());
        return result;
      }
    }
    var replay = new Replay();
    var initial = replay.apply("P101", 0, Map.of("inlet", .5, "outlet", 1.2), .70);
    assertEquals(new Float64Value(.85), initial.payload().field("mid").value());
    replay.apply("P102", 0, Map.of("outlet", 1.1), null);
    replay.apply("P101", 1000, Map.of("inlet", .55), .65);
    replay.apply("P102", 1000, Map.of("inlet", .2), .90);
    replay.apply("P102", 2000, Map.of("outlet", 1.15), .95);
    replay.apply("P101", 3000, Map.of("outlet", 1.35), .80);
    replay.apply("P101", 4000, Map.of("inlet", .6), .75);
    replay.apply("P101", 6000, Map.of("inlet", .6), .75);
    var before = states.get(new TextValue("P101"));
    replay.apply("P101", 8000, Map.of("inlet", .65, "outlet", 1.5), .85);
    states.put(new TextValue("P101"), before);
    replay.apply("P101", 8000, Map.of("outlet", 1.5), .90);
    replay.apply("P101", 8000, Map.of("inlet", .65), .85);
    var zero = replay.apply("P101", 9000, Map.of("inlet", 0d), 1.50);
    assertEquals(NullValue.INSTANCE, zero.payload().field("ratio").value());
    assertEquals(new Float64Value(.75), zero.payload().field("mid").value());
    assertEquals(new ListValue(List.of(new TextValue("ratio/DIVIDE_BY_ZERO"))), zero.payload().field("fieldErrors").value());
    var recovered = replay.apply("P101", 10000, Map.of("inlet", .5), 1.00);
    assertEquals(new Float64Value(3), recovered.payload().field("ratio").value());
    replay.apply("P103", 0, Map.of("inlet", .5, "outlet", 1.2), .7);
    replay.apply("P103", 14999, Map.of("outlet", 1.3), .8);
    replay.apply("P103", 15000, Map.of("outlet", 1.4), null);
    replay.apply("P103", 16000, Map.of("inlet", .6), .8);

    var periodic = load("join", "periodic-asset", example("periodic-asset"), joinEdges);
    assertEquals("SAMPLING_CAPABILITY_MISSING", assertThrows(IllegalArgumentException.class, periodic::runner).getMessage());
  }

  @Test void exactPowerPackageReadsFrozenValuesOnly() throws Exception {
    var source = load("source", "asset-input", example("power-input"), new InputContracts(Map.of()));
    var calc = load("load", "field-arithmetic", example("load"), edges(source.node(), Map.of("input", "power")));
    assertEquals("%", calc.node().outputContracts().get("row").fields().get("load").unit());
    assertEquals(Map.of(GROUP, snapshot.ref().contentDigest()), calc.node().fixedDependencies());
    var runner = calc.runner();
    var next = snapshot(80);
    assertNotEquals(snapshot.ref().contentDigest(), next.ref().contentDigest());
    int index = 0;
    for (var pump : List.of("P101", "P102", "P103", "P101")) {
      double kw = List.of(60d, 50d, 24d, 60d).get(index);
      var group = sample(snapshot, pump, index, index * 1000, Map.of("power", kw));
      var result = calculate(runner, group, source.source(group).get(0).event().value());
      assertEquals(new Float64Value(index == 1 ? 50 : 80), result.payload().field("load").value());
      index++;
    }
    assertThrows(IllegalArgumentException.class, () -> source.source(sample(next, "P101", 5, 5000, Map.of("power", 60d))));
  }
}
