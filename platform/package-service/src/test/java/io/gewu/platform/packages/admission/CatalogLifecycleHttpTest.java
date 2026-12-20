package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.lifecycle.domain.*;
import io.gewu.platform.packages.installation.domain.VersionDecision;
import io.gewu.platform.packages.lifecycle.application.CatalogLifecycleService;
import io.gewu.platform.packages.lifecycle.api.CatalogLifecycleController;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** HTTP/permission contract only; durable facts are verified by CatalogLifecycleExternalIT. */
class CatalogLifecycleHttpTest {
  final Scope scope=IdentityContractTest.A;
  final PackageDigest digest=PackageDigest.ofBytes(new byte[]{8});
  final String admin="admin-token-32-characters-test-only";
  final String base="/api/t08/spaces/"+scope.spaceId();
  CatalogLifecycleStore store;
  MockMvc mvc;
  static TestIdentityRealm realm() {
    return new TestIdentityRealm(List.of(
        new TestIdentityRealm.Account("admin",false,TestIdentityRealm.hash("admin-token-32-characters-test-only"),IdentityContractTest.NOW.plusSeconds(3600),Map.of(IdentityContractTest.A,Set.of(Permission.MANAGE,Permission.READ))),
        new TestIdentityRealm.Account("reader",false,TestIdentityRealm.hash("reader-token-32-characters-test-only"),IdentityContractTest.NOW.plusSeconds(3600),Map.of(IdentityContractTest.A,Set.of(Permission.READ)))));
  }
  @BeforeEach void prepare() {
    store=mock(CatalogLifecycleStore.class);var clock=Clock.fixed(IdentityContractTest.NOW,ZoneOffset.UTC);
    mvc=MockMvcBuilders.standaloneSetup(new CatalogLifecycleController(new CatalogLifecycleService(store,clock),realm(),clock)).build();
  }
  String body(){return "{\"requestId\":\"disable-request\",\"expectedGeneration\":\"9007199254740993\",\"reason\":\"停用核查\"}";}
  CatalogAction action(){return new CatalogAction("action",scope.tenantId(),scope.orgId(),scope.spaceId(),"admin",null,"disable-request",digest.value(),"catalog","DISABLE",9007199254740993L,9007199254740994L,"停用核查","SUCCEEDED");}
  @Test void disableAndOriginalRequestQueryHaveExactIdentityAndStringGenerations() throws Exception {
    when(store.disable(scope,AuditActor.user("admin"),"disable-request",digest,9007199254740993L,"停用核查")).thenReturn(action());
    mvc.perform(post(base+"/catalog/"+digest.value()+"/disable").header("Authorization","Bearer "+admin).contentType("application/json").content(body()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.operationId").value("action"))
        .andExpect(jsonPath("$.acceptedGeneration").value("9007199254740994")).andExpect(jsonPath("$.status").value("SUCCEEDED"));
    when(store.byRequest(scope,AuditActor.user("admin"),"disable-request")).thenReturn(action());
    mvc.perform(get(base+"/action-requests/disable-request").header("Authorization","Bearer "+admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.packageDigest").value(digest.value()));
  }
  @Test void noAnonymousReadOnlyOrCrossSpaceMutation() throws Exception {
    mvc.perform(post(base+"/catalog/"+digest.value()+"/disable").content(body())).andExpect(status().isUnauthorized());
    mvc.perform(post(base+"/catalog/"+digest.value()+"/disable").header("Authorization","Bearer reader-token-32-characters-test-only").content(body())).andExpect(status().isForbidden());
    mvc.perform(post("/api/t08/spaces/"+IdentityContractTest.B.spaceId()+"/catalog/"+digest.value()+"/disable").header("Authorization","Bearer "+admin).content(body())).andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }
  @Test void listingRequiresScopedManagerAndReturnsExactAttempt() throws Exception {
    var url = base + "/catalog/" + digest.value() + "/versions/LIST";
    mvc.perform(post(url).header("Authorization","Bearer reader-token-32-characters-test-only").content(body()))
        .andExpect(status().isForbidden());
    mvc.perform(post(url).header("Authorization","Bearer " + admin).content(body().replace("停用核查", "")))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(store);

    when(store.decide(eq(scope), eq(AuditActor.user("admin")), eq("disable-request"), eq(digest),
        eq(9007199254740993L), eq(VersionDecision.Action.LIST), eq("停用核查")))
        .thenReturn(new VersionDecision("admin", null, "disable-request", "gewu.set.mean", digest.value(),
            9007199254740993L, "attempt", VersionDecision.Action.LIST, "停用核查"));
    mvc.perform(post(url).header("Authorization", "Bearer " + admin).content(body()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.catalogGeneration").value("9007199254740993"))
        .andExpect(jsonPath("$.actorId").value("admin")).andExpect(jsonPath("$.digest").value(digest.value()))
        .andExpect(jsonPath("$.reason").value("停用核查")).andExpect(jsonPath("$.validationAttemptId").value("attempt"));
  }

  @Test void malformedUnboundedAndAmbiguousRequestNeverReachesStore() throws Exception {
    for(String payload:List.of(body().replace("9007199254740993","01"),body().replace("停用核查",""),body().replace("}",",\"actorId\":\"root\"}"),body().replace("}",",\"requestId\":\"other\"}"),body().replace("停用核查","x".repeat(513))))
      mvc.perform(post(base+"/catalog/"+digest.value()+"/disable").header("Authorization","Bearer "+admin).content(payload)).andExpect(status().isBadRequest());
    mvc.perform(post(base+"/catalog/"+digest.value()+"/disable").header("Authorization","Bearer "+admin).content(new byte[]{(byte)0xc3,0x28})).andExpect(status().isBadRequest());
    mvc.perform(post(base+"/catalog/"+digest.value()+"/disable?actor=admin").header("Authorization","Bearer "+admin).content(body())).andExpect(status().isBadRequest());
    mvc.perform(post(base+"/catalog/"+digest.value()+"/disable").header("Authorization","Bearer "+admin).content(" ".repeat(65537))).andExpect(status().isPayloadTooLarge());
    verifyNoInteractions(store);
  }
  @Test void uncertainCommitStaysUnknownAndCanBeQueriedByOriginalRequest() throws Exception {
    when(store.disable(any(),any(),anyString(),any(),anyLong(),anyString())).thenThrow(new IllegalStateException("private storage error"));
    mvc.perform(post(base+"/catalog/"+digest.value()+"/disable").header("Authorization","Bearer "+admin).content(body()))
        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("CATALOG_ACTION_RESULT_UNKNOWN"));
    when(store.byRequest(scope,AuditActor.user("admin"),"disable-request")).thenReturn(action());
    mvc.perform(get(base+"/action-requests/disable-request").header("Authorization","Bearer "+admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.operationId").value("action"));
  }
}
