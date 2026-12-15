package io.gewu.platform.control.persistence;

import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.control.api.RunStartController;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleResultPolicy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class SampleResultAccessTest {
  private static final String BASE="/api/control/spaces/space/sample-starts/";
  private static final String BEARER="Bearer "+"a".repeat(32);
  private static final Row RUN=new Row("operation","tenant","org","space","owner","service","request","task",
      "graph","1","plan","run","scope",Phase.PREPARED,"spec",null,null,null);
  private static final SampleResultPolicy POLICY=SampleResultPolicy.parse("payload.temperature");
  private static final SampleResultPolicy.Reader READER=new SampleResultPolicy.Reader(
      "tenant","org","space","result-reader","service",101);
  private final RunPreparationAuthority authority=mock(RunPreparationAuthority.class);

  @Test void controlOnlyCaptureCommitsAndReturnsFrameMetadata() throws Exception {
    var store=mock(RunStartStore.class);
    var actor=new Actor("tenant","org","space","owner","service",101);
    var state=new SampleExecution.Progress(1,"work","prefix",1,"CAPTURED");
    var effect=new SampleExecution.Effect("operation",1,1,"event","effect","digest","private-payload");
    when(authority.authorize(BEARER,"space")).thenReturn(actor);
    when(authority.authorizeSampleResults(BEARER,"space")).thenThrow(new RunStartException("FORBIDDEN",403));
    when(store.find(actor,"request")).thenReturn(RUN);
    when(store.captureSample(actor,RUN,1)).thenReturn(new SampleExecution.Captured(state,List.of(effect)));
    var mvc=MockMvcBuilders.standaloneSetup(new RunStartController(
        new RunStartCoordinator(store,authority,null,null,null,POLICY),null)).build();

    mvc.perform(post(BASE+"request/sample-execution/positions/1/capture").header("Authorization",BEARER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.frame.outputCount").value(1))
        .andExpect(jsonPath("$.effects").isEmpty());
    mvc.perform(get(BASE+"request/sample-execution/positions/1/capture").header("Authorization",BEARER))
        .andExpect(status().isForbidden());
    mvc.perform(get(BASE+"request/sample-execution/report/2").header("Authorization",BEARER))
        .andExpect(status().isForbidden());
    verify(store).captureSample(actor,RUN,1);
    verify(store).find(actor,"request");
    verifyNoMoreInteractions(store);
  }

  @Test void numericComparisonCannotRevealAnUnlistedField() throws Exception {
    var store=mock(RunStartStore.class);
    when(authority.authorizeSampleResults(BEARER,"space")).thenReturn(READER);
    var mvc=MockMvcBuilders.standaloneSetup(new RunStartController(
        new RunStartCoordinator(store,authority,null,null,null,POLICY),null)).build();
    mvc.perform(post(BASE+"request/sample-execution/report/2/check").header("Authorization",BEARER)
            .contentType("application/json").content("""
                {"sourcePosition":"1","outputPosition":"1","field":"private","expected":"3"}
                """))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SAMPLE_RESULT_FIELD_FORBIDDEN"));
    verifyNoInteractions(store);
  }

  @Test void durableAuditFailureWithholdsReportFromTheCaller() throws Exception {
    var mapper=mock(RunStartMapper.class);
    var transactions=mock(TransactionTemplate.class);
    when(transactions.execute(any())).thenAnswer(call ->
        call.<TransactionCallback<?>>getArgument(0).doInTransaction(new SimpleTransactionStatus()));
    when(mapper.lockSampleResult(READER,"operation",true)).thenReturn(RUN);
    when(mapper.sampleSource(RUN)).thenReturn(new SampleInput.Source("operation","run","scope","spec","unit",
        "source","digest","manifest","node","port",1,"manifest-digest"));
    when(mapper.auditSampleResult(anyString(),eq(RUN),eq(READER),eq("SAMPLE_REPORT_READ"))).thenReturn(0,1);
    var store=new MyBatisRunStartStore(mapper,transactions,Clock.fixed(Instant.ofEpochMilli(100),ZoneOffset.UTC));
    when(authority.authorizeSampleResults(BEARER,"space")).thenReturn(READER);
    var mvc=MockMvcBuilders.standaloneSetup(new RunStartController(
        new RunStartCoordinator(store,authority,null,null,null,POLICY),null)).build();
    String endpoint=BASE+"results/operation/report/2";
    mvc.perform(get(endpoint).header("Authorization",BEARER)).andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("START_RESULT_UNKNOWN"))
        .andExpect(jsonPath("$.effects").doesNotExist());
    mvc.perform(get(endpoint).header("Authorization",BEARER)).andExpect(status().isOk())
        .andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.runId").value("run"));
    verify(mapper,times(2)).auditSampleResult(anyString(),eq(RUN),eq(READER),eq("SAMPLE_REPORT_READ"));
    verify(authority,never()).authorize(anyString(),anyString());
  }
}
