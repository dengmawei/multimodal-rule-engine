package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.RuntimeCommit.BusinessKey;
import io.gewu.platform.contracts.RuntimeCommit.Handoff;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.commit.PartitionJournal;
import io.gewu.platform.worker.host.PartitionRoutes;
import io.gewu.platform.worker.host.PartitionRoutes.Scope;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import java.util.*;
import java.util.function.Consumer;

/**
 * 每个换键目标独占一份接管日志。上游提交持有交接责任，接管日志固定多来源汇合顺序，
 * 目标计算日志独立确认消费前缀。宿主须保留三方完整前缀，查清原尝试后才可重开。
 */
public final class StageInbox implements IngressTarget.Source {
  public static final Identity VERSION = new Identity("stage-inbox-v1");
  public enum Progress { EMPTY, SCANNED, RECORDED }
  public record Upstream(Permit owner, PartitionJournal journal) {}

  /** 引用 Worker 事务原帧，序号在整批内唯一。不能用重新合批后的下标或单独的业务消息号替代。 */
  private record Receipt(Boundary upstream, long epoch, int ordinal, BusinessKey original,
                         Identity trigger, Handoff route) {}
  private record Pending(Receipt receipt, Trigger trigger, StageInput message) {
    Step step(long position) {
      var source = PartitionUpdate.encode(WorkerPreparationCodec.write(receipt).getBytes(UTF_8));
      return new Step(position, Kind.INPUT, trigger, source, List.of(), List.of(), List.of(message), List.of());
    }
  }

  private final class Feed {
    final Upstream source;
    final ArrayDeque<Pending> pending = new ArrayDeque<>();
    Boundary cursor;

    Feed(Upstream source) {
      this.source = source;
      cursor = source.journal().start();
      if (!cursor.partition().equals(source.owner().partition()))
        throw new IllegalArgumentException("HANDOFF_SOURCE_MISMATCH");
      source.journal().recoveryHead(source.owner());
    }

    /** 每轮至多读取一个已确认批，空输出也前移扫描点。未登记的尾部只借用引用，可从原日志重建。 */
    boolean scan() {
      if (!pending.isEmpty()) return true;
      var end = source.journal().recoveryHead(source.owner());
      if (cursor.equals(end)) return false;
      var batch = source.journal().committed(Math.incrementExact(cursor.commitSeq()));
      if (!cursor.equals(batch.predecessor()) || !cursor.partition().equals(batch.writer().partition()))
        throw new IllegalStateException("HANDOFF_SOURCE_GAP");

      var result = batch.reference().result();
      var messages = routes.routes(batch);
      var next = new ArrayDeque<Pending>();
      for (int ordinal = 0; ordinal < messages.size(); ordinal++) {
        var item = messages.get(ordinal);
        var route = item.handoff();
        if (!target.stageId().equals(route.destinationStage())
            || !target.partitionId().equals(route.destinationPartition())) continue;
        var receipt = new Receipt(result, batch.writer().ownerEpoch(), ordinal,
            item.original(), item.trigger(), route);
        var original = batch.steps().get(route.calculationIndex()).trigger();
        // 业务触发身份与重分批、线程、写权代次无关。端口输出由上游稳定消息号区分。
        var id = PlanningFingerprint.of("stage-input-v1",
            List.of(cursor.partition().stageId(), item.trigger(), item.message().messageId()));
        var trigger = new Trigger(original.sourceInstance(), original.sourcePartition(), original.offset(),
            new Identity(id.value()), route.destinationKey().value());
        next.add(new Pending(receipt, trigger, item.message()));
      }
      pending.addAll(next);
      cursor = result;
      return true;
    }
  }

  private final PartitionRoutes routes;
  private final Partition target;
  private final Permit owner;
  private final PartitionJournal journal;
  private final Runnable authorize;
  private final Map<Partition, Feed> feeds = new HashMap<>();
  private final List<Event> inputs = Collections.synchronizedList(new ArrayList<>());
  private Boundary head;
  private Step retry;
  private volatile boolean stopped;

  /** 起点绑定计划摘要和唯一目的。接管许可独立于上游及计算许可，日志不能与任何计算阶段复用。 */
  public static Boundary start(PartitionRoutes routes, Partition target, Partition inbox) {
    var scope = Scope.of(target);
    var plan = routes.plan(scope);
    if (!scope.equals(Scope.of(inbox)) || plan.request().stages().stream()
        .anyMatch(stage -> stage.stageId().equals(inbox.stageId())))
      throw new IllegalArgumentException("HANDOFF_INBOX_MISMATCH");
    var digest = PlanningFingerprint.of("stage-inbox-v1", List.of(plan.digest(), target.spaceId(),
        target.runScope(), target.version(), target.stageId(), target.partitionId()));
    return new Boundary(inbox, 0, 0, digest);
  }

