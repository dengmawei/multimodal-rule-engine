package io.gewu.platform.workbench.preview.domain;

import java.util.List;

/** Internal use-case persistence; authorization must precede every externally requested write. */
public interface PreviewSessionStore {
  record GrantAcceptance(String grantId, String sessionId, String pageInstanceId, String digest, long expiresAtMillis, boolean readOnly) {}
  record CloseProof(String grantId, String state, boolean resourceReadsPending) {}
  PreviewSession begin(PreviewSession proposed);
  PreviewSession get(PreviewIdentity identity, String sessionId);
  PreviewSession byRequest(PreviewIdentity identity, String requestId);
  /** Activates PREPARING or durably tightens ACTIVE access; never relaxes a prior restriction. */
  PreviewSession activate(String sessionId, String serviceActor, GrantAcceptance acceptance);
  PreviewSession requestClose(String sessionId, String actingActor, String reason);
  PreviewSession closed(String sessionId, String serviceActor, CloseProof proof);
  List<PreviewSession> candidates(String serviceActor, long nowMillis, String after, int limit);
}
