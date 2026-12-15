package io.gewu.platform.workbench.preview.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.workbench.preview.domain.*;
import java.util.*;

/** Typed inter-service port; transport implementations must authenticate and bound responses. */
public interface PackagePreviewClient {
  String serviceActor();
  PreviewIdentity authorize(String userBearer, String spaceId);
  Grant open(String userBearer, PreviewSession session);
  Grant query(String userBearer, PreviewSession session);
  PreviewSessionStore.CloseProof close(PreviewSession session);
  Map<String,String> configurationSchema(String bearer, PreviewSession session);
  Map<String,String> validateConfiguration(String userBearer,PreviewSession session,PreviewConfigCheck request);
  record Grant(String grantId, String spaceId, String sessionId, String pageInstanceId, String digest,
      long expiresAtMillis, boolean readOnly, String state, String resourceAccess, String resourceCredential) {
    public Grant {
      for (var id : List.of(grantId,spaceId,sessionId,pageInstanceId)) new Identity(id);
      new PackageDigest(digest);
      if (expiresAtMillis<=0 || !Set.of("ACTIVE","REVOKED","RELEASED").contains(state)
          || !Set.of("READY","CLOSING","EXPIRED","REVOKED","RELEASED").contains(resourceAccess))
        throw new IllegalArgumentException("invalid remote grant");
      if (resourceAccess.equals("READY")) {
        if (!state.equals("ACTIVE") || resourceCredential==null || !resourceCredential.matches("[A-Za-z0-9_-]{43}"))
          throw new IllegalArgumentException("ready grant requires narrow credential");
      } else if (resourceCredential!=null) throw new IllegalArgumentException("inactive credential");
    }
    public PreviewSessionStore.GrantAcceptance acceptance(PreviewSession row) {
      if (!grantId.equals(row.grantId()) || !spaceId.equals(row.spaceId()) || !sessionId.equals(row.sessionId())
          || !pageInstanceId.equals(row.pageInstanceId()) || !digest.equals(row.digest()))
        throw new PreviewException("REMOTE_GRANT_MISMATCH",502);
      return new PreviewSessionStore.GrantAcceptance(grantId,sessionId,pageInstanceId,digest,expiresAtMillis,readOnly);
    }
    @Override public String toString() { return "Grant[grantId="+grantId+",resourceAccess="+resourceAccess+"]"; }
  }
}
