package io.gewu.platform.control.application;

import static org.mockito.Mockito.*;

import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.TimeDelivery;
import io.gewu.platform.control.domain.TimeDelivery.State;
import org.junit.jupiter.api.Test;

class TimeDeliveryDrainTest {
  private final RunStartStore store = mock(RunStartStore.class);
  private final TimeReceiptSink sink = mock(TimeReceiptSink.class);
  private final Actor actor = mock(Actor.class);
  private final Row row = mock(Row.class);
  private final SampleDelivery.Target target = new SampleDelivery.Target("target", "sha256:" + "a".repeat(64));
  private final TimeDeliveryCoordinator coordinator =
      new TimeDeliveryCoordinator(store, mock(RunPreparationAuthority.class), sink);

  TimeDeliveryDrainTest() {
    when(sink.target()).thenReturn(target);
  }

  @Test
  void drainsMoreThanOneEffectInOrderWithinTheStepBudget() {
    String first = "effect-first";
    String second = "effect-second";
    var firstObserved = expectSend(first);
    var secondObserved = expectSend(second);
    var firstReceipt = receipt(firstObserved);
    when(store.claimKafkaDelivery(actor, row, target)).thenReturn(
        claimed(first), new TimeDelivery.Reservation(firstObserved, false), claimed(second));
    when(sink.query(firstObserved)).thenReturn(firstReceipt);
    when(store.observeTimeDelivery(actor, row, firstObserved, firstReceipt, true))
        .thenReturn(work(first, State.ACKNOWLEDGED).effect().progress());

    coordinator.drainKafka(actor, row, 3);

    var order = inOrder(store, sink);
    order.verify(store).claimKafkaDelivery(actor, row, target);
    order.verify(sink).put(work(first, State.UNKNOWN));
    order.verify(sink).query(firstObserved);
    order.verify(store).observeTimeDelivery(actor, row, firstObserved, firstReceipt, true);
    order.verify(sink).put(work(second, State.UNKNOWN));
    verify(store, times(3)).claimKafkaDelivery(actor, row, target);
    verify(sink, never()).query(secondObserved);
  }

  @Test
  void unavailableReadbackYieldsWithoutSendingOrOvertakingTheFirstEffect() {
    String first = "effect-first";
    var observed = work(first, State.TARGET_OBSERVED);
    when(store.claimKafkaDelivery(actor, row, target)).thenReturn(new TimeDelivery.Reservation(observed, false));
    when(sink.query(observed)).thenThrow(new TimeReceiptSink.Unavailable());

    coordinator.drainKafka(actor, row, 16);

    verify(sink).query(observed);
    verify(sink, never()).put(any());
    verify(store).claimKafkaDelivery(actor, row, target);
  }

  @Test
  void aLostSendReplyYieldsAndNextDrainLooksUpTheOriginalEffect() {
    String first = "effect-first";
    var observed = expectSend(first);
    var unknown = work(first, State.UNKNOWN);
    when(store.claimKafkaDelivery(actor, row, target)).thenReturn(claimed(first), new TimeDelivery.Reservation(unknown, false));
    when(sink.put(unknown)).thenThrow(new TimeReceiptSink.Unavailable());
    var receipt = receipt(observed);
    when(sink.query(unknown)).thenReturn(receipt);
    when(store.observeTimeDelivery(actor, row, unknown, receipt, false)).thenReturn(observed.effect().progress());

    coordinator.drainKafka(actor, row, 16);
    verify(sink, never()).query(any());
    coordinator.drainKafka(actor, row, 1);

    var order = inOrder(store, sink);
    order.verify(sink).put(unknown);
    order.verify(sink).query(unknown);
    order.verify(store).observeTimeDelivery(actor, row, unknown, receipt, false);
  }

  @Test
  void kafkaDrainDoesNotOpenSeparateManualAuthorizationAndReservationTransactions() {
    String first = "effect-first";
    expectSend(first);
    when(store.claimKafkaDelivery(actor, row, target)).thenReturn(claimed(first));

    coordinator.drainKafka(actor, row, 1);

    verify(sink).put(work(first, State.UNKNOWN));
    verify(store, never()).authorizeTimeDelivery(actor, row, first);
    verify(store, never()).reserveTimeDelivery(eq(actor), eq(row), any());
  }

  private TimeDelivery.Work expectSend(String id) {
    var unknown = work(id, State.UNKNOWN);
    var observed = work(id, State.TARGET_OBSERVED);
    var receipt = receipt(observed);
    when(sink.put(unknown)).thenReturn(receipt);
    when(store.observeTimeDelivery(actor, row, unknown, receipt, false)).thenReturn(observed.effect().progress());
    return observed;
  }

  private TimeDelivery.Reservation claimed(String id) {
    return new TimeDelivery.Reservation(work(id, State.UNKNOWN), true);
  }

  private TimeDelivery.Work work(String id, State state) {
    String payload = "{\"event\":true}";
    String receipt = state == State.TARGET_OBSERVED || state == State.ACKNOWLEDGED ? "receipt-" + id : null;
    var binding = new TimeDelivery.Binding("operation", "scope", "plan", target.targetId(), target.targetDigest());
    var effect = new TimeDelivery.Effect("operation", id, "stage", "unit", 3L, "frame", SampleDelivery.hash(payload),
        state, "attempt", 1, 5_000L, receipt);
    return new TimeDelivery.Work(binding, effect, payload);
  }

  private SampleDelivery.Receipt receipt(TimeDelivery.Work work) {
    return new SampleDelivery.Receipt(target.targetId(), work.effect().effectId(),
        work.effect().payloadDigest(), work.effect().receiptId());
  }
}
