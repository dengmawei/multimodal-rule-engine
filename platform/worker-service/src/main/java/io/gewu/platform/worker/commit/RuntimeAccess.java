package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import java.util.*;

/** 固定会话只消费控制侧已签发的许可。计算、原意向查证和交付每次分别回到权威端核验。 */
public final class RuntimeAccess implements RuntimeJournal.Access {
  public record Attempt(Boundary before, Boundary candidate, Map<String, Long> beforePositions,
                        Map<String, Long> afterPositions, Outcome outcome) {
    public Attempt {
      List.of(before, candidate, outcome);
      beforePositions = Map.copyOf(beforePositions);
      afterPositions = Map.copyOf(afterPositions);
    }
  }

  public interface Control {
    /** 与计算登记分离。旧适配器没有控制侧逐笔核验能力时一律拒绝。 */
    default io.gewu.platform.plan.AlarmDeliveryCall.Reply alarmDelivery(
        io.gewu.platform.plan.AlarmDeliveryCall call) {
      throw new SecurityException("ALARM_DELIVERY_CONTROL_REQUIRED");
    }

    default void power(io.gewu.platform.plan.PowerChannel.Start start) {
      throw new SecurityException("POWER_CONTROL_REQUIRED");
    }

    /** 只认控制端核实的整份接管计划，只有分区许可不能推进截止。 */
    default void segment(io.gewu.platform.plan.SamplingChannel.Start start) {
      throw new SecurityException("CHANNEL_APPROVAL_REQUIRED");
    }

    default void event(io.gewu.platform.plan.EventChannel.Start start) {
      throw new SecurityException("EVENT_CONTROL_REQUIRED");
    }

    default void alarm(io.gewu.platform.plan.AlarmChannel.Start start) {
      throw new SecurityException("ALARM_CONTROL_REQUIRED");
    }

    default void meter(io.gewu.platform.plan.MeterChannel.Start start) {
      throw new SecurityException("METER_CONTROL_REQUIRED");
    }
    void check(Receipt receipt, Authority owner);
    void register(Receipt receipt, Authority owner, RuntimeCommit frame);
    void settle(Receipt receipt, Authority owner, Lookup proof);
    Optional<Attempt> latest(Receipt receipt, Authority owner);
    Optional<Attempt> original(Receipt receipt, Authority owner, Boundary candidate);
    void checkDelivery(Receipt receipt, Authority owner, long epoch, PackageDigest bindings);

    /** 默认分别回查计算和交付许可。只有控制端在同一事务核实两者时才能合并请求。 */
    default boolean deliveryChecksCurrent() { return false; }
  }

  private final Receipt receipt;
  private final Authority grant;
  private final Control control;
  private final Identity channel;
  private final Runnable guard;

  public RuntimeAccess(Receipt receipt, Authority grant, Control control) {
    this(receipt, grant, control, () -> {});
  }

  public RuntimeAccess(Receipt receipt, Authority grant, Control control, Runnable guard) {
    this.guard = Objects.requireNonNull(guard);
    if (!Receipt.OPERATORS_PREPARED.equals(receipt.state()) || grant.permitId() == null
        || grant.unresolved() != null || grant.nextPositions().size() != 1)
      throw new SecurityException("FENCED_WRITER");
    this.receipt = receipt;
    this.grant = grant;
    this.control = Objects.requireNonNull(control);
    this.channel = grant.nextPositions().keySet().iterator().next();
  }

  private void requireGrant(Authority owner) {
    guard.run();
    if (!grant.head().partition().equals(owner.head().partition()) || grant.ownerEpoch() != owner.ownerEpoch()
        || !grant.permitId().equals(owner.permitId()) || !grant.stateFormat().equals(owner.stateFormat())
        || owner.unresolved() != null || !owner.nextPositions().keySet().equals(grant.nextPositions().keySet())
        || owner.nextPositions().get(channel) < grant.nextPositions().get(channel)
        || owner.head().commitSeq() <= grant.head().commitSeq() && !grant.equals(owner))
      throw new SecurityException("FENCED_WRITER");
  }

  @Override public void check(Authority owner) {
    requireGrant(owner);
    control.check(receipt, owner);
  }

  @Override public void reserve(Authority owner, RuntimeCommit frame) {
    requireGrant(owner);
    frame.requireAppend(owner);
    control.register(receipt, owner, frame);
  }

  @Override public void settle(Authority owner, Lookup proof) {
    requireGrant(owner);
    var candidate = proof.requested();
    if (proof.outcome() == Outcome.UNKNOWN || !candidate.partition().equals(owner.head().partition())
        || candidate.ownerEpoch() != owner.ownerEpoch() || candidate.commitSeq() - 1 != owner.head().commitSeq())
      throw new IllegalArgumentException("ATTEMPT_MISMATCH");
    control.settle(receipt, owner, proof);
  }

