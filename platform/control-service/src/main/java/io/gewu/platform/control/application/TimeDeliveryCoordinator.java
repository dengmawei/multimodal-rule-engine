package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.TimeDelivery.Progress;
import io.gewu.platform.control.domain.TimeDelivery.State;
import io.gewu.platform.control.domain.TimeDelivery.Summary;
import io.gewu.platform.control.domain.TimeDelivery.Work;

/** 控制面持有外部交付责任，目标调用在权威行事务之外执行。 */
public final class TimeDeliveryCoordinator {
  private final RunStartStore store;
  private final RunPreparationAuthority authority;
  private final TimeReceiptSink sink;

  public TimeDeliveryCoordinator(RunStartStore store, RunPreparationAuthority authority, TimeReceiptSink sink) {
    this.store = store;
    this.authority = authority;
    this.sink = sink;
  }

  public Summary summary(String bearer, String space, String ref, boolean byOperation) {
    return store.readTimeDeliverySummary(authority.authorizeSampleResults(bearer, space), ref, byOperation);
  }

  public Progress read(String bearer, String space, String ref, boolean byOperation, String effectId) {
    return store.readTimeDelivery(authority.authorizeSampleResults(bearer, space), ref, byOperation, effectId);
  }

  public Progress advance(String bearer, String space, String request, String effectId) {
    var actor = authority.authorize(bearer, space);
    return advance(actor, store.find(actor, request), effectId);
  }

  void drainKafka(Actor actor, Row run, int stepBudget) {
    for (int step = 0; step < stepBudget && !Thread.currentThread().isInterrupted(); step++) {
      var claim = store.claimKafkaDelivery(actor, run, sink == null ? null : sink.target());
      if (claim == null) return;

      var original = claim.work();
      // 只有持久租约提交后才发送。恢复中的队首仍沿查证协议推进。
      var result = claim.putAllowed() ? sendReserved(actor, run, original) : advance(actor, run, original);
      // 每一步从持久队首取件。结果未知或未能确认时让出本轮，保持原效果排在后继之前。
      if (result.state() == State.UNKNOWN || result.state() == original.effect().state()) return;
    }
  }

  private Progress advance(Actor actor, Row run, String effectId) {
    return advance(actor, run, store.authorizeTimeDelivery(actor, run, effectId));
  }

  private Progress advance(Actor actor, Row run, Work original) {
    var current = original.effect();
    if (current.state() == State.ACKNOWLEDGED) return current.progress();
    if (sink == null) throw new RunStartException("TIME_DELIVERY_TARGET_DISABLED", 409);
    if (!original.binding().target().equals(sink.target())) {
      throw new RunStartException("TIME_DELIVERY_TARGET_CHANGED", 409);
    }

    if (current.state() == State.UNKNOWN || current.state() == State.TARGET_OBSERVED) {
      try {
        // 原效果查重先于新尝试。已观察回执只能依靠目标重查升级为受保护确认。
        var receipt = sink.query(original);
        if (receipt != null) {
          return store.observeTimeDelivery(actor, run, original, receipt, current.state() == State.TARGET_OBSERVED);
        }
      } catch (TimeReceiptSink.Unavailable unavailable) {
        return current.progress();
      }
      if (current.state() == State.TARGET_OBSERVED) return current.progress();
    }

    var reservation = store.reserveTimeDelivery(actor, run, original);
    var attempt = reservation.work();
    if (!reservation.putAllowed()) return attempt.effect().progress();
    return sendReserved(actor, run, attempt);
  }

  private Progress sendReserved(Actor actor, Row run, Work attempt) {
    try {
      return store.observeTimeDelivery(actor, run, attempt, sink.put(attempt), false);
    } catch (TimeReceiptSink.Unavailable unavailable) {
      return attempt.effect().progress();
    }
  }
}
