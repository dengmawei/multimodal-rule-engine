package io.gewu.platform.workbench.graph.persistence;

import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.contracts.*;
import java.time.Clock;
import java.util.*;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工作台责任单写者：意图锁 → 本地草稿请求/图锁；事务内不调用包服务。
 * 取消与提交竞争同一意图锁。COMMITTED 与草稿快照同事务，不能因响应丢失补偿已保存的引用。
 */
public final class MyBatisGraphSaveStore implements GraphSaveStore {
  private final GraphSaveMapper mapper;
  private final GraphDraftMapper draftMapper;
  private final MyBatisGraphDraftStore drafts;
  private final TransactionTemplate tx;
  private final Clock clock;
  public MyBatisGraphSaveStore(GraphSaveMapper mapper, GraphDraftMapper drafts, TransactionTemplate tx, Clock clock) {
    this.mapper=Objects.requireNonNull(mapper); this.draftMapper=Objects.requireNonNull(drafts);
    this.tx=Objects.requireNonNull(tx); this.clock=Objects.requireNonNull(clock);
    if(tx.getPropagationBehavior()!=org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRED)
      throw new IllegalArgumentException("shared REQUIRED transaction boundary required");
    this.drafts=new MyBatisGraphDraftStore(drafts,tx,clock);
  }
  private static void one(int rows) { if(rows!=1) throw new IllegalStateException("GRAPH_SAVE_ATOMIC_WRITE_FAILED"); }
  private void authorize(GraphActor actor, boolean write) {
    if(actor.validUntilMillis()<=clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED",401);
    if(write&&!actor.writable()) throw new GraphException("GRAPH_WRITE_FORBIDDEN",403);
  }
  private static GraphSaveIntent owned(GraphSaveIntent row,String service) {
    new Identity(service);
    if(row==null) throw new GraphException("GRAPH_SAVE_NOT_FOUND",404);
    if(!row.serviceActor().equals(service)) throw new GraphException("GRAPH_SAVE_HOLDER_MISMATCH",403);
    return row;
  }
  private GraphSaveIntent locked(String id,String service) { new Identity(id); return owned(mapper.lock(id),service); }
  private void audit(GraphSaveIntent row,String event,String detail) { one(mapper.audit(row,event,detail,UUID.randomUUID().toString())); }
  private GraphSaveIntent phase(GraphSaveIntent row,String next,String reason) {
    one(mapper.phase(row.operationId(),row.phase(),next,reason)); audit(row,next,reason);
    return owned(mapper.find(row.operationId()),row.serviceActor());
  }
  public GraphSaveIntent accept(GraphActor actor,String request,String graph,Revision expected,
      PreparedGraphSnapshot prepared,List<GraphPackageBinding> input) {
    authorize(actor,true); new Identity(request); new Identity(graph); Objects.requireNonNull(expected); Objects.requireNonNull(prepared);
    var bindings=List.copyOf(input).stream().sorted(Comparator.comparing(GraphPackageBinding::key)).toList();
    if(bindings.size()>256 || bindings.stream().map(GraphPackageBinding::key).distinct().count()!=bindings.size())
      throw new IllegalArgumentException("bounded distinct package bindings required");
    var parts=new ArrayList<>(List.of(graph,expected.value(),prepared.fingerprint().value()));
    bindings.forEach(b->parts.add(b.key()));
    var proposed=new GraphSaveIntent(UUID.randomUUID().toString(),actor.tenantId(),actor.orgId(),actor.spaceId(),actor.actorId(),
        actor.serviceActor(),request,graph,expected.value(),PreparedGraphSnapshot.digest(parts).value(),"PREPARING",null,
        prepared.title(),prepared.graphJson(),prepared.editorStateJson(),prepared.analysisJson(),prepared.analysisState(),actor.validUntilMillis());
    return tx.execute(status->{
      mapper.insert(proposed);
      var row=owned(mapper.lockRequest(actor,request),actor.serviceActor());
      authorize(actor,true);
      if(!row.fingerprint().equals(proposed.fingerprint())) throw new GraphException("GRAPH_SAVE_REQUEST_CONFLICT",409);
      if(!row.operationId().equals(proposed.operationId())) return row;
      if(draftMapper.find(actor,graph)==null) throw new GraphException("GRAPH_NOT_FOUND",404);
      for(var binding:bindings) {
        var old=mapper.reusable(row,binding.key());
        // 仅共享已提交历史，不抢占另一个准备中意图；失败方不得释放复用用途。
        var ref=old==null
            ? new GraphSaveReference(row.operationId(),binding.key(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),
                binding.digest(),binding.operatorType(),binding.generation(),"NEW","PLANNED",null,null,null)
            : new GraphSaveReference(row.operationId(),binding.key(),old.referenceId(),old.requestId(),old.digest(),old.operatorType(),old.generation(),
                "REUSED","ACQUIRED",old.catalogOperationId(),old.sourceOperationId(),old.validationAttemptId());
        one(mapper.insertReference(ref));
      }
      authorize(actor,true); audit(row,"ACCEPTED",row.graphId()); return row;
    });
  }
  public GraphSaveIntent query(GraphActor actor,String request) {
    authorize(actor,false); new Identity(request);
    var row=mapper.findRequest(actor,request); return row==null?null:owned(row,actor.serviceActor());
  }
  public GraphSaveIntent committedForRevision(GraphActor actor,String graph,Revision revision) {
    authorize(actor,false);
    new Identity(graph);
    return mapper.committedForRevision(actor,graph,revision.value());
  }
  public GraphSaveIntent get(String id,String service) { new Identity(id);return owned(mapper.find(id),service); }
  public List<String> pendingIds(String service,String after,int limit) {
    new Identity(service);if(after!=null)new Identity(after);
    if(limit<1||limit>100)throw new IllegalArgumentException("bounded recovery page required");
    return List.copyOf(mapper.pendingIds(service,after,limit));
  }
  public List<GraphSaveReference> references(String id,String service) { get(id,service);return List.copyOf(mapper.references(id)); }
  private GraphSaveReference reference(String id,String ref) {
    return mapper.references(id).stream().filter(r->r.referenceId().equals(ref)).findFirst()
        .orElseThrow(()->new GraphException("GRAPH_REFERENCE_NOT_PLANNED",409));
  }
  public void acquired(String id,String service,GraphReferenceProof proof) {
    Objects.requireNonNull(proof);
    tx.executeWithoutResult(status->{
      var row=locked(id,service);var ref=reference(id,proof.referenceId());
      if(ref.state().equals("CLOSED")) throw new GraphException("GRAPH_REFERENCE_CLOSED",409);
      proof.matches(row,ref);
      if(!proof.state().equals("ACTIVE")) throw new GraphException("GRAPH_REFERENCE_NOT_ACTIVE",409);
      if(ref.state().equals("ACQUIRED")) return;
      if(!Set.of("PREPARING","ABORTING").contains(row.phase())) throw new GraphException("GRAPH_SAVE_TERMINAL",409);
      one(mapper.acquire(id,proof));audit(row,"REFERENCE_ACQUIRED",proof.referenceId());
    });
  }
  public GraphSaveIntent commit(String id,String service) {
    return tx.execute(status->{
      var row=locked(id,service);
      if(!row.phase().equals("PREPARING")) return row;
      if(row.deadlineMillis()<=clock.millis()) return phase(row,"ABORTING","AUTHORIZATION_EXPIRED");
      if(mapper.references(id).stream().anyMatch(r->!r.state().equals("ACQUIRED")))
        throw new GraphException("GRAPH_REFERENCES_PENDING",409);
      // 内部事务请求身份为本意图 ID；成功收据和意图标记一起提交/回滚。
      var result=drafts.save(row.actor(),row.graphId(),row.operationId(),new Revision(row.expectedRevision()),row.prepared());
      return result.outcome().equals("SAVED") ? phase(row,"COMMITTED",null) : phase(row,"ABORTING","CAS_CONFLICT");
    });
  }
  public GraphSaveIntent abort(String id,String service,String reason) {
    if(reason==null||!reason.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("stable abort reason required");
    return tx.execute(status->{var row=locked(id,service);return row.phase().equals("PREPARING")?phase(row,"ABORTING",reason):row;});
  }
  public GraphSaveIntent cancel(GraphActor actor,String request) {
    authorize(actor,true);new Identity(request);
    return tx.execute(status->{
      var row=owned(mapper.lockRequest(actor,request),actor.serviceActor());
      // 用户修改与服务到期补偿区分：在意图锁内复核本次用户身份，而非仅依赖原接纳期限。
      authorize(actor,true);
      if(!row.phase().equals("PREPARING"))return row;
      one(mapper.phase(row.operationId(),"PREPARING","ABORTING","CANCELLED"));
      one(mapper.cancelAudit(row,actor.actorId(),UUID.randomUUID().toString()));
      return owned(mapper.find(row.operationId()),actor.serviceActor());
    });
  }
  public void closed(String id,String service,String refId,String closeState) {
    if(!Set.of("RELEASED","CLOSED_BEFORE_ACQUIRE").contains(closeState)) throw new IllegalArgumentException("durable close proof required");
    tx.executeWithoutResult(status->{
      var row=locked(id,service);var ref=reference(id,refId);
      if(!ref.ownership().equals("NEW")) throw new GraphException("GRAPH_REFERENCE_NOT_OWNED",409);
      if(!Set.of("ABORTING","ABORTED").contains(row.phase())) throw new GraphException("GRAPH_SAVE_NOT_ABORTING",409);
      if(ref.state().equals("CLOSED")) return;
      if(ref.state().equals("ACQUIRED")&&!closeState.equals("RELEASED")) throw new GraphException("GRAPH_CLOSE_PROOF_MISMATCH",502);
      one(mapper.close(id,refId));audit(row,"REFERENCE_CLOSED",refId);
    });
  }
  public GraphSaveIntent settleAbort(String id,String service) {
    return tx.execute(status->{
      var row=locked(id,service);
      if(!row.phase().equals("ABORTING")) return row;
      if(mapper.references(id).stream().anyMatch(r->r.ownership().equals("NEW")&&!r.state().equals("CLOSED")))
        throw new GraphException("GRAPH_RELEASE_PENDING",409);
      return phase(row,"ABORTED",row.reason());
    });
  }
}
