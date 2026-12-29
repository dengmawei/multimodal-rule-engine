package io.gewu.platform.control.application;

import static io.gewu.platform.control.application.AlarmDeliveryEvidence.*;
import static io.gewu.platform.control.domain.RunTransfer.require;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.RuntimeCommit.Outcome;
import io.gewu.platform.control.domain.RunTransfer;
import io.gewu.platform.control.persistence.KafkaAlarmJournal;
import io.gewu.platform.plan.AlarmChannel.Start;
import io.gewu.platform.plan.AlarmPlan;
import io.gewu.platform.plan.SamplingChannel.Storage;
import io.gewu.platform.plan.WorkerPreparation;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 每个新签发账本独占一份读证范围。只证明指定的交付动作，不能据此重建最新见证或签发写权。 */
public final class KafkaAlarmDeliverySource implements Source {
  public record Settings(Supplier<Properties> broker, Supplier<Storage[]> channels,
                         Supplier<AlarmDispatch.Approval[]> approvals) {}

  private record Observed(PackageDigest binding, KafkaAlarmJournal.Ends ends, Anchor tail) {}

  private final Settings settings;
  private final PartitionAuthority partitions;
  private final Clock clock;
  private Observed observed;

  KafkaAlarmDeliverySource(Settings settings, PartitionAuthority partitions, Clock clock) {
    this.settings = settings;
    this.partitions = partitions;
    this.clock = clock;
  }

  /** 授权表按 operation 定位，派发后的 storage.runId 固定为命令 runId，不能将两者互换。 */
  private AlarmDispatch.Approval authorize(Start start, RunTransfer.Scope scope) {
    var storage = start.storage();
    var route = new Storage(storage.spaceId(), scope.run().value(), storage.planFingerprint(),
        storage.clusterId(), storage.sourceTopic(), storage.sourcePartition(), storage.startOffset(),
        storage.journalTopic(), storage.journalId(), storage.validMillis(), storage.subscriber(),
        storage.maxRecords(), storage.reserveBytes());
    var channels = Arrays.asList(settings.channels().get());
    require(channels.contains(route) && channels.stream().filter(c -> c.spaceId().equals(route.spaceId())
        && c.runId().equals(route.runId())).count() == 1, INVALID);
    require(channels.stream().filter(c -> c.clusterId().equals(route.clusterId())
        && c.journalId().equals(route.journalId())).count() == 1, INVALID);

    var approval = AlarmDispatch.approved(settings.approvals().get(), scope, route);
    require(approval.delivery() != null && approval.delivery().binding().equals(start.delivery())
        && approval.sourceTopicId().equals(start.sourceTopicId())
        && Objects.equals(approval.continueAt(), start.continueAt()) && approval.nextOffset() == start.nextOffset()
        && approval.marks().equals(start.marks()) && start.until() <= approval.expiresAtMillis()
        && clock.millis() < start.until(), INVALID);
    return approval;
  }

  /** 只允许授权内首次使用的日志。空日志仅证明可以启动，不是接管旧会话的证据。 */
  synchronized void requireFresh(Start start, RunTransfer.Scope scope) {
    require(!TransactionSynchronizationManager.isActualTransactionActive() && observed == null, INVALID);
    try {
      var approval = authorize(start, scope);
      new KafkaAlarmJournal(start).requireUnused(settings.broker().get());
      require(approval.equals(authorize(start, scope)), INVALID);
    } catch (RunTransfer.Refused denied) {
      throw denied;
    } catch (RuntimeException unavailable) {
      throw new RunTransfer.Refused("ALARM_JOURNAL_UNAVAILABLE");
    }
  }

  @Override public synchronized Proof committed(Start start, Request request, Kind kind) {
    require(!TransactionSynchronizationManager.isActualTransactionActive(), INVALID);
    try {
      return read(start, request, kind);
    } catch (RunTransfer.Refused refused) {
      throw refused;
    } catch (RuntimeException invalid) {
      // 不向回调透出客户端设置或原记录。不可达、损坏和缺件均不能形成否定结论。
      throw new RunTransfer.Refused(INVALID);
    }
  }

  private Proof read(Start start, Request request, Kind kind) {
    var writer = start.deliveryWriter();
    var partition = writer.origin().partition();
    var scope = new RunTransfer.Scope(partition.spaceId(), AlarmPlan.RULE, partition.runScope());
    var binding = start.digest();
    require(writer.index() == 2 && writer.epoch() == request.frame().ownerEpoch()
        && partition.equals(request.frame().partition()) && writer.deliveryEpoch() > 0
        && WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(start.receipt().state())
        && (observed == null || observed.binding().equals(binding)), INVALID);
    var approval = authorize(start, scope);

    // 前后各自通过控制库短事务核权。网络读取期间不持运行锁，不能把请求中的帧当作当前头。
    var owner = writer.authority();
    var last = partitions.latest(scope, start.host(), owner).orElseThrow();
    boolean committed = last.outcome() == Outcome.COMMITTED;
    var head = committed ? last.candidate() : last.before();
    var positions = committed ? last.afterPositions() : last.beforePositions();
    require(positions.equals(Map.of("input", head.commitSeq())) && request.frame().commitSeq() <= head.commitSeq(),
        INVALID);

    var replay = new AlarmJournalPrefix(start, request, kind, observed == null ? null : observed.tail());
    var ends = new KafkaAlarmJournal(start).read(settings.broker().get(), replay::compute, replay::delivery);
    var tail = replay.finish(head);
    require(observed == null || ends.compute() >= observed.ends().compute()
        && ends.delivery() >= observed.ends().delivery(), INVALID);

    // 每一帧都要在本运行的原意向中有提交结论。待决后继不能充当已提交头。
    var frames = replay.frames();
    for (int i = 0; i < frames.size(); i += 128) {
      var batch = Set.copyOf(frames.subList(i, Math.min(i + 128, frames.size())));
      partitions.committed(scope, start.host(), owner, batch);
    }
    require(partitions.latest(scope, start.host(), owner).orElseThrow().equals(last)
        && approval.equals(authorize(start, scope)), INVALID);

    // 只用于拒绝本会话已观察到的回退。动作返回后仍须账本锁内核验原租约、前缀和见证。
    observed = new Observed(binding, ends, tail);
    return replay.proof();
  }
}
