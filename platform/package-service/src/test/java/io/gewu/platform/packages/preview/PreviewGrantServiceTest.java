package io.gewu.platform.packages.preview;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.preview.application.*;
import io.gewu.platform.packages.preview.domain.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Unit-level authorization/credential contracts; not a substitute for durable integration. */
class PreviewGrantServiceTest {
  final Scope scope = new Scope("tenant", "org");
  final Clock clock = Clock.fixed(Instant.parse("2026-11-26T08:00:00Z"), ZoneOffset.UTC);
  final PreviewGrantStore store = mock(PreviewGrantStore.class);
  final byte[] key = new byte[32];
  final PreviewCredentials credentials = new PreviewCredentials(key);
  final PreviewGrantService service = new PreviewGrantService(store, credentials, clock, Duration.ofMinutes(10));
  final PreviewGrantStore.Open request = new PreviewGrantStore.Open("grant", "request", "session", "page",
      PackageDigest.ofBytes(new byte[]{1}).value(), 1);
  final AuditActor actor = new AuditActor("user", "workbench");

  @Test void credentialsBindExactScopeHolderAndRequestAndAreNotPrinted() {
    String token = credentials.issue(scope, actor, request);
    assertEquals(token, credentials.issue(scope, actor, request));
    assertNotEquals(token, credentials.issue(new Scope("tenant", "other"), actor, request));
    assertNotEquals(token, credentials.issue(scope, new AuditActor("other", "workbench"), request));
    assertNotEquals(token, credentials.issue(scope, actor, new PreviewGrantStore.Open("grant", "request",
        "session", "other-page", request.digest(), 1)));
    assertThrows(IllegalArgumentException.class, () -> new PreviewCredentials(new byte[16]));
    assertThrows(AdmissionException.class, () -> PreviewCredentials.hash("malformed"));
    var row = row(PreviewCredentials.hash(token), true);
    when(store.byRequest(scope, actor, "request")).thenReturn(row);
    var receipt = service.query(auth(Set.of(Permission.READ)), scope.spaceId(), "request");
    assertEquals(token, receipt.resourceCredential());
    assertFalse(receipt.toString().contains(token));
  }

  @Test void verifiedReadOnlyIdentityCreatesBoundedGrantWithoutPersistingBearer() {
    when(store.open(eq(scope), eq(actor), eq(request), anyString(), eq(true), anyLong(), anyLong()))
        .thenAnswer(call -> row(call.getArgument(3), true));
    var result = service.open(auth(Set.of(Permission.READ)), scope.spaceId(), request);
    assertTrue(result.readOnly());
    // User expiry is sooner than configured TTL and service expiry.
    verify(store).open(scope, actor, request, PreviewCredentials.hash(result.resourceCredential()), true,
        clock.millis() + 60_000, clock.millis());
  }

  @Test void graphWriterCanConfigureWithoutPackageAdministrationButCannotUpgradeOldReadOnlyGrant() {
    var writer = auth(Set.of(Permission.READ, Permission.GRAPH_WRITE));
    assertFalse(service.authorize(writer, scope.spaceId()).readOnly());
    reject("FORBIDDEN", () -> writer.require(scope.spaceId(), Permission.UPLOAD, clock.instant()));
    reject("FORBIDDEN", () -> writer.require(scope.spaceId(), Permission.MANAGE, clock.instant()));

    when(store.open(eq(scope), eq(actor), eq(request), anyString(), eq(false), anyLong(), anyLong()))
        .thenAnswer(call -> row(call.getArgument(3), false));
    var receipt = service.open(writer, scope.spaceId(), request);
    assertFalse(receipt.readOnly());
    when(store.byRequest(scope, actor, "request"))
        .thenReturn(row(PreviewCredentials.hash(receipt.resourceCredential()), true));
    assertTrue(service.query(writer, scope.spaceId(), "request").readOnly());
  }

