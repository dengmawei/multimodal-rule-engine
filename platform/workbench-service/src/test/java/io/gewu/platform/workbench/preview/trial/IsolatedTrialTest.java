package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.workbench.graph.api.IsolatedTrialController;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.application.GraphRunPreparation;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.preview.trial.TrialPlan.Impact;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class IsolatedTrialTest {
  final String digest = TrialFixture.SOURCE.value();
  final PlanRef candidate = new PlanRef(GRAPH, digest, digest, "asset-v1");
  final Trial command = new Trial(new RequestRef(Action.TRIAL, GRAPH, "original"), candidate,
      "sample", "clock", "expected", "ISOLATED");
  final Impact base = new Impact("inputs","time","formula","alarm","1","layout","title");
  final IsolatedTrials.Evidence evidence = new IsolatedTrials.Evidence(
      new Report(command,"original","output",true), base, null, digest);

  @Test void publicationOnlyCannotEnterTrialOrLegacyFallback(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
    var drafts = mock(GraphDraftStore.class);
    var preparation = mock(GraphRunPreparation.class);
    var workbench = mock(GraphWorkbenchService.class);
    var catalog = new TrialCatalog(root, preparation, drafts, Optional.of(workbench));
    for (var kind : List.of("METER", "ALARM", "POWER")) {
      var editor = GraphDocuments.write(Map.of("scenarioPlan", Map.of("selection", Map.of("kind", kind))));
      var report = GraphDocuments.write(Map.of(kind.toLowerCase(Locale.ROOT) + "PublicationFingerprint", digest,
          "diagnostics", List.of(Map.of("code", "STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED"))));
      var snapshot = new PreparedGraphSnapshot("旧修订", "{}", editor, report, "PARTIAL");
      when(drafts.get(ACTOR, "g")).thenReturn(new GraphDraft("g", ACTOR.tenantId(), ACTOR.orgId(), "plant", "1", snapshot));
      assertEquals("GRAPH_PLAN_NOT_VALID", assertThrows(GraphException.class, () ->
          catalog.current(AUTH, ACTOR, GRAPH)).code());
    }
    verifyNoInteractions(preparation, workbench);
  }

  @Test void onlyPresentationRetainsPassingEvidence() {
    var display = new Impact("inputs","time","formula","alarm","1","layout2","title2");
    var keep = IsolatedTrials.compare(candidate, evidence, display, null);
    assertEquals(Decision.KEEP, keep.decision());
    assertEquals(List.of(Change.LAYOUT, Change.DESCRIPTION), keep.changes());
    var failed = new IsolatedTrials.Evidence(new Report(command,"failed","output",false), base, null, digest);
    assertEquals("TRIAL_PASS_REQUIRED",
        assertThrows(GraphException.class, () -> IsolatedTrials.compare(candidate, failed, display, null)).code());
    var changed = new Impact("new","new","new","new","1","layout","title");
    var review = IsolatedTrials.compare(candidate, evidence, changed, null);
    assertEquals(Decision.RETRIAL, review.decision());
    assertEquals(List.of(Change.INPUT_SCOPE, Change.TIME_POLICY, Change.FORMULA, Change.ALARM_STATE), review.changes());
    var target = new Impact("inputs","time","formula","alarm","2","layout","title");
    var blocked = IsolatedTrials.compare(candidate, evidence, target, null);
    assertEquals(List.of(Change.TARGET), blocked.changes());
    assertEquals(Decision.RETRIAL, blocked.decision());
    assertFalse(blocked.target().writeAllowed());
    var proof = new TargetReview("2",true,true,true,true);
    assertEquals(Decision.REUSE, IsolatedTrials.compare(candidate, evidence, target, proof).decision());
    assertEquals(Decision.RETRIAL, IsolatedTrials.compare(candidate, failed, target, proof).decision());
  }

  @Test void unknownAndDeniedResponsesDoNotExposeOrRepeatActions() throws Exception {
    var service = mock(IsolatedTrials.class);
    var mvc = MockMvcBuilders.standaloneSetup(new IsolatedTrialController(service)).build();
    var json = CODEC.write(new io.gewu.platform.json.WorkbenchJsonCodec.Message("trial",command));
    mvc.perform(post(PATH + "/isolated-trials").contentType("application/json").content(json))
        .andExpect(status().isUnauthorized());
    mvc.perform(get(BASE + "/trial-requests/original?actor=other").header("Authorization", AUTH))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(service);

    when(service.run(AUTH,"plant","g",command)).thenThrow(new DataAccessResourceFailureException("secret"));
    var unknown = mvc.perform(post(PATH + "/isolated-trials").header("Authorization",AUTH)
        .contentType("application/json").content(json)).andExpect(status().isAccepted())
        .andReturn().getResponse().getContentAsString();
    assertEquals(new Receipt(command.request(), Phase.UNKNOWN, null, null, null, Next.LOOKUP),
        CODEC.read(unknown).data());
    when(service.lookup(AUTH,"plant","original")).thenThrow(new GraphException("denied",403));
    mvc.perform(get(BASE + "/trial-requests/original/output").header("Authorization",AUTH))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.data.code").value("ACCESS_DENIED"))
        .andExpect(jsonPath("$.data.lookupRef").isEmpty()).andExpect(jsonPath("$.data.location").isEmpty());
    verify(service, times(1)).run(AUTH,"plant","g",command);
  }
}
