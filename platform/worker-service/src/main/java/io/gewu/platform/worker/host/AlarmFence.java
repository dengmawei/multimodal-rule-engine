package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.worker.commit.*;
import java.util.*;

/** 独立持有点不从待查日志反推。正式控制端尚未接入，缺少权威持有者时禁止进入交付。 */
final class AlarmFence {
  record Scope(Boundary origin, PackageDigest graph, Identity group, ExecutionPlan.HttpReceipt target,
               PackageDigest endpoint) {
    Scope {
      List.of(origin, graph, group, target, endpoint);
      if (origin.commitSeq() != 0 || !origin.partition().stageId().value().equals("sustained-alarm")
          || !origin.partition().partitionId().value().equals("p0"))
        throw new SecurityException("ALARM_DELIVERY_DENIED");
    }
  }
  record Seal(Scope scope, long epoch, DeliveryJournal.Anchor anchor, RuntimeDelivery attempt, Identity envelope) {
    Seal {
      List.of(scope, anchor, attempt, envelope);
      if (epoch <= 0 || attempt.confirmation() != null || attempt.attemptNo() != 1
          || !scope.origin().partition().equals(attempt.committed().partition())
          || !scope.target().targetId().equals(attempt.target().targetId())
          || !scope.target().bindingRevision().equals(attempt.target().bindingVersion())
          || !scope.origin().partition().equals(anchor.scanned().partition())
          || anchor.scanned().commitSeq() < attempt.committed().commitSeq() || anchor.unresolved() != null)
        throw new SecurityException("ALARM_SEAL_MISMATCH");
    }
  }
  interface Holder {
    /** 仅权威确认从未持有可返回空。缺权、未决或不可达必须报错。 */
    Optional<Seal> latest(Scope scope, long epoch);
    /** 原子核代并以原确认推进。仅首次持有返回 true，重复查实不能重新获得发送资格。 */
    boolean create(Seal previous, RuntimeDelivery confirmed, Seal next);
  }

  final Scope scope;
  private final long epoch;
  private final Holder holder;
  private Seal latest;

  AlarmFence(Scope scope, long epoch, Holder holder, Boundary head) {
    if (holder == null) throw new SecurityException("ALARM_HOLDER_REQUIRED");
    this.scope = scope;
    this.epoch = epoch;
    this.holder = holder;
    latest = holder.latest(scope, epoch).orElse(null);
    if (epoch <= 0 || !scope.origin().partition().equals(head.partition())
        || latest == null && !scope.origin().equals(head)
        || latest != null && (!latest.scope().equals(scope) || latest.epoch() >= epoch
            || latest.anchor().scanned().commitSeq() > head.commitSeq()))
      throw new SecurityException("ALARM_SEAL_MISMATCH");
  }

  DeliveryJournal.Anchor required() { return latest == null ? null : latest.anchor(); }

  /** 只从当前固定来源的已提交原批取信封，不能把业务号、计数结果或原文摘要当成信封。 */
  private Identity envelope(RuntimeJournal source, RuntimeDelivery attempt) {
    var frame = source.committed(attempt.committed());
    new RuntimeJsonCodec().requireDelivery(frame, source.lookup(attempt.committed()), attempt);
    var matches = frame.calculations().stream().flatMap(c -> c.results().stream())
        .filter(r -> r.targets().equals(List.of(attempt.target()))).toList();
    if (matches.size() != 1) throw new SecurityException("ALARM_SEAL_MISMATCH");
    return matches.get(0).resultKey();
  }

  private RuntimeDelivery checked(RuntimeJournal source, DeliveryJournal log) {
    var item = log.item(latest.attempt().effectId());
    if (item.attempts().size() != 1 || item.attempts().get(0).exclusionProof() != null
        || !latest.envelope().equals(envelope(source, latest.attempt())))
      throw new SecurityException("ALARM_SEAL_MISMATCH");
    return latest.attempt().reconcile(item.attempts().get(0).delivery());
  }

  void requireCurrent(RuntimeJournal source, DeliveryJournal log) {
    if (!holder.latest(scope, epoch).equals(Optional.ofNullable(latest)))
      throw new SecurityException("ALARM_SEAL_MISMATCH");
    if (latest != null) checked(source, log);
  }

  /** 本分区只有一个业务键和一条在途链。查证只能使用权威持有的那笔未决尝试。 */
  void requireLookup(RuntimeJournal source, DeliveryJournal log, DeliveryJournal.Binding binding) {
    if (latest == null || checked(source, log).confirmation() != null || log.progress(binding).inFlight() != 1
        || !log.item(latest.attempt().effectId()).responsibility().binding().equals(binding))
      throw new SecurityException("ALARM_SEAL_MISMATCH");
  }

  void beforeSend(RuntimeJournal source, DeliveryJournal log, RuntimeDelivery attempt,
                  DeliveryJournal.Anchor anchor) {
    log.requireWriter();
    requireCurrent(source, log);
    var item = log.item(attempt.effectId());
    if (!item.attempts().equals(List.of(new DeliveryJournal.Attempt(attempt, null)))
        || !anchor.equals(log.anchor()) || !anchor.scanned().equals(source.current().head()))
      throw new SecurityException("ALARM_SEAL_MISMATCH");

    var prior = latest == null ? null : checked(source, log);
    if (prior != null && (prior.confirmation() == null || anchor.sequence() <= latest.anchor().sequence()))
      throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    var next = new Seal(scope, epoch, anchor, attempt, envelope(source, attempt));
    if (!holder.create(latest, prior, next)) throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    latest = next;
    requireCurrent(source, log);
    log.requireWriter();
  }
}
