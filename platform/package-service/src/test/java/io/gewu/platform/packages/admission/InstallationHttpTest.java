package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.packages.installation.api.InstallationController;
import io.gewu.platform.packages.installation.application.InstallationService;
import io.gewu.platform.packages.installation.domain.*;
import java.time.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** HTTP authorization/transport tests only. Repository mocks are not persistence evidence. */
class InstallationHttpTest {
  InstallationStore store;
  MockMvc mvc;
  final PackageDigest digest = PackageDigest.ofBytes(new byte[] {1});
  final ValidationBinding binding = new ValidationBinding(digest, digest, digest);
  final String base = "/api/t05/spaces/" + IdentityContractTest.A.spaceId();
  final String token = "Bearer alice-test-token-32-characters-long";
  final TransportJsonCodec codec = new TransportJsonCodec();

  @BeforeEach
  void setup() {
    store = mock(InstallationStore.class);
    var clock = Clock.fixed(IdentityContractTest.NOW, ZoneOffset.UTC);
    mvc =
        MockMvcBuilders.standaloneSetup(
                new InstallationController(
                    new InstallationService(store, binding, (s, d) -> true, clock),
                    IdentityContractTest.realm(),
                    clock))
            .build();
  }

  String request() {
    return "{\"requestId\":\"request\",\"sourceOperationId\":\"source\",\"packageDigest\":\""
        + digest.value()
        + "\"}";
  }

  Installation uploaded() {
    var scope = IdentityContractTest.A;
    return new Installation(
        "installation",
        "source",
        "upload",
        scope.tenantId(),
        scope.orgId(),
        scope.spaceId(),
        "alice",
        digest.value(),
        PackageState.UPLOADED,
        null,
        null,
        digest.value(),
        digest.value(),
        digest.value(),
        "material-use",
        null,
        0,
        0,
        null,
        null,
        null);
  }

