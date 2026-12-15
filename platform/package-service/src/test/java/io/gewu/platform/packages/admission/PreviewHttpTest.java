package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.preview.api.*;
import io.gewu.platform.packages.preview.application.*;
import io.gewu.platform.packages.preview.domain.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** HTTP authorization/transport only; repositories are mocks, not persistence evidence. */
class PreviewHttpTest {
  final Scope scope = IdentityContractTest.A;
  final Clock clock = Clock.fixed(IdentityContractTest.NOW, ZoneOffset.UTC);
  final String user = "Bearer alice-test-token-32-characters-long";
  final String service = "Bearer proxy-test-token-32-characters-long";
  final PreviewCredentials credentials = new PreviewCredentials(new byte[32]);
  final PreviewGrantStore.Open open = new PreviewGrantStore.Open("grant", "request", "session", "page",
      PackageDigest.ofBytes(new byte[]{1}).value(), 9007199254740993L);
  final AuditActor actor = new AuditActor("alice", "proxy");
  final String token = credentials.issue(scope, actor, open);
  PreviewGrantStore store;
  PreviewResourceReader reader;
  MockMvc mvc;
  PreviewGrant row;
  String base() { return "/api/t06/spaces/" + scope.spaceId(); }
  String resource() { return "/plugin/t06/" + scope.spaceId() + "/grant/" + token + "/frontend/index.html"; }

  @BeforeEach void setup() throws Exception {
    store = mock(PreviewGrantStore.class); reader = mock(PreviewResourceReader.class);
    row = new PreviewGrant("grant", scope.tenantId(), scope.orgId(), scope.spaceId(), "alice", "proxy", "request",
        "session", "page", "installation", "source", open.digest(), open.catalogGeneration(), "use",
        PreviewCredentials.hash(token), clock.millis() + 60_000, false, "ACTIVE");
    when(store.locate(scope.spaceId(), "grant")).thenReturn(row);
    when(store.get(scope, "grant")).thenReturn(row);
    when(store.byRequest(scope, actor, "request")).thenReturn(row);
    when(reader.read(eq(scope), eq("grant"), anyString(), eq("frontend/index.html"), anyLong()))
        .thenReturn(new PreviewResourceReader.Resource("<html>preview</html>".getBytes(), PackageDigest.ofBytes("<html>preview</html>".getBytes())));
    mvc = mvc(IdentityContractTest.realm());
  }
  MockMvc mvc(TestIdentityRealm realm) {
    return MockMvcBuilders.standaloneSetup(
        new PreviewController(new PreviewGrantService(store, credentials, clock, Duration.ofMinutes(10)),
            new PreviewAccessService(store, reader, realm, clock), realm, clock),
        new PreviewResourceController(new PreviewAccessService(store, reader, realm, clock),
            new PreviewOrigins("http://manager.test:18080", "http://plugins.test:18081")),
        new PreviewConfigurationController(new PreviewConfigurationService(
            new PreviewGrantService(store, credentials, clock, Duration.ofMinutes(10)), reader, clock),realm,clock)).build();
  }
  String body() {
    return "{\"grantId\":\"grant\",\"requestId\":\"request\",\"sessionId\":\"session\",\"pageInstanceId\":\"page\",\"packageDigest\":\""
        + open.digest() + "\",\"expectedGeneration\":\"9007199254740993\"}";
  }

