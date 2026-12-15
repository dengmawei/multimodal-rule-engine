package io.gewu.platform.workbench.preview.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.workbench.preview.domain.*;
import java.time.*;
import java.util.*;

/** Accept locally before remote mutation; uncertain replies never create a different grant. */
public final class PreviewSessionService {
  public record View(PreviewSession session, PackagePreviewClient.Grant grant, String pendingCode) {}
  private final PreviewSessionStore store;
  private final PackagePreviewClient remote;
  private final Clock clock;
  private final Duration lifetime;
  public PreviewSessionService(PreviewSessionStore store, PackagePreviewClient remote, Clock clock, Duration lifetime) {
    this.store=store; this.remote=remote; this.clock=clock; this.lifetime=lifetime;
    if (lifetime.toMillis()<1 || lifetime.compareTo(Duration.ofHours(1))>0) throw new IllegalArgumentException("bounded preview lifetime required");
  }
  private PreviewIdentity identity(String bearer, String space) {
    new Identity(space);
    var identity = remote.authorize(bearer,space);
    if (!identity.spaceId().equals(space)) throw new PreviewException("REMOTE_IDENTITY_MISMATCH",502);
    if (identity.validUntilMillis()<=clock.millis()) throw new PreviewException("IDENTITY_EXPIRED",401);
    return identity;
  }
  /** 工作台先建立会话责任，再申请包服务用途；远端结果未知时继续查询原身份，禁止伪造新的成功会话。 */
  public View create(String bearer, String space, String request, String digest, long generation) {
    var who = identity(bearer,space);
    var row = store.begin(PreviewSession.proposed(who,request,digest,generation,clock.instant().plus(lifetime).toEpochMilli()));
    return resolve(bearer,row,true);
  }
  public View get(String bearer, String space, String sessionId) {
    return resolve(bearer,store.get(identity(bearer,space),sessionId),false);
  }
  public View byRequest(String bearer, String space, String request) {
    var row = store.byRequest(identity(bearer,space),request);
    if (row==null) throw new PreviewException("SESSION_NOT_FOUND",404);
    return resolve(bearer,row,false);
  }
  public View prepare(String bearer, String space, String sessionId) {
    return resolve(bearer,store.get(identity(bearer,space),sessionId),true);
  }
  public View close(String bearer, String space, String sessionId) {
    var who=identity(bearer,space); var row=store.get(who,sessionId);
    return new View(store.requestClose(row.sessionId(),who.actorId(),"USER_CLOSED"),null,null);
  }
  /** 授权、读包和再次确认会话分开。迟到的读响应不能延长已关闭的用途。 */
  public Map<String,String> configurationSchema(String bearer, String space, String sessionId) {
    var who = identity(bearer, space);
    var session = store.get(who, sessionId);
    requireActive(session, who);
    var schema = remote.configurationSchema(bearer, session);
    requireActive(store.get(who, sessionId), who);
    return schema;
  }

  public Map<String,String> validateConfiguration(String bearer,String space,String sessionId,PreviewConfigCheck request) {
    var who=identity(bearer,space);var row=store.get(who,sessionId);
    requireActive(row,who);request.requireBinding(row);
    var result=remote.validateConfiguration(bearer,row,request);
    // A completed read does not authorize reviving a closed page or extending its deadline.
    var current=store.get(who,sessionId);requireActive(current,who);request.requireBinding(current);
    var output=new LinkedHashMap<String,String>(result);output.put("nodeId",current.nodeId());return Map.copyOf(output);
  }
  private void requireActive(PreviewSession row,PreviewIdentity who) {
    if(!row.phase().equals("ACTIVE")||row.deadlineMillis()<=clock.millis()) throw new PreviewException("SESSION_NOT_ACTIVE",409);
    if(who.validUntilMillis()<=clock.millis()) throw new PreviewException("IDENTITY_EXPIRED",401);
  }
  private View resolve(String bearer, PreviewSession row, boolean mayOpen) {
    if (Set.of("CLOSING","CLOSED").contains(row.phase())) return new View(row,null,null);
    if (clock.millis()>=row.deadlineMillis())
      return new View(store.requestClose(row.sessionId(),row.serviceActor(),"EXPIRED"),null,null);
    PackagePreviewClient.Grant grant;
    try {
      grant = mayOpen && row.phase().equals("PREPARING") ? remote.open(bearer,row) : remote.query(bearer,row);
    } catch (PreviewException failure) {
      if (failure.status()>=500 || (failure.status()==404 && !mayOpen && row.phase().equals("PREPARING")))
        return new View(row,null,failure.code());
      return new View(store.requestClose(row.sessionId(),row.serviceActor(),"PREPARE_REJECTED"),null,failure.code());
    }
    var acceptance=grant.acceptance(row);
    if (!grant.resourceAccess().equals("READY") || grant.expiresAtMillis()<=clock.millis())
      return new View(store.requestClose(row.sessionId(),row.serviceActor(),"UPSTREAM_CLOSED"),null,null);
    var observed=store.activate(row.sessionId(),row.serviceActor(),acceptance);
    if (!observed.phase().equals("ACTIVE")) return new View(observed,null,null);
    if (clock.millis()>=observed.deadlineMillis())
      return new View(store.requestClose(observed.sessionId(),observed.serviceActor(),"EXPIRED"),null,null);
    return new View(observed,grant,null);
  }
}
