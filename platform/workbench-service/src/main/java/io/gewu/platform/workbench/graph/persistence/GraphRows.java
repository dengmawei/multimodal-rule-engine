package io.gewu.platform.workbench.graph.persistence;

import io.gewu.platform.workbench.graph.domain.*;

/** MyBatis 扁平行类型只属于工作台基础设施，不进入算子 SDK。 */
public final class GraphRows {
  private GraphRows() {}
  public record Draft(String graphId, String tenantId, String orgId, String spaceId, String revision,
                      String title, String graphJson, String editorStateJson, String analysisJson, String analysisState) {
    public PreparedGraphSnapshot content() { return new PreparedGraphSnapshot(title, graphJson, editorStateJson, analysisJson, analysisState); }
    public GraphDraft view() { return new GraphDraft(graphId, tenantId, orgId, spaceId, revision, content()); }
  }
  public record Write(String operationId, String tenantId, String orgId, String spaceId,
                      String actorId, String serviceActor, String action, String requestId,
                      String requestFingerprint, String graphId, String expectedRevision,
                      String outcome, String observedRevision, String resultRevision) {
    public GraphWriteReceipt receipt() { return new GraphWriteReceipt(operationId, graphId, actorId, action, requestId,
        requestFingerprint, outcome, expectedRevision, observedRevision, resultRevision); }
    public Write decided(String outcome, String observed, String result) {
      return new Write(operationId, tenantId, orgId, spaceId, actorId, serviceActor, action, requestId,
          requestFingerprint, graphId, expectedRevision, outcome, observed, result);
    }
  }
}
