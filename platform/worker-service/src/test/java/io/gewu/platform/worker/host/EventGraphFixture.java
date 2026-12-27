package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.EventChannel.*;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 使用本轮三个 ZIP 的真实规划器、端口、SDK、资源和回调。安装目录、授权与两阶段签章是受控依赖。 */
public final class EventGraphFixture implements AutoCloseable {
  static final Set<String> AVAILABLE = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE");
  final FixtureCatalog catalog;
  final AssetBindingSnapshot assets;
  final Path root;
  final HttpServer server;
  public final Reserve request;

  public EventGraphFixture(Path root, Identity origin, String run) throws Exception {
    this(root, origin, run, false);
  }

  /** 双端温度流同时声明 de、nde，窗口资产仍只绑定驱动端。旧用例保留原单点契约。 */
  public EventGraphFixture(Path root, Identity origin, String run, boolean dual) throws Exception {
    this.root = root;
    catalog = new FixtureCatalog(root, AVAILABLE, "event");
    var point = new PointField("properties.de", id(dual ? "de" : "temperature"), ValueType.Primitive.FLOAT64, "℃");
    var fields = dual ? List.of(point, new PointField("properties.nde", id("nde"), ValueType.Primitive.FLOAT64, "℃"))
        : List.of(point);
    var stream = new DataStreamContract(1, new StreamRef(SPACE, origin, id("pumps"), REV, REV), fields);
    var template = new AssetBindingSnapshot.TemplatePoint(id("pump.temp"), point.pointCode(), point.type(), point.unit());
    var keys = List.of(id("P101"), id("P102"));
    var links = new HashMap<Identity, AssetBindingSnapshot.Binding>();
    for (int i = 0; i < keys.size(); i++) links.put(keys.get(i), new AssetBindingSnapshot.Binding(
        id("raw-" + i), id("D" + (i + 1)), point.fieldPath(), id("point-" + i), REV));
    var codec = new AssetBindingSnapshotJsonCodec();
    assets = codec.freeze(id("G1"), REV, stream, template, keys, links);
    var relation = new ResourceSnapshot(id("unit-members"), ResourceSnapshot.Kind.RELATION, assets.ref().contentDigest(),
        new PublicValue.ObjectValue(Map.of("group", new PublicValue.TextValue("G1"),
            "members", new PublicValue.ObjectValue(Map.of("P101", new PublicValue.Int32Value(1),
            "P102", new PublicValue.Int32Value(1))))), Set.of("readMembers"));
    var dir = EXAMPLES.resolve("window-aggregation");
    var zips = dir.resolve("target/packages");
    catalog.add("source", Role.SOURCE, zips.resolve("window-reading-1.0.0.zip"), "{}", null, Map.of(), false);
    catalog.add("window", Role.OPERATOR, zips.resolve("window-statistics-1.0.0.zip"),
        Files.readString(dir.resolve("package/window-statistics.example.json")), null, Map.of("in", "source.out"), false);
    catalog.add("equal", Role.OPERATOR, zips.resolve("same-window-1.0.0.zip"),
        Files.readString(dir.resolve("package/same-window.example.json")), relation, Map.of("in", "window.out"), false);

    var plan = EventPlan.window(PackageDigest.ofBytes(codec.write(assets).getBytes(UTF_8)),
        List.copyOf(catalog.nodes.values()));
    var proofs = new HashMap<String, SamplingAdmission.Receipt>();
    catalog.wire.forEach((name, wire) -> proofs.put(name, new SamplingAdmission.Receipt(wire.discovery(),
        wire.discovered(), wire.resolution(), wire.resolved())));
    var target = new Target(AVAILABLE, Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), REV)),
        Set.of(id("default")), Map.of(), Set.of(id("window"), id("equal")), true);
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, 524288, 256, 262144, 64);
    var compiled = new EventAdmission(proofs).compile(plan, assets, target, capacity);
    var layout = compiled.partitions();
    var frozen = ExecutionPlanCodec.freeze(plan);
    var digest = frozen.digest().value();
    var command = new Command("prepare", "worker", "session", SPACE.value(), run, "op-" + run, "graph", "1",
        WorkerPreparation.fingerprint("graph", "1", digest), digest, frozen.payload(), catalog.bindings);
    var sdk = LocalSdkBinding.fingerprint(root).value();
    var host = new IdentityProof(command.workerId(), command.sessionId(), sdk);
    request = new Reserve(host, command, id("v1"), EventStateCodec.format(sdk), compiled.fingerprint(), layout.digest(),
        layout.payload(), proofs, assets.ref(), codec.write(assets), target, capacity);
    server = catalog.serve(command, sdk, () -> false);
  }

  public RuntimeEventSession prepare(PreparationLedger ledger, RuntimeAccess.Control control) throws Exception {
    return runtime(ledger, control).events();
  }

  public RuntimeSamplingSession runtime(PreparationLedger ledger, RuntimeAccess.Control control) throws Exception {
    var command = request.command();
    var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(10));
    var loader = new PassiveOperatorLoader(root, client, null, ledger.identity().sdkDigest());
    ledger.prepare(command.commandId(), command.sessionId(), command.runId(), command.digest(), () -> loader.open(command));
    ledger.prepareUnits(command);
    return new RuntimeSamplingSession(ledger, root, client,
        new RuntimeSamplingSession.Limits(3, 2000000, 512, 100000), AVAILABLE, control);
  }

  @Override public void close() { server.stop(0); }
}
