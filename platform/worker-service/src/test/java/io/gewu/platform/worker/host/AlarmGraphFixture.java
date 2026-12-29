package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.AlarmChannel.Reserve;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 使用本轮五个 ZIP 的真实规划器、端口、SDK、资源和回调。安装目录、授权与两阶段签章是受控依赖。 */
public final class AlarmGraphFixture implements AutoCloseable {
  static final Set<String> AVAILABLE = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "STAGE_EXCHANGE_TIME_V1", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE");
  final FixtureCatalog catalog;
  final AssetBindingSnapshot assets;
  final Path root;
  final HttpServer server;
  public final Reserve request;

  public AlarmGraphFixture(Path root, Identity origin, String run) throws Exception {
    this(root, sample(origin), run);
  }

  private static AssetBindingSnapshot sample(Identity origin) {
    var point = new PointField("properties.de", id("de"), ValueType.Primitive.FLOAT64, "℃");
    var fields = List.of(point, new PointField("properties.nde", id("nde"), ValueType.Primitive.FLOAT64, "℃"));
    var stream = new DataStreamContract(1, new StreamRef(SPACE, origin, id("pumps"), REV, REV), fields);
    var template = new AssetBindingSnapshot.TemplatePoint(id("pump.temp"), point.pointCode(), point.type(), point.unit());
    var keys = List.of(id("P101"), id("P102"));
    var links = new HashMap<Identity, AssetBindingSnapshot.Binding>();
    for (int i = 0; i < keys.size(); i++) links.put(keys.get(i), new AssetBindingSnapshot.Binding(
        id("raw-" + i), id("D" + (i + 101)), point.fieldPath(), id("point-" + i), REV));
    return new AssetBindingSnapshotJsonCodec().freeze(id("G1"), REV, stream, template, keys, links);
  }

  /** 只换用清单独立冻结的单角色来源。沿用原五包、计数审计终点与规划校验。 */
  AlarmGraphFixture(Path root, AssetBindingSnapshot assets, String run) throws Exception {
    this.root = root;
    this.assets = assets;
    catalog = new FixtureCatalog(root, AVAILABLE, "group-temperature-snapshot");
    var codec = new AssetBindingSnapshotJsonCodec();
    var file = Path.of("../workbench-service/src/main/resources/graph/scenario-forms.json");
    var forms = tools.jackson.databind.json.JsonMapper.builder().build().readTree(Files.readString(file)).get("ALARM");
    var alarm = EXAMPLES.resolve("sustained-alarm/target/packages");
    var counts = EXAMPLES.resolve("event-count/target/packages");
    var archives = List.of(EXAMPLES.resolve("condition-routing/target/packages/named-condition-1.0.0.zip"),
        alarm.resolve("sustained-alarm-1.0.0.zip"), counts.resolve("alarm-event-mapping-1.0.0.zip"),
        counts.resolve("event-count-1.0.0.zip"));
    catalog.add("source", Role.SOURCE, alarm.resolve("group-temperature-snapshot-1.0.0.zip"),
        "{}", null, Map.of(), false);
    var source = catalog.nodes.get("source");
    catalog.nodes.put("source", new ExecutionPlan.NodeSpec(source.resolved(), REV, id("validated"), Role.SOURCE,
        new ExecutionPlan.Connector(id("group-temperature-snapshot"), assets.ref().contentDigest()),
        source.resourceContextFingerprint()));
    for (int i = 0; i < forms.size(); i++) {
      var config = forms.get(i).get("config").toString();
      catalog.add(AlarmPlan.IDS.get(i + 1), Role.OPERATOR, archives.get(i), config, null,
          Map.of("in", AlarmPlan.IDS.get(i) + ".out"), false);
    }
    var plan = AlarmPlan.alarm(PackageDigest.ofBytes(codec.write(assets).getBytes(UTF_8)),
        List.copyOf(catalog.nodes.values()));
    var proofs = new HashMap<String, SamplingAdmission.Receipt>();
    catalog.wire.forEach((name, wire) -> proofs.put(name, new SamplingAdmission.Receipt(wire.discovery(),
        wire.discovered(), wire.resolution(), wire.resolved())));
    var target = new Target(AVAILABLE, Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), REV),
        new Format(StateDescriptor.Kind.MAP, id("public-value-json"), REV)),
        Set.of(id("default")), Map.of(), Set.of(), true);
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, 524288, 256, 262144, 64);
    var compiled = new AlarmAdmission(proofs).compile(plan, assets, AlarmChannel.strict(target), capacity);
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

  public RuntimeSamplingSession runtime(PreparationLedger ledger, RuntimeAccess.Control control) throws Exception {
    var command = request.command();
    var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(10));
    var loader = new PassiveOperatorLoader(root, client, null, ledger.identity().sdkDigest());
    ledger.prepare(command.commandId(), command.sessionId(), command.runId(), command.digest(), () -> loader.open(command));
    ledger.prepareUnits(command);
    return new RuntimeSamplingSession(ledger, root, client,
        new RuntimeSamplingSession.Limits(5, 4000000, 2048, 100000), AVAILABLE, control);
  }

  @Override public void close() { server.stop(0); }
}
