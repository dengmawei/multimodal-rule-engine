package io.gewu.platform.worker.delivery;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.DeliveryJournal.Responsibility;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 独立写点目标。只消费已登记的 v2 交付责任，绝不用点日志许可授权计算。
 * 原尝试作为来源随点变动同批持久化，重开只读已确认批。停领或缺失不能推断未生效。
 */
public final class PointEndpoint implements DeliveryEndpoint {
  private final DeliveryJournal receipts;
  private final DeliveryJournal.Binding source;
  private final PartitionJournal journal;
  private final PartitionCommit.Permit writer;
  private final PointStream stream;
  private final RuntimeJsonCodec codec = new RuntimeJsonCodec();
  private final boolean resident;
  private record Applied(RuntimeDelivery attempt, Identity update, boolean historyOnly) {}
  private final Map<Identity, Applied> accepted = new HashMap<>();
  private long scanned;

  public PointEndpoint(DeliveryJournal receipts, DeliveryJournal.Binding source, PartitionJournal journal,
                       PartitionCommit.Permit writer, List<PointStream.Binding> points, PointStream.Access grants,
                       int retainedEvents) {
    this(receipts, source, journal, writer, points, grants, retainedEvents, false);
  }

  public PointEndpoint(DeliveryJournal receipts, DeliveryJournal.Binding source, PartitionJournal journal,
                       PartitionCommit.Permit writer, List<PointStream.Binding> points, PointStream.Access grants,
                       int retainedEvents, boolean resident) {
    this.resident = resident;
    this.receipts = Objects.requireNonNull(receipts);
    this.source = Objects.requireNonNull(source);
    this.journal = Objects.requireNonNull(journal);
    this.writer = Objects.requireNonNull(writer);
    var from = source.partition();
    var to = writer.partition();
    // 新交付日志尚无责任条目，先核对分区，已有责任则必须全部属于这个单目标。
    if (!receipts.scanned().partition().equals(from) || !Set.of(source).containsAll(receipts.bindings())
        || !to.spaceId().equals(from.spaceId())
        || !to.runScope().equals(from.runScope()) || !to.version().equals(from.version())
        || to.stageId().equals(from.stageId()) || journal.start().commitSeq() != 0
        || points.stream().anyMatch(p -> !source.targetId().equals(p.target())
            || !source.bindingVersion().equals(p.revision())))
      throw new IllegalArgumentException("POINT_TARGET_MISMATCH");

    stream = journal.trackPoints(writer, points, grants, retainedEvents, resident);
    refresh();
  }

  /** 仅由该目标的串行线程提交到期事件，仍在原点日志核权并查证同一计时器。 */
  public synchronized boolean expire(java.time.Instant now) {
    receipts.requireWriter();
    var due = journal.duePoint(now);
    if (due.isEmpty()) return false;
    var step = due.get();
    var batch = new PartitionBatch(writer, journal.recoveryHead(writer), step.trigger().itemId(),
        journal.stateVersion(), List.of(step));
    var result = journal.submitHandoff(journal.preparePoints(batch), receipts::requireWriter);
    if (result.outcome() != PartitionCommit.Outcome.COMMITTED)
      throw new IllegalStateException("POINT_EXPIRY_UNKNOWN");
    refresh();
    return true;
  }

  public PointStream stream() { return stream; }

  @Override public ResultDelivery.Target target() {
    return new ResultDelivery.Target(source.targetId(), source.bindingVersion());
  }

