package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.DispatchRoute;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.WorkerCommand;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.StageReplica;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.control.domain.TimeExecution;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.sdk.NodeRequirements;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TimeWorkerRoutingTest {
  private final RunStartStore store = mock(RunStartStore.class);
  private final WorkerPreparationAuthority worker = mock(WorkerPreparationAuthority.class);
  private final RunStartCoordinator coordinator = new RunStartCoordinator(store, null, null, worker);
  private final Actor actor = mock(Actor.class);
  private final Row run = mock(Row.class);
  private final PackageDigest digest = PackageDigest.ofBytes(new byte[]{1});

  @Test
  void lateIssuedWorkDoesNotReachTheWorkerAfterItsUnitChangedOwner() {
    var old = new Assignment("operation", "stage", "unit-d42", "replica-a", "worker-a",
        "session-a", "permit-a", 1, 1, "branch-a", Assignment.ARMED);
    var replacement = new Assignment("operation", "stage", "unit-d42", "replica-b", "worker-b",
        "session-b", "permit-b", 2, 2, "branch-b", Assignment.ARMED);
    issued(old, replacement);

    assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE",
        assertThrows(RunStartException.class, () -> coordinator.advanceTime(actor, run)).code());
    verify(worker, never()).executeTime(any());
  }

  @Test
  void anotherStageCannotStandInForTheStageThatIssuedTheUnitWork() {
    var authority = new Assignment("operation", "stage", "unit-d42", "replica-a", "worker-a",
        "session-a", "permit-a", 1, 1, "branch-a", Assignment.ARMED);
    var unrelated = new Assignment("operation", "other-stage", "unit-d42", "replica-a", "worker-a",
        "session-a", "permit-a", 1, 1, "branch-a", Assignment.ARMED);
    issued(authority, unrelated);

    assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE",
        assertThrows(RunStartException.class, () -> coordinator.advanceTime(actor, run)).code());
    verify(worker, never()).executeTime(any());
  }

  @Test
  void aMovedUnitUsesTheReadyReplicaRatherThanTheOriginalWorkersCommand() {
    var owner = new Assignment("operation", "stage", "unit-d42", "replica-b", "worker-b",
        "session-b", "permit-b", 2, 2, "branch-b", Assignment.ARMED);
    var work = issued(owner, owner);
    var target = mock(WorkerPreparationAuthority.class);
    var replica = new StageReplica("operation", "placement", "stage", owner.replicaId(), owner.workerId(),
        owner.sessionId(), digest.value(), "command-b", digest.value(), digest.value(), StageReplica.State.READY);
    when(store.stageReplicaForUnit(actor, run, owner)).thenReturn(replica);
    var dispatch = new TimeExecutionWork.Dispatch(replica.commandId(), replica.sessionId(), replica.commandDigest(),
        replica.layoutDigest(), work);
    var candidate = mock(ExecutionFrame.class);
    when(target.executeTime(dispatch)).thenReturn(candidate);
    var routed = new RunStartCoordinator(store, null, null, worker, null, null, true, false, false,
        new StageReplicaDriver(store, java.util.Map.of("worker-b", target)));

    assertNotNull(routed.advanceTime(actor, run));
    verify(worker, never()).executeTime(any());
    verify(target).executeTime(dispatch);
  }

  @Test
  void kafkaSkipsOnlyFramesKnownToHaveNoBusinessData() {
    var owner = new Assignment("operation", "stage", "unit-d42", "replica-a", "worker-a",
        "session-a", "permit-a", 1, 1, "branch-a", Assignment.ARMED);
    issued(owner, owner);
    var frame = mock(ExecutionFrame.class);
    var watermark = mock(ExecutionFrame.Emission.class);
    var data = mock(ExecutionFrame.Emission.class);
    var end = mock(ExecutionFrame.Emission.class);
    when(watermark.kind()).thenReturn(ExecutionFrame.OutputKind.WATERMARK);
    when(data.kind()).thenReturn(ExecutionFrame.OutputKind.DATA);
    when(end.kind()).thenReturn(ExecutionFrame.OutputKind.INPUT_END);
    when(worker.executeTime(any())).thenReturn(frame);
    when(frame.outputs()).thenReturn(List.of(watermark), List.of(data, end));

    assertFalse(coordinator.advanceTimeWithOutputHint(actor, run).mayEmitBusinessData());
    assertTrue(coordinator.advanceTimeWithOutputHint(actor, run).mayEmitBusinessData());
    verify(store, never()).readInitialAuthority(actor, run);
    verify(store, never()).worker(actor, run);
  }

  @Test
  void aRestoredFrameReferenceKeepsCaptureEligibleWithoutReadingTheWorker() {
    var committed = new TimeExecution.Confirmation(mock(ExecutionRound.Binding.class),
        mock(ExecutionRound.FrameRef.class));
    when(store.issueTimeFrame(actor, run)).thenReturn(new TimeExecution.Issued(null, null, false, committed));

    var advance = coordinator.advanceTimeWithOutputHint(actor, run);

    assertEquals("AWAITING_CONFIRMATION", advance.result().state());
    assertEquals(committed.frame(), advance.result().receipt().frame());
    assertTrue(advance.mayEmitBusinessData());
    verify(worker, never()).executeTime(any());
  }

  private TimeExecutionWork issued(Assignment issuing, Assignment visible) {
    when(run.operationId()).thenReturn("operation");
    when(run.runId()).thenReturn("run");
    when(run.runScope()).thenReturn("scope");
    when(run.runSpecFingerprint()).thenReturn(digest.value());
    var binding = new ExecutionRound.Binding(new Identity("run"), new Identity("scope"),
        new Identity(issuing.stageId()), new Identity(issuing.unitId()), new Identity(issuing.commitBranchId()),
        issuing.ownerEpoch(), new Identity(issuing.permitId()), digest, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1);
    var round = mock(ExecutionRound.class);
    when(round.binding()).thenReturn(binding);
    var work = mock(TimeExecutionWork.class);
    when(work.round()).thenReturn(round);
    var issued = mock(TimeExecution.Issued.class);
    when(issued.work()).thenReturn(work);
    when(store.issueTimeFrame(actor, run)).thenReturn(issued);
    var gate = new Gate("operation", "run", "scope", "decision", "command-a", "worker-a", "session-a",
        digest.value(), Gate.RUNNING, 1);
    var authority = new Snapshot(gate, List.of(visible));
    var command = new WorkerCommand("operation", "command-a", "worker-a", "session-a", digest.value(),
        digest.value(), "OPERATORS_PREPARED", null, null);
    when(store.readTimeDispatchRoute(actor, run, binding)).thenAnswer(ignored -> {
      var owner = authority.requireArmedUnit(run, binding);
      return new DispatchRoute(gate, owner, gate.usesInitialWorker(owner) ? command : null);
    });
    return work;
  }
}
