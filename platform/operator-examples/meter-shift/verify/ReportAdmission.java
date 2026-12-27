package io.gewu.examples.metershift;

import io.gewu.examples.metershift.ReportArchiveTest.Loaded;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.*;
import java.util.*;

import static io.gewu.examples.metershift.ReportHost.*;
import static org.junit.jupiter.api.Assertions.*;

/** 控制侧的目录回执、测点映射源与资源授权为本地夹具。准入、端口校验、分区和指纹使用实际编译器。 */
final class ReportAdmission {
  private static final Revision VERSION = new Revision("1");
  private static final Identity SPACE = PARTITION.spaceId();
  private final List<NodeSpec> nodes = new ArrayList<>();
  private final Map<Identity, Proof> proofs = new LinkedHashMap<>();
  private final List<ExchangeSpec> exchanges = new ArrayList<>();

  private void add(ResolvedNode node, Map<Identity, ResourceSnapshot> resources, String raw, InputContracts inputs) {
    var key = node.nodeId();
    var context = new PackagePlanningWire.Context(VERSION, resources);
    var pin = new PackagePlanningWire.Node(SPACE, key, node.packageDigest(), node.operatorType(), VERSION, raw, context);
    var basis = new PackagePlanningWire.Basis(id("operation"), id("local-" + key.value()), DIGEST);
    var config = CONFIG.canonicalize(raw);
    var definition = new PackagePlanningWire.Definition(config.json(), config.fingerprint(), node.portShape());
    var digest = PackagePlanningWire.discoveryDigest(pin, basis, definition);
    var first = PackagePlanningWire.write(new PackagePlanningWire.Request(id("discover"),
        PlanningWire.Phase.DISCOVER, pin, null, null));
    var discovered = new PackagePlanningWire.Response(PlanningWire.digest(first),
        PlanningWire.Phase.DISCOVER, "OK", basis, digest, definition, null, List.of());
    var second = PackagePlanningWire.write(new PackagePlanningWire.Request(id("resolve"),
        PlanningWire.Phase.RESOLVE, pin, digest, inputs));
    var resolved = new PackagePlanningWire.Response(PlanningWire.digest(second),
        PlanningWire.Phase.RESOLVE, "OK", basis, digest, null, node, List.of());
    proofs.put(key, Proof.capture(first, PackagePlanningWire.write(discovered), second, PackagePlanningWire.write(resolved)));

    boolean source = inputs.byPort().isEmpty();
    nodes.add(new NodeSpec(node, VERSION, basis.validationAttempt(), source ? Role.SOURCE : Role.OPERATOR,
        source ? new Connector(id("fixture"), DIGEST) : null,
        PlanningFingerprint.of("node-resource-context-v1", context), resources));
    if (source) return;
    var binding = inputs.byPort().get("in").get(0);
    var edge = new EdgeSpec(binding.edgeId(), new PortRef(binding.upstreamNodeId(), id(binding.upstreamPortId())),
        new PortRef(key, id("in")), binding.contract());
    var demand = node.requirements();
    exchanges.add(new ExchangeSpec(edge.edgeId(), edge, stage(binding.upstreamNodeId()), stage(key),
        edge.edgeId(), id("in"), Mode.FORWARD, demand.partition(), demand.orderingProfile()));
  }

  private static Identity stage(Identity key) {
    return key.equals(id("delta")) ? PARTITION.stageId() : key;
  }

  private void report(Loaded report, View view) {
    var node = report.node();
    add(node, report.resources(), config(view, 5 * MINUTE), ReportArchiveTest.reportInput(node.nodeId(), report.input()));
  }

