package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.MeterChannel.Reserve;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess;
import java.nio.file.*;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;

/** 使用本轮三个 ZIP 的真实规划器、端口、SDK、资源和回调。安装目录、授权与两阶段签章是受控依赖。 */
public final class MeterGraphFixture implements AutoCloseable {
  static final Set<String> AVAILABLE = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.MAP");
  final FixtureCatalog catalog;
  final AssetBindingSnapshot assets;
  final Path root;
  final HttpServer server;
  public final Reserve request;

  public MeterGraphFixture(Path root, Identity origin, String run) throws Exception {
    this.root = root;
    catalog = new FixtureCatalog(root, AVAILABLE, "counter-source");
    var point = new PointField("properties.reading", id("reading"), ValueType.Primitive.FLOAT64, "kWh");
    var fields = List.of(point, text("sampleId"), text("meter"), text("previousSample"),
        new PointField("properties.rollovers", id("rollovers"), ValueType.Primitive.INT64, "count"));
    var stream = new DataStreamContract(1, new StreamRef(SPACE, origin, id("pumps"), REV, REV), fields);
    var template = new AssetBindingSnapshot.TemplatePoint(id("pump.meter"), point.pointCode(), point.type(), point.unit());
    var link = new AssetBindingSnapshot.Binding(id("raw"), id("D1"), point.fieldPath(), id("P1.reading"), REV);
    var codec = new AssetBindingSnapshotJsonCodec();
    assets = codec.freeze(id("G1"), REV, stream, template, List.of(id("P1")), Map.of(id("P1"), link));
    var changes = EXAMPLES.resolve("measurement-change/target/packages");
    var report = EXAMPLES.resolve("meter-shift/target/packages/gewu-interval-report-1.0.0.zip");
    catalog.add("source", Role.SOURCE, changes.resolve("gewu-counter-source-1.0.0.zip"),
        "{}", null, Map.of(), false);
    var source = catalog.nodes.get("source");
    catalog.nodes.put("source", new ExecutionPlan.NodeSpec(source.resolved(), REV, id("validated"), Role.SOURCE,
        new ExecutionPlan.Connector(id("counter-source"), assets.ref().contentDigest()), source.resourceContextFingerprint()));
    var resources = resources();
    catalog.add("delta", Role.OPERATOR, changes.resolve("gewu-meter-delta-1.0.0.zip"), """
        {"field":"reading","unit":"kWh","maxGapMillis":28800000,"spaceId":"plant","scopeId":"workshop",
         "scopeVersion":"1","direction":"IMPORT","multiplierOwner":"SOURCE","continuity":"SOURCE_PAIR","modulus":"NONE"}
        """, resources.get(id("workshop")), Map.of("in", "source.out"), false);
    for (var stage : List.of("shift", "day")) {
      var config = """
          {"field":"reading","unit":"kWh","spaceId":"plant","scopeId":"workshop","scopeVersion":"1",
           "direction":"IMPORT","calendarId":"line","calendarVersion":"3","policy":"TIMELY",
           "view":"%s","delayMillis":300000}
          """.formatted(stage.equals("shift") ? "SHIFT" : "NATURAL_DAY");
      catalog.addResources(stage, Role.OPERATOR, report, config, resources, Map.of("in", "delta.out"), false);
    }
    var plan = MeterPlan.meter(PackageDigest.ofBytes(codec.write(assets).getBytes(UTF_8)),
        List.copyOf(catalog.nodes.values()));
    var proofs = new HashMap<String, SamplingAdmission.Receipt>();
    catalog.wire.forEach((name, wire) -> proofs.put(name, new SamplingAdmission.Receipt(wire.discovery(),
        wire.discovered(), wire.resolution(), wire.resolved())));
    var target = new Target(AVAILABLE, Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), REV),
        new Format(StateDescriptor.Kind.MAP, id("public-value-json"), REV)),
        Set.of(id("default")), Map.of(), Set.of(), true);
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, 524288, 256, 262144, 64);
    var compiled = new MeterAdmission(proofs).compile(plan, assets, MeterChannel.profile(target), capacity);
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

  private static PointField text(String name) {
    return new PointField("properties." + name, id(name), ValueType.Primitive.STRING, "text");
  }

  private static ResourceSnapshot resource(Identity id, ResourceSnapshot.Kind kind, String raw, String action) {
    return new ResourceSnapshot(id, kind, PackageDigest.ofBytes(raw.getBytes(UTF_8)),
        new ConfigurationJsonCodec().canonicalize(raw).value(), Set.of(action));
  }

  private static Map<Identity, ResourceSnapshot> resources() {
    var codec = new MeteringResourceJsonCodec();
    var scope = new AssetResourceRef(SPACE, AssetResourceRef.Kind.METERING_SCOPE, id("workshop"), REV);
    var point = new MeteringScope.Point(id("P1.reading"), MeteringScope.Direction.IMPORT, "kWh",
        MeteringScope.MultiplierOwner.SOURCE, BigDecimal.TEN, Set.of(id("P1")), true, Set.of());
    var meters = codec.writeScope(new MeteringScope(scope, 0, 2_000_000_000_000L, List.of(point)));
    var ref = new AssetResourceRef(SPACE, AssetResourceRef.Kind.PRODUCTION_CALENDAR, id("line"), new Revision("3"));
    var shifts = new ArrayList<ProductionCalendar.Shift>();
    for (int i = 0; i < 3; i++) shifts.add(new ProductionCalendar.Shift(id("s" + i), "班" + i,
        ProductionCalendar.Kind.SHIFT, i * 28800000L, (i + 1) * 28800000L));
    var day = new ProductionCalendar.Day(LocalDate.ofEpochDay(0), false, shifts);
    var calendar = new ProductionCalendar(ref, "UTC", LocalTime.MIDNIGHT, List.of(day), List.of());
    var segment = CalendarSegment.of(ref, id("segment-0"), new FixedCalendar(calendar.zoneId(), calendar.periods()));
    var document = "{\"published\":" + codec.writeCalendar(calendar) + ",\"segments\":[" + codec.writeSegment(segment) + "]}";
    return Map.of(scope.resourceId(), resource(scope.resourceId(), ResourceSnapshot.Kind.EXTERNAL_RESOURCE, meters, "read"),
        ref.resourceId(), resource(ref.resourceId(), ResourceSnapshot.Kind.CALENDAR, document, "readCalendar"));
  }

  public RuntimeSamplingSession runtime(PreparationLedger ledger, RuntimeAccess.Control control, Clock clock) throws Exception {
    var command = request.command();
    var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(10));
    var loader = new PassiveOperatorLoader(root, client, null, ledger.identity().sdkDigest());
    ledger.prepare(command.commandId(), command.sessionId(), command.runId(), command.digest(), () -> loader.open(command));
    ledger.prepareUnits(command);
    return new RuntimeSamplingSession(ledger, root, client,
        new RuntimeSamplingSession.Limits(4, 4000000, 2048, 100000), AVAILABLE, control, clock);
  }

  @Override public void close() { server.stop(0); }
}