  private Authority at(Boundary head, Map<String, Long> positions) {
    if (!positions.keySet().equals(Set.of(channel.value())) || head.commitSeq() == 0 && positions.get(channel.value()) != 0)
      throw new IllegalStateException("RECOVERY_POSITION_MISMATCH");
    return new Authority(head, grant.ownerEpoch(), grant.permitId(),
        Map.of(channel, positions.get(channel.value())), grant.stateFormat(), null);
  }

  /** 对照登记前已保管的规范帧。未决项缺正文时不得把意向当成不存在，也不能改用另一笔重算。 */
  private void verify(Attempt attempt, RuntimeArchive archive) {
    var ref = attempt.candidate();
    var bytes = archive.read(ref.frameDigest());
    var codec = new RuntimeJsonCodec();
    var frame = codec.read(new String(bytes, UTF_8), RuntimeCommit.class);
    var prior = at(attempt.before(), attempt.beforePositions());
    var after = new HashMap<>(attempt.beforePositions());
    frame.inputs().forEach(input -> after.put(input.channelId().value(), input.nextPosition()));
    if (!codec.reference(frame).equals(ref) || !Arrays.equals(bytes, codec.write(frame).getBytes(UTF_8))
        || !after.equals(attempt.afterPositions())
        || !ref.partition().equals(grant.head().partition()) || ref.ownerEpoch() > grant.ownerEpoch()
        || ref.ownerEpoch() == grant.ownerEpoch() && !grant.permitId().equals(frame.permitId())
        || attempt.outcome() == Outcome.UNKNOWN && ref.ownerEpoch() != grant.ownerEpoch())
      throw new IllegalStateException("ATTEMPT_MISMATCH");
    frame.requireAppend(new Authority(prior.head(), ref.ownerEpoch(), frame.permitId(),
        prior.nextPositions(), prior.stateFormat(), null));
  }

  /** origin 是零态原点，grant 是签发前沿，latest 是当前控制前缀。三者不可互相代替。 */
  public RuntimeJournal open(Map<String, Object> settings, KafkaBatchLog.Binding log,
                             RuntimeArchive archive, Boundary origin) {
    if (origin.commitSeq() != 0 || !origin.partition().equals(grant.head().partition())
        || grant.head().commitSeq() == 0 && !origin.equals(grant.head()))
      throw new IllegalArgumentException("RECOVERY_BASE_MISMATCH");

    check(grant);
    var start = at(origin, Map.of(channel.value(), 0L));
    var latest = control.latest(receipt, grant);
    var owner = start;
    Boundary pending = null;
    if (latest.isPresent()) {
      var last = latest.get();
      if (!latest.equals(control.original(receipt, grant, last.candidate())))
        throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
      verify(last, archive);
      owner = last.outcome() == Outcome.COMMITTED
          ? at(last.candidate(), last.afterPositions()) : at(last.before(), last.beforePositions());
      if (last.outcome() == Outcome.UNKNOWN) pending = last.candidate();
    }
    if (owner.head().commitSeq() == 0 && !owner.head().equals(origin))
      throw new IllegalStateException("RECOVERY_BASE_MISMATCH");
    requireGrant(owner);

    // 日志接管先隔离旧事务，再回放整个前缀。仅此处可依据完整回放把 UNKNOWN 结算为未提交。
    return new RuntimeJournal(settings, log, archive, this, start, owner, pending);
  }

  boolean matches(Receipt expected, Control authority) {
    return receipt.equals(expected) && control == authority;
  }

  void checkCurrentDelivery(Authority owner, long epoch, PackageDigest bindings) {
    requireGrant(owner);
    if (!control.deliveryChecksCurrent()) control.check(receipt, owner);
    control.checkDelivery(receipt, owner, epoch, bindings);
  }

  public DeliveryJournal.Access delivery(RuntimeJournal journal, PackageDigest bindings) {
    Objects.requireNonNull(bindings);
    if (!journal.belongsTo(this)) throw new SecurityException("PARTITION_DENIED");
    return new DeliveryJournal.Access() {
      @Override public void requireWriter(long epoch) {
        journal.requireDelivery(RuntimeAccess.this, epoch, bindings);
      }
      @Override public Lookup lookup(Boundary original) {
        var proof = journal.lookup(original);
        if (proof.outcome() == Outcome.COMMITTED) return proof;

        // 未在本地索引命中不等于未提交。仅控制端明确结算过的同一笔否定答复可释放预留。
        var attempt = control.original(receipt, journal.current(), original);
        if (attempt.isPresent() && !original.equals(attempt.get().candidate()))
          throw new IllegalStateException("ATTEMPT_MISMATCH");
        return attempt.filter(a -> a.outcome() == Outcome.NOT_COMMITTED)
            .map(a -> new Lookup(2, original, Outcome.NOT_COMMITTED)).orElse(proof);
      }
      @Override public RuntimeCommit committed(Boundary original) { return journal.committed(original); }
    };
  }
}
