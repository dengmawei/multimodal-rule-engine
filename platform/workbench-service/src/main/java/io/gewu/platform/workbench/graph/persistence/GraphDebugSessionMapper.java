package io.gewu.platform.workbench.graph.persistence;

import io.gewu.platform.workbench.graph.domain.GraphActor;
import org.apache.ibatis.annotations.Param;

/** 单表只处理工作台持有的调试会话；运行权和 Worker 回执由控制服务持有。 */
public interface GraphDebugSessionMapper {
  record Row(String sessionId, String requestId, String graphId, String graphRevision, String snapshotDigest,
      String planFingerprint, String specDigest, String fixtureDigest, String specJson, String phase,
      int driverCursor, String operationId, String runScope, long controlVersion, String waitReason,
      String releaseState, Long clockMillis) {}

  void reserve(@Param("a") GraphActor actor, @Param("r") Row row);
  void lockSpaceBudget(@Param("a") GraphActor actor);
  long active(@Param("a") GraphActor actor);
  int dispatch(@Param("a") GraphActor actor, @Param("id") String session);
  int expireUnused(@Param("a") GraphActor actor, @Param("ttl") int seconds);
  record Candidate(String sessionId, String actorId) {}
  java.util.List<Candidate> candidates(@Param("a") GraphActor actor);
  record Owner(String tenantId,String orgId,String spaceId,String actorId) {
    public static Owner of(GraphActor actor) {
      return new Owner(actor.tenantId(),actor.orgId(),actor.spaceId(),actor.actorId());
    }
  }
  void checked(@Param("a") Owner owner,@Param("id") String id);
  Row owned(@Param("a") Owner owner,@Param("id") String id);
  Row byRequest(@Param("a") GraphActor actor, @Param("id") String requestId);
  Row bySession(@Param("a") GraphActor actor, @Param("id") String sessionId);
  int observe(@Param("a") Owner owner, @Param("s") io.gewu.platform.plan.DebugRun.Status status);
  record NodePlan(String payloadDigest, String planPayload) {}
  void saveNodePlan(@Param("id") String sessionId, @Param("digest") String digest,@Param("payload") String payload);
  NodePlan nodePlan(@Param("id") String sessionId);
}
