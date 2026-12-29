package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.StateDescriptor;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** 目录签章、资产读权和包服务由夹具提供。规划、计划编解码、精确包下载校验与加载走正式路径。 */
public final class PowerGraphFixture implements AutoCloseable {
  private static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE");
  private static final String CONFIG = """
      {"field":"power","direction":"IMPORT","periodMillis":60000,"offsetMillis":0,"validForMillis":15000}
      """;
  private static final ManagedTimeHost.Limits LIMITS =
      new ManagedTimeHost.Limits(2, 64, 1_000_000, 120000, 128, 128, 8);
  public final PowerSource source;
  public final Subscription subscription;
  public final PartitionRoutes routes;
  public final PartitionCommit.Partition partition;
  private final Compiled compiled;
  private final EventPackages packages;

  public PowerGraphFixture(Path root, boolean external, PowerSource.Evidence evidence) throws Exception {
    source = new PowerSource(assets(external), evidence);
    var catalog = new FixtureCatalog(root, CAPS, source.connector().profile().value());
    var dir = EXAMPLES.resolve("power-integral/target/packages");
    catalog.add("source", Role.SOURCE, dir.resolve("gewu-power-reading-1.0.0.zip"), "{}", null, Map.of(), false);
    catalog.add("integral", Role.OPERATOR, dir.resolve("gewu-power-integral-1.0.0.zip"), CONFIG, null,
        Map.of("in", "source.out"), false);
    var first = catalog.nodes.get("source");
    var inlet = new NodeSpec(first.resolved(), first.catalogGeneration(), first.validationAttempt(),
        first.role(), source.connector(), first.resourceContextFingerprint());
    var plan = PowerPlan.power(PackageDigest.ofBytes(new byte[]{1}), List.of(inlet, catalog.nodes.get("integral")));
    var frozen = ExecutionPlanCodec.freeze(plan);
    assertEquals(plan, ExecutionPlanCodec.read(frozen));
    var digest = frozen.digest().value();
    var command = new WorkerPreparation.Command("prepare", "worker", "session", SPACE.value(), "run", "op-run",
        "graph", "1", WorkerPreparation.fingerprint("graph", "1", digest), digest, frozen.payload(), catalog.bindings);

    var formats = Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), REV));
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, 65536, 128, 2048, 64);
    var untrusted = new Target(CAPS, formats, Set.of(id("default")), Map.of(), Set.of(), true);
    assertEquals("TRUSTED_PROGRESS_REQUIRED", assertThrows(IllegalArgumentException.class,
        () -> PowerPlan.compile(plan, source, catalog.proofs, untrusted, capacity)).getMessage());
    var target = new Target(CAPS, formats, Set.of(id("default")),
        Map.of(PowerPlan.INTEGRAL, RuntimeWindow.ProgressSource.VERIFIED_MARKER), Set.of(), true);
    compiled = PowerPlan.compile(command.plan(), source, catalog.proofs, target, capacity);
    var ingress = new PartitionCommit.Partition(SPACE, id("op-run"), id("v1"), PowerPlan.SOURCE, id("read"));
    routes = new PartitionRoutes(Map.of(PartitionRoutes.Scope.of(ingress), compiled.partitions()));
    partition = new PartitionCommit.Partition(SPACE, ingress.runScope(), ingress.version(), PowerPlan.INTEGRAL, id("p0"));
    var key = new Key(source.stream(), PackageDigest.ofBytes(new byte[]{2}), id("live"));
    subscription = Subscription.timed(key, ingress, Map.of(0, 0L), PowerPlan.INTEGRAL, source.branches(plan, 0));
    assertEquals("kWh", plan.nodes().get(1).resolved().outputContracts().get("out").fields().get("full").unit());

    var sdk = LocalSdkBinding.fingerprint(root).value();
    var server = catalog.serve(command, sdk, () -> false);
    try {
      var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(10));
      packages = (EventPackages) new PassiveOperatorLoader(root, client, null, sdk).open(command);
    } finally {
      server.stop(0);
    }
  }

  public ManagedTimeHost host(Subscription request) {
    var target = new RuntimeCommit.Partition(partition.spaceId(), partition.runScope(), partition.version(),
        partition.stageId(), partition.partitionId());
    return packages.powerHost(compiled, source, request, target, LIMITS, CAPS);
  }

  @Override public void close() throws Exception { packages.close(); }

  private static MultiRoleSnapshot assets(boolean external) {
    var ref = new StreamRef(SPACE, id(external ? "gateway" : "local"), id("pumps"), REV, REV);
    var roles = List.of("inlet", "outlet", "temp", "power");
    var names = external ? List.of("p_in", "p_out", "de", "kw") : roles;
    var units = List.of("MPa", "MPa", "℃", "kW");
    var fields = new ArrayList<PointField>();
    var templates = new HashMap<Identity, AssetBindingSnapshot.TemplatePoint>();
    for (int i = 0; i < roles.size(); i++) {
      var code = id(roles.get(i));
      var field = new PointField("properties." + names.get(i), code, ValueType.Primitive.FLOAT64, units.get(i));
      fields.add(field);
      templates.put(code, new AssetBindingSnapshot.TemplatePoint(id("pump." + roles.get(i)), code,
          field.type(), field.unit()));
    }
    var members = new HashMap<Identity, MultiRoleSnapshot.Member>();
    var bindings = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    for (int i = 1; i <= 2; i++) {
      var pump = id("P10" + i);
      var device = id((external ? "gateway-" : "D10") + i);
      members.put(pump, new MultiRoleSnapshot.Member(id("pump"), Map.of()));
      var points = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      for (var field : fields) {
        var name = pump.value() + "." + field.pointCode().value();
        var binding = new AssetBindingSnapshot.Binding(id("raw." + name), device, field.fieldPath(), id(name), REV);
        points.put(field.pointCode(), new MultiRoleSnapshot.RoleBinding(ref, binding));
      }
      bindings.put(pump, points);
    }
    return new AssetBindingSnapshotJsonCodec().freezeRoles(SPACE, id("U01"), REV,
        new MultiRoleSnapshot.Content(Set.of(new DataStreamContract(1, ref, fields)), templates, Map.of(), members, bindings));
  }
}
