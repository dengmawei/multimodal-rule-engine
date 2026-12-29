package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.domain.RunTransfer.Scope;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.time.Clock;
import java.util.*;
import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 控制库中的原意向和独立交付租约。只由已认证的固定会话适配器使用，不绑定浏览器请求。 */
public final class PartitionAuthority {
  public record Attempt(Boundary before, Boundary candidate, Map<String, Long> beforePositions,
                        Map<String, Long> afterPositions, Outcome outcome) {
    public Attempt {
      beforePositions = Map.copyOf(beforePositions);
      afterPositions = Map.copyOf(afterPositions);
    }
  }

  public record Lease(IdentityProof worker, long epoch, long expiresAtMillis, PackageDigest bindings) {
    public Lease {
      Objects.requireNonNull(worker);
      Objects.requireNonNull(bindings);
      require(epoch > 0 && expiresAtMillis > 0, "DELIVERY_LEASE_DENIED");
    }
  }

  private final ManagedRunLifecycle runs;
  private final RunTransferMapper mapper;
  private final Clock clock;
  private final KafkaAlarmDeliverySource.Settings alarmSettings;

  public PartitionAuthority(ManagedRunLifecycle runs, RunTransferMapper mapper, Clock clock) {
    this(runs, mapper, clock, null);
  }

  public PartitionAuthority(ManagedRunLifecycle runs, RunTransferMapper mapper, Clock clock,
                            KafkaAlarmDeliverySource.Settings alarmSettings) {
    this.runs = runs;
    this.mapper = mapper;
    this.clock = clock;
    this.alarmSettings = alarmSettings;
  }

  AlarmDeliveryLedger alarmLedger() {
    AlarmDeliveryEvidence.Source source = alarmSettings == null ? AlarmDeliveryEvidence.Source.UNAVAILABLE
        : new KafkaAlarmDeliverySource(alarmSettings, this, clock);
    return new AlarmDeliveryLedger(this, runs, mapper, clock, source);
  }

  static String key(Partition partition) {
    return PlanningFingerprint.of("managed-compute-partition", List.of(partition.spaceId(), partition.runScope(),
        partition.version(), partition.stageId(), partition.partitionId())).value();
  }

  private static Map<String, Long> positions(Authority owner) {
    var result = new TreeMap<String, Long>();
    owner.nextPositions().forEach((channel, next) -> result.put(channel.value(), next));
    return result;
  }

  /** 持锁比对精确前驱，不能拿同代任意较大序号跳过未决提交。 */
  public void register(Scope scope, IdentityProof worker, Authority owner, RuntimeCommit frame) {
    register(scope, worker, owner, frame, null);
  }

  /** 原帧候选和计算登记共用运行锁及事务。回调只能写控制库，失败连同意向一起回滚。 */
  void register(Scope scope, IdentityProof worker, Authority owner, RuntimeCommit frame,
                java.util.function.BiConsumer<Attempt, Attempt> registered) {
    frame.requireAppend(owner);
    var candidate = new RuntimeJsonCodec().reference(frame);
    var partition = key(candidate.partition());
    var before = positions(owner);
    var after = new TreeMap<>(before);
    frame.inputs().forEach(input -> after.put(input.channelId().value(), input.nextPosition()));
    var attempt = new Attempt(owner.head(), candidate, before, after, Outcome.UNKNOWN);

    runs.registerAttempt(scope, worker, owner, () -> {
      var latest = mapper.latest(partition);
      var last = latest == null ? null : read(latest.getBytes(UTF_8), Attempt.class);
      if (last == null) {
        require(owner.head().commitSeq() == 0, "UNVERIFIED_INITIAL_HEAD");
      } else {
        require(last.outcome() != Outcome.UNKNOWN, "QUERY_ORIGINAL_COMMIT");
        boolean committed = last.outcome() == Outcome.COMMITTED;
        require(owner.head().equals(committed ? last.candidate() : last.before())
            && before.equals(committed ? last.afterPositions() : last.beforePositions()), "COMPUTE_HEAD_MISMATCH");
      }
      require(mapper.original(partition, candidate.frameDigest().value()) == null, "QUERY_ORIGINAL_COMMIT");
      mapper.register(scope, partition, candidate.frameDigest().value(), write(attempt));
      if (registered != null) registered.accept(last, attempt);
    });
  }

  /** 重启时先读取该许可下的最后一笔意向。没有记录不构成未提交证明。 */
  public Optional<Attempt> latest(Scope scope, IdentityProof worker, Authority owner) {
    return runs.withCurrent(scope, worker, owner, () -> {
      var body = mapper.latest(key(owner.head().partition()));
      return body == null ? Optional.empty() : Optional.of(read(body.getBytes(UTF_8), Attempt.class));
    });
  }

