package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.SamplingChannel.Start;
import io.gewu.platform.plan.SamplingValidity.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.MemberValidity.*;
import io.gewu.platform.worker.host.ValidityPrefix.Cut;
import io.gewu.platform.worker.ingress.SharedKafkaReader;
import java.util.*;
import java.util.function.Consumer;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 由常驻计算线程独占。每次只持久化一条真实贡献或一次受权唤醒，查询从不执行这里的逻辑。 */
final class ResidentValidity {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ResidentValidity.class);
  record Entry(String origin, String sourceKey, long generation, long wakeMs, long submitMs, Cut cut,
               boolean clock, Contribution contribution, State state) {}
  record Checkpoint(Boundary head, long generation, long confirmedMs) {}

  private final Start start;
  private final ValidityPrefix prefix;
  private final Permit permit;
  private final PartitionJournal journal;
  private final Runnable authorize;
  private final Consumer<PartitionBatch> retain;
  private final String origin;
  private Boundary head;
  private State state = State.empty();
  private long confirmed;
  private Report report;

  ResidentValidity(Start start, ValidityPrefix prefix, Permit permit, PartitionJournal journal,
                   Checkpoint previous, Runnable authorize, Consumer<PartitionBatch> retain) {
    this.start = start;
    this.prefix = prefix;
    this.permit = permit;
    this.journal = journal;
    this.authorize = authorize;
    this.retain = retain;
    origin = start.originDigest().value();
    head = journal.recoveryHead(permit);
    long generation = start.segment().number();
    require(previous == null ? generation == 1 && head.equals(journal.start())
        : generation == previous.generation() + 1 && previous.head().equals(head)
            && previous.confirmedMs() <= System.currentTimeMillis());
    if (previous != null) {
      restore(previous);
      confirmed = previous.confirmedMs();
    }
  }

  /** 同身份重开必须先比对原停稳头。逐条重演时只读取原件，绝不重提旧尝试。 */
  private void restore(Checkpoint previous) {
    var last = journal.start();
    long generation = 0;
    long submitted = 0;
    var cut = new Cut(0, prefix.inlet().journal().start().frameDigest().value(),
        start.writers().stream().map(SamplingChannel.Writer::origin)
            .filter(ref -> ref.partition().stageId().value().equals(prefix.profile().stage()))
            .findFirst().orElseThrow().frameDigest().value(), start.storage().startOffset());
    for (long n = 1; n <= head.commitSeq(); n++) {
      authorize.run();
      var batch = journal.committed(n);
      var step = batch.steps().get(0);
      var entry = WorkerPreparationCodec.read(PartitionUpdate.decode(step.source()), Entry.class);
      require(entry.origin().equals(origin) && entry.sourceKey().equals(start.storage().validitySourceKey())
          && entry.generation() >= generation && entry.generation() <= previous.generation()
          && batch.writer().ownerEpoch() == permit.ownerEpoch() - (start.segment().number() - entry.generation())
          && entry.wakeMs() >= submitted && entry.submitMs() >= entry.wakeMs()
          && entry.submitMs() <= previous.confirmedMs() && last.equals(batch.predecessor())
          && batch.equals(batch(batch.writer(), last, entry)));
      if (entry.clock()) {
        require(entry.cut().equals(cut) && entry.contribution() == null);
      } else {
        require(entry.cut().sequence() == cut.sequence() + 1 && entry.cut().nextOffset() > cut.nextOffset()
            && Objects.equals(entry.contribution(), prefix.original(entry.cut())));
      }
      state = MemberValidity.apply(prefix.profile(), state, n, entry.wakeMs(), entry.clock(), entry.contribution());
      require(state.equals(entry.state()));
      cut = entry.cut();
      submitted = entry.submitMs();
      generation = entry.generation();
      last = batch.reference().result();
    }
    // 停领可以落在入口已接管而阶段尚未提交之间。只保留较低前沿，续领必须先排完原帧。
    require(last.equals(head) && head.nextPosition() == cut.sequence()
        && cut.nextOffset() <= start.segment().from() && head.equals(journal.recoveryHead(permit)));
  }

  private PartitionBatch batch(Permit owner, Boundary before, Entry entry) {
    var key = new Identity("validity-" + (before.commitSeq() + 1));
    var trigger = new ResultDelivery.Trigger(new Identity(prefix.profile().source()), prefix.partition(),
        entry.clock() ? before.commitSeq() : entry.cut().nextOffset() - 1, key, new Identity(prefix.profile().group()));
    var kind = entry.clock() ? PartitionBatch.Kind.TIMER : PartitionBatch.Kind.INPUT;
    var bytes = WorkerPreparationCodec.write(entry).getBytes(UTF_8);
    var step = new PartitionBatch.Step(before.nextPosition(), kind, trigger, PartitionUpdate.encode(bytes),
        List.of(), List.of(), List.of(), List.of());
    return new PartitionBatch(owner, before, key, journal.stateVersion(), List.of(step));
  }

  /** 前沿检查以实际来源高水位为界。墙钟只推进已完全处理前缀的有效时间，不推进 Kafka 位点。 */
  void tick(long next, SharedKafkaReader reader) {
    var inlet = prefix.inlet();
    var profile = prefix.profile();
    var cut = prefix.current(next);
    require(cut.sequence() == head.nextPosition() || cut.sequence() == head.nextPosition() + 1);
    boolean clock = cut.sequence() == head.nextPosition();
    long wake = System.currentTimeMillis();
    require(wake >= confirmed);
    if (clock) {
      var due = state.due(profile.age());
      if (report != null && wake - state.throughMs() < 1000 && (due == null || wake <= due)) return;
      if (!reader.settled(inlet.ingress().request(prefix.partition()), start.storage().endOffsetExclusive())) return;
    }

    var input = clock ? null : prefix.original(cut);
    var candidate = MemberValidity.apply(profile, state, head.commitSeq() + 1, wake, clock, input);
    var entry = new Entry(origin, start.storage().validitySourceKey(), start.segment().number(), wake,
        System.currentTimeMillis(), cut, clock, input, candidate);
    require(entry.submitMs() >= wake);
    var batch = batch(permit, head, entry);
    var attempt = batch.reference();
    authorize.run();
    retain.accept(batch);
    // 提交围栏再次验证原代、入口和关系头。唯一计算线程不会在围栏中领取后续原报。
    try {
      var decision = journal.submitHandoff(batch, () -> {
        authorize.run();
        require(cut.equals(prefix.current(next)));
      });
      requireCommitted(attempt, decision);
    } catch (PartitionJournal.Uncertain unknown) {
      // 原日志封存后只能查原引用。查不到不能更新时钟，也不能用新代或下一次唤醒补交。
      require(attempt.equals(unknown.attempt()));
      LOG.warn("resident-validity-unknown {} seq={} digest={} outcome={}", ResidentJob.trace(start),
          attempt.result().commitSeq(), attempt.result().frameDigest().value(), journal.lookup(attempt).outcome());
      throw unknown;
    }
    requireCommitted(attempt, journal.lookup(attempt));
    require(attempt.result().equals(journal.recoveryHead(permit))
        && batch.equals(journal.committed(attempt.result().commitSeq())));
    authorize.run();
    confirmed = System.currentTimeMillis();
    require(confirmed >= entry.submitMs());
    state = candidate;
    head = attempt.result();
    LOG.info("resident-validity {} seq={} ingress={} clock={} wake={} submit={} confirmed={} through={} expiries={}",
        ResidentJob.trace(start), head.commitSeq(), cut.sequence(), clock, wake, entry.submitMs(), confirmed,
        state.throughMs(), state.expiries());
    // 新贡献可能在等待同刻接替。只发布已经核完整前沿的时钟批。
    report = null;
    if (clock) {
      var progress = new Progress(start.digest().value(), entry.generation(), profile.snapshot(), profile.source(),
          prefix.partition(), next, cut.sequence(), cut.ingress(), profile.stage(), cut.sequence(), cut.stage(),
          profile.members().size(), state.active().size(), state.due(profile.age()), head.commitSeq(),
          head.frameDigest().value(), wake, entry.submitMs(), confirmed, state.expiries());
      report = SamplingValidity.report(start, state.throughMs(), progress, state.lastExpiry());
    }
  }

  static void requireCommitted(PartitionBatch.Attempt original, PartitionJournal.Decision decision) {
    if (!original.equals(decision.attempt()) || decision.outcome() != Outcome.COMMITTED)
      throw new IllegalStateException("VALIDITY_QUERY_ORIGINAL");
  }

  Report report() { return report; }
  boolean drained() { return report != null && state.active().isEmpty(); }

  Checkpoint freeze(boolean complete) {
    authorize.run();
    require(head.equals(journal.recoveryHead(permit)) && (!complete || drained()));
    return new Checkpoint(head, start.segment().number(), confirmed);
  }

  private static void require(boolean ok) {
    if (!ok) throw new IllegalStateException("VALIDITY_PREFIX_MISMATCH");
  }
}
