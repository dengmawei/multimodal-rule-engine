package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.NodeRequirements;
import java.util.*;

/** 生成后复核所有归属和端口映射，避免阶段折叠漏边或借用其他阶段端口。 */
public final class ExecutionPlanVerifier {
  private ExecutionPlanVerifier() {}

  public static void verify(ExecutionPlan plan,List<NodeSpec> expectedNodes,List<EdgeSpec> expectedEdges,
      List<TerminalSpec> expectedTerminals,Map<Identity,Mode> routes,Set<Identity> inlineEdges) {
    AlarmPlan.requireRuntime(plan);
    verifyStored(plan, expectedNodes, expectedEdges, expectedTerminals, routes, inlineEdges);
  }

  /** 存储层可复核尚未获准执行的计划。各终点与交换仍按原规则逐一校验。 */
  static void verifyStored(ExecutionPlan plan,List<NodeSpec> expectedNodes,List<EdgeSpec> expectedEdges,
      List<TerminalSpec> expectedTerminals,Map<Identity,Mode> routes,Set<Identity> inlineEdges) {
    if (plan.terminals().stream().anyMatch(t -> t.mode() == TerminalMode.HTTP_RECEIPT)) {
      require(PowerPlan.uses(plan), "PLAN_TERMINAL_INVALID");
      PowerPlan.verify(plan);
    }
    var nodes = new HashMap<Identity,NodeSpec>();
    for (var node : plan.nodes())
      require(nodes.putIfAbsent(node.resolved().nodeId(),node) == null,"PLAN_NODE_DUPLICATE");
    require(nodes.size() == expectedNodes.size() && expectedNodes.stream().allMatch(
        node -> node.equals(nodes.get(node.resolved().nodeId()))),"PLAN_NODE_COVERAGE");

    var stages = new LinkedHashMap<Identity,StageSpec>();
    var stageOrder = new HashMap<Identity,Integer>();
    var owners = new HashMap<Identity,Identity>();
    var actual = new HashMap<Identity,EdgeSpec>();
    var internal = new HashSet<Identity>();
    var inputPorts = new HashMap<Identity,Map<Identity,PortMapping>>();
    var outputPorts = new HashMap<Identity,Map<Identity,PortMapping>>();
    for (var stage : plan.stages()) {
      require(!stage.nodeIds().isEmpty() && stages.putIfAbsent(stage.stageId(),stage) == null,"PLAN_STAGE_INVALID");
      require(stage.internalEdges().size() + 1 == stage.nodeIds().size(),"PLAN_INTERNAL_CHAIN_INVALID");
      stageOrder.put(stage.stageId(),stageOrder.size());
      var nodeOrder = new HashMap<Identity,Integer>();
      for (var node : stage.nodeIds()) {
        var spec = nodes.get(node);
        require(spec != null && owners.putIfAbsent(node,stage.stageId()) == null
            && spec.role() == stage.role() && spec.resolved().requirements().equals(stage.demands()),"PLAN_NODE_OWNERSHIP");
        if (stage.nodeIds().size() > 1)
          require(spec.role() == Role.OPERATOR && spec.resolved().stateDescriptors().isEmpty()
              && spec.resolved().requirements().asyncMode() == NodeRequirements.AsyncMode.NONE,"PLAN_FUSED_NODE_INVALID");
        nodeOrder.put(node,nodeOrder.size());
      }
      var fromPositions = new HashSet<Integer>();
      for (var edge : stage.internalEdges()) {
        var position = nodeOrder.get(edge.from().nodeId());
        require(stage.stageId().equals(owners.get(edge.from().nodeId())) && stage.stageId().equals(owners.get(edge.to().nodeId()))
            && position != null && Objects.equals(position + 1,nodeOrder.get(edge.to().nodeId()))
            && fromPositions.add(position) && routes.get(edge.edgeId()) == Mode.FORWARD && internal.add(edge.edgeId()),
            "PLAN_INTERNAL_EDGE_INVALID");
        addEdge(actual,nodes,edge);
      }
      inputPorts.put(stage.stageId(),index(stage.inputPorts()));
      outputPorts.put(stage.stageId(),index(stage.outputPorts()));
    }
    require(owners.keySet().equals(nodes.keySet()),"PLAN_NODE_OWNERSHIP");
    require(internal.equals(inlineEdges),"PLAN_INTERNAL_EDGE_COVERAGE");

    var exchanges = new HashSet<Identity>();
    for (var exchange : plan.exchanges()) {
      var edge = exchange.edge();
      var from = stages.get(exchange.fromStage());
      var to = stages.get(exchange.toStage());
      require(exchanges.add(exchange.exchangeId()) && from != null && to != null
          && exchange.fromStage().equals(owners.get(edge.from().nodeId()))
          && exchange.toStage().equals(owners.get(edge.to().nodeId()))
          && stageOrder.get(from.stageId()) < stageOrder.get(to.stageId())
          && exchange.targetPartition().equals(to.demands().partition())
          && exchange.orderingProfile().equals(to.demands().orderingProfile())
          && routes.get(edge.edgeId()) == exchange.mode() && validMode(exchange.mode(),from,to,nodes.get(edge.to().nodeId())),
          "PLAN_EXCHANGE_INVALID");
      require(new PortMapping(exchange.outputStagePort(),edge.from(),edge.edgeId()).equals(
          outputPorts.get(from.stageId()).remove(exchange.outputStagePort()))
          && new PortMapping(exchange.inputStagePort(),edge.to(),edge.edgeId()).equals(
              inputPorts.get(to.stageId()).remove(exchange.inputStagePort())),"PLAN_EXCHANGE_PORT_MAPPING");
      addEdge(actual,nodes,edge);
    }
    require(inputPorts.values().stream().allMatch(Map::isEmpty) && outputPorts.values().stream().allMatch(Map::isEmpty),
        "PLAN_UNMAPPED_STAGE_PORT");

    var expected = new HashMap<Identity,EdgeSpec>();
    for (var edge : expectedEdges)
      require(expected.putIfAbsent(edge.edgeId(),edge) == null,"GRAPH_EDGE_DUPLICATE");
    require(actual.equals(expected),"PLAN_EDGE_COVERAGE");
    require(routes.keySet().equals(actual.keySet()),"PLAN_ROUTE_COVERAGE");
    verifyPorts(plan.terminals(),expectedTerminals,nodes,actual.values());
  }

