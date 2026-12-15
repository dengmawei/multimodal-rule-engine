package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.TimeDelivery.*;
import io.gewu.platform.control.domain.TimeExecution.Capture;
import io.gewu.platform.control.domain.TimeExecution.Checkpoint;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.ExecutionFrame.Emission;
import io.gewu.platform.plan.ExecutionFrame.OutputKind;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 控制面的外部交付责任与时间捕获共用原操作行锁，独立于 Worker 所有权切换。 */
final class MyBatisTimeDelivery {
  private static final long SENDING_LEASE_MILLIS = 120_000L;
  private static final AppendEventJsonCodec EVENTS = new AppendEventJsonCodec();
  private final RunStartMapper runs;
  private final TimeExecutionMapper frames;
  private final TimeDeliveryMapper delivery;
  private final SampleDelivery.Target configured;

  MyBatisTimeDelivery(RunStartMapper runs, TimeExecutionMapper frames, TimeDeliveryMapper delivery,
      SampleDelivery.Target configured) {
    this.runs = runs;
    this.frames = frames;
    this.delivery = delivery;
    this.configured = configured;
  }

  void bind(Row run) {
    if (binding(run) != null) return;
    if (configured == null) throw conflict("TIME_DELIVERY_TARGET_DISABLED");
    changed(delivery.insertBinding(new Binding(run.operationId(), run.runScope(), run.runSpecFingerprint(),
        configured.targetId(), configured.targetDigest())));
    audit(run, "TIME_DELIVERY_BOUND");
  }

  void capture(Row run, List<Capture> latest) {
    if (latest.isEmpty()) return;
    requireBinding(run);
    // 捕获的每一条业务效果在同一事务排队，R 前候选和时间标记不会进入外部队列。
    for (var captured : latest) {
      var payload = payload(captured);
      changed(delivery.insert(new Effect(run.operationId(), captured.effectId(), captured.stageId(), captured.unitId(),
          captured.stateSeq(), captured.frameDigest(), SampleDelivery.hash(payload), State.PENDING, null, 0, 0, null)));
    }
    auditFiniteEffect(run, "TIME_DELIVERY_EFFECTS_ENQUEUED");
  }

  Summary summary(Row run) {
    var binding = binding(run);
    if (binding == null) return new Summary(null, 0, 0, 0, 0, null);
    var totals = tallies(run);
    var lifetime = MyBatisTimeExecution.continuous(run) ? frames.effectProgress(run.operationId()) : null;
    long released = lifetime == null ? 0 : lifetime.released();
    return new Summary(binding.targetId(), count(totals, State.PENDING), count(totals, State.UNKNOWN),
        count(totals, State.TARGET_OBSERVED), released + count(totals, State.ACKNOWLEDGED), delivery.firstPending(run.operationId()));
  }

  Progress read(Row run, String effectId) {
    var effect = effect(run, effectId);
    work(requireBinding(run), effect);
    return effect.progress();
  }

  Work authorize(Row run, String effectId) {
    var effect = effect(run, effectId);
    if (effect.state() != State.ACKNOWLEDGED) requireDispatch(run, effect);
    return work(requireBinding(run), effect);
  }

  /** 运行门与来源由调用方在同一运行父锁内检查。只给从未发送的队首创建发送尝试。 */
  Reservation claimPending(Row run, SampleDelivery.Target target) {
    var binding = binding(run);
    if (binding == null) return null;
    String first = delivery.firstPending(run.operationId());
    if (first == null) return null;

    if (target == null) throw conflict("TIME_DELIVERY_TARGET_DISABLED");
    if (!binding.target().equals(target)) throw conflict("TIME_DELIVERY_TARGET_CHANGED");

    var original = work(binding, effect(run, first));
    if (original.effect().state() != State.PENDING) {
      // UNKNOWN 和 TARGET_OBSERVED 仍须在事务外查询原效果。任何后继效果继续排队。
      return new Reservation(original, false);
    }
    return reserveAttempt(run, original);
  }

  Reservation reserve(Row run, Work original) {
    var current = effect(run, original.effect().effectId());
    var currentWork = work(requireBinding(run), current);
    requireSameEffect(original, currentWork);
    if (current.state() == State.ACKNOWLEDGED || current.state() == State.TARGET_OBSERVED) {
      return new Reservation(currentWork, false);
    }

    requireDispatch(run, current);
    if (!original.effect().equals(current)) return new Reservation(currentWork, false);
    return reserveAttempt(run, currentWork);
  }

  private Reservation reserveAttempt(Row run, Work currentWork) {
    var current = currentWork.effect();
    long now = runs.sampleCommitMillis();
    if (current.leaseUntilMillis() > now) return new Reservation(currentWork, false);
    // 在独立事务得到 UNKNOWN 才离开控制库发送。存储租约遮住并发 ABSENT 查证和在途发送之间的空窗。
    changed(delivery.reserve(current, id(), Math.addExact(now, SENDING_LEASE_MILLIS)));
    auditFiniteEffect(run, "TIME_DELIVERY_ATTEMPT_RESERVED");
    return new Reservation(new Work(currentWork.binding(), effect(run, current.effectId()), currentWork.payload()), true);
  }