  public Optional<Attempt> original(Scope scope, IdentityProof worker, Authority owner, Boundary candidate) {
    runs.requireCurrent(scope, worker, owner);
    require(candidate.partition().equals(owner.head().partition()), "PARTITION_DENIED");
    var body = mapper.original(key(candidate.partition()), candidate.frameDigest().value());
    if (body == null) return Optional.empty();

    var attempt = read(body.getBytes(UTF_8), Attempt.class);
    require(attempt.candidate().equals(candidate), "ATTEMPT_MISMATCH");
    return Optional.of(attempt);
  }

  /** 先核当前运行和分区，再按原帧摘要批量查交付依据。未决、缺行或异文均不能证明已提交。 */
  Set<Boundary> committed(Scope scope, IdentityProof worker, Authority owner, Set<Boundary> requested) {
    if (requested.isEmpty()) return Set.of();
    var partition = owner.head().partition();
    require(requested.size() <= 128 && requested.stream().allMatch(ref -> partition.equals(ref.partition())
        && ref.ownerEpoch() == owner.ownerEpoch()), "PARTITION_DENIED");
    var digests = requested.stream().map(ref -> ref.frameDigest().value()).toList();
    return runs.withCurrent(scope, worker, owner, () -> {
      var verified = new HashSet<Boundary>();
      for (var row : mapper.originals(key(partition), digests)) {
        var attempt = read(row.getBytes(UTF_8), Attempt.class);
        require(attempt.outcome() == Outcome.COMMITTED && verified.add(attempt.candidate()), "ATTEMPT_MISMATCH");
      }
      require(requested.equals(verified), "POWER_COMMIT_UNPROVEN");
      return Set.copyOf(verified);
    });
  }

  /** 仅接受事务已决定或隔离旧生产者后完整回读得到的原批结论。未知继续占用，不得释放。 */
  public void settle(Scope scope, IdentityProof worker, Authority owner, Lookup proof) {
    settle(scope, worker, owner, proof, null);
  }

  /** 同结论重查也必须复核原责任及交付权，不能借幂等分支绕过缺证或撤权。 */
  void settle(Scope scope, IdentityProof worker, Authority owner, Lookup proof,
              java.util.function.BiConsumer<Attempt, Attempt> decided) {
    var ref = proof.requested();
    require(ref.partition().equals(owner.head().partition()) && ref.ownerEpoch() == owner.ownerEpoch()
        && proof.outcome() != Outcome.UNKNOWN, "ATTEMPT_MISMATCH");
    var partition = key(ref.partition());

    runs.reserve(scope, worker, owner, () -> {
      var latest = mapper.latest(partition);
      require(latest != null, "ATTEMPT_MISSING");
      var record = read(latest.getBytes(UTF_8), Attempt.class);
      require(record.candidate().equals(ref) && record.before().equals(owner.head())
          && record.beforePositions().equals(positions(owner)), "ATTEMPT_MISMATCH");
      if (record.outcome() == proof.outcome()) {
        if (decided != null) decided.accept(record, record);
        return;
      }
      var settled = new Attempt(record.before(), ref, record.beforePositions(), record.afterPositions(), proof.outcome());
      require(mapper.settle(partition, ref.frameDigest().value(), proof.outcome().name(), write(settled)) == 1,
          "ATTEMPT_ALREADY_SETTLED");
      if (decided != null) decided.accept(record, settled);
    });
  }

  /** 控制宿主核实目标绑定、日志和保留配额后单独签发，绝不由 Worker 领取请求自行续租。 */
  public void issue(Scope scope, Authority owner, Lease lease) {
    var partition = key(owner.head().partition());
    runs.reserve(scope, lease.worker(), owner, () -> {
      var previous = mapper.lease(partition);
      require(lease.expiresAtMillis() > clock.millis() && (previous == null
          || read(previous.getBytes(UTF_8), Lease.class).epoch() < lease.epoch()), "DELIVERY_LEASE_DENIED");
      mapper.issue(partition, lease.epoch(), write(lease));
    });
  }

  public void checkDelivery(Scope scope, IdentityProof worker, Authority owner, long epoch, PackageDigest bindings) {
    runs.reserve(scope, worker, owner, () -> {
      var raw = mapper.lease(key(owner.head().partition()));
      require(raw != null, "DELIVERY_LEASE_DENIED");
      var lease = read(raw.getBytes(UTF_8), Lease.class);
      require(worker.equals(lease.worker()) && epoch == lease.epoch() && bindings.equals(lease.bindings())
          && clock.millis() < lease.expiresAtMillis(), "DELIVERY_LEASE_DENIED");
    });
  }
}