  @Test void missingServiceExpiredIdentityAndCrossSpaceDoNotWrite() {
    var auth = auth(Set.of(Permission.READ));
    reject("PREVIEW_SERVICE_REQUIRED", () -> service.open(new TestIdentityRealm.Authentication(auth.user(), null), scope.spaceId(), request));
    reject("FORBIDDEN", () -> service.open(auth(Set.of(Permission.UPLOAD)), scope.spaceId(), request));
    reject("FORBIDDEN", () -> service.open(auth, new Scope("tenant", "other").spaceId(), request));
    var expired = new TestIdentityRealm.Account("user", false, TestIdentityRealm.hash("test-user"), clock.instant(), auth.user().grants());
    reject("IDENTITY_EXPIRED", () -> service.open(new TestIdentityRealm.Authentication(expired, auth.service()), scope.spaceId(), request));
    verifyNoInteractions(store);
  }

  @Test void changedKeyDoesNotSilentlyReplaceOriginalCredentialOrRenewGrant() {
    var token = credentials.issue(scope, actor, request);
    when(store.byRequest(scope, actor, "request")).thenReturn(row(PreviewCredentials.hash(token), false));
    byte[] another = new byte[32]; another[0] = 1;
    var changed = new PreviewGrantService(store, new PreviewCredentials(another), clock, Duration.ofMinutes(10));
    reject("PREVIEW_KEY_MISMATCH", () -> changed.query(auth(Set.of(Permission.READ)), scope.spaceId(), "request"));
    var readonly = service.query(auth(Set.of(Permission.READ)), scope.spaceId(), "request");
    assertTrue(readonly.readOnly());
    verify(store, never()).open(any(), any(), any(), any(), anyBoolean(), anyLong(), anyLong());
  }

  @Test void expiredOrReleasedGrantDoesNotReturnResourceCredential() {
    String hash = PreviewCredentials.hash(credentials.issue(scope, actor, request));
    var row = row(hash, false);
    when(store.byRequest(scope, actor, "request")).thenReturn(row);
    var future = new PreviewGrantService(store, credentials, Clock.offset(clock, Duration.ofMinutes(5)), Duration.ofMinutes(10));
    var futureAuth = new TestIdentityRealm.Authentication(
        new TestIdentityRealm.Account("user", false, TestIdentityRealm.hash("test-user"), clock.instant().plusSeconds(3600), Map.of(scope, Set.of(Permission.READ))),
        new TestIdentityRealm.Account("workbench", true, TestIdentityRealm.hash("test-service"), clock.instant().plusSeconds(3600), Map.of(scope, Set.of(Permission.DELEGATE))));
    assertNull(future.query(futureAuth, scope.spaceId(), "request").resourceCredential());
    when(store.byRequest(scope, actor, "request")).thenReturn(new PreviewGrant(row.grantId(), row.tenantId(), row.orgId(),
        row.spaceId(), row.actorId(), row.serviceActor(), row.requestId(), row.sessionId(), row.pageInstanceId(), row.operationId(),
        row.sourceOperationId(), row.digest(), row.catalogGeneration(), row.materialUseId(), row.tokenHash(), row.expiresAtMillis(), row.readOnly(), "RELEASED"));
    assertNull(service.query(auth(Set.of(Permission.READ)), scope.spaceId(), "request").resourceCredential());
  }

  TestIdentityRealm.Authentication auth(Set<Permission> permissions) {
    return new TestIdentityRealm.Authentication(
        new TestIdentityRealm.Account("user", false, TestIdentityRealm.hash("test-user"), clock.instant().plusSeconds(60), Map.of(scope, permissions)),
        new TestIdentityRealm.Account("workbench", true, TestIdentityRealm.hash("test-service"), clock.instant().plusSeconds(120), Map.of(scope, Set.of(Permission.DELEGATE))));
  }
  PreviewGrant row(String hash, boolean readOnly) {
    return new PreviewGrant("grant", scope.tenantId(), scope.orgId(), scope.spaceId(), "user", "workbench", "request",
        "session", "page", "installation", "source", request.digest(), 1, "use", hash, clock.millis() + 60_000, readOnly, "ACTIVE");
  }
  void reject(String code, org.junit.jupiter.api.function.Executable action) {
    assertEquals(code, assertThrows(AdmissionException.class, action).code());
  }
}
