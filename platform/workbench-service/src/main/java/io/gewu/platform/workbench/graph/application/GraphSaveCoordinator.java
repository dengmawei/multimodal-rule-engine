package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Clock;
import java.util.*;

/** 协调内部已准备快照，不将客户端传入的 VALID 当作 Planner 结果。 */
public final class GraphSaveCoordinator {
  public record Progress(GraphSaveIntent intent,String waitingCode) {}
  private final GraphSaveStore store;
  private final PackageGraphClient packages;
  private final Clock clock;
  private static final Set<String> DEFINITE_BINDING_REJECTIONS=Set.of(
      "CATALOG_NOT_FOUND","CATALOG_NOT_AVAILABLE","CATALOG_GENERATION_CONFLICT","OPERATOR_TYPE_MISMATCH",
      "MATERIAL_NOT_READY","OPERATION_NOT_FOUND","PACKAGE_REMOVAL_REQUESTED","GRAPH_REFERENCE_CLOSED",
      "GRAPH_REFERENCE_REQUEST_CONFLICT","GRAPH_REFERENCE_HOLDER_MISMATCH","FORBIDDEN","INVALID_REQUEST");
  public GraphSaveCoordinator(GraphSaveStore store,PackageGraphClient packages,Clock clock) {
    this.store=Objects.requireNonNull(store);this.packages=Objects.requireNonNull(packages);this.clock=Objects.requireNonNull(clock);
  }
  GraphActor authorize(String bearer,String space,boolean write) {
    var who=packages.authorize(bearer,space);
    if(!who.spaceId().equals(space)||!who.serviceActor().equals(packages.serviceActor())) throw new GraphException("GRAPH_AUTHORITY_MISMATCH",502);
    if(who.validUntilMillis()<=clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED",401);
    if(write&&!who.writable()) throw new GraphException("GRAPH_WRITE_FORBIDDEN",403);
    return who;
  }
  private static void outsideTransaction() {
    // 接纳必须先真实提交再发 RPC；外层事务回滚不能抹掉已经发出的远端引用责任。
    if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
      throw new GraphException("GRAPH_REMOTE_IN_TRANSACTION",409);
  }
  private GraphSaveIntent requested(GraphActor actor,String save) {
    var row=store.query(actor,save);
    if(row==null) throw new GraphException("GRAPH_SAVE_NOT_FOUND",404);
    return row;
  }
  public Progress submit(String bearer,String space,String save,String graph,Revision expected,PreparedGraphSnapshot prepared,List<GraphPackageBinding> bindings) {
    outsideTransaction();
    return submit(bearer,authorize(bearer,space,true),save,graph,expected,prepared,bindings);
  }
  Progress submit(String bearer,GraphActor who,String save,String graph,Revision expected,PreparedGraphSnapshot prepared,List<GraphPackageBinding> bindings) {
    outsideTransaction();
    var intent=store.accept(who,save,graph,expected,prepared,bindings);
    return advance(intent.operationId(),bearer);
  }
  public Progress resume(String bearer,String space,String save) {
    outsideTransaction();
    return advance(requested(authorize(bearer,space,true),save).operationId(),bearer);
  }
  public Progress cancel(String bearer,String space,String save) {
    outsideTransaction();
    var intent=store.cancel(authorize(bearer,space,true),save);
    return advance(intent.operationId(),null);
  }
  /** 无用户令牌的恢复只查询已有引用/完成原责任，缺失的新获取等待原用户或授权到期。 */
  public Progress reconcile(String operation) { outsideTransaction();return advance(operation,null); }
  private Progress advance(String operation,String bearer) {
    String service=packages.serviceActor(); var intent=store.get(operation,service);
    if(Set.of("COMMITTED","ABORTED").contains(intent.phase())) return new Progress(intent,null);
    if(intent.phase().equals("PREPARING")&&intent.deadlineMillis()<=clock.millis())
      intent=store.abort(operation,service,"AUTHORIZATION_EXPIRED");
    if(intent.phase().equals("ABORTING")) return clean(intent);
    var references=store.references(operation,service);
    var plan=GraphPlanStorage.plan(intent.analysisJson());
    var expected=plan==null?Map.<String,String>of():GraphPlanStorage.attempts(plan);
    if(plan!=null && !expected.keySet().equals(references.stream().map(GraphSaveReference::bindingKey)
        .collect(java.util.stream.Collectors.toSet())))
      return clean(store.abort(operation,service,"PLAN_PACKAGE_BINDINGS_MISMATCH"));
    for(var ref:references) {
      // 每个远程步骤前观察取消门；即便随后发生竞态，提交仍由同一意图锁裁决。
      var current=store.get(operation,service);
      if(!current.phase().equals("PREPARING")) return advance(operation,null);
      if(current.deadlineMillis()<=clock.millis())return clean(store.abort(operation,service,"AUTHORIZATION_EXPIRED"));
      var proof=packages.get(intent,ref);
      // 查询可能等待网络直至原期限后；不能用刷新后的 bearer 延长原意图或继续等待用户。
      if(intent.deadlineMillis()<=clock.millis())return clean(store.abort(operation,service,"AUTHORIZATION_EXPIRED"));
      if(proof==null) {
        if(!ref.ownership().equals("NEW")||!ref.state().equals("PLANNED"))
          throw new GraphException("GRAPH_REFERENCE_PROTECTION_MISSING",502);
        if(bearer==null) return new Progress(current,"USER_AUTHORIZATION_REQUIRED");
        try { proof=packages.acquire(bearer,intent,ref); }
        catch(GraphException rejected) {
          // 只有明确拒绝才转入补偿。超时、5xx、非法响应保留原请求，不能据此认定未获取。
          if(Set.of(400,403,404,409).contains(rejected.status())&&DEFINITE_BINDING_REJECTIONS.contains(rejected.code()))
            return clean(store.abort(operation,service,"PACKAGE_BINDING_REJECTED"));
          throw rejected;
        }
      }
      proof.matches(intent,ref); // 核对本次查询的引用，不能只按响应自报的 refId 再找另一个已获取项。
      // 包可能在分析后重验。目录摘要仍相同时也必须确认保存用途的验证代次。
      if(plan!=null && !expected.get(ref.bindingKey()).equals(proof.validationAttemptId()))
        return clean(store.abort(operation,service,"PLAN_PACKAGE_ATTEMPT_MISMATCH"));
      store.acquired(operation,service,proof);
    }
    var decided=store.commit(operation,service);
    return decided.phase().equals("ABORTING")?clean(decided):new Progress(decided,null);
  }
  private Progress clean(GraphSaveIntent intent) {
    // 迟到拒绝可能晚于另一协调者的成功提交；abort 返回的权威结果决定能否清理。
    // 必须在调用远端 close 之前挡住 COMMITTED，不能等本地 closed 的拒绝再发现引用已被远端释放。
    if(!intent.phase().equals("ABORTING")) return new Progress(intent,null);
    String service=packages.serviceActor();
    // 只关本意图新获取的 refId；即使调用未发出也要取得关闭门证明，防止迟到获取复活。
    for(var ref:store.references(intent.operationId(),service)) {
      if(!ref.ownership().equals("NEW")||ref.state().equals("CLOSED")) continue;
      var proof=packages.close(intent,ref);
      if(!proof.referenceId().equals(ref.referenceId())) throw new GraphException("GRAPH_CLOSE_PROOF_MISMATCH",502);
      store.closed(intent.operationId(),service,ref.referenceId(),proof.state());
    }
    return new Progress(store.settleAbort(intent.operationId(),service),null);
  }
}
