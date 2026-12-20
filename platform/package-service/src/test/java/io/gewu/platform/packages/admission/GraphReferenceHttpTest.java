package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.references.api.GraphReferenceController;
import io.gewu.platform.packages.references.application.GraphReferenceService;
import io.gewu.platform.packages.references.domain.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 真正 HTTP 解析/授权适配，存储用 mock 仅验证调用边界，不充当持久化证据。 */
class GraphReferenceHttpTest {
  final Scope scope = IdentityContractTest.A;
  final Clock clock = Clock.fixed(IdentityContractTest.NOW, ZoneOffset.UTC);
  final String user = "graph-user-token-32-characters-test-only", reader = "graph-reader-token-32-characters-test-only";
  final String service = "graph-service-token-32-characters-test-only";
  final String digest = PackageDigest.ofBytes(new byte[]{25}).value();
  final String base = "/api/packages/spaces/" + scope.spaceId();
  GraphReferenceStore store; MockMvc mvc;
  TestIdentityRealm.Account account(String actor, String token, boolean service, Set<Permission> permissions) {
    return new TestIdentityRealm.Account(actor, service, TestIdentityRealm.hash(token), clock.instant().plusSeconds(600), Map.of(scope, permissions));
  }
  @BeforeEach void setup() {
    store = mock(GraphReferenceStore.class);
    var realm = new TestIdentityRealm(List.of(account("author", user, false, Set.of(Permission.READ, Permission.GRAPH_WRITE)),
        account("reader", reader, false, Set.of(Permission.READ, Permission.MANAGE)),
        account("workbench", service, true, Set.of(Permission.DELEGATE))));
    mvc = MockMvcBuilders.standaloneSetup(new GraphReferenceController(new GraphReferenceService(store, clock), realm, clock)).build();
  }
  GraphReferenceStore.Acquire request() { return new GraphReferenceStore.Acquire("ref-1", "request-1", "graph-1", digest, "gewu.convert", 9007199254740993L); }
  GraphPackageReference row() { return new GraphPackageReference("ref-1", scope.tenantId(), scope.orgId(), scope.spaceId(), "author", "workbench", "request-1", "graph-1", digest, "gewu.convert", 9007199254740993L, "installation", "source", "attempt", "use", "ACTIVE", io.gewu.platform.contracts.PackageReference.Purpose.GRAPH); }
  String body() { return "{\"referenceId\":\"ref-1\",\"requestId\":\"request-1\",\"graphId\":\"graph-1\",\"packageDigest\":\"" + digest + "\",\"operatorType\":\"gewu.convert\",\"expectedGeneration\":\"9007199254740993\"}"; }
  @Test void planRequiresBothDelegationAndAValidationAttempt() throws Exception {
    var path = base + "/plan-references";
    var missing = body().replace("graphId", "planId");
    var valid = missing.replace("}", ",\"validationAttemptId\":\"attempt\"}");
    mvc.perform(post(path).header("Authorization", "Bearer " + user)
        .header("X-Gewu-Service-Authorization", "Bearer " + service).content(missing))
        .andExpect(status().isBadRequest());
    mvc.perform(post(path).header("Authorization", "Bearer " + user).content(valid))
        .andExpect(status().isForbidden());
    verifyNoInteractions(store);

    var plan = new GraphReferenceStore.Acquire("ref-1", "request-1", "graph-1", digest,
        "gewu.convert", 9007199254740993L, "attempt");
    var pinned = new GraphPackageReference("ref-1", scope.tenantId(), scope.orgId(), scope.spaceId(),
        "author", "workbench", "request-1", "graph-1", digest, "gewu.convert", 9007199254740993L,
        "installation", "source", "attempt", "use", "ACTIVE", plan.purpose());
    when(store.acquire(eq(scope), eq(new AuditActor("author", "workbench")), eq(plan), anyLong())).thenReturn(pinned);
    mvc.perform(post(path).header("Authorization", "Bearer " + user)
        .header("X-Gewu-Service-Authorization", "Bearer " + service).content(valid))
        .andExpect(status().isCreated()).andExpect(jsonPath("$.validationAttemptId").value("attempt"));
  }

