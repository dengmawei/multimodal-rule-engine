package io.gewu.platform.packages.admission;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.references.api.RunReferenceController;
import io.gewu.platform.packages.references.application.RunReferenceService;
import io.gewu.platform.packages.references.domain.RunReferenceStore;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RunReferenceAuthorizationTest {
  private static final Scope FIRST_SPACE=IdentityContractTest.A;
  private static final Scope SECOND_SPACE=IdentityContractTest.B;
  private static final Clock CLOCK=Clock.fixed(IdentityContractTest.NOW,ZoneOffset.UTC);
  private static final String FIRST_OPERATOR="fixture-first-runtime-operator-token";
  private static final String SECOND_OPERATOR="fixture-second-runtime-operator-token";
  private static final String READER="fixture-runtime-read-only-user-token";
  private static final String OBSERVER="fixture-runtime-observer-user-token";
  private static final String RESULT_READER="fixture-runtime-sample-result-reader-token";
  private static final String CONTROLLER="fixture-runtime-controller-service-token";
  private static final String DELEGATE_ONLY="fixture-runtime-delegate-only-token";
  private static final Set<Permission> OPERATE=Set.of(Permission.READ,Permission.RUN_START);
  private static final Set<Permission> CONTROL=Set.of(Permission.DELEGATE,Permission.RUN_CONTROL);

  private final RunReferenceStore store=mock(RunReferenceStore.class);
  private final MockMvc mvc=controller();

  @Test
  void authorizationUsesTheRequestedSpaceAndTheVerifiedPrincipalAndDelegation() throws Exception {
    mvc.perform(request(FIRST_SPACE,FIRST_OPERATOR,CONTROLLER))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control","no-store"))
        .andExpect(jsonPath("$.tenantId").value(FIRST_SPACE.tenantId()))
        .andExpect(jsonPath("$.orgId").value(FIRST_SPACE.orgId()))
        .andExpect(jsonPath("$.spaceId").value(FIRST_SPACE.spaceId()))
        .andExpect(jsonPath("$.actorId").value("operator-a"))
        .andExpect(jsonPath("$.serviceActor").value("control-service"))
        .andExpect(jsonPath("$.validUntilMillis").value(Long.toString(CLOCK.instant().plusSeconds(60).toEpochMilli())));
    mvc.perform(request(SECOND_SPACE,SECOND_OPERATOR,CONTROLLER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tenantId").value(SECOND_SPACE.tenantId()))
        .andExpect(jsonPath("$.spaceId").value(SECOND_SPACE.spaceId()))
        .andExpect(jsonPath("$.actorId").value("operator-b"));
    verifyNoInteractions(store);
  }

  @Test
  void readOnlyCrossSpaceOrDelegationAloneCannotAuthorizeRuntimeActions() throws Exception {
    // 控制服务在两个空间均可委托，仍须逐空间核验用户权限。
    mvc.perform(request(SECOND_SPACE,FIRST_OPERATOR,CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(request(FIRST_SPACE,SECOND_OPERATOR,CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(request(FIRST_SPACE,READER,CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(request(FIRST_SPACE,FIRST_OPERATOR,DELEGATE_ONLY)).andExpect(status().isForbidden());
    mvc.perform(request(FIRST_SPACE,FIRST_OPERATOR,SECOND_OPERATOR)).andExpect(status().isForbidden());
    mvc.perform(post(path(FIRST_SPACE)).header("Authorization","Bearer "+FIRST_OPERATOR))
        .andExpect(status().isForbidden());
    mvc.perform(post(path(FIRST_SPACE)).header("X-Gewu-Service-Authorization","Bearer "+CONTROLLER))
        .andExpect(status().isUnauthorized());
    verifyNoInteractions(store);
  }

  @Test
  void observationGrantAllowsOnlyExplicitDelegatedRunMetadataAccess() throws Exception {
    mvc.perform(observe(FIRST_SPACE,OBSERVER,CONTROLLER)).andExpect(status().isOk())
        .andExpect(jsonPath("$.actorId").value("observer"))
        .andExpect(jsonPath("$.spaceId").value(FIRST_SPACE.spaceId()));
    mvc.perform(observe(SECOND_SPACE,OBSERVER,CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(observe(FIRST_SPACE,READER,CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(observe(FIRST_SPACE,FIRST_OPERATOR,CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(observe(FIRST_SPACE,OBSERVER,DELEGATE_ONLY)).andExpect(status().isForbidden());
    mvc.perform(request(FIRST_SPACE,OBSERVER,CONTROLLER)).andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }

  @Test
  void sampleResultGrantIsIndependentOfRunObservationAndControl() throws Exception {
    mvc.perform(sampleResults(FIRST_SPACE,RESULT_READER)).andExpect(status().isOk())
        .andExpect(jsonPath("$.actorId").value("result-reader"))
        .andExpect(jsonPath("$.spaceId").value(FIRST_SPACE.spaceId()));
    mvc.perform(sampleResults(SECOND_SPACE,RESULT_READER)).andExpect(status().isForbidden());
    mvc.perform(sampleResults(FIRST_SPACE,FIRST_OPERATOR)).andExpect(status().isForbidden());
    mvc.perform(sampleResults(FIRST_SPACE,OBSERVER)).andExpect(status().isForbidden());
    mvc.perform(observe(FIRST_SPACE,RESULT_READER,CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(request(FIRST_SPACE,RESULT_READER,CONTROLLER)).andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }

  @Test
  void isolatedDebugPermissionDoesNotGrantProductionStartOrSampleRead() throws Exception {
    var debug = post(path(FIRST_SPACE)+"/debug").header("Authorization","Bearer "+DEBUG_USER);
    mvc.perform(debug.header("X-Gewu-Service-Authorization","Bearer "+CONTROLLER)).andExpect(status().isOk());
    mvc.perform(request(FIRST_SPACE, DEBUG_USER, CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(sampleResults(FIRST_SPACE, DEBUG_USER)).andExpect(status().isForbidden());
    mvc.perform(post(path(FIRST_SPACE)+"/debug").header("Authorization","Bearer "+FIRST_OPERATOR)
        .header("X-Gewu-Service-Authorization","Bearer "+CONTROLLER)).andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }

  private static final String ACQUISITION_USER = "fixture-acquisition-authorized-user-token";
  private static final String ASSET_USER = "fixture-asset-authorized-user-token";

  @Test
  void assetGrantsAreSpaceSpecificAndIndependentOfKafkaAndRunPermissions() throws Exception {
    for (var space : List.of(FIRST_SPACE, SECOND_SPACE)) {
      mvc.perform(post(path(space) + "/assets").header("Authorization", "Bearer " + ASSET_USER)
          .header("X-Gewu-Service-Authorization", "Bearer " + CONTROLLER))
          .andExpect(status().isOk()).andExpect(jsonPath("$.identity.spaceId").value(space.spaceId()))
          .andExpect(jsonPath("$.writable").value(space.equals(FIRST_SPACE)));
    }
    for (String token : List.of(ACQUISITION_USER, FIRST_OPERATOR, READER)) {
      mvc.perform(post(path(FIRST_SPACE) + "/assets").header("Authorization", "Bearer " + token)
          .header("X-Gewu-Service-Authorization", "Bearer " + CONTROLLER)).andExpect(status().isForbidden());
    }
    mvc.perform(post(path(FIRST_SPACE) + "/acquisition/read").header("Authorization", "Bearer " + ASSET_USER)
        .header("X-Gewu-Service-Authorization", "Bearer " + CONTROLLER)).andExpect(status().isForbidden());
    mvc.perform(post(path(FIRST_SPACE) + "/assets").header("Authorization", "Bearer " + ASSET_USER)
        .header("X-Gewu-Service-Authorization", "Bearer " + DELEGATE_ONLY)).andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }

  @Test
  void acquisitionRequiresExactSpaceAndSeparateReadAndWriteGrants() throws Exception {
    for (var action : List.of("read", "write")) {
      String suffix = "/acquisition/" + action;
      mvc.perform(post(path(FIRST_SPACE) + suffix).header("Authorization", "Bearer " + ACQUISITION_USER)
          .header("X-Gewu-Service-Authorization", "Bearer " + CONTROLLER))
          .andExpect(status().isOk()).andExpect(jsonPath("$.actorId").value("device-manager"));

      mvc.perform(post(path(SECOND_SPACE) + suffix).header("Authorization", "Bearer " + ACQUISITION_USER)
          .header("X-Gewu-Service-Authorization", "Bearer " + CONTROLLER))
          .andExpect(action.equals("read") ? status().isOk() : status().isForbidden());

      mvc.perform(post(path(FIRST_SPACE) + suffix).header("Authorization", "Bearer " + FIRST_OPERATOR)
          .header("X-Gewu-Service-Authorization", "Bearer " + CONTROLLER)).andExpect(status().isForbidden());
    }
    mvc.perform(request(FIRST_SPACE, ACQUISITION_USER, CONTROLLER)).andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }

  private static final String DEBUG_USER="fixture-debug-only-authenticated-user-token";
  private MockMvc controller() {
    var identities=new TestIdentityRealm(List.of(
        account("asset-manager", ASSET_USER, false, Map.of(
            FIRST_SPACE, Set.of(Permission.READ, Permission.ASSET_READ, Permission.ASSET_WRITE),
            SECOND_SPACE, Set.of(Permission.READ, Permission.ASSET_READ))),
        account("device-manager", ACQUISITION_USER, false, Map.of(
            FIRST_SPACE, Set.of(Permission.READ, Permission.ACQUISITION_READ, Permission.ACQUISITION_WRITE),
            SECOND_SPACE, Set.of(Permission.READ, Permission.ACQUISITION_READ))),
        account("operator-a",FIRST_OPERATOR,false,Map.of(FIRST_SPACE,OPERATE)),
        account("operator-b",SECOND_OPERATOR,false,Map.of(SECOND_SPACE,OPERATE)),
        account("reader",READER,false,Map.of(FIRST_SPACE,Set.of(Permission.READ))),
        account("debug-only",DEBUG_USER,false,Map.of(FIRST_SPACE,Set.of(Permission.READ,Permission.DEBUG_RUN))),
        account("observer",OBSERVER,false,Map.of(FIRST_SPACE,Set.of(Permission.READ,Permission.RUN_VIEW))),
        account("result-reader",RESULT_READER,false,Map.of(FIRST_SPACE,Set.of(Permission.READ,Permission.SAMPLE_RESULT_READ))),
        account("control-service",CONTROLLER,true,Map.of(FIRST_SPACE,CONTROL,SECOND_SPACE,CONTROL)),
        account("delegate-only",DELEGATE_ONLY,true,Map.of(FIRST_SPACE,Set.of(Permission.DELEGATE)))));
    return MockMvcBuilders.standaloneSetup(new RunReferenceController(new RunReferenceService(store,CLOCK),identities,CLOCK)).build();
  }

  private static TestIdentityRealm.Account account(String actor,String token,boolean service,Map<Scope,Set<Permission>> grants) {
    return new TestIdentityRealm.Account(actor,service,TestIdentityRealm.hash(token),
        CLOCK.instant().plusSeconds(service ? 60 : 600),grants);
  }

  private static String path(Scope scope) {
    return "/internal/package-runs/spaces/"+scope.spaceId()+"/authorizations";
  }

  private static MockHttpServletRequestBuilder request(Scope scope,String user,String service) {
    return post(path(scope)).header("Authorization","Bearer "+user).header("X-Gewu-Service-Authorization","Bearer "+service);
  }

  private static MockHttpServletRequestBuilder observe(Scope scope,String user,String service) {
    return post(path(scope)+"/observation").header("Authorization","Bearer "+user)
        .header("X-Gewu-Service-Authorization","Bearer "+service);
  }

  private static MockHttpServletRequestBuilder sampleResults(Scope scope,String user) {
    return post(path(scope)+"/sample-results").header("Authorization","Bearer "+user)
        .header("X-Gewu-Service-Authorization","Bearer "+CONTROLLER);
  }
}
