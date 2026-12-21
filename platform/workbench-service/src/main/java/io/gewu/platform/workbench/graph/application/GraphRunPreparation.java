package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan;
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

  public GraphRunPreparation(GraphDraftStore drafts,GraphSaveStore saves,PackageGraphClient packages) {
    this.drafts=drafts;
    this.saves=saves;
    this.packages=packages;
  }

  public Prepared sample(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint,
      SamplePlanAdmission.Profile profile) {
    if (!actor.writable()) throw new GraphException("GRAPH_WRITE_FORBIDDEN",403);
    return prepare(actor,graph,revision,planFingerprint,Objects.requireNonNull(profile),false);
  }

  /** 内部控制服务读取冻结材料。独立的运行准入仍由控制面负责。 */
  public Prepared forRun(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint) {
    return prepare(actor,graph,revision,planFingerprint,null,false);
  }

  /** 调试会话持有显式修订。读取历史计划也必须核实原图用途与包验证代次。 */
  public Prepared forDebug(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint) {
    return pinned(actor,graph,revision,planFingerprint);
  }

  /** 发布和调试分别授权，共用原修订的保存证明与包保护核对。 */
  public Prepared pinned(GraphActor actor, String graph, Revision revision, PackageDigest planFingerprint) {
    return prepare(actor,graph,revision,planFingerprint,null,true);
  }

  private Prepared prepare(GraphActor actor,String graph,Revision revision,PackageDigest planFingerprint,
      SamplePlanAdmission.Profile profile,boolean pinned) {
    var snapshot=pinned ? drafts.snapshot(actor,graph,revision) : current(actor,graph,revision);
    if (!snapshot.analysisState().equals("VALID")) throw new GraphException("GRAPH_PLAN_NOT_VALID",409);
    var plan=GraphPlanStorage.plan(snapshot.analysisJson());
    if (plan==null) throw new GraphException("GRAPH_SAVED_PLAN_REQUIRED",409);
    if (!plan.planFingerprint().equals(planFingerprint)) throw new GraphException("GRAPH_PLAN_CHANGED",409);
    verifyGraph(snapshot,revision,plan);
    try {
      if (profile != null) {
        if (StrictAsyncPlan.uses(plan)) StrictAsyncPlan.verifyHost(plan, profile);
        else SamplePlanAdmission.verify(plan, profile);
      }
    } catch (IllegalArgumentException rejected) {
      throw new GraphException(rejected.getMessage(),409);
    }

    var intent=saves.committedForRevision(actor,graph,revision);
    if (intent==null || !intent.prepared().equals(snapshot))
      throw new GraphException("GRAPH_PLAN_SAVE_PROOF_MISSING",409);
    var missing=new HashMap<>(GraphPlanStorage.attempts(plan));
    var proofs=new ArrayList<GraphReferenceProof>();
    for (var ref : saves.references(intent.operationId(),actor.serviceActor())) {
      String expected=missing.remove(ref.bindingKey());
      if (expected==null || !expected.equals(ref.validationAttemptId()) || !ref.state().equals("ACQUIRED"))
        throw new GraphException("GRAPH_PLAN_PACKAGE_PROOF_MISMATCH",409);
      var proof=packages.get(intent,ref);
      if (proof==null || !proof.state().equals("ACTIVE") || !expected.equals(proof.validationAttemptId()))
        throw new GraphException("GRAPH_PLAN_PACKAGE_UNPROTECTED",409);
      proof.matches(intent,ref);
      proofs.add(proof);
    }
    if (!missing.isEmpty()) throw new GraphException("GRAPH_PLAN_PACKAGE_UNPROTECTED",409);
    // 远端查询期间允许编辑；出现新修订时本次准备应重来。固定材料本身不授予执行权。
    if (!pinned) current(actor,graph,revision);
    return new Prepared(actor.tenantId(),actor.orgId(),actor.spaceId(),graph,revision,plan,proofs);
  }

  private PreparedGraphSnapshot current(GraphActor actor,String graph,Revision revision) {
    var draft=drafts.get(actor,graph);
    if (!draft.revision().equals(revision.value())) throw new GraphException("GRAPH_REVISION_CONFLICT",409);
    return draft.snapshot();
  }

  static void verifyGraph(PreparedGraphSnapshot snapshot,Revision revision,ExecutionPlan plan) {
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
    if (input.graph().edges().size()!=edges.size() || !Set.copyOf(input.graph().edges()).equals(Set.copyOf(edges))
        || input.terminals().size()!=plan.terminals().size() || !Set.copyOf(input.terminals()).equals(Set.copyOf(plan.terminals())))
      throw new GraphException("GRAPH_PLAN_TOPOLOGY_MISMATCH",409);
  }

  private static LogicalGraph.Edge edge(EdgeSpec edge) {
    return new LogicalGraph.Edge(edge.edgeId().value(),
        new LogicalGraph.Endpoint(edge.from().nodeId().value(),edge.from().portId().value()),
        new LogicalGraph.Endpoint(edge.to().nodeId().value(),edge.to().portId().value()));
  }
}
