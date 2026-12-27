package io.gewu.platform.workbench.preview.trial;

import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.json.WorkbenchMessages.Plan;
import io.gewu.platform.workbench.graph.api.*;
import io.gewu.platform.workbench.graph.application.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 同一份已保存原件分别经修订读取和隔离准入。受控目录来自试算夹具，不替代实际安装或数据库。 */
class ScenarioTrialMaterialIT {
  @TempDir Path root;

  @ParameterizedTest @ValueSource(booleans = {true, false})
  void readsOriginalAndAuthorizesOnlyTheIndependentTrialPlan(boolean window) throws Exception {
    var host = new TrialReplayIT();
    host.root = root;
    var fixture = new TrialFixture(root, window, true, List.of(script(window, true, true, true)));
    var catalog = host.setup(fixture);
    var authority = new GraphSaveCoordinator(host.saves, host.references, Clock.systemUTC());
    when(host.references.authorize(AUTH, "plant")).thenReturn(ACTOR);
    when(host.references.serviceActor()).thenReturn(ACTOR.serviceActor());
    when(host.drafts.snapshot(ACTOR, "g", new Revision("1"))).thenReturn(fixture.draft);
    var workbench = new GraphWorkbenchService(host.drafts, host.saves, authority,
        null, null, null, null, Duration.ofSeconds(5), null, null);
    var isolated = new IsolatedTrials(host.permissions, catalog, host.store, Clock.systemUTC());
    var mvc = MockMvcBuilders.standaloneSetup(new GraphWorkbenchController(workbench, null, null, Optional.empty()),
        new IsolatedTrialController(isolated)).build();

    var path = PATH + "/revisions/1";
    mvc.perform(get(path).header("Authorization", AUTH)).andExpect(status().isOk())
        .andExpect(jsonPath("$.graphJson").value(fixture.draft.graphJson()))
        .andExpect(jsonPath("$.editorStateJson").value(fixture.draft.editorStateJson()))
        .andExpect(jsonPath("$.analysis.diagnostics[0].code").value("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED"));
    var response = mvc.perform(get(path + "/isolated-trial-plan").header("Authorization", AUTH))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    var plan = ((Plan) CODEC.read(response).data()).plan();
    assertEquals(GRAPH, plan.graph());
    assertEquals(fixture.nodes.get(2).resolved().packageDigest().value(), plan.packageDigest());
    assertEquals(fixture.bundle.snapshotId(), plan.resourceSnapshotId());
    assertEquals("INVALID", fixture.draft.analysisState());
  }
}
