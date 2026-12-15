package io.gewu.platform.packages.preview.application;

import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.preview.domain.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** Management use cases. Identity comes from verified context; no caller-supplied actor or TTL. */
public final class PreviewGrantService {
  public record Receipt(String grantId, String spaceId, String sessionId, String pageInstanceId,
      String packageDigest, String expiresAtMillis, boolean readOnly, String state, String resourceAccess, String resourceCredential) {
    @Override public String toString() { return "PreviewReceipt[grantId=" + grantId + ",state=" + state + "]"; }
  }
  public record Authorization(String spaceId, String tenantId, String orgId, String actorId,
      String serviceActor, String validUntilMillis, boolean readOnly) {}
  private final PreviewGrantStore store;
  private final PreviewCredentials credentials;
  private final Clock clock;
  private final Duration lifetime;
  public PreviewGrantService(PreviewGrantStore store, PreviewCredentials credentials, Clock clock, Duration lifetime) {
    this.store = Objects.requireNonNull(store); this.credentials = Objects.requireNonNull(credentials);
    this.clock = Objects.requireNonNull(clock); this.lifetime = Objects.requireNonNull(lifetime);
    if (lifetime.toMillis() < 1 || lifetime.compareTo(Duration.ofHours(1)) > 0)
      throw new IllegalArgumentException("bounded preview lifetime required");
  }
  public Receipt open(TestIdentityRealm.Authentication auth, String space, PreviewGrantStore.Open request) {
    var scope = scope(auth, space);
    var actor = actor(auth);
    long expires = Math.min(clock.instant().plus(lifetime).toEpochMilli(),
        Math.min(auth.user().expiresAt().toEpochMilli(), auth.service().expiresAt().toEpochMilli()));
    var token = credentials.issue(scope, actor, request);
    return receipt(store.open(scope, actor, request, PreviewCredentials.hash(token), readOnly(auth, scope), expires, clock.millis()), auth);
  }
  /** Verified isolated-test identity projection; no user credential is returned or persisted. */
  public Authorization authorize(TestIdentityRealm.Authentication auth, String space) {
    var scope = scope(auth, space);
    return new Authorization(scope.spaceId(), scope.tenantId(), scope.orgId(), auth.actorId(), auth.serviceActor(),
        Long.toString(Math.min(auth.user().expiresAt().toEpochMilli(), auth.service().expiresAt().toEpochMilli())), readOnly(auth, scope));
  }
  public Receipt query(TestIdentityRealm.Authentication auth, String space, String requestId) {
    var row = store.byRequest(scope(auth, space), actor(auth), requestId);
    if (row == null) throw new AdmissionException("PREVIEW_NOT_FOUND", 404);
    return receipt(row, auth);
  }
  public Receipt queryGrant(TestIdentityRealm.Authentication auth, String space, String grantId) {
    return receipt(store.get(scope(auth, space), grantId), auth);
  }
  public Receipt revoke(TestIdentityRealm.Authentication auth, String space, String grantId) {
    return receipt(store.revoke(scope(auth, space), grantId, actor(auth)), auth);
  }
  public Receipt release(TestIdentityRealm.Authentication auth, String space, String grantId) {
    return receipt(store.release(scope(auth, space), grantId, actor(auth)), auth);
  }
  private Scope scope(TestIdentityRealm.Authentication auth, String space) {
    if (auth == null || auth.service() == null || !auth.service().service() || auth.user().service())
      throw new AdmissionException("PREVIEW_SERVICE_REQUIRED", 403);
    return auth.require(space, Permission.READ, clock.instant());
  }
  private static AuditActor actor(TestIdentityRealm.Authentication auth) { return new AuditActor(auth.actorId(), auth.serviceActor()); }
  private static boolean readOnly(TestIdentityRealm.Authentication auth, Scope scope) {
    var permissions = auth.user().grants().getOrDefault(scope, Set.of());
    // 图编辑者需要修改内存中的节点参数。包安装、管理和图保存各自独立鉴权。
    return !permissions.contains(Permission.GRAPH_WRITE)
        && !permissions.contains(Permission.UPLOAD) && !permissions.contains(Permission.MANAGE);
  }
  private Receipt receipt(PreviewGrant row, TestIdentityRealm.Authentication auth) {
    if (!row.actorId().equals(auth.actorId()) || !row.serviceActor().equals(auth.serviceActor()))
      throw new AdmissionException("PREVIEW_HOLDER_MISMATCH", 403);
    String token = null;
    String resourceAccess = row.state();
    if (row.state().equals("ACTIVE")) {
      resourceAccess = store.closeRequested(row.scope(), row.serviceActor(), row.grantId()) ? "CLOSING"
          : clock.millis() >= row.expiresAtMillis() ? "EXPIRED" : "READY";
    }
    if (resourceAccess.equals("READY")) {
      token = credentials.issue(row.scope(), actor(auth), new PreviewGrantStore.Open(row.grantId(), row.requestId(),
          row.sessionId(), row.pageInstanceId(), row.digest(), row.catalogGeneration()));
      if (!MessageDigest.isEqual(PreviewCredentials.hash(token).getBytes(StandardCharsets.US_ASCII),
          row.tokenHash().getBytes(StandardCharsets.US_ASCII)))
        throw new AdmissionException("PREVIEW_KEY_MISMATCH", 409);
    }
    return new Receipt(row.grantId(), row.spaceId(), row.sessionId(), row.pageInstanceId(), row.digest(),
        Long.toString(row.expiresAtMillis()), row.readOnly() || readOnly(auth, row.scope()), row.state(), resourceAccess, token);
  }
}