  private void refresh() {
    var through = journal.recoveryHead(writer).commitSeq();
    while (scanned < through) {
      var batch = journal.committed(scanned + 1);
      for (var step : batch.steps()) {
        if (step.kind() == Kind.TIMER) continue;
        var late = stream.lateRecord(step);
        var original = late == null ? step.source() : late.original();
        var attempt = codec.read(new String(PartitionUpdate.decode(original), UTF_8), RuntimeDelivery.class);
        if (step.points().size() != 1) throw new IllegalStateException("POINT_HISTORY_MISMATCH");
        var bytes = PartitionUpdate.decode(step.points().get(0).payload());
        var body = WorkerPreparationCodec.read(bytes, tools.jackson.databind.JsonNode.class);
        // 回执是点流已验证的业务更新号。原尝试号只用于查证同一笔，不能充当目标回执。
        var update = new Identity(body.path("updateId").asString());
        if (late != null) {
          // 历史原件不能补发或核销。恢复须再对原责任、原尝试和原承诺的字节，不接纳旧空批。
          var item = receipts.item(attempt.effectId());
          if (!resident || !source.equals(item.responsibility().binding()) || item.attempts().isEmpty()
              || !attempt.equals(item.attempts().get(item.attempts().size() - 1).delivery())
              || attempt.confirmation() != null || !attempt.outputId().value().equals(body.path("outputId").asString())
              || !original.equals(PartitionUpdate.encode(codec.write(attempt).getBytes(UTF_8)))
              || step.trigger().sourcePartition() != 0 || step.trigger().offset() != attempt.committed().commitSeq()
              || !step.trigger().groupId().equals(item.responsibility().key().value()))
            throw new IllegalStateException("POINT_HISTORY_MISMATCH");
        }
        if (!source.partition().equals(attempt.committed().partition())
            || !attempt.target().payloadDigest().equals(PackageDigest.ofBytes(bytes))
            || !source.targetId().equals(attempt.target().targetId())
            || !source.bindingVersion().equals(attempt.target().bindingVersion())
            || !batch.attemptId().equals(attempt.attemptId()) || batch.steps().size() != 1
            || !step.trigger().itemId().equals(attempt.effectId())
            || accepted.putIfAbsent(attempt.effectId(), new Applied(attempt, update, late != null)) != null)
          throw new IllegalStateException("POINT_HISTORY_MISMATCH");
      }
      scanned++;
    }
  }

  private void check(Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
    authorize.run();
    receipts.requireWriter();
    var current = receipts.item(item.effectId());
    if (!source.equals(item.binding()) || !current.responsibility().equals(item)
        || current.attempts().isEmpty()
        || !attempt.equals(current.attempts().get(current.attempts().size() - 1).delivery())
        || attempt.confirmation() != null)
      throw new SecurityException("POINT_ATTEMPT_DENIED");
    refresh();
  }

  private Evidence evidence(RuntimeDelivery attempt) {
    var prior = accepted.get(attempt.effectId());
    if (prior == null) return new Evidence(Finding.UNKNOWN, null);
    if (!prior.attempt().equals(attempt)) return new Evidence(Finding.CONFLICT, null);
    return prior.historyOnly() ? new Evidence(Finding.NOT_APPLIED, null)
        : new Evidence(Finding.CONFIRMED, prior.update());
  }

  @Override public synchronized Evidence lookup(Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
    check(item, attempt, authorize);
    return evidence(attempt);
  }

  @Override public synchronized Evidence write(Responsibility item, RuntimeDelivery attempt,
                                                byte[] payload, Runnable authorize) {
    check(item, attempt, authorize);
    if (!attempt.target().payloadDigest().equals(PackageDigest.ofBytes(payload)))
      throw new IllegalArgumentException("POINT_PAYLOAD_MISMATCH");
    if (accepted.containsKey(attempt.effectId())) return evidence(attempt);

    var head = journal.recoveryHead(writer);
    var point = new PartitionBatch.PointUpdate(source.targetId(), new Identity(source.bindingVersion().value()),
        PartitionUpdate.encode(payload));
    var trigger = new ResultDelivery.Trigger(source.partition().stageId(), 0, attempt.committed().commitSeq(),
        attempt.effectId(), item.key().value());
    var step = new Step(head.nextPosition(), Kind.INPUT, trigger, PartitionUpdate.encode(codec.write(attempt).getBytes(UTF_8)),
        List.of(), List.of(point), List.of(), List.of());
    var batch = new PartitionBatch(writer, head, attempt.attemptId(), journal.stateVersion(), List.of(step));
    var prepared = journal.preparePoints(batch);
    if (resident && prepared.steps().get(0).points().isEmpty()) {
      var body = WorkerPreparationCodec.read(payload, tools.jackson.databind.JsonNode.class);
      if (!attempt.outputId().value().equals(body.path("outputId").asString()))
        throw new IllegalArgumentException("POINT_SOURCE_MISMATCH");
      var late = PointStream.late(step, System.currentTimeMillis());
      prepared = journal.preparePoints(new PartitionBatch(writer, head, attempt.attemptId(),
          journal.stateVersion(), List.of(late)));
    }
    var result = journal.submitHandoff(prepared, authorize);
    if (result.outcome() != PartitionCommit.Outcome.COMMITTED) return new Evidence(Finding.UNKNOWN, null);

    refresh();
    return evidence(attempt);
  }
}
