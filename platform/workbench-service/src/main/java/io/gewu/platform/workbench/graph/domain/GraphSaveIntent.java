package io.gewu.platform.workbench.graph.domain;

/** 工作台内部持久责任。deadline 是原接纳授权上界，不保存用户令牌，不由重试延长。 */
public record GraphSaveIntent(
    String operationId,
    String tenantId,
    String orgId,
    String spaceId,
    String actorId,
    String serviceActor,
    String saveId,
    String graphId,
    String expectedRevision,
    String fingerprint,
    String phase,
    String reason,
    String title,
    String graphJson,
    String editorStateJson,
    String analysisJson,
    String analysisState,
    long deadlineMillis) {

  public GraphActor actor() {
    return new GraphActor(
        tenantId, orgId, spaceId, actorId, serviceActor, deadlineMillis, true);
  }

  public PreparedGraphSnapshot prepared() {
    return new PreparedGraphSnapshot(title, graphJson, editorStateJson, analysisJson, analysisState);
  }
}
