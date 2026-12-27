package io.gewu.examples.eventcount;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.eventcount.Samples.*;
import static org.junit.jupiter.api.Assertions.*;

/** 精确包的解析节点接入真实编译器。目录回执外壳、追加来源、目标额度均为受控夹具。 */
final class AdmissionCheck {
  private static final Revision VERSION = new Revision("1");
  private static final Identity SPACE = new Identity("plant");
  private static final Identity SOURCE = new Identity("upstream");
  private static final Identity EDGE = new Identity("edge");
  private static final Identity OUT = new Identity("out");
  private static final Identity IN = new Identity("in");
  private static final Identity EXCHANGE = new Identity("handoff");
  private final Map<Identity, Proof> proofs = new HashMap<>();
  private final ExecutionPlan graph;
  private final Set<String> caps;

  AdmissionCheck(ResolvedNode node, String json) {
    var demand = node.requirements();
    caps = node.requiredCapabilities();
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var port = new PortContract("out", PortContract.Direction.OUTPUT, "output", new PortContract.Cardinality(1, 1),
        node.portShape().require("in").requirement(), PortContract.OutputRule.RESOLVED, null);
    var source = new ResolvedNode(SOURCE, "fixture.source", DIGEST, new ConfigView(config.value()), config.fingerprint(),
        new PortShape(List.of(port)), Map.of("out", input()), List.of(), demand, Map.of(), Set.of(), List.of());
    var edge = new EdgeSpec(EDGE, new PortRef(SOURCE, OUT), new PortRef(NODE, IN), input());
    var stages = List.of(
        new StageSpec(SOURCE, List.of(SOURCE), Role.SOURCE, demand, List.of(),
            List.of(new PortMapping(OUT, edge.from(), EDGE)), List.of()),
        new StageSpec(NODE, List.of(NODE), Role.OPERATOR, demand,
            List.of(new PortMapping(IN, edge.to(), EDGE)), List.of(), List.of()));
    var handoff = new ExchangeSpec(EXCHANGE, edge, SOURCE, NODE, OUT, IN, Mode.FORWARD,
        demand.partition(), demand.orderingProfile());
    var terminal = new TerminalSpec(new PortRef(NODE, OUT), TerminalMode.DISCARD_AUDITED);
    graph = new ExecutionPlan(new Identity("rules"), DIGEST, DIGEST, node.configFingerprint(),
        List.of(bind(source, "{}", Role.SOURCE, new InputContracts(Map.of())),
            bind(node, json, Role.OPERATOR, inputs(input()))), stages, List.of(handoff), List.of(terminal));
  }

  private NodeSpec bind(ResolvedNode node, String json, Role role, InputContracts inputs) {
    var context = new PackagePlanningWire.Context(VERSION, Map.of());
    var pin = new PackagePlanningWire.Node(SPACE, node.nodeId(), node.packageDigest(), node.operatorType(),
        VERSION, json, context);
    var basis = new PackagePlanningWire.Basis(new Identity("catalog"), new Identity("attempt"), DIGEST);
    var definition = new PackagePlanningWire.Definition(json, node.configFingerprint(), node.portShape());
    var discovery = PackagePlanningWire.discoveryDigest(pin, basis, definition);
    var request = PackagePlanningWire.write(new PackagePlanningWire.Request(new Identity("request"),
        PlanningWire.Phase.RESOLVE, pin, discovery, inputs));
    var response = new PackagePlanningWire.Response(PlanningWire.digest(request), PlanningWire.Phase.RESOLVE,
        "OK", basis, discovery, null, node, List.of());
    proofs.put(node.nodeId(), new Proof(definition, request, response));
    return new NodeSpec(node, VERSION, basis.validationAttempt(), role,
        role == Role.SOURCE ? new Connector(new Identity("fixture"), DIGEST) : null,
        PlanningFingerprint.of("node-resource-context-v1", context));
  }

  private Compiled compile(boolean progress, boolean recovery, long quota) {
    var formats = Set.of(new Format(StateDescriptor.Kind.VALUE, new Identity("public-value-json"), VERSION),
        new Format(StateDescriptor.Kind.MAP, new Identity("public-value-json"), VERSION));
    var target = new Target(caps, formats, Set.of(new Identity("default")),
        progress ? Map.of(NODE, RuntimeWindow.ProgressSource.VERIFIED_MARKER) : Map.of(), Set.of(), recovery);
    var assets = new Assets(new AssetResourceRef.ReadScope(SPACE, Set.of()), Map.of(), Map.of());
    var required = caps.stream().map(Identity::new).toList();
    var stages = graph.stages().stream().map(stage -> new PartitionPlanner.Stage(stage.stageId(),
        stage.demands().partition(), stage.demands().orderingProfile(), required,
        List.of(new PartitionPlanner.Budget(quota, 64, required)), null,
        List.of(new PartitionPlanner.Member(GROUP, stage.stageId().equals(NODE) ? 16384 : 0, 64, null)))).toList();
    var request = new PartitionPlanner.Request(graph.planFingerprint(), null, 1, 1, stages,
        List.of(new PartitionPlanner.Exchange(EXCHANGE, SOURCE, NODE, null, List.of())));
    return OperatorPlanAdmission.compile(graph, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
  }

  void verify() {
    var compiled = compile(true, true, 16384);
    var detail = compiled.details().get(1);
    assertEquals(16384, detail.stateBytes());
    assertEquals(64, detail.timers());
    assertEquals(graph.nodes().get(1).resolved().packageDigest(), detail.digest());
    assertEquals("TRUSTED_PROGRESS_REQUIRED", assertThrows(Rejected.class,
        () -> compile(false, true, 16384)).getMessage());
    assertEquals("ATOMIC_RECOVERY_REQUIRED", assertThrows(Rejected.class,
        () -> compile(true, false, 16384)).getMessage());
    assertEquals("PARTITION_STATE_LIMIT", assertThrows(Rejected.class,
        () -> compile(true, true, 16383)).getMessage());
  }
}
