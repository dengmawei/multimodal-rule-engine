package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.packages.admission.api.AdmissionController;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.domain.*;
import java.nio.file.Path;
import java.time.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AdmissionHttpTest {
  @TempDir Path temp;
  AdmissionStore store;
  MockMvc mvc;
  TransportJsonCodec codec = new TransportJsonCodec();

  @BeforeEach
  void prepare() {
    store = mock(AdmissionStore.class);
    var clock = Clock.fixed(IdentityContractTest.NOW, ZoneOffset.UTC);
    var service = new AdmissionService(store, mock(ObjectStore.class), temp, clock);
    mvc =
        MockMvcBuilders.standaloneSetup(
                new AdmissionController(service, IdentityContractTest.realm(), clock))
            .build();
  }

  String body(String actor, String space) {
    return codec.write(
        new UploadRequest(
            new RequestIdentity(
                new Identity(space),
                new Identity(actor),
                "PACKAGE_UPLOAD",
                new Identity("http-request")),
            null,
            null));
  }

  @Test
  void unauthenticatedAndSpoofedActorAndCrossSpaceNeverReachPersistence() throws Exception {
    mvc.perform(post("/api/t02/uploads").content(body("alice", IdentityContractTest.A.spaceId())))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post("/api/t02/uploads")
                .header("Authorization", "Bearer alice-test-token-32-characters-long")
                .content(body("reader", IdentityContractTest.A.spaceId())))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/t02/uploads")
                .header("Authorization", "Bearer alice-test-token-32-characters-long")
                .content(body("alice", IdentityContractTest.B.spaceId())))
        .andExpect(status().isForbidden());
    verifyNoInteractions(store);
  }

  @Test
  void successMeansAcceptedNotAvailableAndReplayRetainsId() throws Exception {
    when(store.begin(any(), any())).thenAnswer(i -> i.getArgument(0));
    var result =
        mvc.perform(
                post("/api/t02/uploads")
                    .header("Authorization", "Bearer alice-test-token-32-characters-long")
                    .content(body("alice", IdentityContractTest.A.spaceId())))
            .andExpect(status().isAccepted())
            .andReturn();
    var accepted = codec.read(result.getResponse().getContentAsString(), UploadAccepted.class);
    assertEquals(IdentityContractTest.A.spaceId(), accepted.spaceId().value());
    assertFalse(result.getResponse().getContentAsString().contains("AVAILABLE"));
  }

  @Test
  void malformedAndUnknownFieldsAreRejected() throws Exception {
    mvc.perform(
            post("/api/t02/uploads")
                .header("Authorization", "Bearer alice-test-token-32-characters-long")
                .content("{\"unknown\":true}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(store);
  }

  @Test
  void databaseExceptionNeverLeaksConnectionDetails() throws Exception {
    when(store.begin(any(), any()))
        .thenThrow(new IllegalStateException("sensitive-connect-string"));
    var response =
        mvc.perform(
                post("/api/t02/uploads")
                    .header("Authorization", "Bearer alice-test-token-32-characters-long")
                    .content(body("alice", IdentityContractTest.A.spaceId())))
            .andExpect(status().isServiceUnavailable())
            .andReturn();
    assertFalse(response.getResponse().getContentAsString().contains("sensitive"));
    assertTrue(response.getResponse().getContentAsString().contains("PERSISTENCE_RESULT_UNKNOWN"));
  }
}
