package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PortContract;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService.*;
import io.gewu.platform.workbench.graph.domain.LogicalGraph;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.*;
import io.gewu.platform.workbench.graph.domain.PreparedGraphSnapshot;
import java.util.*;

/** 当前编译的编辑投影。字段随上游端口继承，影响只比较服务端冻结的原修订，不参与计划指纹。 */
public record GraphExplanation(Preview preview, String baselinePlanFingerprint, Issue firstBlocker,
    List<Link> links, List<Impact> impacts, List<InputGroup> inputs, PressureScope pressureScope) {
  public record Link(Edge edge, String status, String sourceRole, String targetRole, List<String> requiredFields) {}
  public record Impact(Edge edge, String reason, List<String> fields, List<String> affectedNodes) {}
  public record InputGroup(String nodeId, String groupId, int denominator, List<PointInput> bindings) {}

  static GraphExplanation compare(Preview preview, GraphDocuments.DraftInput input, PreparedGraphSnapshot base,
      ExecutionPlan compiled, Map<String, GraphSemanticAnalyzer.Discovery> declarations,
      Map<Identity, Context> contexts, PressureScope scope) {
    var graph = input.graph();
    var analysis = preview.analysis();
    var ports = new HashMap<Endpoint, Port>();
    var roles = new HashMap<Endpoint, String>();
    declarations.forEach((id, node) -> node.ports().ports().forEach(port ->
        roles.put(new Endpoint(id, port.portId()), port.role())));
    var known = declarations.keySet();
    for (var node : analysis.nodes()) {
      for (var port : node.ports()) ports.put(new Endpoint(node.nodeId(), port.portId()), port);
    }
    var topology = new GraphStructureAnalyzer().analyze(graph);
    var unique = new HashMap<String, Edge>();
    topology.edges().forEach(edge -> unique.put(edge.edgeId(), edge));
    var links = graph.edges().stream().sorted(GraphStructureAnalyzer.EDGE_ORDER).map(edge -> {
      var target = ports.get(edge.to());
      var required = target == null || !"INPUT".equals(target.direction()) ? List.<String>of()
          : target.guidance().requirements().stream().map(PortGuidance.Requirement::path).sorted().toList();
      return new Link(edge, status(edge, unique, known, ports), roles.get(edge.from()), roles.get(edge.to()), required);
    }).toList();

    var baseline = GraphPlanStorage.plan(base.analysisJson());
    var impacts = new ArrayList<Impact>();
    if (baseline != null) {
      var previous = GraphRunPreparation.verifyGraph(base, input.expected(), baseline);
      var required = new HashMap<Endpoint, List<String>>();
      for (var spec : baseline.nodes()) {
        var node = spec.resolved();
        for (var port : node.portShape().ports()) {
          if (port.direction() == PortContract.Direction.INPUT)
            required.put(new Endpoint(node.nodeId().value(), port.portId()),
                port.requirement().fields().stream().map(PortContract.FieldRequirement::path).sorted().toList());
        }
      }
      for (var edge : previous.edges().stream().sorted(GraphStructureAnalyzer.EDGE_ORDER).toList()) {
        var impact = impact(edge, previous, required.get(edge.to()), unique, known, ports);
        if (impact != null) impacts.add(impact);
      }
    }
    return new GraphExplanation(preview, baseline == null ? null : baseline.planFingerprint().value(),
        blocker(analysis), links, List.copyOf(impacts), inputs(compiled, contexts), scope);
  }

  // 两端身份相同才恢复原线。未获发现证据时保留原端点，绝不按端口顺序、显示名或类型猜测。
  private static String status(Edge edge, Map<String, Edge> unique, Set<String> known, Map<Endpoint, Port> ports) {
    if (!unique.containsKey(edge.edgeId())) return "INVALID_ENDPOINT";
    if (!known.contains(edge.from().nodeId()) || !known.contains(edge.to().nodeId())) return "UNRESOLVED";
    var output = ports.get(edge.from());
    var input = ports.get(edge.to());
    if (output == null || !"OUTPUT".equals(output.direction())
        || input == null || !"INPUT".equals(input.direction())) return "PORT_MISSING";
    return output.fields() == null ? "UNRESOLVED" : "CONNECTED";
  }

  private static Impact impact(Edge edge, LogicalGraph previous, List<String> required,
      Map<String, Edge> unique, Set<String> known, Map<Endpoint, Port> ports) {
    var current = unique.get(edge.edgeId());
    if (!edge.equals(current)) return new Impact(edge, current == null ? "EDGE_LOST" : "EDGE_CHANGED",
        required, downstream(previous, edge.to().nodeId()));

    var status = status(edge, unique, known, ports);
    if (!"CONNECTED".equals(status))
      return new Impact(edge, status, required, downstream(previous, edge.to().nodeId()));

    // 仅报告原消费者使用的字段。其他输出共用该端口，也不能误报其未使用的列。
    var available = new HashSet<String>();
    for (var field : ports.get(edge.from()).fields()) if (field.kind() == null) available.add(field.path());
    var removed = required.stream().filter(path -> !available.contains(path)).toList();
    return removed.isEmpty() ? null : new Impact(edge, "FIELD_REMOVED", removed, downstream(previous, edge.to().nodeId()));
  }

  private static List<String> downstream(LogicalGraph graph, String start) {
    var seen = new TreeSet<String>();
    var pending = new ArrayDeque<String>();
    pending.add(start);
    while (!pending.isEmpty()) {
      var node = pending.remove();
      if (!seen.add(node)) continue;
      for (var edge : graph.edges()) if (edge.from().nodeId().equals(node)) pending.add(edge.to().nodeId());
    }
    return List.copyOf(seen);
  }

  /** 保留编译器稳定顺序，同类中先显示首因。服务故障优先，避免将级联错误当作需修复的配置。 */
  private static Issue blocker(Analysis analysis) {
    return analysis.diagnostics().stream().filter(i -> "ERROR".equals(i.severity()))
        .min(Comparator.comparingInt(i -> switch (i.code()) {
          case "NODE_DISCOVERY_UNAVAILABLE", "NODE_RESOLUTION_UNAVAILABLE" -> 0;
          case "BLOCKED_BY_UPSTREAM" -> 3;
          case "INPUT_CARDINALITY", "OUTPUT_CARDINALITY" -> 2;
          default -> 1;
        })).orElse(null);
  }

  /** 仅解释本轮编译已核权的源节点，不能用旧计划或编辑器草案补齐读取失败的对象。 */
  static List<InputGroup> inputs(ExecutionPlan compiled, Map<Identity, Context> contexts) {
    if (compiled == null) return List.of();
    var groups = new ArrayList<InputGroup>();
    for (var spec : compiled.nodes()) {
      if (spec.role() != ExecutionPlan.Role.SOURCE) continue;
      var node = spec.resolved().nodeId().value();
      // 均温链只冻结依赖摘要。两类输入统一从本次实际交给源节点解析的资源中取点，不重复读最新目录。
      for (var resource : contexts.get(spec.resolved().nodeId()).resources().values()) {
        var bindings = new ArrayList<PointInput>();
        switch (spec.resolved().operatorType()) {
          case "asset.input" -> bindings.addAll(GraphWorkbenchService.pointInputs(node, resource));
          case "gewu.point.input" -> {
            var points = (ObjectValue) resource.description().values().get("points");
            points.values().forEach((asset, point) ->
                bindings.add(new PointInput(node, "reading", asset, ((TextValue) point).value())));
          }
          default -> { continue; }
        }
        bindings.sort(Comparator.comparing(PointInput::assetId).thenComparing(PointInput::portId));
        int count = (int) bindings.stream().map(PointInput::assetId).distinct().count();
        groups.add(new InputGroup(node, resource.resourceId().value(), count, List.copyOf(bindings)));
      }
    }
    return List.copyOf(groups);
  }
}
