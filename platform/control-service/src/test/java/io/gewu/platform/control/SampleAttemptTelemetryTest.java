package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.gewu.platform.control.api.RunStartController;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.application.SampleAttemptTelemetry;
import io.gewu.platform.control.application.SampleAttemptTelemetry.Kind;
import io.gewu.platform.control.application.WorkerPreparationAuthority;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SampleAttemptTelemetryTest {
  private static final String TOKEN="Bearer "+"a".repeat(32);
  private final Actor actor=new Actor("tenant","org","space","actor","service",Long.MAX_VALUE);
  private final Row run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",
      "plan","run","scope",Phase.PREPARED,"spec",null,null,null);

  @Test @Timeout(15)
  void blockedTelemetryDoesNotDelayRoundCommitAndExposesPartialCoverage() throws Exception {
    var telemetry=new SampleAttemptTelemetry(1);
    var worker=mock(WorkerPreparationAuthority.class);
    var store=mock(RunStartStore.class);
    var authority=mock(RunPreparationAuthority.class);
    when(authority.authorize(TOKEN,"space")).thenReturn(actor);
    when(store.find(actor,"request")).thenReturn(run);
    var commits=List.of(frame(store,worker,1),frame(store,worker,2),frame(store,worker,3));
    var coordinator=new RunStartCoordinator(store,authority,null,worker,telemetry);
    var admitted=new SampleIngress.Receipt(1,List.of(),"DURABLE_ACCEPTED");
    when(store.admitSample(actor,run,1)).thenReturn(admitted);
    assertEquals(admitted,coordinator.admitSample(TOKEN,"space","request",1));
    when(store.readSampleObservation(actor,"request")).thenReturn(new SampleObservation.Progress("run","scope",Phase.PREPARED,
        "spec",3,3,3,3,null,0,0,null,0,0,0,SampleObservation.AttemptTelemetry.NOT_COLLECTED));

    var sinkEntered=new CountDownLatch(1);
    var releaseSink=new CountDownLatch(1);
    var executor=Executors.newFixedThreadPool(2);
    try {
      var drain=executor.submit(() -> telemetry.drain(attempt -> {
        sinkEntered.countDown();
        await(releaseSink);
      }));
      assertTrue(sinkEntered.await(3,TimeUnit.SECONDS));

      var business=executor.submit(() -> List.of(coordinator.executeSample(TOKEN,"space","request",1),
          coordinator.executeSample(TOKEN,"space","request",2),coordinator.executeSample(TOKEN,"space","request",3)));
      assertEquals(commits,business.get(3,TimeUnit.SECONDS));
      assertFalse(drain.isDone());
      var mvc=MockMvcBuilders.standaloneSetup(new RunStartController(coordinator,null)).build();
      mvc.perform(get("/api/control/spaces/space/sample-starts/request/sample-execution/attempt-telemetry")
          .header("Authorization",TOKEN))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.availability").value("PROCESS_LOCAL_SAMPLE"))
          .andExpect(jsonPath("$.ingressRequests.observed").value(1))
          .andExpect(jsonPath("$.workerRounds.observed").value(3))
          .andExpect(jsonPath("$.workerRounds.dropped").value(2))
          .andExpect(jsonPath("$.workerRounds.dispatched").value(0));
      mvc.perform(get("/api/control/spaces/space/sample-starts/request/sample-execution/progress").header("Authorization",TOKEN))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.settledPositions").value(3))
          .andExpect(jsonPath("$.attemptTelemetry").value("NOT_COLLECTED"));

      releaseSink.countDown();
      drain.get(3,TimeUnit.SECONDS);
      assertEquals(1,telemetry.read(run.operationId()).workerRounds().dispatched());
      verify(worker,times(3)).execute(any());
    } finally {
      releaseSink.countDown();
      executor.shutdownNow();
    }
  }

  @Test void failedSinkDropsOneMarkerAndScopeWithoutAWindowRemainsUnknown() {
    var telemetry=new SampleAttemptTelemetry(2);
    telemetry.record("operation-a",Kind.INGRESS_REQUEST);
    telemetry.record("operation-b",Kind.WORKER_ROUND_REQUEST);
    telemetry.drain(attempt -> {
      if(attempt.operationId().equals("operation-a")) throw new IllegalStateException("sink unavailable");
    });
    assertEquals(1,telemetry.read("operation-a").ingressRequests().dropped());
    assertEquals(1,telemetry.read("operation-b").workerRounds().dispatched());
    assertEquals(SampleAttemptTelemetry.Availability.NO_WINDOW,telemetry.read("missing").availability());
    assertNull(telemetry.read("missing").workerRounds());
  }

  @Test void crossSpaceQueryDoesNotReadTelemetryOrRunState() {
    var authority=mock(RunPreparationAuthority.class);
    var store=mock(RunStartStore.class);
    when(authority.authorize(TOKEN,"other")).thenThrow(new RunStartException("START_SCOPE_MISMATCH",403));
    var coordinator=new RunStartCoordinator(store,authority,null,null,new SampleAttemptTelemetry(1));

    assertEquals(403,assertThrows(RunStartException.class,
        () -> coordinator.readAttemptTelemetry(TOKEN,"other","request")).status());
    verifyNoInteractions(store);
  }

  private SampleExecution.Progress frame(RunStartStore store,WorkerPreparationAuthority worker,int position) {
    String digest=SampleRound.hash("{}");
    var work=new SampleRound.Work("command","session","run",digest,digest,"stage","unit","permit","branch",
        1,position,"delivery-"+position,digest,"{}",1000);
    var scope=new SampleExecution.CommitPermit(work.digest(),10000);
    var frame=new SampleExecution.Frame(run.operationId(),position,work.digest(),WorkerPreparationCodec.write(work),digest,
        null,null,SampleExecution.ISSUED);
    var result=SampleRound.Result.of(work,List.of());
    var receipt=new SampleExecution.Progress(position,work.digest(),SampleRound.framePrefix(digest,work,result),0,SampleExecution.COMMITTED);
    when(store.issueSampleFrame(actor,run,position)).thenReturn(new SampleExecution.IssuedFrame(frame,scope));
    when(worker.execute(work)).thenReturn(result);
    when(store.commitSampleFrame(actor,run,work,result,scope)).thenReturn(receipt);
    return receipt;
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(8,TimeUnit.SECONDS));
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    }
  }
}
