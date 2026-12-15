package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.TimeDeliveryCoordinator;
import io.gewu.platform.control.application.TimeReceiptSink;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.TimeDelivery;
import org.junit.jupiter.api.Test;

class TimeDeliveryCoordinatorTest {
  private final RunStartStore store = mock(RunStartStore.class);
  private final RunPreparationAuthority authority = mock(RunPreparationAuthority.class);
  private final TimeReceiptSink sink = mock(TimeReceiptSink.class);
  private final Actor actor = mock(Actor.class);
  private final Row row = mock(Row.class);
  private final SampleDelivery.Target target = new SampleDelivery.Target("target", "sha256:" + "a".repeat(64));
  private final String effectId = "effect-" + "b".repeat(64);
  private final String payload = "{\"event\":true}";
  private final SampleDelivery.Receipt receipt = new SampleDelivery.Receipt("target", effectId,
      SampleDelivery.hash(payload), "receipt");

  TimeDeliveryCoordinatorTest() {
    when(authority.authorize("bearer", "space")).thenReturn(actor);
    when(store.find(actor, "request")).thenReturn(row);
    when(sink.target()).thenReturn(target);
  }

  @Test
  void unknownFirstQueriesSameEffectAndSeparatesReceiptObservationFromProtection() {
    var unknown = work(TimeDelivery.State.UNKNOWN, null);
    var observed = work(TimeDelivery.State.TARGET_OBSERVED, "receipt");
    var ack = work(TimeDelivery.State.ACKNOWLEDGED, "receipt");
    when(store.authorizeTimeDelivery(actor, row, effectId)).thenReturn(unknown, observed, ack);
    when(sink.query(unknown)).thenReturn(receipt);
    when(sink.query(observed)).thenReturn(receipt);
    when(store.observeTimeDelivery(actor, row, unknown, receipt, false)).thenReturn(observed.effect().progress());
    when(store.observeTimeDelivery(actor, row, observed, receipt, true)).thenReturn(ack.effect().progress());

    var coordinator = new TimeDeliveryCoordinator(store, authority, sink);
    assertEquals(TimeDelivery.State.TARGET_OBSERVED, coordinator.advance("bearer", "space", "request", effectId).state());
    var replacement = new TimeDeliveryCoordinator(store, authority, sink);
    assertEquals(TimeDelivery.State.ACKNOWLEDGED, replacement.advance("bearer", "space", "request", effectId).state());
    assertEquals("receipt", replacement.advance("bearer", "space", "request", effectId).receiptId());
    verify(sink, never()).put(any());
    verify(store, never()).reserveTimeDelivery(eq(actor), eq(row), any());
  }

  @Test
  void unconfirmedOrAbsentReadbackAfterLocalObservationKeepsOriginalResponsibility() {
    var observed = work(TimeDelivery.State.TARGET_OBSERVED, "receipt");
    when(store.authorizeTimeDelivery(actor, row, effectId)).thenReturn(observed);
    when(sink.query(observed)).thenThrow(new TimeReceiptSink.Unavailable()).thenReturn(null);

    var coordinator = new TimeDeliveryCoordinator(store, authority, sink);
    assertEquals(observed.effect().progress(), coordinator.advance("bearer", "space", "request", effectId));
    assertEquals(observed.effect().progress(), coordinator.advance("bearer", "space", "request", effectId));
    verify(sink, never()).put(any());
    verify(store, never()).observeTimeDelivery(eq(actor), eq(row), any(), any(), anyBoolean());
  }

  @Test
  void firstSendOccursOnlyAfterUnknownIsPersistedAndLostReplyPreservesAttempt() {
    var pending = work(TimeDelivery.State.PENDING, null);
    var unknown = work(TimeDelivery.State.UNKNOWN, null);
    when(store.authorizeTimeDelivery(actor, row, effectId)).thenReturn(pending);
    when(store.reserveTimeDelivery(actor, row, pending)).thenReturn(new TimeDelivery.Reservation(unknown, true));
    when(sink.put(unknown)).thenThrow(new TimeReceiptSink.Unavailable());

    var result = new TimeDeliveryCoordinator(store, authority, sink).advance("bearer", "space", "request", effectId);
    assertEquals(unknown.effect().progress(), result);
    var ordering = inOrder(store, sink);
    ordering.verify(store).reserveTimeDelivery(actor, row, pending);
    ordering.verify(sink).put(unknown);
  }

  @Test
  void unknownTargetCannotBeResentWithoutAuthoritativeAbsenceAndAReservation() {
    var unknown = work(TimeDelivery.State.UNKNOWN, null);
    when(store.authorizeTimeDelivery(actor, row, effectId)).thenReturn(unknown);
    when(sink.query(unknown)).thenThrow(new TimeReceiptSink.Unavailable()).thenReturn(null);
    when(store.reserveTimeDelivery(actor, row, unknown)).thenReturn(new TimeDelivery.Reservation(unknown, false));

    var coordinator = new TimeDeliveryCoordinator(store, authority, sink);
    assertEquals(unknown.effect().progress(), coordinator.advance("bearer", "space", "request", effectId));
    verify(store, never()).reserveTimeDelivery(eq(actor), eq(row), any());
    assertEquals(unknown.effect().progress(), coordinator.advance("bearer", "space", "request", effectId));
    verify(store).reserveTimeDelivery(actor, row, unknown);
    verify(sink, never()).put(any());
  }

  private TimeDelivery.Work work(TimeDelivery.State state, String receiptId) {
    var binding = new TimeDelivery.Binding("operation", "scope", "plan", target.targetId(), target.targetDigest());
    var effect = new TimeDelivery.Effect("operation", effectId, "stage", "unit", 3L, "frame", SampleDelivery.hash(payload),
        state, "attempt", 1, 5_000L, receiptId);
    return new TimeDelivery.Work(binding, effect, payload);
  }
}