  @Test
  void catalogProjectionKeepsExactRevisionAndStoredCorruptionIsNotAClientInputError()
      throws Exception {
    var scope = IdentityContractTest.A;
    String manifest =
        new io.gewu.platform.json.ManifestJsonCodec()
            .write(io.gewu.platform.packages.validation.T05PackageFixture.manifest("catalog-test"));
    when(store.catalogEntries(scope, null, 2))
        .thenReturn(
            java.util.List.of(
                new InstallationStore.CatalogRow(
                    "first", digest.value(), PackageState.AVAILABLE, 9007199254740993L, manifest),
                new InstallationStore.CatalogRow(
                    "second", digest.value(), PackageState.DISABLED, 2, manifest)));
    mvc.perform(get(base + "/catalog").header("Authorization", token).param("limit", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.nextAfter").value("first"))
        .andExpect(jsonPath("$.items[0].catalogGeneration").value("9007199254740993"))
        .andExpect(jsonPath("$.items[0].manifestJson").doesNotExist());
    when(store.catalogEntries(scope, null, 2))
        .thenReturn(
            java.util.List.of(
                new InstallationStore.CatalogRow(
                    "first",
                    digest.value(),
                    PackageState.AVAILABLE,
                    1,
                    "invalid stored material")));
    mvc.perform(get(base + "/catalog").header("Authorization", token).param("limit", "1"))
        .andExpect(status().isServiceUnavailable());
  }

  @Test
  void directoryAndHistoricalQueriesRequireIdentityAndBoundedUnambiguousParameters()
      throws Exception {
    for (String path :
        java.util.List.of(
            "/catalog",
            "/catalog/" + digest.value() + "/descriptor",
            "/installations/installation/attempts",
            "/installations/installation/attempts/old/report")) {
      mvc.perform(get(base + path)).andExpect(status().isUnauthorized());
    }
    for (String path : java.util.List.of("/catalog", "/installations/installation/attempts")) {
      mvc.perform(get(base + path).header("Authorization", token).param("limit", "0"))
          .andExpect(status().isBadRequest());
      mvc.perform(get(base + path).header("Authorization", token).param("limit", "51"))
          .andExpect(status().isBadRequest());
      mvc.perform(get(base + path).header("Authorization", token).param("limit", "01"))
          .andExpect(status().isBadRequest());
      mvc.perform(get(base + path).header("Authorization", token).param("after", "../private"))
          .andExpect(status().isBadRequest());
      mvc.perform(get(base + path).header("Authorization", token).param("limit", "1", "2"))
          .andExpect(status().isBadRequest());
      mvc.perform(get(base + path).header("Authorization", token).param("includePrivate", "true"))
          .andExpect(status().isBadRequest());
    }
    verifyNoInteractions(store);
  }

  @Test
  void rejectsMissingIdentityReadOnlyCrossSpaceAndSpoofedBodyBeforeWriting() throws Exception {
    mvc.perform(post(base + "/installations").content(request()))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post(base + "/installations")
                .header("Authorization", "Bearer reader-test-token-32-characters-long")
                .content(request()))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/t05/spaces/" + IdentityContractTest.B.spaceId() + "/installations")
                .header("Authorization", token)
                .content(request()))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(base + "/installations")
                .header("Authorization", token)
                .content(request().replace("}", ",\"actorId\":\"admin\"}")))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(store);
  }

  @Test
  void acceptanceUsesVerifiedActorAndFrozenBindingAndDoesNotClaimInstallationComplete()
      throws Exception {
    when(store.accept(any(), any(), any(), any(), any(), any())).thenReturn(uploaded());
    var response =
        mvc.perform(post(base + "/installations").header("Authorization", token).content(request()))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var snapshot = codec.read(response, OperationSnapshot.class);
    assertEquals(OperationStatus.ACCEPTED, snapshot.status());
    assertEquals(PackageState.UPLOADED, snapshot.packageState());
    verify(store)
        .accept(
            eq(IdentityContractTest.A),
            argThat(a -> a.actorId().equals("alice") && a.serviceActor() == null),
            eq("request"),
            eq("source"),
            eq(digest),
            eq(binding));
  }

  @Test
  void requestQuerySurvivesUnknownWriteOutcomeAndNeverExposesDatabaseDetails() throws Exception {
    when(store.accept(any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("private-jdbc-secret"));
    var response =
        mvc.perform(post(base + "/installations").header("Authorization", token).content(request()))
            .andExpect(status().isServiceUnavailable())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertFalse(response.contains("private-jdbc-secret"));
    when(store.byRequest(IdentityContractTest.A, "alice", "request")).thenReturn(uploaded());
    mvc.perform(get(base + "/requests/request").header("Authorization", token))
        .andExpect(status().isOk());
  }

  @Test
  void cancelRequiresManage() throws Exception {
    mvc.perform(
            post(base + "/installations/installation/cancel")
                .header("Authorization", token)
                .content(
                    "{\"requestId\":\"cancel\",\"expectedGeneration\":\"0\",\"reason\":\"stop\"}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }

  void administrator() {
    var clock = Clock.fixed(IdentityContractTest.NOW, ZoneOffset.UTC);
    var realm =
        new io.gewu.platform.packages.admission.security.TestIdentityRealm(
            java.util.List.of(
                new io.gewu.platform.packages.admission.security.TestIdentityRealm.Account(
                    "alice",
                    false,
                    io.gewu.platform.packages.admission.security.TestIdentityRealm.hash(
                        token.substring(7)),
                    IdentityContractTest.NOW.plusSeconds(3600),
                    java.util.Map.of(
                        IdentityContractTest.A,
                        java.util.Set.of(
                            io.gewu.platform.packages.admission.security.Permission.MANAGE,
                            io.gewu.platform.packages.admission.security.Permission.READ)))));
    mvc =
        MockMvcBuilders.standaloneSetup(
                new InstallationController(
                    new InstallationService(store, binding, (s, d) -> true, clock), realm, clock))
            .build();
  }

  @Test
  void cancelReceiptIsNotTerminationAndLateReplayDoesNotSelectANewCycle() throws Exception {
    administrator();
    var receipt =
        new CancellationReceipt("installation", "old-material-use", "alice", "cancel", 0, "stop");
    when(store.cancellation(IdentityContractTest.A, "alice", "cancel")).thenReturn(receipt);
    var response =
        mvc.perform(
                post(base + "/installations/installation/cancel")
                    .header("Authorization", token)
                    .content(
                        "{\"requestId\":\"cancel\",\"expectedGeneration\":\"0\",\"reason\":\"stop\"}"))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertTrue(response.contains("CANCEL_ACCEPTED"));
    assertFalse(response.contains("resourcesReleased"));
    verify(store, never()).get(any(), any());
    verify(store, never()).requestCancel(any(), any(), any(), any(), any(), anyLong(), any());
    mvc.perform(
            post(base + "/installations/installation/cancel")
                .header("Authorization", token)
                .content(
                    "{\"requestId\":\"cancel\",\"expectedGeneration\":\"0\",\"reason\":\"changed\"}"))
        .andExpect(status().isConflict());
  }

  @Test
  void numericMissingNoncanonicalOrOutOfRangeGenerationNeverReachesPersistence() throws Exception {
    administrator();
    for (String value : java.util.List.of("0", "null", "\"00\"", "\"9223372036854775808\"")) {
      mvc.perform(
              post(base + "/installations/installation/cancel")
                  .header("Authorization", token)
                  .content(
                      "{\"requestId\":\"cancel\",\"expectedGeneration\":"
                          + value
                          + ",\"reason\":\"stop\"}"))
          .andExpect(status().isBadRequest());
    }
    verifyNoInteractions(store);
  }

  @Test
  void sameCancelRequestRacingRevalidationReturnsItsOriginalReceipt() throws Exception {
    administrator();
    var original =
        new CancellationReceipt("installation", "previous-cycle-use", "alice", "cancel", 0, "stop");
    when(store.cancellation(IdentityContractTest.A, "alice", "cancel"))
        .thenThrow(new AdmissionException("CANCELLATION_NOT_FOUND", 404))
        .thenReturn(original);
    // Another identical request won, finished, and a new cycle became visible between reads.
    when(store.get(IdentityContractTest.A, "installation")).thenReturn(uploaded());
    when(store.requestCancel(any(), any(), any(), any(), any(), anyLong(), any()))
        .thenThrow(new AdmissionException("REQUEST_CONFLICT", 409));
    var response =
        mvc.perform(
                post(base + "/installations/installation/cancel")
                    .header("Authorization", token)
                    .content(
                        "{\"requestId\":\"cancel\",\"expectedGeneration\":\"0\",\"reason\":\"stop\"}"))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertTrue(response.contains("CANCEL_ACCEPTED"));
    verify(store, times(2)).cancellation(IdentityContractTest.A, "alice", "cancel");
    verify(store, times(1)).requestCancel(any(), any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void revalidationReplayUsesOriginalBindingAndRejectsChangedClientPayload() throws Exception {
    administrator();
    var oldDigest = PackageDigest.ofBytes(new byte[] {99}).value();
    var original = new RevalidationReceipt("installation", "alice", "retry", "old-attempt",
        2, 3, "old-use", oldDigest, oldDigest, oldDigest, "retry environment");
    when(store.revalidation(IdentityContractTest.A, "alice", "retry")).thenReturn(original);
    String body = "{\"requestId\":\"retry\",\"previousAttemptId\":\"old-attempt\","
        + "\"expectedGeneration\":\"2\",\"reason\":\"retry environment\"}";
    mvc.perform(post(base + "/installations/installation/revalidate")
        .header("Authorization", token).content(body)).andExpect(status().isAccepted());
    verify(store, never()).get(any(), any());
    verify(store, never()).revalidate(any(), any(), any(), any(), any(), anyLong(), any(), any());
    mvc.perform(post(base + "/installations/installation/revalidate")
        .header("Authorization", token).content(body.replace("retry environment", "changed")))
        .andExpect(status().isConflict());
  }

  @Test
  void revalidationReplayRaceQueriesOriginalReceiptWithoutRepeatingMutation() throws Exception {
    administrator();
    var oldDigest = PackageDigest.ofBytes(new byte[] {99}).value();
    var original = new RevalidationReceipt("installation", "alice", "retry", "old-attempt",
        2, 3, "old-use", oldDigest, oldDigest, oldDigest, "retry environment");
    when(store.revalidation(IdentityContractTest.A, "alice", "retry"))
        .thenThrow(new AdmissionException("REVALIDATION_NOT_FOUND", 404)).thenReturn(original);
    when(store.get(IdentityContractTest.A, "installation")).thenReturn(uploaded());
    when(store.revalidate(any(), any(), any(), any(), any(), anyLong(), any(), any()))
        .thenThrow(new AdmissionException("REQUEST_CONFLICT", 409));
    mvc.perform(post(base + "/installations/installation/revalidate")
        .header("Authorization", token).content("{\"requestId\":\"retry\","
        + "\"previousAttemptId\":\"old-attempt\",\"expectedGeneration\":\"2\","
        + "\"reason\":\"retry environment\"}")).andExpect(status().isAccepted());
    verify(store, times(2)).revalidation(IdentityContractTest.A, "alice", "retry");
    verify(store, times(1)).revalidate(any(), any(), any(), any(), any(), anyLong(), any(), any());
  }

  @Test
  void resourceProjectionCarriesTheCatalogGenerationItActuallyObserved() throws Exception {
    when(store.get(IdentityContractTest.A, "installation")).thenReturn(uploaded());
    var response =
        mvc.perform(
                get(base + "/installations/installation/resources").header("Authorization", token))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertTrue(response.contains("\"catalogGeneration\":\"0\""));
    assertTrue(response.contains("\"resourcesReleased\":false"));
  }

  @Test
  void untrustedDigestDoesNotCreateAnExecutableResponsibility() {
    var service =
        new InstallationService(
            store, binding, (s, d) -> false, Clock.fixed(IdentityContractTest.NOW, ZoneOffset.UTC));
    var auth = IdentityContractTest.realm().authenticate(token, null, IdentityContractTest.NOW);
    assertEquals(
        "PLUGIN_TRUST_REQUIRED",
        assertThrows(
                AdmissionException.class,
                () ->
                    service.install(
                        auth, IdentityContractTest.A.spaceId(), "request", "source", digest))
            .code());
    verifyNoInteractions(store);
  }
}
