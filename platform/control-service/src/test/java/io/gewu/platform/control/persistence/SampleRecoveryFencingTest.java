package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.control.domain.InitialRunAuthority.*;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SamplePause;
import io.gewu.platform.control.domain.SampleRecovery;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SampleRecoveryFencingTest {
  @Test void aFencedRunWithMissingSourceCursorReportsTheRecoveryBlocker() {
    var mapper=mock(RunStartMapper.class);
    var execution=new MyBatisSampleExecution(mapper,new MyBatisSampleIngress(mapper));
    var digest=SampleRound.hash("confirmed prefix");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var recovery=new SampleRecovery.Decision("operation","takeover",2,"old-command","session-a","{}",
        "command-b","worker-b","session-b",digest,digest,digest,0,digest,1,SampleRecovery.FENCED);

    var denied=assertThrows(RunStartException.class,()->execution.requireRecoveryMaterial(run,recovery));
    assertEquals("SAMPLE_RECOVERY_INPUT_CURSOR_MISSING",denied.code());
    assertEquals(409,denied.status());
  }

  @Test void endOccupiesOneCursorSlotWithoutIntroducingAnotherDataDelivery() {
    var mapper=mock(RunStartMapper.class);
    var ingress=new MyBatisSampleIngress(mapper);
    var digest=SampleRound.hash("{}");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var source=new SampleIngress.Source("operation","scope","gate",digest,digest,1,1);
    var record=new SampleInput.StoredRecord(1,"event",digest,"{}");
    var lane=SampleIngress.Lane.initial("operation","scope","source","edge","exchange","unit","in");
    var delivery=SampleIngress.delivery(lane,new SampleIngress.Inbox("operation","unit",1,0),record,1);
    when(mapper.ingressSource(run)).thenReturn(source);
    when(mapper.sampleSource(run)).thenReturn(new SampleInput.Source("operation","run","scope",digest,"source",
        "profile",digest,"manifest","node","out",1,digest));
    when(mapper.sampleRecord(run,1)).thenReturn(record);
    when(mapper.inboxDeliveryCount(run)).thenReturn(1);
    when(mapper.inboxDeliveries(run,1)).thenReturn(List.of(delivery));
    when(mapper.ingressLanes(run)).thenReturn(List.of(new SampleIngress.Lane("operation",lane.laneId(),"source","edge",
        "exchange","unit","in",2)));
    when(mapper.unitInboxes(run)).thenReturn(List.of(new SampleIngress.Inbox("operation","unit",1,2)));
    when(mapper.sampleTermination(run)).thenReturn(new SampleTermination.Decision("operation","end",SampleTermination.Reason.END,
        1,lane.laneId(),2L,1L,2L),new SampleTermination.Decision("operation","end",SampleTermination.Reason.END,1,lane.laneId(),3L,1L,2L));

    assertEquals(List.of(delivery),ingress.recoveryInput(run).deliveries());
    assertEquals("SAMPLE_RECOVERY_INPUT_CURSOR_CHANGED",
        assertThrows(RunStartException.class,()->ingress.recoveryInput(run)).code());
  }

  @Test void aRevokedFlagWithoutTheRevocationRevisionCannotGrantTheReplacement() {
    var mapper=mock(RunStartMapper.class);
    var recovery=recovery(mapper);
    var digest=SampleRound.hash("original layout");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var original=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,Gate.RUNNING,2);
    var fenced=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,Gate.RECOVERING,3);
    var oldWorker=new WorkerCommand("operation","old-command","worker-a","session-a",digest,digest,
        WorkerPreparation.Receipt.OPERATORS_PREPARED,null,null);
    var armed=new Assignment("operation","stage","unit","replica","worker-a","session-a","permit",1,1,"branch",Assignment.ARMED);
    var stale=new Assignment("operation","stage","unit","replica","worker-a","session-a","permit",1,1,"branch",Assignment.REVOKED);
    String proof=WorkerPreparationCodec.write(Map.of("authority",new Snapshot(original,List.of(armed)),"workerCommand",oldWorker));
    var decision=new SampleRecovery.Decision("operation","takeover",2,"old-command","session-a",proof,
        "command-b","worker-b","session-b",digest,digest,digest,0,digest,0,SampleRecovery.FENCED);
    when(mapper.sampleRecovery(run,"takeover")).thenReturn(decision);
    when(mapper.gate(run)).thenReturn(fenced);
    when(mapper.worker(run)).thenReturn(oldWorker);
    when(mapper.references(run)).thenReturn(List.of(new Reference("operation","reference","request",digest,"operator","1",
        "attempt",ReferenceState.ACQUIRED)));
    when(mapper.assignments(run)).thenReturn(List.of(stale));

    assertEquals("SAMPLE_RECOVERY_REVOCATION_PROOF_MISSING",
        assertThrows(RunStartException.class,()->recovery.activate(run,"takeover",null,null)).code());
    verify(mapper,never()).activateSampleRecovery(decision);
  }

  @Test void switchingCandidateRequiresTheCurrentFencedDecision() {
    var mapper=mock(RunStartMapper.class);
    var recovery=recovery(mapper);
    var digest=SampleRound.hash("candidate layout");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var gate=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,Gate.RECOVERING,3);
    when(mapper.gate(run)).thenReturn(gate);

    var result=assertThrows(RunStartException.class,()->recovery.begin(run,"candidate-c",3,
        new WorkerPreparation.IdentityProof("worker-c","session-c",digest)));
    assertEquals("SAMPLE_RECOVERY_CANDIDATE_MISSING",result.code());
    verify(mapper,never()).fenceSampleGate(gate);
  }

  @Test void supersededCandidateReceiptCannotRearmAnyUnit() {
    var mapper=mock(RunStartMapper.class);
    var recovery=recovery(mapper);
    var digest=SampleRound.hash("candidate layout");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var prior=new SampleRecovery.Decision("operation","candidate-b",2,"old-command","session-a","{}",
        "command-b","worker-b","session-b",digest,digest,digest,0,digest,0,"SUPERSEDED");
    when(mapper.sampleRecovery(run,"candidate-b")).thenReturn(prior);

    assertEquals(prior,recovery.activate(run,"candidate-b",null,null));
    verify(mapper).sampleRecovery(run,"candidate-b");
    verifyNoMoreInteractions(mapper);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={Gate.PAUSING,Gate.PAUSED})
  void aPausedGateNeedsItsOriginalPauseDecisionBeforeItCanFenceTheWorker(String mode) {
    var mapper=mock(RunStartMapper.class);
    var recovery=recovery(mapper);
    var digest=SampleRound.hash("paused layout");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var gate=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,mode,4);
    when(mapper.gate(run)).thenReturn(gate);

    var denied=assertThrows(RunStartException.class,()->recovery.begin(run,"recovery",4,
        new WorkerPreparation.IdentityProof("worker-b","session-b",digest)));
    assertEquals("SAMPLE_PAUSE_ACTIVE_PROOF_MISSING",denied.code());
    verify(mapper,never()).fenceSampleGate(gate);
  }

  @Test void aDrainingGateNeedsItsOriginalTerminationDecisionBeforeItCanFenceTheWorker() {
    var mapper=mock(RunStartMapper.class);
    var recovery=recovery(mapper);
    var digest=SampleRound.hash("checkpoint layout");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var gate=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,Gate.DRAINING,3);
    var replacement=new WorkerPreparation.IdentityProof("worker-b","session-b",digest);
    when(mapper.gate(run)).thenReturn(gate);

    var denied=assertThrows(RunStartException.class,() -> recovery.begin(run,"recovery",3,replacement));
    assertEquals("SAMPLE_RECOVERY_TERMINATION_CHANGED",denied.code());
    verify(mapper).sampleTermination(run);
    verify(mapper,never()).fenceSampleGate(gate);
  }

  @Test void aPersistedRunningRecoveryWithoutATerminationFieldStillAcceptsItsOriginalContext() {
    var mapper=mock(RunStartMapper.class);
    var recovery=recovery(mapper);
    var digest=SampleRound.hash("original layout");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var original=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,Gate.RUNNING,2);
    var fenced=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,Gate.RECOVERING,3);
    var old=new WorkerCommand("operation","old-command","worker-a","session-a",digest,digest,
        WorkerPreparation.Receipt.OPERATORS_PREPARED,null,null);
    String legacy=WorkerPreparationCodec.write(Map.of("authority",new Snapshot(original,List.of()),"workerCommand",old));
    var decision=new SampleRecovery.Decision("operation","takeover",2,"old-command","session-a",legacy,
        "new-command","worker-b","session-b",digest,digest,digest,0,digest,0,SampleRecovery.FENCED);
    when(mapper.sampleRecovery(run,"takeover")).thenReturn(decision);
    when(mapper.gate(run)).thenReturn(fenced);
    when(mapper.worker(run)).thenReturn(old);

    var denied=assertThrows(RunStartException.class,() -> recovery.activate(run,"takeover",null,null));
    assertEquals("RUN_REFERENCES_PENDING",denied.code());
    verify(mapper).sampleTermination(run);
  }

  @Test void theRecoveredGateStillRequiresItsOriginalPauseIdentityAndCutoff() {
    var mapper=mock(RunStartMapper.class);
    var pauses=new MyBatisSamplePause(mapper,new MyBatisSampleExecution(mapper,new MyBatisSampleIngress(mapper)));
    var digest=SampleRound.hash("pause prefix");
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var original=new Gate("operation","run","scope","gate","old-command","worker-a","session-a",digest,Gate.PAUSING,3);
    var target=new Gate("operation","run","scope","gate","new-command","worker-b","session-b",digest,Gate.PAUSED,6);
    var decision=new SamplePause.Decision("operation","pause",2,4,3,2,digest,SamplePause.Phase.PAUSING);
    var paused=new SamplePause.Decision("operation","pause",2,4,3,3,digest,SamplePause.Phase.PAUSED);
    var previousWorker=new WorkerCommand("operation","old-command","worker-a","session-a",digest,digest,
        WorkerPreparation.Receipt.OPERATORS_PREPARED,null,null);
    var proof=WorkerPreparationCodec.write(new MyBatisSampleRecovery.PriorAuthority(new Snapshot(original,List.of()),
        previousWorker,null,decision,null,null));
    var recovery=new SampleRecovery.Decision("operation","takeover",3,"old-command","session-a",proof,
        "new-command","worker-b","session-b",digest,digest,digest,2,digest,4,SampleRecovery.ACTIVE);
    when(mapper.activeSampleRecovery(run,"new-command")).thenReturn(recovery);
    when(mapper.activeSamplePause(run)).thenReturn(paused,new SamplePause.Decision("operation","other-pause",2,4,3,3,
        digest,SamplePause.Phase.PAUSED));

    assertEquals(paused,pauses.active(run,target));
    assertEquals("SAMPLE_PAUSE_AUTHORITY_CHANGED",assertThrows(RunStartException.class,()->pauses.active(run,target)).code());
  }

  @Test void aValidDelayedResultFromThePriorSessionCannotCommitThroughTheNewOwner() {
    var mapper=mock(RunStartMapper.class);
    var execution=new MyBatisSampleExecution(mapper,new MyBatisSampleIngress(mapper));
    var run=new Row("operation","tenant","org","space","actor","service","request","task","graph","1",null,
        "run","scope",Phase.PREPARED,null,null,null,null);
    var oldDigest=SampleRound.hash("old worker");
    var newDigest=SampleRound.hash("replacement worker");
    var gate=new Gate("operation","run","scope","gate","new-command","worker-b","session-b",newDigest,Gate.RUNNING,4);
    var owner=new Assignment("operation","stage","device-unit","replica-b","worker-b","session-b","new-permit",2,3,
        "child-branch",Assignment.ARMED);
    when(mapper.sampleExecution(run)).thenReturn(new SampleExecution.Binding("operation","gate","stage","device-unit",
        "sink","capture",newDigest,"exchange"));
    var old=new SampleRound.Work("old-command","session-a","run",oldDigest,oldDigest,"stage","device-unit","old-permit",
        "parent-branch",1,4,"delivery",SampleRound.hash("{}"),"{}",0);
    var delayed=SampleRound.Result.of(old,List.of());
    delayed.require(old);

    var permit=new SampleExecution.CommitPermit(old.digest(),10_000);
    var denied=assertThrows(RunStartException.class,() -> execution.commit(run,new Snapshot(gate,List.of(owner)),old,delayed,permit));
    assertEquals("SAMPLE_EXECUTION_AUTHORITY_STALE",denied.code());
    verify(mapper).sampleExecution(run);
    verifyNoMoreInteractions(mapper);
  }

  private static MyBatisSampleRecovery recovery(RunStartMapper mapper) {
    var execution=new MyBatisSampleExecution(mapper,new MyBatisSampleIngress(mapper));
    return new MyBatisSampleRecovery(mapper,execution,new MyBatisSamplePause(mapper,execution));
  }
}
