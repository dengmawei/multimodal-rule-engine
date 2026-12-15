package io.gewu.platform.workbench.preview.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.workbench.preview.domain.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

/** Session transitions and minimum audit are atomic; no package-service table is writable here. */
public final class MyBatisPreviewSessionStore implements PreviewSessionStore {
  private final PreviewSessionMapper mapper;
  private final TransactionTemplate tx;
  public MyBatisPreviewSessionStore(PreviewSessionMapper mapper, TransactionTemplate tx) { this.mapper=mapper; this.tx=tx; }
  private <T> T transaction(Supplier<T> work) { return tx.execute(status -> work.get()); }
  private static PreviewException conflict(String code) { return new PreviewException(code,409); }
  private static PreviewSession found(PreviewSession row) {
    if (row == null) throw new PreviewException("SESSION_NOT_FOUND",404);
    return row;
  }
  private static void holder(PreviewSession row, String service) {
    if (!row.serviceActor().equals(service)) throw new PreviewException("SESSION_HOLDER_MISMATCH",403);
  }
  private static void identity(PreviewSession row, PreviewIdentity identity) {
    if (!row.tenantId().equals(identity.tenantId()) || !row.orgId().equals(identity.orgId())
        || !row.spaceId().equals(identity.spaceId()) || !row.actorId().equals(identity.actorId())
        || !row.serviceActor().equals(identity.serviceActor())) throw new PreviewException("SESSION_NOT_FOUND",404);
  }
  private void audit(PreviewSession row, String actor, String event) {
    if (mapper.audit(row,actor,event,UUID.randomUUID().toString()) != 1) throw new IllegalStateException("WORKBENCH_AUDIT_NOT_PERSISTED");
  }
  public PreviewSession begin(PreviewSession proposed) {
    if (!proposed.phase().equals("PREPARING") || proposed.revision()!=0 || proposed.closeReason()!=null || proposed.errorCode()!=null)
      throw new IllegalArgumentException("new preparing session required");
    return transaction(() -> {
      mapper.insert(proposed);
      var row = found(mapper.lockRequest(proposed.spaceId(),proposed.actorId(),proposed.requestId()));
      if (!row.tenantId().equals(proposed.tenantId()) || !row.orgId().equals(proposed.orgId())
          || !row.serviceActor().equals(proposed.serviceActor()) || !row.digest().equals(proposed.digest())
          || row.catalogGeneration()!=proposed.catalogGeneration()) throw conflict("SESSION_REQUEST_CONFLICT");
      if (row.sessionId().equals(proposed.sessionId())) audit(row,row.actorId(),"SESSION_ACCEPTED");
      return row;
    });
  }
  public PreviewSession get(PreviewIdentity who, String id) {
    new Identity(id); var row = found(mapper.find(id)); identity(row,who); return row;
  }
  public PreviewSession byRequest(PreviewIdentity who, String request) {
    new Identity(request); var row = mapper.request(who.spaceId(),who.actorId(),request);
    if (row != null) identity(row,who); return row;
  }
  private PreviewSession change(PreviewSession row, String phase, long deadline, boolean readOnly, String reason, String actor, String event) {
    var next = new PreviewSession(row.sessionId(),row.tenantId(),row.orgId(),row.spaceId(),row.actorId(),row.serviceActor(),
        row.requestId(),row.grantId(),row.pageInstanceId(),row.nodeId(),row.digest(),row.catalogGeneration(),deadline,readOnly,
        phase,row.revision(),reason,row.errorCode());
    if (mapper.update(next)!=1) throw conflict("SESSION_REVISION_CONFLICT");
    audit(next,actor,event); return found(mapper.find(row.sessionId()));
  }
  /** 把包服务授权投影为工作台会话。只读只能收紧、期限只能缩短，迟到可写结果不能覆盖新状态。 */
  public PreviewSession activate(String id, String service, GrantAcceptance grant) {
    return transaction(() -> {
      var row=found(mapper.lock(id)); holder(row,service);
      if (!row.grantId().equals(grant.grantId()) || !row.sessionId().equals(grant.sessionId())
          || !row.pageInstanceId().equals(grant.pageInstanceId()) || !row.digest().equals(grant.digest())
          || grant.expiresAtMillis()<=0) throw conflict("REMOTE_GRANT_MISMATCH");
      if (!Set.of("PREPARING","ACTIVE").contains(row.phase())) return row;
      long deadline=Math.min(row.deadlineMillis(),grant.expiresAtMillis());
      boolean readOnly=row.readOnly()||grant.readOnly();
      if(row.phase().equals("ACTIVE")&&deadline==row.deadlineMillis()&&readOnly==row.readOnly())return row;
      return change(row,"ACTIVE",deadline,readOnly,null,service,
          row.phase().equals("PREPARING")?"SESSION_READY":"SESSION_ACCESS_RESTRICTED");
    });
  }
  /** 先持久化关闭意图，再由协调器联系包服务释放；网络超时不丢弃关闭待办。 */
  public PreviewSession requestClose(String id, String actor, String reason) {
    new Identity(actor);
    if (reason == null || !reason.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("close reason required");
    return transaction(() -> {
      var row=found(mapper.lock(id));
      if (!row.actorId().equals(actor) && !row.serviceActor().equals(actor)) throw new PreviewException("SESSION_HOLDER_MISMATCH",403);
      if (Set.of("CLOSING","CLOSED").contains(row.phase())) return row;
      return change(row,"CLOSING",row.deadlineMillis(),row.readOnly(),reason,actor,"SESSION_CLOSE_REQUESTED");
    });
  }
  /** 只有包服务提供真实释放证明才终结会话；关闭 UI 或收到普通 HTTP 成功不算释放证据。 */
  public PreviewSession closed(String id, String service, CloseProof proof) {
    return transaction(() -> {
      var row=found(mapper.lock(id)); holder(row,service);
      if (!row.grantId().equals(proof.grantId())) throw conflict("REMOTE_GRANT_MISMATCH");
      if (proof.resourceReadsPending() || !Set.of("RELEASED","CLOSED_BEFORE_OPEN").contains(proof.state())) throw conflict("REMOTE_CLOSE_INCOMPLETE");
      if (row.phase().equals("CLOSED")) return row;
      if (!row.phase().equals("CLOSING")) throw conflict("SESSION_CLOSE_NOT_REQUESTED");
      return change(row,"CLOSED",row.deadlineMillis(),row.readOnly(),row.closeReason(),service,"SESSION_CLOSED");
    });
  }
  public List<PreviewSession> candidates(String service, long now, String after, int limit) {
    new Identity(service); if (after!=null) new Identity(after);
    if (now<0 || limit<1 || limit>256) throw new IllegalArgumentException("bounded session scan required");
    return mapper.candidates(service,now,after,limit);
  }
}
