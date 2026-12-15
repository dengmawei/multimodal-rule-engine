package io.gewu.platform.control.api;

import io.gewu.platform.control.application.DebugSessionDriver;
import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.application.SampleDeliveryCoordinator;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DebugControlIsolationTest {
  @Test void serviceDelegationAndPrivateRequestIdsProtectNormalUserRoutes() throws Exception {
    var driver = mock(DebugSessionDriver.class);
    var runs = mock(RunStartCoordinator.class);
    String token = "fixture_debug_control_user_1234567890";
    var app = MockMvcBuilders.standaloneSetup(new DebugRunController(driver,new MockEnvironment()
        .withProperty("gewu.debug-run.service-token","fixture_debug_service_unique_1234567890")),
        new RunStartController(runs,mock(SampleDeliveryCoordinator.class)),new TimeInputController(runs)).build();
    String base="/api/control/spaces/space/sample-starts";
    String internal="/internal/debug/spaces/space/sessions/session";
    app.perform(get(internal+"/report").header("Authorization","Bearer "+token)).andExpect(status().isForbidden());
    app.perform(get(internal+"/status").header("Authorization","Bearer "+token)
        .header("X-Gewu-Service-Authorization","Bearer "+token)).andExpect(status().isForbidden());
    String request = "dbg-"+UUID.randomUUID();
    app.perform(post(base+"/"+request+"/resume").contentType("application/json").content("{}")
        .header("Authorization","Bearer "+token)).andExpect(status().isForbidden());
    app.perform(post(base+"/"+request+"/time-input/execution/next").header("Authorization","Bearer "+token))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("DEBUG_SERVICE_PATH_REQUIRED"));
    app.perform(post(base+"/fresh").contentType("application/json").content("""
        {"requestId":"%s","taskId":"task","graphId":"graph","graphRevision":"1","planFingerprint":"%s"}
        """.formatted(request,"sha256:"+"a".repeat(64))).header("Authorization","Bearer "+token))
        .andExpect(status().isForbidden());
    verifyNoInteractions(runs,driver);
  }
}