  String configurationBody() {
    return "{\"requestId\":\"check-1\",\"sessionId\":\"session\",\"pageInstanceId\":\"page\",\"packageDigest\":\""
        +open.digest()+"\",\"editRevision\":\"9007199254740993\",\"contextRevision\":\"0\",\"configJson\":\"{\\\"count\\\":2}\"}";
  }
  @Test void configurationCheckAuthenticatesBindingAndReturnsOnlySchemaEvidence() throws Exception {
    when(reader.validateConfiguration(eq(scope),eq("grant"),eq(PreviewCredentials.hash(token)),eq("{\"count\":2}"),anyLong()))
        .thenReturn(new SchemaConfigurationValidator.Result(SchemaConfigurationValidator.PROFILE,"VALID",List.of()));
    String path="/api/t07/spaces/"+scope.spaceId()+"/previews/grant/configuration-checks";
    mvc.perform(post(path).header("Authorization",user).header("X-Gewu-Service-Authorization",service).contentType("application/json").content(configurationBody()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VALID"))
        .andExpect(jsonPath("$.editRevision").value("9007199254740993"))
        .andExpect(jsonPath("$.configDigest").value(PackageDigest.ofBytes("{\"count\":2}".getBytes(java.nio.charset.StandardCharsets.UTF_8)).value()))
        .andExpect(jsonPath("$.configJson").doesNotExist()).andExpect(jsonPath("$.resourceCredential").doesNotExist());
    mvc.perform(post(path).header("Authorization",user).header("X-Gewu-Service-Authorization",service).contentType("application/json").content(configurationBody().replace("\"page\"","\"old-page\"")))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PREVIEW_BINDING_MISMATCH"));
    mvc.perform(post(path).contentType("application/json").content(configurationBody())).andExpect(status().isUnauthorized());
    mvc.perform(post(path).header("Authorization",user).contentType("application/json").content(configurationBody())).andExpect(status().isForbidden());
    verify(reader,times(1)).validateConfiguration(any(),anyString(),anyString(),anyString(),anyLong());
  }
  @Test void closedOrForeignConfigurationCheckCannotReadAndBudgetFailureIsNotValidity() throws Exception {
    String path="/api/t07/spaces/"+scope.spaceId()+"/previews/grant/configuration-checks";
    when(store.closeRequested(scope,"proxy","grant")).thenReturn(true);
    mvc.perform(post(path).header("Authorization",user).header("X-Gewu-Service-Authorization",service).contentType("application/json").content(configurationBody()))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PREVIEW_NOT_READY"));
    mvc.perform(post(path.replace(scope.spaceId(),"foreign-space")).header("Authorization",user).header("X-Gewu-Service-Authorization",service).contentType("application/json").content(configurationBody()))
        .andExpect(status().isForbidden());
    verify(reader,never()).validateConfiguration(any(),anyString(),anyString(),anyString(),anyLong());
    when(store.closeRequested(scope,"proxy","grant")).thenReturn(false);
    when(reader.validateConfiguration(any(),anyString(),anyString(),anyString(),anyLong()))
        .thenThrow(io.gewu.platform.packages.validation.ValidationFailure.of("CONFIG_EVALUATION_LIMIT",null,"not completed"));
    mvc.perform(post(path).header("Authorization",user).header("X-Gewu-Service-Authorization",service).contentType("application/json").content(configurationBody()))
        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("CONFIG_EVALUATION_LIMIT"));
  }
  @Test void malformedUtf8CannotBeReplacedIntoAnOtherwiseValidConfiguration() throws Exception {
    byte[] body=configurationBody().replace("count","coZnt").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    for(int i=0;i<body.length;i++)if(body[i]=='Z')body[i]=(byte)0xff;
    when(reader.validateConfiguration(any(),anyString(),anyString(),anyString(),anyLong()))
        .thenReturn(new SchemaConfigurationValidator.Result(SchemaConfigurationValidator.PROFILE,"VALID",List.of()));
    mvc.perform(post("/api/t07/spaces/"+scope.spaceId()+"/previews/grant/configuration-checks")
        .header("Authorization",user).header("X-Gewu-Service-Authorization",service).contentType("application/json").content(body))
        .andExpect(status().isBadRequest());
    verify(reader,never()).validateConfiguration(any(),anyString(),anyString(),anyString(),anyLong());
  }

  @Test void exactGenerationAndVerifiedActorReachUseCase() throws Exception {
    when(store.open(eq(scope), eq(actor), eq(open), anyString(), eq(false), anyLong(), anyLong())).thenReturn(row);
    mvc.perform(post(base() + "/previews").header("Authorization", user).header("X-Gewu-Service-Authorization", service)
        .contentType("application/json").content(body())).andExpect(status().isCreated())
        .andExpect(jsonPath("$.grantId").value("grant")).andExpect(jsonPath("$.resourceCredential").value(token))
        .andExpect(header().string("Cache-Control", "no-store"));
    mvc.perform(post(base() + "/previews").header("Authorization", user).header("X-Gewu-Service-Authorization", service)
        .contentType("application/json").content(body().replace("\"grantId\"", "\"actorId\":\"administrator\",\"grantId\"")))
        .andExpect(status().isBadRequest());
    verify(store, times(1)).open(any(), any(), any(), any(), anyBoolean(), anyLong(), anyLong());
  }

  @Test void noAnonymousOrUnaccompaniedUserAdmission() throws Exception {
    mvc.perform(post(base() + "/previews").contentType("application/json").content(body())).andExpect(status().isUnauthorized());
    mvc.perform(post(base() + "/previews").header("Authorization", user).contentType("application/json").content(body()))
        .andExpect(status().isForbidden());
    verify(store, never()).open(any(), any(), any(), any(), anyBoolean(), anyLong(), anyLong());
  }

  @Test void resourceUsesDedicatedOriginAndNarrowCredentialWithoutManagementBearer() throws Exception {
    mvc.perform(get(resource()).header("Host", "plugins.test:18081"))
        .andExpect(status().isOk()).andExpect(content().string("<html>preview</html>"))
        .andExpect(header().string("Referrer-Policy", "no-referrer"))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("frame-ancestors http://manager.test:18080")))
        .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    mvc.perform(get(resource()).header("Host", "manager.test:18080")).andExpect(status().isForbidden());
    mvc.perform(get(resource().replace(token, "A".repeat(43))).header("Host", "plugins.test:18081"))
        .andExpect(status().isForbidden());
    verify(reader, times(1)).read(any(), any(), any(), any(), anyLong());
  }

  @Test void currentRealmRevocationBlocksPreviouslyGrantedResource() throws Exception {
    var restricted = new TestIdentityRealm(List.of(
        new TestIdentityRealm.Account("alice", false, TestIdentityRealm.hash("alice-test-token-32-characters-long"), clock.instant().plusSeconds(3600), Map.of(scope, Set.of(Permission.UPLOAD))),
        new TestIdentityRealm.Account("proxy", true, TestIdentityRealm.hash("proxy-test-token-32-characters-long"), clock.instant().plusSeconds(3600), Map.of(scope, Set.of(Permission.DELEGATE)))));
    mvc(restricted).perform(get(resource()).header("Host", "plugins.test:18081")).andExpect(status().isForbidden());
    verifyNoInteractions(reader);
  }

  @Test void serviceOnlyCloseCannotImpersonateOtherHolderAndNeverReportsPendingAsReleased() throws Exception {
    var revoked = new PreviewGrant(row.grantId(), row.tenantId(), row.orgId(), row.spaceId(), row.actorId(), row.serviceActor(),
        row.requestId(), row.sessionId(), row.pageInstanceId(), row.operationId(), row.sourceOperationId(), row.digest(),
        row.catalogGeneration(), row.materialUseId(), row.tokenHash(), row.expiresAtMillis(), row.readOnly(), "REVOKED");
    when(store.revoke(scope, "grant", actor)).thenReturn(revoked);
    when(store.release(scope, "grant", actor)).thenThrow(new AdmissionException("RESOURCE_READ_ACTIVE", 409));
    mvc.perform(post(base() + "/previews/grant/close").header("X-Gewu-Service-Authorization", service))
        .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("REVOKED"))
        .andExpect(jsonPath("$.resourceReadsPending").value(true));
    mvc.perform(post(base() + "/previews/grant/close").header("X-Gewu-Service-Authorization", user))
        .andExpect(status().isForbidden());
    verify(store, times(1)).revoke(scope, "grant", actor);
  }

  @Test void unavailablePersistenceIsUnknownAndDoesNotExposeCredential() throws Exception {
    when(store.byRequest(scope, actor, "request")).thenThrow(new IllegalStateException("private failure " + token));
    var response = mvc.perform(get(base() + "/preview-requests/request").header("Authorization", user)
        .header("X-Gewu-Service-Authorization", service)).andExpect(status().isServiceUnavailable())
        .andReturn().getResponse();
    assertFalse(response.getContentAsString().contains(token));
  }

  @Test void serviceCloseBeforeAdmissionReturnsOnlyAfterDurableGateAndDoesNotNeedUserCredential() throws Exception {
    when(store.locate(scope.spaceId(), "not-yet-created")).thenThrow(new AdmissionException("PREVIEW_NOT_FOUND", 404));
    mvc.perform(post(base() + "/previews/not-yet-created/close").header("X-Gewu-Service-Authorization", service))
        .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CLOSED_BEFORE_OPEN"));
    verify(store).requestClose(scope, "proxy", "not-yet-created");
  }

  @Test void workbenchAuthorizationUsesVerifiedIdentityAndReturnsNoBearer() throws Exception {
    var response = mvc.perform(post(base() + "/preview-authorizations").header("Authorization", user)
        .header("X-Gewu-Service-Authorization", service)).andExpect(status().isOk())
        .andExpect(jsonPath("$.actorId").value("alice")).andExpect(jsonPath("$.spaceId").value(scope.spaceId()))
        .andExpect(jsonPath("$.readOnly").value(false)).andReturn().getResponse().getContentAsString();
    assertFalse(response.contains(user)); assertFalse(response.contains(service));
    verifyNoInteractions(store);
  }
}
