package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.control.api.RunStartController;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleObservation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

class SampleObservationTest {
  private final RunStartMapper mapper=mock(RunStartMapper.class);
  private final TransactionTemplate transactions=mock(TransactionTemplate.class);
  private final MyBatisRunStartStore store=new MyBatisRunStartStore(mapper,transactions,
      Clock.fixed(Instant.ofEpochMilli(100),ZoneOffset.UTC));
  private final Actor owner=new Actor("tenant","org","space","actor","service",101);
  private final Row run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",
      "plan","run","scope",Phase.PREPARED,"spec",null,null,null);

  @org.junit.jupiter.api.BeforeEach
  void emulateSnapshotTransaction() {
    when(transactions.execute(any())).thenAnswer(call ->
        call.<org.springframework.transaction.support.TransactionCallback<?>>getArgument(0).doInTransaction(null));
    clearInvocations(transactions);
  }

  @Test void observationReadsDurableFactsWithoutLockingOrAdvancingTheRun() {
    var facts=new SampleObservation.Progress("run","scope",Phase.PREPARED,"spec",4,3,5,2,1,1,3,"target",1,1,1,
        SampleObservation.AttemptTelemetry.NOT_COLLECTED);
    when(mapper.find(owner,"request")).thenReturn(run);
    when(mapper.sampleObservation(run)).thenReturn(facts);

    var observed=store.readSampleObservation(owner,"request");

    assertEquals(facts,observed);
    assertEquals(SampleObservation.AttemptTelemetry.NOT_COLLECTED,observed.attemptTelemetry());
    verify(mapper).find(owner,"request");
    verify(mapper).sampleObservation(run);
    verifyNoMoreInteractions(mapper);
    verify(transactions, atLeastOnce()).execute(any());
  }

  @Test void absentInputAndUncollectedAttemptsAreDistinctFromZeroDurableFacts() {
    var facts=new SampleObservation.Progress("run","scope",Phase.PREPARED,"spec",null,null,0,0,null,0,0,null,0,0,0,
        SampleObservation.AttemptTelemetry.NOT_COLLECTED);
    when(mapper.find(owner,"request")).thenReturn(run);
    when(mapper.sampleObservation(run)).thenReturn(facts);

    var observed=store.readSampleObservation(owner,"request");

    assertNull(observed.stagedRecords());
    assertNull(observed.admittedPosition());
    assertNull(observed.recoveryConfirmedPosition());
    assertNull(observed.targetId());
    assertEquals(0,observed.settledPositions());
    assertEquals(SampleObservation.AttemptTelemetry.NOT_COLLECTED,observed.attemptTelemetry());
  }

  @Test void wrongHolderIsRejectedBeforeReadingAnyObservation() {
    var other=new Actor("tenant","org","space","actor","other",101);
    when(mapper.find(other,"request")).thenReturn(run);

    assertEquals("START_HOLDER_MISMATCH",
        assertThrows(RunStartException.class,() -> store.readSampleObservation(other,"request")).code());
    verify(mapper,never()).sampleObservation(any());
    verifyNoInteractions(transactions);
  }

  @Test void observationStatementBindsTheEntireOwnerScopeWithoutLocking() throws Exception {
    var source=mock(DataSource.class);
    var configuration=ControlPersistence.sessions(source).getConfiguration();
    var bound=configuration.getMappedStatement(RunStartMapper.class.getName()+".observedOwnerRun")
        .getBoundSql(Map.of("r",run));

    assertEquals(List.of("r.operationId","r.requestId","r.tenantId","r.orgId","r.spaceId",
        "r.actorId","r.serviceActor"),bound.getParameterMappings().stream().map(mapping -> mapping.getProperty()).toList());
    assertFalse(bound.getSql().contains("FOR UPDATE"));
    verify(source,never()).getConnection();
  }

  @Test void observationHttpFailureIsUnknownAndRetryReadsTheSameRunWithWireNulls() throws Exception {
    String start="/api/control/spaces/space/sample-starts/request";
    String endpoint=start+"/sample-execution/progress";
    String bearer="Bearer "+"a".repeat(32);
    var authority=mock(RunPreparationAuthority.class);
    when(authority.authorize(bearer,"space")).thenReturn(owner);
    when(mapper.find(owner,"request")).thenReturn(run);
    var progress=new SampleObservation.Progress("run","scope",Phase.PREPARED,"spec",null,null,0,0,null,0,0,null,0,0,0,
        SampleObservation.AttemptTelemetry.NOT_COLLECTED);
    when(mapper.sampleObservation(run))
        .thenThrow(new DataAccessResourceFailureException("storage details"))
        .thenReturn(progress);
    var mvc=MockMvcBuilders.standaloneSetup(new RunStartController(
        new RunStartCoordinator(store,authority,null,null),null)).build();

    mvc.perform(get(endpoint).header("Authorization",bearer))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Cache-Control","no-store"))
        .andExpect(content().json("""
            {"code":"START_RESULT_UNKNOWN"}
            """));
    mvc.perform(get(start).header("Authorization",bearer))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runId").value("run"))
        .andExpect(jsonPath("$.phase").value("PREPARED"));
    var result=mvc.perform(get(endpoint).header("Authorization",bearer))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control","no-store"))
        .andExpect(jsonPath("$.attemptTelemetry").value("NOT_COLLECTED"))
        .andExpect(jsonPath("$.settledPositions").value(0))
        .andReturn();
    var json=JsonMapper.builder().build().readTree(result.getResponse().getContentAsByteArray());
    for (String unknown : List.of("stagedRecords","admittedPosition","recoveryConfirmedPosition","targetId"))
      assertTrue(json.path(unknown).isNull(),unknown);
    assertFalse(json.has("planPayload"));
    assertFalse(json.has("actorId"));
    verify(mapper,times(3)).find(owner,"request");
    verify(mapper,times(2)).sampleObservation(run);
    verifyNoMoreInteractions(mapper);
    verify(transactions,times(2)).execute(any());
  }

  @Test void observationHttpRejectsMissingBearerAndCrossSpaceBeforePersistence() throws Exception {
    String endpoint="/api/control/spaces/other/sample-starts/request/sample-execution/progress";
    String bearer="Bearer "+"a".repeat(32);
    var authority=mock(RunPreparationAuthority.class);
    when(authority.authorize(bearer,"other")).thenThrow(new RunStartException("START_SCOPE_MISMATCH",403));
    var mvc=MockMvcBuilders.standaloneSetup(new RunStartController(
        new RunStartCoordinator(store,authority,null,null),null)).build();

    mvc.perform(get(endpoint)).andExpect(status().isUnauthorized());
    mvc.perform(get(endpoint).header("Authorization",bearer)).andExpect(status().isForbidden());
    verify(authority).authorize(bearer,"other");
    verifyNoMoreInteractions(authority);
    verifyNoInteractions(mapper,transactions);
  }

  @Test void organizationViewerReadsOnlyScopedObservationWithoutLoadingThePlanOrOwner() throws Exception {
    var viewer=new SampleObservation.Viewer("tenant","org","space","reader","service",101);
    var authority=mock(RunPreparationAuthority.class);
    var bearer="Bearer "+"v".repeat(32);
    when(authority.authorizeObservation(bearer,"space")).thenReturn(viewer);
    when(authority.authorize(bearer,"space")).thenThrow(new RunStartException("START_AUTHORITY_FORBIDDEN",403));
    when(authority.authorizeSampleResults(bearer,"space"))
        .thenThrow(new RunStartException("START_AUTHORITY_FORBIDDEN",403));
    var progress=new SampleObservation.Progress("run","scope",Phase.PREPARED,"spec",3,2,2,2,2,2,3,null,0,0,0,
        SampleObservation.AttemptTelemetry.NOT_COLLECTED);
    when(mapper.scopedSampleObservation(viewer,"operation")).thenReturn(progress);
    var mvc=MockMvcBuilders.standaloneSetup(new RunStartController(
        new RunStartCoordinator(store,authority,null,null,null,
            io.gewu.platform.control.domain.SampleResultPolicy.parse("payload.count")),null)).build();
    String path="/api/control/spaces/space/sample-starts/";
    mvc.perform(get(path+"observations/operation").header("Authorization",bearer))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
        .andExpect(jsonPath("$.capturedEffects").value(3))
        .andExpect(jsonPath("$.eventPayload").doesNotExist())
        .andExpect(jsonPath("$.planPayload").doesNotExist());
    mvc.perform(get(path+"observations/unknown").header("Authorization",bearer))
        .andExpect(status().isNotFound());
    mvc.perform(get(path+"request/sample-execution/report/2").header("Authorization",bearer))
        .andExpect(status().isForbidden());
    verify(mapper).scopedSampleObservation(viewer,"operation");
    verify(mapper).scopedSampleObservation(viewer,"unknown");
    verifyNoMoreInteractions(mapper);
    verify(transactions,times(2)).execute(any());
  }

  @Test void organizationViewerQueryUsesExactScopeAndRejectsAnExpiredGrant() throws Exception {
    var source=mock(DataSource.class);
    var configuration=ControlPersistence.sessions(source).getConfiguration();
    var expired=new SampleObservation.Viewer("tenant","org","space","reader","service",100);
    var bound=configuration.getMappedStatement(RunStartMapper.class.getName()+".observedScopedRun")
        .getBoundSql(Map.of("viewer",expired,"operation","operation"));
    assertEquals(List.of("operation","viewer.tenantId","viewer.orgId","viewer.spaceId","viewer.serviceActor"),
        bound.getParameterMappings().stream().map(mapping->mapping.getProperty()).toList());
    assertFalse(bound.getSql().contains("FOR UPDATE"));
    assertEquals(401,assertThrows(RunStartException.class,()->store.readScopedSampleObservation(expired,"operation")).status());
    verifyNoInteractions(mapper,transactions);
  }
}
