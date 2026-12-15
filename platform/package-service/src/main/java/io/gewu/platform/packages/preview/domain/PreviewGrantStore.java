package io.gewu.platform.packages.preview.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.List;

/** Internal authority; callers must authenticate before entering this boundary. */
public interface PreviewGrantStore {
  record Open(String grantId, String requestId, String sessionId, String pageInstanceId,
      String digest, long catalogGeneration) {
    public Open {
      for (String id : List.of(grantId, requestId, sessionId, pageInstanceId)) new Identity(id);
      new PackageDigest(digest);
      if (catalogGeneration < 0) throw new IllegalArgumentException("negative generation");
    }
  }
  PreviewGrant open(Scope scope, AuditActor actor, Open request, String tokenHash,
      boolean readOnly, long expiresAtMillis, long nowMillis);
  PreviewGrant get(Scope scope, String grantId);
  /** Internal resource locator only; does not authorize access or expose a public query. */
  PreviewGrant locate(String spaceId, String grantId);
  /** Stable service/grant-scoped close intention also fences an open that has not arrived yet. */
  void requestClose(Scope scope, String serviceActor, String grantId);
  boolean closeRequested(Scope scope, String serviceActor, String grantId);
  PreviewGrant byRequest(Scope scope, AuditActor actor, String requestId);
  PreviewGrant revoke(Scope scope, String grantId, AuditActor actor);
  PreviewGrant release(Scope scope, String grantId, AuditActor actor);
  PreviewRead beginRead(Scope scope, String grantId, String readId, String tokenHash,
      PreviewRead.Owner owner, long nowMillis);
  PreviewRead read(Scope scope, String grantId, String readId);
  List<PreviewRead> pendingReads(Scope scope, String grantId, String hostFingerprint, int limit);
  PreviewRead endRead(Scope scope, String grantId, String readId, PreviewRead.Owner owner);
}