  Compiled compile(Loaded delta, Loaded shift, Loaded day, List<MeteringScope.Point> points) {
    var config = CONFIG.canonicalize("{}");
    var port = new PortContract("out", PortContract.Direction.OUTPUT, "output", new PortContract.Cardinality(1, 1),
        delta.node().portShape().require("in").requirement(), PortContract.OutputRule.RESOLVED, null);
    var inlet = new ResolvedNode(id("source"), "fixture.reading", DIGEST, new ConfigView(config.value()),
        config.fingerprint(), new PortShape(List.of(port)), Map.of("out", delta.input()), List.of(),
        delta.node().requirements(), Map.of(), Set.of("PORT_DISCOVERY_V1"), List.of());
    add(inlet, Map.of(), "{}", new InputContracts(Map.of()));
    add(delta.node(), delta.resources(), METER, inputs(delta.input()));
    report(shift, View.SHIFT);
    report(day, View.NATURAL_DAY);

    var stages = new ArrayList<StageSpec>();
    var placements = new ArrayList<PartitionPlanner.Stage>();
    var classes = new HashSet<Identity>();
    for (var spec : nodes) {
      var node = spec.resolved();
      var key = stage(node.nodeId());
      var demands = node.requirements();
      classes.add(demands.resourceClass());
      var in = exchanges.stream().filter(e -> e.toStage().equals(key))
          .map(e -> new PortMapping(e.inputStagePort(), e.edge().to(), e.edge().edgeId())).toList();
      var out = exchanges.stream().filter(e -> e.fromStage().equals(key))
          .map(e -> new PortMapping(e.outputStagePort(), e.edge().from(), e.edge().edgeId())).toList();
      stages.add(new StageSpec(key, List.of(node.nodeId()), spec.role(), demands, in, out, List.of()));
      var caps = node.requiredCapabilities().stream().sorted().map(Identity::new).toList();
      long bytes = node.stateDescriptors().stream().mapToLong(s -> s.resourceLimit().maximumBytes()).sum();
      placements.add(new PartitionPlanner.Stage(key, demands.partition(), demands.orderingProfile(), caps,
          List.of(new PartitionPlanner.Budget(bytes, 64, caps)), null,
          List.of(new PartitionPlanner.Member(id("M01"), bytes, 64, null))));
    }

    var terminals = List.of(shift, day).stream().map(report -> new TerminalSpec(
        new PortRef(report.node().nodeId(), id("out")), TerminalMode.DISCARD_AUDITED)).toList();
    var fingerprint = PlanningFingerprint.of("meter-report-plan", List.of(
        nodes.stream().map(NodeSpec::resolved).toList(),
        exchanges.stream().map(e -> List.of(e.exchangeId(), e.fromStage(), e.toStage(), e.mode())).toList(),
        terminals.stream().map(t -> List.of(t.output().nodeId(), t.output().portId(), t.mode())).toList()));
    var plan = new ExecutionPlan(id("meter-reports"), fingerprint, fingerprint, fingerprint, nodes, stages,
        exchanges, terminals);
    var routes = exchanges.stream().map(e -> new PartitionPlanner.Exchange(e.exchangeId(), e.fromStage(),
        e.toStage(), null, List.of())).toList();
    var request = new PartitionPlanner.Request(fingerprint, null, 1, 1, placements, routes);
    var ref = new AssetResourceRef(SPACE, AssetResourceRef.Kind.METERING_SCOPE, SCOPE, VERSION);
    var body = CODEC.writeScope(new MeteringScope(ref, 0, 2_000_000_000_000L, points));
    var assets = new Assets(new AssetResourceRef.ReadScope(SPACE, Set.of(ref, REF)), Map.of(ref, body), Map.of());
    var formats = Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), VERSION),
        new Format(StateDescriptor.Kind.MAP, id("public-value-json"), VERSION));
    var target = new Target(AVAILABLE, formats, classes,
        Map.of(delta.node().nodeId(), RuntimeWindow.ProgressSource.VERIFIED_MARKER),
        Set.of(shift.node().nodeId(), day.node().nodeId()), true);
    var admitted = OperatorPlanAdmission.compile(plan, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
    assertEquals(4, admitted.details().size());
    System.out.println("compiled=" + admitted.fingerprint().value() + " config=" + delta.node().configFingerprint().value());
    return admitted;
  }
}
