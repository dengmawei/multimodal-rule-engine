package io.gewu.platform.workbench.preview;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.workbench.preview.api.*;
import io.gewu.platform.workbench.preview.application.*;
import io.gewu.platform.workbench.preview.domain.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PreviewSessionHttpTest {
  final PreviewSessionService service=mock(PreviewSessionService.class);
  final WorkbenchPreviewOrigins origins=new WorkbenchPreviewOrigins("http://localhost:8100","http://localhost:8101");
  final String bearer="Bearer "+"U".repeat(40);
  final String digest=PackageDigest.ofBytes(new byte[]{3}).value();
  final PreviewSession row=new PreviewSession("session","tenant","org","space","actor","delegate","request","grant","page","node",digest,
      9007199254740993L,2000000000000L,false,"ACTIVE",9007199254740994L,null,null);
  final PackagePreviewClient.Grant grant=new PackagePreviewClient.Grant("grant","space","session","page",digest,2000000000000L,true,"ACTIVE","READY","K".repeat(43));
  org.springframework.test.web.servlet.MockMvc mvc() { return MockMvcBuilders.standaloneSetup(new PreviewSessionController(service,origins)).build(); }

  @Test void configurationEndpointUsesBearerAndExactBindingWithoutGraphSave() throws Exception {
    var check=new PreviewConfigCheck("check","page","node",digest,"1","0","{\"factor\":\"0.01\"}");
    when(service.validateConfiguration(bearer,"space","session",check)).thenReturn(java.util.Map.of("status","VALID","nodeId","node"));
    String body="{\"requestId\":\"check\",\"pageInstanceId\":\"page\",\"nodeId\":\"node\",\"packageDigest\":\""+digest+"\",\"editRevision\":\"1\",\"contextRevision\":\"0\",\"configJson\":\"{\\\"factor\\\":\\\"0.01\\\"}\"}";
    var mvc=mvc();String path="/api/workbench/spaces/space/preview-sessions/session/configuration-checks";
    mvc.perform(post(path).header("Authorization",bearer).contentType("application/json").content(body)).andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VALID")).andExpect(jsonPath("$.persistedGraphRevision").doesNotExist());
    mvc.perform(post(path).header("Authorization",bearer).contentType("application/json").content(body.replace("\"requestId\"","\"actorId\":\"admin\",\"requestId\""))).andExpect(status().isBadRequest());
    mvc.perform(post(path).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
    verify(service,times(1)).validateConfiguration(any(),any(),any(),any());
  }
  @Test void malformedUtf8ConfigurationIsRejectedBeforeServiceInvocation() throws Exception {
    String body="{\"requestId\":\"check\",\"pageInstanceId\":\"page\",\"nodeId\":\"node\",\"packageDigest\":\""+digest+"\",\"editRevision\":\"1\",\"contextRevision\":\"0\",\"configJson\":\"{\\\"Z\\\":true}\"}";
    byte[] bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);for(int i=0;i<bytes.length;i++)if(bytes[i]=='Z')bytes[i]=(byte)0xff;
    mvc().perform(post("/api/workbench/spaces/space/preview-sessions/session/configuration-checks").header("Authorization",bearer)
        .contentType("application/json").content(bytes)).andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }

  @Test void exposesOnlyPreviewWireTypesAndUsesCurrentReadOnlyProjection() throws Exception {
    when(service.get(bearer,"space","session")).thenReturn(new PreviewSessionService.View(row,grant,null));
    var response=mvc().perform(get("/api/workbench/spaces/space/preview-sessions/session").header("Authorization",bearer))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
        .andExpect(jsonPath("$.catalogGeneration").value("9007199254740993"))
        .andExpect(jsonPath("$.sessionRevision").value("9007199254740994"))
        .andExpect(jsonPath("$.readOnly").value(true))
        .andExpect(jsonPath("$.contextKind").value("PACKAGE_PREVIEW"))
        .andExpect(jsonPath("$.persistedGraphRevision").isEmpty())
        .andExpect(jsonPath("$.resourceBase").value("http://localhost:8101/plugin/t06/space/grant/"+"K".repeat(43)+"/"))
        .andReturn().getResponse().getContentAsString();
    assertFalse(response.contains("serviceActor")); assertFalse(response.contains(bearer));
    assertFalse(PreviewSessionResponse.from(new PreviewSessionService.View(row,grant,null),origins).toString().contains("K".repeat(43)));
  }
  @Test void pendingIsQueryableButNeverReceivesResourceCredential() throws Exception {
    when(service.create(bearer,"space","request",digest,1)).thenReturn(new PreviewSessionService.View(row,null,"PACKAGE_RESULT_UNKNOWN"));
    mvc().perform(post("/api/workbench/spaces/space/preview-sessions").header("Authorization",bearer)
        .contentType("application/json").content("{\"requestId\":\"request\",\"packageDigest\":\""+digest+"\",\"expectedGeneration\":\"1\"}"))
        .andExpect(status().isAccepted()).andExpect(jsonPath("$.resourceAccess").value("UNKNOWN"))
        .andExpect(jsonPath("$.resourceBase").isEmpty()).andExpect(jsonPath("$.readOnly").value(true));
  }
  @Test void rejectsCallerIdentityExtraFieldsLargeBodiesAndUnauthenticatedRequests() throws Exception {
    var mvc=mvc(); String path="/api/workbench/spaces/space/preview-sessions";
    mvc.perform(post(path).content("{}")).andExpect(status().isUnauthorized());
    mvc.perform(post(path).header("Authorization",bearer).contentType("application/json")
        .content("{\"requestId\":\"request\",\"packageDigest\":\""+digest+"\",\"expectedGeneration\":\"1\",\"actorId\":\"admin\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(post(path).header("Authorization",bearer).content("x".repeat(65537))).andExpect(status().isPayloadTooLarge());
    mvc.perform(get(path+"/session?credential=unsafe").header("Authorization",bearer)).andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }
  @Test void closeReturnsAcceptedAndDoesNotClaimRemoteRelease() throws Exception {
    var closing=new PreviewSession(row.sessionId(),row.tenantId(),row.orgId(),row.spaceId(),row.actorId(),row.serviceActor(),row.requestId(),
        row.grantId(),row.pageInstanceId(),row.nodeId(),row.digest(),row.catalogGeneration(),row.deadlineMillis(),true,"CLOSING",2,"USER_CLOSED",null);
    when(service.close(bearer,"space","session")).thenReturn(new PreviewSessionService.View(closing,null,null));
    mvc().perform(post("/api/workbench/spaces/space/preview-sessions/session/close").header("Authorization",bearer))
        .andExpect(status().isAccepted()).andExpect(jsonPath("$.phase").value("CLOSING"))
        .andExpect(jsonPath("$.resourceBase").isEmpty());
  }
  @Test void preservesKnownRejectionAndSanitizesUnknownErrors() throws Exception {
    when(service.get(bearer,"space","session")).thenThrow(new PreviewException("SESSION_NOT_FOUND",404));
    var mvc=mvc(); mvc.perform(get("/api/workbench/spaces/space/preview-sessions/session").header("Authorization",bearer))
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SESSION_NOT_FOUND"));
    doThrow(new IllegalStateException("secret-connection-string")).when(service).get(bearer,"space","session");
    String body=mvc.perform(get("/api/workbench/spaces/space/preview-sessions/session").header("Authorization",bearer))
        .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
    assertFalse(body.contains("secret-connection-string"));
  }
  @Test void originsMustBeDistinctExactOrigins() {
    for(String invalid : new String[]{"http://localhost:8100","http://localhost:8101/path","http://u:p@localhost:8101","http://localhost:8101?x=y"})
      assertThrows(IllegalArgumentException.class,()->new WorkbenchPreviewOrigins("http://localhost:8100",invalid));
  }
}
