package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionPlanner.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.domain.PreparedGraphSnapshot;
import java.nio.file.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.*;
import static org.junit.jupiter.api.Assertions.*;

/** 原 ZIP 中的规划器和工厂，受控来源、目录回执和资产授权。输入协议与上游两条专项一致。 */
final class TrialFixture {
  static Identity id(String value) { return new Identity(value); }
  static final Identity SPACE = id("plant");
  static final Revision VERSION = new Revision("1");
  static final PackageDigest SOURCE = PackageDigest.ofBytes(new byte[]{1});
  static final Path EXAMPLES = Path.of("../operator-examples");
  final Map<String, TrialCatalog.ProofPair> proofs = new HashMap<>();
  final List<NodeSpec> nodes = new ArrayList<>();
  final List<ExchangeSpec> exchanges = new ArrayList<>();
  final List<Stage> layouts = new ArrayList<>();
  final List<Exchange> routes = new ArrayList<>();
  final Path root;
  final boolean window;
  final boolean strict;
  final AssetBindingSnapshot snapshot;
  PreparedGraphSnapshot draft;
  TrialCatalog.Bundle bundle;

  TrialFixture(Path root, boolean window, boolean strict, List<TrialReplay.Script> scripts) throws Exception {
    this.root = root;
    this.window = window;
    this.strict = strict;
    snapshot = binding();
    var deps = new TreeMap<String, PublicValue>();
    snapshot.members().forEach(key -> deps.put(key.value(), new Int32Value(1)));
    var relation = new ResourceSnapshot(id("unit-members"), ResourceSnapshot.Kind.RELATION,
        snapshot.ref().contentDigest(), new ObjectValue(Map.of("group", new TextValue("U01"),
        "members", new ObjectValue(deps))), Set.of("readMembers"));
    var resources = window ? Map.of(relation.resourceId(), relation) : Map.<Identity,ResourceSnapshot>of();
    var contract = input();
    try (var packages = new TrialPackages()) {
      var first = resolve(packages, 1, window ? "window-aggregation" : "condition-routing",
          window ? "window-statistics" : "named-condition", window ? STATS : CONDITION, contract, Map.of());
      var source = source(contract, first.node().requirements());
      var last = resolve(packages, 2, window ? "window-aggregation" : "sustained-alarm",
          window ? "same-window" : "sustained-alarm", window ? GROUP : ALARM,
          first.node().outputContracts().get("out"), resources);
      pin(0, source, Map.of());
      pin(1, first, Map.of());
      pin(2, last, resources);
    }
    var graph = Map.of("nodes", nodes.stream().map(spec -> {
      var node = spec.resolved();
      return Map.of("nodeId", node.nodeId().value(), "packageDigest", node.packageDigest().value(),
          "operatorType", node.operatorType(), "catalogGeneration", "1", "configJson",
          PackagePlanningWire.request(proofs.get(node.nodeId().value()).resolution()).node().configJson());
    }).toList(), "edges", exchanges.stream().map(e -> Map.of("edgeId", e.edge().edgeId().value(),
        "from", Map.of("nodeId", e.edge().from().nodeId().value(), "portId", "out"),
        "to", Map.of("nodeId", e.edge().to().nodeId().value(), "portId", "in"))).toList(),
        "terminals", List.of(Map.of("nodeId","n2","portId","out","mode","DISCARD_AUDITED")));
    var input = GraphDocuments.input("save", "0", "试算", GraphDocuments.write(graph), "{}");
    draft = input.withAnalysis("INVALID", Map.of("status","INVALID","diagnostics",
        List.of(Map.of("code","STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED"))));
    var graphDigest = PackageDigest.ofBytes(input.graphJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var basis = PlanningFingerprint.of("trial-resolutions", nodes.stream().map(n ->
        PackagePlanningWire.response(proofs.get(n.resolved().nodeId().value()).resolved()).discoveryDigest()).toList());
    var fingerprint = PlanningFingerprint.of("trial-plan", List.of(graphDigest, basis, id("fixture"), SOURCE));
    var layout = LogicalPartitionPlan.freeze(new Request(fingerprint, Preference.BALANCED, 1, 1, layouts, routes), Strategy.STABLE);
    bundle = new TrialCatalog.Bundle(nodes.get(0).connector(), layout.digest().value(), layout.payload(), proofs,
        "snapshot-1", "U01", "1", snapshot.ref().contentDigest().value(),
        window ? new AssetBindingSnapshotJsonCodec().write(snapshot) : null, "1", scripts);
  }

  private record Node(ResolvedNode node, String raw, InputContracts inputs) {}

  private Node resolve(TrialPackages packages, int index, String module, String name, String type,
                       EventContract input, Map<Identity, ResourceSnapshot> resources) throws Exception {
    var path = EXAMPLES.resolve(module);
    var zip = path.resolve("target/packages/" + name + "-1.0.0.zip");
    var digest = PackageDigest.ofBytes(Files.readAllBytes(zip));
    Files.copy(zip, root.resolve(digest.value().substring(7) + ".zip"), StandardCopyOption.REPLACE_EXISTING);
    var planner = (OperatorPlanner) packages.load(root, digest, type);
    var json = Files.readString(path.resolve("package/" + (type.equals(ALARM) ? "" : name + ".") + "example.json"));
    var config = new ConfigurationJsonCodec().canonicalize(strict ? json.replace("TIMELY","STRICT")
        : json.replace("STRICT","TIMELY"));
    var inputs = new InputContracts(Map.of("in", List.of(new InputContracts.Binding(
        id("e" + index), id("n" + (index - 1)), "out", input))));
    var context = new ResolveContext(id("n" + index), VERSION, resources, CAPS,
        new ResolveContext.Binding(digest, type, config.fingerprint()));
    var node = planner.resolve(context, new ConfigView(config.value()), inputs);
    assertTrue(node.diagnostics().isEmpty(), node.diagnostics()::toString);
    return new Node(node, config.json(), inputs);
  }

  private Node source(EventContract contract, NodeRequirements demands) {
    demands = new NodeRequirements(demands.partition(), demands.time(), demands.orderingProfile(),
        demands.asyncMode(), contract.changeSemantics().modes(), demands.publicationProfile(), demands.resourceClass());
    var requirement = new PortContract.EventRequirement(contract.recordKinds(), contract.changeSemantics().modes(),
        EventContract.TimeDomain.EVENT_TIME, List.of(), contract.qualityCodes(), !window);
    var port = new PortContract("out", PortContract.Direction.OUTPUT, "source", new PortContract.Cardinality(1, 1),
        requirement, PortContract.OutputRule.RESOLVED, null);
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var node = new ResolvedNode(id("n0"), "fixture.source", SOURCE, new ConfigView(config.value()), config.fingerprint(),
        new PortShape(List.of(port)), Map.of("out", contract), List.of(), demands, Map.of(), Set.of(), List.of());
    return new Node(node, "{}", new InputContracts(Map.of()));
  }

  private void pin(int i, Node resolved, Map<Identity, ResourceSnapshot> resources) {
    var node = resolved.node();
    var name = node.nodeId();
    var context = new PackagePlanningWire.Context(VERSION, resources);
    var pin = new PackagePlanningWire.Node(SPACE, name, node.packageDigest(), node.operatorType(),
        VERSION, resolved.raw(), context);
    var basis = new PackagePlanningWire.Basis(id("operation"), id("attempt"), SOURCE);
    var definition = new PackagePlanningWire.Definition(resolved.raw(), node.configFingerprint(), node.portShape());
    var discovery = PackagePlanningWire.discoveryDigest(pin, basis, definition);
    var a = PackagePlanningWire.write(new PackagePlanningWire.Request(id("d"), PlanningWire.Phase.DISCOVER,
        pin, null, null));
    var b = PackagePlanningWire.write(new PackagePlanningWire.Response(PlanningWire.digest(a), PlanningWire.Phase.DISCOVER,
        "OK", basis, discovery, definition, null, List.of()));
    var c = PackagePlanningWire.write(new PackagePlanningWire.Request(id("r"), PlanningWire.Phase.RESOLVE,
        pin, discovery, resolved.inputs()));
    var d = PackagePlanningWire.write(new PackagePlanningWire.Response(PlanningWire.digest(c), PlanningWire.Phase.RESOLVE,
        "OK", basis, discovery, null, node, List.of()));
    proofs.put(name.value(), new TrialCatalog.ProofPair(a,b,c,d));
    var role = i == 0 ? Role.SOURCE : Role.OPERATOR;
    nodes.add(new NodeSpec(node, VERSION, basis.validationAttempt(), role,
        i == 0 ? new Connector(id("fixture"), SOURCE) : null, PlanningFingerprint.of("node-resource-context-v1", context),
        resources));

    var demand = node.requirements();
    if (i > 0) {
      var from = nodes.get(i - 1).resolved();
      var edge = new EdgeSpec(id("e" + i), new PortRef(from.nodeId(), id("out")),
          new PortRef(name, id("in")), from.outputContracts().get("out"));
      boolean remap = window && i == 2;
      exchanges.add(new ExchangeSpec(edge.edgeId(), edge, from.nodeId(), name, id("out"), id("in"),
          remap ? Mode.KEY_BY : Mode.FORWARD, demand.partition(), demand.orderingProfile()));
      routes.add(remap ? Exchange.toGroup(edge.edgeId(), from.nodeId(), name, snapshot)
          : new Exchange(edge.edgeId(), from.nodeId(), name, null, List.of()));
    }
    var required = CAPS.stream().sorted().map(Identity::new).toList();
    var keys = window && i < 2 ? snapshot.members() : List.of(id("U01"));
    layouts.add(new Stage(name, demand.partition(), demand.orderingProfile(), required,
        List.of(new Budget(65536, 128, required)), null, keys.stream().map(k -> new Member(k, 16384, 64, null)).toList()));
  }

  private AssetBindingSnapshot binding() {
    var point = id("temperature");
    var field = "properties.temperature";
    var stream = new DataStreamContract(1, new DataStreamContract.StreamRef(SPACE, id("source"), point,
        VERSION, VERSION), List.of(new DataStreamContract.PointField(field, point, INT32, "℃")));
    return new AssetBindingSnapshotJsonCodec().freeze(id("U01"), VERSION, stream,
        new AssetBindingSnapshot.TemplatePoint(id("pump"), point, INT32, "℃"), List.of(id("P101"), id("P102")),
        Map.of(id("P101"), new AssetBindingSnapshot.Binding(id("a"), id("D1"), field, id("t1"), VERSION),
            id("P102"), new AssetBindingSnapshot.Binding(id("b"), id("D2"), field, id("t2"), VERSION)));
  }

  private EventContract input() {
    var fields = new TreeMap<String, EventContract.Field>();
    if (window) {
      fields.put("sampleId", new EventContract.Field(STRING, true, null, null));
      fields.put("value", new EventContract.Field(new ValueType.NullableType(new ValueType.DecimalType(30, 6)),
          true, "℃", "temperature"));
      fields.put("validUntil", new EventContract.Field(INT64, true, null, "exclusiveMillis"));
    } else {
      fields.put("groupId", new EventContract.Field(STRING, true, null, null));
      fields.put("effectiveTime", new EventContract.Field(TIMESTAMP, true, null, null));
      fields.put("meanTemperature", new EventContract.Field(new ValueType.NullableType(new ValueType.DecimalType(24, 6)),
          true, "Cel", null));
      fields.put("membersComplete", new EventContract.Field(BOOLEAN, true, null, null));
      fields.put("membersVersion", new EventContract.Field(STRING, true, null, null));
      fields.put("validUntil", new EventContract.Field(TIMESTAMP, true, null, null));
    }
    var kind = window ? "windowReading" : "group-temperature-snapshot";
    return new EventContract(id(window ? kind + "-v1" : kind), Set.of(kind), fields,
        new EventContract.KeySemantics(window ? "device" : "group", List.of("entityKey"),
            id(window ? "device-key" : "group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            window ? Map.of() : Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(window ? EventContract.ChangeMode.APPEND : EventContract.ChangeMode.UPSERT),
            window ? List.of() : List.of("groupId"), true), window ? Set.of("GOOD","BAD") : Set.of("GOOD","UNKNOWN"));
  }
}
