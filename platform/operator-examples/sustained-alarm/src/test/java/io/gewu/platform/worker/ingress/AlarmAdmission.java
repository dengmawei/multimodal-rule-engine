package io.gewu.platform.worker.ingress;

import io.gewu.examples.alarm.Samples;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.PartitionPlanner.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 节点取自精确包规划子进程。源、审计终点、目录回执和目标授权为受控夹具。 */
final class AlarmAdmission {
  private static Identity id(String value) { return new Identity(value); }
  private final Identity space = id("plant");
  private final Revision version = new Revision("1");
  private final PackageDigest fixture = PackageDigest.ofBytes(new byte[]{1});
  private final Map<Identity, Proof> proofs = new HashMap<>();
  private final Assets assets = new Assets(new AssetResourceRef.ReadScope(space, Set.of()), Map.of(), Map.of());
  private final Set<Format> formats = Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), version));
  private final Set<Identity> classes = Set.of(id("default"));

  private NodeSpec pin(ResolvedNode node, String raw, Role role, InputContracts inputs) {
    var context = new PackagePlanningWire.Context(version, Map.of());
    var pin = new PackagePlanningWire.Node(space, node.nodeId(), node.packageDigest(), node.operatorType(),
        version, raw, context);
    var basis = new PackagePlanningWire.Basis(id("operation"), id("attempt"), fixture);
    var definition = new PackagePlanningWire.Definition(raw, node.configFingerprint(), node.portShape());
    var discovery = PackagePlanningWire.discoveryDigest(pin, basis, definition);
    var json = PackagePlanningWire.write(new PackagePlanningWire.Request(id("request"), PlanningWire.Phase.RESOLVE,
        pin, discovery, inputs));
    var reply = new PackagePlanningWire.Response(PlanningWire.digest(json), PlanningWire.Phase.RESOLVE, "OK",
        basis, discovery, null, node, List.of());
    proofs.put(node.nodeId(), new Proof(definition, json, reply));
    return new NodeSpec(node, version, basis.validationAttempt(), role,
        role == Role.SOURCE ? new Connector(id("fixture"), fixture) : null,
        PlanningFingerprint.of("node-resource-context-v1", context));
  }

  private NodeSpec source(NodeRequirements demands) {
    var contract = Samples.snapshot();
    var requirement = new PortContract.EventRequirement(contract.recordKinds(), contract.changeSemantics().modes(),
        EventContract.TimeDomain.EVENT_TIME, List.of(), contract.qualityCodes(), true);
    var port = new PortContract("out", PortContract.Direction.OUTPUT, "source", new PortContract.Cardinality(1, 1),
        requirement, PortContract.OutputRule.RESOLVED, null);
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var node = new ResolvedNode(id("source"), "fixture.source", fixture, new ConfigView(config.value()),
        config.fingerprint(), new PortShape(List.of(port)), Map.of("out", contract), List.of(),
        demands, Map.of(), Set.of(), List.of());
    return pin(node, "{}", Role.SOURCE, new InputContracts(Map.of()));
  }

  void verify(ResolvedNode condition, String conditionJson, ResolvedNode alarm, String alarmJson, boolean strict) {
    var nodes = new ArrayList<NodeSpec>();
    var stages = new ArrayList<StageSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var layout = new ArrayList<Stage>();
    var routes = new ArrayList<Exchange>();
    var capabilities = new HashSet<>(condition.requiredCapabilities());
    capabilities.addAll(alarm.requiredCapabilities());
    var required = capabilities.stream().sorted().map(Identity::new).toList();
    var source = source(condition.requirements());
    var chain = List.of(source.resolved(), condition, alarm);
    for (int index = 0; index < chain.size(); index++) {
      var node = chain.get(index);
      var name = node.nodeId();
      var demands = node.requirements();
      var input = new ArrayList<PortMapping>();
      var output = new ArrayList<PortMapping>();
      if (index == 0) {
        nodes.add(source);
      } else {
        var from = chain.get(index - 1);
        var edge = new EdgeSpec(id("edge" + index), new PortRef(from.nodeId(), id("out")),
            new PortRef(name, id("in")), from.outputContracts().get("out"));
        var binding = new InputContracts.Binding(edge.edgeId(), from.nodeId(), "out", edge.contract());
        var inputs = new InputContracts(Map.of("in", List.of(binding)));
        nodes.add(pin(node, index == 1 ? conditionJson : alarmJson, Role.OPERATOR, inputs));
        input.add(new PortMapping(id("in"), edge.to(), edge.edgeId()));
        exchanges.add(new ExchangeSpec(edge.edgeId(), edge, from.nodeId(), name, id("out"), id("in"),
            Mode.FORWARD, demands.partition(), demands.orderingProfile()));
        routes.add(new Exchange(edge.edgeId(), from.nodeId(), name, null, List.of()));
      }
      if (index < 2) output.add(new PortMapping(id("out"), new PortRef(name, id("out")), id("edge" + (index + 1))));
      stages.add(new StageSpec(name, List.of(name), nodes.get(index).role(), demands, input, output, List.of()));
      layout.add(new Stage(name, demands.partition(), demands.orderingProfile(), required,
          List.of(new Budget(8192, 64, required)), null, List.of(new Member(id("A"), 8192, 64, null))));
    }

    var terminal = new TerminalSpec(new PortRef(alarm.nodeId(), id("out")), TerminalMode.DISCARD_AUDITED);
    var graph = new ExecutionPlan(id("rule"), fixture, fixture, fixture, nodes, stages, exchanges, List.of(terminal));
    var request = new Request(fixture, Preference.BALANCED, 1, 1, layout, routes);
    var progress = Map.of(alarm.nodeId(), RuntimeWindow.ProgressSource.VERIFIED_MARKER);
    var cutoff = Set.of(alarm.nodeId());
    var target = new Target(capabilities, formats, classes, strict ? progress : Map.of(), strict ? Set.of() : cutoff, true);
    var result = OperatorPlanAdmission.compile(graph, proofs, target, assets, request, Strategy.STABLE);
    var detail = result.details().get(2);
    assertEquals(alarm.packageDigest(), detail.digest());
    assertEquals(8192, detail.stateBytes());
    assertEquals(64, detail.timers());

    var missing = new Target(capabilities, formats, classes, Map.of(), Set.of(), true);
    var failure = assertThrows(Rejected.class,
        () -> OperatorPlanAdmission.compile(graph, proofs, missing, assets, request, Strategy.STABLE));
    assertEquals(strict ? "TRUSTED_PROGRESS_REQUIRED" : "RELIABLE_CUTOFF_REQUIRED", failure.getMessage());
    assertEquals("/nodes/sustained-alarm/config/policy", failure.pointer());
    var unsafe = new Target(capabilities, formats, classes, progress, cutoff, false);
    assertEquals("ATOMIC_RECOVERY_REQUIRED", assertThrows(Rejected.class,
        () -> OperatorPlanAdmission.compile(graph, proofs, unsafe, assets, request, Strategy.STABLE)).getMessage());
  }
}
