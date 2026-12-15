package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.persistence.DebugSessionMapper;
import io.gewu.platform.plan.ExecutionRound.*;
import io.gewu.platform.sdk.NodeRequirements;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DebugTimeDrainTest {
  private final RunStartStore store=mock(RunStartStore.class);
  private final RunStartCoordinator runs=mock(RunStartCoordinator.class);
  private final DebugSessionMapper db=mock(DebugSessionMapper.class);
  private final DebugTimeDrain driver=new DebugTimeDrain(db,runs,store);
  private final Actor actor=mock(Actor.class);
  private final Row run=mock(Row.class);
  private final DebugSessionMapper.Session session=mock(DebugSessionMapper.Session.class);

  private static TimeExecution.Confirmation proof(String unit,long seq) {
    var id = new Identity(unit);
    var hash = PackageDigest.ofBytes(new byte[]{1});
    var binding = new Binding(new Identity("run"),new Identity("scope"),new Identity("stage"),id,id,1,id,hash,NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1);
    var frame = new FrameRef(binding.runScope(),binding.stageId(),id,id,seq,hash);
    return new TimeExecution.Confirmation(binding,frame);
  }

  private static TimeExecution.Advance next(TimeExecution.Confirmation proof) {
    return new TimeExecution.Advance("COMMITTED",proof.binding(),new TimeExecution.Receipt(proof.frame(),false));
  }

  @Test void otherUnitsCanPublishBeforeTheOriginalConfirmedEffectIsCaptured() {
    var a=proof("unit-a",2);
    var b=proof("unit-b",7);
    when(session.sessionId()).thenReturn("session");
    when(runs.advanceTime(actor,run)).thenReturn(next(a),next(b),new TimeExecution.Advance("WAITING",null,null));
    var bConfirmed=new AtomicBoolean();
    when(store.confirmTimeFrame(actor,run,b.binding(),b.frame())).thenAnswer(invocation -> {
      bConfirmed.set(true);
      return new TimeExecution.Receipt(b.frame(),true);
    });
    when(store.captureTimeFrame(actor,run,a)).thenAnswer(invocation -> {
      if (!bConfirmed.get()) throw new RunStartException("TIME_EXECUTION_PROGRESS_DEPENDENCY_PENDING",409);
      return new TimeExecution.CaptureReceipt(a.frame(),1);
    });
    when(db.receipt("session","@capture")).thenReturn(new DebugSessionMapper.Receipt(0,"CAPTURE",null));
    when(store.pendingDebugCaptures(actor,run)).thenReturn(List.of(a));
    when(store.readTimeInput(actor,run)).thenReturn(new InputProgress.View(null,List.of()));

    assertEquals(DebugTimeDrain.Drain.SETTLED,driver.drain(actor,session,run));
    var order=inOrder(store,db);
    order.verify(store).confirmTimeFrame(actor,run,a.binding(),a.frame());
    order.verify(db).capturePending("session");
    order.verify(store).confirmTimeFrame(actor,run,b.binding(),b.frame());
    order.verify(store).captureTimeFrame(actor,run,b);
    order.verify(store).pendingDebugCaptures(actor,run);
    order.verify(store).captureTimeFrame(actor,run,a);
    order.verify(db).captureDrained("session");
  }

  @Test void restartedAwaitingSourceCanAdvanceIntakeWithoutDeclaringTheClockDrained() {
    var a=proof("unit-a",4);
    when(session.sessionId()).thenReturn("session");
    when(runs.advanceTime(actor,run)).thenReturn(new TimeExecution.Advance("WAITING",null,null));
    when(db.receipt("session","@capture")).thenReturn(new DebugSessionMapper.Receipt(0,"CAPTURE",null));
    when(store.pendingDebugCaptures(actor,run)).thenReturn(List.of(a));
    when(store.captureTimeFrame(actor,run,a)).thenThrow(new RunStartException("TIME_EXECUTION_CAPTURE_PREDECESSOR_PENDING",409));
    assertEquals(DebugTimeDrain.Drain.DEPENDENCY, driver.drain(actor,session,run));
    verify(db,never()).captureDrained(anyString());

    // 权威帧不可读仍是故障，应保持原捕获责任，不能将所有 409 都报成依赖等待。
    doThrow(new RunStartException("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH",409))
        .when(store).captureTimeFrame(actor,run,a);
    assertEquals("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH",
        assertThrows(RunStartException.class,() -> driver.drain(actor,session,run)).code());
  }

  @Test void cancellationSettlesTheRealSinkEndOnlyAfterEverySourceEndSettles() {
    var first=mock(InputProgress.Cursor.class);
    var second=mock(InputProgress.Cursor.class);
    when(store.readTimeInput(actor,run)).thenReturn(new InputProgress.View(null,List.of(first,second)));
    when(first.settledMode()).thenReturn(InputProgress.Mode.ENDED);
    when(second.settledMode()).thenReturn(InputProgress.Mode.ACTIVE);
    when(runs.cancelSettledDebug(actor,run)).thenThrow(new RunStartException("DEBUG_EXCHANGE_SETTLEMENT_REQUIRED",409));
    assertEquals("DEBUG_EXCHANGE_SETTLEMENT_REQUIRED",driver.cancelSettled(actor,run,true).waitingFor());
    verify(runs,never()).finishTime(actor,run);

    when(second.settledMode()).thenReturn(InputProgress.Mode.ENDED);
    when(runs.finishTime(actor,run)).thenReturn(run);
    assertEquals(new DebugTimeDrain.Closure(run,null),driver.cancelSettled(actor,run,true));
    verify(runs).finishTime(actor,run);

    doThrow(new RunStartException("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH",409)).when(runs).finishTime(actor,run);
    assertEquals("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH",
        assertThrows(RunStartException.class,() -> driver.cancelSettled(actor,run,true)).code());
  }
}
