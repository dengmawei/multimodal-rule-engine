package io.gewu.platform.worker.commit;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.commit.DeliveryJournal.*;
import io.gewu.platform.worker.delivery.*;
import java.io.IOException;
import java.util.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

/** 使用既有固定向量隔离注入中断。只检查预留、持有、出网、结算的顺序，不作为接收方实收。 */
class GuardedSendTest extends TargetFixture implements TargetDelivery.GuardedSend, DeliveryEndpoint {
  private DeliveryJournal log;
  private Anchor held;
  private int holds;
  private int writes;
  private int lookups;
  private boolean lost;
  private boolean crash;
  private boolean stopBeforeConfirm;

  GuardedSendTest() throws IOException {}

  private TargetDelivery open(long epoch) {
    log = journal(epoch);
    return new TargetDelivery(log, this, many, Map.of(left,
        new TargetDelivery.Route(new Other(), one, many), right, new TargetDelivery.Route(this, one, many)));
  }

  private class Other implements DeliveryEndpoint {
    @Override public ResultDelivery.Target target() { return GuardedSendTest.this.target(left); }
    @Override public Evidence write(Responsibility item, RuntimeDelivery attempt, byte[] body, Runnable authorize) {
      throw new AssertionError();
    }
    @Override public Evidence lookup(Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
      throw new AssertionError();
    }
  }

  @Override public ResultDelivery.Target target() { return target(right); }

  @Override public void beforeSend(Binding binding, RuntimeDelivery attempt, Anchor reserved) {
    assertEquals(right, binding);
    assertEquals(b, attempt);
    assertEquals(log.anchor(), reserved);
    assertEquals(Kind.RESERVE, events.get(events.size() - 1).kind());
    assertEquals(List.of(new Attempt(b, null)), log.item(b.effectId()).attempts());
    assertEquals(0, writes);
    assertNull(held);
    held = reserved;
    holds++;
    if (lost) throw new IllegalStateException("HOLD_RESPONSE_LOST");
    if (crash) writer = false;
  }

  @Override public Evidence write(Responsibility item, RuntimeDelivery attempt, byte[] body, Runnable authorize) {
    authorize.run();
    assertEquals(held, log.anchor());
    assertEquals(b, attempt);
    writes++;
    if (stopBeforeConfirm) writer = false;
    return new Evidence(CONFIRMED, queried.confirmation().receiptId());
  }

  @Override public Evidence lookup(Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
    authorize.run();
    assertEquals(b, attempt);
    lookups++;
    return writes == 0 ? new Evidence(UNKNOWN, null) : new Evidence(CONFIRMED, queried.confirmation().receiptId());
  }

  @Test void noCandidateOrFailedReservationNeverAcquiresAnIndependentHold() {
    var lane = open(1);
    try (var ignored = log) {
      assertTrue(lane.poll(right, SEND).isEmpty());
      assertTrue(lane.poll(right, LOOKUP).isEmpty());
      lane.scan(original);
      loseReservation = true;
      assertThrows(IllegalStateException.class, () -> lane.poll(right, SEND));
      assertEquals(0, holds);
      assertEquals(0, writes);
    }
  }

  @Test void aMatchingOlderCheckpointCannotProveThatTheAttemptTailIsIntact() {
    Anchor stale;
    List<Event> prefix;
    var lane = open(1);
    try (var ignored = log) {
      lane.scan(original);
      stale = log.anchor();
      prefix = List.copyOf(events);
      lane.poll(right, SEND).orElseThrow();
      assertEquals(1, writes);
      assertEquals(stale.sequence() + 1, held.sequence());
    }
    // 仅旧锚点会放行缺少 RESERVE 的完整旧前缀。不可用它来恢复外发。
    try (var old = reopen(prefix, stale)) {
      assertTrue(old.item(b.effectId()).attempts().isEmpty());
    }
    for (var missing : List.of(prefix, List.<Event>of())) {
      assertEquals("DELIVERY_ANCHOR_MISSING", assertThrows(IllegalStateException.class,
          () -> reopen(missing, held)).getMessage());
    }
    var wrong = new Anchor(held.sequence(), stale.digest(), held.scanned(), null, held.releaseThrough());
    assertEquals("DELIVERY_ANCHOR_MISMATCH", assertThrows(IllegalStateException.class,
        () -> reopen(events, wrong)).getMessage());
    assertEquals(1, writes);
  }

  private DeliveryJournal reopen(List<Event> prefix, Anchor required) {
    return new DeliveryJournal(start, 2, this, new Log() {
      @Override public void fenceAndReplay(java.util.function.Consumer<Event> reader) { prefix.forEach(reader); }
      @Override public void append(Event event, Runnable recheck) { recheck.run(); }
      @Override public void close() {}
    }, required);
  }

  @Test void lostHoldReplyCanOnlyQueryTheReservedAttempt() {
    lost = true;
    interrupted("HOLD_RESPONSE_LOST");
  }

  @Test void stoppedAfterHoldBeforeWriteCannotUseTheOldLease() {
    crash = true;
    interrupted("FENCED");
  }

  @Test void observedReceiptBeforeConfirmIsStillUnknownToTheNewOwner() {
    stopBeforeConfirm = true;
    interrupted("FENCED");
  }

  private void interrupted(String reason) {
    var lane = open(1);
    try (var ignored = log) {
      lane.scan(original);
      assertEquals(reason, assertThrows(IllegalStateException.class, () -> lane.poll(right, SEND)).getMessage());
      assertEquals(1, lane.status(right).unknown());
      assertEquals(stopBeforeConfirm ? 1 : 0, writes);
      assertEquals(1, holds);
      writer = false;
      assertThrows(IllegalStateException.class, () -> log.reconcile(queried));
      assertNull(log.item(b.effectId()).attempts().get(0).delivery().confirmation());
    }
    writer = true;
    var next = open(2);
    try (var ignored = log) {
      assertTrue(next.poll(right, SEND).isEmpty());
      var result = next.poll(right, LOOKUP).orElseThrow();
      assertEquals(b, result.attempt());
      assertEquals(stopBeforeConfirm ? CONFIRMED : UNKNOWN, result.evidence().finding());
      assertTrue(next.poll(right, SEND).isEmpty());
      assertEquals(1, holds);
      assertEquals(1, lookups);
      assertEquals(stopBeforeConfirm ? 1 : 0, writes);
      assertEquals(stopBeforeConfirm ? 1 : 0, next.status(right).confirmed());
    }
  }
}
