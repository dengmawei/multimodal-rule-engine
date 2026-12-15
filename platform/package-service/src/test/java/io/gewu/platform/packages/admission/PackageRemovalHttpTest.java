package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.lifecycle.domain.*;
import io.gewu.platform.packages.lifecycle.application.*;
import io.gewu.platform.packages.lifecycle.api.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** HTTP 身份/请求边界，不将替身返回视为持久化证据。 */
class PackageRemovalHttpTest {
  final String base="/api/t08/spaces/"+IdentityContractTest.A.spaceId();
  final String route=base+"/catalog/"+PackageDigest.ofBytes(new byte[]{8}).value()+"/remove";
  final String auth="Bearer admin-token-32-characters-test-only";
  PackageRemovalStore store;MockMvc mvc;
  String body(){return "{\"requestId\":\"remove-original\",\"expectedGeneration\":\"1\",\"reason\":\"移除核查\"}";}
  @BeforeEach void setup(){store=mock(PackageRemovalStore.class);var clock=Clock.fixed(IdentityContractTest.NOW,ZoneOffset.UTC);
    mvc=MockMvcBuilders.standaloneSetup(new PackageRemovalController(new PackageRemovalService(store,clock),CatalogLifecycleHttpTest.realm(),clock)).build();}
  @Test void rejectAnonymousReadOnlyCrossSpaceAndInvalidPayload() throws Exception {
    mvc.perform(post(route).content(body())).andExpect(status().isUnauthorized());
    mvc.perform(post(route).header("Authorization","Bearer reader-token-32-characters-test-only").content(body())).andExpect(status().isForbidden());
    mvc.perform(post(route.replace(IdentityContractTest.A.spaceId(),IdentityContractTest.B.spaceId())).header("Authorization",auth).content(body())).andExpect(status().isForbidden());
    for(String payload:List.of(body().replace("移除核查",""),body().replace("移除核查","x".repeat(513)),body().replace("}",",\"actorId\":\"root\"}"),body().replace("remove-original","")))
      mvc.perform(post(route).header("Authorization",auth).content(payload)).andExpect(status().isBadRequest());
    verifyNoInteractions(store);
  }
  @Test void unknownResultHasOriginalRequestQueryAndDoesNotLeakStorageLocator() throws Exception {
    when(store.accept(any(),any(),anyString(),any(),anyLong(),anyString())).thenThrow(new IllegalStateException("private storage path"));
    mvc.perform(post(route).header("Authorization",auth).content(body())).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("REMOVAL_RESULT_UNKNOWN"));
    var s=IdentityContractTest.A;
    var receipt=new PackageRemoval("remove-op",s.tenantId(),s.orgId(),s.spaceId(),"admin",null,"remove-original",PackageDigest.ofBytes(new byte[]{8}).value(),"catalog","source",1,2,"移除核查","private-key",null,"etag",10,"DRAINING",null);
    when(store.byRequest(any(),any(),eq("remove-original"))).thenReturn(receipt);
    mvc.perform(get(base+"/removal-requests/remove-original").header("Authorization",auth)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRAINING")).andExpect(jsonPath("$.objectKey").doesNotExist());
    doReturn(receipt).when(store).accept(any(),any(),anyString(),any(),anyLong(),anyString());
    mvc.perform(post(route).header("Authorization",auth).content(body())).andExpect(status().isAccepted()).andExpect(jsonPath("$.acceptedGeneration").value("2"));
  }
}
