package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;

/** 只从本空间两个固定修订取件。派生图只存在于调试材料中，原图继续持有包用途。 */
public final class NodeSamplePlanning {
  public record Selection(String snapshotDigest, String boundaryGraphId, String boundaryRevision,
      String boundarySnapshotDigest, String sourceNodeId, String sourcePort, String inputPort,
      String outputPort, String sinkNodeId, String sinkPort) {
    public Selection {
      new PackageDigest(snapshotDigest);
      new PackageDigest(boundarySnapshotDigest);
      new Revision(boundaryRevision);
      for (String id : List.of(boundaryGraphId, sourceNodeId, sourcePort, inputPort, outputPort, sinkNodeId, sinkPort)) {
        new Identity(id);
      }
      if (sourceNodeId.equals(sinkNodeId)) throw new GraphException("DEBUG_NODE_BOUNDARY_ROLE_INVALID",422);
    }
  }
  private record Origin(String graph, Revision revision, PreparedGraphSnapshot snapshot, LogicalGraph logical,
      ExecutionPlan originalPlan) {}
  private record Part(Origin origin, LogicalGraph.Node original, LogicalGraph.Node wrapper, Role role) {}
  private record Materials(List<Part> parts, LogicalGraph graph) {}

  private final GraphDraftStore drafts;
  private final GraphSaveStore saves;
  private final PackageGraphClient packages;
  private final GraphWorkbenchService workbench;

  public NodeSamplePlanning(GraphDraftStore drafts, GraphSaveStore saves, PackageGraphClient packages,
      GraphWorkbenchService workbench) {
    this.drafts = drafts;
    this.saves = saves;
    this.packages = packages;
    this.workbench = workbench;
  }

  public ExecutionPlanCodec.Frozen derive(String bearer, GraphActor actor, String graph, Revision revision,
      String selectedNodeId, Selection selection) {
    var input = materials(actor,graph,revision,selectedNodeId,selection);
    var plan = workbench.planNodeSample(bearer,actor.spaceId(),input.graph());
    verify(actor,input,plan);
    return ExecutionPlanCodec.freeze(plan);
  }

  /** 恢复路径只读原修订、图用途及会话已持有的冻结计划，不重复调用包规划。 */
  public void validateStored(GraphActor actor, String graph, Revision revision, String selectedNodeId,
      Selection selection, ExecutionPlan plan) {
    verify(actor,materials(actor,graph,revision,selectedNodeId,selection),plan);
  }

  private Origin original(GraphActor actor, String graph, Revision revision, String digest) {
    var snapshot = drafts.snapshot(actor,graph,revision);
    if (!snapshot.fingerprint().value().equals(digest)) throw new GraphException("DEBUG_NODE_SNAPSHOT_CHANGED",409);
    var input = GraphDocuments.input("node-sample",revision.value(),snapshot.title(),snapshot.graphJson(),snapshot.editorStateJson());
    var plan = GraphPlanStorage.plan(snapshot.analysisJson());
    if (plan != null) GraphRunPreparation.verifyGraph(snapshot,revision,plan);
    return new Origin(graph,revision,snapshot,input.graph(),plan);
  }

  private Materials materials(GraphActor actor, String graph, Revision revision, String selected, Selection selection) {
    new Identity(selected);
    var owner = original(actor,graph,revision,selection.snapshotDigest());
    var boundary = owner;
    if (graph.equals(selection.boundaryGraphId()) && revision.value().equals(selection.boundaryRevision())) {
      if (!selection.snapshotDigest().equals(selection.boundarySnapshotDigest())) {
        throw new GraphException("DEBUG_NODE_SNAPSHOT_CHANGED",409);
      }
    } else {
      boundary = original(actor,selection.boundaryGraphId(),new Revision(selection.boundaryRevision()),selection.boundarySnapshotDigest());
    }
    // 用保留名称映射两个包装端点，保留业务节点原身份；跨图重名也不会把边连到另一个业务节点。
    String sourceId = "node-sample-source".equals(selected) ? "node-sample-source-1" : "node-sample-source";
    String sinkId = "node-sample-capture".equals(selected) ? "node-sample-capture-1" : "node-sample-capture";
    var parts = List.of(part(boundary,selection.sourceNodeId(),sourceId,Role.SOURCE),
        part(owner,selected,selected,Role.OPERATOR),part(boundary,selection.sinkNodeId(),sinkId,Role.SINK));
    var edges = List.of(edge("sample-input",sourceId,selection.sourcePort(),selected,selection.inputPort()),
        edge("sample-output",selected,selection.outputPort(),sinkId,selection.sinkPort()));
    return new Materials(parts,new LogicalGraph(parts.stream().map(Part::wrapper).toList(),edges));
  }

