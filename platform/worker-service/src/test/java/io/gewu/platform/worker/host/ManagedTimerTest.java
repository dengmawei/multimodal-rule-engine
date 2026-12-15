package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.plan.ExecutionFrame.TimerAction;
import io.gewu.platform.plan.ExecutionFrame.WatermarkStep;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ManagedTimerTest {
  private static final Identity NODE = new Identity("statistics");
  private static final Identity TIMER = new Identity("window-60");
  private static final TimestampValue DUE = new TimestampValue(60, 0);

  @Test void cancelAndReregisterKeepsARealTombstoneAndRejectsTheOldCandidateAfterRecovery() {
    var work = new ManagedTimerService(ManagedTimerService.Snapshot.empty());
    var first = work.register(NODE, TIMER, DUE, PublicValue.NullValue.INSTANCE);
    assertEquals(first, work.register(NODE, TIMER, DUE, PublicValue.NullValue.INSTANCE));
    assertTrue(work.cancel(NODE, TIMER));
    assertTrue(work.nextDue(DUE).isEmpty());

    var restored = new ManagedTimerService(work.snapshot());
    var second = restored.register(NODE, TIMER, DUE, null);
    assertEquals(2, second.generation());
    assertThrows(IllegalStateException.class, () -> restored.consume(first, DUE));
    assertTrue(restored.nextDue(new TimestampValue(59, 999_000_000)).isEmpty());
    assertEquals(second, restored.nextDue(DUE).orElseThrow());
    restored.consume(second, DUE);
    assertEquals(TimerAction.CONSUME, restored.changes().get(1).action());
    assertTrue(restored.nextDue(DUE).isEmpty());
  }

  @Test void watermarkResumeDoesNotRepeatCallbackOrPublishBeforeAllDueTimers() {
    var durable = UnitTimeProgress.begin(null, DUE);
    assertEquals(WatermarkStep.CALLBACK_PENDING, durable.step());
    var callbackCompleted = UnitTimeProgress.afterCallback(durable, DUE);
    assertEquals(callbackCompleted, UnitTimeProgress.begin(callbackCompleted, DUE));
    assertThrows(IllegalStateException.class, () -> UnitTimeProgress.afterCallback(callbackCompleted, DUE));

    var timers = new ManagedTimerService(ManagedTimerService.Snapshot.empty());
    var timer = timers.register(NODE, TIMER, DUE, new PublicValue.TextValue("window"));
    assertThrows(IllegalStateException.class, () -> UnitTimeProgress.publish(callbackCompleted, DUE, timers));
    timers.consume(timer, DUE);
    var published = UnitTimeProgress.publish(callbackCompleted, DUE, timers);
    assertEquals(DUE, published.published());
    assertNull(published.pending());
    assertEquals(WatermarkStep.NONE, published.step());
  }
}
