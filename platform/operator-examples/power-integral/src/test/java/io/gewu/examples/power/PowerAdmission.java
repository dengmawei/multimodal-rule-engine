package io.gewu.examples.power;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.examples.power.TestHost.*;
import static org.junit.jupiter.api.Assertions.*;

/** 使用隔离进程实际解析的节点，模拟目录回执和上游映射节点，驱动真实分区计划编译。 */
final class PowerAdmission {
  private static final Revision VERSION = new Revision("1");
  private static final Identity SPACE = id("plant");
  private static final PackagePlanningWire.Context CONTEXT = new PackagePlanningWire.Context(VERSION, Map.of());
  private static final Set<Format> FORMATS = Set.of(new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), VERSION));

  private static Proof proof(ResolvedNode node, String raw, InputContracts inputs) {
    var pin = new PackagePlanningWire.Node(SPACE, node.nodeId(), node.packageDigest(), node.operatorType(),
        VERSION, raw, CONTEXT);
    var basis = new PackagePlanningWire.Basis(id("operation"), id("attempt"), DIGEST);
    var config = new ConfigurationJsonCodec().canonicalize(raw);
    var definition = new PackagePlanningWire.Definition(config.json(), config.fingerprint(), node.portShape());
    var digest = PackagePlanningWire.discoveryDigest(pin, basis, definition);
    var discovery = PackagePlanningWire.write(new PackagePlanningWire.Request(id("discover"),
        PlanningWire.Phase.DISCOVER, pin, null, null));
    var first = new PackagePlanningWire.Response(PlanningWire.digest(discovery),
        PlanningWire.Phase.DISCOVER, "OK", basis, digest, definition, null, List.of());
    var resolution = PackagePlanningWire.write(new PackagePlanningWire.Request(id("resolve"),
        PlanningWire.Phase.RESOLVE, pin, digest, inputs));
    var second = new PackagePlanningWire.Response(PlanningWire.digest(resolution),
        PlanningWire.Phase.RESOLVE, "OK", basis, digest, null, node, List.of());
    return Proof.capture(discovery, PackagePlanningWire.write(first), resolution, PackagePlanningWire.write(second));
  }

  static ResolvedNode verify(ResolvedNode node, String raw, InputContracts inputs) {
    var source = id("input");
    var target = node.nodeId();
    var demands = node.requirements();
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var port = new PortContract("out", PortContract.Direction.OUTPUT, "output", new PortContract.Cardinality(1, 1),
        node.portShape().require("in").requirement(), PortContract.OutputRule.RESOLVED, null);
    var inlet = new ResolvedNode(source, "fixture.power", DIGEST, new ConfigView(config.value()),
        config.fingerprint(), new PortShape(List.of(port)), Map.of("out", PowerPlanner.input()), List.of(),
        demands, Map.of(), Set.of("PORT_DISCOVERY_V1"), List.of());
    var proofs = Map.of(source, proof(inlet, "{}", new InputContracts(Map.of())), target, proof(node, raw, inputs));
    var context = PlanningFingerprint.of("node-resource-context-v1", CONTEXT);
    var nodes = List.of(new NodeSpec(inlet, VERSION, id("attempt"), Role.SOURCE,
            new Connector(id("fixture"), DIGEST), context, Map.of()),
        new NodeSpec(node, VERSION, id("attempt"), Role.OPERATOR, null, context, Map.of()));
    var edge = new EdgeSpec(id("edge"), new PortRef(source, id("out")), new PortRef(target, id("in")),
        PowerPlanner.input());
    var stages = List.of(new StageSpec(source, List.of(source), Role.SOURCE, demands, List.of(),
            List.of(new PortMapping(id("out"), edge.from(), edge.edgeId())), List.of()),
        new StageSpec(target, List.of(target), Role.OPERATOR, demands,
            List.of(new PortMapping(id("in"), edge.to(), edge.edgeId())), List.of(), List.of()));
    var exchange = new ExchangeSpec(edge.edgeId(), edge, source, target, id("out"), id("in"),
        Mode.FORWARD, demands.partition(), demands.orderingProfile());
    var fingerprint = PlanningFingerprint.of("power-test", List.of(node.packageDigest(), node.configFingerprint()));
    var plan = new ExecutionPlan(id("energy"), fingerprint, fingerprint, fingerprint, nodes, stages, List.of(exchange),
        List.of(new TerminalSpec(new PortRef(target, id("out")), TerminalMode.DISCARD_AUDITED)));
    var placement = nodes.stream().map(n -> new PartitionPlanner.Stage(n.resolved().nodeId(), demands.partition(),
        demands.orderingProfile(), n.resolved().requiredCapabilities().stream().map(Identity::new).toList(),
        List.of(new PartitionPlanner.Budget(2048, 64, AVAILABLE.stream().map(Identity::new).toList())),
        null, List.of(new PartitionPlanner.Member(id("P101"), 2048, 64, null)))).toList();
    var request = new PartitionPlanner.Request(fingerprint, null, 1, 1, placement,
        List.of(new PartitionPlanner.Exchange(edge.edgeId(), source, target, null, List.of())));
    var assets = new Assets(new AssetResourceRef.ReadScope(SPACE, Set.of()), Map.of(), Map.of());
    var progress = Map.of(target, RuntimeWindow.ProgressSource.VERIFIED_MARKER);
    var classes = Set.of(id("default"));
    var unsupported = Map.of(
        "TRUSTED_PROGRESS_REQUIRED", new Target(AVAILABLE, FORMATS, classes, Map.of(), Set.of(), true),
        "ATOMIC_RECOVERY_REQUIRED", new Target(AVAILABLE, FORMATS, classes, progress, Set.of(), false),
        "STATE_FORMAT_UNSUPPORTED", new Target(AVAILABLE, Set.of(), classes, progress, Set.of(), true));
    unsupported.forEach((code, denied) -> assertEquals(code, assertThrows(Rejected.class, () ->
        OperatorPlanAdmission.compile(plan, proofs, denied, assets, request, PartitionPlanner.Strategy.STABLE)).getMessage()));

    var host = new Target(AVAILABLE, FORMATS, classes, progress, Set.of(), true);
    var compiled = OperatorPlanAdmission.compile(plan, proofs, host, assets, request, PartitionPlanner.Strategy.STABLE);
    var detail = compiled.details().get(1);
    assertEquals(node.packageDigest(), detail.digest());
    assertEquals(2048, detail.stateBytes());
    assertEquals(64, detail.timers());
    return compiled.graph().nodes().get(1).resolved();
  }
}