  private static Part part(Origin origin,String id,String alias,Role role) {
    var node = origin.logical().nodes().stream().filter(n -> n.nodeId().equals(id)).findFirst()
        .orElseThrow(() -> new GraphException("DEBUG_NODE_BINDING_MISSING",422));
    return new Part(origin,node,new LogicalGraph.Node(alias,node.packageBinding(),node.configJson()),role);
  }
  private static LogicalGraph.Edge edge(String id,String from,String fromPort,String to,String toPort) {
    return new LogicalGraph.Edge(id,new LogicalGraph.Endpoint(from,fromPort),new LogicalGraph.Endpoint(to,toPort));
  }

  private void verify(GraphActor actor, Materials input, ExecutionPlan plan) {
    var specs = new HashMap<String,NodeSpec>();
    for (var spec : plan.nodes()) specs.put(spec.resolved().nodeId().value(),spec);
    if (specs.size() != 3 || plan.nodes().size() != 3 || !plan.terminals().isEmpty()) throw mismatch();
    var edges = new ArrayList<LogicalGraph.Edge>();
    plan.stages().forEach(stage -> stage.internalEdges().forEach(e -> edges.add(edge(e))));
    plan.exchanges().forEach(exchange -> edges.add(edge(exchange.edge())));
    if (edges.size() != 2 || !new HashSet<>(edges).equals(Set.copyOf(input.graph().edges()))) throw mismatch();

    var held = new LinkedHashMap<Origin,Map<String,String>>();
    for (var part : input.parts()) {
      var spec = specs.get(part.wrapper().nodeId());
      if (spec == null || spec.role() != part.role()) throw new GraphException("DEBUG_NODE_BOUNDARY_ROLE_INVALID",422);
      verifyPart(part,spec);
      var binding = part.original().packageBinding();
      var attempts = held.computeIfAbsent(part.origin(),ignore -> new HashMap<>());
      String attempt = spec.validationAttempt().value();
      String prior = attempts.put(binding.key(),attempt);
      if (prior != null && !prior.equals(attempt)) throw mismatch();
    }
    // 同图同绑定只查一次；其他未选节点的图引用不构成派生图的执行材料。
    held.forEach((origin,attempts) -> verifyUses(actor,origin,attempts));
  }

  private static LogicalGraph.Edge edge(EdgeSpec e) {
    return edge(e.edgeId().value(),e.from().nodeId().value(),e.from().portId().value(),e.to().nodeId().value(),e.to().portId().value());
  }
  private static GraphException mismatch() {return new GraphException("DEBUG_NODE_PLAN_EVIDENCE_MISMATCH",409);}

  private static void verifyPart(Part part,NodeSpec spec) {
    var binding = part.original().packageBinding();
    var resolved = spec.resolved();
    if (!binding.digest().equals(resolved.packageDigest().value()) || !binding.operatorType().equals(resolved.operatorType())
        || !Long.toString(binding.generation()).equals(spec.catalogGeneration().value())) throw mismatch();

    var projection = GraphPlanStorage.view(part.origin().snapshot().analysisJson());
    var evidence = projection.path("nodes").valueStream().filter(n -> part.original().nodeId().equals(n.path("nodeId").asText()))
        .findFirst().orElseThrow(NodeSamplePlanning::mismatch);
    if (!spec.validationAttempt().value().equals(evidence.path("validationAttempt").asText())
        || !binding.digest().equals(evidence.path("packageDigest").asText())
        || !spec.catalogGeneration().value().equals(evidence.path("catalogGeneration").asText())
        || !resolved.configFingerprint().equals(new ConfigurationJsonCodec()
            .canonicalize(GraphDocuments.string(evidence,"normalizedConfigJson")).fingerprint())) throw mismatch();

    if (part.origin().originalPlan() != null) {
      var original = part.origin().originalPlan().nodes().stream()
          .filter(n -> part.original().nodeId().equals(n.resolved().nodeId().value())).findFirst().orElseThrow(NodeSamplePlanning::mismatch);
      if (spec.role() != original.role() || !Objects.equals(spec.connector(),original.connector())
          || !original.resourceSnapshots().equals(spec.resourceSnapshots())
          || !original.resolved().fixedDependencies().equals(resolved.fixedDependencies())) throw mismatch();
    }
  }

  private void verifyUses(GraphActor actor,Origin origin,Map<String,String> missing) {
    var intent = saves.committedForRevision(actor,origin.graph(),origin.revision());
    if (intent == null || !intent.prepared().equals(origin.snapshot())) throw new GraphException("GRAPH_PLAN_SAVE_PROOF_MISSING",409);
    for (var ref : saves.references(intent.operationId(),actor.serviceActor())) {
      String attempt = missing.remove(ref.bindingKey());
      if (attempt == null) continue;
      if (!ref.state().equals("ACQUIRED") || !attempt.equals(ref.validationAttemptId())) throw mismatch();
      var proof = packages.get(intent,ref);
      if (proof == null || !proof.state().equals("ACTIVE") || !attempt.equals(proof.validationAttemptId())) {
        throw new GraphException("GRAPH_PLAN_PACKAGE_UNPROTECTED",409);
      }
      proof.matches(intent,ref);
    }
    if (!missing.isEmpty()) throw new GraphException("GRAPH_PLAN_PACKAGE_UNPROTECTED",409);
  }
}
