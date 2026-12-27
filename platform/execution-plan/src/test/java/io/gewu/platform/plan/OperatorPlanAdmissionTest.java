package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.function.Executable;
import static io.gewu.platform.plan.OperatorPlanAdmission.*;
import static io.gewu.platform.plan.PartitionPlanner.*;
import static org.junit.jupiter.api.Assertions.*;

class OperatorPlanAdmissionTest {
  private static Identity id(String name) { return new Identity(name); }
  private static PackageDigest digest(String value) { return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)); }
  // 样本发布时使用 LF，避免检出换行策略意外生成另一个测试版本。生产路径始终散列实际原文。
  private static String sample(Path path) throws Exception { return Files.readString(path).replace("\r\n", "\n"); }

  private static String config(String name) throws Exception {
    return sample(Path.of("src/test/resources/operator-admission/v1", name + ".json"));
  }

  final Identity source = id("source"), sum = id("sum"), space = id("plant");
  final Revision version = new Revision("1");
  final AssetResourceRef meters = new AssetResourceRef(space, AssetResourceRef.Kind.METERING_SCOPE, id("workshop"), version);
  final AssetResourceRef calendar = new AssetResourceRef(space, AssetResourceRef.Kind.PRODUCTION_CALENDAR, id("line"), new Revision("3"));
  final Set<String> caps = Set.of("KEYED_STATE_V1", "MANAGED_CALLBACKS_V2.EVENT.DUAL.WINDOW");
  final Set<Format> formats = Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), version));
  final Map<Identity, RuntimeWindow.ProgressSource> progress = Map.of(source, RuntimeWindow.ProgressSource.VERIFIED_MARKER,
      sum, RuntimeWindow.ProgressSource.VERIFIED_MARKER);
  final Set<Identity> classes = Set.of(id("default"));
  final Set<Identity> cutoff = Set.of(source, sum);
  final Map<Identity, Proof> proofs = new HashMap<>();
  final Map<Identity, ResourceSnapshot> resources = new HashMap<>();
  final EventContract.KeySemantics key = new EventContract.KeySemantics("line", List.of("entityKey"), id("text"));
  final NodeRequirements demands = new NodeRequirements(new NodeRequirements.Partition(id("line"), key),
      new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, id("event-ms"), false, false), id("ordered"),
      NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND), id("append"), id("default"));
  final EventContract output = new EventContract(id("usage"), Set.of("ROW"),
      Map.of("amount", new EventContract.Field(ValueType.Primitive.INT64, true, "kWh", "usage")), key,
      new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1000000, Map.of()),
      new EventContract.ChangeSemantics(demands.outputChanges(), List.of(), true), Set.of("DERIVED"));
  Target target = new Target(caps, formats, classes, progress, cutoff, true);
  Assets assets;
  ExecutionPlan plan;
  long bytes = 1024, timers = 64, quota = 1024;
  String expectedUnit = "kWh";

  @BeforeEach void prepare() throws Exception {
    var root = Path.of("../contract-json/src/test/resources/metering-calendar/v1");
    var docs = Map.of(meters, sample(root.resolve("scope.json")), calendar, sample(root.resolve("calendar-v3.json")));
    assets = new Assets(new AssetResourceRef.ReadScope(space, docs.keySet()), docs, Map.of());
    for (var ref : docs.keySet()) {
      boolean meter = ref.equals(meters);
      resources.put(ref.resourceId(), new ResourceSnapshot(ref.resourceId(),
          meter ? ResourceSnapshot.Kind.RELATION : ResourceSnapshot.Kind.CALENDAR, digest(docs.get(ref)),
          new PublicValue.ObjectValue(Map.of()), Set.of(meter ? "readMetering" : "readCalendar")));
    }
    graph(config("shift"), "{\"policy\":\"STRICT\"}");
  }

  private NodeSpec node(Identity id, String raw, InputContracts inputs) {
    return node(id, raw, inputs, "test.window");
  }

  private NodeSpec node(Identity id, String raw, InputContracts inputs, String type) {
    boolean first = id.equals(source);
    var snapshots = first ? resources : Map.<Identity, ResourceSnapshot>of();
    var deps = new HashMap<Identity, PackageDigest>();
    snapshots.forEach((name, resource) -> deps.put(name, resource.contentDigest()));
    var context = new PackagePlanningWire.Context(version, snapshots);
    var pin = new PackagePlanningWire.Node(space, id, digest("zip"), type, version, raw, context);
    var basis = new PackagePlanningWire.Basis(id("operation"), id("attempt"), digest("inventory"));
    var config = new ConfigurationJsonCodec().canonicalize(raw);
    var wanted = new PortContract.EventRequirement(output.recordKinds(), demands.outputChanges(),
        EventContract.TimeDomain.EVENT_TIME, List.of(new PortContract.FieldRequirement("amount",
        ValueType.Primitive.INT64, false, first ? "kWh" : expectedUnit)), output.qualityCodes(), true);
    var port = new PortContract("usage", first ? PortContract.Direction.OUTPUT : PortContract.Direction.INPUT,
        "usage", new PortContract.Cardinality(1, 1), wanted,
        first ? PortContract.OutputRule.RESOLVED : PortContract.OutputRule.NONE, null);
    var shape = new PortShape(List.of(port));
    var definition = new PackagePlanningWire.Definition(config.json(), config.fingerprint(), shape);
    var discovery = PackagePlanningWire.discoveryDigest(pin, basis, definition);
    var json = PackagePlanningWire.write(new PackagePlanningWire.Request(id("request"), PlanningWire.Phase.RESOLVE,
        pin, discovery, inputs));
    var state = new StateDescriptor(id, "usage", StateDescriptor.Kind.VALUE, key, ValueType.Primitive.INT64, null,
        ManagedTime.WINDOW_NAMESPACE, id("public-value-json"), version, StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(64, 1));
    var node = new ResolvedNode(id, pin.operatorType(), pin.packageDigest(), new ConfigView(config.value()),
        config.fingerprint(), shape, first ? Map.of("usage", output) : Map.of(), List.of(state), demands, deps, caps, List.of());
    var response = new PackagePlanningWire.Response(PlanningWire.digest(json), PlanningWire.Phase.RESOLVE, "OK",
        basis, discovery, null, node, List.of());
    proofs.put(id, new Proof(definition, json, response));
    return new NodeSpec(node, version, basis.validationAttempt(), first ? Role.SOURCE : Role.SINK,
        new Connector(id("fixture"), digest("connector")), PlanningFingerprint.of("node-resource-context-v1", context),
        snapshots);
  }

  private void graph(String from, String to) {
    var port = id("usage");
    var edge = new EdgeSpec(id("edge"), new PortRef(source, port), new PortRef(sum, port), output);
    var binding = new InputContracts.Binding(edge.edgeId(), source, port.value(), output);
    var nodes = List.of(node(source, from, new InputContracts(Map.of())),
        node(sum, to, new InputContracts(Map.of("usage", List.of(binding)))));
    var stages = List.of(new StageSpec(source, List.of(source), Role.SOURCE, demands, List.of(),
            List.of(new PortMapping(port, edge.from(), edge.edgeId())), List.of()),
        new StageSpec(sum, List.of(sum), Role.SINK, demands, List.of(new PortMapping(port, edge.to(), edge.edgeId())),
            List.of(), List.of()));
    var exchange = new ExchangeSpec(id("exchange"), edge, source, sum, port, port, Mode.FORWARD,
        demands.partition(), demands.orderingProfile());
    plan = new ExecutionPlan(id("rules"), digest("graph"), digest("input"), digest("plan"),
        nodes, stages, List.of(exchange), List.of());
  }

  private Compiled compilePlan() {
    var required = caps.stream().map(Identity::new).toList();
    var stages = plan.stages().stream().map(s -> new Stage(s.stageId(), demands.partition(), demands.orderingProfile(),
        required, List.of(new Budget(quota, 64, required)), null, List.of(new Member(id("lineA"), bytes, timers, null)))).toList();
    var request = new Request(plan.planFingerprint(), Preference.BALANCED, 1, 1, stages,
        List.of(new Exchange(id("exchange"), source, sum, null, List.of())));
    return compile(plan, proofs, target, assets, request, Strategy.STABLE);
  }

  private void fails(String code, String pointer, Executable call) {
    var failure = assertThrows(Rejected.class, call);
    assertEquals(code, failure.getMessage());
    assertEquals(pointer, failure.pointer());
  }

  @Test void compilesShiftWithVerifiedScopeAndProjectsTheActualPlan() throws Exception {
    var result = compilePlan();
    assertEquals(1024, result.details().get(0).stateBytes());
    assertEquals(64, result.details().get(0).timers());
    var layout = result.partitions();
    LogicalPartitionPlan.read(layout.digest(), layout.payload()).request().requireGraph(plan);
    var preview = result.preview(new WorkbenchMessages.GraphRef("plant", "energy", "1"), "preview", 1, source, "snapshot");
    assertTrue(preview.explanation().contains("2 块表互斥汇总"));
    assertEquals(result.fingerprint().value(), preview.plan().planFingerprint());
    var codec = new WorkbenchJsonCodec();
    assertEquals(preview, codec.read(codec.write(new WorkbenchJsonCodec.Message("plan", preview))).data());
    assertEquals(codec.read(config("preview")).data(), preview);
    assertEquals(config("partitions"), layout.payload());
    assertEquals(result.fingerprint(), compilePlan().fingerprint());

    graph(config("overlap").replace("SUM", "COLUMNS"), "{\"policy\":\"STRICT\"}");
    var columns = compilePlan();
    assertTrue(columns.details().get(0).scope().contains("分列核对"));
    assertNotEquals(result.fingerprint(), columns.fingerprint());
  }

  @Test void rejectsIncludedMeterShiftedWindowAndWrongCalendar() throws Exception {
    graph(config("overlap"), "{\"policy\":\"STRICT\"}");
    fails("INCLUDED_METER", "/nodes/source/config/metering/selected/0", this::compilePlan);
    graph(config("shift"), config("shifted"));
    fails("WINDOW_START_MISMATCH", "/nodes/sum/config/window/startMillis", this::compilePlan);
    graph(config("shift"), config("shifted").replace("176860806", "176860800")
        .replace("176865126", "176865120").replace("consumption", "instant"));
    fails("WINDOW_METRIC_MISMATCH", "/nodes/sum/config/window/metric", this::compilePlan);
    graph(config("shift").replace("176865120", "176865121"), config("shifted"));
    fails("CALENDAR_WINDOW_MISMATCH", "/nodes/source/config/window/calendar", this::compilePlan);
  }

  @Test void rejectsWrongDigestAndPermissionLoss() {
    var proof = proofs.get(source);
    proofs.put(source, new Proof(proof.definition(), proof.resolutionJson() + " ", proof.response()));
    fails("RESOLUTION_PROOF_MISMATCH", "/nodes/source/requestDigest", this::compilePlan);
    proofs.put(source, proof);
    var documents = assets.documents();
    assets = new Assets(assets.access(), Map.of(meters, "{}", calendar, documents.get(calendar)), Map.of());
    fails("RESOURCE_DIGEST_MISMATCH", "/nodes/source/config/metering/resourceId", this::compilePlan);
    assets = new Assets(new AssetResourceRef.ReadScope(space, Set.of(calendar)), documents, Map.of());
    fails("SCOPE_DENIED", "/nodes/source/config/metering/ref", this::compilePlan);
  }

  @Test void rechecksThePackagePinEvenWhenTheRequestDigestIsCorrect() {
    var original = proofs.remove(source);
    fails("PACKAGE_PROOF_REQUIRED", "/nodes/source/packageDigest", this::compilePlan);
    var response = original.response();
    String changed = original.resolutionJson().replace(digest("zip").value(), digest("replacement").value());
    var mismatch = new PackagePlanningWire.Response(PlanningWire.digest(changed), response.phase(), response.code(),
        response.basis(), response.discoveryDigest(), null, response.resolved(), List.of());
    proofs.put(source, new Proof(original.definition(), changed, mismatch));
    fails("PACKAGE_DIGEST_MISMATCH", "/nodes/source/packageDigest", this::compilePlan);
  }

  @Test void capturesBothRpcBodiesAndRejectsCrossAttemptSubstitution() {
    var proof = proofs.get(source);
    var reply = proof.response();
    var pin = PackagePlanningWire.request(proof.resolutionJson()).node();
    var first = PackagePlanningWire.write(new PackagePlanningWire.Request(id("discover"), PlanningWire.Phase.DISCOVER,
        pin, null, null));
    var discovery = PackagePlanningWire.write(new PackagePlanningWire.Response(PlanningWire.digest(first),
        PlanningWire.Phase.DISCOVER, "OK", reply.basis(), reply.discoveryDigest(), proof.definition(), null, List.of()));
    var second = PackagePlanningWire.write(reply);
    assertEquals(proof, Proof.capture(first, discovery, proof.resolutionJson(), second));
    fails("DISCOVERY_PROOF_MISMATCH", "/nodes/source/requestDigest",
        () -> Proof.capture(first + " ", discovery, proof.resolutionJson(), second));

    var changed = new PackagePlanningWire.Basis(reply.basis().catalogOperation(), id("other"), reply.basis().inventoryDigest());
    var other = PackagePlanningWire.write(new PackagePlanningWire.Response(reply.requestDigest(), reply.phase(),
        "OK", changed, reply.discoveryDigest(), null, reply.resolved(), List.of()));
    fails("DISCOVERY_DIGEST_MISMATCH", "/nodes/source/discoveryDigest",
        () -> Proof.capture(first, discovery, proof.resolutionJson(), other));
  }

  @Test void onlyAnUnambiguousEventClockCanOmitPolicy() throws Exception {
    graph(config("shift"), "{}");
    fails("TEXT_REQUIRED", "/nodes/sum/config/policy", this::compilePlan);
    var rules = new ManagedRules(plan.nodes().get(1), target, assets);
    var eventTime = new ManagedProfile(ManagedProfile.Entry.EVENT, ManagedProfile.Clocks.EVENT_TIME, Set.of());
    assertEquals("等待可信事件进度", rules.clock(eventTime));
    var unavailable = new Target(caps, formats, classes, Map.of(), cutoff, true);
    fails("TRUSTED_PROGRESS_REQUIRED", "/nodes/sum/config/policy",
        () -> new ManagedRules(plan.nodes().get(1), unavailable, assets).clock(eventTime));
  }

  @Test void deltaMatchesCanonicalScopeAndOnlyAdmitsTheSelectedMeterDomain() {
    var codec = new MeteringResourceJsonCodec();
    var body = codec.writeScope(codec.readScope(assets.documents().get(meters), meters, assets.access()));
    resources.clear();
    resources.put(meters.resourceId(), new ResourceSnapshot(meters.resourceId(), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        digest(body), new ConfigurationJsonCodec().canonicalize(body).value(), Set.of("read")));
    var config = """
        {"spaceId":"plant","scopeId":"workshop","scopeVersion":"1",
         "direction":"IMPORT","unit":"kWh","multiplierOwner":"SOURCE"}
        """;
    var keys = new HashMap<Identity, Set<Identity>>();
    java.util.function.Consumer<String> evaluate = raw -> {
      var spec = node(source, raw, new InputContracts(Map.of()), "gewu.industrial.meter-delta");
      new ManagedRules(spec, target, assets).metering("", keys);
    };
    evaluate.accept(config);
    assertEquals(Set.of(id("M01"), id("M11"), id("M12"), id("M13"), id("M14")), keys.get(source));
    fails("METER_SCOPE_INCOMPATIBLE", "/nodes/source/config/scopeId",
        () -> evaluate.accept(config.replace("SOURCE", "RULE")));
    fails("VERSION_INVALID", "/nodes/source/config/scopeVersion", () -> evaluate.accept(config.replace("1", "01")));
    fails("SPACE_MISMATCH", "/nodes/source/config/spaceId", () -> evaluate.accept(config.replace("plant", "other")));
    resources.put(meters.resourceId(), new ResourceSnapshot(meters.resourceId(), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        digest(body), new PublicValue.ObjectValue(Map.of()), Set.of("read")));
    fails("RESOURCE_DIGEST_MISMATCH", "/nodes/source/config/scopeId", () -> evaluate.accept(config));
  }

  @Test void separateCapabilitiesDoNotProveCombinedRecoveryTimeOrState() {
    target = new Target(Set.of("KEYED_STATE_V1", "EVENT_TIME_TIMER_V1"), formats, classes, progress, cutoff, true);
    fails("MANAGED_COMBINATION_MISSING", "/nodes/source/requiredCapabilities", this::compilePlan);
    target = new Target(caps, formats, classes, progress, cutoff, false);
    fails("ATOMIC_RECOVERY_REQUIRED", "/nodes/source/stateDescriptors", this::compilePlan);
    target = new Target(caps, formats, classes, Map.of(), cutoff, true);
    fails("TRUSTED_PROGRESS_REQUIRED", "/nodes/source/config/policy", this::compilePlan);
    target = new Target(caps, formats, classes, progress, Set.of(), true);
    fails("RELIABLE_CUTOFF_REQUIRED", "/nodes/source/config/policy", this::compilePlan);
    target = new Target(caps, Set.of(), classes, progress, cutoff, true);
    fails("STATE_FORMAT_UNSUPPORTED", "/nodes/source/stateDescriptors/0/stateFormatVersion", this::compilePlan);
  }

  @Test void refusesBudgetBelowAllOpenWindowsAndActions() {
    bytes = 1023;
    fails("PARTITION_STATE_UNDERESTIMATED", "/stages/source/members/lineA/stateBytes", this::compilePlan);
    bytes = 1024;
    timers = 63;
    fails("PARTITION_TIMER_UNDERESTIMATED", "/stages/source/members/lineA/timers", this::compilePlan);
    timers = 64;
    quota = 1023;
    fails("PARTITION_STATE_LIMIT", "/stages/source/budgets", this::compilePlan);
  }

  @Test void refusesIncompatibleInputUnits() throws Exception {
    expectedUnit = "Wh";
    graph(config("shift"), "{\"policy\":\"STRICT\"}");
    fails("FIELD_UNIT_MISMATCH", "/nodes/sum/ports/usage/fields/amount", this::compilePlan);
  }
}
