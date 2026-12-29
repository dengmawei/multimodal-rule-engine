package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.AlarmDeliveryEntries.Prefix;
import io.gewu.platform.control.application.AlarmDeliveryEvidence.*;
import io.gewu.platform.control.application.PartitionAuthority.*;
import io.gewu.platform.control.domain.RunTransfer.Command;
import io.gewu.platform.control.domain.RunTransfer.Decision;
import io.gewu.platform.control.domain.RunTransfer.Operation;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.plan.AlarmChannel.Start;
import io.gewu.platform.plan.AlarmDeliveryCall;
import io.gewu.platform.plan.AlarmDeliveryCall.Status;
import io.gewu.platform.plan.AlarmPlan;
import io.gewu.platform.plan.WorkerPreparation;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 只随一次新签发的受管告警会话存活。控制库保存原责任，本机见证只用于拒绝缺失或回退。
 * 各写路径先锁运行和计算意向，再锁独立租约、头与顺序明细。事务内不访问目标或 Worker。
 */
final class AlarmDeliveryLedger {
  private static final String LOST = "ALARM_LEDGER_UNPROVEN";
  private static final String DENIED = "DELIVERY_LEASE_DENIED";

  private record Witness(Identity actor, Command command, AlarmEntry head) {}
  private record Header(Command command, AlarmDispatch.DeliveryApproval approval, PackageDigest snapshot,
                        Boundary origin, Lease lease, Attempt latest, Prefix prefix) {}
  private record Locked(Witness witness, Header header, AlarmDeliveryEntries entries) {}
  record Observation(Identity request, Boundary compute, Attempt latest, long leaseEpoch,
                     long revision, int candidates, long notSent, long unknown, long confirmed,
                     Item firstOpen, Item lastConfirmed) {}

  private final PartitionAuthority partitions;
  private final ManagedRunLifecycle runs;
  private final RunTransferMapper mapper;
  private final Clock clock;
  private final Source source;
  private final AtomicReference<Witness> observed = new AtomicReference<>();

  AlarmDeliveryLedger(PartitionAuthority partitions, ManagedRunLifecycle runs, RunTransferMapper mapper, Clock clock) {
    this(partitions, runs, mapper, clock, Source.UNAVAILABLE);
  }

  AlarmDeliveryLedger(PartitionAuthority partitions, ManagedRunLifecycle runs, RunTransferMapper mapper,
                      Clock clock, Source source) {
    this.partitions = partitions;
    this.runs = runs;
    this.mapper = mapper;
    this.clock = clock;
    this.source = Objects.requireNonNull(source);
  }

  /** 仅新 START 在原事务登记。重启或重复命令不能把库中某个旧快照自封为最新。 */
  void created(Decision decision) {
    require(decision.command().operation() == Operation.START && "START".equals(decision.result())
        && AlarmPlan.RULE.equals(decision.command().scope().rules()) && observed.get() == null, LOST);
    remember(null, new Witness(decision.actor(), decision.command(), null));
  }

