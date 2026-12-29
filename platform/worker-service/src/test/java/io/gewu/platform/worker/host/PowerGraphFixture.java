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
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess;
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
  final PreparationLedger ledger;
  final RuntimeSamplingSession runtime;
  final PowerChannel.Reserve request;

  public PowerGraphFixture(Path root, boolean external, PowerSource.Evidence evidence) throws Exception {
    this(root, external, evidence, id(external ? "gateway" : "local"), org.mockito.Mockito.mock(RuntimeAccess.Control.class),
        new SamplingAdmission.Capacity(1, 1, 1, 65536, 128, 2048, 64));
  }

  PowerGraphFixture(Path root, boolean external, PowerSource.Evidence evidence,
                    Identity instance, RuntimeAccess.Control control, SamplingAdmission.Capacity capacity) throws Exception {
    this(root, external, evidence, instance, control, capacity, null);
  }

  PowerGraphFixture(Path root, boolean external, PowerSource.Evidence evidence, Identity instance,
                    RuntimeAccess.Control control, SamplingAdmission.Capacity capacity, HttpReceipt targetReceipt)
      throws Exception {
    var snapshot = assets(external, instance);
    source = new PowerSource(snapshot, evidence);
    var catalog = new FixtureCatalog(root, CAPS, source.connector().profile().value());
    var dir = EXAMPLES.resolve("power-integral/target/packages");
    catalog.add("source", Role.SOURCE, dir.resolve("gewu-power-reading-1.0.0.zip"), "{}", null, Map.of(), false);
    catalog.add("integral", Role.OPERATOR, dir.resolve("gewu-power-integral-1.0.0.zip"), CONFIG, null,
        Map.of("in", "source.out"), false);
    var first = catalog.nodes.get("source");
    var inlet = new NodeSpec(first.resolved(), first.catalogGeneration(), first.validationAttempt(),
        first.role(), source.connector(), first.resourceContextFingerprint());
    var plan = PowerPlan.power(PackageDigest.ofBytes(new byte[]{1}), List.of(inlet, catalog.nodes.get("integral")),
        targetReceipt);
    var frozen = ExecutionPlanCodec.freeze(plan);
    assertEquals(plan, ExecutionPlanCodec.read(frozen));
    var digest = frozen.digest().value();
    var command = new WorkerPreparation.Command("prepare", "worker", "session", SPACE.value(), "run", "op-run",
        "graph", "1", WorkerPreparation.fingerprint("graph", "1", digest), digest, frozen.payload(), catalog.bindings);

    var formats = Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), REV));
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
    var proofs = new HashMap<String, SamplingAdmission.Receipt>();
    catalog.wire.forEach((name, wire) -> proofs.put(name, new SamplingAdmission.Receipt(wire.discovery(),
        wire.discovered(), wire.resolution(), wire.resolved())));
    var identity = new WorkerPreparation.IdentityProof(command.workerId(), command.sessionId(), sdk);
    request = new PowerChannel.Reserve(identity, command, id("V1"), EventStateCodec.format(sdk),
        compiled.fingerprint(), compiled.partitions().digest(), compiled.partitions().payload(), proofs,
        snapshot.ref(), new AssetBindingSnapshotJsonCodec().writeRoles(snapshot), untrusted, capacity);
    ledger = new PreparationLedger(identity, 1);
    var server = catalog.serve(command, sdk, () -> false);
    try {
      var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(10));
      var loader = new PassiveOperatorLoader(root, client, null, sdk);
      ledger.prepare(command.commandId(), command.sessionId(), command.runId(), command.digest(), () -> loader.open(command));
      ledger.prepareUnits(command);
      packages = ledger.event(identity, command);
      runtime = new RuntimeSamplingSession(ledger, root, client,
          new RuntimeSamplingSession.Limits(3, 2000000, 512, 100000), CAPS, control);
    } catch (Exception failure) {
      ledger.close();
      throw failure;
    } finally {
      server.stop(0);
    }
  }

  public ManagedTimeHost host(Subscription request) {
    var target = new RuntimeCommit.Partition(partition.spaceId(), partition.runScope(), partition.version(),
        partition.stageId(), partition.partitionId());
    return packages.powerHost(compiled, source, request, target, LIMITS, CAPS);
  }

  @Override public void close() throws Exception { ledger.close(); }

  private static MultiRoleSnapshot assets(boolean external, Identity instance) {
    var ref = new StreamRef(SPACE, instance, id("pumps"), REV, REV);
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