  @Test void acquireAndQueryExposeExactReferenceNotCurrentCatalogAvailability() throws Exception {
    when(store.acquire(eq(scope), eq(new AuditActor("author", "workbench")), eq(request()), anyLong())).thenReturn(row());
    mvc.perform(post(base + "/graph-references").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service).content(body()))
        .andExpect(status().isCreated()).andExpect(jsonPath("$.referenceId").value("ref-1"))
        .andExpect(jsonPath("$.catalogGeneration").value("9007199254740993"))
        .andExpect(jsonPath("$.validationAttemptId").value("attempt")).andExpect(jsonPath("$.state").value("ACTIVE"));
    when(store.byRequest(scope, new AuditActor("author", "workbench"), "request-1")).thenReturn(row());
    mvc.perform(get(base + "/graph-reference-requests/request-1").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service))
        .andExpect(status().isOk()).andExpect(jsonPath("$.graphId").value("graph-1"));
  }
  @Test void anonymousReaderPackageManagerAndMissingServiceCannotAcquire() throws Exception {
    mvc.perform(post(base + "/graph-references").content(body())).andExpect(status().isUnauthorized());
    mvc.perform(post(base + "/graph-references").header("Authorization", "Bearer " + user).content(body())).andExpect(status().isForbidden());
    mvc.perform(post(base + "/graph-references").header("Authorization", "Bearer " + reader).header("X-Gewu-Service-Authorization", "Bearer " + service).content(body())).andExpect(status().isForbidden());
    mvc.perform(post("/api/packages/spaces/" + IdentityContractTest.B.spaceId() + "/graph-references").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service).content(body())).andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }
  @Test void serviceCanCloseItsOwnResponsibilityWithoutImpersonatingExpiredUser() throws Exception {
    when(store.close(scope, "workbench", "ref-1")).thenReturn(new GraphReferenceStore.CloseReceipt("ref-1", "RELEASED"));
    mvc.perform(post(base + "/graph-references/ref-1/close").header("X-Gewu-Service-Authorization", "Bearer " + service))
        .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("RELEASED"));
    mvc.perform(post(base + "/graph-references/ref-1/close").header("X-Gewu-Service-Authorization", "Bearer " + user)).andExpect(status().isForbidden());
    verify(store, times(1)).close(scope, "workbench", "ref-1");
  }
  @Test void strictBodyAndIdentityDoNotAcceptCallerSuppliedActorOrRoundedRevision() throws Exception {
    for (String input : List.of(body().replace("9007199254740993", "01"), body().replace("}", ",\"actorId\":\"root\"}"),
        body().replace("}", ",\"requestId\":\"different\"}"), body().replace("\"9007199254740993\"", "9007199254740993")))
      mvc.perform(post(base + "/graph-references").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service).content(input)).andExpect(status().isBadRequest());
    mvc.perform(post(base + "/graph-references?actor=admin").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service).content(body())).andExpect(status().isBadRequest());
    mvc.perform(post(base + "/graph-references").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service).content(" ".repeat(65537))).andExpect(status().isPayloadTooLarge());
    verifyNoInteractions(store);
  }
  @Test void storageFailureStaysUnknownAndDoesNotLeakPrivateError() throws Exception {
    when(store.acquire(any(), any(), any(), anyLong())).thenThrow(new IllegalStateException("private-database-host"));
    var response = mvc.perform(post(base + "/graph-references").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service).content(body()))
        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("GRAPH_REFERENCE_RESULT_UNKNOWN")).andReturn();
    assertFalse(response.getResponse().getContentAsString().contains("private-database-host"));
  }
  @Test void authorizationProjectionSeparatesGraphWriteFromPackageManagement() throws Exception {
    mvc.perform(post(base + "/graph-authorizations").header("Authorization", "Bearer " + user).header("X-Gewu-Service-Authorization", "Bearer " + service))
        .andExpect(status().isOk()).andExpect(jsonPath("$.actorId").value("author")).andExpect(jsonPath("$.writable").value(true));
    mvc.perform(post(base + "/graph-authorizations").header("Authorization", "Bearer " + reader).header("X-Gewu-Service-Authorization", "Bearer " + service))
        .andExpect(status().isOk()).andExpect(jsonPath("$.writable").value(false));
    verifyNoInteractions(store);
  }
  @Test void overlongSegmentedTypeIsAControlledBadRequestRatherThanStackOverflow() throws Exception {
    String input = body().replace("gewu.convert", "a.".repeat(15000) + "a");
    mvc.perform(post(base + "/graph-references").header("Authorization", "Bearer " + user)
        .header("X-Gewu-Service-Authorization", "Bearer " + service).content(input))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    verifyNoInteractions(store);
  }
}