  private void remember(Witness before, Witness after) {
    require(TransactionSynchronizationManager.isActualTransactionActive()
        && TransactionSynchronizationManager.isSynchronizationActive(), LOST);
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCommit() {
        // 最外层回滚不会推进见证。提交应答丢失时只允许携带相同原号查证。
        require(observed.compareAndSet(before, after), LOST);
      }
    });
  }

  private Witness original(Start start) {
    var witness = observed.get();
    require(witness != null, LOST);
    var cmd = witness.command();
    var writer = start.deliveryWriter();
    var part = writer.origin().partition();
    require(cmd.request().value().equals(start.delivery().requestId()) && cmd.target().equals(start.host())
        && cmd.scope().space().equals(part.spaceId()) && cmd.scope().run().equals(part.runScope())
        && cmd.version().equals(part.version()) && writer.index() == 2
        && "sustained-alarm".equals(part.stageId().value()) && "p0".equals(part.partitionId().value()), DENIED);
    return witness;
  }

  private void requireDecision(Witness witness) {
    var cmd = witness.command();
    var body = mapper.decision(cmd.scope(), cmd.request().value());
    require(body != null, LOST);
    var original = read(body.getBytes(UTF_8), Decision.class);
    require(witness.actor().equals(original.actor()) && cmd.equals(original.command())
        && "START".equals(original.result()), LOST);
  }

  private Attempt latest(String partition) {
    var body = mapper.latest(partition);
    return body == null ? null : read(body.getBytes(UTF_8), Attempt.class);
  }

  private static AlarmEntry head(long revision, Header header) {
    return new AlarmEntry(0, null, null, "HEAD", revision, null, null, null, write(header));
  }

  /** 新 START 的提交见证、完整日志读权与原物理空头缺一不可。预检不签发任何发送许可。 */
  void requireFresh(Start start) {
    var witness = original(start);
    require(witness.head() == null && source instanceof KafkaAlarmDeliverySource,
        "ALARM_DELIVERY_RUNTIME_UNAVAILABLE");
    ((KafkaAlarmDeliverySource) source).requireFresh(start, witness.command().scope());
    require(observed.get() == witness, LOST);
  }

  void issue(Start start, AlarmDispatch.Approval approval, ManagedRunHost.Policy policy) {
    var witness = original(start);
    var cmd = witness.command();
    var writer = start.deliveryWriter();
    var origin = writer.origin();
    var partition = PartitionAuthority.key(origin.partition());
    runs.reserve(cmd.scope(), start.host(), writer.authority(), () -> {
      requireDecision(witness);
      var grant = approval.delivery();
      require(grant != null && start.delivery().equals(grant.binding())
          && witness.actor().value().equals(grant.actorId())
          && WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(start.receipt().state())
          && approval.sourceTopicId().equals(start.sourceTopicId())
          && Objects.equals(approval.continueAt(), start.continueAt())
          && approval.nextOffset() == start.nextOffset() && approval.marks().equals(start.marks())
          && approval.fingerprint().equals(start.storage().planFingerprint())
          && approval.spaceId().equals(cmd.scope().space().value())
          && approval.operationId().equals(cmd.scope().run().value())
          && start.until() <= Math.min(approval.expiresAtMillis(), policy.expiresAtMillis())
          && start.until() > clock.millis(), DENIED);
      grant.requireActor(cmd.scope(), policy, cmd.request());

      require(observed.get() == witness && witness.head() == null && latest(partition) == null
          && mapper.lease(partition) == null && mapper.alarmHead(partition) == null
          && mapper.alarmDetails(partition, 0, 1).isEmpty(), LOST);
      var lease = new Lease(start.host(), writer.deliveryEpoch(), start.until(), start.digest());
      var row = head(1, new Header(cmd, grant, new PackageDigest(approval.snapshotDigest()), origin,
          lease, null, new Prefix(0, 0, origin.frameDigest())));
      mapper.issue(partition, lease.epoch(), write(lease));
      require(mapper.insertAlarmEntries(partition, List.of(row)) == 1, LOST);
      remember(witness, new Witness(witness.actor(), cmd, row));
    });
  }

  /** 调用者已经锁住原计算意向。查证允许看到已换代的原笔，写入仍只认消息明确携带的原签发。 */
  private Locked lock(Start start, Attempt prior, boolean writing, RuntimeCommit incoming, Boundary ref) {
    return lock(start, prior, writing, incoming, ref, null, null);
  }

  private Locked lock(Start start, Attempt prior, boolean writing, RuntimeCommit incoming, Boundary ref,
                      Proof proposal, Request query) {
    var witness = original(start);
    requireDecision(witness);
    var origin = start.deliveryWriter().origin();
    var partition = PartitionAuthority.key(origin.partition());
    var body = mapper.lease(partition);
    require(body != null, DENIED);
    var lease = read(body.getBytes(UTF_8), Lease.class);
    require(start.host().equals(lease.worker()) && start.digest().equals(lease.bindings()), DENIED);
    if (writing) require(lease.epoch() == start.deliveryWriter().deliveryEpoch()
        && clock.millis() < lease.expiresAtMillis(), DENIED);

    var row = mapper.alarmHead(partition);
    require(row != null && row.equals(witness.head()), LOST);
    var header = read(row.entryBody().getBytes(UTF_8), Header.class);
    require(header.command().equals(witness.command()) && origin.equals(header.origin())
        && start.delivery().equals(header.approval().binding()) && lease.equals(header.lease())
        && Objects.equals(header.latest(), prior), LOST);
    var entries = new AlarmDeliveryEntries(mapper, start, proposal, query);
    if (incoming != null) entries.collect(incoming, ref);
    entries.verify(header.prefix(), prior);
    return new Locked(witness, header, entries);
  }

  private void advance(Locked locked, Lease lease, Attempt latest, Prefix prefix) {
    var witness = locked.witness();
    var before = locked.header();
    var revision = witness.head().revisionNo();
    var next = head(Math.incrementExact(revision), new Header(before.command(), before.approval(),
        before.snapshot(), before.origin(), lease, latest, prefix));
    require(clock.millis() < lease.expiresAtMillis(), DENIED);
    require(mapper.replaceAlarmHead(PartitionAuthority.key(before.origin().partition()), revision, next) == 1, LOST);
    remember(witness, new Witness(witness.actor(), witness.command(), next));
  }

  /** 同一计算代只隔离旧交付写权。现有回调缺少新代身份，不能将最新租约倒填给原 register 或 settle。 */
  void rotate(Start start, Authority owner, long epoch) {
    var cmd = original(start).command();
    AlarmDispatch.requireCallback(start, owner, null, start.deliveryWriter().deliveryEpoch(), start.digest());
    var partition = PartitionAuthority.key(owner.head().partition());
    runs.reserve(cmd.scope(), start.host(), owner, () -> {
      var locked = lock(start, latest(partition), true, null, null);
      var header = locked.header();
      var previous = header.lease();
      requireFrontier(start, owner, header.latest());
      require(epoch > previous.epoch(), DENIED);
      var next = new Lease(previous.worker(), epoch, previous.expiresAtMillis(), previous.bindings());
      mapper.issue(partition, epoch, write(next));
      advance(locked, next, header.latest(), header.prefix());
    });
  }

  private static void requireFrontier(Start start, Authority owner, Attempt last) {
    boolean committed = last != null && last.outcome() == Outcome.COMMITTED;
    var expected = last == null ? start.deliveryWriter().authority() : new Authority(
        committed ? last.candidate() : last.before(), owner.ownerEpoch(), owner.permitId(),
        positions(committed ? last.afterPositions() : last.beforePositions()), owner.stateFormat(), null);
    require(expected.equals(owner), "COMPUTE_HEAD_MISMATCH");
  }

  /** 只认原计算批及已提交的扫描、释放边界。固定键批读在计算锁之后、交付租约锁之前。 */
  private void requireCommitted(Start start, Authority owner, Proof proof) {
    var origin = start.deliveryWriter().origin();
    var requested = new HashSet<>(List.of(proof.request().frame(), proof.anchor().scanned(),
        proof.anchor().releaseThrough()));
    requested.remove(origin);
    require(!requested.isEmpty() && proof.request().frame().commitSeq() > 0, AlarmDeliveryEvidence.INVALID);
    for (var ref : requested)
      require(origin.partition().equals(ref.partition()) && Anchor.atOrBefore(ref, owner.head()),
          AlarmDeliveryEvidence.INVALID);

    var frames = requested.stream().map(ref -> ref.frameDigest().value()).sorted().toList();
    for (var body : mapper.originals(PartitionAuthority.key(origin.partition()), frames)) {
      var attempt = read(body.getBytes(UTF_8), Attempt.class);
      require(attempt.outcome() == Outcome.COMMITTED && requested.remove(attempt.candidate()), LOST);
      if (proof.kind() == Kind.RESERVE && attempt.candidate().equals(proof.request().frame()))
        require(attempt.before().equals(proof.anchor().releaseThrough()), AlarmDeliveryEvidence.INVALID);
    }
    require(requested.isEmpty(), LOST);
  }

  State hold(Start start, Authority owner, Request request) {
    return recordEvidence(start, owner, request, Kind.RESERVE, null, null).state();
  }

  State confirm(Start start, Authority owner, Request request) {
    return recordEvidence(start, owner, request, Kind.CONFIRM, null, null).state();
  }

  private record Recorded(State state, Locked locked, boolean created) {}

  /** 读证不授予写权。来自 Worker 的日志位置只能约束独立查证结果，不能替代原件。 */
  private Recorded recordEvidence(Start start, Authority owner, Request request, Kind kind, AlarmDeliveryCall call,
                                  Runnable checkSession) {
    var witness = original(start);
    check(start, owner);
    var proof = source.committed(start, request, kind);
    require(proof != null && proof.kind() == kind && proof.request().equals(request),
        AlarmDeliveryEvidence.INVALID);

    if (call != null) require(call.effect().equals(proof.delivery().effectId())
        && call.mark().equals(mark(proof.anchor())), AlarmDeliveryEvidence.INVALID);
    var result = new AtomicReference<Locked>();
    var created = new AtomicBoolean();
    runs.reserve(witness.command().scope(), start.host(), owner, () -> {
      AlarmDispatch.requireCallback(start, owner, null, proof.epoch(), proof.startDigest());
      var last = latest(PartitionAuthority.key(owner.head().partition()));
      requireFrontier(start, owner, last);
      requireCommitted(start, owner, proof);
      var locked = lock(start, last, true, null, null, proof, request);
      require(witness == locked.witness(), LOST);
      if (call != null) checkSession.run();

      var entries = locked.entries();
      if (entries.evidence.change() != null) {
        // 后续计算未决时可补前笔确证，但不能首次领取另一笔。尾部候选也进入新头摘要。
        if (kind == Kind.RESERVE) {
          require(last != null && last.outcome() != Outcome.UNKNOWN, "QUERY_ORIGINAL_COMMIT");
          if (call != null) require(owner.head().equals(proof.anchor().scanned()), AlarmDeliveryEvidence.INVALID);
        }
        advance(locked, locked.header().lease(), last, entries.appendEvidence());
        // 只有本次 RESERVE 真正追加，且最外层提交并更新独立会话见证后，才能报告首次成功。
        if (kind == Kind.RESERVE && call != null)
          TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { created.set(true); }
          });
      }
      result.set(locked);
    });
    return new Recorded(result.get().entries().evidence.result(), result.get(), created.get());
  }

  private static AlarmDeliveryCall.Mark mark(Anchor anchor) {
    return anchor == null ? null : new AlarmDeliveryCall.Mark(anchor.sequence(), anchor.digest());
  }

  /** 独立逐笔入口不接收计算帧、回执或伪造的证明。查询不调用证据源、不写入、不触发派发。 */
  AlarmDeliveryCall.Reply callback(Start start, AlarmDeliveryCall call, Runnable checkSession) {
    call.requireSession(start);
    // 独立日志读证必须在事务外，不能加入上游尚未提交的事务后提前回包。
    require(!TransactionSynchronizationManager.isActualTransactionActive(), LOST);
    var cmd = original(start).command();
    require(cmd.request().equals(call.request()), DENIED);
    var request = call.sequence() == 0 ? null : new Request(call.sequence(), call.frame(), call.attempt());
    var owner = call.owner().authority();
    AlarmDispatch.requireCallback(start, owner, null, call.epoch(), call.bindings());
    if (AlarmDeliveryCall.ORIGINAL.equals(call.operation())) {
      return runs.withCurrent(cmd.scope(), start.host(), owner, () -> {
        var partition = PartitionAuthority.key(owner.head().partition());
        var last = latest(partition);
        requireFrontier(start, owner, last);
        var raw = request == null ? null : mapper.original(partition, call.frame().frameDigest().value());
        var attempt = raw == null ? null : read(raw.getBytes(UTF_8), Attempt.class);
        var locked = lock(start, last, true, null, null, null, request);
        checkSession.run();
        if (request == null) {
          require(source != Source.UNAVAILABLE, AlarmDeliveryEvidence.INVALID);
          require(last == null || last.outcome() != Outcome.UNKNOWN, "QUERY_ORIGINAL_COMMIT");
          if (owner.head().commitSeq() == 0) require(last == null && locked.header().prefix().entries() == 0, LOST);
        }
        if (locked.entries().evidence.selectedItem() != null)
          require(attempt != null && attempt.outcome() == Outcome.COMMITTED
              && call.frame().equals(attempt.candidate()), LOST);
        return reply(call, locked, false);
      });
    }

    var kind = AlarmDeliveryCall.HOLD.equals(call.operation()) ? Kind.RESERVE : Kind.CONFIRM;
    var recorded = recordEvidence(start, owner, request, kind, call, checkSession);
    return reply(call, recorded.locked(), recorded.created());
  }

  private static AlarmDeliveryCall.Reply reply(AlarmDeliveryCall call, Locked locked, boolean created) {
    var entries = locked.entries();
    var evidence = entries.evidence;
    var reserve = evidence.latestReserve();
    var held = reserve == null ? null : AlarmDeliveryCall.Held.of(reserve.request().sequence(),
        mark(reserve.anchor()), reserve.startDigest(), reserve.epoch(), reserve.anchor().scanned(),
        reserve.anchor().releaseThrough(), reserve.envelope(), reserve.delivery());
    var item = evidence.selectedItem();
    if (call.sequence() == 0) {
      item = evidence.unknown() == 1 ? evidence.firstOpen() : evidence.lastConfirmed();
    } else if (item != null) require(call.effect().equals(item.effect()), AlarmDeliveryEvidence.INVALID);
    var notSent = locked.header().prefix().committed() - evidence.confirmed() - evidence.unknown();
    var status = item == null ? (call.sequence() == 0 ? Status.EMPTY : Status.NOT_FOUND)
        : Status.valueOf(item.state().name());
    var reply = new AlarmDeliveryCall.Reply(call.operation(), call.invocation(), call.digest(), call.owner().head(),
        entries.candidates(), notSent, evidence.unknown(), evidence.confirmed(), status,
        item == null ? null : mark(item.anchor()), held, created);
    reply.require(call);
    return reply;
  }

  /** 预检本身不授予下一笔写权。即使租约与头一起退回，旧会话也不能重新通过预检。 */
  void check(Start start, Authority owner) {
    var cmd = original(start).command();
    AlarmDispatch.requireCallback(start, owner, null, start.deliveryWriter().deliveryEpoch(), start.digest());
    runs.withCurrent(cmd.scope(), start.host(), owner, () ->
        lock(start, latest(PartitionAuthority.key(owner.head().partition())), true, null, null));
  }

  private static Map<Identity, Long> positions(Map<String, Long> recorded) {
    var result = new HashMap<Identity, Long>();
    recorded.forEach((channel, next) -> result.put(new Identity(channel), next));
    return result;
  }

  void register(Start start, Authority owner, RuntimeCommit frame) {
    var cmd = original(start).command();
    AlarmDispatch.requireCallback(start, owner, frame, start.deliveryWriter().deliveryEpoch(), start.digest());
    partitions.register(cmd.scope(), start.host(), owner, frame, (before, candidate) -> {
      var locked = lock(start, before, true, frame, candidate.candidate());
      advance(locked, locked.header().lease(), candidate, locked.entries().register());
    });
  }

  void settle(Start start, Authority owner, Lookup proof) {
    var cmd = original(start).command();
    AlarmDispatch.requireCallback(start, owner, null, start.deliveryWriter().deliveryEpoch(), start.digest());
    partitions.settle(cmd.scope(), start.host(), owner, proof, (before, decision) -> {
      var locked = lock(start, before, true, null, null);
      if (before.equals(decision)) return;
      advance(locked, locked.header().lease(), decision, locked.entries().decide(decision));
    });
  }

  /** 沿用固定会话的原号回调。读旧结论不授予任何写权，查不到的原件不能解释为已排除。 */
  Attempt lookup(Start start, Authority owner, Boundary requested) {
    var cmd = original(start).command();
    AlarmDispatch.requireCallback(start, owner, null, start.deliveryWriter().deliveryEpoch(), start.digest());
    return runs.withCurrent(cmd.scope(), start.host(), owner, () -> {
      var partition = PartitionAuthority.key(owner.head().partition());
      var last = latest(partition);
      lock(start, last, false, null, null);
      if (requested == null) return last;
      require(owner.head().partition().equals(requested.partition()), "PARTITION_DENIED");
      var raw = mapper.original(partition, requested.frameDigest().value());
      var found = raw == null ? null : read(raw.getBytes(UTF_8), Attempt.class);
      require(found == null || requested.equals(found.candidate()), "ATTEMPT_MISMATCH");
      if (last != null && last.candidate().equals(requested)) require(last.equals(found), LOST);
      return found;
    });
  }

  /** 原号只读。持有包括发前中断，不能推断已经外发；确认只反映已独立核实的交付日志。 */
  Observation inspect(Start start, Identity request) {
    var cmd = original(start).command();
    require(cmd.request().equals(request), DENIED);
    var writer = start.deliveryWriter();
    return runs.withCurrent(cmd.scope(), start.host(), writer.authority(), () -> {
      var last = latest(PartitionAuthority.key(writer.origin().partition()));
      var locked = lock(start, last, false, null, null);
      var compute = last == null ? writer.origin()
          : last.outcome() == Outcome.COMMITTED ? last.candidate() : last.before();
      var evidence = locked.entries().evidence;
      var notSent = locked.header().prefix().committed() - evidence.confirmed() - evidence.unknown();
      return new Observation(request, compute, last, locked.header().lease().epoch(),
          locked.witness().head().revisionNo(), locked.entries().candidates(), notSent,
          evidence.unknown(), evidence.confirmed(), evidence.firstOpen(), evidence.lastConfirmed());
    });
  }
}
