package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.packages.admission.security.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class IdentityContractTest {
  static final Instant NOW = Instant.parse("2026-11-26T00:00:00Z");
  static final Scope A = new Scope("tenant-a", "org-a"),
      A2 = new Scope("tenant-a", "org-b"),
      B = new Scope("tenant-b", "org-a");

  static TestIdentityRealm realm() {
    return new TestIdentityRealm(
        List.of(
            new TestIdentityRealm.Account(
                "alice",
                false,
                TestIdentityRealm.hash("alice-test-token-32-characters-long"),
                NOW.plusSeconds(3600),
                Map.of(A, Set.of(Permission.UPLOAD, Permission.READ))),
            new TestIdentityRealm.Account(
                "reader",
                false,
                TestIdentityRealm.hash("reader-test-token-32-characters-long"),
                NOW.plusSeconds(3600),
                Map.of(A, Set.of(Permission.READ))),
            new TestIdentityRealm.Account(
                "proxy",
                true,
                TestIdentityRealm.hash("proxy-test-token-32-characters-long"),
                NOW.plusSeconds(3600),
                Map.of(A, Set.of(Permission.DELEGATE)))));
  }

  @Test
  void tenantAndOrganizationBothParticipateInStableSpaceMapping() {
    assertNotEquals(A.spaceId(), A2.spaceId());
    assertNotEquals(A.spaceId(), B.spaceId());
    assertEquals(A.spaceId(), new Scope("tenant-a", "org-a").spaceId());
  }

  @Test
  void realCredentialIsRequiredAndBodyActorIsNotAnAuthority() {
    var r = realm();
    assertThrows(AdmissionException.class, () -> r.authenticate(null, null, NOW));
    assertThrows(AdmissionException.class, () -> r.authenticate("Bearer unknown", null, NOW));
    var auth = r.authenticate("Bearer alice-test-token-32-characters-long", null, NOW);
    assertEquals(A, auth.require(A.spaceId(), Permission.UPLOAD, NOW));
    assertThrows(AdmissionException.class, () -> auth.require(B.spaceId(), Permission.UPLOAD, NOW));
    assertThrows(AdmissionException.class, () -> auth.assertActor("reader"));
  }

  @Test
  void readOnlyExpiryAndServiceDelegationAreCheckedIndependently() {
    var r = realm();
    var read = r.authenticate("Bearer reader-test-token-32-characters-long", null, NOW);
    assertThrows(AdmissionException.class, () -> read.require(A.spaceId(), Permission.UPLOAD, NOW));
    assertThrows(
        AdmissionException.class,
        () ->
            r.authenticate(
                "Bearer alice-test-token-32-characters-long", null, NOW.plusSeconds(4000)));
    var auth =
        r.authenticate(
            "Bearer alice-test-token-32-characters-long",
            "Bearer proxy-test-token-32-characters-long",
            NOW);
    assertEquals("proxy", auth.serviceActor());
    assertEquals(A, auth.require(A.spaceId(), Permission.UPLOAD, NOW));
    assertThrows(
        AdmissionException.class,
        () -> r.authenticate("Bearer proxy-test-token-32-characters-long", null, NOW));
  }
}
