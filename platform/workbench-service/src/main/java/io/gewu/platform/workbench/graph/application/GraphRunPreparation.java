package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.servicehttp.ParallelReads;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.StrictAsyncPlan;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;

/** 运行控制的内部准备材料。这里只查权威图和原用途，控制面仍须建立自己的 RUN 用途与启动责任。 */
public final class GraphRunPreparation {
  public record Prepared(String tenantId,String orgId,String spaceId,String graphId,Revision revision,
      ExecutionPlan plan,List<GraphReferenceProof> graphReferences) {
    public Prepared { graphReferences=List.copyOf(graphReferences); }
  }

  private final GraphDraftStore drafts;
  private final GraphSaveStore saves;
  private final PackageGraphClient packages;
  private final ParallelReads checks;

  public GraphRunPreparation(GraphDraftStore drafts, GraphSaveStore saves, PackageGraphClient packages,
                             ParallelReads checks) {
    this.drafts=drafts;
    this.saves=saves;
    this.packages=packages;
    this.checks=checks;
  }

  public Prepared sample(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint,
      SamplePlanAdmission.Profile profile) {
    if (!actor.writable()) throw new GraphException("GRAPH_WRITE_FORBIDDEN",403);
    return prepare(actor,graph,revision,planFingerprint,Objects.requireNonNull(profile),false,false).prepared();
  }

  /** 内部控制服务读取冻结材料。独立的运行准入仍由控制面负责。 */
  public Prepared forRun(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint) {
    return prepare(actor,graph,revision,planFingerprint,null,false,false).prepared();
  }

  /** 调试会话持有显式修订。读取历史计划也必须核实原图用途与包验证代次。 */
  public Prepared forDebug(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint) {
    return pinned(actor,graph,revision,planFingerprint);
  }

  /** 发布和调试分别授权，共用原修订的保存证明与包保护核对。 */
  public Prepared pinned(GraphActor actor, String graph, Revision revision, PackageDigest planFingerprint) {
    return prepare(actor,graph,revision,planFingerprint,null,true,false).prepared();
  }

  /** 图结构、原始规范文本和用途证明来自本次读取的同一修订，不能跨请求复用授权。 */
  public record Verified(Prepared prepared, LogicalGraph graph, ExecutionPlanCodec.Frozen frozen) {}

  public Verified active(GraphActor actor, String graph, Revision revision, PackageDigest planFingerprint) {
    return prepare(actor, graph, revision, planFingerprint, null, true, true);
  }

  private Verified prepare(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint,
      SamplePlanAdmission.Profile profile,boolean pinned,boolean active) {
    var snapshot=pinned ? drafts.snapshot(actor,graph,revision) : current(actor,graph,revision);
    if (!snapshot.analysisState().equals("VALID")) throw new GraphException("GRAPH_PLAN_NOT_VALID",409);
    var stored=GraphPlanStorage.stored(snapshot.analysisJson());
    if (stored==null) throw new GraphException("GRAPH_SAVED_PLAN_REQUIRED",409);
    var plan=stored.plan();
    if (!plan.planFingerprint().equals(planFingerprint)) throw new GraphException("GRAPH_PLAN_CHANGED",409);
    var logical = verifyGraph(snapshot,revision,plan);
    try {
      if (profile != null) {
        if (StrictAsyncPlan.uses(plan)) StrictAsyncPlan.verifyHost(plan, profile);
        else SamplePlanAdmission.verify(plan, profile);
      }
    } catch (IllegalArgumentException rejected) {
      throw new GraphException(rejected.getMessage(),409);
    }

    var proofs = protectedReferences(actor, graph, revision, snapshot, plan, active);
    // 远端查询期间允许编辑；出现新修订时本次准备应重来。固定材料本身不授予执行权。
    if (!pinned) current(actor,graph,revision);
    var prepared = new Prepared(actor.tenantId(),actor.orgId(),actor.spaceId(),graph,revision,plan,proofs);
    return new Verified(prepared, logical, stored.frozen());
  }

  /** 隔离宿主独立编译受管图。仅复用原图的引用保护检查，不改变旧宿主的准入状态或生成运行许可。 */
  public List<GraphReferenceProof> verifyTrial(GraphActor actor, String graph, Revision revision, ExecutionPlan candidate) {
    var snapshot = current(actor, graph, revision);
    verifyGraph(snapshot, revision, candidate);
    var references = protectedReferences(actor, graph, revision, snapshot, candidate, false);
    current(actor, graph, revision);
    return references;
  }

  private List<GraphReferenceProof> protectedReferences(GraphActor actor, String graph, Revision revision,
      PreparedGraphSnapshot snapshot, ExecutionPlan plan, boolean active) {
    return protectedReferences(actor, graph, revision, snapshot, new HashMap<>(GraphPlanStorage.attempts(plan)), active);
  }