  Progress observe(Row run, Work original, SampleDelivery.Receipt receipt, boolean protect) {
    var current = effect(run, original.effect().effectId());
    var currentWork = work(requireBinding(run), current);
    requireSameEffect(original, currentWork);
    currentWork.require(receipt);
    if (current.receiptId() != null && !current.receiptId().equals(receipt.receiptId())) {
      throw conflict("TIME_DELIVERY_RECEIPT_CHANGED");
    }
    if (current.state() == State.ACKNOWLEDGED || (!protect && current.state() == State.TARGET_OBSERVED)) {
      return current.progress();
    }
    if (protect && (current.state() != State.TARGET_OBSERVED || original.effect().state() != State.TARGET_OBSERVED)) {
      throw conflict("TIME_DELIVERY_TARGET_OBSERVATION_REQUIRED");
    }
    if (!protect && current.state() != State.UNKNOWN) throw conflict("TIME_DELIVERY_ATTEMPT_NOT_FOUND");

    // 已进入 R 的捕获责任在换主期间保持原样，允许迟到响应结算交付元数据。
    var state = protect ? State.ACKNOWLEDGED : State.TARGET_OBSERVED;
    changed(delivery.record(current, state, receipt.receiptId()));
    auditFiniteEffect(run, protect ? "TIME_DELIVERY_ACKNOWLEDGED" : "TIME_DELIVERY_TARGET_OBSERVED");
    return effect(run, current.effectId()).progress();
  }

  void requireComplete(Row run) {
    requireBinding(run);
    var totals = tallies(run);
    if (count(totals, State.PENDING) + count(totals, State.UNKNOWN) + count(totals, State.TARGET_OBSERVED) > 0
        || count(totals, State.ACKNOWLEDGED) != frames.captureCount(run.operationId())) {
      throw conflict("TIME_DELIVERY_TARGET_CONFIRMATION_PENDING");
    }
  }

  boolean pending(Row run) { return delivery.firstPending(run.operationId()) != null; }

  int releaseAcknowledged(Checkpoint checkpoint) {
    return delivery.deleteAcknowledgedThrough(checkpoint);
  }

  private EnumMap<State, Integer> tallies(Row run) {
    var totals = new EnumMap<State, Integer>(State.class);
    delivery.counts(run.operationId()).forEach(row -> totals.put(row.state(), row.total()));
    return totals;
  }

  private static int count(EnumMap<State, Integer> totals, State state) { return totals.getOrDefault(state, 0); }

  private void requireDispatch(Row run, Effect current) {
    var gate = runs.gate(run);
    // 已被 R 保护并捕获的效果由控制面接续，可跨停机或 Worker 换主；计算授权另行裁决。
    boolean active = run.phase() == Phase.PREPARED && gate != null
        && Set.of(Gate.RUNNING, Gate.PAUSING, Gate.PAUSED, Gate.DRAINING, Gate.RECOVERING).contains(gate.mode());
    boolean stopped = run.phase() == Phase.STOPPED && gate != null
        && Set.of(Gate.PAUSED, Gate.CLOSED).contains(gate.mode());
    if (!active && !stopped) {
      throw conflict("TIME_DELIVERY_GATE_CLOSED");
    }
    if (!current.effectId().equals(delivery.firstPending(run.operationId()))) {
      throw conflict("TIME_DELIVERY_ORDER_BLOCKED");
    }
  }

  private Binding binding(Row run) {
    var binding = delivery.binding(run.operationId());
    if (binding != null && (!binding.runScope().equals(run.runScope())
        || !binding.runSpecFingerprint().equals(run.runSpecFingerprint()))) throw conflict("TIME_DELIVERY_BINDING_CHANGED");
    return binding;
  }

  private Binding requireBinding(Row run) {
    var binding = binding(run);
    if (binding == null) throw new RunStartException("TIME_DELIVERY_BINDING_NOT_FOUND", 404);
    return binding;
  }

  private Effect effect(Row run, String effectId) {
    new Identity(effectId);
    var effect = delivery.find(run.operationId(), effectId);
    if (effect == null) throw new RunStartException("TIME_DELIVERY_EFFECT_NOT_FOUND", 404);
    return effect;
  }

  private Work work(Binding binding, Effect effect) {
    var captured = frames.captureByEffect(effect.operationId(), effect.effectId());
    if (captured == null || !captured.stageId().equals(effect.stageId()) || !captured.unitId().equals(effect.unitId())
        || captured.stateSeq() != effect.stateSeq() || !captured.frameDigest().equals(effect.frameDigest())) {
      throw conflict("TIME_DELIVERY_MATERIAL_CHANGED");
    }
    String payload = payload(captured);
    if (!SampleDelivery.hash(payload).equals(effect.payloadDigest())) throw conflict("TIME_DELIVERY_MATERIAL_CHANGED");
    return new Work(binding, effect, payload);
  }

  private static String payload(Capture captured) {
    var emission = WorkerPreparationCodec.read(captured.outputPayload().getBytes(StandardCharsets.UTF_8), Emission.class);
    if (emission.kind() != OutputKind.DATA || !captured.effectId().equals(emission.effectId().value())
        || !captured.effectId().equals(EVENTS.decode(emission.eventPayload()).eventId().value())) {
      throw conflict("TIME_DELIVERY_MATERIAL_CHANGED");
    }
    return emission.eventPayload();
  }

  private static void requireSameEffect(Work original, Work current) {
    if (!original.binding().equals(current.binding()) || !original.effect().effectId().equals(current.effect().effectId())
        || !original.effect().frameDigest().equals(current.effect().frameDigest()) || !original.payload().equals(current.payload())) {
      throw conflict("TIME_DELIVERY_MATERIAL_CHANGED");
    }
  }

  private void audit(Row run, String code) { changed(runs.audit(id(), run, code)); }
  private void auditFiniteEffect(Row run, String code) {
    // 持续效果由原 Outbox 记录保存尝试和确认，独立的运维操作仍进入运行审计。
    if (!MyBatisTimeExecution.continuous(run)) audit(run, code);
  }
  private static String id() { return UUID.randomUUID().toString(); }
  private static RunStartException conflict(String code) { return new RunStartException(code, 409); }
  private static void changed(int rows) {
    if (rows != 1) throw conflict("TIME_DELIVERY_WRITE_CONFLICT");
  }
}
