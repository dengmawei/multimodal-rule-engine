package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.AlarmChannel.Start;
import io.gewu.platform.plan.AlarmDeliveryCall;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.AlarmFence.*;
import java.util.*;
import static io.gewu.platform.plan.AlarmDeliveryCall.*;

/** 固定会话的交付回调。控制账负责唯一追加，独立见证只读比对，不从本地日志自封最新。 */
final class AlarmDeliverySession implements Holder {
  private final Start start;
  private final RuntimeJournal source;
  private final RuntimeAccess.Control control;
  private final Scope scope;
  // 仅在本次首次持有后保留原件供比对，不能靠它或待查日志恢复授权。
  private Seal original;
  private Held expected;
  private Mark confirmation;
  private DeliveryJournal log;
  private DeliveryJournal.Binding binding;
  private record Pending(String operation, long sequence, RuntimeDelivery attempt, Mark mark) {}
  private Pending unverified;

  AlarmDeliverySession(Start start, RuntimeJournal source, RuntimeAccess.Control control, Scope scope) {
    this.start = start;
    this.source = source;
    this.control = control;
    this.scope = scope;
  }

  void attach(DeliveryJournal log, DeliveryJournal.Binding binding) {
    if (this.log != null) throw new SecurityException("ALARM_SESSION_CONFLICT");
    this.log = log;
    this.binding = binding;
  }

  /** 首帧前必须由同一活跃会话核实计算空头和空持有。缺证、旧代及重启均不得推定空账。 */
  static void requireFresh(Start start, PackageDigest graph, RuntimeAccess.Control control) {
    var reply = head(start, graph, control, start.deliveryWriter().authority());
    if (reply.status() != Status.EMPTY || reply.candidates() != 0 || reply.notSent() != 0)
      throw new SecurityException("ALARM_HOLDER_REQUIRED");
  }

  private static Reply head(Start start, PackageDigest graph, RuntimeAccess.Control control,
                            RuntimeCommit.Authority owner) {
    var writer = start.deliveryWriter();
    var query = new AlarmDeliveryCall(ORIGINAL, new Identity(UUID.randomUUID().toString()), start.host(),
        start.receipt(), new Identity(start.delivery().requestId()), start.digest(), graph, writer.deliveryEpoch(),
        Owner.of(owner), 0, writer.origin(), null, null, null);
    query.requireSession(start);
    var result = control.alarmDelivery(query);
    result.require(query);
    return result;
  }

  @Override public Optional<Seal> latest(Scope requested, long epoch) {
    if (!scope.equals(requested) || epoch != start.deliveryWriter().deliveryEpoch())
      throw new SecurityException("ALARM_SCOPE_MISMATCH");
    var reply = head(start, scope.graph(), control, source.current());
    var status = expected == null ? Status.EMPTY : confirmation == null ? Status.UNKNOWN : Status.CONFIRMED;
    if (!Objects.equals(expected, reply.latest()) || reply.status() != status
        || confirmation != null && !confirmation.equals(reply.mark()))
      throw new SecurityException("ALARM_SEAL_MISMATCH");
    return Optional.ofNullable(original);
  }

  private AlarmDeliveryCall call(String operation, long sequence, RuntimeDelivery attempt, Mark mark) {
    var call = new AlarmDeliveryCall(operation, new Identity(UUID.randomUUID().toString()), start.host(),
        start.receipt(), new Identity(start.delivery().requestId()), start.digest(), scope.graph(),
        start.deliveryWriter().deliveryEpoch(),
        Owner.of(source.current()), sequence, attempt.committed(), attempt.effectId(), attempt.attemptId(), mark);
    call.requireSession(start);
    return call;
  }

  private Reply send(AlarmDeliveryCall call) {
    var reply = control.alarmDelivery(call);
    reply.require(call);
    return reply;
  }

