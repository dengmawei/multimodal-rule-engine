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
public final class AdmissionCheck {
  private static final Revision VERSION = new Revision("1");
  private final Identity space;
  private static final Identity SOURCE = new Identity("upstream");
  private static final Identity OUT = new Identity("out");
  private static final Identity IN = new Identity("in");
  private final Map<Identity, RuntimeWindow.ProgressSource> markers = new HashMap<>();
  private final Map<Identity, Proof> proofs = new HashMap<>();
  private final ExecutionPlan graph;
  private final Set<String> caps;

  AdmissionCheck(ResolvedNode node, String json) {
    this(new Identity("plant"), input(), List.of(node), List.of(json));
  }

  /** 按各包的真实解析输出组装逐段前向边，源与回执外壳保留为编译夹具。 */
  private AdmissionCheck(Identity space, EventContract initial, List<ResolvedNode> operators, List<String> configs) {
    this.space = space;
    var first = operators.get(0);
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var port = new PortContract("out", PortContract.Direction.OUTPUT, "output", new PortContract.Cardinality(1, 1),
        first.portShape().require("in").requirement(), PortContract.OutputRule.RESOLVED, null);
    var source = new ResolvedNode(SOURCE, "fixture.source", DIGEST, new ConfigView(config.value()), config.fingerprint(),
        new PortShape(List.of(port)), Map.of("out", initial), List.of(), first.requirements(), Map.of(), Set.of(), List.of());
    var nodes = new ArrayList<NodeSpec>();
    var stages = new ArrayList<StageSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var capabilities = new HashSet<String>();
    nodes.add(bind(source, "{}", Role.SOURCE, new InputContracts(Map.of())));
    List<PortMapping> inputs = List.of();
    for (int i = 0; i < operators.size(); i++) {
      var prior = nodes.get(i);
      var from = prior.resolved();
      var node = operators.get(i);
      var id = node.nodeId();
      var edgeId = new Identity("edge" + i);
      var edge = new EdgeSpec(edgeId, new PortRef(from.nodeId(), OUT), new PortRef(id, IN),
          from.outputContracts().get("out"));
      var binding = new InputContracts.Binding(edgeId, from.nodeId(), "out", edge.contract());
      nodes.add(bind(node, configs.get(i), Role.OPERATOR, new InputContracts(Map.of("in", List.of(binding)))));
      stages.add(new StageSpec(from.nodeId(), List.of(from.nodeId()), prior.role(), from.requirements(),
          inputs, List.of(new PortMapping(OUT, edge.from(), edgeId)), List.of()));
      inputs = List.of(new PortMapping(IN, edge.to(), edgeId));
      var demand = node.requirements();
      exchanges.add(new ExchangeSpec(edgeId, edge, from.nodeId(), id, OUT, IN, Mode.FORWARD,
          demand.partition(), demand.orderingProfile()));
      capabilities.addAll(node.requiredCapabilities());
      if (ManagedProfile.requested(node)) markers.put(id, RuntimeWindow.ProgressSource.VERIFIED_MARKER);
    }
    caps = Set.copyOf(capabilities);
    var last = operators.get(operators.size() - 1);
    stages.add(new StageSpec(last.nodeId(), List.of(last.nodeId()), Role.OPERATOR, last.requirements(),
        inputs, List.of(), List.of()));
    var terminal = new TerminalSpec(new PortRef(last.nodeId(), OUT), TerminalMode.DISCARD_AUDITED);
    graph = new ExecutionPlan(new Identity("rules"), DIGEST, DIGEST, last.configFingerprint(),
        nodes, stages, exchanges, List.of(terminal));
  }

  private NodeSpec bind(ResolvedNode node, String json, Role role, InputContracts inputs) {
    var context = new PackagePlanningWire.Context(VERSION, Map.of());
    var pin = new PackagePlanningWire.Node(space, node.nodeId(), node.packageDigest(), node.operatorType(),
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
        progress ? markers : Map.of(), Set.of(), recovery);
    var assets = new Assets(new AssetResourceRef.ReadScope(space, Set.of()), Map.of(), Map.of());
    var required = caps.stream().map(Identity::new).toList();
    var stages = graph.stages().stream().map(stage -> new PartitionPlanner.Stage(stage.stageId(),
        stage.demands().partition(), stage.demands().orderingProfile(), required,
        List.of(new PartitionPlanner.Budget(quota, 64, required)), null,
        List.of(new PartitionPlanner.Member(GROUP, markers.containsKey(stage.stageId()) ? 16384 : 0, 64, null)))).toList();
    var request = new PartitionPlanner.Request(graph.planFingerprint(), null, 1, 1, stages,
        graph.exchanges().stream().map(edge -> new PartitionPlanner.Exchange(edge.exchangeId(),
            edge.fromStage(), edge.toStage(), null, List.of())).toList());
    return OperatorPlanAdmission.compile(graph, proofs, target, assets, request, PartitionPlanner.Strategy.STABLE);
  }

  public static void verifyChain(EventContract initial, List<ResolvedNode> operators, List<String> configs) {
    verifyChain(new Identity("plant"), initial, operators, configs);
  }

  public static Compiled verifyChain(Identity space, EventContract initial, List<ResolvedNode> operators,
                                     List<String> configs) {
    var check = new AdmissionCheck(space, initial, operators, configs);
    var compiled = check.compile(true, true, 16384);
    assertEquals(operators.size() + 1, compiled.details().size());
    for (int i = 0; i < operators.size(); i++) {
      var detail = compiled.details().get(i + 1);
      assertEquals(operators.get(i).packageDigest(), detail.digest());
      assertEquals(operators.get(i).nodeId(), detail.node());
    }
    assertEquals(0, compiled.details().get(operators.size() - 1).stateBytes());
    assertEquals(16384, compiled.details().get(operators.size()).stateBytes());
    return compiled;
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