  /** 原图只持有编辑时选择的包。新增目标由正式发布另取 RUN 引用，不能拿草稿引用当成写权。 */
  List<GraphReferenceProof> verifyScenario(GraphActor actor, String graph, Revision revision,
      PreparedGraphSnapshot snapshot, GraphDocuments.DraftInput original, ExecutionPlan plan, Set<String> sinks) {
    if (!Objects.equals(original.alarmDelivery(), plan.alarmDelivery()))
      throw new GraphException("GRAPH_PLAN_TOPOLOGY_MISMATCH", 409);
    var saved = saves.committedForRevision(actor, graph, revision);
    if (saved == null || !actor.actorId().equals(saved.actorId()) || !actor.tenantId().equals(saved.tenantId())
        || !actor.orgId().equals(saved.orgId()) || !actor.spaceId().equals(saved.spaceId())
        || !actor.serviceActor().equals(saved.serviceActor())) throw new GraphException("ACCESS_DENIED", 403);
    var keys = new HashMap<String, String>();
    for (var node : original.graph().nodes()) keys.put(node.nodeId(), node.packageBinding().key());
    var attempts = new HashMap<>(GraphPlanStorage.attempts(plan));
    for (var spec : plan.nodes()) {
      var node = spec.resolved();
      var key = new GraphPackageBinding(node.packageDigest().value(), node.operatorType(),
          Long.parseLong(spec.catalogGeneration().value())).key();
      if (sinks.contains(node.nodeId().value())) {
        if (!OutputTargets.OPERATOR.equals(node.operatorType()) || spec.role() != Role.SINK)
          throw new GraphException("GRAPH_PLAN_NODE_BINDINGS_MISMATCH", 409);
        attempts.remove(key);
      } else if (!key.equals(keys.remove(node.nodeId().value())))
        throw new GraphException("GRAPH_PLAN_NODE_BINDINGS_MISMATCH", 409);
    }
    if (!keys.isEmpty()) throw new GraphException("GRAPH_PLAN_NODE_BINDINGS_MISMATCH", 409);
    return protectedReferences(actor, graph, revision, snapshot, attempts, false);
  }

  private List<GraphReferenceProof> protectedReferences(GraphActor actor, String graph, Revision revision,
      PreparedGraphSnapshot snapshot, Map<String,String> missing, boolean active) {
    var intent=saves.committedForRevision(actor,graph,revision);
    if (intent==null || !intent.prepared().equals(snapshot))
      throw new GraphException("GRAPH_PLAN_SAVE_PROOF_MISSING",409);
    var references = saves.references(intent.operationId(),actor.serviceActor());
    for (var ref : references) {
      String expected=missing.remove(ref.bindingKey());
      if (expected==null || !expected.equals(ref.validationAttemptId()) || !ref.state().equals("ACQUIRED"))
        throw new GraphException("GRAPH_PLAN_PACKAGE_PROOF_MISMATCH",409);
    }
    if (!missing.isEmpty()) throw new GraphException("GRAPH_PLAN_PACKAGE_UNPROTECTED",409);
    // 仅运行态并发读取本次已核对过的图引用。逐项匹配原持有者与验证代次，任一未知均不能放行。
    return active ? checks.map(references, ref -> proof(intent, ref))
        : references.stream().map(ref -> proof(intent, ref)).toList();
  }

  private GraphReferenceProof proof(GraphSaveIntent intent, GraphSaveReference ref) {
    var proof=packages.get(intent,ref);
    if (proof==null || !proof.state().equals("ACTIVE") || !ref.validationAttemptId().equals(proof.validationAttemptId()))
      throw new GraphException("GRAPH_PLAN_PACKAGE_UNPROTECTED",409);
    proof.matches(intent,ref);
    return proof;
  }

  private PreparedGraphSnapshot current(GraphActor actor,String graph,Revision revision) {
    var draft=drafts.get(actor,graph);
    if (!draft.revision().equals(revision.value())) throw new GraphException("GRAPH_REVISION_CONFLICT",409);
    return draft.snapshot();
  }

  static LogicalGraph verifyGraph(PreparedGraphSnapshot snapshot,Revision revision,ExecutionPlan plan) {
    var input=GraphDocuments.input("stored-graph",revision.value(),snapshot.title(),snapshot.graphJson(),snapshot.editorStateJson());
    var nodes=new HashMap<String,GraphPackageBinding>();
    for (var node : plan.nodes()) {
      var resolved=node.resolved();
      nodes.put(resolved.nodeId().value(),new GraphPackageBinding(resolved.packageDigest().value(),resolved.operatorType(),
          Long.parseLong(node.catalogGeneration().value())));
    }
    if (input.graph().nodes().size()!=nodes.size() || input.graph().nodes().stream()
        .anyMatch(node -> !node.packageBinding().equals(nodes.remove(node.nodeId()))))
      throw new GraphException("GRAPH_PLAN_NODE_BINDINGS_MISMATCH",409);
    var edges=new ArrayList<LogicalGraph.Edge>();
    plan.stages().forEach(stage -> stage.internalEdges().forEach(edge -> edges.add(edge(edge))));
    plan.exchanges().forEach(exchange -> edges.add(edge(exchange.edge())));
    if (!Objects.equals(input.alarmDelivery(), plan.alarmDelivery())
        || input.graph().edges().size()!=edges.size() || !Set.copyOf(input.graph().edges()).equals(Set.copyOf(edges))
        || input.terminals().size()!=plan.terminals().size() || !Set.copyOf(input.terminals()).equals(Set.copyOf(plan.terminals())))
      throw new GraphException("GRAPH_PLAN_TOPOLOGY_MISMATCH",409);
    return input.graph();
  }

  private static LogicalGraph.Edge edge(EdgeSpec edge) {
    return new LogicalGraph.Edge(edge.edgeId().value(),
        new LogicalGraph.Endpoint(edge.from().nodeId().value(),edge.from().portId().value()),
        new LogicalGraph.Endpoint(edge.to().nodeId().value(),edge.to().portId().value()));
  }
}