  private static Mark mark(DeliveryJournal.Anchor anchor) {
    if (anchor.unresolved() != null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    return new Mark(anchor.sequence(), anchor.digest());
  }

  /** RESERVE 已持久化。超时、已有持有或只读查实都不能代替本次事务首次追加的明确答复。 */
  @Override public boolean create(Seal previous, RuntimeDelivery confirmed, Seal next) {
    log.requireWriter();
    if (!latest(next.scope(), next.epoch()).equals(Optional.ofNullable(previous))
        || !log.anchor().equals(next.anchor()) || unverified != null)
      throw new SecurityException("ALARM_SEAL_MISMATCH");
    long sequence = Math.incrementExact(log.progress(binding).confirmed());
    if (previous != null) {
      if (confirmed == null || confirmed.confirmation() == null || sequence <= 1
          || !previous.attempt().reconcile(confirmed).equals(confirmed)
          || send(call(ORIGINAL, sequence - 1, confirmed, null)).status() != Status.CONFIRMED)
        throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    } else if (confirmed != null || sequence != 1) throw new SecurityException("ALARM_SEAL_MISMATCH");

    var hold = call(HOLD, sequence, next.attempt(), mark(next.anchor()));
    unverified = new Pending(HOLD, sequence, next.attempt(), hold.mark());
    var reply = send(hold);
    if (!reply.created()) return false;

    var held = Held.of(sequence, hold.mark(), start.digest(), next.epoch(), next.anchor().scanned(),
        next.anchor().releaseThrough(), next.envelope(), next.attempt());
    var read = send(call(ORIGINAL, sequence, next.attempt(), null));
    if (read.status() != Status.UNKNOWN || !held.equals(reply.latest()) || !held.equals(read.latest())
        || !log.anchor().equals(next.anchor()))
      throw new SecurityException("ALARM_SEAL_MISMATCH");
    original = next;
    expected = held;
    confirmation = null;
    if (!latest(next.scope(), next.epoch()).equals(Optional.of(next)))
      throw new SecurityException("ALARM_SEAL_MISMATCH");
    log.requireWriter();
    unverified = null;
    return true;
  }

  /** 目标应答不能直接确认控制账。只有本地 CONFIRM 已提交才通知控制端独立查证，包括最后一笔。 */
  void confirmed(RuntimeDelivery attempt) {
    var items = log.item(attempt.effectId()).attempts();
    if (items.size() != 1 || items.get(0).exclusionProof() != null
        || attempt.reconcile(items.get(0).delivery()).confirmation() == null)
      throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    long sequence = log.progress(binding).confirmed();
    var anchor = mark(log.anchor());
    unverified = new Pending(CONFIRM, sequence, attempt, anchor);
    log.requireWriter();
    var reply = send(call(CONFIRM, sequence, attempt, anchor));
    if (expected == null || !expected.equals(reply.latest()) || sequence != expected.sequence())
      throw new SecurityException("ALARM_SEAL_MISMATCH");
    confirmation = anchor;
    unverified = null;
  }

  /** 以原计算头对账。末次确认也必须出现在控制账，不能只看本地队列已归还的额度。 */
  void requireComplete(RuntimeCommit.Boundary compute, long confirmed) {
    var reply = head(start, scope.graph(), control, source.current());
    if (unverified != null || !compute.equals(reply.compute()) || !Objects.equals(expected, reply.latest())
        || reply.candidates() != 0 || reply.notSent() != 0 || reply.unknown() != 0 || reply.confirmed() != confirmed
        || !Objects.equals(confirmation, reply.mark()))
      throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
  }

  /** 上一笔答复丢失时只查原号。即使查实此前持有，也不得把查证答复转成发出权。 */
  boolean reconcileOnly() {
    var pending = unverified;
    if (pending == null) return false;
    log.requireWriter();
    var reply = send(call(ORIGINAL, pending.sequence(), pending.attempt(), null));
    if (!CONFIRM.equals(pending.operation()) || reply.status() != Status.CONFIRMED
        || !pending.mark().equals(reply.mark()) || expected == null || !expected.equals(reply.latest()))
      throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    confirmation = pending.mark();
    unverified = null;
    // 本轮仅补查确认。下一次独立调度还须重新核权。
    return true;
  }
}
