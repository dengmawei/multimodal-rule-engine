package io.gewu.platform.packages.preview.application;

import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.preview.domain.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.*;

/** Resource capabilities and holder-only cleanup never confer general user impersonation. */
public final class PreviewAccessService {
  public record CloseReceipt(String grantId, String state, boolean resourceReadsPending) {}
  private final PreviewGrantStore store;
  private final PreviewResourceReader reader;
  private final TestIdentityRealm identities;
  private final Clock clock;
  public PreviewAccessService(PreviewGrantStore store, PreviewResourceReader reader, TestIdentityRealm identities, Clock clock) {
    this.store = Objects.requireNonNull(store); this.reader = Objects.requireNonNull(reader);
    this.identities = Objects.requireNonNull(identities); this.clock = Objects.requireNonNull(clock);
  }
  public PreviewResourceReader.Resource read(String space, String grantId, String credential, String path) throws IOException {
    String hash = PreviewCredentials.hash(credential);
    var grant = store.locate(space, grantId);
    if (!MessageDigest.isEqual(hash.getBytes(StandardCharsets.US_ASCII), grant.tokenHash().getBytes(StandardCharsets.US_ASCII)))
      throw new AdmissionException("RESOURCE_CREDENTIAL_INVALID", 403);
    Scope scope = identities.requireDelegatedGrant(grant.actorId(), grant.serviceActor(), space, clock.instant());
    if (!scope.equals(grant.scope())) throw AdmissionException.forbidden();
    return reader.read(scope, grantId, hash, path, clock.millis());
  }
  public CloseReceipt close(TestIdentityRealm.Account service, String space, String grantId) {
    if (!service.service() || !clock.instant().isBefore(service.expiresAt()))
      throw AdmissionException.forbidden();
    var scope = service.grants().entrySet().stream()
        .filter(e -> e.getKey().spaceId().equals(space) && e.getValue().contains(Permission.DELEGATE))
        .map(Map.Entry::getKey).findFirst().orElseThrow(AdmissionException::forbidden);
    store.requestClose(scope, service.actorId(), grantId);
    PreviewGrant row;
    try { row = store.locate(space, grantId); }
    catch (AdmissionException absent) {
      if (!absent.code().equals("PREVIEW_NOT_FOUND")) throw absent;
      return new CloseReceipt(grantId, "CLOSED_BEFORE_OPEN", false);
    }
    if (!row.serviceActor().equals(service.actorId()) || !row.scope().equals(scope)) throw AdmissionException.forbidden();
    var actor = new AuditActor(row.actorId(), service.actorId());
    var revoked = store.revoke(row.scope(), grantId, actor);
    reader.recoverClosedReads(row.scope(), grantId);
    try {
      var released = store.release(row.scope(), grantId, actor);
      return new CloseReceipt(grantId, released.state(), false);
    } catch (AdmissionException active) {
      if (!active.code().equals("RESOURCE_READ_ACTIVE")) throw active;
      return new CloseReceipt(grantId, revoked.state(), true);
    }
  }
}
