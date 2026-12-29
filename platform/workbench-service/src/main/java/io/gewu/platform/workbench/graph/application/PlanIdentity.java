package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ExecutionPlanVerifier;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 编辑展示、临时放置、当前归属和工作线程无权改变计划身份。 */
final class PlanIdentity {
  private PlanIdentity() {}

  static Identity identity(String kind,Object body) {
    return new Identity(kind + "-" + hash(kind,body).value().substring(7));
  }

  static ExecutionPlan build(Identity rules, Map<String,NodeSpec> byId, Map<String,StagePlanner.NodeEvidence> evidence,
      StagePlanner.Capabilities capabilities, List<StageSpec> stages, List<ExchangeSpec> exchanges,
      List<TerminalSpec> terminals, List<EdgeSpec> edges, Map<Identity,Mode> routes, Set<Identity> inlineEdges) {
    var nodes = byId.values().stream().map(PlanIdentity::canonical).toList();
    var graphNodes = nodes.stream().map(node -> List.of(node.resolved().nodeId(),node.resolved().operatorType(),
        node.resolved().packageDigest(),node.resolved().configFingerprint(),node.role())).toList();
    var term = terminals.stream().map(terminal -> List.of(port(terminal.output()),terminal.mode())).toList();
    var graph = hash("rule-graph-v1",List.of(graphNodes,edges.stream().map(PlanIdentity::endpoints).toList(),term));
    var examined = nodes.stream().map(node -> {
      var declaration = evidence.get(node.resolved().nodeId().value());
      var connector = node.connector() == null ? List.of() : List.of(node.connector().profile(),node.connector().descriptorDigest());
      return List.of(node.resolved().nodeId(),node.catalogGeneration(),node.validationAttempt(),connector,
          node.resourceContextFingerprint(),declaration.fusionSafe(),declaration.independentScaling(),
          declaration.retainedPartitionOutputs(),declaration.boundedSource());
    }).toList();
    var resolved = nodes.stream().map(node -> hash("resolved-node-v1",node.resolved())).toList();
    var state = new HashSet<>();
    capabilities.state().forEach(format -> state.add(List.of(format.kind(),format.codecId(),format.version())));
    var exchangeProfiles = new TreeMap<String,Set<Identity>>();
    capabilities.exchange().forEach((mode,profiles) -> exchangeProfiles.put(mode.name(),profiles));
    var input = hash("planning-input-v1",List.of(rules,graph,examined,resolved,
        edges.stream().map(PlanIdentity::edge).toList(),capabilities.profile(),capabilities.ordering(),capabilities.time(),
        capabilities.publication(),capabilities.resourceClasses(),capabilities.async(),state,
        capabilities.changes(),exchangeProfiles,capabilities.terminal(),capabilities.connectorProfiles(),
        capabilities.keyEncodings(),capabilities.boundedEnd()));
    var planDigest = hash("execution-plan-v1",List.of(input,
        stages.stream().map(PlanIdentity::stage).toList(),exchanges.stream().map(PlanIdentity::exchange).toList(),term));
    var result = new ExecutionPlan(rules,graph,input,planDigest,nodes,stages,exchanges,terminals);
    ExecutionPlanVerifier.verify(result,nodes,edges,terminals,routes,inlineEdges);
    return result;
  }

  private static NodeSpec canonical(NodeSpec node) {
    var old = node.resolved();
    var shape = new PortShape(old.portShape().ports().stream().sorted(Comparator.comparing(PortContract::portId)).toList());
    // 采样算子可按包声明的位置打开状态。冻结计划和指纹必须保留解析回执的原序，
    // 否则控制端与 Worker 无法核对同一节点，按位置绑定也会取错状态及容量。
    var state = SamplingPlan.uses(old) ? old.stateDescriptors()
        : old.stateDescriptors().stream().sorted(Comparator.comparing(StateDescriptor::stateName)).toList();
    var resolved = new ResolvedNode(old.nodeId(),old.operatorType(),old.packageDigest(),old.canonicalConfig(),old.configFingerprint(),
        shape,old.outputContracts(),state,old.requirements(),old.fixedDependencies(),old.requiredCapabilities(),List.of(),
        old.asyncOperation(),old.codecs());
    return new NodeSpec(resolved,node.catalogGeneration(),node.validationAttempt(),node.role(),node.connector(),
        node.resourceContextFingerprint(),node.resourceSnapshots());
  }

  private static Object stage(StageSpec stage) {
    return List.of(stage.stageId(),stage.nodeIds(),stage.role(),stage.demands(),
        stage.inputPorts().stream().map(PlanIdentity::portMapping).toList(),
        stage.outputPorts().stream().map(PlanIdentity::portMapping).toList(),
        stage.internalEdges().stream().map(PlanIdentity::edge).toList());
  }

  private static Object exchange(ExchangeSpec exchange) {
    return List.of(exchange.exchangeId(),edge(exchange.edge()),exchange.fromStage(),exchange.toStage(),
        exchange.outputStagePort(),exchange.inputStagePort(),exchange.mode(),exchange.targetPartition(),exchange.orderingProfile());
  }

  private static Object portMapping(PortMapping port) {
    return List.of(port.stagePortId(),port(port.logicalPort()),port.logicalEdgeId());
  }

  private static Object port(PortRef port) {
    return List.of(port.nodeId(),port.portId());
  }

  private static Object endpoints(EdgeSpec edge) {
    return List.of(edge.edgeId(),port(edge.from()),port(edge.to()));
  }

  private static Object edge(EdgeSpec edge) {
    return List.of(endpoints(edge),hash("event-contract-v1",edge.contract()));
  }

  private static PackageDigest hash(String domain,Object body) {
    return PlanningFingerprint.of(domain,body);
  }
}
