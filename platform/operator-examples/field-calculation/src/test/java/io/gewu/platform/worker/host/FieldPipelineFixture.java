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
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 本地生成并隔离规划 ZIP。测试持有节点、路由及候选快照，不模拟数据库提交成功。 */
abstract class FieldPipelineFixture {
  static final Duration LIMIT = Duration.ofSeconds(30);
  static final TimestampValue CLOCK = new TimestampValue(0, 0);
  static final Map<String, String> PRESSURE = Map.of("inlet", "inlet", "outlet", "outlet");
  final MultiRoleSnapshot snapshot = snapshot(75);
  private final Map<Identity, ResourceSnapshot> resources = Map.of(GROUP, resource(snapshot));
  @TempDir Path root;
  PassiveOperatorLoader.OwnedPreparation owner;
  final List<Operator> opened = new ArrayList<>();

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

  record Loaded(ResolvedNode node, Manifest manifest, OperatorExecutionContext context,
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

  Loaded load(String nodeId, String pkg, String config, InputContracts inputs) throws Exception {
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
      validateEntry(profile, trust, material, check, digest);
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

  static OutputRecord calculate(SamplingGroupRunner runner, SamplingGroup group, OutputRecord row) {
    var input = new InputEvent("input", new EventRecord(id("calculation-input"), row, Map.of()));
    var candidate = runner.invoke(group.sampling(), List.of(input), CLOCK, Optional.empty());
    assertEquals(1, candidate.outputs().size());
    assertTrue(candidate.state().values().isEmpty());
    var result = candidate.outputs().get(0).value();
    assertEquals(group.businessKey(), result.entityKey());
    assertEquals(new TextValue(group.groupId().value()), result.payload().field("sampleGroup").value());
    return result;
  }

  void validateEntry(ValidationProfile profile, TrustedPluginPolicy trust, PreparedMaterial material,
      ValidationContext check, PackageDigest digest) throws Exception {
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
  }
}
