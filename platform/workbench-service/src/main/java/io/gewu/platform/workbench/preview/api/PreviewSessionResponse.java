package io.gewu.platform.workbench.preview.api;

import io.gewu.platform.workbench.preview.application.PreviewSessionService;

/** Browser wire projection, not the persistence record. Revisions/timestamps are exact strings. */
public record PreviewSessionResponse(String sessionId, String requestId, String spaceId,
    String pageInstanceId, String nodeId, String packageDigest, String catalogGeneration,
    String deadlineMillis, String sessionRevision, String phase, boolean readOnly,
    String contextKind, String persistedGraphRevision, String resourceAccess, String resourceBase,
    String pendingCode, String closeReason) {
  public static PreviewSessionResponse from(PreviewSessionService.View view, WorkbenchPreviewOrigins origins) {
    var row=view.session(); var grant=view.grant();
    boolean ready=row.phase().equals("ACTIVE") && grant!=null && grant.resourceAccess().equals("READY");
    if (grant!=null) grant.acceptance(row);
    String access=ready ? "READY" : switch(row.phase()) {
      case "CLOSING","CLOSED" -> row.phase();
      default -> "UNKNOWN";
    };
    String resource=ready ? origins.pluginOrigin()+"/plugin/t06/"+row.spaceId()+"/"+row.grantId()+"/"+grant.resourceCredential()+"/" : null;
    return new PreviewSessionResponse(row.sessionId(),row.requestId(),row.spaceId(),row.pageInstanceId(),row.nodeId(),row.digest(),
        Long.toString(row.catalogGeneration()),Long.toString(row.deadlineMillis()),Long.toString(row.revision()),row.phase(),
        !ready || row.readOnly() || grant.readOnly(),"PACKAGE_PREVIEW",null,access,resource,view.pendingCode(),row.closeReason());
  }
  @Override public String toString() { return "PreviewSessionResponse[sessionId="+sessionId+",phase="+phase+"]"; }
}