  /** authorize 复核独立的来源读权与接管许可，不能在回调中再锁其他日志。
   * 宿主仅在没有遗留尝试时传空。换代须查证原批，明确未提交才按原接管顺序重做。
   */
  public StageInbox(PartitionRoutes routes, Partition target, Permit owner, PartitionJournal journal,
                    Collection<Upstream> sources, Runnable authorize, Optional<PartitionBatch> retained) {
    this.routes = routes;
    this.target = target;
    this.owner = owner;
    this.journal = journal;
    this.authorize = authorize;
    head = start(routes, target, owner.partition());
    if (!head.equals(journal.start()) || !VERSION.equals(journal.stateVersion()))
      throw new IllegalArgumentException("HANDOFF_INBOX_MISMATCH");
    requireAccess();

    var expected = routes.sources(target);
    for (var source : sources) {
      var id = source.owner().partition();
      if (!expected.contains(id) || feeds.containsKey(id))
        throw new IllegalArgumentException("HANDOFF_SOURCE_MISMATCH");
      feeds.put(id, new Feed(source));
    }
    if (feeds.isEmpty() || !expected.equals(feeds.keySet()))
      throw new IllegalArgumentException("HANDOFF_SOURCE_MISSING");

    var end = journal.recoveryHead(owner);
    while (head.commitSeq() < end.commitSeq()) {
      var batch = journal.committed(head.commitSeq() + 1);
      if (!head.equals(batch.predecessor()) || batch.steps().size() != 1)
        throw new IllegalStateException("HANDOFF_INBOX_GAP");
      var step = batch.steps().get(0);
      var receipt = WorkerPreparationCodec.read(PartitionUpdate.decode(step.source()), Receipt.class);
      var feed = feed(receipt.upstream().partition());
      while (feed.pending.isEmpty()) {
        if (!feed.scan()) throw new IllegalStateException("HANDOFF_SOURCE_GAP");
      }
      if (!feed.pending.removeFirst().step(head.nextPosition()).equals(step))
        throw new IllegalStateException("HANDOFF_REPLAY_CONFLICT");
      install(step, batch.reference().result());
    }
    if (!head.equals(end)) throw new IllegalStateException("HANDOFF_HEAD_CONFLICT");
    retained.ifPresent(this::resolve);
  }

  private void resolve(PartitionBatch original) {
    var outcome = journal.lookup(original.reference()).outcome();
    if (outcome == Outcome.COMMITTED) return;
    if (outcome != Outcome.NOT_COMMITTED) throw new IllegalStateException("HANDOFF_QUERY_REQUIRED");
    if (!head.equals(original.predecessor()) || !VERSION.equals(original.stateVersion())
        || original.steps().size() != 1)
      throw new IllegalStateException("HANDOFF_RETRY_CONFLICT");
    retry = original.steps().get(0);
  }

  private Feed feed(Partition source) {
    var feed = feeds.get(source);
    if (feed == null) throw new IllegalArgumentException("HANDOFF_SOURCE_MISMATCH");
    return feed;
  }

  /** 宿主在独立交接线程轮询来源。只读连续前缀，未登记前不向目标开放，失联后禁止重新选择汇合顺序。 */
  public synchronized Progress advance(Partition source, Consumer<PartitionBatch> retain) {
    requireAccess();
    if (!head.equals(journal.recoveryHead(owner))) throw new IllegalStateException("HANDOFF_HEAD_CONFLICT");
    var feed = feed(source);
    if (!feed.scan()) return Progress.EMPTY;
    if (feed.pending.isEmpty()) return Progress.SCANNED;

    var step = feed.pending.getFirst().step(head.nextPosition());
    if (retry != null && !retry.equals(step)) throw new IllegalStateException("HANDOFF_RETRY_CONFLICT");
    var batch = new PartitionBatch(owner, head, new Identity(UUID.randomUUID().toString()), VERSION, List.of(step));
    journal.checkCapacity(batch);
    retain.accept(batch);
    try {
      var decision = journal.submitHandoff(batch, authorize);
      if (decision.outcome() != Outcome.COMMITTED || !batch.reference().equals(decision.attempt()))
        throw new IllegalStateException("HANDOFF_QUERY_REQUIRED");
      feed.pending.removeFirst();
      install(step, decision.attempt().result());
      retry = null;
      return Progress.RECORDED;
    } catch (RuntimeException | Error failure) {
      stopped = true;
      throw failure;
    }
  }

  /** 只发布已确认的不可变输入引用。下游事务复核不持有上游或接管日志锁。 */
  private void install(Step step, Boundary result) {
    inputs.add(new Event(step.position(), Kind.INPUT, step.trigger(), step.downstream().get(0).payload()));
    head = result;
  }

  @Override public void requireAccess() {
    if (stopped) throw new IllegalStateException("HANDOFF_RECOVERY_REQUIRED");
    authorize.run();
  }

  @Override public void requireTarget(Partition partition) {
    requireAccess();
    if (!target.equals(partition)) throw new IllegalArgumentException("HANDOFF_TARGET_MISMATCH");
  }

  @Override public Optional<Event> input(Partition partition, long position) {
    requireTarget(partition);
    if (position < 0 || position >= inputs.size()) return Optional.empty();
    return Optional.of(inputs.get(Math.toIntExact(position)));
  }

  /** 目标日志 Access 在事务边界再次核对原文和顺序。定时动作不消费交接位置。 */
  @Override public void requireAccepted(PartitionBatch batch) {
    requireTarget(batch.writer().partition());
    for (var step : batch.steps()) {
      if (step.kind() == Kind.TIMER) continue;
      var expected = input(target, step.position());
      if (expected.isEmpty() || !expected.get().trigger().equals(step.trigger())
          || !expected.get().source().equals(step.source()))
        throw new IllegalStateException("HANDOFF_TARGET_CONFLICT");
    }
  }
}
