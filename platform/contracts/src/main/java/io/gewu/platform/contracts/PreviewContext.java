package io.gewu.platform.contracts;

import java.util.Set;

/**
 * Candidate PACKAGE_PREVIEW descriptor only; does not implement or approve K5 bridge/permissions.
 */
public record PreviewContext(
    Identity sessionId,
    Identity pageInstanceId,
    Identity nodeId,
    PackageDigest packageDigest,
    Identity spaceId,
    String contextKind,
    Revision editRevision,
    Revision contextRevision,
    Revision persistedGraphRevision,
    boolean readOnly,
    Set<String> capabilities) {
  public PreviewContext {
    Checks.required(sessionId, "sessionId");
    Checks.required(pageInstanceId, "pageInstanceId");
    Checks.required(nodeId, "nodeId");
    Checks.required(packageDigest, "digest");
    Checks.required(spaceId, "spaceId");
    Checks.required(editRevision, "editRevision");
    Checks.required(contextRevision, "contextRevision");
    if (!"PACKAGE_PREVIEW".equals(contextKind) || persistedGraphRevision != null)
      throw new IllegalArgumentException("preview has no persisted graph");
    capabilities = Checks.capabilities(capabilities);
  }
}