  private static boolean validMode(Mode mode,StageSpec from,StageSpec to,NodeSpec target) {
    return switch (mode) {
      case FORWARD -> from.demands().partition().equals(to.demands().partition())
          && from.demands().orderingProfile().equals(to.demands().orderingProfile());
      case KEY_BY -> to.demands().partition().keySemantics() != null;
      case REBALANCE -> to.demands().partition().keySemantics() == null
          && to.demands().orderingProfile().value().equals("unordered") && target.resolved().stateDescriptors().isEmpty();
    };
  }

  // 明确的终结策略和连线都是端口的业务去向，缺失或重复均不能静默忽略。
  private static void verifyPorts(List<TerminalSpec> terminals,List<TerminalSpec> expected,Map<Identity,NodeSpec> nodes,
      Collection<EdgeSpec> edges) {
    require(terminals.size() == expected.size() && Set.copyOf(terminals).equals(Set.copyOf(expected)),"PLAN_TERMINAL_COVERAGE");
    var count = new HashMap<PortRef,Integer>();
    for (var edge : edges) {
      count.merge(edge.from(),1,Integer::sum);
      count.merge(edge.to(),1,Integer::sum);
    }
    for (var terminal : terminals) {
      var ref = terminal.output();
      var node = nodes.get(ref.nodeId());
      require(node != null && node.resolved().outputContracts().containsKey(ref.portId().value())
          && count.putIfAbsent(ref,1) == null,"PLAN_TERMINAL_INVALID");
    }
    for (var node : nodes.values()) {
      for (var port : node.resolved().portShape().ports()) {
        var ref = new PortRef(node.resolved().nodeId(),new Identity(port.portId()));
        int connections = count.getOrDefault(ref,0);
        require(connections >= port.connections().min() && connections <= port.connections().max()
            && (connections > 0 || port.direction() == PortContract.Direction.INPUT),"PLAN_PORT_CARDINALITY");
      }
    }
  }

  private static void addEdge(Map<Identity,EdgeSpec> actual,Map<Identity,NodeSpec> nodes,EdgeSpec edge) {
    var source = nodes.get(edge.from().nodeId());
    var target = nodes.get(edge.to().nodeId());
    require(source != null && target != null
        && source.role() != Role.SINK && target.role() != Role.SOURCE
        && edge.contract().equals(source.resolved().outputContracts().get(edge.from().portId().value()))
        && target.resolved().portShape().ports().stream().anyMatch(port -> port.direction() == PortContract.Direction.INPUT
            && port.portId().equals(edge.to().portId().value()))
        && actual.putIfAbsent(edge.edgeId(),edge) == null,"PLAN_LOGICAL_EDGE_INVALID");
  }

  private static Map<Identity,PortMapping> index(List<PortMapping> ports) {
    var result = new HashMap<Identity,PortMapping>();
    for (var port : ports)
      require(result.putIfAbsent(port.stagePortId(),port) == null,"PLAN_STAGE_PORT_DUPLICATE");
    return result;
  }

  private static void require(boolean condition,String error) {
    if (!condition) throw new IllegalArgumentException(error);
  }
}
